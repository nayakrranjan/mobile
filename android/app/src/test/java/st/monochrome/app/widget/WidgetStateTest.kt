package st.monochrome.app.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetStateTest {

    @Test
    fun snapshotRoundTripRestoresPausedResumeStateOnly() {
        val live = WidgetDisplayState(
            trackId = "t-123",
            albumId = "a-456",
            title = "Ventura",
            artist = "Vincen García",
            artworkUri = "https://example.com/cover.jpg",
            isPlaying = true,
            isLiked = true,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )

        val encoded = WidgetSnapshotCodec.encode(live)
        val decoded = WidgetSnapshotCodec.decode(encoded)
        val restored = decoded?.toPausedDisplayState()

        assertEquals("t-123", restored?.trackId)
        assertEquals("a-456", restored?.albumId)
        assertEquals("Ventura", restored?.title)
        assertEquals("Vincen García", restored?.artist)
        assertEquals("https://example.com/cover.jpg", restored?.artworkUri)
        assertTrue(restored?.hasPrevious == true)
        assertTrue(restored?.hasNext == true)
        assertFalse("Cached snapshot must never report live playing state", restored?.isPlaying ?: true)
        assertFalse("Cached snapshot must not treat stale favourite state as authoritative", restored?.isLiked ?: true)
        assertFalse("Cached snapshot must mark favourite state as unknown until Library initializes", restored?.isLikeKnown ?: true)
        assertEquals(WidgetPlaybackSource.RESUME, restored?.source)
    }

    @Test
    fun emptyStateDoesNotEncodeSnapshot() {
        assertNull(WidgetSnapshotCodec.encode(WidgetDisplayState.EMPTY))
        assertNull(WidgetSnapshotCodec.decode("not-valid-json"))
        assertNull(WidgetSnapshotCodec.decode(""))
    }

    @Test
    fun blankSnapshotTitleMapsToEmptyState() {
        val snapshot = WidgetSnapshot(trackId = "1", title = "   ", artist = "Artist")
        assertEquals(WidgetDisplayState.EMPTY, snapshot.toPausedDisplayState())
    }

    @Test
    fun coalescingKeyMatchesIdenticalStatesAndDetectsVisualChanges() {
        val base = WidgetDisplayState(
            trackId = "1",
            albumId = "a1",
            title = "04.00 A.M.",
            artist = "Solitude is Bliss",
            artworkUri = "https://example.com/art.jpg",
            isPlaying = false,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )
        val duplicate = base.copy()
        val toggledPlay = base.copy(isPlaying = true)
        val toggledLike = base.copy(isLiked = true)
        val unknownLike = base.copy(isLikeKnown = false)
        val switchedSource = base.copy(source = WidgetPlaybackSource.REMOTE)

        assertEquals(base.coalescingKey(), duplicate.coalescingKey())
        assertNotEquals(base.coalescingKey(), toggledPlay.coalescingKey())
        assertNotEquals(base.coalescingKey(), toggledLike.coalescingKey())
        assertNotEquals(base.coalescingKey(), unknownLike.coalescingKey())
        assertNotEquals(base.coalescingKey(), switchedSource.coalescingKey())
    }
}
