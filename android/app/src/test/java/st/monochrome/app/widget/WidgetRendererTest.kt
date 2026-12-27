package st.monochrome.app.widget

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.text.TextUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import st.monochrome.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34], application = Application::class)
class WidgetRendererTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun rendersWidePlayingLikedStateWithoutOverlapAtMinimumDimensions() {
        val artwork = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val palette = WidgetPaletteGenerator.fromSwatches(
            SwatchCandidates(dominant = 0xFF281C3A.toInt(), vibrant = 0xFFD94F3D.toInt()),
        )
        val state = WidgetDisplayState(
            trackId = "1",
            title = "Show Out With A Very Long Track Name",
            artist = "Kid Cudi, Skepta, Pop Smoke",
            artworkUri = "https://example.com/art.jpg",
            isPlaying = true,
            isLiked = true,
            hasPrevious = true,
            hasNext = true,
            source = WidgetPlaybackSource.LOCAL,
        )

        val remoteViews = WidgetRenderer.render(
            context = context,
            size = WidgetSize.SIZE_4X2,
            state = state,
            artwork = WidgetArtworkResult(artwork, palette),
        )

        val root = inflateAndMeasure(remoteViews, widthDp = 220, heightDp = 110)
        val title = root.findViewById<TextView>(R.id.widget_title)
        val artist = root.findViewById<TextView>(R.id.widget_artist)
        val fallback = root.findViewById<ImageView>(R.id.widget_artwork_fallback)
        val playPause = root.findViewById<ImageButton>(R.id.widget_btn_play_pause)
        val prev = root.findViewById<ImageButton>(R.id.widget_btn_prev)
        val next = root.findViewById<ImageButton>(R.id.widget_btn_next)
        val like = root.findViewById<ImageButton>(R.id.widget_btn_like)
        val artworkView = root.findViewById<View>(R.id.widget_artwork_frame)

        assertEquals("Show Out With A Very Long Track Name", title.text.toString())
        assertEquals("Kid Cudi, Skepta, Pop Smoke", artist.text.toString())
        assertEquals(TextUtils.TruncateAt.END, title.ellipsize)
        assertEquals(TextUtils.TruncateAt.END, artist.ellipsize)
        assertEquals(View.GONE, fallback.visibility)
        assertEquals(View.VISIBLE, like.visibility)
        assertEquals(context.getString(R.string.player_unlike), like.contentDescription.toString())
        assertEquals(context.getString(R.string.player_pause), playPause.contentDescription.toString())
        assertTrue(like.isEnabled)
        assertTrue(prev.isEnabled)
        assertTrue(playPause.isEnabled)
        assertTrue(next.isEnabled)
        assertNotNull(root.findViewById<ImageView>(R.id.widget_bg).drawable)

