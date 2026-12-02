package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.state.ViewportState
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class WorksheetPoint(val x: Float, val y: Float) {
    operator fun minus(other: WorksheetPoint) = WorksheetPoint(x - other.x, y - other.y)
    fun getDistanceSquared() = x * x + y * y
    companion object { val Zero = WorksheetPoint(0f, 0f) }
}
internal data class WorksheetSize(val width: Float, val height: Float) {
    fun pixelSize() = WorksheetPixelSize(ceil(width).toInt(), ceil(height).toInt())
    companion object { val Zero = WorksheetSize(0f, 0f) }
}
internal data class WorksheetPixelSize(val width: Int, val height: Int) {
    companion object { val Zero = WorksheetPixelSize(0, 0) }
}
internal data class WorksheetRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val topLeft get() = WorksheetPoint(left, top)
    val bottomRight get() = WorksheetPoint(right, bottom)
    val center get() = WorksheetPoint((left + right) / 2, (top + bottom) / 2)
    val width get() = right - left
    val height get() = bottom - top
}

internal enum class WorksheetSelectionHandle { START, END }

/** Stable row-major entry point for keyboard and accessibility selection, independent of viewport height. */
internal fun worksheetFirstVisibleCell(geometry: SheetGeometry, position: SheetPosition,
    viewport: WorksheetSize): SheetCellRange? {
    if (position.sheet != geometry.sheet.index || !viewport.width.isFinite() || !viewport.height.isFinite() ||
        viewport.width <= 0f || viewport.height <= 0f || !position.x.isFinite() || !position.y.isFinite() ||
        position.x < 0.0 || position.y < 0.0 || position.x >= geometry.sheet.width || position.y >= geometry.sheet.height) return null
    val cell = geometry.cellRange(geometry.rowAt(position.y), geometry.columnAt(position.x))
    return cell.takeIf { geometry.columnEdge(it.lastColumn + 1) > position.x &&
        geometry.rowEdge(it.lastRow + 1) > position.y }
}

/** Map a body-space pointer to the exact logical cell represented by the worksheet raster. */
internal fun worksheetCellAt(geometry: SheetGeometry, position: SheetPosition, origin: WorksheetPoint,
    viewport: WorksheetSize, point: WorksheetPoint, density: Double): SheetCellRange? {
    if (position.sheet != geometry.sheet.index || viewport.width <= 0f || viewport.height <= 0f ||
        !point.x.isFinite() || !point.y.isFinite() || point.x < origin.x || point.y < origin.y ||
        point.x >= origin.x + viewport.width || point.y >= origin.y + viewport.height) return null
    val scale = worksheetScale(position.zoom, density)
    val x = position.x + (point.x - origin.x) / scale
    val y = position.y + (point.y - origin.y) / scale
    if (x < 0.0 || y < 0.0 || x >= geometry.sheet.width || y >= geometry.sheet.height) return null
    return geometry.cellRange(geometry.rowAt(y), geometry.columnAt(x))
}

/** Selection pixels derive from logical edges, so they stay attached while the raster refines. */
internal fun worksheetSelectionBounds(geometry: SheetGeometry, position: SheetPosition, origin: WorksheetPoint,
    range: SheetCellRange, density: Double): WorksheetRect {
    require(range.sheet == geometry.sheet.index && position.sheet == range.sheet) { "Selection belongs to another worksheet" }
    val selected = range.normalized()
    val scale = worksheetScale(position.zoom, density)
    return WorksheetRect(
        origin.x + ((geometry.columnEdge(selected.firstColumn) - position.x) * scale).toFloat(),
        origin.y + ((geometry.rowEdge(selected.firstRow) - position.y) * scale).toFloat(),
        origin.x + ((geometry.columnEdge(selected.lastColumn + 1) - position.x) * scale).toFloat(),
        origin.y + ((geometry.rowEdge(selected.lastRow + 1) - position.y) * scale).toFloat(),
    )
}

/** A corner belongs only to the pane containing the selection immediately inside it. */
internal fun worksheetSelectionCornerVisible(point: WorksheetPoint, pane: WorksheetRect,
    handle: WorksheetSelectionHandle): Boolean = worksheetSelectionCornerVisible(
        point.x, point.y, pane.left, pane.top, pane.right, pane.bottom, handle)

internal fun worksheetSelectionCornerVisible(x: Float, y: Float, left: Float, top: Float,
    right: Float, bottom: Float, handle: WorksheetSelectionHandle): Boolean = when (handle) {
    WorksheetSelectionHandle.START -> x >= left && x < right && y >= top && y < bottom
    WorksheetSelectionHandle.END -> x > left && x <= right && y > top && y <= bottom
}

