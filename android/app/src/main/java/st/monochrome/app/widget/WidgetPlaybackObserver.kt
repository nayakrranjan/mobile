package st.monochrome.app.widget

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import st.monochrome.app.data.Library
import st.monochrome.app.data.Track
import st.monochrome.app.data.artistLine
import st.monochrome.app.data.cover
import st.monochrome.app.data.likedIds
import st.monochrome.app.playback.DeviceConnect
import st.monochrome.app.playback.PartyMode
import st.monochrome.app.playback.ResumeQueue
import st.monochrome.app.playback.track
import st.monochrome.core.ConnectPlayback
import st.monochrome.core.CustomCoversState

data class WidgetTrackSnapshot(
    val trackId: String,
    val albumId: String?,
    val title: String,
    val artist: String,
    val artworkUri: String?,
    val isPlaying: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
)

sealed interface LocalPlayerSnapshot {
    data object Empty : LocalPlayerSnapshot
    data class Active(val track: WidgetTrackSnapshot) : LocalPlayerSnapshot
}

data class RemotePlaybackSnapshot(
    val track: WidgetTrackSnapshot,
)

data class LibraryAuthoritativeSnapshot(
    val likedIds: Set<String>,
    val ready: Boolean,
)

data class WidgetRenderedState(
    val displayState: WidgetDisplayState,
    val artwork: WidgetArtworkResult,
)

/**
 * Pure JVM state selector combining local playback, remote/Cast playback, party-following rules,
 * library favourite status, and cold-start fallback snapshots.
 */
internal object WidgetStateAggregator {

    fun select(
        local: LocalPlayerSnapshot?,
        remote: RemotePlaybackSnapshot?,
        partyFollowing: Boolean,
        resumeFallback: WidgetTrackSnapshot?,
        likedIds: Set<String>,
        libraryReady: Boolean,
    ): WidgetDisplayState {
        // Remote/Cast takes precedence only when an active remote track exists and user is not following a party host.
        if (remote != null && !partyFollowing) {
            return buildActiveState(
                track = remote.track,
                source = WidgetPlaybackSource.REMOTE,
                likedIds = likedIds,
                libraryReady = libraryReady,
            )
        }

        return when (local) {
            is LocalPlayerSnapshot.Active -> buildActiveState(
                track = local.track,
                source = WidgetPlaybackSource.LOCAL,
                likedIds = likedIds,
                libraryReady = libraryReady,
            )
            LocalPlayerSnapshot.Empty -> WidgetDisplayState.EMPTY
            null -> {
                if (resumeFallback == null) {
                    WidgetDisplayState.EMPTY
                } else {
                    buildActiveState(
                        track = resumeFallback.copy(isPlaying = false),
                        source = WidgetPlaybackSource.RESUME,
                        likedIds = likedIds,
                        libraryReady = libraryReady,
                    )
                }
            }
        }
    }

    private fun buildActiveState(
        track: WidgetTrackSnapshot,
        source: WidgetPlaybackSource,
        likedIds: Set<String>,
        libraryReady: Boolean,
    ): WidgetDisplayState {
        val likeKnown = libraryReady
        val liked = likeKnown && track.trackId in likedIds
        return WidgetDisplayState(
            trackId = track.trackId,
            albumId = track.albumId,
            title = track.title,
            artist = track.artist,
            artworkUri = track.artworkUri,
            isPlaying = track.isPlaying,
            isLiked = liked,
            isLikeKnown = likeKnown,
            hasPrevious = track.hasPrevious,
            hasNext = track.hasNext,
            source = source,
        )
    }
}

internal data class ArtworkCacheKey(
    val trackId: String?,
    val albumId: String?,
    val artworkUri: String?,
    val customCovers: CustomCoversState,
)

/**
 * Application-scoped coordinator that aggregates local PlaybackService state, DeviceConnect/Cast
 * remote playback, PartyMode following state, Library favourites, and cold-start fallback state.
 *
 * Remains idle when no home-screen widgets are installed ([setWidgetsPresent]).
 */