        // Verify no vertical clipping or horizontal control/artwork/heart overlap at 220x110dp.
        assertTrue("Artwork height clipped", artworkView.height > 0 && artworkView.bottom <= root.height)
        assertTrue("Previous control width collapsed", prev.width > 0)
        assertTrue("Play/Pause control width collapsed", playPause.width > 0)
        assertTrue("Next control width collapsed", next.width > 0)
        assertFalse("Controls overlapped vertically below card", bounds(root, playPause).bottom > root.height)
        assertFalse("Next button overlapped heart button", Rect.intersects(bounds(root, next), bounds(root, like)))
    }

    @Test
    fun rendersWidePausedUnlikedAndEmptyStatesCorrectly() {
        val paused = WidgetDisplayState(
            trackId = "2",
            title = "Paused Track",
            artist = "Artist",
            isPlaying = false,
            isLiked = false,
            hasPrevious = true,
            hasNext = false,
            source = WidgetPlaybackSource.RESUME,
        )
        val pausedRoot = inflateAndMeasure(
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = paused,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 250,
            heightDp = 110,
        )
        val playBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_play_pause)
        val nextBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_next)
        val likeBtn = pausedRoot.findViewById<ImageButton>(R.id.widget_btn_like)
        assertEquals(context.getString(R.string.action_play), playBtn.contentDescription.toString())
        assertEquals(View.VISIBLE, likeBtn.visibility)
        assertEquals(context.getString(R.string.player_like), likeBtn.contentDescription.toString())
        assertEquals(View.VISIBLE, pausedRoot.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertTrue(playBtn.isEnabled)
        assertFalse(nextBtn.isEnabled)

        val emptyRoot = inflateAndMeasure(
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_4X2,
                state = WidgetDisplayState.EMPTY,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 250,
            heightDp = 110,
        )
        assertEquals(context.getString(R.string.widget_nothing_playing), emptyRoot.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.widget_tap_to_open), emptyRoot.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertEquals(View.GONE, emptyRoot.findViewById<ImageButton>(R.id.widget_btn_like).visibility)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_prev).isEnabled)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_play_pause).isEnabled)
        assertFalse(emptyRoot.findViewById<ImageButton>(R.id.widget_btn_next).isEnabled)
    }

    @Test
    fun rendersCompactArtworkWidgetWithoutControlsOrHeartAtMinimumDimensions() {
        val artwork = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val state = WidgetDisplayState(
            trackId = "3",
            title = "Very Long Track Title That Should Ellipsize Cleanly",
            artist = "Very Long Artist List Name",
            artworkUri = "https://example.com/art.jpg",
            isPlaying = true,
            isLiked = true,
            source = WidgetPlaybackSource.REMOTE,
        )

        val root = inflateAndMeasure(
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_2X2,
                state = state,
                artwork = WidgetArtworkResult(artwork, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 110,
            heightDp = 110,
        )

        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_artwork).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_bg).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_scrim).visibility)
        assertEquals("Very Long Track Title That Should Ellipsize Cleanly", root.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals("Very Long Artist List Name", root.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertNull(root.findViewById<View>(R.id.widget_btn_prev))
        assertNull(root.findViewById<View>(R.id.widget_btn_play_pause))
        assertNull(root.findViewById<View>(R.id.widget_btn_next))
        assertNull(root.findViewById<View>(R.id.widget_btn_like))
        assertTrue(root.findViewById<TextView>(R.id.widget_title).height > 0)
        assertTrue(root.findViewById<TextView>(R.id.widget_artist).bottom <= root.height)
    }

    @Test
    fun rendersCompactFallbackWhenArtworkIsMissing() {
        val state = WidgetDisplayState(
            trackId = "4",
            title = "Offline Song",
            artist = "",
            artworkUri = null,
            isPlaying = false,
            source = WidgetPlaybackSource.LOCAL,
        )

        val root = inflateAndMeasure(
            WidgetRenderer.render(
                context = context,
                size = WidgetSize.SIZE_2X2,
                state = state,
                artwork = WidgetArtworkResult(null, WidgetPaletteGenerator.DEFAULT),
            ),
            widthDp = 140,
            heightDp = 140,
        )

        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_bg).visibility)
        assertEquals(View.GONE, root.findViewById<ImageView>(R.id.widget_artwork).visibility)
        assertEquals(View.VISIBLE, root.findViewById<ImageView>(R.id.widget_artwork_fallback).visibility)
        assertEquals("Offline Song", root.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.common_unknown_artist), root.findViewById<TextView>(R.id.widget_artist).text.toString())
    }

    private fun inflateAndMeasure(remoteViews: android.widget.RemoteViews, widthDp: Int, heightDp: Int): FrameLayout {
        val density = context.resources.displayMetrics.density
        val w = (widthDp * density).toInt()
        val h = (heightDp * density).toInt()
        val parent = FrameLayout(context)
        val inflated = remoteViews.apply(context, parent)
        parent.addView(inflated, FrameLayout.LayoutParams(w, h))
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, w, h)
        return parent
    }

    private fun bounds(root: FrameLayout, child: View): Rect {
        val rect = Rect()
        child.getDrawingRect(rect)
        root.offsetDescendantRectToMyCoords(child, rect)
        return rect
    }
}