internal fun worksheetSelectionHandle(bounds: WorksheetRect, point: WorksheetPoint, radius: Float,
    pane: WorksheetRect): WorksheetSelectionHandle? {
    if (radius <= 0f || !radius.isFinite() || !point.x.isFinite() || !point.y.isFinite()) return null
    val start = if (worksheetSelectionCornerVisible(bounds.topLeft, pane, WorksheetSelectionHandle.START))
        (point - bounds.topLeft).getDistanceSquared() else Float.POSITIVE_INFINITY
    val end = if (worksheetSelectionCornerVisible(bounds.bottomRight, pane, WorksheetSelectionHandle.END))
        (point - bounds.bottomRight).getDistanceSquared() else Float.POSITIVE_INFINITY
    val limit = radius * radius
    return when {
        minOf(start, end) > limit -> null
        start <= end -> WorksheetSelectionHandle.START
        else -> WorksheetSelectionHandle.END
    }
}

/** Move the accepted corner by pointer displacement, retaining its grab offset and source edge.
 * END is an exclusive boundary: an exact edge still belongs to the cell before it. */
internal fun worksheetSelectionDragCell(geometry: SheetGeometry, initial: SheetCellRange,
    handle: WorksheetSelectionHandle, displacement: WorksheetPoint, scale: Double): SheetCellRange? {
    if (initial.sheet != geometry.sheet.index || !scale.isFinite() || scale <= 0.0 ||
        !displacement.x.isFinite() || !displacement.y.isFinite()) return null
    val range = initial.normalized()
    val end = handle == WorksheetSelectionHandle.END
    val x = geometry.columnEdge(if (end) range.lastColumn + 1 else range.firstColumn) + displacement.x / scale
    val y = geometry.rowEdge(if (end) range.lastRow + 1 else range.firstRow) + displacement.y / scale
    val insideX = if (end) Math.nextDown(x) else x
    val insideY = if (end) Math.nextDown(y) else y
    if (insideX < 0.0 || insideY < 0.0 || insideX >= geometry.sheet.width || insideY >= geometry.sheet.height) return null
    return geometry.cellRange(geometry.rowAt(insideY), geometry.columnAt(insideX))
}

private inline fun worksheetVisibleBand(index: Int, direction: Int, count: Int,
    edge: (Int) -> Double): Int {
    require(index in 0 until count)
    val step = direction.coerceIn(-1, 1)
    if (step == 0) return index
    var candidate = index + step
    while (candidate in 0 until count) {
        if (edge(candidate + 1) > edge(candidate)) return candidate
        candidate += step
    }
    return index
}

internal fun worksheetSelectionFocusStep(geometry: SheetGeometry, focus: SheetCellRange,
    rowDelta: Int, columnDelta: Int): SheetCellRange {
    val current = focus.normalized()
    require(current.sheet == geometry.sheet.index && current.firstRow >= 0 &&
        current.lastRow < geometry.sheet.rowCount && current.firstColumn >= 0 &&
        current.lastColumn < geometry.sheet.columnCount)
    val row = when {
        rowDelta < 0 -> worksheetVisibleBand(current.firstRow, -1, geometry.sheet.rowCount, geometry::rowEdge)
        rowDelta > 0 -> worksheetVisibleBand(current.lastRow, 1, geometry.sheet.rowCount, geometry::rowEdge)
        else -> current.firstRow
    }
    val column = when {
        columnDelta < 0 -> worksheetVisibleBand(current.firstColumn, -1, geometry.sheet.columnCount, geometry::columnEdge)
        columnDelta > 0 -> worksheetVisibleBand(current.lastColumn, 1, geometry.sheet.columnCount, geometry::columnEdge)
        else -> current.firstColumn
    }
    return geometry.cellRange(row, column)
}

private fun worksheetSelectionRevealAxis(origin: Double, viewport: Double, start: Double,
    end: Double, direction: Int, extent: Double, pinned: Double): Double {
    val limit = max(0.0, extent - viewport)
    val camera = origin.coerceIn(0.0, limit)
    if (pinned > 0.0 && end <= pinned) return camera
    val current = camera + pinned
    val available = viewport - pinned
    val targetStart = maxOf(start, pinned)
    if (targetStart >= current && end <= current + available) return camera
    val span = end - targetStart
    val requested = when {
        span <= available && targetStart < current -> targetStart
        span <= available -> end - available
        direction < 0 -> targetStart
        direction > 0 -> end - available
        end <= current -> end - available
        targetStart >= current + available -> targetStart
        else -> current // An oversized orthogonal merge already intersects the viewport.
    }
    return (requested - pinned).coerceIn(0.0, limit)
}

