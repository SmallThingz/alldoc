package app.smallthingz.alldoc.theme

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Document treatment; independent of the surrounding app theme. */
// Persisted codes 0–4 and the API name ADAPTIVE remain unchanged.
enum class ReadingMode { ORIGINAL, ADAPTIVE, SEPIA, HIGH_CONTRAST, INVERT, ADAPTIVE_LIGHT, SYSTEM }

/** Stable persisted image-treatment codes. */
enum class ImageTreatment(val code: Int) {
    AUTO(2), KEEP(1), DIM(3), RECOLOR(0);

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

data class ThemeSettings(
    val mode: ReadingMode = ReadingMode.SYSTEM,
    val imageTreatment: ImageTreatment = ImageTreatment.AUTO,
    val paperRoughness: Int = 20,
    val paper: Boolean = mode == ReadingMode.SEPIA,
    val tint: Boolean = mode == ReadingMode.SEPIA,
) {
    fun normalized(): ThemeSettings {
        val readingMode = if (mode == ReadingMode.SEPIA) ReadingMode.ADAPTIVE_LIGHT else mode
        val roughness = paperRoughness.coerceIn(0, 100)
        return if (readingMode == mode && roughness == paperRoughness) this
        else copy(mode = readingMode, paperRoughness = roughness)
    }

    val preserveImages: Boolean get() = imageTreatment != ImageTreatment.RECOLOR
    val allowsModifiers: Boolean get() = mode != ReadingMode.ORIGINAL && mode != ReadingMode.INVERT && mode != ReadingMode.HIGH_CONTRAST
    fun resolved(dark: Boolean): ThemeSettings {
        val value = normalized()
        return if (value.mode == ReadingMode.SYSTEM)
            value.copy(mode = if (dark) ReadingMode.ADAPTIVE else ReadingMode.ADAPTIVE_LIGHT) else value
    }
}

data class ReadingPalette(val background: Int, val foreground: Int, val secondary: Int, val link: Int)

object DocumentColors {
    // WCAG 2.2 relative luminance: linearized sRGB, weighted for human vision.
    // Shared 256-entry table keeps exponentiation out of raster loops.
    private val linear = DoubleArray(256) { value ->
        val c = value / 255.0
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    internal fun luminance(color: Int): Double = linear[color ushr 16 and 255] * 0.2126 +
        linear[color ushr 8 and 255] * 0.7152 + linear[color and 255] * 0.0722

    internal fun contrast(a: Int, b: Int): Double {
        val x = luminance(a); val y = luminance(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    /** Adjust identified ink, never an unclassified pixel or a photograph. */
    internal fun contrastingInk(ink: Int, paper: Int, minimum: Double = 4.5): Int {
        if (contrast(ink, paper) >= minimum) return ink
        val black = 0xff000000.toInt()
        val white = -1
        val preferred = if (luminance(ink) < luminance(paper)) black else white
        val target = if (contrast(preferred, paper) >= minimum) preferred else if (preferred == black) white else black
        var low = 0
        var high = 255
        while (low < high) {
            val amount = (low + high) ushr 1
            if (contrast(blend(ink, target, amount), paper) >= minimum) high = amount else low = amount + 1
        }
        return blend(ink, target, high)
    }

    /** One bounded palette per identified ink family; no contrast calculations in raster loops. */
    internal fun inkRamp(ink: Int, paper: Int): IntArray? {
        if (contrast(ink, paper) >= 4.5) return null
        // inkCoverage accepts at most three channel levels of quantization error.
        val floor = DoubleArray(256) { amount ->
            val color = blend(paper, ink, amount)
            fun neighbor(delta: Int): Int {
                var result = color and -0x1000000
                for (shift in 16 downTo 0 step 8)
                    result = result or (((color ushr shift and 255) + delta).coerceIn(0, 255) shl shift)
                return result
            }
            if (amount == 0) 1.0 else max(contrast(neighbor(-3), paper), contrast(neighbor(3), paper))
        }
        val mapped = contrastingInk(ink, paper, max(4.5, floor.max()))
        val colors = IntArray(256) { blend(paper, mapped, it) }
        val contrasts = DoubleArray(256) { contrast(colors[it], paper) }
        var coverage = 0
        for (amount in colors.indices) {
            coverage = max(coverage, amount)
            while (coverage < 255 && contrasts[coverage] < floor[amount]) coverage++
            colors[amount] = colors[coverage]
        }
        return colors
    }

    /** Final-output ramp for confirmed enclosed ink; source coverage remains unchanged.
     * Applies to opaque Adaptive pixels with zero semantic shadow. */
    internal fun mappedInkRamp(ink: Int, paper: Int, theme: PixelTheme, allowAdaptiveLight: Boolean = false): IntArray? {
        if (!(theme.mapsEnclosedInk || allowAdaptiveLight && theme.mapsAdaptiveInk) || ink ushr 24 != 255 || paper ushr 24 != 255) return null
        val mappedPaper = theme.color(paper)
        val mappedInk = theme.color(ink)
        if (contrast(mappedInk, mappedPaper) >= 4.5) return null
        fun shifted(color: Int, delta: Int): Int {
            var result = color and -0x1000000
            for (shift in 16 downTo 0 step 8)
                result = result or (((color ushr shift and 255) + delta).coerceIn(0, 255) shl shift)
            return result
        }
        val floor = DoubleArray(256) { amount ->
            if (amount == 0) 1.0 else {
                val source = blend(paper, ink, amount)
                val mapped = theme.color(source)
                // inkCoverage allows +/-3 source channels. Weighted lightness changes
                // by at most3, the neutral table by at most3, and half-chroma by at most3.
                // Thus +/-6 bounds mapped channels under this exact zero-shadow policy.
                // Luminance/contrast extrema of each RGB box occur at its all-low/high corners.
                max(max(contrast(shifted(source, -3), paper), contrast(shifted(source, 3), paper)),
                    max(contrast(shifted(mapped, -6), mappedPaper), contrast(shifted(mapped, 6), mappedPaper)))
            }
        }
        val required = max(4.5, floor.max())
        val attainable = max(contrast(0xff000000.toInt(), mappedPaper), contrast(-1, mappedPaper))
        // Fixed themed paper cannot always preserve a more extreme original contrast.
        // A null ramp leaves ordinary mapping intact; it never restores authored colors.
        if (required > attainable) return null
        val corrected = contrastingInk(mappedInk, mappedPaper, required)
        if (contrast(corrected, mappedPaper) < required) return null
        val colors = IntArray(256) { blend(mappedPaper, corrected, it) }
        val contrasts = DoubleArray(256) { contrast(colors[it], mappedPaper) }
        var coverage = 0
        for (amount in colors.indices) {
            coverage = max(coverage, amount)
            while (coverage < 255 && contrasts[coverage] < floor[amount]) coverage++
            if (contrasts[coverage] < floor[amount]) return null
            colors[amount] = colors[coverage]
        }
        return colors
    }

    internal fun blend(paper: Int, ink: Int, amount: Int): Int {
        var result = paper and -0x1000000
        for (shift in 16 downTo 0 step 8) {
            val background = paper ushr shift and 255
            val foreground = ink ushr shift and 255
            result = result or ((background * (255 - amount) + foreground * amount + 127) / 255 shl shift)
        }
        return result
    }

    /** Coverage of one opaque antialiased ink color on a known flat background, or -1. */
    internal fun inkCoverage(value: Int, paper: Int, ink: Int): Int {
        if (value == paper) return 0
        if (value == ink) return 255
        var axis = 0
        var distance = 0
        for (shift in 16 downTo 0 step 8) {
            val difference = (ink ushr shift and 255) - (paper ushr shift and 255)
            if (abs(difference) > abs(distance)) { axis = shift; distance = difference }
        }
        if (distance == 0) return if (value == paper) 0 else -1
        val denominator = abs(distance)
        val delta = ((value ushr axis and 255) - (paper ushr axis and 255)) * 255
        val numerator = if (distance < 0) -delta else delta
        val amount = Math.floorDiv(numerator * 2 + denominator, denominator * 2)
        if (amount !in 0..255) return -1
        val expected = blend(paper, ink, amount)
        for (shift in 16 downTo 0 step 8)
            if (abs((value ushr shift and 255) - (expected ushr shift and 255)) > 3) return -1
        return amount
    }

    /** Same integer coverage contract with fixed paper/ink parameters prepared once per span family. */
    internal class PreparedInkCoverage(val paper: Int, private val ink: Int) {
        private val axis: Int
        private val distance: Int
        private val denominator: Int
        init {
            var selectedAxis = 0
            var selectedDistance = 0
            for (shift in 16 downTo 0 step 8) {
                val difference = (ink ushr shift and 255) - (paper ushr shift and 255)
                if (abs(difference) > abs(selectedDistance)) { selectedAxis = shift; selectedDistance = difference }
            }
            axis = selectedAxis
            distance = selectedDistance
            denominator = abs(selectedDistance)
        }
        fun coverage(value: Int): Int {
            if (value == paper) return 0
            if (value == ink) return 255
            if (distance == 0) return -1
            val delta = ((value ushr axis and 255) - (paper ushr axis and 255)) * 255
            val numerator = if (distance < 0) -delta else delta
            val amount = Math.floorDiv(numerator * 2 + denominator, denominator * 2)
            if (amount !in 0..255) return -1
            val expected = DocumentColors.blend(paper, ink, amount)
            for (shift in 16 downTo 0 step 8)
                if (abs((value ushr shift and 255) - (expected ushr shift and 255)) > 3) return -1
            return amount
        }
    }

    private val originalPalette = ReadingPalette(
        0xffFFFFFF.toInt(), 0xff202124.toInt(), 0xff5F6368.toInt(), 0xff005AC1.toInt()
    )
    private val invertedPalette = originalPalette.run {
        ReadingPalette(background xor RGB_MASK, foreground xor RGB_MASK, secondary xor RGB_MASK, link xor RGB_MASK)
    }

    internal const val RGB_MASK = 0x00ffffff

    fun palette(settings: ThemeSettings): ReadingPalette {
        val value = settings.normalized()
        return when (value.mode) {
            ReadingMode.ORIGINAL -> originalPalette
            ReadingMode.INVERT -> invertedPalette
            ReadingMode.HIGH_CONTRAST -> ReadingPalette(0xff000000.toInt(), 0xffFFFFFF.toInt(), 0xffC7C7C7.toInt(), 0xff8FCEFF.toInt())
            ReadingMode.ADAPTIVE -> ReadingPalette(
                if (!value.paper) 0xff000000.toInt() else if (value.tint) 0xff211e18.toInt() else 0xff181818.toInt(),
                if (value.tint) 0xffE8EAF0.toInt() else 0xffeeeeee.toInt(),
                if (value.tint) 0xffACB5C4.toInt() else 0xffbdbdbd.toInt(), 0xff92C5FF.toInt())
            ReadingMode.ADAPTIVE_LIGHT, ReadingMode.SYSTEM, ReadingMode.SEPIA -> ReadingPalette(
                if (value.paper) { if (value.tint) 0xffF4ECD8.toInt() else 0xfff0f0f0.toInt() }
                else if (value.tint) 0xffF7F8FA.toInt() else 0xffFFFFFF.toInt(),
                if (value.paper && value.tint) 0xff332719.toInt() else 0xff202020.toInt(),
                if (value.paper && value.tint) 0xff67583F.toInt() else 0xff5f5f5f.toInt(),
                if (value.paper && value.tint) 0xff174E82.toInt() else 0xff005AC1.toInt())
        }
    }
}

/** Pure color kernel shared by the reader and exported page images. */
internal class PixelTheme(settings: ThemeSettings, private val transparentCanvas: Boolean = false) {
    private val settings = settings.normalized()
    private val palette = DocumentColors.palette(settings)
    internal val mapsEnclosedInk: Boolean get() = settings.mode == ReadingMode.ADAPTIVE && !transparentCanvas
    internal val mapsAdaptiveInk: Boolean get() = !transparentCanvas &&
        (settings.mode == ReadingMode.ADAPTIVE || settings.mode == ReadingMode.ADAPTIVE_LIGHT)
    private val neutral = if (settings.mode == ReadingMode.ORIGINAL || settings.mode == ReadingMode.INVERT)
        IntArray(0) else IntArray(256) { value ->
        val amount = value / 255.0
        var color = 0
        for (shift in 16 downTo 0 step 8) {
            val ink = palette.foreground ushr shift and 255
            val paper = palette.background ushr shift and 255
            color = color or ((ink + (paper - ink) * amount).roundToInt() shl shift)
        }
        color
    }

    fun color(argb: Int, darkPaper: Boolean = false, preserveColor: Boolean = false, shadow: Int = 0): Int {
        if (settings.mode == ReadingMode.ORIGINAL) return argb
        if (settings.mode == ReadingMode.INVERT) return argb xor DocumentColors.RGB_MASK
        val alpha = argb and -0x1000000
        if (alpha == 0) return argb
        val r = argb ushr 16 and 255
        val g = argb ushr 8 and 255
        val b = argb and 255
        // Neutral channels have exactly this lightness and no hue or shadow correction.
        if (r == g && g == b && shadow <= 0) return alpha or neutral[if (darkPaper) 255 - r else r]
        if (preserveColor && max(r, max(g, b)) - min(r, min(g, b)) > 40) return argb
        val lightness = (54 * r + 183 * g + 19 * b) ushr 8
        val base = neutral[if (darkPaper) 255 - lightness else lightness]
        // Retain some hue in diagrams/colored text instead of making every mark gray.
        // W is filtered premultiplied black-shadow coverage. Normalize only after the
        // page and coverage have been filtered, then retain black under the affine map.
        val opacity = argb ushr 24
        val weight = shadow.coerceIn(0, opacity)
        val intercept = if (darkPaper) palette.background else palette.foreground
        val ceiling = if (weight == 0) 255 else (255 * (opacity - weight) + opacity / 2) / opacity
        fun channel(shift: Int, original: Int): Int {
            val correction = if (weight == 0) 0 else ((intercept ushr shift and 255) * weight + opacity / 2) / opacity
            return ((base ushr shift and 255) + (original - lightness) / 2 - correction).coerceIn(0, ceiling)
        }
        return alpha or (channel(16, r) shl 16) or (channel(8, g) shl 8) or channel(0, b)
    }

    /**
     * Fallback for raster tiles without a document/image layer partition. A crop or a
     * zoom level can change the visible pixel distribution without changing its roles.
     * Backdrop masks identify individual pixels and give no role to the remaining tile.
     */
    @Suppress("UNUSED_PARAMETER")
    fun tile(pixels: IntArray, stride: Int, left: Int, top: Int, width: Int, height: Int,
        backdrops: LongArray? = null, knownBackdrops: LongArray? = null): Tile = Tile.KEEP

    /** Clear the legacy row mask. Pixel runs alone cannot establish ink ownership. */
    @Suppress("UNUSED_PARAMETER")
    internal fun backdropInkMask(pixels: IntArray, rowStart: Int, width: Int, mask: LongArray,
        scanLeft: Int = 0, scanRight: Int = width, backdrops: LongArray? = null) {
        mask.fill(0L)
    }

    internal fun backdropColor(argb: Int, shadow: Int = 0): Int =
        if (settings.mode == ReadingMode.ADAPTIVE || settings.mode == ReadingMode.HIGH_CONTRAST) argb
        else color(argb, darkPaper = true, shadow = shadow)

    /** Dimming keeps hue ordering and alpha; it never inverts photographic detail. */
    fun dim(argb: Int): Int {
        if (argb ushr 24 == 0) return argb
        val amount = if (settings.mode == ReadingMode.ADAPTIVE || settings.mode == ReadingMode.HIGH_CONTRAST) 192 else 224
        fun channel(shift: Int) = (((argb ushr shift and 255) * amount + 128) ushr 8) shl shift
        return (argb and -0x1000000) or channel(16) or channel(8) or channel(0)
    }

    fun preserveTile(pixels: IntArray, stride: Int, left: Int, top: Int, width: Int, height: Int) =
        tile(pixels, stride, left, top, width, height) == Tile.KEEP

    enum class Tile { RECOLOR, DARK_PAPER, DIAGRAM, KEEP, DIM }
    internal companion object {
        fun marked(mask: LongArray, index: Int) = mask[index ushr 6] and (1L shl (index and 63)) != 0L
    }
}
