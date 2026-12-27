package st.monochrome.app.widget

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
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
            widthDp = 250,
            heightDp = 125,
            verifyMetadataContainment = true,
        )
    }
}
