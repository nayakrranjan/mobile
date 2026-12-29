package st.monochrome.app.widget

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import st.monochrome.app.data.CoverArt
import st.monochrome.core.CustomCoversState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetPlaybackObserverTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var scope: CoroutineScope
    private lateinit var remoteFlow: MutableStateFlow<RemotePlaybackSnapshot?>
    private lateinit var partyFollowingFlow: MutableStateFlow<Boolean>
    private lateinit var libraryFlow: MutableStateFlow<LibraryAuthoritativeSnapshot>
    private lateinit var customCoversFlow: MutableStateFlow<CustomCoversState>

    @Before
    fun setUp() {
        WidgetStateStore(context).clear()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        remoteFlow = MutableStateFlow(null)
        partyFollowingFlow = MutableStateFlow(false)
        libraryFlow = MutableStateFlow(LibraryAuthoritativeSnapshot(emptySet(), ready = true))
        customCoversFlow = MutableStateFlow(CustomCoversState(emptyMap(), emptyMap(), emptyMap()))
    }

    @After
    fun tearDown() {
        scope.cancel()
        WidgetStateStore(context).clear()
    }

    @Test
    fun staysIdleUntilWidgetsPresentThenLoadsResumeAndReplacesWithLivePlayback() {
        val artworkLoads = AtomicInteger(0)
        val persisted = mutableListOf<Pair<WidgetDisplayState?, Boolean>>()
        val resumeTrack = WidgetTrackSnapshot(
            trackId = "r1",
            albumId = "a1",
            title = "Saved Track",
            artist = "Saved Artist",
            artworkUri = "https://example.com/r1.jpg",
            isPlaying = true,
            hasPrevious = false,
            hasNext = true,
        )
        val observer = createObserver(
            artworkLoader = { _, _, _ ->
                artworkLoads.incrementAndGet()
                WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
            },
            resumeLoader = { resumeTrack },
            snapshotWriter = { state, clearedByEmpty ->
                persisted.add(state to clearedByEmpty)
                true
            },
        )

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("t1", "Live Song", "Live Artist", "https://example.com/t1.jpg")), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()

        assertEquals(0, artworkLoads.get())
        assertNull(observer.renderedState.value)

        observer.detachPlayer(player)
        observer.setWidgetsPresent(true)
        pumpMain()

        val resumed = observer.renderedState.value?.displayState
        assertNotNull(resumed)
        assertEquals("r1", resumed?.trackId)
        assertEquals(WidgetPlaybackSource.RESUME, resumed?.source)
        assertFalse(resumed?.isPlaying ?: true)
        assertEquals(1, artworkLoads.get())
        assertTrue("Cold-start resume must not persist over itself", persisted.isEmpty())

        observer.attachPlayer(player)
        pumpMain()

        val live = observer.renderedState.value?.displayState
        assertEquals("t1", live?.trackId)
        assertEquals(WidgetPlaybackSource.LOCAL, live?.source)
        assertTrue(live?.isPlaying == true)
        assertEquals(2, artworkLoads.get())
        assertEquals("t1", persisted.lastOrNull()?.first?.trackId)

        observer.release()
    }

    @Test
    fun slowArtworkDoesNotBlockStateUpdatesAndSameKeyChangesDoNotRestartArtworkLoad() {
        val artworkGate = CompletableDeferred<WidgetArtworkResult>()
        val artworkCalls = AtomicInteger(0)
        val paletteA = WidgetPaletteGenerator.fromSwatches(SwatchCandidates(dominant = 0xFF332244.toInt()))
        val bitmapA = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)

        val observer = createObserver(
            artworkLoader = { _, _, _ ->
                artworkCalls.incrementAndGet()
                artworkGate.await()
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("a", "Track A", "Artist A", "https://example.com/a.jpg")), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()

        // Metadata and controls publish immediately with placeholder artwork while artworkLoader is suspended.
        assertEquals(1, artworkCalls.get())
        assertEquals("a", observer.renderedState.value?.displayState?.trackId)
        assertTrue(observer.renderedState.value?.displayState?.isPlaying == true)
        assertNull(observer.renderedState.value?.artwork?.bitmap)

        // Toggle play/pause and favourite while artwork request is still in-flight -> updates immediately without restarting artwork.
        player.setItems(player.items, index = 0, playing = false)
        pumpMain()
        assertFalse(observer.renderedState.value?.displayState?.isPlaying ?: true)
        assertEquals(1, artworkCalls.get())

        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("a"), ready = true)
        pumpMain()
        assertTrue(observer.renderedState.value?.displayState?.isLiked == true)
        assertEquals(1, artworkCalls.get())

        // Completing artwork pairs loaded artwork with the LATEST display state (paused + liked).
        artworkGate.complete(WidgetArtworkResult(bitmapA, paletteA))
        pumpMain()

        val finalState = observer.renderedState.value
        assertEquals(bitmapA, finalState?.artwork?.bitmap)
        assertEquals(paletteA, finalState?.artwork?.palette)
        assertFalse(finalState?.displayState?.isPlaying ?: true)
        assertTrue(finalState?.displayState?.isLiked == true)
        assertEquals(1, artworkCalls.get())

        observer.release()
    }

    @Test
    fun trackTransitionImmediatelyClearsStaleArtworkAndCancelsObsoleteLoad() {
        val gateA = CompletableDeferred<WidgetArtworkResult>()
        val gateB = CompletableDeferred<WidgetArtworkResult>()
        val cancelledA = AtomicBoolean(false)
        val bitmapA = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        val bitmapB = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val paletteB = WidgetPaletteGenerator.fromSwatches(SwatchCandidates(dominant = 0xFF102030.toInt()))

        val observer = createObserver(
            artworkLoader = { _, id, _ ->
                if (id == "a") {
                    try {
                        gateA.await()
                    } catch (ce: CancellationException) {
                        cancelledA.set(true)
                        throw ce
                    }
                } else {
                    gateB.await()
                }
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("a", "Track A", "Artist A", "https://example.com/a.jpg"),
                    mediaItem("b", "Track B", "Artist B", "https://example.com/b.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        pumpMain()
        gateA.complete(WidgetArtworkResult(bitmapA, WidgetPaletteGenerator.DEFAULT))
        pumpMain()
        assertEquals(bitmapA, observer.renderedState.value?.artwork?.bitmap)

        // Transition to Track B while gateB stays pending -> Track A's bitmap must be cleared immediately.
        player.setItems(player.items, index = 1, playing = true)
        pumpMain()
        assertEquals("b", observer.renderedState.value?.displayState?.trackId)
        assertNull("Previous track artwork must be removed immediately on track change", observer.renderedState.value?.artwork?.bitmap)

        // Complete Track B artwork -> updates to bitmapB.
        gateB.complete(WidgetArtworkResult(bitmapB, paletteB))
        pumpMain()
        assertEquals(bitmapB, observer.renderedState.value?.artwork?.bitmap)
        assertEquals(paletteB, observer.renderedState.value?.artwork?.palette)

        observer.release()
    }

    @Test
    fun rapidTrackSwitchCancelsInFlightLoadAndRejectsLateStaleCompletion() {
        val gateA = CompletableDeferred<WidgetArtworkResult>()
        val cancelledA = AtomicBoolean(false)
        val bitmapB = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val paletteB = WidgetPaletteGenerator.fromSwatches(SwatchCandidates(dominant = 0xFF223344.toInt()))

        val observer = createObserver(
            artworkLoader = { _, id, _ ->
                if (id == "a") {
                    try {
                        gateA.await()
                    } catch (ce: CancellationException) {
                        cancelledA.set(true)
                        throw ce
                    }
                } else {
                    WidgetArtworkResult(bitmapB, paletteB)
                }
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("a", "Track A", "Artist A", "https://example.com/a.jpg"),
                    mediaItem("b", "Track B", "Artist B", "https://example.com/b.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        pumpMain()

        player.setItems(player.items, index = 1, playing = true)
        pumpMain()

        assertTrue("Track A in-flight artwork job must be cancelled", cancelledA.get())
        gateA.complete(WidgetArtworkResult(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), WidgetPaletteGenerator.DEFAULT))
        pumpMain()

        assertEquals("b", observer.renderedState.value?.displayState?.trackId)
        assertEquals(bitmapB, observer.renderedState.value?.artwork?.bitmap)
        assertEquals(paletteB, observer.renderedState.value?.artwork?.palette)

        observer.release()
    }

    @Test
    fun artworkExceptionDoesNotTerminateObserverAndSubsequentUpdatesWork() {
        val observer = createObserver(
            artworkLoader = { _, id, _ ->
                if (id == "fail") error("Simulated decode failure")
                WidgetArtworkResult(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), WidgetPaletteGenerator.DEFAULT)
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("fail", "Fail Art", "Artist", "https://example.com/fail.jpg"),
                    mediaItem("ok", "Ok Art", "Artist", "https://example.com/ok.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        pumpMain()

        assertEquals("fail", observer.renderedState.value?.displayState?.trackId)
        assertNull(observer.renderedState.value?.artwork?.bitmap)

        // Play/pause, like, and next track continue working normally after artwork failure.
        player.setItems(player.items, index = 0, playing = false)
        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("fail"), ready = true)
        pumpMain()
        assertFalse(observer.renderedState.value?.displayState?.isPlaying ?: true)
        assertTrue(observer.renderedState.value?.displayState?.isLiked == true)

        player.setItems(player.items, index = 1, playing = true)
        pumpMain()
        assertEquals("ok", observer.renderedState.value?.displayState?.trackId)
        assertNotNull(observer.renderedState.value?.artwork?.bitmap)

        observer.release()
    }

    @Test
    fun slowPersistenceDoesNotBlockStateAndFailedPersistRetriesWhileOrderingPreservesClear() {
        val writeGate = CompletableDeferred<Boolean>()
        val writeStarted = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()
        var failNext = true

        val observer = createObserver(
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> {
                        log.add("write:${state.trackId}")
                        if (state.trackId == "t1" && !writeStarted.isCompleted) {
                            writeStarted.complete(Unit)
                            writeGate.await()
                        } else if (failNext) {
                            failNext = false
                            false
                        } else {
                            true
                        }
                    }
                    clearedByEmpty -> {
                        log.add("clear:empty")
                        true
                    }
                    else -> {
                        log.add("clear:none")
                        true
                    }
                }
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("t1", "Song 1", "Artist 1", null)), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()

        // State must be published immediately even while persistence writeGate is suspended.
        assertEquals("t1", observer.renderedState.value?.displayState?.trackId)
        assertTrue(writeStarted.isCompleted)

        // Clear queue while t1 write is suspended -> clear must run AFTER t1 write completes, never before.
        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertEquals(listOf("write:t1"), log)

        writeGate.complete(true)
        pumpMain()
        assertEquals(listOf("write:t1", "clear:empty"), log)

        // Next write fails -> lastPersistedKey does not advance, so a subsequent play/pause emission retries it.
        player.setItems(listOf(mediaItem("t2", "Song 2", "Artist 2", null)), index = 0, playing = true)
        pumpMain()
        assertEquals(listOf("write:t1", "clear:empty", "write:t2"), log)

        player.setItems(player.items, index = 0, playing = false)
        pumpMain()
        assertEquals(listOf("write:t1", "clear:empty", "write:t2", "write:t2"), log)

        // Already succeeded for t2 -> subsequent like update does not rewrite t2.
        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("t2"), ready = true)
        pumpMain()
        assertEquals(listOf("write:t1", "clear:empty", "write:t2", "write:t2"), log)

        observer.release()
    }

    @Test
    fun authoritativeEmptyCancelsInFlightResumeAndSurvivesProcessRecreationUntilNewLiveTrack() {
        val resumeGate = CompletableDeferred<WidgetTrackSnapshot?>()
        val observer = createObserver(
            resumeLoader = { resumeGate.await() },
            snapshotWriter = { state, clearedByEmpty ->
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )

        // Seed persistent state as if a prior session played track "old".
        val store = WidgetStateStore(context)
        assertTrue(
            store.write(
                WidgetDisplayState(
                    trackId = "old",
                    title = "Old Song",
                    artist = "Old Artist",
                    isPlaying = true,
                    source = WidgetPlaybackSource.LOCAL,
                ),
            ),
        )

        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply {
            setItems(emptyList(), index = 0, playing = false)
        }
        observer.attachPlayer(player)
        pumpMain()

        // Detach immediately after Empty while the earlier resumeGate is still pending, then resolve resumeGate late.
        observer.detachPlayer(player)
        resumeGate.complete(WidgetTrackSnapshot("old", null, "Old Song", "Old Artist", null, false, false, false))
        pumpMain()

        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())
        assertNull("Persisted cleared_by_empty marker must survive process recreation", WidgetPlaybackObserver.loadResumeFallback(context))

        // Playing a new live track clears the persistent empty marker.
        player.setItems(listOf(mediaItem("new", "New Song", "New Artist", null)), index = 0, playing = true)
        observer.attachPlayer(player)
        pumpMain()
        assertFalse(store.isClearedByEmpty())
        assertEquals("new", WidgetPlaybackObserver.loadResumeFallback(context)?.trackId)

        observer.release()
    }

    @Test
    fun delayedOffLooperAttachCancelledByDetachAndAttachDetachAttachWorks() {
        val observer = createObserver()
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("p1", "Track 1", "Artist 1", null)), index = 0, playing = true)
        }

        // Pause Robolectric main looper so off-looper Handler.post from a background thread queues without running yet.
        val mainShadow = Shadows.shadowOf(Looper.getMainLooper())
        mainShadow.pause()

        val t = thread { observer.attachPlayer(player) }
        t.join()
        // Detach before the posted attach runnable runs on main looper.
        observer.detachPlayer(player)
        mainShadow.idle()

        assertNull("Obsolete delayed attach must not attach detached player", observer.renderedState.value?.displayState?.trackId)

        // Now perform attach -> detach -> attach using the same player instance.
        observer.attachPlayer(player)
        observer.detachPlayer(player)
        observer.attachPlayer(player)
        mainShadow.idle()

        assertEquals("p1", observer.renderedState.value?.displayState?.trackId)
        assertTrue(observer.renderedState.value?.displayState?.isPlaying == true)

        observer.release()
    }

    @Test
    fun replacementPlayerDetachesOldListenerAndRemoteSurvivesLocalServiceDestruction() {
        val observer = createObserver()
        observer.setWidgetsPresent(true)

        val player1 = TestPlayer().apply {
            setItems(listOf(mediaItem("p1", "Player 1", "Artist 1", null)), index = 0, playing = true)
        }
        val player2 = TestPlayer().apply {
            setItems(listOf(mediaItem("p2", "Player 2", "Artist 2", null)), index = 0, playing = true)
        }

        observer.attachPlayer(player1)
        pumpMain()
        assertEquals("p1", observer.renderedState.value?.displayState?.trackId)

        // Replace player1 with player2 -> obsolete callbacks from player1 must be ignored.
        observer.attachPlayer(player2)
        pumpMain()
        assertEquals("p2", observer.renderedState.value?.displayState?.trackId)

        player1.setItems(listOf(mediaItem("p1b", "Obsolete", "Artist", null)), index = 0, playing = true)
        pumpMain()
        assertEquals("p2", observer.renderedState.value?.displayState?.trackId)

        // Remote playback active while local player2 is destroyed -> remote remains authoritative.
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("remote-1", null, "Cast Song", "Cast Artist", null, isPlaying = true, hasPrevious = true, hasNext = true),
        )
        pumpMain()
        observer.detachPlayer(player2)
        pumpMain()

        val afterLocalDestroy = observer.renderedState.value?.displayState
        assertEquals("remote-1", afterLocalDestroy?.trackId)
        assertEquals(WidgetPlaybackSource.REMOTE, afterLocalDestroy?.source)
        assertTrue(afterLocalDestroy?.isPlaying == true)

        observer.release()
    }

    @Test
    fun deactivationCancelsInFlightArtworkAndReactivationEmitsLatestWithLateRenderSink() {
        val gate = CompletableDeferred<WidgetArtworkResult>()
        val cancelled = AtomicBoolean(false)
        val sinkResults = mutableListOf<WidgetRenderedState>()

        val observer = createObserver(
            artworkLoader = { _, _, _ ->
                try {
                    gate.await()
                } catch (ce: CancellationException) {
                    cancelled.set(true)
                    throw ce
                }
            },
        )

        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("t1", "Song 1", "Artist 1", "https://example.com/1.jpg"),
                    mediaItem("t2", "Song 2", "Artist 2", "https://example.com/2.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        observer.setWidgetsPresent(true)
        pumpMain()
        assertEquals("t1", observer.renderedState.value?.displayState?.trackId)

        // Deactivate during in-flight artwork load -> cancels artwork and clears renderedState.
        observer.setWidgetsPresent(false)
        pumpMain()
        assertTrue(cancelled.get())
        assertNull(observer.renderedState.value)

        // State changes while deactivated.
        player.setItems(player.items, index = 1, playing = false)
        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("t2"), ready = true)
        pumpMain()
        assertNull(observer.renderedState.value)

        // Repeated activation calls are safe and publish latest state; late renderSink gets immediate snapshot without duplicates.
        observer.setWidgetsPresent(true)
        observer.setWidgetsPresent(true)
        pumpMain()
        gate.complete(WidgetArtworkResult(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), WidgetPaletteGenerator.DEFAULT))
        pumpMain()

        observer.setRenderSink { sinkResults.add(it) }
        assertEquals(1, sinkResults.size)
        assertEquals("t2", sinkResults.first().displayState.trackId)
        assertFalse(sinkResults.first().displayState.isPlaying)
        assertTrue(sinkResults.first().displayState.isLiked)

        observer.release()
    }

    @Test
    fun playPauseAndFavouriteOnlyChangesReuseArtworkAndCoalesceDuplicates() {
        val artworkLoads = AtomicInteger(0)
        val sinkEmissions = mutableListOf<WidgetRenderedState>()
        val observer = createObserver(
            artworkLoader = { _, _, _ ->
                artworkLoads.incrementAndGet()
                WidgetArtworkResult(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888), WidgetPaletteGenerator.DEFAULT)
            },
        )
        observer.setRenderSink { sinkEmissions.add(it) }
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("t1", "Song 1", "Artist 1", "https://example.com/1.jpg"),
                    mediaItem("t2", "Song 2", "Artist 2", "https://example.com/2.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        pumpMain()

        assertEquals(1, artworkLoads.get())
        val initialCount = sinkEmissions.size

        // Repeated attach and duplicate player notify coalesce cleanly.
        observer.attachPlayer(player)
        player.forceNotify()
        pumpMain()
        assertEquals(initialCount, sinkEmissions.size)
        assertEquals(1, artworkLoads.get())

        player.setItems(player.items, index = 0, playing = false)
        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("t1"), ready = true)
        pumpMain()
        assertEquals(1, artworkLoads.get())

        // Custom cover change invalidates artwork cache key and reloads artwork.
        customCoversFlow.value = CustomCoversState(mapOf("t1" to "/tmp/custom.jpg"), emptyMap(), emptyMap())
        pumpMain()
        assertEquals(2, artworkLoads.get())

        observer.release()
    }

    @Test
    fun coherentLibraryReadinessNeverExposesActionableHeartBeforeReady() {
        libraryFlow.value = LibraryAuthoritativeSnapshot(emptySet(), ready = false)
        val observer = createObserver()
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("x", "Track X", "Artist X", null)), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()

        assertFalse(observer.renderedState.value?.displayState?.isLikeKnown ?: true)
        assertFalse(observer.renderedState.value?.displayState?.isLiked ?: true)

        // Single coherent emission turns ready=true together with likedIds.
        libraryFlow.value = LibraryAuthoritativeSnapshot(setOf("x"), ready = true)
        pumpMain()

        assertTrue(observer.renderedState.value?.displayState?.isLikeKnown == true)
        assertTrue(observer.renderedState.value?.displayState?.isLiked == true)

        // Player error stops playing state.
        player.setItems(player.items, index = 0, playing = true, error = PlaybackException("err", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        pumpMain()
        assertFalse(observer.renderedState.value?.displayState?.isPlaying ?: true)

        observer.release()
    }

    @Test
    fun remotePlaybackAndDisconnectPreserveClearedEmptyMarkerAcrossProcessRecreation() {
        val store = WidgetStateStore(context)
        val persistWriter: suspend (WidgetDisplayState?, Boolean) -> Boolean = { state, clearedByEmpty ->
            WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
        }
        val observer1 = createObserver(snapshotWriter = persistWriter)
        observer1.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("local-a", "Track A", "Artist A", null)), index = 0, playing = true)
        }
        observer1.attachPlayer(player)
        pumpMain()
        assertEquals("local-a", WidgetPlaybackObserver.loadResumeFallback(context)?.trackId)
        assertFalse(store.isClearedByEmpty())

        // Clear local queue -> persistent cleared_by_empty marker is committed.
        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer1.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())

        // Remote Track B becomes active -> must NOT clear local cleared_by_empty marker.
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("remote-b", null, "Track B", "Artist B", null, isPlaying = true, hasPrevious = false, hasNext = false),
        )
        pumpMain()
        assertEquals("remote-b", observer1.renderedState.value?.displayState?.trackId)
        assertEquals(WidgetPlaybackSource.REMOTE, observer1.renderedState.value?.displayState?.source)
        assertTrue("Remote playback must not clear local empty invalidation marker", store.isClearedByEmpty())

        // Remote disconnects -> EMPTY state remains; even direct remote write cannot clear marker.
        remoteFlow.value = null
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer1.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())

        observer1.release()

        // Simulate process recreation while local ResumeQueue would otherwise return stale Track A.
        assertNull(WidgetPlaybackObserver.loadResumeFallback(context))
        val observer2 = createObserver(
            resumeLoader = {
                if (WidgetStateStore(context).isClearedByEmpty()) {
                    null
                } else {
                    WidgetTrackSnapshot("local-a", null, "Track A", "Artist A", null, isPlaying = false, hasPrevious = false, hasNext = false)
                }
            },
            snapshotWriter = persistWriter,
        )
        observer2.setWidgetsPresent(true)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer2.renderedState.value?.displayState)

        observer2.release()
    }

    @Test
    fun persistenceConflationPreservesEmptyInvalidationAndWorkerSurvivesExceptions() {
        val t1Gate = CompletableDeferred<Boolean>()
        val t1Started = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()

        val observer = createObserver(
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> {
                        log.add("write:${state.trackId}")
                        when (state.trackId) {
                            "t1" -> {
                                t1Started.complete(Unit)
                                t1Gate.await()
                            }
                            "t2" -> error("Simulated persistence failure")
                            else -> true
                        }
                    }
                    clearedByEmpty -> {
                        log.add("clear:empty")
                        true
                    }
                    else -> {
                        log.add("clear:none")
                        true
                    }
                }
            },
        )
        observer.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("t1", "Track 1", "Artist 1", null)), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()
        assertTrue(t1Started.isCompleted)

        // While t1 write is suspended, empty queue then immediately play t2 whose write throws.
        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        player.setItems(listOf(mediaItem("t2", "Track 2", "Artist 2", null)), index = 0, playing = true)
        pumpMain()

        t1Gate.complete(true)
        pumpMain()

        // Empty invalidation must NOT have been conflated away by write:t2.
        assertEquals(listOf("write:t1", "clear:empty", "write:t2"), log)

        // Worker must continue processing t3 after t2 threw an exception.
        player.setItems(listOf(mediaItem("t3", "Track 3", "Artist 3", null)), index = 0, playing = true)
        pumpMain()
        assertEquals(listOf("write:t1", "clear:empty", "write:t2", "write:t3"), log)

        observer.release()
    }

    @Test
    fun rapidAttachReplaceBackToSamePlayerPreservesCallbacks() {
        val observer = createObserver()
        observer.setWidgetsPresent(true)

        val playerA = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("a1", "Track A1", "Artist A", null),
                    mediaItem("a2", "Track A2", "Artist A", null),
                ),
                index = 0,
                playing = true,
            )
        }
        val playerB = TestPlayer().apply {
            setItems(listOf(mediaItem("b1", "Track B1", "Artist B", null)), index = 0, playing = true)
        }

        observer.attachPlayer(playerA)
        pumpMain()
        assertEquals("a1", observer.renderedState.value?.displayState?.trackId)

        // Queue attach(playerB) on background thread while looper is paused, then switch back to playerA.
        val mainShadow = Shadows.shadowOf(Looper.getMainLooper())
        mainShadow.pause()
        val t = thread { observer.attachPlayer(playerB) }
        t.join()
        observer.attachPlayer(playerA)
        mainShadow.idle()

        // Subsequent events from playerA must still be processed despite generation bump during queued replacement.
        playerA.setItems(playerA.items, index = 1, playing = true)
        mainShadow.idle()
        assertEquals("a2", observer.renderedState.value?.displayState?.trackId)

        observer.release()
    }

    @Test
    fun coldStartPreservesExistingClearedEmptyMarkerWithoutSpuriousClearWrites() {
        val store = WidgetStateStore(context)
        assertTrue(store.markClearedByEmpty())
        assertTrue(store.isClearedByEmpty())

        val persisted = mutableListOf<Pair<WidgetDisplayState?, Boolean>>()
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                persisted.add(state to clearedByEmpty)
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue("Cold start must never emit spurious persistence clear ops", persisted.isEmpty())
        assertTrue("Cold start must preserve existing cleared_by_empty marker on disk", store.isClearedByEmpty())
        assertNull(WidgetPlaybackObserver.loadResumeFallback(context))

        observer.release()
    }

    @Test
    fun authoritativeLocalEmptyWhileRemoteActiveStillInvalidatesLocalResumeMarker() {
        val store = WidgetStateStore(context)
        val persistWriter: suspend (WidgetDisplayState?, Boolean) -> Boolean = { state, clearedByEmpty ->
            WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
        }
        val observer1 = createObserver(snapshotWriter = persistWriter)
        observer1.setWidgetsPresent(true)

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("local-a", "Track A", "Artist A", null)), index = 0, playing = true)
        }
        observer1.attachPlayer(player)
        pumpMain()
        assertEquals("local-a", WidgetPlaybackObserver.loadResumeFallback(context)?.trackId)
        assertFalse(store.isClearedByEmpty())

        // Remote Track B takes precedence for widget display.
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("remote-b", null, "Track B", "Artist B", null, isPlaying = true, hasPrevious = false, hasNext = false),
        )
        pumpMain()
        assertEquals("remote-b", observer1.renderedState.value?.displayState?.trackId)
        assertEquals(WidgetPlaybackSource.REMOTE, observer1.renderedState.value?.displayState?.source)

        // Local player clears queue while Remote Track B stays active -> display stays REMOTE, yet invalidation persists.
        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals("remote-b", observer1.renderedState.value?.displayState?.trackId)
        assertEquals(WidgetPlaybackSource.REMOTE, observer1.renderedState.value?.displayState?.source)
        assertTrue("Local Empty while REMOTE active must still persist cleared_by_empty", store.isClearedByEmpty())

        // Remote disconnects -> EMPTY is displayed and invalidation marker remains intact.
        remoteFlow.value = null
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer1.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())

        observer1.release()

        // Simulate process recreation while ResumeQueue would otherwise restore stale Track A.
        val observer2 = createObserver(
            resumeLoader = {
                if (WidgetStateStore(context).isClearedByEmpty()) {
                    null
                } else {
                    WidgetTrackSnapshot("local-a", null, "Track A", "Artist A", null, isPlaying = false, hasPrevious = false, hasNext = false)
                }
            },
            snapshotWriter = persistWriter,
        )
        observer2.setWidgetsPresent(true)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer2.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())

        observer2.release()
    }

    @Test
    fun absentPlayerEmptyFollowedByAuthoritativeLocalEmptyPersistsInvalidationOnceWithoutExtraRender() {
        val store = WidgetStateStore(context)
        val persistLog = mutableListOf<String>()
        val renderEmissions = mutableListOf<WidgetRenderedState>()

        val observer = createObserver(
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> persistLog.add("write:${state.trackId}")
                    clearedByEmpty -> persistLog.add("clear:empty")
                    else -> persistLog.add("clear:none")
                }
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setRenderSink { renderEmissions.add(it) }

        // Initial activation with no local player emits EMPTY once without mutating persistence.
        observer.setWidgetsPresent(true)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertEquals(1, renderEmissions.size)
        assertTrue(persistLog.isEmpty())
        assertFalse(store.isClearedByEmpty())

        // Authoritative Empty local queue persists invalidation despite identical EMPTY visual state, and avoids duplicate writes.
        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player)
        pumpMain()
        player.forceNotify()
        pumpMain()

        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertEquals("Identical EMPTY visual state must remain deduplicated", 1, renderEmissions.size)
        assertEquals(listOf("clear:empty"), persistLog)
        assertTrue(store.isClearedByEmpty())

        observer.release()
    }

    @Test
    fun missingArtworkCompletionDoesNotEmitDuplicateRenderWhenFallbackAlreadyDisplayed() {
        val fallbackGate = CompletableDeferred<WidgetArtworkResult>()
        val realGate = CompletableDeferred<WidgetArtworkResult>()
        val paletteOnlyGate = CompletableDeferred<WidgetArtworkResult>()
        val emissions = mutableListOf<WidgetRenderedState>()

        val observer = createObserver(
            artworkLoader = { _, trackId, _ ->
                when (trackId) {
                    "missing-1" -> fallbackGate.await()
                    "decoded-2" -> realGate.await()
                    else -> paletteOnlyGate.await()
                }
            },
        )
        observer.setRenderSink { emissions.add(it) }
        observer.setWidgetsPresent(true)
        pumpMain()
        emissions.clear()

        // Track 1: immediate fallback render emitted before loader completes.
        val player = TestPlayer().apply {
            setItems(
                listOf(
                    mediaItem("missing-1", "Missing Art", "Artist 1", null),
                    mediaItem("decoded-2", "Real Art", "Artist 2", "https://example.com/2.jpg"),
                    mediaItem("palette-3", "Palette Art", "Artist 3", "https://example.com/3.jpg"),
                ),
                index = 0,
                playing = true,
            )
        }
        observer.attachPlayer(player)
        pumpMain()
        assertEquals(1, emissions.size)
        assertEquals("missing-1", emissions.last().displayState.trackId)
        assertNull(emissions.last().artwork.bitmap)
        assertEquals(WidgetPaletteGenerator.DEFAULT, emissions.last().artwork.palette)

        // Completing with identical fallback (null bitmap, DEFAULT palette) must NOT re-emit.
        fallbackGate.complete(WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT))
        pumpMain()
        assertEquals("Identical fallback artwork must not trigger duplicate render", 1, emissions.size)

        // Track 2: immediate placeholder first, then decoded bitmap triggers second render.
        player.setItems(player.items, index = 1, playing = true)
        pumpMain()
        assertEquals(2, emissions.size)
        assertNull(emissions.last().artwork.bitmap)

        val decodedBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val decodedPalette = WidgetPaletteGenerator.fromSwatches(SwatchCandidates(dominant = 0xFF224466.toInt()))
        realGate.complete(WidgetArtworkResult(decodedBitmap, decodedPalette))
        pumpMain()
        assertEquals(3, emissions.size)
        assertEquals(decodedBitmap, emissions.last().artwork.bitmap)
        assertEquals(decodedPalette, emissions.last().artwork.palette)

        // Track 3: palette-only change (null bitmap, non-default palette) must still trigger updated render.
        player.setItems(player.items, index = 2, playing = true)
        pumpMain()
        assertEquals(4, emissions.size)
        val customPalette = WidgetPaletteGenerator.fromSwatches(SwatchCandidates(vibrant = 0xFF883322.toInt()))
        paletteOnlyGate.complete(WidgetArtworkResult(null, customPalette))
        pumpMain()
        assertEquals(5, emissions.size)
        assertNull(emissions.last().artwork.bitmap)
        assertEquals(customPalette, emissions.last().artwork.palette)

        observer.release()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun passesArtworkUriTrackIdAndAlbumIdInCorrectOrderAcrossObserverAndLoaderAdapter() {
        val trackFile = File(context.cacheDir, "widget-regression-track-42.png")
        val albumFile = File(context.cacheDir, "widget-regression-album-77.png")
        fun writeSolidPng(file: File, colorArgb: Int) {
            val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(colorArgb)
            file.outputStream().use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
            bmp.recycle()
        }

        val capturedArgs = mutableListOf<Triple<String?, String?, String?>>()
        val productionAdapter = WidgetPlaybackObserver.createArtworkLoader(WidgetArtworkLoader(context))

        try {
            writeSolidPng(trackFile, 0xFFD32F2F.toInt())
            writeSolidPng(albumFile, 0xFF1976D2.toInt())

            val observer = createObserver(
                artworkLoader = { artworkUri, trackId, albumId ->
                    capturedArgs.add(Triple(artworkUri, trackId, albumId))
                    WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
                },
            )
            observer.setWidgetsPresent(true)

            remoteFlow.value = RemotePlaybackSnapshot(
                WidgetTrackSnapshot(
                    trackId = "track-42",
                    albumId = "album-77",
                    title = "Regression Track",
                    artist = "Regression Artist",
                    artworkUri = "https://example.com/art-99.jpg",
                    isPlaying = true,
                    hasPrevious = false,
                    hasNext = false,
                ),
            )
            pumpMain()

            assertEquals(1, capturedArgs.size)
            val (passedUri, passedTrackId, passedAlbumId) = capturedArgs.single()
            assertEquals("https://example.com/art-99.jpg", passedUri)
            assertEquals("track-42", passedTrackId)
            assertEquals("album-77", passedAlbumId)

            observer.release()

            // Exercise the actual production adapter end-to-end against deterministic local custom covers.
            CoverArt.update(
                CustomCoversState(
                    tracks = mapOf("track-42" to trackFile.absolutePath),
                    albums = mapOf("album-77" to albumFile.absolutePath),
                    urls = emptyMap(),
                ),
            )
            val trackResult = runBlocking {
                withTimeout(5_000L) {
                    productionAdapter(passedUri, passedTrackId, passedAlbumId)
                }
            }
            val trackBitmap = trackResult.bitmap
            assertNotNull("Expected track custom cover to decode via trackId slot", trackBitmap)
            val trackCenter = trackBitmap!!.getPixel(trackBitmap.width / 2, trackBitmap.height / 2)
            assertTrue("Expected crimson track cover pixel, was #${Integer.toHexString(trackCenter)}", Color.red(trackCenter) > Color.blue(trackCenter))

            // Remove track-specific cover so albumId slot resolves the blue album cover cleanly offline.
            CoverArt.update(
                CustomCoversState(
                    tracks = emptyMap(),
                    albums = mapOf("album-77" to albumFile.absolutePath),
                    urls = emptyMap(),
                ),
            )
            val albumResult = runBlocking {
                withTimeout(5_000L) {
                    productionAdapter(passedUri, passedTrackId, passedAlbumId)
                }
            }
            val albumBitmap = albumResult.bitmap
            assertNotNull("Expected album custom cover to decode via albumId slot", albumBitmap)
            val albumCenter = albumBitmap!!.getPixel(albumBitmap.width / 2, albumBitmap.height / 2)
            assertTrue("Expected blue album cover pixel, was #${Integer.toHexString(albumCenter)}", Color.blue(albumCenter) > Color.red(albumCenter))
        } finally {
            CoverArt.update(CustomCoversState(emptyMap(), emptyMap(), emptyMap()))
            trackFile.delete()
            albumFile.delete()
        }
    }

    @Test
    fun startupAwaitingRestoreLoadedTransitionsWithoutTransientEmptyFlash() {
        val store = WidgetStateStore(context)
        val savedTrack = WidgetDisplayState(
            trackId = "saved-1",
            title = "Persisted Song",
            artist = "Saved Artist",
            isPlaying = false,
            source = WidgetPlaybackSource.RESUME,
        )
        store.write(savedTrack)
        val persistLog = mutableListOf<String>()
        val renderedTitles = mutableListOf<String?>()

        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> persistLog.add("write:${state.trackId}")
                    clearedByEmpty -> persistLog.add("clear:empty")
                    else -> persistLog.add("clear:none")
                }
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setRenderSink { renderedTitles.add(it.displayState.title) }
        observer.setWidgetsPresent(true)
        pumpMain()
        assertEquals("Persisted Song", observer.renderedState.value?.displayState?.title)

        // PlaybackService creates empty ExoPlayer and attaches with awaitInitialRestore = true.
        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()

        assertFalse("Transient empty player during restore must not set cleared_by_empty", store.isClearedByEmpty())
        assertFalse("Must not enqueue clear:empty during startup restore", "clear:empty" in persistLog)
        assertFalse("Widget must not flash Nothing playing during restore", renderedTitles.any { it == null })
        assertEquals(WidgetPlaybackSource.RESUME, observer.renderedState.value?.displayState?.source)

        // PlaybackService finishes ResumeQueue load and populates player items.
        player.setItems(listOf(mediaItem("saved-1", "Persisted Song", "Saved Artist", null)), index = 0, playing = false)
        pumpMain()
        observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
        pumpMain()

        assertEquals("Persisted Song", observer.renderedState.value?.displayState?.title)
        assertEquals(WidgetPlaybackSource.LOCAL, observer.renderedState.value?.displayState?.source)
        assertFalse(renderedTitles.any { it == null })
        observer.release()
    }

    @Test
    fun startupAwaitingRestoreAbsentSettlesToEmptyAndPersistsInvalidation() {
        val store = WidgetStateStore(context)
        store.write(
            WidgetDisplayState(
                trackId = "stale-1",
                title = "Old Song",
                artist = "Old Artist",
                source = WidgetPlaybackSource.RESUME,
            ),
        )
        val persistLog = mutableListOf<String>()
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> persistLog.add("write:${state.trackId}")
                    clearedByEmpty -> persistLog.add("clear:empty")
                    else -> persistLog.add("clear:none")
                }
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setWidgetsPresent(true)
        pumpMain()
        assertEquals("Old Song", observer.renderedState.value?.displayState?.title)

        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()
        assertEquals("Old Song", observer.renderedState.value?.displayState?.title)
        assertFalse(store.isClearedByEmpty())

        observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.ABSENT)
        pumpMain()

        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())
        assertTrue("clear:empty" in persistLog)
        observer.release()
    }

    @Test
    fun startupAwaitingRestoreFailedPreservesSnapshotUntilLaterQueueClear() {
        val store = WidgetStateStore(context)
        store.write(
            WidgetDisplayState(
                trackId = "saved-2",
                title = "Protected Song",
                artist = "Protected Artist",
                source = WidgetPlaybackSource.RESUME,
            ),
        )
        val persistLog = mutableListOf<String>()
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                when {
                    state != null -> persistLog.add("write:${state.trackId}")
                    clearedByEmpty -> persistLog.add("clear:empty")
                    else -> persistLog.add("clear:none")
                }
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()

        // Resume read failure + stray empty notifications must preserve valid persisted snapshot.
        observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.FAILED)
        pumpMain()
        player.forceNotify()
        pumpMain()

        assertEquals("Protected Song", observer.renderedState.value?.displayState?.title)
        assertEquals(WidgetPlaybackSource.RESUME, observer.renderedState.value?.displayState?.source)
        assertFalse(store.isClearedByEmpty())
        assertFalse("clear:empty" in persistLog)

        // Once a real active track plays and is then genuinely emptied, clear:empty must persist.
        player.setItems(listOf(mediaItem("live-1", "Live Song", "Artist", null)), index = 0, playing = true)
        pumpMain()
        assertEquals("Live Song", observer.renderedState.value?.displayState?.title)

        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())
        observer.release()
    }

    @Test
    fun startupServiceRecreationPreservesPersistedResumeUntilNewPlayerRestores() {
        val store = WidgetStateStore(context)
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        // First service session plays Track 1 and persists snapshot.
        val player1 = TestPlayer().apply {
            setItems(listOf(mediaItem("t1", "Track 1", "Artist 1", null)), index = 0, playing = false)
        }
        observer.attachPlayer(player1, awaitInitialRestore = true)
        pumpMain()
        assertEquals("Track 1", observer.renderedState.value?.displayState?.title)

        // Service stops and detaches player1 -> RESUME fallback remains rendered.
        observer.detachPlayer(player1)
        pumpMain()
        assertEquals("Track 1", observer.renderedState.value?.displayState?.title)
        assertEquals(WidgetPlaybackSource.RESUME, observer.renderedState.value?.displayState?.source)

        // Service recreates with empty player2 awaiting restore -> still no flash to Empty.
        val player2 = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player2, awaitInitialRestore = true)
        pumpMain()
        assertEquals("Track 1", observer.renderedState.value?.displayState?.title)
        assertFalse(store.isClearedByEmpty())

        player2.setItems(listOf(mediaItem("t1", "Track 1", "Artist 1", null)), index = 0, playing = false)
        pumpMain()
        observer.completeInitialRestore(player2, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
        pumpMain()
        assertEquals(WidgetPlaybackSource.LOCAL, observer.renderedState.value?.displayState?.source)
        observer.release()
    }

    @Test
    fun genuineLiveQueueClearInvalidatesPersistedState() {
        val store = WidgetStateStore(context)
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty ->
                WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty)
            },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("t9", "Live Track", "Artist", null)), index = 0, playing = true)
        }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()
        assertEquals("Live Track", observer.renderedState.value?.displayState?.title)

        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())
        observer.release()
    }

    @Test
    fun delayedRestorationDoesNotOverwriteUserQueueOrTriggerAutoplay() {
        val store = WidgetStateStore(context)
        store.write(
            WidgetDisplayState(
                trackId = "old-saved",
                title = "Old Saved Track",
                artist = "Old Artist",
                isPlaying = false,
                source = WidgetPlaybackSource.RESUME,
            ),
        )
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty -> WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty) },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()

        // User initiates a new queue while initial restore is still in flight; player.playWhenReady stays controlled cleanly.
        player.setItems(listOf(mediaItem("user-z", "User Picked Track", "User Artist", null)), index = 0, playing = false)
        pumpMain()
        assertFalse("Restoring or holding queue must not unexpectedly set playWhenReady", player.playWhenReady)

        // Completion from initial restore observes the active queue without reverting to Old Saved Track.
        observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.RESTORED)
        pumpMain()
        assertEquals("user-z", observer.renderedState.value?.displayState?.trackId)
        assertEquals("User Picked Track", observer.renderedState.value?.displayState?.title)
        assertEquals(WidgetPlaybackSource.LOCAL, observer.renderedState.value?.displayState?.source)
        assertFalse(player.playWhenReady)
        observer.release()
    }

    @Test
    fun serviceDestructionInvalidatesPendingCompleteInitialRestoreCallback() {
        val store = WidgetStateStore(context)
        store.write(
            WidgetDisplayState(
                trackId = "saved-destroy",
                title = "Saved Track",
                artist = "Saved Artist",
                source = WidgetPlaybackSource.RESUME,
            ),
        )
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty -> WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty) },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()

        // Service is destroyed before restore finishes; late ABSENT callback for detached player must be ignored.
        observer.detachPlayer(player)
        pumpMain()
        observer.completeInitialRestore(player, WidgetPlaybackObserver.InitialRestoreOutcome.ABSENT)
        pumpMain()

        assertFalse("Detached stale player must not mark cleared_by_empty", store.isClearedByEmpty())
        assertEquals("Saved Track", observer.renderedState.value?.displayState?.title)
        observer.release()
    }

    @Test
    fun delayedRestorationDoesNotResurrectSavedQueueWhenUserSelectsAndClearsQueueInFlight() {
        val store = WidgetStateStore(context)
        store.write(
            WidgetDisplayState(
                trackId = "saved-old",
                title = "Old Saved Track",
                artist = "Old Artist",
                source = WidgetPlaybackSource.RESUME,
            ),
        )
        val observer = createObserver(
            resumeLoader = { WidgetPlaybackObserver.loadResumeFallback(context) },
            snapshotWriter = { state, clearedByEmpty -> WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty) },
        )
        observer.setWidgetsPresent(true)
        pumpMain()

        val player = TestPlayer().apply { setItems(emptyList(), index = 0, playing = false) }
        observer.attachPlayer(player, awaitInitialRestore = true)
        pumpMain()

        val restoreGate = CompletableDeferred<st.monochrome.app.playback.ResumeLoadOutcome>()
        val appliedSavedQueue = AtomicBoolean(false)
        val savedQueue = st.monochrome.app.playback.SavedQueue(
            items = emptyList(),
            index = 0,
            positionMs = 15_000L,
            shuffle = false,
            repeat = Player.REPEAT_MODE_OFF,
        )

        val restoreJob = scope.launch {
            st.monochrome.app.playback.restoreInitialQueueIfUnmodified(
                player = player,
                loadOutcome = { restoreGate.await() },
                applySavedQueue = {
                    appliedSavedQueue.set(true)
                    player.setItems(listOf(mediaItem("saved-old", "Old Saved Track", "Old Artist", null)), index = 0, playing = false)
                },
                onCompleted = { outcome ->
                    observer.completeInitialRestore(player, outcome)
                },
            )
        }
        pumpMain()

        // While ResumeQueue I/O is still suspended, user selects a queue and then clears it.
        player.setItems(listOf(mediaItem("user-temp", "User Track", "User Artist", null)), index = 0, playing = true)
        pumpMain()
        assertEquals("User Track", observer.renderedState.value?.displayState?.title)

        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())

        // Delayed ResumeQueue I/O completes with old SavedQueue; guard must prevent resurrecting it.
        restoreGate.complete(st.monochrome.app.playback.ResumeLoadOutcome.Loaded(savedQueue))
        pumpMain()
        assertTrue(restoreJob.isCompleted)
        assertFalse("Delayed restore must not invoke applySavedQueue after user selected and cleared queue", appliedSavedQueue.get())
        assertTrue("Player queue must remain empty", player.items.isEmpty())
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(store.isClearedByEmpty())
        observer.release()
    }

    @Test
    fun lateResumeFallbackLoaderCompletionDoesNotOverrideLivePlaybackOrClearedQueue() {
        val resumeGate = CompletableDeferred<WidgetTrackSnapshot?>()
        val renderedTitles = mutableListOf<String?>()
        val observer = createObserver(
            resumeLoader = { resumeGate.await() },
            snapshotWriter = { state, clearedByEmpty -> WidgetPlaybackObserver.persistSnapshot(context, state, clearedByEmpty) },
        )
        observer.setRenderSink { renderedTitles.add(it.displayState.title) }

        // Activation holds initial EMPTY while initial resume loader is still suspended.
        observer.setWidgetsPresent(true)
        pumpMain()
        assertNull("Observer must not publish premature EMPTY before resume settles", observer.renderedState.value)

        // Live active playback arrives before slow resume loader finishes.
        val player = TestPlayer().apply {
            setItems(listOf(mediaItem("live-fast", "Fast Live Track", "Live Artist", null)), index = 0, playing = true)
        }
        observer.attachPlayer(player)
        pumpMain()
        assertEquals("Fast Live Track", observer.renderedState.value?.displayState?.title)

        // Late resume result completes after active playback and after queue clear -> never overrides either.
        resumeGate.complete(WidgetTrackSnapshot("stale-resume", null, "Stale Resume Track", "Stale Artist", null, false, false, false))
        pumpMain()
        assertEquals("Fast Live Track", observer.renderedState.value?.displayState?.title)

        player.setItems(emptyList(), index = 0, playing = false)
        pumpMain()
        assertEquals(WidgetDisplayState.EMPTY, observer.renderedState.value?.displayState)
        assertTrue(WidgetStateStore(context).isClearedByEmpty())
        observer.release()
    }

    private fun createObserver(
        artworkLoader: suspend (String?, String?, String?) -> WidgetArtworkResult = { _, _, _ ->
            WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
        },
        resumeLoader: suspend () -> WidgetTrackSnapshot? = { null },
        snapshotWriter: suspend (WidgetDisplayState?, Boolean) -> Boolean = { _, _ -> true },
    ) = WidgetPlaybackObserver(
        scope = scope,
        remotePlaybackFlow = remoteFlow,
        partyFollowingFlow = partyFollowingFlow,
        libraryFlow = libraryFlow,
        customCoversFlow = customCoversFlow,
        artworkLoader = artworkLoader,
        resumeLoader = resumeLoader,
        snapshotWriter = snapshotWriter,
        ioDispatcher = Dispatchers.Main.immediate,
        coalesceDelayMs = 0L,
    )

    private fun pumpMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun mediaItem(id: String, title: String, artist: String, artwork: String?): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .setArtworkUri(artwork?.let(Uri::parse))
                    .build(),
            )
            .build()

    private class TestPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        var items: List<MediaItem> = emptyList()
            private set
        private var currentIdx = 0
        private var playing = false
        private var error: PlaybackException? = null

        fun setItems(
            nextItems: List<MediaItem>,
            index: Int,
            playing: Boolean,
            error: PlaybackException? = null,
        ) {
            this.items = nextItems
            this.currentIdx = index
            this.playing = playing
            this.error = error
            invalidateState()
        }

        fun forceNotify() = invalidateState()

        override fun getState(): State {
            val base = State.Builder().setAvailableCommands(COMMANDS)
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
                    .setDurationUs(180_000_000L)
                    .build()
            }
            return base
                .setPlaylist(data)
                .setCurrentMediaItemIndex(currentIdx.coerceIn(0, items.lastIndex))
                .setPlaybackState(if (error != null) Player.STATE_IDLE else Player.STATE_READY)
                .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlayerError(error)
                .build()
        }

        override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

        private companion object {
            val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_RELEASE,
            ).build()
        }
    }
}
