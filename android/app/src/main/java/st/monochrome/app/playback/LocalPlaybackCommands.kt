package st.monochrome.app.playback

import androidx.media3.common.Player

/**
 * Shared local playback command semantics used by both in-app UI ([PlayerConnection])
 * and background widget dispatch ([st.monochrome.app.widget.WidgetActionDispatcher]).
 */
internal object LocalPlaybackCommands {
    const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L

    fun toggle(player: Player) {
        if (player.playerError != null) {
            if (player.mediaItemCount == 0) return
            player.prepare()
            player.play()
        } else if (player.isPlaying || player.playWhenReady) {
            player.pause()
        } else {
            if (player.mediaItemCount == 0) return
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekTo(player.currentMediaItemIndex, 0)
            } else if (player.playbackState == Player.STATE_IDLE) {
                player.prepare()
            }
            player.play()
        }
    }

    fun next(player: Player): Boolean {
        if (player.mediaItemCount == 0 || !player.hasNextMediaItem()) return false
        player.seekToNextMediaItem()
        return true
    }

    fun previous(player: Player, restartIfWithinTrack: Boolean = true): Boolean {
        if (player.mediaItemCount == 0) return false
        if (player.currentPosition > PREVIOUS_RESTART_THRESHOLD_MS) {
            player.seekTo(0)
            return true
        }
        if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
            return true
        }
        if (restartIfWithinTrack) {
            player.seekTo(0)
            return true
        }
        return false
    }
}
