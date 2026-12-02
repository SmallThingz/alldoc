package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetViewport

/** Exact-scale rectangle union, without allocating a grid or temporary intervals.
 * The caller supplies its bounded cache; mismatched sheets/scales never fill missing pixels. */
internal inline fun worksheetRegionsCover(request: SheetViewport, count: Int,
    viewportAt: (Int) -> SheetViewport): Boolean =
    worksheetRegionUnionCovers(request, count, exactScale = true, viewportAt)

/** Drawable retained coverage only; never use this to qualify current-density completion.
 * Raw sheet-space edges match drawing. Even a subpixel gap conservatively admits work. */
internal inline fun worksheetRetainedRegionsCover(request: SheetViewport, count: Int,
    viewportAt: (Int) -> SheetViewport): Boolean =
    worksheetRegionUnionCovers(request, count, exactScale = false, viewportAt)

private inline fun worksheetRegionUnionCovers(request: SheetViewport, count: Int, exactScale: Boolean,
    viewportAt: (Int) -> SheetViewport): Boolean {
    if (count <= 0 || request.width <= 0 || request.height <= 0 ||
        !request.x.isFinite() || !request.y.isFinite() || !request.scale.isFinite() || request.scale <= 0.0) return false
    val right = worksheetRegionEnd(request.x, request.width, request.scale, exactScale)
    val bottom = worksheetRegionEnd(request.y, request.height, request.scale, exactScale)
    if (!right.isFinite() || !bottom.isFinite() || right <= request.x || bottom <= request.y) return false
    var left = request.x
    while (left < right) {
        // Every region edge defines a vertical slab with a constant set of covering regions.
        var next = right
        for (index in 0 until count) {
            val region = viewportAt(index)
            if (!region.canCover(request, exactScale)) continue
            val edge = worksheetRegionEnd(region.x, region.width, region.scale, exactScale)
            if (!exactScale && (!edge.isFinite() ||
                    !worksheetRegionEnd(region.y, region.height, region.scale, align = false).isFinite())) continue
            if (region.x > left && region.x < next) next = region.x
            if (edge > left && edge < next) next = edge
        }
        var top = request.y
        while (top < bottom) {
            var reached = top
            for (index in 0 until count) {
                val region = viewportAt(index)
                if (region.x > left || region.y > top || !region.canCover(request, exactScale)) continue
                val regionRight = worksheetRegionEnd(region.x, region.width, region.scale, exactScale)
                if (regionRight < next || (!exactScale && !regionRight.isFinite())) continue
                val regionBottom = worksheetRegionEnd(region.y, region.height, region.scale, exactScale)
                if (!exactScale && !regionBottom.isFinite()) continue
                reached = maxOf(reached, regionBottom)
                if (reached >= bottom) break
            }
            if (reached <= top) return false
            top = reached
        }
        left = next
    }
    return true
}

private fun SheetViewport.canCover(request: SheetViewport, exactScale: Boolean): Boolean =
    sheet == request.sheet && (!exactScale || scale == request.scale) &&
        scale.isFinite() && scale > 0.0 && x.isFinite() && y.isFinite() && width > 0 && height > 0

/** Compute aligned ends the same way the next raster origin is computed. */
private fun worksheetRegionEnd(origin: Double, length: Int, scale: Double, align: Boolean): Double {
    if (!align) return origin + length / scale
    val pixel = worksheetAlignedPixel(origin, scale)
    return if (pixel == null) origin + length / scale else (pixel + length) / scale
}
