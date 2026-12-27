package st.monochrome.app.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetColorMathTest {

    @Test
    fun compositeOverBlendsAlphaCorrectly() {
        val white50 = WidgetColorMath.withAlpha(0xFFFFFF, 0.5f)
        val black = 0xFF000000.toInt()
        val composited = WidgetColorMath.compositeOver(white50, black)
        val r = (composited ushr 16) and 0xFF
        val g = (composited ushr 8) and 0xFF
        val b = composited and 0xFF
        assertEquals(255, (composited ushr 24) and 0xFF)
        assertTrue("Expected mid-gray channel, got $r", r in 126..129)
        assertEquals(r, g)
        assertEquals(g, b)
    }

    @Test
    fun contrastRatioAccountsForAlphaCompositing() {
        val bg = 0xFFFFFFFF.toInt()
        val opaqueBlack = 0xFF000000.toInt()
        val faintBlack = WidgetColorMath.withAlpha(0x000000, 0.25f)

        val fullRatio = WidgetColorMath.contrastRatio(opaqueBlack, bg)
        val alphaRatio = WidgetColorMath.contrastRatio(faintBlack, bg)

        assertTrue("Opaque black on white should be 21:1, got $fullRatio", fullRatio > 20.9)
        assertTrue("25% alpha black on white should have much lower contrast than opaque, got $alphaRatio", alphaRatio < 2.0)
    }

    @Test
    fun nullSwatchesReturnDefaultReadablePalette() {
        val palette = WidgetPaletteGenerator.fromSwatches(null)
        assertEquals(WidgetPaletteGenerator.DEFAULT, palette)
        assertReadable(palette)
    }

    @Test
    fun brightArtworkProducesDarkTextWithSufficientAlphaCompositedContrast() {
        val brightSwatches = SwatchCandidates(
            dominant = 0xFFF7F7FA.toInt(),
            lightMuted = 0xFFEFEFF4.toInt(),
            lightVibrant = 0xFFFFE6EA.toInt(),
            vibrant = 0xFFD91E43.toInt(),
        )
        val palette = WidgetPaletteGenerator.fromSwatches(brightSwatches)
        assertReadable(palette)
        assertTrue(
            "Bright cover should choose dark title foreground",
            WidgetColorMath.relativeLuminance(palette.titleColorArgb) < 0.2,
        )
    }

    @Test
    fun darkArtworkProducesLightTextWithSufficientAlphaCompositedContrast() {
        val darkSwatches = SwatchCandidates(
            dominant = 0xFF0D1B2A.toInt(),
            darkMuted = 0xFF132238.toInt(),
            darkVibrant = 0xFF1B3B6F.toInt(),
            vibrant = 0xFF3E92CC.toInt(),
        )
        val palette = WidgetPaletteGenerator.fromSwatches(darkSwatches)
        assertReadable(palette)
        assertTrue(
            "Dark cover should choose light title foreground",
            WidgetColorMath.relativeLuminance(palette.titleColorArgb) > 0.8,
        )
    }

    @Test
    fun neonSaturatedArtworkClampsAndMaintainsContrast() {
        val neonSwatches = SwatchCandidates(
            dominant = 0xFF00FF66.toInt(),
            vibrant = 0xFFFF00AA.toInt(),
            muted = 0xFF22DD55.toInt(),
        )
        val palette = WidgetPaletteGenerator.fromSwatches(neonSwatches)
        assertReadable(palette)
    }

    @Test
    fun midtoneArtworkEnforcesContrastAcrossBothGradientEnds() {
        val midSwatches = SwatchCandidates(
            dominant = 0xFF7F7F7F.toInt(),
            muted = 0xFF888888.toInt(),
            vibrant = 0xFF999999.toInt(),
        )
        val palette = WidgetPaletteGenerator.fromSwatches(midSwatches)
        assertReadable(palette)
    }

    @Test
    fun redArtworkKeepsFilledHeartReadable() {
        val redSwatches = SwatchCandidates(
            dominant = 0xFF8B1A1A.toInt(),
            darkMuted = 0xFF5A1414.toInt(),
            vibrant = 0xFFE53935.toInt(),
        )
        val palette = WidgetPaletteGenerator.fromSwatches(redSwatches)
        assertReadable(palette)
    }

    private fun assertReadable(p: WidgetPalette) {
        for (bg in listOf(p.backgroundStartArgb, p.backgroundEndArgb)) {
            val titleContrast = WidgetColorMath.contrastRatio(p.titleColorArgb, bg)
            val artistContrast = WidgetColorMath.contrastRatio(p.artistColorArgb, bg)
            val controlContrast = WidgetColorMath.contrastRatio(p.controlIconArgb, bg)
            assertTrue("Title contrast $titleContrast < ${WidgetColorMath.MIN_TITLE_CONTRAST}", titleContrast >= WidgetColorMath.MIN_TITLE_CONTRAST)
            assertTrue("Artist contrast $artistContrast < ${WidgetColorMath.MIN_ARTIST_CONTRAST}", artistContrast >= WidgetColorMath.MIN_ARTIST_CONTRAST)
            assertTrue("Control contrast $controlContrast < ${WidgetColorMath.MIN_CONTROL_CONTRAST}", controlContrast >= WidgetColorMath.MIN_CONTROL_CONTRAST)
        }
        val playIconContrast = WidgetColorMath.contrastRatio(p.playButtonIconArgb, p.playButtonBgArgb)
        assertTrue("Play icon contrast $playIconContrast < ${WidgetColorMath.MIN_CONTROL_CONTRAST}", playIconContrast >= WidgetColorMath.MIN_CONTROL_CONTRAST)
        for (bg in listOf(p.backgroundStartArgb, p.backgroundEndArgb)) {
            val likeContrast = WidgetColorMath.contrastRatio(p.likeFilledArgb, bg)
            assertTrue("Filled heart contrast $likeContrast < ${WidgetColorMath.MIN_ARTIST_CONTRAST}", likeContrast >= WidgetColorMath.MIN_ARTIST_CONTRAST)
        }
    }
}
