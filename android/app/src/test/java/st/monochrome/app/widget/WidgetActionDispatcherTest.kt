package st.monochrome.app.widget

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import st.monochrome.app.data.AuthoritativeLibrary
import st.monochrome.app.data.LibraryState
import st.monochrome.app.data.StreamQuality
import st.monochrome.app.data.Track
import st.monochrome.core.ArtistRef
import st.monochrome.core.ConnectPlayback
import st.monochrome.core.CustomCoversState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class WidgetActionDispatcherTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var scope: CoroutineScope
    private lateinit var observer: WidgetPlaybackObserver
    private lateinit var remoteFlow: MutableStateFlow<RemotePlaybackSnapshot?>
    private lateinit var partyFollowingFlow: MutableStateFlow<Boolean>
    private lateinit var libraryFlow: MutableStateFlow<LibraryAuthoritativeSnapshot>
    private lateinit var customCoversFlow: MutableStateFlow<CustomCoversState>
    private val trackRegistry = HashMap<String, Track>()

    @Before
    fun setUp() {
        WidgetStateStore(context).clear()
        trackRegistry.clear()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        remoteFlow = MutableStateFlow(null)
        partyFollowingFlow = MutableStateFlow(false)
        libraryFlow = MutableStateFlow(LibraryAuthoritativeSnapshot(emptySet(), ready = true))
        customCoversFlow = MutableStateFlow(CustomCoversState(emptyMap(), emptyMap(), emptyMap()))
        observer = WidgetPlaybackObserver(
            scope = scope,
            remotePlaybackFlow = remoteFlow,
            partyFollowingFlow = partyFollowingFlow,
            libraryFlow = libraryFlow,
            customCoversFlow = customCoversFlow,
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
            itemTrackResolver = { item -> trackRegistry[item.mediaId] },
        )
    }

    @After
    fun tearDown() {
        observer.release()
        scope.cancel()
        WidgetStateStore(context).clear()
    }

    @Test
    fun localPlayPauseHandlesReadyIdleBufferingEndedAndErrorStates() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        val tracks = listOf(sampleTrack("t1"), sampleTrack("t2"))
        player.configure(tracks.map(::mediaItem), index = 0)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val client = FakeSessionClient(player)
        val dispatcher = createDispatcher(sessionFactory = { client })

        // Paused at STATE_IDLE -> prepares and plays.
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertEquals(1, player.prepareCount)
        assertTrue(player.playWhenReadyState)
        assertEquals(1, client.releaseCount)

        // Playing at STATE_READY -> pauses without extra prepare.
        player.setPlaybackState(Player.STATE_READY, playing = true)
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertEquals(1, player.prepareCount)
        assertFalse(player.playWhenReadyState)

        // Buffering with playWhenReady=true -> pauses.
        player.setPlaybackState(Player.STATE_BUFFERING, playing = true)
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertFalse(player.playWhenReadyState)

        // Ended -> seeks to 0 and plays.
        player.setPosition(45_000L)
        player.setPlaybackState(Player.STATE_ENDED, playing = false)
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertEquals(0L, player.currentPosMs)
        assertTrue(player.playWhenReadyState)

        // Player error -> prepares and plays.
        player.setError(PlaybackException("err", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertEquals(2, player.prepareCount)
        assertTrue(player.playWhenReadyState)
        assertEquals(listOf(true, false, false, true, true), client.waitFlags)
    }

    @Test
    fun previousUses3000msRestartThresholdAndNextValidatesBounds() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        val tracks = listOf(sampleTrack("t1"), sampleTrack("t2"))
        player.configure(tracks.map(::mediaItem), index = 1)
        player.setPlaybackState(Player.STATE_READY, playing = true)
        player.setPosition(5_000L)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val dispatcher = createDispatcher(sessionFactory = { FakeSessionClient(player) })

        // Next and Previous on paused queue do not trigger autoplay; Previous respects >3000ms restart.
        player.configure(tracks.map(::mediaItem), index = 0)
        player.setPlaybackState(Player.STATE_READY, playing = false)
        assertTrue(dispatcher.executeForTest(action(WidgetAction.NEXT, "t1")))
        assertEquals(1, player.index)
        assertFalse("Next while paused must not autoplay", player.playWhenReadyState)

        player.setPosition(5_000L)
        // > 3000ms -> seeks to 0 on current item instead of skipping previous, still paused.
        assertTrue(dispatcher.executeForTest(action(WidgetAction.PREVIOUS, "t2")))
        assertEquals(1, player.index)
        assertEquals(0L, player.currentPosMs)
        assertFalse("Previous restart while paused must not autoplay", player.playWhenReadyState)

        // <= 3000ms -> skips to previous media item.
        assertTrue(dispatcher.executeForTest(action(WidgetAction.PREVIOUS, "t2")))
        assertEquals(0, player.index)
        assertFalse("Previous skip while paused must not autoplay", player.playWhenReadyState)

        // No next at end; at index 0 -> next advances to 1; at index 1 -> next is rejected.
        assertTrue(dispatcher.executeForTest(action(WidgetAction.NEXT, "t1")))
        assertEquals(1, player.index)
        assertFalse(dispatcher.executeForTest(action(WidgetAction.NEXT, "t2")))
        assertEquals(1, player.index)
    }

    @Test
    fun rejectsWhenNoWidgetsInstalledAndReleasesClientOnTimeout() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        player.configure(listOf(mediaItem(sampleTrack("t1"))), index = 0)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val serviceStarts = AtomicInteger(0)
        val noWidgetDispatcher = WidgetActionDispatcher(
            scope = scope,
            remotePlayback = { null },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = observer,
            hasInstalledWidgets = { false },
            sessionClientFactory = {
                serviceStarts.incrementAndGet()
                FakeSessionClient(player)
            },
            resumeInspector = { ResumeInspection.Unavailable },
            ioDispatcher = Dispatchers.Main.immediate,
            mainDispatcher = Dispatchers.Main.immediate,
            commandTimeoutMs = 2_000L,
        )
        assertFalse(noWidgetDispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")))
        assertEquals(0, serviceStarts.get())

        // Timeout during awaiting restore must still release the bound controller cleanly via NonCancellable.
        // Cold-start PlaybackService attaches an empty ExoPlayer before RestoreQueue finishes populating it.
        val timeoutPlayer = ActionTestPlayer()
        timeoutPlayer.configure(emptyList(), index = 0)
        val timeoutClient = FakeSessionClient(timeoutPlayer)
        observer.attachPlayer(timeoutPlayer, awaitInitialRestore = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val shortTimeoutDispatcher = WidgetActionDispatcher(
            scope = scope,
            remotePlayback = { null },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = observer,
            hasInstalledWidgets = { true },
            sessionClientFactory = { timeoutClient },
            resumeInspector = { ResumeInspection.Active(sampleTrack("t1"), 0L, hasPrevious = false, hasNext = false) },
            ioDispatcher = Dispatchers.Main.immediate,
            mainDispatcher = Dispatchers.Main.immediate,
            commandTimeoutMs = 25L,
        )

        val callbackFinished = CompletableDeferred<Unit>()
        shortTimeoutDispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")) {
            callbackFinished.complete(Unit)
        }
        callbackFinished.await()
        assertEquals("Timed-out dispatch must still release session client", 1, timeoutClient.releaseCount)
        assertEquals("Timed-out restore must not prepare player", 0, timeoutPlayer.prepareCount)
        assertFalse("Timed-out restore must not start playback", timeoutPlayer.playWhenReadyState)

        // Dispatch on an already-cancelled scope must still invoke receiver completion callback.
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).apply { cancel() }
        val cancelledDispatcher = WidgetActionDispatcher(
            scope = cancelledScope,
            remotePlayback = { null },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = observer,
            hasInstalledWidgets = { true },
            sessionClientFactory = { null },
            resumeInspector = { ResumeInspection.Unavailable },
        )
        val canceledCallback = AtomicBoolean(false)
        cancelledDispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")) {
            canceledCallback.set(true)
        }
        assertTrue(
            "Dispatch on an already-cancelled scope must invoke receiver completion callback synchronously",
            canceledCallback.get(),
        )

        // Dispatch cancelled right after launching on a non-immediate dispatcher must still complete once.
        val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val asyncCancelledDispatcher = WidgetActionDispatcher(
            scope = asyncScope,
            remotePlayback = { null },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = observer,
            hasInstalledWidgets = { true },
            sessionClientFactory = { null },
            resumeInspector = { ResumeInspection.Unavailable },
        )
        val asyncFinished = CompletableDeferred<Unit>()
        val asyncCallbacks = AtomicInteger(0)
        asyncCancelledDispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t1")) {
            asyncCallbacks.incrementAndGet()
            asyncFinished.complete(Unit)
        }
        asyncScope.cancel()
        asyncFinished.await()
        assertEquals("Cancelled async dispatch must invoke completion callback exactly once", 1, asyncCallbacks.get())
    }

    @Test
    fun rejectsStaleTrackIntentAndSerializesRapidCommands() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        val tracks = listOf(sampleTrack("t1"), sampleTrack("t2"))
        player.configure(tracks.map(::mediaItem), index = 0)
        player.setPlaybackState(Player.STATE_READY, playing = false)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val dispatcher = createDispatcher(sessionFactory = { FakeSessionClient(player) })

        // Stale track ID rejected across every action.
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "wrong-id")))
        assertFalse(dispatcher.executeForTest(action(WidgetAction.NEXT, "wrong-id")))
        assertFalse(dispatcher.executeForTest(action(WidgetAction.PREVIOUS, "wrong-id")))
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "wrong-id")))
        assertFalse(player.playWhenReadyState)

        // Rapid NEXT(t1) followed by TOGGLE_PLAY_PAUSE(t2) must execute strictly in order.
        val doneFirst = CompletableDeferred<Unit>()
        val doneSecond = CompletableDeferred<Unit>()
        dispatcher.dispatch(action(WidgetAction.NEXT, "t1")) { doneFirst.complete(Unit) }
        dispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "t2")) { doneSecond.complete(Unit) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        doneFirst.await()
        doneSecond.await()

        assertEquals(1, player.index)
        assertTrue(player.playWhenReadyState)
    }

    @Test
    fun coldStartWaitsForInitialRestorePreservingSavedOptionsWithoutDoubleRestore() = runOnRobolectricMain {
        val serviceCreations = AtomicInteger(0)
        val player = ActionTestPlayer()
        val savedTracks = listOf(sampleTrack("cold-1"), sampleTrack("cold-2"))

        val dispatcher = createDispatcher(
            resumeInspector = {
                ResumeInspection.Active(
                    track = savedTracks[0],
                    positionMs = 42_000L,
                    hasPrevious = false,
                    hasNext = true,
                )
            },
            sessionFactory = {
                serviceCreations.incrementAndGet()
                // Simulate PlaybackService attaching player asynchronously while restoreInitialQueue runs on IO.
                observer.attachPlayer(player, awaitInitialRestore = true)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                scope.launch {
                    delay(10)
                    player.shuffleModeEnabled = true
                    player.repeatMode = Player.REPEAT_MODE_ALL
                    player.configure(
                        savedTracks.map(::mediaItem),
                        index = 0,
                        positionMs = 42_000L,
                    )
                    observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
                }
                FakeSessionClient(player)
            },
        )

        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "cold-1")))
        assertEquals(1, serviceCreations.get())
        assertEquals("cold-1", player.currentMediaItem?.mediaId)
        assertEquals(42_000L, player.currentPosMs)
        assertTrue(player.shuffleModeEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
        assertEquals(1, player.prepareCount)
        assertTrue(player.playWhenReadyState)
    }

    @Test
    fun coldStartRejectsMissingOrClearedResumeWithoutStartingServiceAndHandlesServiceDestruction() = runOnRobolectricMain {
        val serviceCreations = AtomicInteger(0)
        val missingResumeDispatcher = createDispatcher(
            resumeInspector = { ResumeInspection.Unavailable },
            sessionFactory = {
                serviceCreations.incrementAndGet()
                null
            },
        )

        assertFalse(missingResumeDispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "gone-1")))
        assertEquals("Service must never be started for unavailable resume", 0, serviceCreations.get())

        // Simulate service destruction before initial restoration completes.
        val dyingPlayer = ActionTestPlayer()
        val dyingClient = FakeSessionClient(dyingPlayer)
        val dyingDispatcher = createDispatcher(
            resumeInspector = {
                ResumeInspection.Active(sampleTrack("dying-1"), 0L, hasPrevious = false, hasNext = false)
            },
            sessionFactory = {
                observer.attachPlayer(dyingPlayer, awaitInitialRestore = true)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                scope.launch {
                    delay(10)
                    observer.detachPlayer(dyingPlayer)
                }
                dyingClient
            },
        )
        assertFalse(dyingDispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "dying-1")))
        assertEquals(1, dyingClient.releaseCount)
        assertFalse(dyingPlayer.playWhenReadyState)
    }

    @Test
    fun routesRemoteCommandsWithoutServiceAndHonoursPartyBlock() = runOnRobolectricMain {
        val serviceStarts = AtomicInteger(0)
        val remoteCommands = mutableListOf<String>()
        var partyFollowing = false
        var partyBlocked = false
        var partyWaiting = false

        val remoteState = ConnectPlayback(
            track = sampleTrack("rem-2"),
            queue = listOf(sampleTrack("rem-1"), sampleTrack("rem-2"), sampleTrack("rem-3")),
            index = 1u,
            position = 0.0,
            duration = 180.0,
            playing = false,
            volume = 1.0,
            shuffle = false,
            repeat = 0,
        )
        val dispatcher = createDispatcher(
            remotePlayback = { remoteState },
            sendRemoteCommand = { remoteCommands.add(it) },
            isPartyFollowing = { partyFollowing },
            isPartyBlocked = { partyBlocked },
            isPartyWaiting = { partyWaiting },
            sessionFactory = {
                serviceStarts.incrementAndGet()
                null
            },
        )

        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "rem-2")))
        assertTrue(dispatcher.executeForTest(action(WidgetAction.PREVIOUS, "rem-2")))
        assertTrue(dispatcher.executeForTest(action(WidgetAction.NEXT, "rem-2")))
        assertEquals(listOf("toggle", "previous", "next"), remoteCommands)
        assertEquals(0, serviceStarts.get())

        // Party guest mode blocks skip commands and waiting host blocks play/resume.
        partyFollowing = true
        partyBlocked = true
        partyWaiting = true
        assertFalse(dispatcher.executeForTest(action(WidgetAction.NEXT, "rem-2")))
        assertFalse(dispatcher.executeForTest(action(WidgetAction.PREVIOUS, "rem-2")))
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "rem-2")))
        assertEquals(0, serviceStarts.get())

        // Live local guest playback can still pause while following party.
        val localGuest = ActionTestPlayer()
        localGuest.configure(listOf(mediaItem(sampleTrack("guest-1"))), 0)
        localGuest.setPlaybackState(Player.STATE_READY, playing = true)
        observer.attachPlayer(localGuest)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val guestDispatcher = createDispatcher(
            remotePlayback = { remoteState },
            sendRemoteCommand = { remoteCommands.add(it) },
            isPartyFollowing = { true },
            isPartyBlocked = { true },
            isPartyWaiting = { true },
            sessionFactory = { FakeSessionClient(localGuest) },
        )
        assertTrue(guestDispatcher.executeForTest(action(WidgetAction.TOGGLE_PLAY_PAUSE, "guest-1")))
        assertFalse(localGuest.playWhenReadyState)
    }

    @Test
    fun toggleLikeRequiresLibraryReadyUsesRealTrackAndNeverStartsService() = runOnRobolectricMain {
        val serviceStarts = AtomicInteger(0)
        val toggledTracks = mutableListOf<Track>()
        var ready = false
        val player = ActionTestPlayer()
        val liveTrack = sampleTrack("live-like")
        val resumeTrack = sampleTrack("resume-like")
        val remoteTrack = sampleTrack("remote-like")
        var currentRemote: ConnectPlayback? = null

        val dispatcher = createDispatcher(
            remotePlayback = { currentRemote },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = ready) },
            toggleLike = { toggledTracks.add(it) },
            sessionFactory = {
                serviceStarts.incrementAndGet()
                null
            },
            resumeInspector = {
                ResumeInspection.Active(resumeTrack, 0L, hasPrevious = false, hasNext = false)
            },
        )

        // Rejected when library is not ready.
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "resume-like")))
        assertTrue(toggledTracks.isEmpty())

        // Cold-start resume lookup resolves real Track when ready=true without starting PlaybackService.
        ready = true
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "resume-like")))
        assertEquals(listOf(resumeTrack), toggledTracks)

        // Live attached player overrides resume and rejects stale resume ID.
        player.configure(listOf(mediaItem(liveTrack)), 0)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "resume-like")))
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "live-like")))
        assertEquals(listOf(resumeTrack, liveTrack), toggledTracks)

        // Explicitly empty live queue rejects resume fallback too.
        player.configure(emptyList(), 0)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "resume-like")))

        // Remote track resolves directly without touching PlaybackService.
        currentRemote = ConnectPlayback(remoteTrack, listOf(remoteTrack), 0u, 0.0, 180.0, true, 1.0, false, 0)
        assertTrue(dispatcher.executeForTest(action(WidgetAction.TOGGLE_LIKE, "remote-like")))
        assertEquals(listOf(resumeTrack, liveTrack, remoteTrack), toggledTracks)
        assertEquals(0, serviceStarts.get())
    }

    @Test
    fun awaitPlaybackStartAndOwnershipIgnoresTransientPlayWhenReadyFalseAndWaitsForServiceOwnership() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        player.configure(listOf(mediaItem(sampleTrack("own-1"))), index = 0)
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(observer.isPlaybackServiceOwned())
        val barrierResult = CompletableDeferred<Boolean>()
        val waitJob = scope.launch {
            barrierResult.complete(
                WidgetActionDispatcher.awaitPlaybackStartAndOwnership(
                    player = player,
                    mainDispatcher = Dispatchers.Main.immediate,
                    awaitServiceOwnership = { ms -> observer.awaitPlaybackServiceOwnership(ms) },
                    timeoutMs = 2_000L,
                ),
            )
        }
        assertFalse("Waiter must remain pending at initial IDLE state", barrierResult.isCompleted)

        // Simulate transient SessionPlayerInfo BUFFERING + playWhenReady=false before play() is processed.
        player.setPlaybackState(Player.STATE_BUFFERING, playing = false)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(
            "Transient !playWhenReady before playback start must NOT prematurely release controller",
            barrierResult.isCompleted,
        )

        // Transition player to active isPlaying=true: still must wait until PlaybackService takes ownership.
        player.setPlaybackState(Player.STATE_READY, playing = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(player.isPlaying)
        assertFalse(
            "Controller must stay bound while PlaybackService has not entered started/FGS state",
            barrierResult.isCompleted,
        )

        // Simulate PlaybackService.onStartCommand() marking service ownership.
        observer.markPlaybackServiceStarted(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Barrier must complete once playing and service-owned", barrierResult.await())
        assertTrue(observer.isPlaybackServiceOwned())
        waitJob.join()
    }

    @Test
    fun coldStartPlayKeepsControllerBoundUntilServiceTakesOwnership() = runOnRobolectricMain {
        val player = ActionTestPlayer()
        val savedTrack = sampleTrack("cold-own-1")
        var releasedBeforeOwnership = false
        var ownershipReleaseCount = 0
        val enteredBarrier = CompletableDeferred<Unit>()

        val ownershipClient = object : WidgetPlaybackSessionClient {
            override val player: Player get() = player

            override suspend fun awaitDispatchBarrier(waitForPlaybackStart: Boolean) {
                assertTrue("Cold-start Play must wait for playback start & ownership", waitForPlaybackStart)
                enteredBarrier.complete(Unit)
                WidgetActionDispatcher.awaitPlaybackStartAndOwnership(
                    player = player,
                    mainDispatcher = Dispatchers.Main.immediate,
                    awaitServiceOwnership = { ms -> observer.awaitPlaybackServiceOwnership(ms) },
                    timeoutMs = 2_000L,
                )
            }

            override fun release() {
                if (!observer.isPlaybackServiceOwned()) {
                    releasedBeforeOwnership = true
                }
                ownershipReleaseCount++
            }
        }

        val dispatcher = createDispatcher(
            resumeInspector = {
                ResumeInspection.Active(savedTrack, positionMs = 0L, hasPrevious = false, hasNext = false)
            },
            sessionFactory = {
                observer.attachPlayer(player, awaitInitialRestore = true)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                scope.launch {
                    delay(10)
                    player.configure(listOf(mediaItem(savedTrack)), index = 0)
                    observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
                }
                ownershipClient
            },
        )

        val completed = CompletableDeferred<Unit>()
        dispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "cold-own-1")) {
            completed.complete(Unit)
        }

        // Wait deterministically until initial restore + prepare()+play() enter the ownership barrier.
        enteredBarrier.await()
        assertTrue("Player must be actively playing before controller release", player.isPlaying)
        assertFalse("Service ownership must not be marked before onStartCommand", observer.isPlaybackServiceOwned())
        assertEquals("Controller must remain bound before PlaybackService onStartCommand", 0, ownershipReleaseCount)
        assertFalse("Broadcast callback must remain open before service ownership", completed.isCompleted)

        observer.markPlaybackServiceStarted(player)
        completed.await()
        assertFalse("Controller must never release before PlaybackService takes ownership", releasedBeforeOwnership)
        assertEquals("Controller must be released once after service ownership", 1, ownershipReleaseCount)
    }

    @Test
    fun awaitControllerQueueSyncedWaitsForDelayedMediaControllerTimelineSync() = runOnRobolectricMain {
        val servicePlayer = ActionTestPlayer()
        val controllerProxy = ActionTestPlayer()
        val track = sampleTrack("sync-1")

        // Service has restored the track in-process (hasLocalPlayback=true), while MediaController proxy
        // still sees mediaItemCount == 0 before Binder PlayerInfo arrives.
        servicePlayer.configure(listOf(mediaItem(track)), index = 0)
        observer.attachPlayer(servicePlayer)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(observer.hasLocalPlayback.value)
        assertEquals(0, controllerProxy.mediaItemCount)

        val syncDeferred = CompletableDeferred<Boolean>()
        val syncJob = scope.launch {
            syncDeferred.complete(
                WidgetActionDispatcher.awaitControllerQueueSynced(
                    player = controllerProxy,
                    action = WidgetAction.TOGGLE_PLAY_PAUSE,
                    mainDispatcher = Dispatchers.Main.immediate,
                    hasLocalPlayback = { observer.hasLocalPlayback.value },
                    timeoutMs = 2_000L,
                ),
            )
        }
        assertFalse(
            "Controller sync barrier must wait while PlaybackService has local playback and proxy is empty",
            syncDeferred.isCompleted,
        )

        // Deliver the restored MediaItem over Binder to MediaController proxy.
        controllerProxy.configure(listOf(mediaItem(track)), index = 0)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Controller sync barrier must succeed once MediaController receives item", syncDeferred.await())
        syncJob.join()

        // If service genuinely has empty queue (hasLocalPlayback=false), empty proxy fails fast without waiting.
        val emptyProxy = ActionTestPlayer()
        servicePlayer.configure(emptyList(), index = 0)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(observer.hasLocalPlayback.value)
        assertFalse(
            "Empty service queue must not wait for controller sync",
            WidgetActionDispatcher.awaitControllerQueueSynced(
                player = emptyProxy,
                action = WidgetAction.TOGGLE_PLAY_PAUSE,
                mainDispatcher = Dispatchers.Main.immediate,
                hasLocalPlayback = { observer.hasLocalPlayback.value },
                timeoutMs = 2_000L,
            ),
        )
    }

    @Test
    fun coldStartPlayWaitsForDelayedControllerTimelineSyncBeforeExecutingPlayAndHoldingOwnership() = runOnRobolectricMain {
        val servicePlayer = ActionTestPlayer()
        val controllerProxy = ActionTestPlayer()
        val savedTrack = sampleTrack("sync-cold-1")
        val events = mutableListOf<String>()
        var releaseCount = 0
        val waitingForControllerSync = CompletableDeferred<Unit>()
        val enteredDispatchBarrier = CompletableDeferred<Unit>()

        val syncClient = object : WidgetPlaybackSessionClient {
            override val player: Player get() = controllerProxy

            override suspend fun awaitControllerQueueSynced(
                action: WidgetAction,
                hasLocalPlayback: () -> Boolean,
                timeoutMs: Long,
            ): Boolean {
                waitingForControllerSync.complete(Unit)
                return WidgetActionDispatcher.awaitControllerQueueSynced(
                    player = controllerProxy,
                    action = action,
                    mainDispatcher = Dispatchers.Main.immediate,
                    hasLocalPlayback = hasLocalPlayback,
                    timeoutMs = timeoutMs,
                )
            }

            override suspend fun awaitDispatchBarrier(waitForPlaybackStart: Boolean) {
                assertTrue("Cold-start Play must enter playback-start & ownership barrier", waitForPlaybackStart)
                // Keep servicePlayer in sync with controllerProxy command execution.
                servicePlayer.setPlaybackState(Player.STATE_READY, playing = true)
                enteredDispatchBarrier.complete(Unit)
                WidgetActionDispatcher.awaitPlaybackStartAndOwnership(
                    player = controllerProxy,
                    mainDispatcher = Dispatchers.Main.immediate,
                    awaitServiceOwnership = { ms -> observer.awaitPlaybackServiceOwnership(ms) },
                    timeoutMs = 2_000L,
                )
            }

            override fun release() {
                releaseCount++
            }
        }

        val dispatcher = WidgetActionDispatcher(
            scope = scope,
            remotePlayback = { null },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = observer,
            sessionClientFactory = {
                // PlaybackService finishes restore on servicePlayer BEFORE controllerProxy receives Binder timeline.
                observer.attachPlayer(servicePlayer, awaitInitialRestore = true)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                servicePlayer.configure(listOf(mediaItem(savedTrack)), index = 0)
                observer.completeInitialRestore(servicePlayer, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                syncClient
            },
            resumeInspector = {
                ResumeInspection.Active(savedTrack, positionMs = 0L, hasPrevious = false, hasNext = false)
            },
            ioDispatcher = Dispatchers.Main.immediate,
            mainDispatcher = Dispatchers.Main.immediate,
            commandTimeoutMs = 2_000L,
            itemTrackResolver = { item -> trackRegistry[item.mediaId] },
            eventLogger = { events.add(it) },
        )

        val completed = CompletableDeferred<Unit>()
        dispatcher.dispatch(action(WidgetAction.TOGGLE_PLAY_PAUSE, "sync-cold-1")) {
            completed.complete(Unit)
        }

        // At this point completeInitialRestore already ran, yet controllerProxy still has 0 items!
        waitingForControllerSync.await()
        assertEquals(0, controllerProxy.mediaItemCount)
        assertEquals(
            "Controller must NOT be released with controller_sync_timeout when Binder timeline lags behind restore",
            0,
            releaseCount,
        )
        assertFalse(completed.isCompleted)

        // Binder PlayerInfo arrives on controllerProxy; wait deterministically for Play execution
        // to enter the ownership barrier before asserting state and releasing ownership.
        controllerProxy.configure(listOf(mediaItem(savedTrack)), index = 0)
        enteredDispatchBarrier.await()
        assertTrue("Play command must prepare and set playWhenReady on synced controller", controllerProxy.playWhenReadyState)
        assertTrue("Synced controller must be playing before ownership wait returns", controllerProxy.isPlaying)
        assertEquals("Ownership barrier must hold controller until service onStartCommand", 0, releaseCount)
        assertFalse("Broadcast callback must remain open before service ownership", completed.isCompleted)

        observer.markPlaybackServiceStarted(servicePlayer)
        completed.await()
        assertEquals(1, releaseCount)
        assertTrue(events.any { it.contains("executed_local") && it.contains("owned=true") })
    }

    private fun action(act: WidgetAction, trackId: String) =
        ParsedWidgetAction(act, trackId, WidgetSize.SIZE_4X2)

    private fun <T> runOnRobolectricMain(
        timeoutMs: Long = 5_000L,
        block: suspend CoroutineScope.() -> T,
    ): T {
        val deferred = scope.async { block() }
        val mainShadow = Shadows.shadowOf(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!deferred.isCompleted && System.currentTimeMillis() < deadline) {
            mainShadow.idle()
            if (!deferred.isCompleted) {
                mainShadow.idleFor(5, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
        }
        mainShadow.idle()
        assertTrue("Timed out waiting for Robolectric main-looper task", deferred.isCompleted)
        return runBlocking { deferred.await() }
    }

    private fun createDispatcher(
        remotePlayback: () -> ConnectPlayback? = { null },
        sendRemoteCommand: (String) -> Unit = {},
        isPartyFollowing: () -> Boolean = { false },
        isPartyBlocked: () -> Boolean = { false },
        isPartyWaiting: () -> Boolean = { false },
        authoritativeLibrary: () -> AuthoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
        toggleLike: (Track) -> Unit = {},
        sessionFactory: suspend () -> WidgetPlaybackSessionClient? = { null },
        resumeInspector: suspend () -> ResumeInspection = { ResumeInspection.Unavailable },
    ): WidgetActionDispatcher = WidgetActionDispatcher(
        scope = scope,
        remotePlayback = remotePlayback,
        sendRemoteCommand = sendRemoteCommand,
        isPartyFollowing = isPartyFollowing,
        isPartyBlocked = isPartyBlocked,
        isPartyWaiting = isPartyWaiting,
        authoritativeLibrary = authoritativeLibrary,
        toggleLike = toggleLike,
        widgetObserver = observer,
        sessionClientFactory = sessionFactory,
        resumeInspector = resumeInspector,
        ioDispatcher = Dispatchers.Main.immediate,
        mainDispatcher = Dispatchers.Main.immediate,
        commandTimeoutMs = 2_000L,
        itemTrackResolver = { item -> trackRegistry[item.mediaId] },
    )

    private fun mediaItem(track: Track): MediaItem {
        trackRegistry[track.id] = track
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).build())
            .build()
    }

    private class FakeSessionClient(override val player: Player) : WidgetPlaybackSessionClient {
        var releaseCount = 0
            private set
        val waitFlags = mutableListOf<Boolean>()

        override suspend fun awaitDispatchBarrier(waitForPlaybackStart: Boolean) {
            waitFlags.add(waitForPlaybackStart)
            yield()
        }

        override fun release() {
            releaseCount++
        }
    }

    private class ActionTestPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        var items: List<MediaItem> = emptyList()
            private set
        var index: Int = 0
            private set
        var currentPosMs: Long = 0L
            private set
        var playWhenReadyState: Boolean = false
            private set
        var prepareCount: Int = 0
            private set
        private var pbState: Int = Player.STATE_IDLE
        private var error: PlaybackException? = null
        private var shuffle: Boolean = false
        private var repeat: Int = Player.REPEAT_MODE_OFF

        fun configure(newItems: List<MediaItem>, index: Int, positionMs: Long = 0L) {
            items = newItems
            this.index = if (newItems.isEmpty()) 0 else index.coerceIn(0, newItems.lastIndex)
            currentPosMs = positionMs
            pbState = Player.STATE_IDLE
            playWhenReadyState = false
            error = null
            invalidateState()
        }

        fun setPlaybackState(state: Int, playing: Boolean) {
            pbState = state
            playWhenReadyState = playing
            invalidateState()
        }

        fun setPosition(posMs: Long) {
            currentPosMs = posMs
            invalidateState()
        }

        fun setError(err: PlaybackException?) {
            error = err
            if (err != null) {
                pbState = Player.STATE_IDLE
                playWhenReadyState = false
            }
            invalidateState()
        }

        override fun getState(): State {
            val base = State.Builder()
                .setAvailableCommands(COMMANDS)
                .setShuffleModeEnabled(shuffle)
                .setRepeatMode(repeat)
            if (items.isEmpty()) {
                return base
                    .setPlaylist(emptyList())
                    .setPlaybackState(Player.STATE_IDLE)
                    .setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .setPlayerError(error)
                    .build()
            }
            val data = items.map { item ->
                MediaItemData.Builder(item.mediaId)
                    .setMediaItem(item)
                    .setIsSeekable(true)
                    .setDurationUs(180_000_000L)
                    .build()
            }
            return base
                .setPlaylist(data)
                .setCurrentMediaItemIndex(index.coerceIn(0, items.lastIndex))
                .setContentPositionMs(currentPosMs)
                .setPlaybackState(pbState)
                .setPlayWhenReady(playWhenReadyState, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlayerError(error)
                .build()
        }

        override fun handlePrepare(): ListenableFuture<*> {
            prepareCount++
            error = null
            pbState = Player.STATE_READY
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            playWhenReadyState = playWhenReady
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            if (items.isNotEmpty() && mediaItemIndex in items.indices) {
                index = mediaItemIndex
            }
            currentPosMs = if (positionMs == androidx.media3.common.C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
            if (pbState == Player.STATE_ENDED) pbState = Player.STATE_READY
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
            shuffle = shuffleModeEnabled
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
            repeat = repeatMode
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

        private companion object {
            val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
                Player.COMMAND_PREPARE,
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_RELEASE,
            ).build()
        }
    }

    private fun emptyLibrary(): LibraryState = LibraryState(
        liked = emptyList(),
        albums = emptyList(),
        artists = emptyList(),
        history = emptyList(),
        searches = emptyList(),
        quality = StreamQuality.LOSSLESS,
        autoplay = true,
        recents = emptyList(),
        saved = emptyList(),
    )

    private fun sampleTrack(id: String): Track = Track(
        id = id,
        title = "Track $id",
        artists = listOf(ArtistRef("a1", "Artist")),
        albumId = "alb-$id",
        albumTitle = "Album $id",
        artwork = null,
        durationMs = 180_000L,
        explicit = false,
        trackNumber = null,
        discNumber = null,
        playable = true,
        isrc = null,
        releaseDate = null,
    )
}