class WidgetPlaybackObserver internal constructor(
    private val scope: CoroutineScope,
    private val remotePlaybackFlow: Flow<RemotePlaybackSnapshot?>,
    private val partyFollowingFlow: Flow<Boolean>,
    private val libraryFlow: Flow<LibraryAuthoritativeSnapshot>,
    private val customCoversFlow: Flow<CustomCoversState>,
    private val artworkLoader: suspend (artworkUri: String?, trackId: String?, albumId: String?) -> WidgetArtworkResult,
    private val resumeLoader: suspend () -> WidgetTrackSnapshot?,
    private val snapshotWriter: suspend (state: WidgetDisplayState?, clearedByEmpty: Boolean) -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coalesceDelayMs: Long = DEFAULT_COALESCE_MS,
    private val itemTrackResolver: (MediaItem) -> Track? = { it.track },
) {
    constructor(
        context: Context,
        connect: DeviceConnect,
        party: PartyMode,
        library: Library,
        customCoversFlow: Flow<CustomCoversState>,
        scope: CoroutineScope,
    ) : this(
        scope = scope,
        remotePlaybackFlow = connect.status.map { it.remote?.toRemoteSnapshot() },
        partyFollowingFlow = party.following,
        libraryFlow = library.authoritative.map { LibraryAuthoritativeSnapshot(it.state.likedIds, it.ready) },
        customCoversFlow = customCoversFlow,
        artworkLoader = createArtworkLoader(WidgetArtworkLoader(context)),
        resumeLoader = { loadResumeFallback(context) },
        snapshotWriter = { state, clearedByEmpty -> persistSnapshot(context, state, clearedByEmpty) },
    )

    private data class PersistWrite(val state: WidgetDisplayState, val key: String)
    private data class PersistStep(val state: WidgetDisplayState?, val key: String, val clearedByEmpty: Boolean)
    private data class LocalObservationState(
        val local: LocalPlayerSnapshot? = null,
        val resumeFallback: WidgetTrackSnapshot? = null,
        val clearedByLiveEmpty: Boolean = false,
        val resumeSettled: Boolean = false,
    )

    private val _widgetsPresent = MutableStateFlow(false)
    val widgetsPresent: StateFlow<Boolean> = _widgetsPresent.asStateFlow()

    private val _localState = MutableStateFlow(LocalObservationState())
    private val _renderedState = MutableStateFlow<WidgetRenderedState?>(null)
    val renderedState: StateFlow<WidgetRenderedState?> = _renderedState.asStateFlow()

    enum class InitialRestoreOutcome {
        RESTORED,
        ABSENT,
        FAILED,
    }

    sealed interface AttachedPlayerInspection {
        data object Detached : AttachedPlayerInspection
        data object EmptyQueue : AttachedPlayerInspection
        data class ActiveTrack(
            val track: Track?,
            val mediaId: String,
            val playWhenReady: Boolean,
        ) : AttachedPlayerInspection
    }

    // Player lifecycle state protected by lifecycleLock + monotonic lifecycleGeneration.
    private val lifecycleLock = Any()
    private var lifecycleGeneration = 0L
    private var awaitingRestoreGeneration = 0L
    private var activePlayer: Player? = null
    private var registeredPlayer: Player? = null
    private var registeredListener: Player.Listener? = null
    private var released = false
    private var initialRestoreDeferred: CompletableDeferred<Boolean>? = null
    private val _initialRestoreSettled = MutableStateFlow(true)
    val initialRestoreSettled: StateFlow<Boolean> = _initialRestoreSettled.asStateFlow()
    private val _hasLocalPlayback = MutableStateFlow(false)
    val hasLocalPlayback: StateFlow<Boolean> = _hasLocalPlayback.asStateFlow()
    private var serviceStartedForPlayer = false
    private var serviceStartedDeferred: CompletableDeferred<Boolean>? = null

    private data class OwnershipWaitState(
        val released: Boolean,
        val player: Player?,
        val started: Boolean,
        val deferred: CompletableDeferred<Boolean>?,
    )

    // Observation & persistence state confined to scope / persistLock.
    private var observationJob: Job? = null
    private var persistWorkerJob: Job? = null
    private val persistLock = Any()
    private val persistSignal = Channel<Unit>(Channel.CONFLATED)
    private var pendingClearEmpty = false
    private var pendingWrite: PersistWrite? = null
    private var lastPersistedKey: String? = null

    private var resumeLoadJob: Job? = null
    private var resumeGeneration = 0L
    private var resumeLoaded = false

    private var latestDisplayState: WidgetDisplayState = WidgetDisplayState.EMPTY
    private var artworkJob: Job? = null
    private var artworkGeneration = 0L
    private var currentArtworkKey: ArtworkCacheKey? = null
    private var lastArtworkResult: WidgetArtworkResult = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)

    private var renderSink: ((WidgetRenderedState) -> Unit)? = null

    init {
        startPersistenceWorker()
        startObservation()
    }

    fun setWidgetsPresent(present: Boolean) {
        if (_widgetsPresent.value == present) return
        _widgetsPresent.value = present
        if (present) {
            when (val local = _localState.value.local) {
                is LocalPlayerSnapshot.Active -> {
                    val paused = local.track.copy(isPlaying = false)
                    resumeLoaded = true
                    _localState.update { state ->
                        if (state.local is LocalPlayerSnapshot.Active) {
                            state.copy(resumeFallback = paused, clearedByLiveEmpty = false, resumeSettled = true)
                        } else {
                            state.copy(resumeSettled = true)
                        }
                    }
                    enqueueLocalWrite(local.track)
                }
                LocalPlayerSnapshot.Empty -> {
                    resumeLoaded = true
                    _localState.update { it.copy(resumeSettled = true) }
                    enqueueLocalEmptyInvalidation()
                }
                null -> ensureResumeLoaded()
            }
        } else {
            resumeGeneration++
            resumeLoadJob?.cancel()
            resumeLoadJob = null
            resumeLoaded = false
            _localState.update { it.copy(resumeFallback = null, resumeSettled = false) }
            artworkGeneration++
            artworkJob?.cancel()
            artworkJob = null
            currentArtworkKey = null
            lastArtworkResult = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
            latestDisplayState = WidgetDisplayState.EMPTY
            _renderedState.value = null
        }
    }

    fun setRenderSink(sink: ((WidgetRenderedState) -> Unit)?) {
        renderSink = sink
        if (sink != null) {
            _renderedState.value?.let(sink)
        }
    }

    fun attachPlayer(player: Player, awaitInitialRestore: Boolean = false) {
        var replacedDeferred: CompletableDeferred<Boolean>? = null
        var immediateCompleteDeferred: CompletableDeferred<Boolean>? = null
        var replacedServiceDeferred: CompletableDeferred<Boolean>? = null
        val attachGen = synchronized(lifecycleLock) {
            if (released) return
            if (activePlayer === player) {
                if (!awaitInitialRestore) {
                    awaitingRestoreGeneration = 0L
                    immediateCompleteDeferred = initialRestoreDeferred
                    initialRestoreDeferred = null
                    _initialRestoreSettled.value = true
                }
                lifecycleGeneration
            } else {
                activePlayer = player
                val nextGen = ++lifecycleGeneration
                replacedDeferred = initialRestoreDeferred
                replacedServiceDeferred = serviceStartedDeferred
                serviceStartedForPlayer = false
                serviceStartedDeferred = CompletableDeferred()
                if (awaitInitialRestore) {
                    awaitingRestoreGeneration = nextGen
                    initialRestoreDeferred = CompletableDeferred()
                    _initialRestoreSettled.value = false
                } else {
                    awaitingRestoreGeneration = 0L
                    initialRestoreDeferred = null
                    _initialRestoreSettled.value = true
                }
                nextGen
            }
        }
        replacedDeferred?.complete(false)
        replacedServiceDeferred?.complete(false)
        immediateCompleteDeferred?.complete(true)
        runOnPlayerLooper(player) {
            var prevToDetach: Pair<Player, Player.Listener>? = null
            val listenerToAdd: Player.Listener?
            synchronized(lifecycleLock) {
                if (released || activePlayer !== player || lifecycleGeneration != attachGen) return@runOnPlayerLooper
                if (registeredPlayer === player) {
                    listenerToAdd = null
                } else {
                    if (registeredPlayer != null && registeredListener != null) {
                        prevToDetach = registeredPlayer!! to registeredListener!!
                    }
                    val listener = createPlayerListener(player)
                    registeredPlayer = player
                    registeredListener = listener
                    listenerToAdd = listener
                }
            }
            prevToDetach?.let { (oldPlayer, oldListener) ->
                runOnPlayerLooper(oldPlayer) { oldPlayer.removeListener(oldListener) }
            }
            if (listenerToAdd != null) {
                player.addListener(listenerToAdd)
            }
            val stillValid = synchronized(lifecycleLock) {
                !released && activePlayer === player && registeredPlayer === player && lifecycleGeneration == attachGen
            }
            if (stillValid) {
                syncFromPlayer(player, attachGen)
            }
        }
    }

    /**
     * Signals that [PlaybackService] finished its initial startup resume restoration attempt.
     *
     * - [InitialRestoreOutcome.RESTORED] or [InitialRestoreOutcome.ABSENT] clears transient
     *   startup suppression and applies the current player state.
     * - [InitialRestoreOutcome.FAILED] preserves any valid persisted snapshot without marking
     *   the queue cleared until a subsequent active queue appears and is later emptied.
     */
    fun completeInitialRestore(player: Player, outcome: InitialRestoreOutcome) {
        runOnPlayerLooper(player) {
            var completedDeferred: CompletableDeferred<Boolean>? = null
            val shouldApply = synchronized(lifecycleLock) {
                if (released || activePlayer !== player || registeredPlayer !== player) {
                    false
                } else {
                    completedDeferred = initialRestoreDeferred
                    initialRestoreDeferred = null
                    _initialRestoreSettled.value = true
                    when (outcome) {
                        InitialRestoreOutcome.RESTORED,
                        InitialRestoreOutcome.ABSENT -> {
                            awaitingRestoreGeneration = 0L
                            true
                        }
                        InitialRestoreOutcome.FAILED -> {
                            // Keep awaitingRestoreGeneration armed while empty so stray init events
                            // do not wipe a persisted widget snapshot; real playback clears it.
                            true
                        }
                    }
                }
            }
            completedDeferred?.complete(true)
            if (shouldApply) {
                applyPlayerSnapshot(player)
            }
        }
    }

    fun hasAttachedPlayer(): Boolean = synchronized(lifecycleLock) {
        !released && activePlayer != null
    }

    suspend fun awaitInitialRestoreSettled(timeoutMs: Long = 3_000L): Boolean {
        val (isReleased, player, deferred) = synchronized(lifecycleLock) {
            Triple(released, activePlayer, initialRestoreDeferred)
        }
        if (isReleased || player == null) return false
        if (deferred == null) return true
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    suspend fun inspectAttachedPlayer(): AttachedPlayerInspection {
        val player = synchronized(lifecycleLock) {
            if (released) null else activePlayer
        } ?: return AttachedPlayerInspection.Detached
        return readOnPlayerLooper(player) { p ->
            val stillAttached = synchronized(lifecycleLock) { !released && activePlayer === p }
            if (!stillAttached) {
                AttachedPlayerInspection.Detached
            } else if (p.mediaItemCount == 0) {
                AttachedPlayerInspection.EmptyQueue
            } else {
                val item = p.currentMediaItem
                if (item == null) {
                    AttachedPlayerInspection.EmptyQueue
                } else {
                    val resolvedTrack = itemTrackResolver(item)
                    AttachedPlayerInspection.ActiveTrack(
                        track = resolvedTrack,
                        mediaId = resolvedTrack?.id ?: item.mediaId,
                        playWhenReady = p.isPlaying || p.playWhenReady,
                    )
                }
            }
        } ?: AttachedPlayerInspection.Detached
    }

    fun markPlaybackServiceStarted(player: Player) {
        val deferred = synchronized(lifecycleLock) {
            if (released || activePlayer !== player) {
                null
            } else {
                serviceStartedForPlayer = true
                val d = serviceStartedDeferred
                serviceStartedDeferred = null
                d
            }
        }
        deferred?.complete(true)
    }

    fun isPlaybackServiceOwned(): Boolean = synchronized(lifecycleLock) {
        !released && activePlayer != null && serviceStartedForPlayer
    }

    suspend fun awaitPlaybackServiceOwnership(timeoutMs: Long = 3_500L): Boolean {
        val snapshot = synchronized(lifecycleLock) {
            OwnershipWaitState(released, activePlayer, serviceStartedForPlayer, serviceStartedDeferred)
        }
        if (snapshot.released || snapshot.player == null) return false
        if (snapshot.started) return true
        val waitDeferred = snapshot.deferred ?: return false
        return withTimeoutOrNull(timeoutMs) { waitDeferred.await() } ?: false
    }

    fun detachPlayer(player: Player) {
        var settledDeferred: CompletableDeferred<Boolean>? = null
        var serviceDeferred: CompletableDeferred<Boolean>? = null
        val toDetach = synchronized(lifecycleLock) {
            if (activePlayer !== player && registeredPlayer !== player) return
            if (activePlayer === player) {
                activePlayer = null
                awaitingRestoreGeneration = 0L
                lifecycleGeneration++
                settledDeferred = initialRestoreDeferred
                initialRestoreDeferred = null
                _initialRestoreSettled.value = true
                serviceStartedForPlayer = false
                serviceDeferred = serviceStartedDeferred
                serviceStartedDeferred = null
            }
            if (registeredPlayer === player && registeredListener != null) {
                val pair = player to registeredListener!!
                registeredPlayer = null
                registeredListener = null
                pair
            } else {
                null
            }
        }
        settledDeferred?.complete(false)
        serviceDeferred?.complete(false)
        _hasLocalPlayback.value = false
        _localState.update { it.copy(local = null) }
        toDetach?.let { (p, listener) ->
            runOnPlayerLooper(p) { p.removeListener(listener) }
        }
    }

    fun release() {
        var settledDeferred: CompletableDeferred<Boolean>? = null
        var serviceDeferred: CompletableDeferred<Boolean>? = null
        val toDetach = synchronized(lifecycleLock) {
            released = true
            activePlayer = null
            awaitingRestoreGeneration = 0L
            lifecycleGeneration++
            settledDeferred = initialRestoreDeferred
            initialRestoreDeferred = null
            _initialRestoreSettled.value = true
            serviceStartedForPlayer = false
            serviceDeferred = serviceStartedDeferred
            serviceStartedDeferred = null
            if (registeredPlayer != null && registeredListener != null) {
                val pair = registeredPlayer!! to registeredListener!!
                registeredPlayer = null
                registeredListener = null
                pair
            } else {
                null
            }
        }
        settledDeferred?.complete(false)
        serviceDeferred?.complete(false)
        toDetach?.let { (p, listener) ->
            runOnPlayerLooper(p) { p.removeListener(listener) }
        }
        _hasLocalPlayback.value = false
        _localState.value = LocalObservationState()
        artworkGeneration++
        artworkJob?.cancel()
        artworkJob = null
        resumeGeneration++
        resumeLoadJob?.cancel()
        resumeLoadJob = null
        observationJob?.cancel()
        observationJob = null
        synchronized(persistLock) {
            pendingClearEmpty = false
            pendingWrite = null
        }
        persistSignal.close()
        persistWorkerJob?.cancel()
        persistWorkerJob = null
        renderSink = null
    }

    private fun createPlayerListener(player: Player): Player.Listener = object : Player.Listener {
        override fun onEvents(p: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_PLAYER_ERROR,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                )
            ) {
                syncFromPlayerIfListenerCurrent(player, this)
            }
        }
    }

    private suspend fun <T> readOnPlayerLooper(player: Player, block: (Player) -> T): T? {
        val looper = player.applicationLooper
        if (Looper.myLooper() == looper) {
            return block(player)
        }
        return suspendCancellableCoroutine { continuation ->
            val posted = Handler(looper).post {
                if (!continuation.isActive) return@post
                continuation.resume(block(player))
            }
            if (!posted && continuation.isActive) {
                continuation.resume(null)
            }
        }
    }

    private fun runOnPlayerLooper(player: Player, block: () -> Unit) {
        val looper = player.applicationLooper
        if (Looper.myLooper() == looper) {
            block()
        } else {
            Handler(looper).post(block)
        }
    }

    private fun syncFromPlayer(player: Player, attachGen: Long) {
        val stillAttached = synchronized(lifecycleLock) {
            !released && activePlayer === player && registeredPlayer === player && lifecycleGeneration == attachGen
        }
        if (!stillAttached) return
        applyPlayerSnapshot(player)
    }

    private fun syncFromPlayerIfListenerCurrent(player: Player, listener: Player.Listener) {
        val stillAttached = synchronized(lifecycleLock) {
            !released && activePlayer === player && registeredPlayer === player && registeredListener === listener
        }
        if (!stillAttached) return
        applyPlayerSnapshot(player)
    }

    private fun applyPlayerSnapshot(player: Player) {
        val snapshot = readPlayerSnapshot(player)
        when (snapshot) {
            is LocalPlayerSnapshot.Active -> {
                var settledDeferred: CompletableDeferred<Boolean>? = null
                synchronized(lifecycleLock) {
                    if (activePlayer === player) {
                        awaitingRestoreGeneration = 0L
                        settledDeferred = initialRestoreDeferred
                        initialRestoreDeferred = null
                        _initialRestoreSettled.value = true
                    }
                }
                settledDeferred?.complete(true)
                resumeGeneration++
                resumeLoadJob?.cancel()
                resumeLoadJob = null
                val widgetsActive = _widgetsPresent.value
                if (widgetsActive) {
                    resumeLoaded = true
                }
                _hasLocalPlayback.value = true
                _localState.value = LocalObservationState(
                    local = snapshot,
                    resumeFallback = if (widgetsActive) snapshot.track.copy(isPlaying = false) else null,
                    clearedByLiveEmpty = false,
                    resumeSettled = true,
                )
                if (widgetsActive) {
                    enqueueLocalWrite(snapshot.track)
                }
            }
            LocalPlayerSnapshot.Empty -> {
                val suppressingInitialEmpty = synchronized(lifecycleLock) {
                    activePlayer === player && awaitingRestoreGeneration == lifecycleGeneration && lifecycleGeneration != 0L
                }
                if (suppressingInitialEmpty) {
                    if (_widgetsPresent.value) {
                        ensureResumeLoaded()
                    }
                    return
                }
                resumeGeneration++
                resumeLoadJob?.cancel()
                resumeLoadJob = null
                resumeLoaded = true
                _hasLocalPlayback.value = false
                _localState.value = LocalObservationState(
                    local = LocalPlayerSnapshot.Empty,
                    resumeFallback = null,
                    clearedByLiveEmpty = true,
                    resumeSettled = true,
                )
                if (_widgetsPresent.value) {
                    enqueueLocalEmptyInvalidation()
                }
            }
        }
    }

    private fun ensureResumeLoaded() {
        val current = _localState.value
        if (current.clearedByLiveEmpty || current.local != null || resumeLoaded || resumeLoadJob?.isActive == true) return
        val gen = resumeGeneration
        resumeLoadJob = scope.launch {
            val loaded = withContext(ioDispatcher) { runCatching { resumeLoader() }.getOrNull() }
            if (gen != resumeGeneration) return@launch
            var shouldReturn = false
            _localState.update { state ->
                if (state.clearedByLiveEmpty) {
                    shouldReturn = true
                    state.copy(resumeSettled = true)
                } else {
                    resumeLoaded = true
                    if (state.local == null && state.resumeFallback == null) {
                        state.copy(resumeFallback = loaded, resumeSettled = true)
                    } else {
                        state.copy(resumeSettled = true)
                    }
                }
            }
            if (shouldReturn) return@launch
        }
    }

    private fun startPersistenceWorker() {
        persistWorkerJob?.cancel()
        persistWorkerJob = scope.launch {
            while (isActive) {
                persistSignal.receiveCatching().getOrNull() ?: break
                while (isActive) {
                    val step = synchronized(persistLock) {
                        when {
                            pendingClearEmpty -> {
                                pendingClearEmpty = false
                                if (lastPersistedKey == CLEARED_EMPTY_KEY) {
                                    SKIP_STEP
                                } else {
                                    PersistStep(state = null, key = CLEARED_EMPTY_KEY, clearedByEmpty = true)
                                }
                            }
                            pendingWrite != null -> {
                                val write = pendingWrite!!
                                pendingWrite = null
                                if (write.key == lastPersistedKey) {
                                    SKIP_STEP
                                } else {
                                    PersistStep(state = write.state, key = write.key, clearedByEmpty = false)
                                }
                            }
                            else -> null
                        }
                    } ?: break

                    if (step === SKIP_STEP) continue
                    val ok = withContext(ioDispatcher + NonCancellable) {
                        try {
                            snapshotWriter(step.state, step.clearedByEmpty)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (ok) {
                        synchronized(persistLock) {
                            lastPersistedKey = step.key
                        }
                    }
                }
            }
        }
    }

    private fun startObservation() {
        observationJob?.cancel()
        observationJob = scope.launch {
            _widgetsPresent
                .flatMapLatest { present ->
                    if (!present) {
                        emptyFlow()
                    } else {
                        combine(
                            _localState,
                            remotePlaybackFlow,
                            partyFollowingFlow,
                            libraryFlow,
                            customCoversFlow,
                        ) { localState, remoteSnapshot, following, library, covers ->
                            val waitingInitialResume =
                                localState.local == null &&
                                    remoteSnapshot == null &&
                                    !localState.clearedByLiveEmpty &&
                                    !localState.resumeSettled
                            if (waitingInitialResume) {
                                null
                            } else {
                                val displayState = WidgetStateAggregator.select(
                                    local = localState.local,
                                    remote = remoteSnapshot,
                                    partyFollowing = following,
                                    resumeFallback = if (localState.clearedByLiveEmpty) null else localState.resumeFallback,
                                    likedIds = library.likedIds,
                                    libraryReady = library.ready,
                                )
                                displayState to covers
                            }
                        }
                            .filterNotNull()
                            .distinctUntilChangedBy { (state, covers) -> state.coalescingKey() to covers }
                    }
                }
                .collectLatest { (state, covers) ->
                    if (coalesceDelayMs > 0L) {
                        delay(coalesceDelayMs)
                    }
                    publishState(state, covers)
                }
        }
    }

    private fun publishState(state: WidgetDisplayState, customCovers: CustomCoversState) {
        latestDisplayState = state

        if (!state.isActive) {
            artworkGeneration++
            artworkJob?.cancel()
            artworkJob = null
            currentArtworkKey = null
            lastArtworkResult = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
            emitRendered(WidgetRenderedState(state, lastArtworkResult))
            return
        }

        val artKey = ArtworkCacheKey(
            trackId = state.trackId,
            albumId = state.albumId,
            artworkUri = state.artworkUri,
            customCovers = customCovers,
        )
        val bitmapAlive = lastArtworkResult.bitmap?.let { !it.isRecycled } ?: true
        if (artKey == currentArtworkKey && bitmapAlive) {
            // Same artwork key: emit immediately with current placeholder/cached artwork without cancelling in-flight load.
            emitRendered(WidgetRenderedState(state, lastArtworkResult))
            return
        }

        artworkJob?.cancel()
        val gen = ++artworkGeneration
        currentArtworkKey = artKey
        lastArtworkResult = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
        // Immediately drop previous-track artwork and publish new track metadata/controls.
        emitRendered(WidgetRenderedState(state, lastArtworkResult))

        artworkJob = scope.launch {
            val loaded = try {
                artworkLoader(state.artworkUri, state.trackId, state.albumId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!isActive || !_widgetsPresent.value || gen != artworkGeneration || artKey != currentArtworkKey) {
                return@launch
            }
            if (
                loaded != null &&
                (
                    loaded.bitmap !== lastArtworkResult.bitmap ||
                        loaded.palette != lastArtworkResult.palette
                    )
            ) {
                lastArtworkResult = loaded
                emitRendered(WidgetRenderedState(latestDisplayState, loaded))
            }
        }
    }

    private fun enqueueLocalWrite(track: WidgetTrackSnapshot) {
        val state = WidgetDisplayState(
            trackId = track.trackId,
            albumId = track.albumId,
            title = track.title,
            artist = track.artist,
            artworkUri = track.artworkUri,
            isPlaying = false,
            isLiked = false,
            isLikeKnown = false,
            hasPrevious = track.hasPrevious,
            hasNext = track.hasNext,
            source = WidgetPlaybackSource.LOCAL,
        )
        val key = "W:${track.trackId}|${track.albumId}|${track.title}|${track.artist}|${track.artworkUri}|${track.hasPrevious}|${track.hasNext}"
        synchronized(persistLock) {
            pendingWrite = PersistWrite(state, key)
            persistSignal.trySend(Unit)
        }
    }

    private fun enqueueLocalEmptyInvalidation() {
        synchronized(persistLock) {
            pendingWrite = null
            pendingClearEmpty = true
            persistSignal.trySend(Unit)
        }
    }

    private fun emitRendered(rendered: WidgetRenderedState) {
        _renderedState.value = rendered
        renderSink?.invoke(rendered)
    }

    private fun readPlayerSnapshot(player: Player): LocalPlayerSnapshot {
        if (player.mediaItemCount == 0) return LocalPlayerSnapshot.Empty
        val item = player.currentMediaItem ?: return LocalPlayerSnapshot.Empty
        val track = item.track
        val title = track?.title ?: item.mediaMetadata.title?.toString()
        if (title.isNullOrBlank()) return LocalPlayerSnapshot.Empty
        val artist = track?.artistLine ?: item.mediaMetadata.artist?.toString().orEmpty()
        val artwork = track?.cover ?: item.mediaMetadata.artworkUri?.toString()
        val activePlaying = player.playerError == null &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED &&
            (player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING))
        val canNext = player.hasNextMediaItem() &&
            (player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) ||
                player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))

        return LocalPlayerSnapshot.Active(
            WidgetTrackSnapshot(
                trackId = track?.id ?: item.mediaId,
                albumId = track?.albumId,
                title = title,
                artist = artist,
                artworkUri = artwork,
                isPlaying = activePlaying,
                hasPrevious = player.hasPreviousMediaItem(),
                hasNext = canNext,
            ),
        )
    }

    internal companion object {
        const val DEFAULT_COALESCE_MS = 25L
        private const val CLEARED_EMPTY_KEY = "C:EMPTY"
        private val SKIP_STEP = PersistStep(state = null, key = "", clearedByEmpty = false)

        internal fun createArtworkLoader(
            loader: WidgetArtworkLoader,
        ): suspend (artworkUri: String?, trackId: String?, albumId: String?) -> WidgetArtworkResult =
            { artworkUri, trackId, albumId ->
                loader.load(
                    artworkUri = artworkUri,
                    trackId = trackId,
                    albumId = albumId,
                )
            }

        fun ConnectPlayback.toRemoteSnapshot(): RemotePlaybackSnapshot? {
            val t = track ?: return null
            val q = queue.ifEmpty { listOf(t) }
            val idx = index.toInt().coerceIn(0, (q.size - 1).coerceAtLeast(0))
            return RemotePlaybackSnapshot(
                WidgetTrackSnapshot(
                    trackId = t.id,
                    albumId = t.albumId,
                    title = t.title,
                    artist = t.artistLine,
                    artworkUri = t.cover,
                    isPlaying = playing,
                    hasPrevious = idx > 0,
                    hasNext = idx < q.size - 1,
                ),
            )
        }

        fun loadResumeFallback(context: Context): WidgetTrackSnapshot? {
            val store = WidgetStateStore(context)
            if (store.isClearedByEmpty()) return null

            val saved = ResumeQueue.load(context)
            val savedItem = saved?.items?.getOrNull(saved.index)
            if (saved != null && savedItem != null) {
                val t = savedItem.track
                return WidgetTrackSnapshot(
                    trackId = t.id,
                    albumId = t.albumId,
                    title = t.title,
                    artist = t.artistLine,
                    artworkUri = t.cover,
                    isPlaying = false,
                    hasPrevious = saved.index > 0,
                    hasNext = saved.index < saved.items.lastIndex,
                )
            }
            val stored = store.read()
            return if (!stored.isActive) {
                null
            } else {
                WidgetTrackSnapshot(
                    trackId = stored.trackId.orEmpty(),
                    albumId = stored.albumId,
                    title = stored.title.orEmpty(),
                    artist = stored.artist.orEmpty(),
                    artworkUri = stored.artworkUri,
                    isPlaying = false,
                    hasPrevious = stored.hasPrevious,
                    hasNext = stored.hasNext,
                )
            }
        }

        fun persistSnapshot(context: Context, state: WidgetDisplayState?, clearedByEmpty: Boolean): Boolean {
            val store = WidgetStateStore(context)
            return when {
                state != null && state.isActive -> store.write(state)
                clearedByEmpty -> store.markClearedByEmpty()
                else -> store.clear()
            }
        }
    }
}
