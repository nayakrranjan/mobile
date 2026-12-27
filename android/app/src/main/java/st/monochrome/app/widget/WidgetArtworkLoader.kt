package st.monochrome.app.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.LruCache
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import st.monochrome.app.data.CoverArt

data class WidgetArtworkResult(
    val bitmap: Bitmap?,
    val palette: WidgetPalette,
)

/**
 * Loads, downscales, rounds, and extracts palettes from album artwork while keeping RemoteViews payloads
 * well below Binder transaction limits.
 */
class WidgetArtworkLoader(private val context: Context) {
    private val appContext = context.applicationContext

    // Bounded at 4 MiB (~18 rounded 240x240 ARGB_8888 bitmaps) to avoid memory pressure or Binder bloat.
    private val bitmapCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val paletteCache = ConcurrentHashMap<String, WidgetPalette>()

    suspend fun load(
        artworkUri: String?,
        trackId: String? = null,
        albumId: String? = null,
    ): WidgetArtworkResult {
        val resolved = CoverArt.of(artworkUri, trackId, albumId) ?: return WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT)
        val cachedBitmap = bitmapCache.get(resolved)
        val cachedPalette = paletteCache[resolved]
        if (cachedBitmap != null && !cachedBitmap.isRecycled && cachedPalette != null) {
            return WidgetArtworkResult(cachedBitmap, cachedPalette)
        }

        val sourceBitmap = decodeBitmap(resolved) ?: return WidgetArtworkResult(null, cachedPalette ?: WidgetPaletteGenerator.DEFAULT)
        return withContext(Dispatchers.Default) {
            val palette = cachedPalette ?: extractPalette(sourceBitmap).also {
                if (paletteCache.size >= MAX_PALETTE_CACHE) paletteCache.clear()
                paletteCache[resolved] = it
            }
            val rounded = if (cachedBitmap != null && !cachedBitmap.isRecycled) {
                cachedBitmap
            } else {
                roundCorners(sourceBitmap, ARTWORK_SIDE_PX, ARTWORK_RADIUS_PX).also {
                    bitmapCache.put(resolved, it)
                }
            }
            WidgetArtworkResult(rounded, palette)
        }
    }

    fun clearCaches() {
        bitmapCache.evictAll()
        paletteCache.clear()
    }

    private suspend fun decodeBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val req = ImageRequest.Builder(appContext)
                .data(url)
                .size(ARTWORK_SIDE_PX)
                .scale(Scale.FILL)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .build()
            val result = SingletonImageLoader.get(appContext).execute(req) as? SuccessResult ?: return@withContext null
            result.image.toBitmap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractPalette(bitmap: Bitmap): WidgetPalette {
        val sample = if (bitmap.width <= PALETTE_SIDE_PX && bitmap.height <= PALETTE_SIDE_PX) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, PALETTE_SIDE_PX, PALETTE_SIDE_PX, true)
        }
        val palette = Palette.from(sample).maximumColorCount(16).generate()
        if (sample !== bitmap) sample.recycle()
        val candidates = SwatchCandidates(
            darkMuted = palette.darkMutedSwatch?.rgb,
            muted = palette.mutedSwatch?.rgb,
            darkVibrant = palette.darkVibrantSwatch?.rgb,
            vibrant = palette.vibrantSwatch?.rgb,
            lightMuted = palette.lightMutedSwatch?.rgb,
            lightVibrant = palette.lightVibrantSwatch?.rgb,
            dominant = palette.dominantSwatch?.rgb,
        )
        return WidgetPaletteGenerator.fromSwatches(candidates)
    }

    private fun roundCorners(source: Bitmap, sidePx: Int, radiusPx: Float): Bitmap {
        val square = if (source.width == sidePx && source.height == sidePx) {
            source
        } else {
            val minSide = minOf(source.width, source.height).coerceAtLeast(1)
            val x = (source.width - minSide) / 2
            val y = (source.height - minSide) / 2
            val cropped = Bitmap.createBitmap(source, x, y, minSide, minSide)
            val scaled = Bitmap.createScaledBitmap(cropped, sidePx, sidePx, true)
            if (cropped !== source && cropped !== scaled) cropped.recycle()
            scaled
        }
        val out = Bitmap.createBitmap(sidePx, sidePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(0f, 0f, sidePx.toFloat(), sidePx.toFloat()), radiusPx, radiusPx, paint)
        if (square !== source) square.recycle()
        return out
    }

    private companion object {
        const val ARTWORK_SIDE_PX = 240
        const val PALETTE_SIDE_PX = 96
        const val ARTWORK_RADIUS_PX = 24f
        const val MAX_PALETTE_CACHE = 64
    }
}