/** Keep the keyboard-reached focus visible without panning on a blocked/hidden-edge step. */
internal fun worksheetSelectionRevealPosition(geometry: SheetGeometry, position: SheetPosition,
    previousFocus: SheetCellRange, reachedFocus: SheetCellRange, viewport: WorksheetSize, density: Double,
    rowDelta: Int, columnDelta: Int, revealSameFocus: Boolean = false,
    pinnedWidth: Double = 0.0, pinnedHeight: Double = 0.0): SheetPosition {
    val previous = previousFocus.normalized()
    val reached = reachedFocus.normalized()
    fun valid(range: SheetCellRange) = range.sheet == geometry.sheet.index && range.firstRow >= 0 &&
        range.lastRow < geometry.sheet.rowCount && range.firstColumn >= 0 &&
        range.lastColumn < geometry.sheet.columnCount
    require(position.sheet == geometry.sheet.index && valid(previous) && valid(reached))
    if ((previous == reached && !revealSameFocus) || viewport.width <= 0f || viewport.height <= 0f ||
        !viewport.width.isFinite() || !viewport.height.isFinite()) return position
    val scale = worksheetScale(position.zoom, density)
    val visibleWidth = viewport.width.toDouble() / scale
    val visibleHeight = viewport.height.toDouble() / scale
    return position.copy(
        x = worksheetSelectionRevealAxis(position.x, visibleWidth,
            geometry.columnEdge(reached.firstColumn), geometry.columnEdge(reached.lastColumn + 1),
            columnDelta, geometry.sheet.width, pinnedWidth),
        y = worksheetSelectionRevealAxis(position.y, visibleHeight,
            geometry.rowEdge(reached.firstRow), geometry.rowEdge(reached.lastRow + 1),
            rowDelta, geometry.sheet.height, pinnedHeight),
    )
}

internal fun worksheetResizeSelection(geometry: SheetGeometry, current: SheetCellRange,
    hit: SheetCellRange, handle: WorksheetSelectionHandle): SheetCellRange {
    require(current.sheet == geometry.sheet.index && hit.sheet == current.sheet)
    return worksheetSelectionFixedCell(geometry, current, handle).bounds(hit).normalized()
}

internal fun worksheetSelectionFixedCell(geometry: SheetGeometry, current: SheetCellRange,
    handle: WorksheetSelectionHandle): SheetCellRange {
    require(current.sheet == geometry.sheet.index)
    return if (handle == WorksheetSelectionHandle.START)
        geometry.cellRange(current.lastRow, current.lastColumn)
    else geometry.cellRange(current.firstRow, current.firstColumn)
}

internal fun worksheetSelectionLabel(range: SheetCellRange): String {
    val selected = range.normalized()
    val first = "${worksheetColumn(selected.firstColumn)}${selected.firstRow + 1}"
    val last = "${worksheetColumn(selected.lastColumn)}${selected.lastRow + 1}"
    return if (first == last) first else "$first:$last"
}

internal fun worksheetScale(zoom: Float, density: Double): Double {
    val level = zoom.takeIf { it.isFinite() && it > 0f } ?: 1f
    val pixels = density.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
    return (level * pixels).coerceIn(.25, SheetViewport.MAX_SCALE)
}

/** Preserve the document point beneath the fingers, then clamp to the sheet bounds. */
internal fun worksheetTransform(before: SheetPosition, sheetWidth: Double, sheetHeight: Double,
    width: Double, height: Double, density: Double, focusX: Double, focusY: Double,
    panX: Double, panY: Double, factor: Float): SheetPosition {
    val zoom = (before.zoom * factor.takeIf { it.isFinite() && it > 0f }.let { it ?: 1f }).coerceIn(.25f, ViewportState.MAX_ZOOM)
    val old = worksheetScale(before.zoom, density)
    val next = worksheetScale(zoom, density)
    return before.copy(zoom = zoom,
        x = (before.x + focusX / old - (focusX + panX) / next).coerceIn(0.0, max(0.0, sheetWidth - width / next)),
        y = (before.y + focusY / old - (focusY + panY) / next).coerceIn(0.0, max(0.0, sheetHeight - height / next)))
}

/** Spend the raster budget on visible pixels first; quantized overscan only uses spare capacity. */
internal class WorksheetRasterSize(val width: Double, val height: Double) {
    private val step: Double
    private val rasterWidth: Int
    private val rasterHeight: Int
    private val downsample: Double

