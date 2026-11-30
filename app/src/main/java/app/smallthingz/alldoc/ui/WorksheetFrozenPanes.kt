package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import kotlin.math.ceil

/** Disjoint paint/hit regions, expressed in worksheet units relative to the body origin. */
internal data class WorksheetPane(val left: Double, val top: Double, val right: Double,
    val bottom: Double, val x: Double, val y: Double)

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
    if (fy > 0) result.add(WorksheetPane(fx, 0.0, width, fy, x, 0.0))
    if (fx > 0) result.add(WorksheetPane(0.0, fy, fx, height, 0.0, y))
    if (fx > 0 && fy > 0) result.add(WorksheetPane(0.0, 0.0, fx, fy, 0.0, 0.0))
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
