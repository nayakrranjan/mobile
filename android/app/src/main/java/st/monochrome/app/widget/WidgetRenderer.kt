package st.monochrome.app.widget

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.LruCache
import android.view.View
import android.widget.RemoteViews
import st.monochrome.app.R

data class WidgetActionPendingIntents(
    val openPlayer: PendingIntent? = null,
    val togglePlayPause: PendingIntent? = null,
    val previous: PendingIntent? = null,
    val next: PendingIntent? = null,
    val toggleLike: PendingIntent? = null,
)

internal data class WidgetRenderSpec(
    val title: String,
    val artist: String,
    val isActive: Boolean,
    val isPlaying: Boolean,
    val isLiked: Boolean,
    val likeVisible: Boolean,
    val prevEnabled: Boolean,
    val nextEnabled: Boolean,
    val showArtwork: Boolean,
    val titleColorArgb: Int,
    val artistColorArgb: Int,
    val prevTintArgb: Int,
    val playPauseTintArgb: Int,
    val nextTintArgb: Int,
    val likeTintArgb: Int,
    val playPauseContentDesc: String,
    val likeContentDesc: String,
)

internal data class WidgetStrings(
    val nothingPlaying: String,
    val tapToOpen: String,
    val unknownTrack: String,
    val unknownArtist: String,
    val playLabel: String,
    val pauseLabel: String,
    val likeLabel: String,
    val unlikeLabel: String,
)

internal object WidgetRenderSpecMapper {
    // Matches res/drawable/widget_2x2_scrim.xml (#A6000000 at center, #E6000000 at bottom).
    const val SCRIM_BOTTOM_ARGB = 0xE6000000.toInt()
    const val SCRIM_MID_ARGB = 0xA6000000.toInt()

    fun map(
        size: WidgetSize,
        state: WidgetDisplayState,
        palette: WidgetPalette,
        hasArtworkBitmap: Boolean,
        strings: WidgetStrings,
    ): WidgetRenderSpec {
        val active = state.isActive
        val title = when {
            !active -> strings.nothingPlaying
            state.title.isNullOrBlank() -> strings.unknownTrack
            else -> state.title
        }
        val artist = when {
            !active -> strings.tapToOpen
            state.artist.isNullOrBlank() -> strings.unknownArtist
            else -> state.artist
        }

        val playing = active && state.isPlaying
        val liked = active && state.isLikeKnown && state.isLiked
        val likeVisible = size == WidgetSize.SIZE_4X2 && active && state.isLikeKnown
        val prevEnabled = active
        val nextEnabled = active && state.hasNext

        val titleColor: Int
        val artistColor: Int
        if (size == WidgetSize.SIZE_2X2) {
            // 2x2 text always sits over the dark bottom scrim; validate against composited scrim colors.
            val compositedBottom = WidgetColorMath.compositeOver(SCRIM_BOTTOM_ARGB, palette.backgroundEndArgb)
            val compositedMid = WidgetColorMath.compositeOver(SCRIM_MID_ARGB, palette.backgroundStartArgb)
            titleColor = WidgetColorMath.pickReadableForeground(
                bgStart = compositedMid,
                bgEnd = compositedBottom,
                alpha = 1f,
                minContrast = WidgetColorMath.MIN_TITLE_CONTRAST,
                preferLight = true,
            )
            artistColor = WidgetColorMath.pickReadableForeground(
                bgStart = compositedMid,
                bgEnd = compositedBottom,
                alpha = 0.88f,
                minContrast = WidgetColorMath.MIN_ARTIST_CONTRAST,
                preferLight = true,
            )
        } else {
            titleColor = palette.titleColorArgb
            artistColor = palette.artistColorArgb
        }

        val likeTint = if (liked) palette.likeFilledArgb else palette.controlIconArgb

        return WidgetRenderSpec(
            title = title,
            artist = artist,
            isActive = active,
            isPlaying = playing,
            isLiked = liked,
            likeVisible = likeVisible,
            prevEnabled = prevEnabled,
            nextEnabled = nextEnabled,
            showArtwork = active && hasArtworkBitmap,
            titleColorArgb = titleColor,
            artistColorArgb = artistColor,
            prevTintArgb = if (prevEnabled) palette.controlIconArgb else palette.disabledControlIconArgb,
            playPauseTintArgb = if (active) palette.controlIconArgb else palette.disabledControlIconArgb,
            nextTintArgb = if (nextEnabled) palette.controlIconArgb else palette.disabledControlIconArgb,
            likeTintArgb = likeTint,
            playPauseContentDesc = if (playing) strings.pauseLabel else strings.playLabel,
            likeContentDesc = if (liked) strings.unlikeLabel else strings.likeLabel,
        )
    }
}