    init {
        val visibleWidth = ceil(width).coerceAtLeast(1.0)
        val visibleHeight = ceil(height).coerceAtLeast(1.0)
        val spareArea = (sqrt((visibleWidth - visibleHeight) * (visibleWidth - visibleHeight) +
            4.0 * SheetViewport.MAX_PIXELS) - visibleWidth - visibleHeight) / 2.0
        val padding = minOf(192.0, SheetViewport.MAX_EDGE - visibleWidth, SheetViewport.MAX_EDGE - visibleHeight,
            spareArea).coerceAtLeast(0.0)
        step = floor(padding / 2.0)
        val paddedWidth = visibleWidth + 2.0 * step
        val paddedHeight = visibleHeight + 2.0 * step
        val fit = minOf(1.0, SheetViewport.MAX_EDGE / paddedWidth, SheetViewport.MAX_EDGE / paddedHeight,
            sqrt(SheetViewport.MAX_PIXELS / (paddedWidth * paddedHeight)))
        rasterWidth = floor(paddedWidth * fit).toInt().coerceIn(1, SheetViewport.MAX_EDGE)
        rasterHeight = floor(paddedHeight * fit).toInt().coerceIn(1, SheetViewport.MAX_EDGE)
        // Derive density from the rounded allocation so both axes still cover the full visible extent.
        downsample = minOf(1.0, rasterWidth / paddedWidth, rasterHeight / paddedHeight)
    }

    fun request(position: SheetPosition, scale: Double): SheetViewport {
        // Center each quantized neighborhood. Flooring here could leave less than one pixel
        // ahead of the viewport even when the allocation contained ample padding behind it.
        val x = if (step == 0.0) position.x else max(0.0, (floor(position.x * scale / step + .5) * step - step) / scale)
        val y = if (step == 0.0) position.y else max(0.0, (floor(position.y * scale / step + .5) * step - step) / scale)
        return SheetViewport(position.sheet, x, y, scale * downsample, rasterWidth, rasterHeight).checked()
    }
}

internal fun worksheetRequest(position: SheetPosition, width: Double, height: Double, density: Double): SheetViewport =
    WorksheetRasterSize(width, height).request(position, worksheetScale(position.zoom, density))

/** Export visible cells, independently of padded render requests or their completion. */
internal fun worksheetVisibleViewport(position: SheetPosition, size: WorksheetPixelSize, density: Double): SheetViewport? {
    if (size.width <= 0 || size.height <= 0 || !density.isFinite() || density <= 0) return null
    val downsample = min(1.0, 2800.0 / max(size.width, size.height))
    val scale = worksheetScale(position.zoom, density) * downsample
    if (scale < .0625) return null
    return SheetViewport(position.sheet, position.x, position.y, scale,
        ceil(size.width * downsample).toInt().coerceIn(1, 2800),
        ceil(size.height * downsample).toInt().coerceIn(1, 2800)).checked()
}

/** Skip hidden bands and subpixel runs without imposing an index cutoff on the visible headers. */
internal inline fun worksheetHeaderNext(index: Int, start: Double, end: Double, minimumUnits: Double, at: (Double) -> Int) =
    max(index + 1, at(max(end, start + minimumUnits)))

internal fun worksheetColumn(index: Int): String {
    var number = index.coerceAtLeast(0) + 1
    val result = StringBuilder()
    while (number > 0) { number--; result.append(('A'.code + number % 26).toChar()); number /= 26 }
    return result.reverse().toString()
}

internal fun worksheetThumb(position: Double, viewport: Double, extent: Double, track: Double): Pair<Double, Double>? {
    if (extent <= viewport || track <= 0) return null
    val length = (track * viewport / extent).coerceIn(min(24.0, track), track)
    return ((position / (extent - viewport)).coerceIn(0.0, 1.0) * (track - length)) to length
}

/** Request one visible covered coordinate; the engine resolves its merged-cell origin. */
internal fun worksheetTextCell(geometry: SheetGeometry, range: SheetCellRange): SheetCellRange? {
    if (!geometry.canCopySelection(range) || geometry.cellRange(range.firstRow, range.firstColumn) != range) return null
    val row = geometry.rowAt(geometry.rowEdge(range.firstRow))
    val column = geometry.columnAt(geometry.columnEdge(range.firstColumn))
    if (!range.contains(row, column) || geometry.rowEdge(row + 1) <= geometry.rowEdge(row) ||
        geometry.columnEdge(column + 1) <= geometry.columnEdge(column)) return null
    return SheetCellRange(range.sheet, row, column)
}

/** The shared sheet callback returns TSV; this affordance requests exactly one field. */
internal fun worksheetCellText(tsv: String): String {
    require(tsv.length <= SheetCellRange.MAX_TEXT_BYTES && tsv.endsWith('\n')) { "Cell text unavailable" }
    val end = tsv.lastIndex
    if (!tsv.startsWith('"')) {
        require((0 until end).none { tsv[it] == '\t' || tsv[it] == '\n' || tsv[it] == '\r' || tsv[it] == '"' }) { "Cell text unavailable" }
        return tsv.substring(0, end)
    }
    require(end >= 2 && tsv[end - 1] == '"') { "Cell text unavailable" }
    return buildString(end - 2) {
        var index = 1
        while (index < end - 1) {
            val character = tsv[index++]
            if (character == '"') require(index < end - 1 && tsv[index++] == '"') { "Cell text unavailable" }
            append(character)
        }
    }
}

