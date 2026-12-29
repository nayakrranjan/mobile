package st.monochrome.app.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import st.monochrome.app.R

/**
 * Validates native Minikin/Skia text metrics on API 34 (Robolectric NATIVE graphics mode requires API 28+).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetRendererNativeGraphicsTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun rendersWideLayoutWithFullMetadataContainmentAtMdpiMinimumDimensions() {
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 220,
            heightDp = 96,
            verifyMetadataContainment = true,
        )
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 220,
            heightDp = 110,
            verifyMetadataContainment = true,
        )
    }

    @Test
    @Config(qualifiers = "xhdpi")
    fun rendersWideLayoutWithFullMetadataContainmentAtXhdpiMinimumDimensions() {
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 220,
            heightDp = 110,
            verifyMetadataContainment = true,
        )
    }

    @Test
    fun rendersRegularWideCellProportionsAndFitsMissingCoverTrackWithoutTruncation() {
        val fourByOneOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        val fourByTwoOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 267)
        }

        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 295,
            heightDp = 132,
            verifyMetadataContainment = true,
            options = fourByOneOptions,
        )
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 295,
            heightDp = 267,
            verifyMetadataContainment = true,
            options = fourByTwoOptions,
        )

        val root = WidgetRendererTest.inflateAndMeasure(
            context,
            WidgetRenderer.renderResponsive(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = WidgetDisplayState(
                    trackId = "missing-1",
                    title = "Missing Cover Track",
                    artist = "Artist",
                    isPlaying = false,
                    isLiked = false,
                    source = WidgetPlaybackSource.LOCAL,
                ),
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                options = fourByOneOptions,
            ),
            widthDp = 295,
            heightDp = 132,
        )
        val title = root.findViewById<TextView>(R.id.widget_title)
        val artist = root.findViewById<TextView>(R.id.widget_artist)
        val controls = root.findViewById<View>(R.id.widget_controls_row)
        val titleLayout = title.layout
        assertEquals(0, titleLayout.getEllipsisCount(0))

        // Metadata and playback controls stay grouped vertically without excessive middle whitespace.
        val controlsTop = WidgetRendererTest.bounds(root, controls).top
        val artistBottom = WidgetRendererTest.bounds(root, artist).bottom
        val gapDp = (controlsTop - artistBottom) / context.resources.displayMetrics.density
        assertTrue("Expected tight metadata-to-controls spacing, was ${gapDp}dp", gapDp in 4f..14f)

        // Tall 4x2 allocation also keeps controls grouped below metadata with RemoteViews-compatible spacer.
        val tallRoot = WidgetRendererTest.inflateAndMeasure(
            context,
            WidgetRenderer.renderResponsive(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = WidgetDisplayState(
                    trackId = "tall-1",
                    title = "Show Out",
                    artist = "Kid Cudi",
                    isPlaying = true,
                    isLiked = true,
                    source = WidgetPlaybackSource.LOCAL,
                ),
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                options = fourByTwoOptions,
            ),
            widthDp = 295,
            heightDp = 267,
        )
        val tallControlsTop = WidgetRendererTest.bounds(tallRoot, tallRoot.findViewById<View>(R.id.widget_controls_row)).top
        val tallArtistBottom = WidgetRendererTest.bounds(tallRoot, tallRoot.findViewById<TextView>(R.id.widget_artist)).bottom
        val tallSpacer = tallRoot.findViewById<View>(R.id.widget_bottom_spacer)
        val tallGapDp = (tallControlsTop - tallArtistBottom) / context.resources.displayMetrics.density
        assertTrue("Expected tight tall metadata-to-controls spacing, was ${tallGapDp}dp", tallGapDp in 4f..14f)
        assertTrue("Expected positive bottom centering spacer in tall 4x2", tallSpacer.height > 0)
    }

    @Test
    @Config(qualifiers = "xhdpi")
    fun rendersResponsiveSizesAtXhdpiAcrossAllTargetGridDimensions() {
        val wideOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 295,
            heightDp = 132,
            verifyMetadataContainment = true,
            options = wideOptions,
        )

        for ((w, h) in listOf(110 to 96, 110 to 110, 137 to 132, 137 to 267)) {
            val root = WidgetRendererTest.inflateAndMeasure(
                context,
                WidgetRenderer.renderResponsive(
                    context = context,
                    size = WidgetSize.SIZE_2X2,
                    state = WidgetDisplayState.EMPTY,
                    artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                ),
                widthDp = w,
                heightDp = h,
            )
            assertEquals("Tap to open", root.findViewById<TextView>(R.id.widget_artist).text.toString())
        }
    }

    @Test
    fun nativeGraphicsMeasures14spTitleTallerOrEqualTo12spArtist() {
        val root = WidgetRendererTest.inflateAndMeasure(
            context,
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = WidgetDisplayState(
                    trackId = "1",
                    title = "Show Out",
                    artist = "Kid Cudi",
                    isPlaying = false,
                    source = WidgetPlaybackSource.LOCAL,
                ),
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 250,
            heightDp = 110,
        )
        val title = root.findViewById<android.widget.TextView>(R.id.widget_title)
        val artist = root.findViewById<android.widget.TextView>(R.id.widget_artist)
        assertTrue(
            "Expected 14sp title (${title.height}px) >= 12sp artist (${artist.height}px) and < 30px at mdpi",
            title.height >= artist.height && title.height < 30 && artist.height < 30,
        )
    }

    @Test
    fun rendersWideLayoutAtIncreasedFontScaleWithoutOverlapOrClipping() {
        val scaledConfig = Configuration(context.resources.configuration).apply {
            fontScale = 1.15f
        }
        val scaledContext = context.createConfigurationContext(scaledConfig)
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = scaledContext,
            widthDp = 220,
            heightDp = 110,
            verifyMetadataContainment = true,
        )

        val largeConfig = Configuration(context.resources.configuration).apply {
            fontScale = 1.30f
        }
        val largeContext = context.createConfigurationContext(largeConfig)
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = largeContext,
            widthDp = 220,
            heightDp = 110,
            verifyMetadataContainment = true,
        )

        val fourByOneOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = largeContext,
            widthDp = 295,
            heightDp = 132,
            verifyMetadataContainment = true,
            options = fourByOneOptions,
        )
    }

    @Test
    fun verifiesActualControlTouchTargetsAtThresholdAndNormalWideAllocations() {
        val thresholdOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 248)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 126)
        }
        WidgetRendererTest.assertWideLayoutInvariants(
            targetContext = context,
            widthDp = 248,
            heightDp = 126,
            verifyMetadataContainment = true,
            options = thresholdOptions,
        )

        val density = context.resources.displayMetrics.density
        val activeState = WidgetDisplayState(
            trackId = "touch-1",
            title = "Show Out",
            artist = "Kid Cudi",
            isPlaying = true,
            isLiked = true,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )

        val thresholdRoot = WidgetRendererTest.inflateAndMeasure(
            context,
            WidgetRenderer.renderResponsive(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = activeState,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                options = thresholdOptions,
            ),
            widthDp = 248,
            heightDp = 126,
        )
        val thresholdPlay = thresholdRoot.findViewById<View>(R.id.widget_btn_play_pause)
        assertEquals((48 * density).toInt(), thresholdPlay.height)
        assertTrue(
            "248dp regular threshold button width (${thresholdPlay.width}px) is narrower than 48dp (${48 * density}px)",
            thresholdPlay.width < (48 * density).toInt() && thresholdPlay.width >= (36 * density).toInt(),
        )

        val normalOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        for ((w, h) in listOf(295 to 132, 295 to 267)) {
            val regularRoot = WidgetRendererTest.inflateAndMeasure(
                context,
                WidgetRenderer.renderResponsive(
                    context = context,
                    size = WidgetSize.SIZE_4X2,
                    state = activeState,
                    artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                    options = normalOptions,
                ),
                widthDp = w,
                heightDp = h,
            )
            for (btnId in listOf(R.id.widget_btn_prev, R.id.widget_btn_play_pause, R.id.widget_btn_next)) {
                val btn = regularRoot.findViewById<View>(btnId)
                assertTrue(
                    "Expected full >=48dp touch target width & height at ${w}x${h}dp, got ${btn.width}x${btn.height}px",
                    btn.width >= (48 * density).toInt() && btn.height >= (48 * density).toInt(),
                )
            }
        }
    }

    @Test
    fun rendersTallScriptsAndRtlLocaleWithoutClippingOrHeartOverlap() {
        val statePairs = listOf(
            "รสหวาน" to "Solitude is Bliss With A Very Long Artist Name",
            "संगीत की दुनिया में खो जाएँ" to "कलाकार का लंबा नाम यहाँ दिखता है",
            "موسيقى رائعة جداً في الصباح" to "فنان طويل الاسم جداً للتجربة",
        )
        val fourByOneOptions = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 295)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 132)
        }
        val rtlConfig = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale("ar"))
            setLayoutDirection(java.util.Locale("ar"))
        }
        val rtlContext = context.createConfigurationContext(rtlConfig)

        for ((idx, pair) in statePairs.withIndex()) {
            val (titleText, artistText) = pair
            val targetCtx = if (idx == 2) rtlContext else context
            val state = WidgetDisplayState(
                trackId = "script-$idx",
                title = titleText,
                artist = artistText,
                isPlaying = false,
                isLiked = true,
                hasPrevious = true,
                hasNext = true,
                source = WidgetPlaybackSource.LOCAL,
            )
            for ((widthDp, heightDp, opts) in listOf(
                Triple(220, 110, null),
                Triple(295, 132, fourByOneOptions),
            )) {
                val root = WidgetRendererTest.inflateAndMeasure(
                    targetCtx,
                    WidgetRenderer.renderResponsive(
                        context = targetCtx,
                        size = WidgetSize.SIZE_4X2,
                        state = state,
                        artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
                        options = opts,
                    ),
                    widthDp = widthDp,
                    heightDp = heightDp,
                )
                val card = root.findViewById<View>(R.id.widget_root)
                val title = root.findViewById<TextView>(R.id.widget_title)
                val artist = root.findViewById<TextView>(R.id.widget_artist)
                val like = root.findViewById<View>(R.id.widget_btn_like)
                val controls = root.findViewById<View>(R.id.widget_controls_row)
                val cardBounds = WidgetRendererTest.bounds(root, card)
                val titleBounds = WidgetRendererTest.bounds(root, title)
                val visibleTitleBounds = android.graphics.Rect(
                    titleBounds.left + title.paddingLeft,
                    titleBounds.top + title.paddingTop,
                    titleBounds.right - title.paddingRight,
                    titleBounds.bottom - title.paddingBottom,
                )
                val likeBounds = WidgetRendererTest.bounds(root, like)
                val controlsBounds = WidgetRendererTest.bounds(root, controls)
                assertTrue("Controls overflowed card at ${widthDp}x${heightDp}dp for $titleText", cardBounds.contains(controlsBounds))
                assertTrue("Title overflowed card top/bottom at ${widthDp}x${heightDp}dp for $titleText", titleBounds.top >= cardBounds.top && titleBounds.bottom <= controlsBounds.top)
                assertTrue("Artist overlapped controls at ${widthDp}x${heightDp}dp for $titleText", WidgetRendererTest.bounds(root, artist).bottom <= controlsBounds.top)
                assertFalse("Title visible bounds overlapped heart at ${widthDp}x${heightDp}dp", android.graphics.Rect.intersects(visibleTitleBounds, likeBounds))
                assertFalse("Controls overlapped heart at ${widthDp}x${heightDp}dp", android.graphics.Rect.intersects(controlsBounds, likeBounds))
            }
        }
    }
}