/**
 * Shared RemoteViews renderer for both 4x2 (playback) and 2x2 (artwork) home-screen widgets.
 */
object WidgetRenderer {
    private val backgroundCache = LruCache<String, Bitmap>(8)

    fun render(
        context: Context,
        size: WidgetSize,
        state: WidgetDisplayState,
        artwork: WidgetArtworkResult,
        actions: WidgetActionPendingIntents? = null,
    ): RemoteViews {
        val palette = if (state.isActive) artwork.palette else WidgetPaletteGenerator.DEFAULT
        val strings = WidgetStrings(
            nothingPlaying = context.getString(R.string.widget_nothing_playing),
            tapToOpen = context.getString(R.string.widget_tap_to_open),
            unknownTrack = context.getString(R.string.playlist_import_unknown_track),
            unknownArtist = context.getString(R.string.common_unknown_artist),
            playLabel = context.getString(R.string.action_play),
            pauseLabel = context.getString(R.string.player_pause),
            likeLabel = context.getString(R.string.player_like),
            unlikeLabel = context.getString(R.string.player_unlike),
        )
        val spec = WidgetRenderSpecMapper.map(
            size = size,
            state = state,
            palette = palette,
            hasArtworkBitmap = artwork.bitmap != null,
            strings = strings,
        )

        val layoutId = when (size) {
            WidgetSize.SIZE_4X2 -> R.layout.widget_now_playing_4x2
            WidgetSize.SIZE_2X2 -> R.layout.widget_now_playing_2x2
        }
        val views = RemoteViews(context.packageName, layoutId)

        views.setTextViewText(R.id.widget_title, spec.title)
        views.setTextColor(R.id.widget_title, spec.titleColorArgb)
        views.setTextViewText(R.id.widget_artist, spec.artist)
        views.setTextColor(R.id.widget_artist, spec.artistColorArgb)

        actions?.openPlayer?.let { views.setOnClickPendingIntent(R.id.widget_root, it) }

        when (size) {
            WidgetSize.SIZE_4X2 -> renderWide(views, spec, palette, artwork.bitmap, actions)
            WidgetSize.SIZE_2X2 -> renderCompact(views, spec, palette, artwork.bitmap)
        }

        return views
    }

    private fun renderWide(
        views: RemoteViews,
        spec: WidgetRenderSpec,
        palette: WidgetPalette,
        artworkBitmap: Bitmap?,
        actions: WidgetActionPendingIntents?,
    ) {
        val bgBitmap = getOrCreateBackground(
            key = "4x2:${palette.backgroundStartArgb}:${palette.backgroundEndArgb}:${palette.borderArgb}",
            width = BG_4X2_WIDTH_PX,
            height = BG_4X2_HEIGHT_PX,
            radius = CARD_RADIUS_4X2_PX,
            startArgb = palette.backgroundStartArgb,
            endArgb = palette.backgroundEndArgb,
            borderArgb = palette.borderArgb,
        )
        views.setImageViewBitmap(R.id.widget_bg, bgBitmap)

        if (spec.showArtwork && artworkBitmap != null) {
            views.setImageViewBitmap(R.id.widget_artwork, artworkBitmap)
            views.setViewVisibility(R.id.widget_artwork_fallback, View.GONE)
        } else {
            val placeholder = getOrCreateBackground(
                key = "ph:${palette.placeholderBgArgb}",
                width = PLACEHOLDER_SIDE_PX,
                height = PLACEHOLDER_SIDE_PX,
                radius = ARTWORK_RADIUS_PX,
                startArgb = palette.placeholderBgArgb,
                endArgb = palette.placeholderBgArgb,
                borderArgb = 0,
            )
            views.setImageViewBitmap(R.id.widget_artwork, placeholder)
            views.setInt(R.id.widget_artwork_fallback, "setColorFilter", palette.placeholderIconArgb)
            views.setViewVisibility(R.id.widget_artwork_fallback, View.VISIBLE)
        }

        if (spec.likeVisible) {
            views.setViewVisibility(R.id.widget_btn_like, View.VISIBLE)
            views.setImageViewResource(
                R.id.widget_btn_like,
                if (spec.isLiked) R.drawable.widget_ic_heart_filled else R.drawable.widget_ic_heart_outline,
            )
            views.setInt(R.id.widget_btn_like, "setColorFilter", spec.likeTintArgb)
            views.setContentDescription(R.id.widget_btn_like, spec.likeContentDesc)
            views.setBoolean(R.id.widget_btn_like, "setEnabled", true)
            views.setOnClickPendingIntent(R.id.widget_btn_like, actions?.toggleLike)
        } else {
            views.setViewVisibility(R.id.widget_btn_like, View.GONE)
            views.setBoolean(R.id.widget_btn_like, "setEnabled", false)
            views.setOnClickPendingIntent(R.id.widget_btn_like, null)
        }

        views.setInt(R.id.widget_btn_prev, "setColorFilter", spec.prevTintArgb)
        views.setBoolean(R.id.widget_btn_prev, "setEnabled", spec.prevEnabled)
        views.setOnClickPendingIntent(R.id.widget_btn_prev, if (spec.prevEnabled) actions?.previous else null)

        views.setImageViewResource(
            R.id.widget_btn_play_pause,
            if (spec.isPlaying) R.drawable.widget_ic_pause else R.drawable.widget_ic_play,
        )
        views.setContentDescription(R.id.widget_btn_play_pause, spec.playPauseContentDesc)
        views.setInt(R.id.widget_btn_play_pause, "setColorFilter", spec.playPauseTintArgb)
        views.setBoolean(R.id.widget_btn_play_pause, "setEnabled", spec.isActive)
        views.setOnClickPendingIntent(R.id.widget_btn_play_pause, if (spec.isActive) actions?.togglePlayPause else null)

        views.setInt(R.id.widget_btn_next, "setColorFilter", spec.nextTintArgb)
        views.setBoolean(R.id.widget_btn_next, "setEnabled", spec.nextEnabled)
        views.setOnClickPendingIntent(R.id.widget_btn_next, if (spec.nextEnabled) actions?.next else null)
    }

