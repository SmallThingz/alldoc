package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageRegion
import kotlin.math.sqrt
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

// 48 MiB of whole-page images plus 16 MiB of visible detail. One worker replaces patches.
internal fun pageDetailBudget(count: Int) = 16L * 1024 * 1024 / count.coerceIn(1, 2)

internal fun pageDetailRegion(region: PageRegion, count: Int): PageRegion {
    val pixels = pageDetailBudget(count) / 4
    val scale = minOf(1.0, sqrt(pixels.toDouble() / (region.width.toLong() * region.height)))
    if (scale == 1.0) return region
    var width = (region.width * scale).toInt().coerceAtLeast(1)
    fun height() = (region.height.toDouble() * width / region.width).roundToInt().coerceAtLeast(1)
    while (width > 1 && width.toLong() * height() > pixels) width--
    return region.copy(width = width, height = height())
}

/** Prefetch nearby source pixels only when the visible patch leaves spare raster capacity. */
internal fun pageDetailHalo(wanted: PageRegion, count: Int): PageRegion {
    val visible = pageDetailRegion(wanted, count)
    val pixels = pageDetailBudget(count) / 4
    val width = visible.width.toDouble()
    val height = visible.height.toDouble()
    val spare = (sqrt((width - height) * (width - height) + 4.0 * pixels) - width - height) / 2.0
    var step = floor(minOf(192.0, PageRegion.MAX_EDGE - width, PageRegion.MAX_EDGE - height, spare) / 2.0).toInt()
    val scaleX = width / visible.widthFraction
    val scaleY = height / visible.heightFraction
    while (step > 0) {
        // A stable source grid prevents tiny settled pans from creating a distinct request.
        // The two-step allowance covers one preceding cell plus the current cell's remainder.
        val x = floor(visible.left * scaleX / step) * step - step
        val y = floor(visible.top * scaleY / step) * step - step
        val left = minOf(visible.left, (x / scaleX).coerceAtLeast(0.0).toFloat())
        val top = minOf(visible.top, (y / scaleY).coerceAtLeast(0.0).toFloat())
        val right = maxOf(visible.right, ((x + width + 2 * step) / scaleX).coerceAtMost(1.0).toFloat())
        val bottom = maxOf(visible.bottom, ((y + height + 2 * step) / scaleY).coerceAtMost(1.0).toFloat())
        if (left == visible.left && top == visible.top && right == visible.right && bottom == visible.bottom) return visible
        val rawWidth = (right.toDouble() - left) * scaleX
        val rawHeight = (bottom.toDouble() - top) * scaleY
        val outputWidth = ceil(rawWidth).toInt().coerceAtLeast(1)
        // Keep one uniform raster scale, including narrow strips and clipped page edges.
        val outputHeight = (outputWidth * rawHeight / rawWidth).roundToInt().coerceAtLeast(1)
        if (outputWidth <= PageRegion.MAX_EDGE && outputHeight <= PageRegion.MAX_EDGE &&
            outputWidth.toLong() * outputHeight <= pixels) {
            return PageRegion(left, top, right, bottom, outputWidth, outputHeight)
        }
        step-- // At most96 iterations; rounding may consume the final spare pixel.
    }
    return visible
}

/** Caller also validates document/base-theme identity; this checks coverage, density and capacity. */
internal fun pageDetailCovers(cached: PageRegion, wanted: PageRegion, count: Int): Boolean {
    if (cached.width.toLong() * cached.height * 4 > pageDetailBudget(count) ||
        cached.left > wanted.left || cached.top > wanted.top ||
        cached.right < wanted.right || cached.bottom < wanted.bottom) return false
    val required = pageDetailRegion(wanted, count)
    // Integer raster fitting may differ by one output pixel, never by a zoom tier.
    return cached.width.toDouble() * wanted.widthFraction / cached.widthFraction >= maxOf(1.0, required.width - 1.0) &&
        cached.height.toDouble() * wanted.heightFraction / cached.heightFraction >= maxOf(1.0, required.height - 1.0)
}
