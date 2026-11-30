package app.smallthingz.alldoc.ui

import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageRegion
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Map visible item pixels to a uniformly scaled, bounded full-page detail request. */
internal fun nativePageVisibleRegion(imageWidth: Int, imageHeight: Int, geometry: NativePageGeometry,
    visible: RectF): PageRegion? {
    if (imageWidth <= 0 || imageHeight <= 0 || !geometry.scale.isFinite() || geometry.scale <= 0f ||
        !geometry.fullHeight.isFinite() || geometry.fullHeight <= 0f ||
        !visible.left.isFinite() || !visible.top.isFinite() || !visible.right.isFinite() || !visible.bottom.isFinite() ||
        visible.width() <= 0f || visible.height() <= 0f ||
        max(geometry.scale / imageWidth, geometry.scale * geometry.fullHeight / imageHeight) <= 1.01f) return null
    val points = listOf(geometry.sourceAt(visible.left, visible.top), geometry.sourceAt(visible.right, visible.top),
        geometry.sourceAt(visible.left, visible.bottom), geometry.sourceAt(visible.right, visible.bottom))
    val x0 = max(geometry.source.left, points.minOf { it.x }).coerceIn(0f, 1f)
    val y0 = max(geometry.source.top, points.minOf { it.y }).coerceIn(0f, geometry.fullHeight)
    val x1 = min(geometry.source.right, points.maxOf { it.x }).coerceIn(0f, 1f)
    val y1 = min(geometry.source.bottom, points.maxOf { it.y }).coerceIn(0f, geometry.fullHeight)
    if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite() || x0 >= x1 || y0 >= y1) return null
    val aspect = (y1 - y0).toDouble() / (x1 - x0)
    if (!aspect.isFinite() || aspect !in 1.0 / PageRegion.MAX_EDGE..PageRegion.MAX_EDGE.toDouble()) return null
    val limit = minOf(PageRegion.MAX_EDGE.toDouble(), PageRegion.MAX_EDGE / aspect, sqrt(PageRegion.MAX_PIXELS / aspect))
    var width = minOf(ceil((x1 - x0) * geometry.scale.toDouble()), floor(limit)).toInt().coerceIn(1, PageRegion.MAX_EDGE)
    var height = (width * aspect).roundToInt().coerceAtLeast(1)
    while ((height > PageRegion.MAX_EDGE || width.toLong() * height > PageRegion.MAX_PIXELS) && width > 1) {
        width--
        height = (width * aspect).roundToInt().coerceAtLeast(1)
    }
    if (height > PageRegion.MAX_EDGE || width.toLong() * height > PageRegion.MAX_PIXELS) return null
    return PageRegion(x0, y0 / geometry.fullHeight, x1, y1 / geometry.fullHeight, width, height)
}
