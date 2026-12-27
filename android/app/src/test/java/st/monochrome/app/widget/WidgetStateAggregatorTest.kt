package st.monochrome.app.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetStateAggregatorTest {

    private fun track(
        id: String,
        title: String = "Title $id",
        artist: String = "Artist $id",
        playing: Boolean = false,
        hasPrev: Boolean = false,
        hasNext: Boolean = false,
    ) = WidgetTrackSnapshot(
        trackId = id,
        albumId = "album-$id",
        title = title,
        artist = artist,
        artworkUri = "https://example.com/$id.jpg",
        isPlaying = playing,
        hasPrevious = hasPrev,
        hasNext = hasNext,
    )

    @Test
    fun selectsLocalPlayingAndPausedStatesWithTransportAndLikeStatus() {
        val localPlaying = LocalPlayerSnapshot.Active(track("1", playing = true, hasPrev = true, hasNext = true))
        val playingState = WidgetStateAggregator.select(
            local = localPlaying,
            remote = null,
            partyFollowing = false,
            resumeFallback = null,
            likedIds = setOf("1"),
            libraryReady = true,
        )

        assertEquals(WidgetPlaybackSource.LOCAL, playingState.source)
        assertTrue(playingState.isPlaying)
        assertTrue(playingState.isLikeKnown)
        assertTrue(playingState.isLiked)
        assertTrue(playingState.hasPrevious)
        assertTrue(playingState.hasNext)

        val localPaused = LocalPlayerSnapshot.Active(track("1", playing = false, hasPrev = true, hasNext = false))
        val pausedState = WidgetStateAggregator.select(
            local = localPaused,
            remote = null,
            partyFollowing = false,
            resumeFallback = null,
            likedIds = emptySet(),
            libraryReady = true,
        )

        assertFalse(pausedState.isPlaying)
        assertFalse(pausedState.isLiked)
        assertFalse(pausedState.hasNext)
    }

    @Test
    fun emptyLocalReturnsEmptyWithoutFallingBackToResume() {
        val state = WidgetStateAggregator.select(
            local = LocalPlayerSnapshot.Empty,
            remote = null,
            partyFollowing = false,
            resumeFallback = track("old", playing = false),
            likedIds = setOf("old"),
            libraryReady = true,
        )

        assertEquals(WidgetDisplayState.EMPTY, state)
        assertEquals(WidgetPlaybackSource.NONE, state.source)
    }

    @Test
    fun coldStartResumeFallbackNeverMarksPlayingAndRespectsLibraryReadiness() {
        // Even if the input snapshot carried playing=true, resume fallback must force isPlaying=false.
        val resume = track("resume-1", playing = true, hasPrev = true, hasNext = true)

        val initializing = WidgetStateAggregator.select(
            local = null,
            remote = null,
            partyFollowing = false,
            resumeFallback = resume,
            likedIds = setOf("resume-1"),
            libraryReady = false,
        )
        assertEquals(WidgetPlaybackSource.RESUME, initializing.source)
        assertFalse(initializing.isPlaying)
        assertFalse("Heart must stay unknown until library is authoritative", initializing.isLikeKnown)
        assertFalse(initializing.isLiked)

        val ready = WidgetStateAggregator.select(
            local = null,
            remote = null,
            partyFollowing = false,
            resumeFallback = resume,
            likedIds = setOf("resume-1"),
            libraryReady = true,
        )
        assertEquals(WidgetPlaybackSource.RESUME, ready.source)
        assertFalse(ready.isPlaying)
        assertTrue(ready.isLikeKnown)
        assertTrue(ready.isLiked)
    }

    @Test
    fun remoteTakesPrecedenceUnlessPartyFollowingThenFallsBackCleanly() {
        val local = LocalPlayerSnapshot.Active(track("local-1", playing = false, hasPrev = false, hasNext = true))
        val remote = RemotePlaybackSnapshot(track("remote-2", playing = true, hasPrev = true, hasNext = false))

        val remoteSelected = WidgetStateAggregator.select(
            local = local,
            remote = remote,
            partyFollowing = false,
            resumeFallback = null,
            likedIds = setOf("remote-2"),
            libraryReady = true,
        )
        assertEquals("remote-2", remoteSelected.trackId)
        assertEquals(WidgetPlaybackSource.REMOTE, remoteSelected.source)
        assertTrue(remoteSelected.isPlaying)
        assertTrue(remoteSelected.isLiked)

        // When following a party host, remote Connect state must not override local party playback.
        val partySelected = WidgetStateAggregator.select(
            local = local,
            remote = remote,
            partyFollowing = true,
            resumeFallback = null,
            likedIds = setOf("remote-2"),
            libraryReady = true,
        )
        assertEquals("local-1", partySelected.trackId)
        assertEquals(WidgetPlaybackSource.LOCAL, partySelected.source)
        assertFalse(partySelected.isPlaying)
        assertFalse(partySelected.isLiked)

        // Disconnecting remote falls back to local.
        val disconnected = WidgetStateAggregator.select(
            local = local,
            remote = null,
            partyFollowing = false,
            resumeFallback = null,
            likedIds = emptySet(),
            libraryReady = true,
        )
        assertEquals("local-1", disconnected.trackId)
        assertEquals(WidgetPlaybackSource.LOCAL, disconnected.source)
    }
}
