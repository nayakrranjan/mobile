package st.monochrome.app.widget

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import st.monochrome.app.data.AuthoritativeLibrary
import st.monochrome.app.data.Library
import st.monochrome.app.data.Track
import st.monochrome.app.playback.DeviceConnect
import st.monochrome.app.playback.LocalPlaybackCommands
import st.monochrome.app.playback.PartyMode
import st.monochrome.app.playback.PlaybackService
import st.monochrome.app.playback.ResumeLoadOutcome
import st.monochrome.app.playback.ResumeQueue
import st.monochrome.app.playback.track
import st.monochrome.core.ConnectPlayback

internal interface WidgetPlaybackSessionClient {
    val player: Player
    suspend fun awaitControllerQueueSynced(
        action: WidgetAction,
        hasLocalPlayback: () -> Boolean,
        timeoutMs: Long,
    ): Boolean = true
    suspend fun awaitDispatchBarrier(waitForPlaybackStart: Boolean = false)
    fun release()
}

internal sealed interface ResumeInspection {
    data class Active(
        val track: Track,
        val positionMs: Long,
        val hasPrevious: Boolean,
        val hasNext: Boolean,
    ) : ResumeInspection

    data object Unavailable : ResumeInspection
}

/**
 * Serialized, state-validated dispatcher for home-screen widget actions.
 *
 * Re-evaluates party restrictions, remote playback routing, library readiness, and expected track
 * identity at execution time, connecting to [PlaybackService] via Media3 [MediaController] only
 * when a validated local playback command requires it.
 */
