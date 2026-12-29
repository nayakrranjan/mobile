package st.monochrome.app.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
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
import st.monochrome.app.R
import st.monochrome.core.CustomCoversState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class NowPlayingWidgetProviderTest {

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val context: Context
        get() = app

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
        BaseNowPlayingWidgetProvider.testHostOverride = null
        scope.cancel()
        WidgetStateStore(context).clear()
    }

    @Test
    fun manifestRegistersBothProvidersNonExportedWithExpectedMetadata() {
        val pm = context.packageManager
        val wideComponent = ComponentName(context, NowPlayingWideWidgetProvider::class.java)
        val compactComponent = ComponentName(context, NowPlayingCompactWidgetProvider::class.java)

        val wideInfo = pm.getReceiverInfo(wideComponent, PackageManager.GET_META_DATA)
        val compactInfo = pm.getReceiverInfo(compactComponent, PackageManager.GET_META_DATA)

        assertFalse("4x2 widget provider must not be exported to third-party apps", wideInfo.exported)
        assertFalse("2x2 widget provider must not be exported to third-party apps", compactInfo.exported)
        assertEquals(R.xml.widget_now_playing_4x2_info, wideInfo.metaData.getInt("android.appwidget.provider"))
        assertEquals(R.xml.widget_now_playing_2x2_info, compactInfo.metaData.getInt("android.appwidget.provider"))

        val receivers = pm.queryBroadcastReceivers(
            Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).setPackage(context.packageName),
            PackageManager.GET_META_DATA,
        )
        val names = receivers.map { it.activityInfo.name }.toSet()
        assertTrue(NowPlayingWideWidgetProvider::class.java.name in names)
        assertTrue(NowPlayingCompactWidgetProvider::class.java.name in names)
    }

    @Test
    fun firstWidgetActivatesAndAdditionalWidgetsDoNotDuplicateObservation() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(),
            compactComponent() to intArrayOf(),
        )
        val updatedIds = mutableListOf<Int>()
        val renderCount = mutableListOf<WidgetSize>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, _ -> updatedIds.add(id) },
            remoteViewsRenderer = { size, state, artwork ->
                renderCount.add(size)
                WidgetRenderer.render(context, size, state, artwork, actions = null)
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        assertFalse(observer.widgetsPresent.value)

        // First 4x2 widget enables observation.
        val wideProvider = NowPlayingWideWidgetProvider()
        idsByComponent[wideComponent()] = intArrayOf(101)
        wideProvider.onEnabled(context)
        wideProvider.onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(101))
        pumpMain()
        assertTrue(observer.widgetsPresent.value)

        // Emit active track.
        renderCount.clear()
        updatedIds.clear()
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t1", null, "First Track", "Artist 1", null, isPlaying = true, hasPrevious = false, hasNext = true),
        )
        pumpMain()
        assertEquals(listOf(WidgetSize.SIZE_4X2), renderCount)
        assertEquals(listOf(101), updatedIds)

        // Add second 4x2 and a 2x2 widget -> only one render per size on next track update (no duplicate observers).
        idsByComponent[wideComponent()] = intArrayOf(101, 102)
        idsByComponent[compactComponent()] = intArrayOf(201)
        wideProvider.onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(102))
        NowPlayingCompactWidgetProvider().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(201))
        pumpMain()

        renderCount.clear()
        updatedIds.clear()
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t2", null, "Second Track", "Artist 2", null, isPlaying = false, hasPrevious = true, hasNext = false),
        )
        pumpMain()
        assertEquals(listOf(WidgetSize.SIZE_4X2, WidgetSize.SIZE_2X2), renderCount)
        assertEquals(listOf(101, 102, 201), updatedIds)

        observer.release()
    }

    @Test
    fun bothWidgetSizesReceiveRemoteViewsAndAttachActionsInPhase4B() {
        val observer = createObserver()
        val host = WidgetHost(context, observer)
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        val manager = AppWidgetManager.getInstance(context)
        val shadowManager = Shadows.shadowOf(manager)
        val wideId = shadowManager.createWidget(NowPlayingWideWidgetProvider::class.java, R.layout.widget_now_playing_4x2)
        val compactId = shadowManager.createWidget(NowPlayingCompactWidgetProvider::class.java, R.layout.widget_now_playing_2x2)
        pumpMain()

        assertTrue(observer.widgetsPresent.value)
        assertNull("Rendering widgets must not start PlaybackService", Shadows.shadowOf(app).nextStartedService)

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("track-9", null, "Ventura", "Vincen García", null, isPlaying = true, hasPrevious = true, hasNext = true),
        )
        pumpMain()

        val wideView = shadowManager.getViewFor(wideId)
        val compactView = shadowManager.getViewFor(compactId)
        assertEquals("Ventura", wideView.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals("Vincen García", wideView.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertEquals(View.VISIBLE, wideView.findViewById<View>(R.id.widget_btn_like).visibility)
        assertTrue(wideView.findViewById<View>(R.id.widget_root).hasOnClickListeners())
        assertTrue(wideView.findViewById<View>(R.id.widget_btn_prev).hasOnClickListeners())
        assertTrue(wideView.findViewById<View>(R.id.widget_btn_play_pause).hasOnClickListeners())
        assertTrue(wideView.findViewById<View>(R.id.widget_btn_next).hasOnClickListeners())
        assertTrue(wideView.findViewById<View>(R.id.widget_btn_like).hasOnClickListeners())

        assertEquals("Ventura", compactView.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals("Vincen García", compactView.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertNull(compactView.findViewById<View>(R.id.widget_controls_row))
        assertNull(compactView.findViewById<View>(R.id.widget_btn_like))
        assertTrue(compactView.findViewById<View>(R.id.widget_root).hasOnClickListeners())

        observer.release()
    }

    @Test
    fun removingOneSizePreservesObservationAndRemovingFinalWidgetDeactivates() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101, 102),
            compactComponent() to intArrayOf(201),
        )
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { _, _ -> },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        val wideProvider = NowPlayingWideWidgetProvider()
        val compactProvider = NowPlayingCompactWidgetProvider()
        assertTrue(host.reconcilePresence())
        assertTrue(observer.widgetsPresent.value)

        // Delete one wide instance -> another wide and compact remain.
        idsByComponent[wideComponent()] = intArrayOf(102)
        wideProvider.onDeleted(context, intArrayOf(101))
        assertTrue(observer.widgetsPresent.value)

        // Delete last wide instance and disable wide provider -> compact instance 201 still keeps observation active!
        idsByComponent[wideComponent()] = intArrayOf()
        wideProvider.onDeleted(context, intArrayOf(102))
        wideProvider.onDisabled(context)
        assertTrue("Observation must remain active while 2x2 widget exists", observer.widgetsPresent.value)

        // Delete last compact instance and disable compact provider -> observation deactivates.
        idsByComponent[compactComponent()] = intArrayOf()
        compactProvider.onDeleted(context, intArrayOf(201))
        compactProvider.onDisabled(context)
        assertFalse("Observation must deactivate after final widget is removed", observer.widgetsPresent.value)
        assertNull(observer.renderedState.value)

        observer.release()
    }

    @Test
    fun processRecreationReconcilesExistingWidgetIdsAndLeavesAbsentIdle() {
        val emptyObserver = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to IntArray(0),
            compactComponent() to IntArray(0),
        )
        val emptyHost = WidgetHost(
            context = context,
            observer = emptyObserver,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { _, _ -> },
        )
        assertFalse(emptyHost.reconcilePresence())
        assertFalse(emptyObserver.widgetsPresent.value)
        emptyObserver.release()

        // Simulate app process recreation with existing installed compact widget ID 301.
        idsByComponent[compactComponent()] = intArrayOf(301)
        val recreatedObserver = createObserver()
        val delivered = mutableListOf<Pair<Int, String>>()
        val recreatedHost = WidgetHost(
            context = context,
            observer = recreatedObserver,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, views ->
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                delivered.add(id to inflated.findViewById<TextView>(R.id.widget_title).text.toString())
            },
        )
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("r9", null, "Restored Track", "Artist", null, isPlaying = false, hasPrevious = false, hasNext = false),
        )
        assertTrue(recreatedHost.reconcilePresence())
        pumpMain()

        assertTrue(recreatedObserver.widgetsPresent.value)
        assertTrue(delivered.contains(301 to "Restored Track"))

        recreatedObserver.release()
    }

    @Test
    fun newlyAddedWidgetReceivesCurrentRenderedStateWithoutPlaybackEvent() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101),
            compactComponent() to intArrayOf(),
        )
        val renderedTitles = linkedMapOf<Int, String>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, views ->
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                renderedTitles[id] = inflated.findViewById<TextView>(R.id.widget_title).text.toString()
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t5", null, "Current Song", "Current Artist", null, isPlaying = true, hasPrevious = true, hasNext = true),
        )
        host.reconcilePresence()
        pumpMain()
        assertEquals("Current Song", renderedTitles[101])

        // Newly added 4x2 widget 102 and 2x2 widget 201 receive current state immediately without a playback event.
        idsByComponent[wideComponent()] = intArrayOf(101, 102)
        idsByComponent[compactComponent()] = intArrayOf(201)
        NowPlayingWideWidgetProvider().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(102))
        NowPlayingCompactWidgetProvider().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(201))

        assertEquals("Current Song", renderedTitles[102])
        assertEquals("Current Song", renderedTitles[201])

        observer.release()
    }

    @Test
    fun initialPlaceholderRendersWithoutServiceAndCannotOverwriteAuthoritativeRender() {
        // Non-immediate Dispatchers.Main mirrors production AppContainer.scope so initial observation runs asynchronously.
        val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val asyncObserver = WidgetPlaybackObserver(
            scope = asyncScope,
            remotePlaybackFlow = remoteFlow,
            partyFollowingFlow = partyFollowingFlow,
            libraryFlow = libraryFlow,
            customCoversFlow = customCoversFlow,
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
        )
        val host = WidgetHost(context, asyncObserver)
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        try {
            val manager = AppWidgetManager.getInstance(context)
            val shadowManager = Shadows.shadowOf(manager)
            val realWideId = shadowManager.createWidget(NowPlayingWideWidgetProvider::class.java, R.layout.widget_now_playing_4x2)

            // Before the async observer coroutine executes, placeholder is pushed immediately without starting PlaybackService.
            val placeholderTitle = shadowManager.getViewFor(realWideId).findViewById<TextView>(R.id.widget_title).text.toString()
            assertEquals(context.getString(R.string.widget_nothing_playing), placeholderTitle)
            assertNull(Shadows.shadowOf(app).nextStartedService)

            // Authoritative track arrives and replaces the initial placeholder.
            remoteFlow.value = RemotePlaybackSnapshot(
                WidgetTrackSnapshot("auth-1", null, "Authoritative Song", "Artist", null, isPlaying = true, hasPrevious = false, hasNext = true),
            )
            pumpMain()
            assertEquals("Authoritative Song", shadowManager.getViewFor(realWideId).findViewById<TextView>(R.id.widget_title).text.toString())
        } finally {
            asyncObserver.release()
            asyncScope.cancel()
        }

        // Verify sequence guard prevents an in-flight placeholder from overwriting a concurrent authoritative render.
        val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val raceObserver = WidgetPlaybackObserver(
            scope = raceScope,
            remotePlaybackFlow = remoteFlow,
            partyFollowingFlow = partyFollowingFlow,
            libraryFlow = libraryFlow,
            customCoversFlow = customCoversFlow,
            artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
            resumeLoader = { null },
            snapshotWriter = { _, _ -> true },
            ioDispatcher = Dispatchers.Main.immediate,
            coalesceDelayMs = 0L,
        )
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101),
            compactComponent() to intArrayOf(),
        )
        val deliveredTitles = mutableListOf<String>()
        lateinit var raceHost: WidgetHost
        val authRender = WidgetRenderedState(
            WidgetDisplayState(
                trackId = "auth-2",
                title = "New Authoritative Track",
                artist = "Artist",
                isPlaying = true,
                source = WidgetPlaybackSource.LOCAL,
            ),
            WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
        )
        raceHost = WidgetHost(
            context = context,
            observer = raceObserver,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { _, views ->
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                deliveredTitles.add(inflated.findViewById<TextView>(R.id.widget_title).text.toString())
            },
            remoteViewsRenderer = { size, state, artwork ->
                if (!state.isActive) {
                    // Simulate authoritative emission arriving while placeholder RemoteViews is being prepared.
                    raceHost.onRenderedState(authRender)
                }
                WidgetRenderer.render(context, size, state, artwork, actions = null)
            },
        )
        try {
            raceHost.onUpdate(WidgetSize.SIZE_4X2, intArrayOf(101))
            assertEquals(listOf("New Authoritative Track"), deliveredTitles)
        } finally {
            raceObserver.release()
            raceScope.cancel()
        }
    }

    @Test
    fun optionsChangedAndRestoredWidgetIdsRenderAndReconcileCorrectly() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101),
            compactComponent() to intArrayOf(),
        )
        val updated = mutableListOf<Pair<Int, String>>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, views ->
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                updated.add(id to inflated.findViewById<TextView>(R.id.widget_title).text.toString())
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t7", null, "Resize Track", "Artist 7", null, isPlaying = false, hasPrevious = false, hasNext = false),
        )
        host.reconcilePresence()
        pumpMain()
        updated.clear()

        // Resize / options change triggers re-render for wide widget 101.
        NowPlayingWideWidgetProvider().onAppWidgetOptionsChanged(
            context,
            AppWidgetManager.getInstance(context),
            101,
            Bundle(),
        )
        assertEquals(listOf(101 to "Resize Track"), updated)

        // Launcher restore delivers new ID 205 for compact widget.
        updated.clear()
        idsByComponent[compactComponent()] = intArrayOf(205)
        NowPlayingCompactWidgetProvider().onRestored(context, intArrayOf(5), intArrayOf(205))
        assertEquals(listOf(205 to "Resize Track"), updated)
        assertTrue(observer.widgetsPresent.value)

        observer.release()
    }

    @Test
    fun invalidWidgetIdsAreSkippedAndPerWidgetUpdateFailureDoesNotBlockOthers() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(AppWidgetManager.INVALID_APPWIDGET_ID, 101, 102),
            compactComponent() to intArrayOf(201),
        )
        val succeeded = mutableListOf<Int>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, _ ->
                if (id == 101) error("Simulated Binder transaction failure")
                succeeded.add(id)
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t8", null, "Resilient Track", "Artist 8", null, isPlaying = true, hasPrevious = false, hasNext = false),
        )
        host.reconcilePresence()
        pumpMain()

        assertFalse(AppWidgetManager.INVALID_APPWIDGET_ID in succeeded)
        assertFalse(101 in succeeded)
        assertTrue("Healthy 4x2 widget 102 must still update after 101 fails", 102 in succeeded)
        assertTrue("Healthy 2x2 widget 201 must still update after 101 fails", 201 in succeeded)

        // Stale empty ID arrays during deletion/update do not crash.
        idsByComponent[wideComponent()] = intArrayOf(102)
        idsByComponent[compactComponent()] = intArrayOf(201)
        NowPlayingWideWidgetProvider().onDeleted(context, intArrayOf(999))
        assertTrue(observer.widgetsPresent.value)

        observer.release()
    }

    @Test
    fun failedDeliveryIsNotRecordedAndRetriesOnSubsequentUpdateOrOptionsChange() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101, 102),
            compactComponent() to intArrayOf(),
        )
        var fail101 = true
        val delivered = mutableListOf<Pair<Int, String>>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, views ->
                if (id == 101 && fail101) error("Transient launcher Binder failure")
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                delivered.add(id to inflated.findViewById<TextView>(R.id.widget_title).text.toString())
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t10", null, "Retry Track", "Artist 10", null, isPlaying = true, hasPrevious = false, hasNext = true),
        )
        host.reconcilePresence()
        pumpMain()

        // 102 succeeded, 101 failed cleanly without being recorded as delivered.
        assertEquals(listOf(102 to "Retry Track"), delivered)

        // Allow 101 to recover; subsequent onUpdate retries without requiring a new playback event.
        fail101 = false
        delivered.clear()
        NowPlayingWideWidgetProvider().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(101))
        assertEquals(listOf(101 to "Retry Track"), delivered)

        // Options change also delivers cleanly.
        delivered.clear()
        NowPlayingWideWidgetProvider().onAppWidgetOptionsChanged(context, AppWidgetManager.getInstance(context), 101, Bundle())
        assertEquals(listOf(101 to "Retry Track"), delivered)

        observer.release()
    }

    @Test
    fun removingAllWidgetsClearsCachedRenderAndNewWidgetAfterPlaybackChangeShowsNewTrack() {
        val observer = createObserver()
        val idsByComponent = linkedMapOf(
            wideComponent() to intArrayOf(101),
            compactComponent() to intArrayOf(),
        )
        val delivered = mutableListOf<Pair<Int, String>>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            widgetIdsLookup = { c -> idsByComponent[c] ?: IntArray(0) },
            widgetUpdater = { id, views ->
                val inflated = views.apply(context, android.widget.FrameLayout(context))
                delivered.add(id to inflated.findViewById<TextView>(R.id.widget_title).text.toString())
            },
        )
        BaseNowPlayingWidgetProvider.testHostOverride = { host }

        // Render Track A on widget 101.
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("a", null, "Track A", "Artist A", null, isPlaying = true, hasPrevious = false, hasNext = true),
        )
        host.reconcilePresence()
        pumpMain()
        assertEquals("Track A", delivered.last().second)

        // Remove all widgets -> observer deactivates and clears cached render.
        idsByComponent[wideComponent()] = intArrayOf()
        NowPlayingWideWidgetProvider().onDeleted(context, intArrayOf(101))
        NowPlayingWideWidgetProvider().onDisabled(context)
        assertFalse(observer.widgetsPresent.value)
        assertNull(observer.renderedState.value)

        // Playback changes to Track B while no widgets exist.
        delivered.clear()
        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("b", null, "Track B", "Artist B", null, isPlaying = true, hasPrevious = true, hasNext = false),
        )
        pumpMain()
        assertTrue(delivered.isEmpty())

        // Add new widget 102 -> must render Track B, never obsolete Track A.
        idsByComponent[wideComponent()] = intArrayOf(102)
        NowPlayingWideWidgetProvider().onEnabled(context)
        NowPlayingWideWidgetProvider().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(102))
        pumpMain()

        assertTrue(observer.widgetsPresent.value)
        assertFalse("Obsolete Track A must never be reused after deactivation", delivered.any { it.second == "Track A" })
        assertEquals(102 to "Track B", delivered.last())

        observer.release()
    }

    @Test
    fun providerMetadataDefaultsToOneRowHeightWhilePreservingResizeBounds() {
        val wideInfo = AppWidgetManager.getInstance(context)
            .getInstalledProvidersForPackage(context.packageName, null)
            .firstOrNull { it.provider == wideComponent() }
        val compactInfo = AppWidgetManager.getInstance(context)
            .getInstalledProvidersForPackage(context.packageName, null)
            .firstOrNull { it.provider == compactComponent() }

        // Parse XML directly too so attributes work consistently across SDK 26 and SDK 34.
        fun parseTargetCellAttrs(xmlResId: Int): Map<String, String> {
            val attrs = mutableMapOf<String, String>()
            val parser = context.resources.getXml(xmlResId)
            var event = parser.eventType
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "appwidget-provider") {
                    for (i in 0 until parser.attributeCount) {
                        attrs[parser.getAttributeName(i)] = parser.getAttributeValue(i)
                    }
                }
                event = parser.next()
            }
            parser.close()
            return attrs
        }

        fun parseDpValue(raw: String?): Float? {
            val trimmed = raw?.trim() ?: return null
            val numeric = when {
                trimmed.endsWith("dip") -> trimmed.removeSuffix("dip")
                trimmed.endsWith("dp") -> trimmed.removeSuffix("dp")
                else -> return null
            }
            return numeric.trim().toFloatOrNull()
        }

        val wideAttrs = parseTargetCellAttrs(R.xml.widget_now_playing_4x2_info)
        val compactAttrs = parseTargetCellAttrs(R.xml.widget_now_playing_2x2_info)
        assertEquals("4", wideAttrs["targetCellWidth"])
        assertEquals("1", wideAttrs["targetCellHeight"])
        assertEquals(96f, parseDpValue(wideAttrs["minHeight"]) ?: -1f, 0.01f)
        assertEquals(96f, parseDpValue(wideAttrs["minResizeHeight"]) ?: -1f, 0.01f)
        assertEquals("2", compactAttrs["targetCellWidth"])
        assertEquals("1", compactAttrs["targetCellHeight"])
        assertEquals(96f, parseDpValue(compactAttrs["minHeight"]) ?: -1f, 0.01f)
        assertEquals(96f, parseDpValue(compactAttrs["minResizeHeight"]) ?: -1f, 0.01f)

        if (wideInfo != null && compactInfo != null) {
            val expectedPx = android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP,
                96f,
                context.resources.displayMetrics,
            )
            assertEquals(expectedPx, wideInfo.minHeight.toFloat(), 1f)
            assertEquals(expectedPx, wideInfo.minResizeHeight.toFloat(), 1f)
            assertEquals(expectedPx, compactInfo.minHeight.toFloat(), 1f)
            assertEquals(expectedPx, compactInfo.minResizeHeight.toFloat(), 1f)
            assertEquals(R.layout.widget_now_playing_4x2, wideInfo.initialLayout)
            assertEquals(R.layout.widget_now_playing_2x2, compactInfo.initialLayout)
        }
    }

    @Test
    fun rendersMultipleDifferentlySizedWideInstancesIndependently() {
        val observer = createObserver()
        val idsByComponent = mutableMapOf(
            wideComponent() to intArrayOf(301, 302),
            compactComponent() to intArrayOf(),
        )
        val optionsByWidgetId = mapOf(
            301 to Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 220)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            },
            302 to Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
            },
        )
        val deliveredViews = mutableMapOf<Int, android.widget.RemoteViews>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            wideComponent = wideComponent(),
            compactComponent = compactComponent(),
            widgetIdsLookup = { idsByComponent[it] ?: IntArray(0) },
            widgetUpdater = { id, views -> deliveredViews[id] = views },
            remoteViewsRenderer = null,
            widgetOptionsLookup = { optionsByWidgetId[it] },
        )

        remoteFlow.value = RemotePlaybackSnapshot(
            WidgetTrackSnapshot("t1", null, "Show Out", "Kid Cudi", null, isPlaying = true, hasPrevious = true, hasNext = true),
        )
        host.onUpdate(WidgetSize.SIZE_4X2, intArrayOf(301, 302))
        pumpMain()

        val view301 = deliveredViews[301]
        val view302 = deliveredViews[302]
        assertNotNull(view301)
        assertNotNull(view302)

        val density = context.resources.displayMetrics.density
        val parent301 = android.widget.FrameLayout(context)
        val parent302 = android.widget.FrameLayout(context)
        val inflated301 = view301!!.apply(context, parent301)
        val inflated302 = view302!!.apply(context, parent302)

        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            assertEquals((80 * density).toInt(), inflated301.findViewById<View>(R.id.widget_artwork_frame).layoutParams.height)
            assertEquals((88 * density).toInt(), inflated302.findViewById<View>(R.id.widget_artwork_frame).layoutParams.height)
        } else {
            // API 31+ uses SizeF-backed RemoteViews carrying both compact and regular variants in a single RemoteViews.
            assertEquals(R.layout.widget_now_playing_4x2, view301.layoutId)
        }

        // Resizing widget 301 via onAppWidgetOptionsChanged must deliver updated layout without stale cache
        // and without starting PlaybackService.
        val expandedOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        deliveredViews.clear()
        host.onOptionsChanged(WidgetSize.SIZE_4X2, 301, expandedOptions)
        pumpMain()
        val updated301 = deliveredViews[301]
        assertNotNull(updated301)
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            val reInflated301 = updated301!!.apply(context, android.widget.FrameLayout(context))
            assertEquals((88 * density).toInt(), reInflated301.findViewById<View>(R.id.widget_artwork_frame).layoutParams.height)
        }
        assertNull("Widget updates must never start PlaybackService", Shadows.shadowOf(app).nextStartedService)

        observer.release()
    }

    @Test
    fun suppressingPrematureEmptyWorksWithWidgetHostPlaceholderAndResumeSettlement() {
        val resumeGate = CompletableDeferred<WidgetTrackSnapshot?>()
        val observer = createObserver(resumeLoader = { resumeGate.await() })
        val idsByComponent = mutableMapOf(
            wideComponent() to intArrayOf(401),
            compactComponent() to intArrayOf(),
        )
        val deliveredTitles = mutableListOf<String?>()
        val host = WidgetHost(
            context = context,
            observer = observer,
            wideComponent = wideComponent(),
            compactComponent = compactComponent(),
            widgetIdsLookup = { idsByComponent[it] ?: IntArray(0) },
            widgetUpdater = { _, _ -> },
            remoteViewsRenderer = { _, state, _ ->
                deliveredTitles.add(state.title)
                android.widget.RemoteViews(context.packageName, R.layout.widget_now_playing_4x2)
            },
        )

        // onUpdate immediately delivers host placeholder while resume is still loading.
        host.onUpdate(WidgetSize.SIZE_4X2, intArrayOf(401))
        pumpMain()
        assertEquals(listOf<String?>(null), deliveredTitles)
        assertNull("Observer must not emit EMPTY into render sink before resume settles", observer.renderedState.value)

        // Once resume settles with saved track, host receives saved track cleanly.
        resumeGate.complete(
            WidgetTrackSnapshot("res-1", null, "Settled Track", "Settled Artist", null, false, false, false),
        )
        pumpMain()
        assertEquals(listOf<String?>(null, "Settled Track"), deliveredTitles)

        observer.release()
    }

    private fun wideComponent() = ComponentName(context, NowPlayingWideWidgetProvider::class.java)
    private fun compactComponent() = ComponentName(context, NowPlayingCompactWidgetProvider::class.java)

    private fun createObserver(
        resumeLoader: suspend () -> WidgetTrackSnapshot? = { null },
    ) = WidgetPlaybackObserver(
        scope = scope,
        remotePlaybackFlow = remoteFlow,
        partyFollowingFlow = partyFollowingFlow,
        libraryFlow = libraryFlow,
        customCoversFlow = customCoversFlow,
        artworkLoader = { _, _, _ -> WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT) },
        resumeLoader = resumeLoader,
        snapshotWriter = { _, _ -> true },
        ioDispatcher = Dispatchers.Main.immediate,
        coalesceDelayMs = 0L,
    )

    private fun pumpMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}
