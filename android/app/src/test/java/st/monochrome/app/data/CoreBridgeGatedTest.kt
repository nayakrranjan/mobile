package st.monochrome.app.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import st.monochrome.core.ArtistRef
import st.monochrome.core.SavedTrack
import st.monochrome.core.StreamQuality
import st.monochrome.core.Track

class CoreBridgeGatedTest {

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

    private fun sampleTrack(id: String) = Track(
        id = id,
        title = "Track $id",
        artists = listOf(ArtistRef("a1", "Artist")),
        albumId = null,
        albumTitle = null,
        artwork = null,
        durationMs = 180_000L,
        explicit = false,
        trackNumber = null,
        discNumber = null,
        playable = true,
        isrc = null,
        releaseDate = null,
    )

    @Test
    fun initialSnapshotIsNotReadyAndOfferPublishesValueWithReadyAtomically() = runBlocking {
        val gated = Gated(emptyLibrary())

        // Initial non-authoritative empty library must never report ready=true.
        assertFalse(gated.snapshot.value.ready)
        assertTrue(gated.snapshot.value.value.liked.isEmpty())
        assertTrue(gated.flow.value.liked.isEmpty())

        val track = sampleTrack("fav-1")
        val updated = emptyLibrary().copy(liked = listOf(SavedTrack(track, 1000L)))
        gated.offer(updated, rev = 1uL)

        // Coherent snapshot contains both ready=true and the authoritative likedIds together.
        val snap = gated.snapshot.first()
        assertTrue(snap.ready)
        assertEquals(listOf("fav-1"), snap.value.liked.map { it.track.id })
        assertEquals(listOf("fav-1"), gated.flow.value.liked.map { it.track.id })
    }

    @Test
    fun staleRevisionDoesNotOverwriteNewerAuthoritativeSnapshot() {
        val gated = Gated(emptyLibrary())
        val newer = emptyLibrary().copy(liked = listOf(SavedTrack(sampleTrack("new"), 2000L)))
        val older = emptyLibrary().copy(liked = listOf(SavedTrack(sampleTrack("old"), 1000L)))

        gated.offer(newer, rev = 5uL)
        gated.offer(older, rev = 4uL)

        assertTrue(gated.snapshot.value.ready)
        assertEquals(listOf("new"), gated.snapshot.value.value.liked.map { it.track.id })
        assertEquals(listOf("new"), gated.flow.value.liked.map { it.track.id })
    }
}