class WidgetActionDispatcher internal constructor(
    private val scope: CoroutineScope,
    private val remotePlayback: () -> ConnectPlayback?,
    private val sendRemoteCommand: (String) -> Unit,
    private val isPartyFollowing: () -> Boolean,
    private val isPartyBlocked: () -> Boolean,
    private val isPartyWaiting: () -> Boolean,
    private val authoritativeLibrary: () -> AuthoritativeLibrary,
    private val toggleLike: (Track) -> Unit,
    private val widgetObserver: WidgetPlaybackObserver,
    private val hasInstalledWidgets: () -> Boolean = { true },
    private val sessionClientFactory: suspend () -> WidgetPlaybackSessionClient?,
    private val resumeInspector: suspend () -> ResumeInspection,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val commandTimeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
    private val itemTrackResolver: (MediaItem) -> Track? = { it.track },
    private val eventLogger: (String) -> Unit = { msg -> Log.i(TAG, msg) },
) {
    constructor(
        context: Context,
        connect: DeviceConnect,
        party: PartyMode,
        library: Library,
        widgetObserver: WidgetPlaybackObserver,
        hasInstalledWidgets: () -> Boolean,
        scope: CoroutineScope,
    ) : this(
        scope = scope,
        remotePlayback = { connect.status.value.remote },
        sendRemoteCommand = { action -> connect.command(action) },
        isPartyFollowing = { party.following.value },
        isPartyBlocked = { party.blocked() },
        isPartyWaiting = { party.waiting() },
        authoritativeLibrary = { library.authoritative.value },
        toggleLike = { track -> library.toggleLike(track) },
        widgetObserver = widgetObserver,
        hasInstalledWidgets = hasInstalledWidgets,
        sessionClientFactory = { connectMediaController(context.applicationContext, widgetObserver) },
        resumeInspector = { inspectSavedResume(context.applicationContext) },
    )

    private val commandMutex = Mutex()

    fun dispatch(
        request: ParsedWidgetAction,
        onComplete: () -> Unit = {},
    ) {
        val completed = AtomicBoolean(false)
        val finishOnce = {
            if (completed.compareAndSet(false, true)) {
                onComplete()
            }
        }
        if (!scope.isActive) {
            eventLogger("action=${request.action} exit=cancelled_scope_before_launch")
            finishOnce()
            return
        }
        val job = scope.launch {
            try {
                withTimeoutOrNull(commandTimeoutMs) {
                    commandMutex.withLock {
                        executeLocked(request)
                    }
                } ?: eventLogger("action=${request.action} exit=command_timeout(${commandTimeoutMs}ms)")
            } catch (ce: CancellationException) {
                eventLogger("action=${request.action} exit=coroutine_cancelled")
                throw ce
            } finally {
                finishOnce()
            }
        }
        job.invokeOnCompletion { finishOnce() }
    }

    internal suspend fun executeForTest(request: ParsedWidgetAction): Boolean =
        withTimeoutOrNull(commandTimeoutMs) {
            commandMutex.withLock {
                executeLocked(request)
            }
        } ?: false

    private suspend fun executeLocked(request: ParsedWidgetAction): Boolean {
        if (!hasInstalledWidgets()) {
            eventLogger("action=${request.action} exit=no_installed_widgets")
            return false
        }
        return when (request.action) {
            WidgetAction.TOGGLE_LIKE -> handleToggleLike(request.expectedTrackId)
            WidgetAction.TOGGLE_PLAY_PAUSE,
            WidgetAction.PREVIOUS,
            WidgetAction.NEXT,
            -> handleTransport(request.action, request.expectedTrackId)
        }
    }

    private suspend fun handleToggleLike(expectedTrackId: String): Boolean {
        val library = authoritativeLibrary()
        if (!library.ready) return false

        val track = resolveAuthoritativeTrackForLike(expectedTrackId) ?: return false
        if (track.id != expectedTrackId) return false
        withContext(mainDispatcher) {
            toggleLike(track)
        }
        return true
    }

    private suspend fun resolveAuthoritativeTrackForLike(expectedTrackId: String): Track? {
        val remote = activeRemotePlayback()
        if (remote != null) {
            return remote.track?.takeIf { it.id == expectedTrackId }
        }

        if (widgetObserver.hasAttachedPlayer() && !widgetObserver.initialRestoreSettled.value) {
            widgetObserver.awaitInitialRestoreSettled(commandTimeoutMs)
        }

        return when (val live = widgetObserver.inspectAttachedPlayer()) {
            is WidgetPlaybackObserver.AttachedPlayerInspection.ActiveTrack ->
                live.track?.takeIf { it.id == expectedTrackId }
            WidgetPlaybackObserver.AttachedPlayerInspection.EmptyQueue -> null
            WidgetPlaybackObserver.AttachedPlayerInspection.Detached -> {
                val saved = safeInspectResume()
                (saved as? ResumeInspection.Active)?.track?.takeIf { it.id == expectedTrackId }
            }
        }
    }

    private suspend fun safeInspectResume(): ResumeInspection? = withContext(ioDispatcher) {
        try {
            resumeInspector()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun handleTransport(
        action: WidgetAction,
        expectedTrackId: String,
    ): Boolean {
        val remote = activeRemotePlayback()
        if (remote != null) {
            val handled = handleRemoteTransport(action, expectedTrackId, remote)
            eventLogger("action=$action exit=${if (handled) "remote_handled" else "remote_rejected"}")
            return handled
        }

        if (action != WidgetAction.TOGGLE_PLAY_PAUSE && isPartyBlocked()) {
            eventLogger("action=$action exit=party_blocked")
            return false
        }

        if (!widgetObserver.hasAttachedPlayer()) {
            val saved = safeInspectResume() as? ResumeInspection.Active ?: run {
                eventLogger("action=$action exit=resume_unavailable")
                return false
            }
            if (saved.track.id != expectedTrackId) {
                eventLogger("action=$action exit=resume_track_mismatch")
                return false
            }
            if (!isResumeActionAvailable(action, saved)) {
                eventLogger("action=$action exit=resume_action_unavailable")
                return false
            }
            if (isPartyFollowing()) {
                // Guests cannot initiate cold-start local playback or alter host queue.
                isPartyWaiting()
                eventLogger("action=$action exit=party_guest_cold_start_rejected")
                return false
            }
        } else {
            val live = widgetObserver.inspectAttachedPlayer()
            if (live === WidgetPlaybackObserver.AttachedPlayerInspection.EmptyQueue && widgetObserver.initialRestoreSettled.value) {
                eventLogger("action=$action exit=attached_empty_settled")
                return false
            }
            if (live is WidgetPlaybackObserver.AttachedPlayerInspection.ActiveTrack && live.mediaId != expectedTrackId) {
                eventLogger("action=$action exit=attached_track_mismatch")
                return false
            }
            if (action == WidgetAction.TOGGLE_PLAY_PAUSE && isPartyFollowing()) {
                val livePlaying = (live as? WidgetPlaybackObserver.AttachedPlayerInspection.ActiveTrack)?.playWhenReady == true
                if (!livePlaying && isPartyWaiting()) {
                    eventLogger("action=$action exit=party_waiting_rejected")
                    return false
                }
            }
        }

        val client = try {
            sessionClientFactory()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: run {
            eventLogger("action=$action exit=session_connect_failed")
            return false
        }
        var releaseReason = "incomplete"
        try {
            if (!widgetObserver.awaitInitialRestoreSettled(commandTimeoutMs)) {
                releaseReason = "restore_wait_timeout"
                eventLogger("action=$action exit=$releaseReason")
                return false
            }
            val syncTimeoutMs = minOf(commandTimeoutMs, DEFAULT_CONTROLLER_SYNC_WAIT_MS)
            val synced = client.awaitControllerQueueSynced(
                action = action,
                hasLocalPlayback = { widgetObserver.hasLocalPlayback.value },
                timeoutMs = syncTimeoutMs,
            )
            if (!synced) {
                val itemsNow = withContext(mainDispatcher) { client.player.mediaItemCount }
                releaseReason = "controller_sync_timeout_or_empty(items=$itemsNow,local=${widgetObserver.hasLocalPlayback.value})"
                eventLogger("action=$action exit=$releaseReason")
                return false
            }
            val (outcome, waitForPlaybackStart) = withContext(mainDispatcher) {
                if (!hasInstalledWidgets()) {
                    return@withContext LocalDispatchOutcome.REJECTED to false
                }
                val switchedRemote = activeRemotePlayback()
                if (switchedRemote != null) {
                    val remoteOk = handleRemoteTransport(action, expectedTrackId, switchedRemote)
                    return@withContext (if (remoteOk) LocalDispatchOutcome.HANDLED_REMOTELY else LocalDispatchOutcome.REJECTED) to false
                }
                if (executeLocalPlayerCommand(client.player, action, expectedTrackId)) {
                    val startedPlayback = action == WidgetAction.TOGGLE_PLAY_PAUSE &&
                        (client.player.isPlaying || client.player.playWhenReady)
                    LocalDispatchOutcome.EXECUTED_LOCAL to startedPlayback
                } else {
                    LocalDispatchOutcome.REJECTED to false
                }
            }
            if (outcome == LocalDispatchOutcome.EXECUTED_LOCAL) {
                eventLogger("action=$action executed_local waitStart=$waitForPlaybackStart")
                client.awaitDispatchBarrier(waitForPlaybackStart)
                val endState = withContext(mainDispatcher) {
                    "isPlaying=${client.player.isPlaying},state=${client.player.playbackState}," +
                        "pwr=${client.player.playWhenReady},err=${client.player.playerError != null}," +
                        "owned=${widgetObserver.isPlaybackServiceOwned()}"
                }
                releaseReason = "executed_local($endState)"
            } else {
                releaseReason = outcome.name.lowercase()
            }
            eventLogger("action=$action exit=$releaseReason")
            return outcome != LocalDispatchOutcome.REJECTED
        } catch (ce: CancellationException) {
            releaseReason = "cancelled"
            eventLogger("action=$action exit=cancelled_during_transport")
            throw ce
        } finally {
            withContext(NonCancellable + mainDispatcher) {
                eventLogger("action=$action controller_release reason=$releaseReason")
                runCatching { client.release() }
            }
        }
    }

    private enum class LocalDispatchOutcome {
        EXECUTED_LOCAL,
        HANDLED_REMOTELY,
        REJECTED,
    }

    private fun handleRemoteTransport(
        action: WidgetAction,
        expectedTrackId: String,
        remote: ConnectPlayback,
    ): Boolean {
        val track = remote.track ?: return false
        if (track.id != expectedTrackId) return false
        if (action != WidgetAction.TOGGLE_PLAY_PAUSE && isPartyBlocked()) return false
        val queue = remote.queue.ifEmpty { listOf(track) }
        val index = remote.index.toInt().coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        val command = when (action) {
            WidgetAction.TOGGLE_PLAY_PAUSE -> "toggle"
            WidgetAction.PREVIOUS -> if (index > 0) "previous" else return false
            WidgetAction.NEXT -> if (index < queue.size - 1) "next" else return false
            WidgetAction.TOGGLE_LIKE -> return false
        }
        sendRemoteCommand(command)
        return true
    }

    private fun executeLocalPlayerCommand(
        player: Player,
        action: WidgetAction,
        expectedTrackId: String,
    ): Boolean {
        if (player.mediaItemCount == 0) return false
        val item = player.currentMediaItem ?: return false
        val currentTrackId = itemTrackResolver(item)?.id ?: item.mediaId
        if (currentTrackId != expectedTrackId) return false

        if (action != WidgetAction.TOGGLE_PLAY_PAUSE && isPartyBlocked()) return false
        if (action == WidgetAction.TOGGLE_PLAY_PAUSE && isPartyFollowing()) {
            val activeOrPlaying = player.isPlaying || player.playWhenReady
            if (!activeOrPlaying && isPartyWaiting()) return false
        }

        return when (action) {
            WidgetAction.TOGGLE_PLAY_PAUSE -> {
                LocalPlaybackCommands.toggle(player)
                true
            }
            WidgetAction.PREVIOUS -> {
                LocalPlaybackCommands.previous(player, restartIfWithinTrack = false)
            }
            WidgetAction.NEXT -> {
                LocalPlaybackCommands.next(player)
            }
            WidgetAction.TOGGLE_LIKE -> false
        }
    }

    private fun activeRemotePlayback(): ConnectPlayback? =
        if (isPartyFollowing()) null else remotePlayback()?.takeIf { it.track != null }

    private fun isResumeActionAvailable(action: WidgetAction, saved: ResumeInspection.Active): Boolean = when (action) {
        WidgetAction.TOGGLE_PLAY_PAUSE -> true
        WidgetAction.PREVIOUS -> saved.hasPrevious || saved.positionMs > LocalPlaybackCommands.PREVIOUS_RESTART_THRESHOLD_MS
        WidgetAction.NEXT -> saved.hasNext
        WidgetAction.TOGGLE_LIKE -> true
    }

    private class Media3SessionClient(
        private val controller: MediaController,
        private val mainDispatcher: CoroutineDispatcher,
        private val playbackStartWaitMs: Long,
        private val awaitServiceOwnership: suspend (Long) -> Boolean,
    ) : WidgetPlaybackSessionClient {
        override val player: Player get() = controller

        override suspend fun awaitControllerQueueSynced(
            action: WidgetAction,
            hasLocalPlayback: () -> Boolean,
            timeoutMs: Long,
        ): Boolean = Companion.awaitControllerQueueSynced(
            player = controller,
            action = action,
            mainDispatcher = mainDispatcher,
            hasLocalPlayback = hasLocalPlayback,
            timeoutMs = timeoutMs,
        )

        override suspend fun awaitDispatchBarrier(waitForPlaybackStart: Boolean) {
            if (waitForPlaybackStart) {
                awaitPlaybackStartAndOwnership(
                    player = controller,
                    mainDispatcher = mainDispatcher,
                    awaitServiceOwnership = awaitServiceOwnership,
                    timeoutMs = playbackStartWaitMs,
                )
            }
            val handler = Handler(controller.applicationLooper)
            awaitLooperPass(handler)
            awaitLooperPass(handler)
        }

        override fun release() {
            controller.release()
        }

        private suspend fun awaitLooperPass(handler: Handler) {
            suspendCancellableCoroutine { continuation ->
                if (!handler.post { if (continuation.isActive) continuation.resume(Unit) }) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    internal companion object {
        private const val TAG = "WidgetActionDispatcher"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 5_000L
        const val DEFAULT_CONTROLLER_SYNC_WAIT_MS = 2_000L
        const val DEFAULT_PLAYBACK_START_WAIT_MS = 3_500L

        internal suspend fun awaitControllerQueueSynced(
            player: Player,
            action: WidgetAction,
            mainDispatcher: CoroutineDispatcher,
            hasLocalPlayback: () -> Boolean,
            timeoutMs: Long = DEFAULT_CONTROLLER_SYNC_WAIT_MS,
        ): Boolean {
            val readyNow = withContext(mainDispatcher) { isControllerQueueSynced(player, action) }
            if (readyNow) return true
            if (!hasLocalPlayback()) return false
            val synced = withTimeoutOrNull(timeoutMs) {
                withContext(mainDispatcher) {
                    if (isControllerQueueSynced(player, action)) return@withContext true
                    suspendCancellableCoroutine<Boolean> { continuation ->
                        val appHandler = Handler(player.applicationLooper)
                        val listener = object : Player.Listener {
                            override fun onEvents(p: Player, events: Player.Events) {
                                if (isControllerQueueSynced(p, action) && continuation.isActive) {
                                    player.removeListener(this)
                                    continuation.resume(true)
                                }
                            }
                        }
                        player.addListener(listener)
                        continuation.invokeOnCancellation {
                            if (Looper.myLooper() == player.applicationLooper) {
                                player.removeListener(listener)
                            } else {
                                appHandler.post { player.removeListener(listener) }
                            }
                        }
                        if (isControllerQueueSynced(player, action) && continuation.isActive) {
                            player.removeListener(listener)
                            continuation.resume(true)
                        }
                    }
                }
            }
            return synced == true
        }

        private fun isControllerQueueSynced(player: Player, action: WidgetAction): Boolean {
            if (player.mediaItemCount == 0 || player.currentMediaItem == null) return false
            return when (action) {
                WidgetAction.TOGGLE_PLAY_PAUSE -> player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)
                WidgetAction.PREVIOUS,
                WidgetAction.NEXT,
                -> player.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                WidgetAction.TOGGLE_LIKE -> true
            }
        }

        internal suspend fun awaitPlaybackStartAndOwnership(
            player: Player,
            mainDispatcher: CoroutineDispatcher,
            awaitServiceOwnership: suspend (Long) -> Boolean,
            timeoutMs: Long = DEFAULT_PLAYBACK_START_WAIT_MS,
        ): Boolean {
            val startedMs = SystemClock.uptimeMillis()
            withTimeoutOrNull(timeoutMs) {
                withContext(mainDispatcher) {
                    if (isPlaybackStartSettled(player)) return@withContext
                    suspendCancellableCoroutine<Unit> { continuation ->
                        val appHandler = Handler(player.applicationLooper)
                        val listener = object : Player.Listener {
                            override fun onEvents(p: Player, events: Player.Events) {
                                if (isPlaybackStartSettled(p) && continuation.isActive) {
                                    player.removeListener(this)
                                    continuation.resume(Unit)
                                }
                            }
                        }
                        player.addListener(listener)
                        continuation.invokeOnCancellation {
                            if (Looper.myLooper() == player.applicationLooper) {
                                player.removeListener(listener)
                            } else {
                                appHandler.post { player.removeListener(listener) }
                            }
                        }
                        if (isPlaybackStartSettled(player) && continuation.isActive) {
                            player.removeListener(listener)
                            continuation.resume(Unit)
                        }
                    }
                }
            }
            val shouldAwaitOwnership = withContext(mainDispatcher) {
                player.isPlaying && player.playerError == null
            }
            if (!shouldAwaitOwnership) return false
            val elapsedMs = (SystemClock.uptimeMillis() - startedMs).coerceAtLeast(0L)
            val remainingMs = (timeoutMs - elapsedMs).coerceAtLeast(1L)
            return awaitServiceOwnership(remainingMs)
        }

        private fun isPlaybackStartSettled(player: Player): Boolean =
            player.isPlaying ||
                player.playerError != null ||
                player.playbackState == Player.STATE_ENDED

        private suspend fun connectMediaController(
            context: Context,
            widgetObserver: WidgetPlaybackObserver,
        ): WidgetPlaybackSessionClient? {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            val controller = try {
                future.await()
            } catch (t: Throwable) {
                if (future.isDone && !future.isCancelled) {
                    runCatching { future.get().release() }
                }
                throw t
            }
            return Media3SessionClient(
                controller = controller,
                mainDispatcher = Dispatchers.Main,
                playbackStartWaitMs = DEFAULT_PLAYBACK_START_WAIT_MS,
                awaitServiceOwnership = { remainingMs ->
                    widgetObserver.awaitPlaybackServiceOwnership(remainingMs)
                },
            )
        }

        private fun inspectSavedResume(context: Context): ResumeInspection {
            if (WidgetStateStore(context).isClearedByEmpty()) return ResumeInspection.Unavailable
            val outcome = ResumeQueue.loadOutcome(context)
            val saved = (outcome as? ResumeLoadOutcome.Loaded)?.queue ?: return ResumeInspection.Unavailable
            val item = saved.items.getOrNull(saved.index) ?: return ResumeInspection.Unavailable
            return ResumeInspection.Active(
                track = item.track,
                positionMs = saved.positionMs,
                hasPrevious = saved.index > 0,
                hasNext = saved.index < saved.items.lastIndex,
            )
        }
    }
}
