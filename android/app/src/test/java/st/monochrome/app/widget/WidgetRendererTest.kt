package st.monochrome.app.widget

import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import st.monochrome.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class WidgetRendererTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun rendersWidePlayingLikedStateWithoutControlOverlapAtMdpiMinimumDimensions() {
        assertWideLayoutInvariants(verifyMetadataContainment = false)
    }

    @Test
    @Config(qualifiers = "xhdpi")
    fun rendersWidePlayingLikedStateWithoutOverlapOrMetadataClippingAtXhdpiMinimumDimensions() {
        assertWideLayoutInvariants(verifyMetadataContainment = true)
    }

    @Test
    fun rendersWidePausedUnlikedAndEmptyStatesCorrectly() {
        val paused = WidgetDisplayState(
            trackId = "2",
            title = "Paused Track",
            artist = "Artist",
            isPlaying = false,
            isLiked = false,
            hasPrevious = true,
            hasNext = false,
            source = WidgetPlaybackSource.RESUME,
        )
        val pausedRoot = inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = paused,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 250,
            heightDp = 110,
        )
        val playBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_play_pause)
        val nextBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_next)
        val likeBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_like)
        assertEquals(context.getString(R.string.action_play), playBtn.contentDescription.toString())
        assertEquals(View.VISIBLE, likeBtn.visibility)
        assertEquals(context.getString(R.string.player_like), likeBtn.contentDescription.toString())
        assertEquals(View.VISIBLE, pausedRoot.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertTrue(playBtn.isEnabled)
        assertFalse(nextBtn.isEnabled)

        val emptyRoot = inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = WidgetDisplayState.EMPTY,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 250,
            heightDp = 110,
        )
        assertEquals(context.getString(R.string.widget_nothing_playing), emptyRoot.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.widget_tap_to_open), emptyRoot.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertEquals(View.GONE, emptyRoot.findViewById<ImageButton>(R.id.widget_btn_like).visibility)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_prev).isEnabled)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_play_pause).isEnabled)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_next).isEnabled)
    }

    @Test
    fun rendersCompactArtworkWidgetWithoutControlsOrHeartAtMinimumDimensions() {
        val artwork = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val state = WidgetDisplayState(
            trackId = "3",
            title = "Very Long Track Title That Should Ellipsize Cleanly",
            artist = "Very Long Artist List Name",
            artworkUri = "https://example.com/art.jpg",
            isPlaying = true,
            isLiked = true,
            source = WidgetPlaybackSource.REMOTE,
        )

        val root = inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_2X2,
                state = state,
                artwork = WidgetArtworkResult(artwork, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 110,
            heightDp = 110,
        )

        val card = root.findViewById<View>(R.id.widget_root)
        val title = root.findViewById<TextView>(R.id.widget_title)
        val artist = root.findViewById<TextView>(R.id.widget_artist)
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_artwork).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_bg).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_scrim).visibility)
        assertEquals("Very Long Track Title That Should Ellipsize Cleanly", title.text.toString())
        assertEquals("Very Long Artist List Name", artist.text.toString())
        assertEquals(1, title.lineCount)
        assertEquals(1, artist.lineCount)
        assertEquals(TextUtils.TruncateAt.END, title.ellipsize)
        assertEquals(TextUtils.TruncateAt.END, artist.ellipsize)
        assertNull(root.findViewById<View>(R.id.widget_btn_prev))
        assertNull(root.findViewById<View>(R.id.widget_btn_play_pause))
        assertNull(root.findViewById<View>(R.id.widget_btn_next))
        assertNull(root.findViewById<View>(R.id.widget_btn_like))
        assertTrue(title.height > 0)
        assertTrue(bounds(root, artist).bottom <= bounds(root, card).bottom)
    }

    @Test
    fun rendersCompactFallbackWhenArtworkIsMissing() {
        val state = WidgetDisplayState(
            trackId = "4",
            title = "Offline Song",
            artist = "",
            artworkUri = null,
            isPlaying = false,
            source = WidgetPlaybackSource.LOCAL,
        )

        val root = inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_2X2,
                state = state,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 140,
            heightDp = 140,
        )

        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_bg).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_artwork).visibility)
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertEquals("Offline Song", root.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.common_unknown_artist), root.findViewById<TextView>(R.id.widget_artist).text.toString())

        val emptyCompactRoot = inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_2X2,
                state = WidgetDisplayState.EMPTY,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 137,
            heightDp = 132,
        )
        assertEquals(context.getString(R.string.widget_nothing_playing), emptyCompactRoot.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.widget_tap_to_open_compact), emptyCompactRoot.findViewById<TextView>(R.id.widget_artist).text.toString())
    }

    @Test
    fun selectsResponsiveWideLayoutsAndRendersBorderlessBackground() {
        val compactOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 220)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
        }
        val fourByOneOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        val fourByTwoOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 267)
        }

        assertEquals(R.layout.widget_now_playing_4x2, WidgetRenderer.selectWideLayout(null))
        assertEquals(R.layout.widget_now_playing_4x2, WidgetRenderer.selectWideLayout(compactOptions))
        assertEquals(R.layout.widget_now_playing_wide_regular, WidgetRenderer.selectWideLayout(fourByOneOptions))
        assertEquals(R.layout.widget_now_playing_wide_regular, WidgetRenderer.selectWideLayout(fourByTwoOptions))

        val palette = WidgetPaletteGenerator.fromSwatches(
            SwatchCandidates(dominant = 0xFF281C3A.toInt(), vibrant = 0xFFD94F3D.toInt()),
        )
        val activeState = WidgetDisplayState(
            trackId = "resp-1",
            title = "Show Out",
            artist = "Kid Cudi",
            isPlaying = true,
            isLiked = false,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )

        // Regular wide variant uses 92dp artwork + 48dp controls + 36dp heart at 4x1 and 4x2 sizes.
        val regular4x1Root = inflateAndMeasure(
            context,
            WidgetRenderer.renderResponsive(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = activeState,
                artwork = WidgetArtworkResult(null, palette),
                options = fourByOneOptions,
            ),
            widthDp = 295,
            heightDp = 132,
        )
        val density = context.resources.displayMetrics.density
        assertEquals((88 * density).toInt(), regular4x1Root.findViewById<View>(R.id.widget_artwork_frame).height)
        assertEquals((48 * density).toInt(), regular4x1Root.findViewById<View>(R.id.widget_btn_play_pause).height)
        assertTrue(regular4x1Root.findViewById<View>(R.id.widget_btn_play_pause).width >= (48 * density).toInt())
        assertEquals((32 * density).toInt(), regular4x1Root.findViewById<View>(R.id.widget_btn_like).height)

        // Orientation-aware selection on API 26-30: portrait uses maxHeight (when present) and minWidth,
        // while landscape uses minHeight and maxWidth.
        val orientationOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 420)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 98)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 132)
        }
        assertEquals(R.layout.widget_now_playing_wide_regular, WidgetRenderer.selectWideLayout(orientationOptions, isLandscape = false))
        assertEquals(R.layout.widget_now_playing_4x2, WidgetRenderer.selectWideLayout(orientationOptions, isLandscape = true))

        // Borderless gradient background must not stroke outer perimeter with borderArgb.
        val bgBitmap = (regular4x1Root.findViewById<ImageView>(R.id.widget_bg).drawable as BitmapDrawable).bitmap
        val topCenterPixel = bgBitmap.getPixel(bgBitmap.width / 2, 0)
        val innerTopPixel = bgBitmap.getPixel(bgBitmap.width / 2, 3)
        assertTrue(
            "Top edge pixel must not carry bright border stroke (top=#${Integer.toHexString(topCenterPixel)}, inner=#${Integer.toHexString(innerTopPixel)})",
            kotlin.math.abs(Color.red(topCenterPixel) - Color.red(innerTopPixel)) <= 6 &&
                kotlin.math.abs(Color.green(topCenterPixel) - Color.green(innerTopPixel)) <= 6 &&
                kotlin.math.abs(Color.blue(topCenterPixel) - Color.blue(innerTopPixel)) <= 6,
        )

        assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 220,
            heightDp = 96,
            verifyMetadataContainment = false,
            options = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 220)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 96)
            },
        )
        assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 295,
            heightDp = 132,
            verifyMetadataContainment = false,
            options = fourByOneOptions,
        )
        assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 295,
            heightDp = 267,
            verifyMetadataContainment = false,
            options = fourByTwoOptions,
        )
    }

    @Test
    fun compactLayoutFitsAcrossMinimumAndGridCellDimensions() {
        val artwork = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val state = WidgetDisplayState(
            trackId = "cmp-1",
            title = "Missing Cover Track",
            artist = "Independent Artist Name",
            isPlaying = false,
            source = WidgetPlaybackSource.LOCAL,
        )
        for ((w, h) in listOf(110 to 96, 110 to 110, 137 to 132, 137 to 267)) {
            val root = inflateAndMeasure(
                context,
                WidgetRenderer.renderResponsive(
                    context = context,
                    size = WidgetSize.SIZE_2X2,
                    state = state,
                    artwork = WidgetArtworkResult(artwork, WidgetPaletteGenerator.DEFAULT),
                ),
                widthDp = w,
                heightDp = h,
            )
            val card = root.findViewById<View>(R.id.widget_root)
            val artist = root.findViewById<TextView>(R.id.widget_artist)
            val title = root.findViewById<TextView>(R.id.widget_title)
            assertTrue("Title collapsed at ${w}x${h}dp", title.height > 0 && title.width > 0)
            assertTrue("Artist clipped below card at ${w}x${h}dp", bounds(root, artist).bottom <= bounds(root, card).bottom)
        }
    }

    @Test
    fun activeControlsAttachPendingIntentsAndReapplyClearsStaleHandlers() {
        val actions = WidgetActionPendingIntents(
            openPlayer = pendingIntent("open"),
            togglePlayPause = pendingIntent("toggle"),
            previous = pendingIntent("prev"),
            next = pendingIntent("next"),
            toggleLike = pendingIntent("like"),
        )
        val activeState = WidgetDisplayState(
            trackId = "10",
            title = "Active Track",
            artist = "Artist",
            isPlaying = true,
            isLiked = false,
            hasPrevious = true,
            hasNext = false,
            source = WidgetPlaybackSource.LOCAL,
        )

        val parent = FrameLayout(context)
        val activeViews = WidgetRenderer.render(
            context = context,
            size = WidgetSize.SIZE_4X2,
            state = activeState,
            artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            actions = actions,
        )
        val inflated = activeViews.apply(context, parent)
        parent.addView(inflated)

        val prev = parent.findViewById<ImageButton>(R.id.widget_btn_prev)
        val playPause = parent.findViewById<ImageButton>(R.id.widget_btn_play_pause)
        val next = parent.findViewById<ImageButton>(R.id.widget_btn_next)
        val like = parent.findViewById<ImageButton>(R.id.widget_btn_like)

        assertTrue(prev.hasOnClickListeners())
        assertTrue(playPause.hasOnClickListeners())
        assertFalse("Disabled next button must not have click listener", next.hasOnClickListeners())
        assertTrue(like.hasOnClickListeners())

        // Reapply inactive state onto the same inflated view hierarchy and verify stale handlers are cleared.
        val emptyViews = WidgetRenderer.render(
            context = context,
            size = WidgetSize.SIZE_4X2,
            state = WidgetDisplayState.EMPTY,
            artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            actions = actions,
        )
        emptyViews.reapply(context, inflated)

        assertFalse("Stale prev click handler was not cleared", prev.hasOnClickListeners())
        assertFalse("Stale play/pause click handler was not cleared", playPause.hasOnClickListeners())
        assertFalse("Stale next click handler was not cleared", next.hasOnClickListeners())
        assertFalse("Stale like click handler was not cleared", like.hasOnClickListeners())
        assertEquals(View.GONE, like.visibility)

        // Reapply active state again and verify handlers are restored.
        val restoredViews = WidgetRenderer.render(
            context = context,
            size = WidgetSize.SIZE_4X2,
            state = activeState.copy(hasNext = true, isLiked = true),
            artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            actions = actions,
        )
        restoredViews.reapply(context, inflated)

        assertTrue(prev.hasOnClickListeners())
        assertTrue(playPause.hasOnClickListeners())
        assertTrue(next.hasOnClickListeners())
        assertTrue(like.hasOnClickListeners())
        assertEquals(View.VISIBLE, like.visibility)
        assertEquals(context.getString(R.string.player_unlike), like.contentDescription.toString())
    }

    private fun assertWideLayoutInvariants(verifyMetadataContainment: Boolean) {
        assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 220,
            heightDp = 110,
            verifyMetadataContainment = verifyMetadataContainment,
        )
    }

    private fun pendingIntent(action: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        action.hashCode(),
        Intent(action).setPackage(context.packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        fun assertWideLayoutInvariants(
            targetContext: Context,
            widthDp: Int,
            heightDp: Int,
            verifyMetadataContainment: Boolean,
            options: Bundle? = null,
        ) {
            val artwork = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
            val palette = WidgetPaletteGenerator.fromSwatches(
                SwatchCandidates(dominant = 0xFF281C3A.toInt(), vibrant = 0xFFD94F3D.toInt()),
            )
            val state = WidgetDisplayState(
                trackId = "1",
                title = "Show Out With A Very Long Track Name",
                artist = "Kid Cudi, Skepta, Pop Smoke",
                artworkUri = "https://example.com/art.jpg",
                isPlaying = true,
                isLiked = true,
                hasPrevious = true,
                hasNext = true,
                source = WidgetPlaybackSource.LOCAL,
            )

            val remoteViews = if (options != null) {
                WidgetRenderer.renderResponsive(
                    context = targetContext,
                    size = WidgetSize.SIZE_4X2,
                    state = state,
                    artwork = WidgetArtworkResult(artwork, palette),
                    options = options,
                )
            } else {
                WidgetRenderer.render(
                    context = targetContext,
                    size = WidgetSize.SIZE_4X2,
                    state = state,
                    artwork = WidgetArtworkResult(artwork, palette),
                )
            }

            val root = inflateAndMeasure(targetContext, remoteViews, widthDp, heightDp)
            val inflated = root.getChildAt(0)
            val card = root.findViewById<View>(R.id.widget_root)
            val title = root.findViewById<TextView>(R.id.widget_title)
            val artist = root.findViewById<TextView>(R.id.widget_artist)
            val fallback = root.findViewById<ImageView>(R.id.widget_artwork_fallback)
            val playPause = root.findViewById<ImageButton>(R.id.widget_btn_play_pause)
            val prev = root.findViewById<ImageButton>(R.id.widget_btn_prev)
            val next = root.findViewById<ImageButton>(R.id.widget_btn_next)
            val like = root.findViewById<ImageButton>(R.id.widget_btn_like)
            val artworkFrame = root.findViewById<View>(R.id.widget_artwork_frame)
            val artworkView = root.findViewById<View>(R.id.widget_artwork)
            val metadataStack = root.findViewById<View>(R.id.widget_metadata_stack)
            val metadataText = root.findViewById<View>(R.id.widget_metadata_text)
            val rightContainer = like.parent as View
            val controlsRow = root.findViewById<View>(R.id.widget_controls_row)

            assertEquals("Show Out With A Very Long Track Name", title.text.toString())
            assertEquals("Kid Cudi, Skepta, Pop Smoke", artist.text.toString())
            assertEquals(1, title.lineCount)
            assertEquals(1, artist.lineCount)
            assertEquals(TextUtils.TruncateAt.END, title.ellipsize)
            assertEquals(TextUtils.TruncateAt.END, artist.ellipsize)
            assertEquals(View.GONE, fallback.visibility)
            assertEquals(View.VISIBLE, like.visibility)
            assertEquals(targetContext.getString(R.string.player_unlike), like.contentDescription.toString())
            assertEquals(targetContext.getString(R.string.player_pause), playPause.contentDescription.toString())
            assertTrue(like.isEnabled)
            assertTrue(prev.isEnabled)
            assertTrue(playPause.isEnabled)
            assertTrue(next.isEnabled)
            assertNotNull(root.findViewById<ImageView>(R.id.widget_bg).drawable)

            val diag = buildLayoutDiagnostics(
                targetContext = targetContext,
                widthDp = widthDp,
                heightDp = heightDp,
                root = root,
                inflated = inflated,
                card = card,
                artworkFrame = artworkFrame,
                artworkView = artworkView,
                rightContainer = rightContainer,
                metadataStack = metadataStack,
                metadataText = metadataText,
                title = title,
                artist = artist,
                controlsRow = controlsRow,
                prev = prev,
                playPause = playPause,
                next = next,
                like = like,
            )

            val cardBounds = bounds(root, card)
            val artworkBounds = bounds(root, artworkFrame)
            val controlsBounds = bounds(root, controlsRow)
            val metadataTextBounds = bounds(root, metadataText)
            val titleBounds = bounds(root, title)
            val artistBounds = bounds(root, artist)
            val prevBounds = bounds(root, prev)
            val playPauseBounds = bounds(root, playPause)
            val nextBounds = bounds(root, next)
            val likeBounds = bounds(root, like)
            val visibleTitleBounds = Rect(
                titleBounds.left + title.paddingLeft,
                titleBounds.top + title.paddingTop,
                titleBounds.right - title.paddingRight,
                titleBounds.bottom - title.paddingBottom,
            )

            // Artwork and controls container checks.
            assertTrue("Artwork height collapsed or clipped\n$diag", artworkFrame.height > 0 && cardBounds.contains(artworkBounds))
            assertTrue("Previous control width collapsed\n$diag", prev.width > 0)
            assertTrue("Play/Pause control width collapsed\n$diag", playPause.width > 0)
            assertTrue("Next control width collapsed\n$diag", next.width > 0)
            assertTrue("Controls row shorter than child buttons\n$diag", controlsBounds.height() >= playPauseBounds.height())
            assertTrue("Previous control outside controls row\n$diag", controlsBounds.contains(prevBounds))
            assertTrue("Play/Pause control outside controls row\n$diag", controlsBounds.contains(playPauseBounds))
            assertTrue("Next control outside controls row\n$diag", controlsBounds.contains(nextBounds))
            assertTrue("Controls outside card bounds\n$diag", cardBounds.contains(controlsBounds))
            assertFalse("Controls overlapped vertically below card\n$diag", playPauseBounds.bottom > root.height)

            // Heart non-overlap with playback controls and visible title text.
            assertFalse("Controls overlapped heart button\n$diag", Rect.intersects(controlsBounds, likeBounds))
            assertFalse("Next button overlapped heart button\n$diag", Rect.intersects(nextBounds, likeBounds))
            assertFalse("Visible title text overlapped heart button\n$diag", Rect.intersects(visibleTitleBounds, likeBounds))

            // Metadata separation and container containment.
            assertFalse("Title and artist overlapped\n$diag", Rect.intersects(titleBounds, artistBounds))
            assertFalse("Metadata container overlapped controls row\n$diag", Rect.intersects(metadataTextBounds, controlsBounds))
            if (verifyMetadataContainment) {
                assertTrue("Title outside metadata container\n$diag", metadataTextBounds.contains(titleBounds))
                assertTrue("Artist outside metadata container\n$diag", metadataTextBounds.contains(artistBounds))
            }
        }

        fun inflateAndMeasure(targetContext: Context, remoteViews: android.widget.RemoteViews, widthDp: Int, heightDp: Int): FrameLayout {
            val density = targetContext.resources.displayMetrics.density
            val w = (widthDp * density).toInt()
            val h = (heightDp * density).toInt()
            val parent = FrameLayout(targetContext)
            val inflated = remoteViews.apply(targetContext, parent)
            parent.addView(inflated, FrameLayout.LayoutParams(w, h))
            parent.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            parent.layout(0, 0, w, h)
            return parent
        }

        fun bounds(root: FrameLayout, child: View): Rect {
            val rect = Rect()
            child.getDrawingRect(rect)
            root.offsetDescendantRectToMyCoords(child, rect)
            return rect
        }

        private fun buildLayoutDiagnostics(
            targetContext: Context,
            widthDp: Int,
            heightDp: Int,
            root: FrameLayout,
            inflated: View,
            card: View,
            artworkFrame: View,
            artworkView: View,
            rightContainer: View,
            metadataStack: View,
            metadataText: View,
            title: TextView,
            artist: TextView,
            controlsRow: View,
            prev: View,
            playPause: View,
            next: View,
            like: View,
        ): String {
            val dm = targetContext.resources.displayMetrics
            val reqW = (widthDp * dm.density).toInt()
            val reqH = (heightDp * dm.density).toInt()

            fun View.lpSummary(): String {
                val lp = layoutParams ?: return "lp=null"
                val margin = (lp as? ViewGroup.MarginLayoutParams)?.let {
                    "m=[${it.leftMargin},${it.topMargin},${it.rightMargin},${it.bottomMargin}]"
                } ?: ""
                val frameG = (lp as? FrameLayout.LayoutParams)?.let { "fg=${it.gravity}" } ?: ""
                val linearInfo = (lp as? LinearLayout.LayoutParams)?.let { "lg=${it.gravity},w=${it.weight}" } ?: ""
                return "lp=${lp.width}x${lp.height} ${listOf(margin, frameG, linearInfo).filter { it.isNotEmpty() }.joinToString(" ")}"
            }

            fun View.padSummary(): String = "pad=[$paddingLeft,$paddingTop,$paddingRight,$paddingBottom]"
            fun View.measSummary(): String = "meas=${measuredWidth}x$measuredHeight actual=${width}x$height"
            fun View.relParent(): String = "parentRel=[$left,$top,$right,$bottom]"
            fun View.rootInfo(name: String): String =
                "$name: rootBounds=${bounds(root, this)} ${relParent()} ${measSummary()} ${padSummary()} ${lpSummary()}"

            return buildString {
                appendLine("=== Widget Layout Diagnostics ===")
                appendLine("sdk=${Build.VERSION.SDK_INT} density=${dm.density} scaledDensity=${dm.scaledDensity} fontScale=${targetContext.resources.configuration.fontScale}")
                appendLine("requestedDp=${widthDp}x${heightDp}dp requestedPx=${reqW}x${reqH}px")
                appendLine("root: ${root.measSummary()} ${root.padSummary()}")
                appendLine(inflated.rootInfo("inflated"))
                appendLine(card.rootInfo("card"))
                appendLine(artworkFrame.rootInfo("artworkFrame"))
                appendLine(artworkView.rootInfo("artworkView"))
                appendLine(rightContainer.rootInfo("rightContainer"))
                appendLine(metadataStack.rootInfo("metadataStack"))
                appendLine(metadataText.rootInfo("metadataText"))
                appendLine("${title.rootInfo("title")} lines=${title.lineCount}")
                appendLine("${artist.rootInfo("artist")} lines=${artist.lineCount}")
                appendLine(controlsRow.rootInfo("controlsRow"))
                appendLine(prev.rootInfo("prev"))
                appendLine(playPause.rootInfo("playPause"))
                appendLine(next.rootInfo("next"))
                appendLine(like.rootInfo("like"))
            }
        }
    }
}
