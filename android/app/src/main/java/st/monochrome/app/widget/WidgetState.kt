package st.monochrome.app.widget

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import st.monochrome.app.data.Track
import st.monochrome.app.data.artistLine
import st.monochrome.app.data.cover

enum class WidgetSize {
    SIZE_4X2,
    SIZE_2X2,
}

enum class WidgetPlaybackSource {
    LOCAL,
    REMOTE,
    RESUME,
    NONE,
}

data class WidgetPalette(
    val backgroundStartArgb: Int,
    val backgroundEndArgb: Int,
    val borderArgb: Int,
    val titleColorArgb: Int,
    val artistColorArgb: Int,
    val controlIconArgb: Int,
    val disabledControlIconArgb: Int,
    val playButtonBgArgb: Int,
    val playButtonIconArgb: Int,
    val likeFilledArgb: Int,
    val placeholderBgArgb: Int,
    val placeholderIconArgb: Int,
)

data class WidgetDisplayState(
    val trackId: String? = null,
    val albumId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artworkUri: String? = null,
    val isPlaying: Boolean = false,
    val isLiked: Boolean = false,
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
    val source: WidgetPlaybackSource = WidgetPlaybackSource.NONE,
) {
    val isActive: Boolean get() = !title.isNullOrBlank()

    /**
     * Normalized state key used to coalesce redundant playback events before artwork or RemoteViews work runs.
     */
    fun coalescingKey(): WidgetStateKey = WidgetStateKey(
        trackId = trackId,
        albumId = albumId,
        title = title,
        artist = artist,
        artworkUri = artworkUri,
        isPlaying = isPlaying,
        isLiked = isLiked,
        hasPrevious = hasPrevious,
        hasNext = hasNext,
        source = source,
    )

    companion object {
        val EMPTY = WidgetDisplayState()

        fun fromTrack(
            track: Track,
            isPlaying: Boolean,
            isLiked: Boolean = false,
            hasPrevious: Boolean,
            hasNext: Boolean,
            source: WidgetPlaybackSource,
        ): WidgetDisplayState = WidgetDisplayState(
            trackId = track.id,
            albumId = track.albumId,
            title = track.title,
            artist = track.artistLine,
            artworkUri = track.cover,
            isPlaying = isPlaying,
            isLiked = isLiked,
            hasPrevious = hasPrevious,
            hasNext = hasNext,
            source = source,
        )
    }
}

data class WidgetStateKey(
    val trackId: String?,
    val albumId: String?,
    val title: String?,
    val artist: String?,
    val artworkUri: String?,
    val isPlaying: Boolean,
    val isLiked: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    val source: WidgetPlaybackSource,
)

@Serializable
data class WidgetSnapshot(
    val trackId: String? = null,
    val albumId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artworkUri: String? = null,
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
) {
    /**
     * Restores display-only metadata. Cached snapshots never represent live playing state.
     */
    fun toPausedDisplayState(): WidgetDisplayState = if (title.isNullOrBlank()) {
        WidgetDisplayState.EMPTY
    } else {
        WidgetDisplayState(
            trackId = trackId,
            albumId = albumId,
            title = title,
            artist = artist,
            artworkUri = artworkUri,
            isPlaying = false,
            hasPrevious = hasPrevious,
            hasNext = hasNext,
            source = WidgetPlaybackSource.RESUME,
        )
    }
}

object WidgetSnapshotCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun encode(state: WidgetDisplayState): String? {
        if (!state.isActive) return null
        return json.encodeToString(
            WidgetSnapshot(
                trackId = state.trackId,
                albumId = state.albumId,
                title = state.title,
                artist = state.artist,
                artworkUri = state.artworkUri,
                hasPrevious = state.hasPrevious,
                hasNext = state.hasNext,
            ),
        )
    }

    fun decode(raw: String?): WidgetSnapshot? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<WidgetSnapshot>(raw) }.getOrNull()
    }
}

/**
 * Lightweight display-state persistence for process death and launcher recreation.
 */
class WidgetStateStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): WidgetDisplayState {
        val raw = prefs.getString(KEY_SNAPSHOT, null)
        return WidgetSnapshotCodec.decode(raw)?.toPausedDisplayState() ?: WidgetDisplayState.EMPTY
    }

    fun write(state: WidgetDisplayState) {
        val encoded = WidgetSnapshotCodec.encode(state)
        prefs.edit().apply {
            if (encoded == null) remove(KEY_SNAPSHOT) else putString(KEY_SNAPSHOT, encoded)
        }.apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_SNAPSHOT).apply()
    }

    private companion object {
        const val PREFS_NAME = "now_playing_widget"
        const val KEY_SNAPSHOT = "snapshot"
    }
}
