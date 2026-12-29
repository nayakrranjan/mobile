package st.monochrome.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.util.SizeF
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
    val tapToOpenCompact: String = tapToOpen,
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
            !active -> if (size == WidgetSize.SIZE_2X2) strings.tapToOpenCompact else strings.tapToOpen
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
        layoutIdOverride: Int? = null,
    ): RemoteViews {
        val palette = if (state.isActive) artwork.palette else WidgetPaletteGenerator.DEFAULT
        val strings = WidgetStrings(
            nothingPlaying = context.getString(R.string.widget_nothing_playing),
            tapToOpen = context.getString(R.string.widget_tap_to_open),
            tapToOpenCompact = context.getString(R.string.widget_tap_to_open_compact),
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

        val layoutId = layoutIdOverride ?: when (size) {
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

    /**
     * Renders responsive widget layouts:
     * - On API 31+ without explicit [options], returns a [SizeF]-keyed [RemoteViews] mapping so
     *   supported launchers pick the best variant dynamically per widget instance.
     * - On API 26-30 or when explicit [options] are supplied, selects a single variant using
     *   AppWidgetManager size bounds.
     */
    fun renderResponsive(
        context: Context,
        size: WidgetSize,
        state: WidgetDisplayState,
        artwork: WidgetArtworkResult,
        actions: WidgetActionPendingIntents? = null,
        options: Bundle? = null,
    ): RemoteViews {
        if (size == WidgetSize.SIZE_2X2) {
            return render(context, size, state, artwork, actions, R.layout.widget_now_playing_2x2)
        }
        if (options == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val compactMin = render(context, size, state, artwork, actions, R.layout.widget_now_playing_4x2)
            val regular = render(context, size, state, artwork, actions, R.layout.widget_now_playing_wide_regular)
            return RemoteViews(
                mapOf(
                    SizeF(WIDE_COMPACT_WIDTH_DP.toFloat(), WIDE_COMPACT_HEIGHT_DP.toFloat()) to compactMin,
                    SizeF(WIDE_REGULAR_MIN_WIDTH_DP.toFloat(), WIDE_REGULAR_MIN_HEIGHT_DP.toFloat()) to regular,
                ),
            )
        }
        val isLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val layoutId = selectWideLayout(options, isLandscape)
        return render(context, size, state, artwork, actions, layoutId)
    }

    internal fun selectWideLayout(options: Bundle?, isLandscape: Boolean = false): Int {
        if (options == null) return R.layout.widget_now_playing_4x2
        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        val maxWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
        val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        val effectiveWidth = if (isLandscape && maxWidth > 0) maxWidth else if (minWidth > 0) minWidth else maxWidth
        val effectiveHeight = if (!isLandscape && maxHeight > 0) maxHeight else if (minHeight > 0) minHeight else maxHeight
        val meetsWidth = effectiveWidth == 0 || effectiveWidth >= WIDE_REGULAR_MIN_WIDTH_DP
        return if (meetsWidth && effectiveHeight >= WIDE_REGULAR_MIN_HEIGHT_DP) {
            R.layout.widget_now_playing_wide_regular
        } else {
            R.layout.widget_now_playing_4x2
        }
    }

    private fun renderWide(
        views: RemoteViews,
        spec: WidgetRenderSpec,
        palette: WidgetPalette,
        artworkBitmap: Bitmap?,
        actions: WidgetActionPendingIntents?,
    ) {
        val useOutlineClip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val bgBitmap = getOrCreateBackground(
            key = "4x2:$useOutlineClip:${palette.backgroundStartArgb}:${palette.backgroundEndArgb}",
            width = if (useOutlineClip) BG_OUTLINE_SIDE_PX else BG_4X2_WIDTH_PX,
            height = if (useOutlineClip) BG_OUTLINE_SIDE_PX else BG_4X2_HEIGHT_PX,
            radius = if (useOutlineClip) 0f else CARD_RADIUS_4X2_PX,
            startArgb = palette.backgroundStartArgb,
            endArgb = palette.backgroundEndArgb,
        )
        views.setImageViewBitmap(R.id.widget_bg, bgBitmap)

        if (spec.showArtwork && artworkBitmap != null) {
            views.setImageViewBitmap(R.id.widget_artwork, artworkBitmap)
            views.setViewVisibility(R.id.widget_artwork_fallback, View.GONE)
        } else {
            val placeholder = getOrCreateBackground(
                key = "ph:$useOutlineClip:${palette.placeholderBgArgb}",
                width = PLACEHOLDER_SIDE_PX,
                height = PLACEHOLDER_SIDE_PX,
                radius = if (useOutlineClip) 0f else ARTWORK_RADIUS_PX,
                startArgb = palette.placeholderBgArgb,
                endArgb = palette.placeholderBgArgb,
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
            val useOutlineClip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val bgBitmap = getOrCreateBackground(
                key = "2x2:$useOutlineClip:${palette.backgroundStartArgb}:${palette.backgroundEndArgb}",
                width = if (useOutlineClip) BG_OUTLINE_SIDE_PX else BG_2X2_SIDE_PX,
                height = if (useOutlineClip) BG_OUTLINE_SIDE_PX else BG_2X2_SIDE_PX,
                radius = if (useOutlineClip) 0f else CARD_RADIUS_2X2_PX,
                startArgb = palette.backgroundStartArgb,
                endArgb = palette.backgroundEndArgb,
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
    ): Bitmap {
        backgroundCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), startArgb, endArgb, Shader.TileMode.CLAMP)
        }
        if (radius > 0f) {
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
        } else {
            canvas.drawRect(rect, fillPaint)
        }
        backgroundCache.put(key, bitmap)
        return bitmap
    }

    private const val BG_OUTLINE_SIDE_PX = 80
    private const val BG_4X2_WIDTH_PX = 240
    private const val BG_4X2_HEIGHT_PX = 120
    private const val BG_2X2_SIDE_PX = 200
    private const val PLACEHOLDER_SIDE_PX = 120
    private const val CARD_RADIUS_4X2_PX = 18f
    private const val CARD_RADIUS_2X2_PX = 20f
    private const val ARTWORK_RADIUS_PX = 12f
    internal const val WIDE_COMPACT_WIDTH_DP = 220
    internal const val WIDE_COMPACT_HEIGHT_DP = 110
    internal const val WIDE_REGULAR_MIN_WIDTH_DP = 248
    internal const val WIDE_REGULAR_MIN_HEIGHT_DP = 126
}
