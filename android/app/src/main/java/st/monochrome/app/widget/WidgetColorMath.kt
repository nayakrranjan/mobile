package st.monochrome.app.widget

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class SwatchCandidates(
    val darkMuted: Int? = null,
    val muted: Int? = null,
    val darkVibrant: Int? = null,
    val vibrant: Int? = null,
    val lightMuted: Int? = null,
    val lightVibrant: Int? = null,
    val dominant: Int? = null,
)

/**
 * Pure JVM ARGB color math, alpha compositing, and WCAG contrast enforcement for widget surfaces.
 */
object WidgetColorMath {
    const val MIN_TITLE_CONTRAST = 4.5
    const val MIN_ARTIST_CONTRAST = 3.0
    const val MIN_CONTROL_CONTRAST = 4.5

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    fun withAlpha(rgb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        return (rgb and 0x00FFFFFF) or (a shl 24)
    }

    /**
     * Porter-Duff SrcOver compositing of [foreground] over [background] (treating background as opaque).
     */
    fun compositeOver(foreground: Int, background: Int): Int {
        val fa = ((foreground ushr 24) and 0xFF) / 255.0
        if (fa >= 1.0) return foreground or (0xFF shl 24)
        if (fa <= 0.0) return background or (0xFF shl 24)

        val fr = (foreground ushr 16) and 0xFF
        val fg = (foreground ushr 8) and 0xFF
        val fb = foreground and 0xFF

        val br = (background ushr 16) and 0xFF
        val bg = (background ushr 8) and 0xFF
        val bb = background and 0xFF

        val inv = 1.0 - fa
        val outR = (fr * fa + br * inv).roundToInt().coerceIn(0, 255)
        val outG = (fg * fa + bg * inv).roundToInt().coerceIn(0, 255)
        val outB = (fb * fa + bb * inv).roundToInt().coerceIn(0, 255)
        return argb(255, outR, outG, outB)
    }

