package app.smallthingz.alldoc.ui

import android.graphics.RectF
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import kotlin.math.ceil

/** Disjoint paint/hit regions, expressed in worksheet units relative to the body origin. */
internal data class WorksheetPane(val left: Double, val top: Double, val right: Double,
    val bottom: Double, val x: Double, val y: Double,
    val frozenX: Boolean = false, val frozenY: Boolean = false)

internal data class WorksheetPaintProjection(val pose: SheetPosition, val origin: WorksheetPoint,
    val size: WorksheetSize, val liftedPixels: Double, val scale: Double) {
    fun panes(geometry: SheetGeometry, frozen: Boolean, safeHeight: Float): List<WorksheetPane> =
        worksheetPanes(geometry, pose.x, pose.y, size.width / scale, size.height / scale, frozen, safeHeight / scale)

    fun paneAt(panes: List<WorksheetPane>, point: WorksheetPoint): WorksheetPane? =
        panes.paneAt((point.x - origin.x) / scale, (point.y - origin.y) / scale)
}

/** Shift the paint origin and source together. The scrolling camera still owns layout and gestures. */
internal fun worksheetPaintProjection(camera: SheetPosition, origin: WorksheetPoint, size: WorksheetSize,
    leading: Double, exposure: Float, scale: Double): WorksheetPaintProjection {
    val lift = minOf(leading, camera.y * scale) * exposure.toDouble()
    val candidateTop = (origin.y - lift).toFloat()
    // Round the shared canvas/hit origin toward the original body if nearest-float
    // rounding would expose more source than exists above the camera.
    val top = if (origin.y.toDouble() - candidateTop > lift) Math.nextUp(candidateTop) else candidateTop
    val applied = origin.y.toDouble() - top
    val pose = if (applied == 0.0) camera else camera.copy(y = (camera.y - applied / scale).coerceAtLeast(0.0))
    return WorksheetPaintProjection(pose, WorksheetPoint(origin.x, top),
        WorksheetSize(size.width, (size.height + applied).toFloat()), applied, scale)
}

/** Keep the ordinary scale and patch envelope, admitting only the strip that fits
 * the existing visible viewport cap. Ordinary pixels always have first claim. */
internal fun worksheetUpperLiftLimit(leading: Int, bodyHeight: Float, visibleWidth: Int, ratio: Double): Double {
    val maxRows = minOf(SheetViewport.MAX_EDGE.toLong(), SheetViewport.MAX_PIXELS / visibleWidth)
    val rounded = (maxRows / ratio).toFloat()
    val bounded = if (rounded * ratio > maxRows) Math.nextDown(rounded) else rounded
    return (bounded.toDouble() - bodyHeight).coerceIn(0.0, leading.toDouble())
}

internal fun worksheetUpperTilesFit(count: Int, spareBytes: Long): Boolean =
    count > 0 && count * WORKSHEET_TILE_BYTES <= spareBytes

/** Full-coverage gate for a one-time fade decision. Compare the exact float
 * rectangles passed to Canvas: adjacent raster grid edges can differ in source double
 * coordinates even when both draw to the same edge. A gap in Canvas space still fails. */
internal fun worksheetDrawnRegionsCover(bounds: RectF, regions: List<RectF>): Boolean {
    if (bounds.isEmpty) return true
    var left = bounds.left
    while (left < bounds.right) {
        var next = bounds.right
        for (region in regions) {
            if (region.left > left && region.left < next) next = region.left
            if (region.right > left && region.right < next) next = region.right
        }
        var top = bounds.top
        while (top < bounds.bottom) {
            var reached = top
            for (region in regions) {
                if (region.left <= left && region.right >= next && region.top <= top)
                    reached = maxOf(reached, region.bottom)
            }
            if (reached <= top) return false
            top = reached
        }
        left = next
    }
    return true
}

internal fun List<WorksheetPane>.paneAt(x: Double, y: Double): WorksheetPane? =
    firstOrNull { x >= it.left && x < it.right && y >= it.top && y < it.bottom }

internal fun worksheetPanes(geometry: SheetGeometry, x: Double, y: Double,
    width: Double, height: Double, frozen: Boolean, safeHeight: Double = height): List<WorksheetPane> {
    if (width <= 0 || height <= 0) return emptyList()
    // Oversized saved panes must leave room for scrolling on a small screen.
    val fx = if (frozen) geometry.columnEdge(geometry.sheet.freezeColumns).coerceIn(0.0, width / 2) else 0.0
    val fy = if (frozen) geometry.rowEdge(geometry.sheet.freezeRows).coerceIn(0.0, safeHeight / 2) else 0.0
    val result = ArrayList<WorksheetPane>(4)
    result.add(WorksheetPane(fx, fy, width, height, x, y))
    if (fy > 0) result.add(WorksheetPane(fx, 0.0, width, fy, x, 0.0, frozenY = true))
    if (fx > 0) result.add(WorksheetPane(0.0, fy, fx, height, 0.0, y, frozenX = true))
    if (fx > 0 && fy > 0) result.add(WorksheetPane(0.0, 0.0, fx, fy, 0.0, 0.0, frozenX = true, frozenY = true))
    return result
}

internal fun worksheetPaneRequests(geometry: SheetGeometry, request: SheetViewport,
    frozen: Boolean, safeHeight: Double? = null): List<SheetViewport> {
    val height = request.height / request.scale
    return worksheetPanes(geometry, request.x, request.y, request.width / request.scale,
        height, frozen, safeHeight?.coerceAtMost(height) ?: height).map { pane ->
        SheetViewport(request.sheet, pane.x + pane.left, pane.y + pane.top, request.scale,
            ceil((pane.right - pane.left) * request.scale).toInt().coerceIn(1, request.width),
            ceil((pane.bottom - pane.top) * request.scale).toInt().coerceIn(1, request.height)).checked()
    }
}