    private fun renderCompact(
        views: RemoteViews,
        spec: WidgetRenderSpec,
        palette: WidgetPalette,
        artworkBitmap: Bitmap?,
    ) {
        if (spec.showArtwork && artworkBitmap != null) {
            views.setViewVisibility(R.id.widget_bg, View.GONE)
            views.setViewVisibility(R.id.widget_artwork, View.VISIBLE)
            views.setImageViewBitmap(R.id.widget_artwork, artworkBitmap)
            views.setViewVisibility(R.id.widget_artwork_fallback, View.GONE)
        } else {
            val bgBitmap = getOrCreateBackground(
                key = "2x2:${palette.backgroundStartArgb}:${palette.backgroundEndArgb}:${palette.borderArgb}",
                width = BG_2X2_SIDE_PX,
                height = BG_2X2_SIDE_PX,
                radius = CARD_RADIUS_2X2_PX,
                startArgb = palette.backgroundStartArgb,
                endArgb = palette.backgroundEndArgb,
                borderArgb = palette.borderArgb,
            )
            views.setViewVisibility(R.id.widget_bg, View.VISIBLE)
            views.setImageViewBitmap(R.id.widget_bg, bgBitmap)
            views.setViewVisibility(R.id.widget_artwork, View.GONE)
            views.setInt(R.id.widget_artwork_fallback, "setColorFilter", palette.placeholderIconArgb)
            views.setViewVisibility(R.id.widget_artwork_fallback, View.VISIBLE)
        }
    }

    private fun getOrCreateBackground(
        key: String,
        width: Int,
        height: Int,
        radius: Float,
        startArgb: Int,
        endArgb: Int,
        borderArgb: Int,
    ): Bitmap {
        backgroundCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), startArgb, endArgb, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        if (borderArgb != 0) {
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = borderArgb
            }
            val inset = 0.75f
            canvas.drawRoundRect(
                RectF(inset, inset, width - inset, height - inset),
                radius,
                radius,
                strokePaint,
            )
        }
        backgroundCache.put(key, bitmap)
        return bitmap
    }

    private const val BG_4X2_WIDTH_PX = 240
    private const val BG_4X2_HEIGHT_PX = 120
    private const val BG_2X2_SIDE_PX = 200
    private const val PLACEHOLDER_SIDE_PX = 120
    private const val CARD_RADIUS_4X2_PX = 18f
    private const val CARD_RADIUS_2X2_PX = 20f
    private const val ARTWORK_RADIUS_PX = 12f
}
