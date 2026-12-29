package st.monochrome.app.widget

import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
import st.monochrome.app.MainActivity
import st.monochrome.app.R
import st.monochrome.app.data.AuthoritativeLibrary
import st.monochrome.app.data.LibraryState
import st.monochrome.core.CustomCoversState
import st.monochrome.core.StreamQuality

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class WidgetActionIntentsAndReceiverTest {

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val context: Context
        get() = app

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @After
    fun tearDown() {
        WidgetActionReceiver.dispatcherOverride = null
        scope.cancel()
    }

    @Test
    fun manifestRegistersWidgetActionReceiverAsNonExported() {
        val component = ComponentName(context, WidgetActionReceiver::class.java)
        val info = context.packageManager.getReceiverInfo(component, PackageManager.GET_META_DATA)
        assertFalse("WidgetActionReceiver must remain non-exported", info.exported)
    }

    @Test
    fun buildsExplicitImmutablePendingIntentsWithUniqueRequestCodes() {
        val active = WidgetDisplayState(
            trackId = "track-99",
            albumId = "album-9",
            title = "Song 99",
            artist = "Artist 99",
            isPlaying = true,
            isLiked = false,
            isLikeKnown = true,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )

        val wideActions = WidgetActionIntents.forState(context, WidgetSize.SIZE_4X2, active)
        val compactActions = WidgetActionIntents.forState(context, WidgetSize.SIZE_2X2, active)
        val emptyCompactActions = WidgetActionIntents.forState(context, WidgetSize.SIZE_2X2, WidgetDisplayState.EMPTY)

        assertNotNull(wideActions.openPlayer)
        assertNotNull(wideActions.togglePlayPause)
        assertNotNull(wideActions.previous)
        assertNotNull(wideActions.next)
        assertNotNull(wideActions.toggleLike)

        assertNotNull(compactActions.openPlayer)
        assertNull(compactActions.togglePlayPause)
        assertNull(compactActions.previous)
        assertNull(compactActions.next)
        assertNull(compactActions.toggleLike)

        val broadcastIntents = listOf(
            wideActions.togglePlayPause!! to WidgetAction.TOGGLE_PLAY_PAUSE,
            wideActions.previous!! to WidgetAction.PREVIOUS,
            wideActions.next!! to WidgetAction.NEXT,
            wideActions.toggleLike!! to WidgetAction.TOGGLE_LIKE,
        )
        val requestCodes = HashSet<Int>()
        for ((pi, expectedAction) in broadcastIntents) {
            val shadow = Shadows.shadowOf(pi)
            assertTrue(shadow.isBroadcastIntent)
            assertTrue("Broadcast PendingIntent must be FLAG_IMMUTABLE", (shadow.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
            assertTrue(requestCodes.add(shadow.requestCode))
            val intent = shadow.savedIntent
            assertEquals(context.packageName, intent.`package`)
            assertEquals(ComponentName(context, WidgetActionReceiver::class.java), intent.component)
            assertEquals(expectedAction.intentAction, intent.action)
            val parsed = WidgetActionIntents.parse(intent)
            assertNotNull(parsed)
            assertEquals(expectedAction, parsed!!.action)
            assertEquals("track-99", parsed.expectedTrackId)
            assertEquals(WidgetSize.SIZE_4X2, parsed.widgetSize)
        }

        val wideOpenShadow = Shadows.shadowOf(wideActions.openPlayer!!)
        val compactOpenShadow = Shadows.shadowOf(compactActions.openPlayer!!)
        val emptyCompactOpenShadow = Shadows.shadowOf(emptyCompactActions.openPlayer!!)
        assertTrue(wideOpenShadow.isActivityIntent)
        assertTrue((wideOpenShadow.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        assertTrue(requestCodes.add(wideOpenShadow.requestCode))
        assertTrue(requestCodes.add(compactOpenShadow.requestCode))
        assertTrue(requestCodes.add(emptyCompactOpenShadow.requestCode))
        assertEquals(ComponentName(context, MainActivity::class.java), wideOpenShadow.savedIntent.component)
        assertTrue(wideOpenShadow.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_PLAYER, false))
        assertFalse(emptyCompactOpenShadow.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_PLAYER, true))
    }

    @Test
    fun parseRejectsMissingTrackIdMismatchedUriAndUnknownExternalActions() {
        assertNull(WidgetActionIntents.parse(null))
        assertNull(WidgetActionIntents.parse(Intent("com.evil.EXTERNAL_ACTION")))
        assertNull(
            WidgetActionIntents.parse(
                Intent(context, WidgetActionReceiver::class.java).apply {
                    action = WidgetActionIntents.ACTION_TOGGLE_LIKE
                },
            ),
        )
        assertNull(
            WidgetActionIntents.parse(
                Intent(context, WidgetActionReceiver::class.java).apply {
                    action = WidgetActionIntents.ACTION_TOGGLE_PLAY_PAUSE
                    putExtra(WidgetActionIntents.EXTRA_EXPECTED_TRACK_ID, "   ")
                },
            ),
        )
        assertNull(
            WidgetActionIntents.parse(
                WidgetActionIntents.createBroadcastIntent(
                    context = context,
                    action = WidgetAction.TOGGLE_LIKE,
                    expectedTrackId = "track-A",
                    size = WidgetSize.SIZE_4X2,
                ).apply {
                    putExtra(WidgetActionIntents.EXTRA_EXPECTED_TRACK_ID, "track-B")
                },
            ),
        )
    }

    @Test
    fun staleFavouritePendingIntentRetainsOriginalTrackIdentityAndIsRejectedWhenNewTrackIsAuthoritative() {
        val stateA = WidgetDisplayState(
            trackId = "track-A",
            title = "Song A",
            artist = "Artist A",
            isPlaying = true,
            isLiked = false,
            isLikeKnown = true,
            hasPrevious = false,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )
        val stateB = stateA.copy(trackId = "track-B", title = "Song B", artist = "Artist B")

        val actionsA = WidgetActionIntents.forState(context, WidgetSize.SIZE_4X2, stateA)
        val actionsB = WidgetActionIntents.forState(context, WidgetSize.SIZE_4X2, stateB)

        val piLikeA = actionsA.toggleLike!!
        val piLikeB = actionsB.toggleLike!!

        val intentA = Shadows.shadowOf(piLikeA).savedIntent
        val intentB = Shadows.shadowOf(piLikeB).savedIntent
        assertEquals("track-A", intentA.getStringExtra(WidgetActionIntents.EXTRA_EXPECTED_TRACK_ID))
        assertEquals("track-A", intentA.data?.getQueryParameter("track"))
        assertEquals("track-B", intentB.getStringExtra(WidgetActionIntents.EXTRA_EXPECTED_TRACK_ID))
        assertEquals("track-B", intentB.data?.getQueryParameter("track"))

        // Track B is now authoritative; executing stale PendingIntent A via WidgetActionReceiver
        // must NOT toggle either Track A or Track B.
        val toggledIds = mutableListOf<String>()
        val observer = WidgetPlaybackObserver(
            scope = scope,
            remotePlaybackFlow = MutableStateFlow(null),
            partyFollowingFlow = MutableStateFlow(false),
            libraryFlow = MutableStateFlow(LibraryAuthoritativeSnapshot(emptySet(), ready = true)),
            customCoversFlow = MutableStateFlow(CustomCoversState(emptyMap(), emptyMap(), emptyMap())),
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
        )
        val player = StaticTrackPlayer("track-B")
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val dispatcher = WidgetActionDispatcher(
            scope = scope,
            remotePlayback = {
                st.monochrome.core.ConnectPlayback(
                    track = sampleTrack("track-B"),
                    queue = listOf(sampleTrack("track-A"), sampleTrack("track-B")),
                    index = 1u,
                    position = 0.0,
                    duration = 180.0,
                    playing = true,
                    volume = 1.0,
                    shuffle = false,
                    repeat = 0,
                )
            },
            sendRemoteCommand = {},
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = { track -> toggledIds.add(track.id) },
            widgetObserver = observer,
            sessionClientFactory = { null },
            resumeInspector = { ResumeInspection.Unavailable },
            ioDispatcher = Dispatchers.Main.immediate,
            mainDispatcher = Dispatchers.Main.immediate,
        )
        WidgetActionReceiver.dispatcherOverride = { dispatcher }

        val receiver = WidgetActionReceiver()
        receiver.onReceive(context, intentA)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Neither Track A nor Track B may be toggled by stale PendingIntent A", toggledIds.isEmpty())
        observer.detachPlayer(player)
        observer.release()
    }

    @Test
    fun receiverRejectsMalformedIntentAndRoutesValidIntentThroughDispatcher() {
        val dispatched = mutableListOf<ParsedWidgetAction>()
        val completed = AtomicInteger(0)
        val dummyObserver = WidgetPlaybackObserver(
            scope = scope,
            remotePlaybackFlow = MutableStateFlow(null),
            partyFollowingFlow = MutableStateFlow(false),
            libraryFlow = MutableStateFlow(LibraryAuthoritativeSnapshot(emptySet(), ready = true)),
            customCoversFlow = MutableStateFlow(CustomCoversState(emptyMap(), emptyMap(), emptyMap())),
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
        )
        val sentRemote = mutableListOf<String>()
        val dispatcher = WidgetActionDispatcher(
            scope = scope,
            remotePlayback = {
                st.monochrome.core.ConnectPlayback(
                    track = sampleTrack("t-valid"),
                    queue = listOf(sampleTrack("t-valid"), sampleTrack("t-next")),
                    index = 0u,
                    position = 0.0,
                    duration = 180.0,
                    playing = false,
                    volume = 1.0,
                    shuffle = false,
                    repeat = 0,
                )
            },
            sendRemoteCommand = { cmd ->
                sentRemote.add(cmd)
                completed.incrementAndGet()
            },
            isPartyFollowing = { false },
            isPartyBlocked = { false },
            isPartyWaiting = { false },
            authoritativeLibrary = { AuthoritativeLibrary(emptyLibrary(), ready = true) },
            toggleLike = {},
            widgetObserver = dummyObserver,
            sessionClientFactory = { null },
            resumeInspector = { ResumeInspection.Unavailable },
            ioDispatcher = Dispatchers.Main.immediate,
            mainDispatcher = Dispatchers.Main.immediate,
        )
        WidgetActionReceiver.dispatcherOverride = { dispatcher }
        val receiver = WidgetActionReceiver()

        // Malformed / external action ignored cleanly.
        receiver.onReceive(context, Intent("android.intent.action.VIEW"))
        receiver.onReceive(context, Intent(WidgetActionIntents.ACTION_NEXT))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(sentRemote.isEmpty())

        // Valid explicit intent executes through dispatcher.
        val validIntent = WidgetActionIntents.createBroadcastIntent(
            context = context,
            action = WidgetAction.NEXT,
            expectedTrackId = "t-valid",
            size = WidgetSize.SIZE_4X2,
        )
        val parsed = WidgetActionIntents.parse(validIntent)!!
        dispatched.add(parsed)
        receiver.onReceive(context, validIntent)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("next"), sentRemote)
        assertEquals(1, completed.get())
    }

    @Test
    fun widgetHostAttachesAndClearsActionHandlersAcrossMultipleInstancesAndSizes() {
        val updates = HashMap<Int, RemoteViewsPair>()
        val observer = WidgetPlaybackObserver(
            scope = scope,
            remotePlaybackFlow = MutableStateFlow(null),
            partyFollowingFlow = MutableStateFlow(false),
            libraryFlow = MutableStateFlow(LibraryAuthoritativeSnapshot(emptySet(), ready = true)),
            customCoversFlow = MutableStateFlow(CustomCoversState(emptyMap(), emptyMap(), emptyMap())),
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
        )
        val wideComponent = ComponentName(context, NowPlayingWideWidgetProvider::class.java)
        val compactComponent = ComponentName(context, NowPlayingCompactWidgetProvider::class.java)
        val host = WidgetHost(
            context = context,
            observer = observer,
            wideComponent = wideComponent,
            compactComponent = compactComponent,
            widgetIdsLookup = { comp ->
                when (comp) {
                    wideComponent -> intArrayOf(11)
                    compactComponent -> intArrayOf(22)
                    else -> IntArray(0)
                }
            },
            widgetUpdater = { id, rv -> updates[id] = RemoteViewsPair(rv) },
            widgetOptionsLookup = {
                Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 220)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 96)
                }
            },
            actionIntentsFactory = { size, state -> WidgetActionIntents.forState(context, size, state) },
        )

        host.onUpdate(WidgetSize.SIZE_4X2, intArrayOf(11))
        host.onUpdate(WidgetSize.SIZE_2X2, intArrayOf(22))

        val player = StaticTrackPlayer("t-host")
        observer.attachPlayer(player)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val wideContainer = FrameLayout(context)
        val wideInflated = updates[11]!!.views.apply(context, wideContainer)
        wideContainer.addView(wideInflated)
        assertTrue(wideContainer.findViewById<View>(R.id.widget_root).hasOnClickListeners())
        assertTrue(wideContainer.findViewById<ImageButton>(R.id.widget_btn_play_pause).hasOnClickListeners())
        assertTrue(wideContainer.findViewById<ImageButton>(R.id.widget_btn_like).hasOnClickListeners())
        assertFalse(wideContainer.findViewById<ImageButton>(R.id.widget_btn_prev).hasOnClickListeners())
        assertFalse(wideContainer.findViewById<ImageButton>(R.id.widget_btn_next).hasOnClickListeners())

        val compactContainer = FrameLayout(context)
        val compactInflated = updates[22]!!.views.apply(context, compactContainer)
        compactContainer.addView(compactInflated)
        assertTrue(compactContainer.findViewById<View>(R.id.widget_root).hasOnClickListeners())
        assertNull(compactContainer.findViewById<View>(R.id.widget_btn_play_pause))

        // Clearing queue removes playback/like click handlers cleanly while keeping root open-app clickable.
        updates.remove(11)
        player.setTrack(null)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val clearedUpdate = updates[11]
        assertNotNull("Host must emit cleared RemoteViews when queue empties", clearedUpdate)
        val clearedContainer = FrameLayout(context)
        val clearedInflated = clearedUpdate!!.views.apply(context, clearedContainer)
        clearedContainer.addView(clearedInflated)
        assertFalse(clearedContainer.findViewById<ImageButton>(R.id.widget_btn_play_pause).hasOnClickListeners())
        assertFalse(clearedContainer.findViewById<ImageButton>(R.id.widget_btn_like).hasOnClickListeners())
        assertTrue(clearedContainer.findViewById<View>(R.id.widget_root).hasOnClickListeners())

        observer.detachPlayer(player)
    }

    private data class RemoteViewsPair(val views: android.widget.RemoteViews)

    private class StaticTrackPlayer(id: String?) : SimpleBasePlayer(Looper.getMainLooper()) {
        private var currentTrackId = id

        fun setTrack(nextId: String?) {
            currentTrackId = nextId
            invalidateState()
        }

        override fun getState(): State {
            val base = State.Builder().setAvailableCommands(
                Player.Commands.Builder().addAll(
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_GET_METADATA,
                ).build(),
            )
            val id = currentTrackId ?: return base.setPlaylist(emptyList()).setPlaybackState(Player.STATE_IDLE).build()
            val item = androidx.media3.common.MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle("Song $id")
                        .setArtist("Artist $id")
                        .build(),
                )
                .build()
            return base
                .setPlaylist(listOf(MediaItemData.Builder(id).setMediaItem(item).build()))
                .setCurrentMediaItemIndex(0)
                .setPlaybackState(Player.STATE_READY)
                .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .build()
        }

        override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()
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

    private fun sampleTrack(id: String) = st.monochrome.core.Track(
        id = id,
        title = "Track $id",
        artists = listOf(st.monochrome.core.ArtistRef("a1", "Artist")),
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