    fun relativeLuminance(argb: Int): Double {
        fun channel(c: Int): Double {
            val s = (c and 0xFF) / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel(argb ushr 16)
        val g = channel(argb ushr 8)
        val b = channel(argb)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /**
     * Computes WCAG 2.1 contrast ratio after alpha compositing [foreground] onto [background].
     */
    fun contrastRatio(foreground: Int, background: Int): Double {
        val opaqueBg = background or (0xFF shl 24)
        val compositedFg = compositeOver(foreground, opaqueBg)
        val l1 = relativeLuminance(compositedFg)
        val l2 = relativeLuminance(opaqueBg)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    fun toHsl(argb: Int): FloatArray {
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f

        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val d = maxC - minC
        val l = (maxC + minC) / 2f

        val h: Float
        val s: Float
        if (d == 0f) {
            h = 0f
            s = 0f
        } else {
            s = d / (1f - abs(2f * l - 1f))
            val rawH = when (maxC) {
                r -> ((g - b) / d) % 6f
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            } * 60f
            h = if (rawH < 0f) rawH + 360f else rawH
        }
        return floatArrayOf(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
    }

    fun hslToArgb(h: Float, s: Float, l: Float, alpha: Int = 255): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = l - c / 2f
        val (r1, g1, b1) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return argb(
            alpha,
            ((r1 + m) * 255f).roundToInt().coerceIn(0, 255),
            ((g1 + m) * 255f).roundToInt().coerceIn(0, 255),
            ((b1 + m) * 255f).roundToInt().coerceIn(0, 255),
        )
    }

    fun tuneSurface(argb: Int, minL: Float, maxL: Float, maxS: Float): Int {
        val hsl = toHsl(argb)
        val s = hsl[1].coerceIn(0f, maxS)
        val l = hsl[2].coerceIn(minL, maxL)
        return hslToArgb(hsl[0], s, l)
    }

    fun shiftLightness(argb: Int, deltaL: Float, scaleS: Float = 1f): Int {
        val hsl = toHsl(argb)
        return hslToArgb(hsl[0], (hsl[1] * scaleS).coerceIn(0f, 1f), (hsl[2] + deltaL).coerceIn(0f, 1f))
    }

    /**
     * Picks the highest-contrast alpha foreground among light/dark candidates that meets [minContrast]
     * against both [bgStart] and [bgEnd] after alpha compositing.
     */
    fun pickReadableForeground(
        bgStart: Int,
        bgEnd: Int,
        alpha: Float,
        minContrast: Double,
        preferLight: Boolean,
    ): Int {
        val light = withAlpha(0xFFFFFFFF.toInt(), alpha)
        val dark = withAlpha(0xFF111111.toInt(), alpha)
        val primary = if (preferLight) light else dark
        val secondary = if (preferLight) dark else light

        fun minRatio(fg: Int): Double = min(contrastRatio(fg, bgStart), contrastRatio(fg, bgEnd))

        if (minRatio(primary) >= minContrast) return primary
        if (minRatio(secondary) >= minContrast) return secondary

        // Boost opacity to opaque if alpha-tinted foreground was insufficient against a mid-tone gradient.
        val opaquePrimary = if (preferLight) 0xFFFFFFFF.toInt() else 0xFF111111.toInt()
        val opaqueSecondary = if (preferLight) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
        return if (minRatio(opaquePrimary) >= minRatio(opaqueSecondary)) opaquePrimary else opaqueSecondary
    }
}

object WidgetPaletteGenerator {
    val DEFAULT = WidgetPalette(
        backgroundStartArgb = 0xFF1A1A1E.toInt(),
        backgroundEndArgb = 0xFF101013.toInt(),
        borderArgb = 0x24FFFFFF,
        titleColorArgb = 0xFFFFFFFF.toInt(),
        artistColorArgb = 0xB8FFFFFF.toInt(),
        controlIconArgb = 0xFFFFFFFF.toInt(),
        disabledControlIconArgb = 0x57FFFFFF,
        playButtonBgArgb = 0xFFFFFFFF.toInt(),
        playButtonIconArgb = 0xFF111111.toInt(),
        likeFilledArgb = 0xFFFF5E57.toInt(),
        placeholderBgArgb = 0xFF26262C.toInt(),
        placeholderIconArgb = 0x99FFFFFF.toInt(),
    )

    fun fromSwatches(candidates: SwatchCandidates?): WidgetPalette {
        if (candidates == null) return DEFAULT
        val baseSwatch = candidates.dominant
            ?: candidates.vibrant
            ?: candidates.muted
            ?: candidates.darkVibrant
            ?: candidates.darkMuted
            ?: candidates.lightVibrant
            ?: candidates.lightMuted
            ?: return DEFAULT

        val baseHsl = WidgetColorMath.toHsl(baseSwatch)
        val isBrightCover = baseHsl[2] >= 0.62f

        val bgStart: Int
        val bgEnd: Int
        if (isBrightCover) {
            val lightSource = candidates.lightMuted ?: candidates.lightVibrant ?: baseSwatch
            bgStart = WidgetColorMath.tuneSurface(lightSource, minL = 0.86f, maxL = 0.94f, maxS = 0.28f)
            bgEnd = WidgetColorMath.shiftLightness(bgStart, deltaL = -0.05f, scaleS = 1.05f)
        } else {
            val richSource = candidates.darkMuted ?: candidates.muted ?: candidates.darkVibrant ?: baseSwatch
            bgStart = WidgetColorMath.tuneSurface(richSource, minL = 0.14f, maxL = 0.28f, maxS = 0.48f)
            bgEnd = WidgetColorMath.shiftLightness(bgStart, deltaL = -0.06f, scaleS = 0.92f)
        }

        val preferLightText = !isBrightCover
        val titleColor = WidgetColorMath.pickReadableForeground(
            bgStart = bgStart,
            bgEnd = bgEnd,
            alpha = 1f,
            minContrast = WidgetColorMath.MIN_TITLE_CONTRAST,
            preferLight = preferLightText,
        )
        val useLightForeground = (titleColor and 0x00FFFFFF) == 0x00FFFFFF

        val artistColor = WidgetColorMath.pickReadableForeground(
            bgStart = bgStart,
            bgEnd = bgEnd,
            alpha = 0.72f,
            minContrast = WidgetColorMath.MIN_ARTIST_CONTRAST,
            preferLight = useLightForeground,
        )
        val controlIcon = WidgetColorMath.pickReadableForeground(
            bgStart = bgStart,
            bgEnd = bgEnd,
            alpha = 0.94f,
            minContrast = WidgetColorMath.MIN_CONTROL_CONTRAST,
            preferLight = useLightForeground,
        )
        val disabledControlIcon = WidgetColorMath.withAlpha(
            if (useLightForeground) 0xFFFFFF else 0x111111,
            0.34f,
        )

        val accentSeed = candidates.vibrant ?: candidates.darkVibrant ?: candidates.lightVibrant ?: baseSwatch
        val playButtonBg = if (useLightForeground) {
            val lightAccent = WidgetColorMath.tuneSurface(accentSeed, minL = 0.78f, maxL = 0.92f, maxS = 0.35f)
            if (WidgetColorMath.contrastRatio(lightAccent, bgStart) >= 3.0) lightAccent else 0xFFFFFFFF.toInt()
        } else {
            val darkAccent = WidgetColorMath.tuneSurface(accentSeed, minL = 0.08f, maxL = 0.20f, maxS = 0.45f)
            if (WidgetColorMath.contrastRatio(darkAccent, bgStart) >= 3.0) darkAccent else 0xFF141416.toInt()
        }

        val playButtonIcon = WidgetColorMath.pickReadableForeground(
            bgStart = playButtonBg,
            bgEnd = playButtonBg,
            alpha = 1f,
            minContrast = WidgetColorMath.MIN_CONTROL_CONTRAST,
            preferLight = !useLightForeground,
        )

        val borderArgb = if (useLightForeground) 0x24FFFFFF else 0x18000000
        val coralHeart = 0xFFFF5E57.toInt()
        val likeFilledArgb = if (
            min(
                WidgetColorMath.contrastRatio(coralHeart, bgStart),
                WidgetColorMath.contrastRatio(coralHeart, bgEnd),
            ) >= WidgetColorMath.MIN_ARTIST_CONTRAST
        ) {
            coralHeart
        } else {
            controlIcon
        }
        val placeholderBg = WidgetColorMath.shiftLightness(
            bgStart,
            deltaL = if (useLightForeground) 0.08f else -0.07f,
            scaleS = 0.8f,
        )
        val placeholderIcon = WidgetColorMath.pickReadableForeground(
            bgStart = placeholderBg,
            bgEnd = placeholderBg,
            alpha = 0.65f,
            minContrast = WidgetColorMath.MIN_ARTIST_CONTRAST,
            preferLight = useLightForeground,
        )

        return WidgetPalette(
            backgroundStartArgb = bgStart,
            backgroundEndArgb = bgEnd,
            borderArgb = borderArgb,
            titleColorArgb = titleColor,
            artistColorArgb = artistColor,
            controlIconArgb = controlIcon,
            disabledControlIconArgb = disabledControlIcon,
            playButtonBgArgb = playButtonBg,
            playButtonIconArgb = playButtonIcon,
            likeFilledArgb = likeFilledArgb,
            placeholderBgArgb = placeholderBg,
            placeholderIconArgb = placeholderIcon,
        )
    }
}
