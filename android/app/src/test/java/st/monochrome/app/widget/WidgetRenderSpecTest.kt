package st.monochrome.app.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetRenderSpecTest {

    private val strings = WidgetStrings(
        nothingPlaying = "Nothing playing",
        tapToOpen = "Tap to open Monochrome",
        tapToOpenCompact = "Tap to open",
        unknownTrack = "Unknown track",
        unknownArtist = "Unknown artist",
        playLabel = "Play",
        pauseLabel = "Pause",
        likeLabel = "Like",
        unlikeLabel = "Unlike",
    )

    @Test
    fun playingStateShowsPauseActiveControlsAndLikeState() {
        val state = WidgetDisplayState(
            trackId = "1",
            title = "Show Out",
            artist = "Kid Cudi, Skepta, Pop Smoke",
            artworkUri = "https://example.com/art.jpg",
            isPlaying = true,
            isLiked = true,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )
        val palette = WidgetPaletteGenerator.fromSwatches(
            SwatchCandidates(dominant = 0xFF281C3A.toInt(), vibrant = 0xFFD94F3D.toInt()),
        )

        val spec = WidgetRenderSpecMapper.map(WidgetSize.SIZE_4X2, state, palette, hasArtworkBitmap = true, strings = strings)

        assertEquals("Show Out", spec.title)
        assertEquals("Kid Cudi, Skepta, Pop Smoke", spec.artist)
        assertTrue(spec.isActive)
        assertTrue(spec.isPlaying)
        assertTrue(spec.isLiked)
        assertTrue(spec.likeVisible)
        assertTrue(spec.prevEnabled)
        assertTrue(spec.nextEnabled)
        assertTrue(spec.showArtwork)
        assertEquals("Pause", spec.playPauseContentDesc)
        assertEquals("Unlike", spec.likeContentDesc)
        assertEquals(palette.likeFilledArgb, spec.likeTintArgb)
    }

    @Test
    fun pausedAndUnlikedStateShowPlayAndOutlinedLike() {
        val paused = WidgetDisplayState(
            trackId = "1",
            title = "Show Out",
            artist = "Kid Cudi",
            isPlaying = false,
            isLiked = false,
            hasPrevious = false,
            hasNext = false,
            source = WidgetPlaybackSource.RESUME,
        )
        val spec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_4X2,
            paused,
            WidgetPaletteGenerator.DEFAULT,
            hasArtworkBitmap = false,
            strings = strings,
        )

        assertFalse(spec.isPlaying)
        assertFalse(spec.isLiked)
        assertTrue(spec.likeVisible)
        assertTrue(spec.prevEnabled)
        assertFalse(spec.nextEnabled)
        assertFalse(spec.showArtwork)
        assertEquals("Play", spec.playPauseContentDesc)
        assertEquals("Like", spec.likeContentDesc)
        assertEquals(WidgetPaletteGenerator.DEFAULT.controlIconArgb, spec.likeTintArgb)
    }

    @Test
    fun emptyStateHidesLikeAndDisablesControls() {
        val spec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_4X2,
            WidgetDisplayState.EMPTY,
            WidgetPaletteGenerator.DEFAULT,
            hasArtworkBitmap = false,
            strings = strings,
        )

        assertFalse(spec.isActive)
        assertFalse(spec.isPlaying)
        assertFalse(spec.likeVisible)
        assertFalse(spec.prevEnabled)
        assertFalse(spec.nextEnabled)
        assertEquals("Nothing playing", spec.title)
        assertEquals("Tap to open Monochrome", spec.artist)
    }

    @Test
    fun unknownFavouriteStateHidesHeartButtonUntilLibraryAuthoritative() {
        val state = WidgetDisplayState(
            trackId = "5",
            title = "Cold Start Track",
            artist = "Artist",
            isPlaying = false,
            isLiked = false,
            isLikeKnown = false,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.RESUME,
        )
        val spec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_4X2,
            state,
            WidgetPaletteGenerator.DEFAULT,
            hasArtworkBitmap = false,
            strings = strings,
        )

        assertTrue(spec.isActive)
        assertFalse("Heart button must remain hidden before library is authoritative", spec.likeVisible)
        assertFalse(spec.isLiked)
    }

    @Test
    fun compactWidgetNeverShowsLikeAndMaintainsReadableContrastOverWhiteArtwork() {
        val pureWhiteArtwork = 0xFFFFFFFF.toInt()
        val brightPalette = WidgetPaletteGenerator.fromSwatches(
            SwatchCandidates(dominant = pureWhiteArtwork, lightMuted = 0xFFF5F5F5.toInt()),
        )
        val state = WidgetDisplayState(
            trackId = "9",
            title = "Bright Cover Track",
            artist = "",
            isPlaying = false,
            isLiked = true,
            source = WidgetPlaybackSource.REMOTE,
        )

        val spec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_2X2,
            state,
            brightPalette,
            hasArtworkBitmap = true,
            strings = strings,
        )

        assertFalse(spec.likeVisible)
        assertEquals("Unknown artist", spec.artist)

        val midOverWhite = WidgetColorMath.compositeOver(WidgetRenderSpecMapper.SCRIM_MID_ARGB, pureWhiteArtwork)
        val bottomOverWhite = WidgetColorMath.compositeOver(WidgetRenderSpecMapper.SCRIM_BOTTOM_ARGB, pureWhiteArtwork)
        for (bg in listOf(midOverWhite, bottomOverWhite)) {
            val titleContrast = WidgetColorMath.contrastRatio(spec.titleColorArgb, bg)
            val artistContrast = WidgetColorMath.contrastRatio(spec.artistColorArgb, bg)
            assertTrue("2x2 title contrast $titleContrast < ${WidgetColorMath.MIN_TITLE_CONTRAST}", titleContrast >= WidgetColorMath.MIN_TITLE_CONTRAST)
            assertTrue("2x2 artist contrast $artistContrast < ${WidgetColorMath.MIN_ARTIST_CONTRAST}", artistContrast >= WidgetColorMath.MIN_ARTIST_CONTRAST)
        }
    }

    @Test
    fun emptyStateUsesShortSubtitleForCompactAndFullSubtitleForWide() {
        val compactSpec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_2X2,
            WidgetDisplayState.EMPTY,
            WidgetPaletteGenerator.DEFAULT,
            hasArtworkBitmap = false,
            strings = strings,
        )
        val wideSpec = WidgetRenderSpecMapper.map(
            WidgetSize.SIZE_4X2,
            WidgetDisplayState.EMPTY,
            WidgetPaletteGenerator.DEFAULT,
            hasArtworkBitmap = false,
            strings = strings,
        )

        assertEquals("Nothing playing", compactSpec.title)
        assertEquals("Tap to open", compactSpec.artist)
        assertEquals("Nothing playing", wideSpec.title)
        assertEquals("Tap to open Monochrome", wideSpec.artist)
    }
}
