package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import kotlin.math.floor

/** Reader geometry is independent of the workbook's print pages and print settings. */
data class SheetInfo(val index: Int, val name: String, val rowCount: Int, val columnCount: Int,
    val usedRows: Int, val usedColumns: Int, val width: Double, val height: Double,
    val showGridlines: Boolean = true, val showHeadings: Boolean = true, val rightToLeft: Boolean = false,
    val freezeRows: Int = 0, val freezeColumns: Int = 0)
data class WorkbookInfo(val sheets: List<SheetInfo>, val activeSheet: Int, val warnings: List<String> = emptyList())

/** Inclusive worksheet coordinates. Copy requests are deliberately much smaller than sheet geometry. */
data class SheetCellRange(val sheet: Int, val firstRow: Int, val firstColumn: Int,
    val lastRow: Int = firstRow, val lastColumn: Int = firstColumn) {
    val cellCount: Long get() = (lastRow.toLong() - firstRow + 1L) * (lastColumn.toLong() - firstColumn + 1L)

    fun normalized() = copy(firstRow = minOf(firstRow, lastRow), firstColumn = minOf(firstColumn, lastColumn),
        lastRow = maxOf(firstRow, lastRow), lastColumn = maxOf(firstColumn, lastColumn))

    fun checked(): SheetCellRange = apply {
        require(sheet in 0..MAX_SHEET && firstRow in 0 until MAX_ROWS && lastRow in firstRow until MAX_ROWS &&
            firstColumn in 0 until MAX_COLUMNS && lastColumn in firstColumn until MAX_COLUMNS && cellCount <= MAX_CELLS) {
            "Invalid worksheet selection"
        }
    }

    fun checked(info: SheetInfo): SheetCellRange = checked().apply {
        require(sheet == info.index && lastRow < info.rowCount && lastColumn < info.columnCount) {
            "Selection exceeds worksheet bounds"
        }
    }

    fun contains(row: Int, column: Int) = row in firstRow..lastRow && column in firstColumn..lastColumn

    fun bounds(other: SheetCellRange): SheetCellRange {
        require(sheet == other.sheet) { "Selections belong to different worksheets" }
        val left = normalized()
        val right = other.normalized()
        return SheetCellRange(sheet, minOf(left.firstRow, right.firstRow), minOf(left.firstColumn, right.firstColumn),
            maxOf(left.lastRow, right.lastRow), maxOf(left.lastColumn, right.lastColumn))
    }

    companion object {
        const val MAX_SHEET = 1023
        const val MAX_ROWS = 1_048_576
        const val MAX_COLUMNS = 16_384
        const val MAX_CELLS = 65_536L
        const val MAX_TEXT_BYTES = 131_072
    }
}

class SheetGeometry(val sheet: SheetInfo, private val rowEdges: DoubleArray? = null,
    private val columnEdges: DoubleArray? = null, val rowHeight: Double = 28.0, val columnWidth: Double = 120.0,
    val merges: List<SheetCellRange> = emptyList(), val omittedMergeBounds: SheetCellRange? = null) {
    init {
        require(merges.size <= MAX_MERGES && merges.all {
            it == it.normalized() && it.sheet == sheet.index && it.firstRow >= 0 && it.lastRow < sheet.rowCount &&
                it.firstColumn >= 0 && it.lastColumn < sheet.columnCount
        }) { "Invalid worksheet merges" }
        require(omittedMergeBounds == null || omittedMergeBounds.let {
            it == it.normalized() && it.sheet == sheet.index && it.firstRow >= 0 && it.lastRow < sheet.rowCount &&
                it.firstColumn >= 0 && it.lastColumn < sheet.columnCount
        }) { "Invalid omitted worksheet merge bounds" }
    }
    // Geometry is built off the UI thread. Each ordering is traversed at most once per selection.
    private val mergeTopOrder = merges.indices.sortedBy { merges[it].firstRow }.toIntArray()
    private val mergeBottomOrder = merges.indices.sortedByDescending { merges[it].lastRow }.toIntArray()
    private val mergeLeftOrder = merges.indices.sortedBy { merges[it].firstColumn }.toIntArray()
    private val mergeRightOrder = merges.indices.sortedByDescending { merges[it].lastColumn }.toIntArray()

    private val mergeBounds = if (merges.isEmpty()) null else SheetCellRange(sheet.index,
        merges[mergeTopOrder.first()].firstRow, merges[mergeLeftOrder.first()].firstColumn,
        merges[mergeBottomOrder.first()].lastRow, merges[mergeRightOrder.first()].lastColumn)

    /** Close an interactive rectangle over every intersecting merge without changing explicit API ranges. */
    fun expandSelection(range: SheetCellRange): SheetCellRange {
        val initial = range.normalized()
        require(initial.sheet == sheet.index && initial.firstRow >= 0 && initial.lastRow < sheet.rowCount &&
            initial.firstColumn >= 0 && initial.lastColumn < sheet.columnCount) { "Selection exceeds worksheet bounds" }
        val bounds = mergeBounds ?: return initial
        if (initial.lastRow < bounds.firstRow || initial.firstRow > bounds.lastRow ||
            initial.lastColumn < bounds.firstColumn || initial.firstColumn > bounds.lastColumn) return initial
        var firstRow = initial.firstRow
        var lastRow = initial.lastRow
        var firstColumn = initial.firstColumn
        var lastColumn = initial.lastColumn
        val remaining = IntArray(merges.size) { 15 }
        val pending = IntArray(merges.size)
        var head = 0
        var tail = 0
        fun satisfy(index: Int, side: Int) {
            remaining[index] = remaining[index] and side.inv()
            if (remaining[index] == 0) pending[tail++] = index
        }
        var top = 0
        var bottom = 0
        var left = 0
        var right = 0
        // Each merge has four monotonic intersection conditions and enters the queue once.
        // Expanding a side only clears conditions; total work and scratch stay O(merges).
        while (true) {
            while (top < merges.size && merges[mergeTopOrder[top]].firstRow <= lastRow)
                satisfy(mergeTopOrder[top++], 1)
            while (bottom < merges.size && merges[mergeBottomOrder[bottom]].lastRow >= firstRow)
                satisfy(mergeBottomOrder[bottom++], 2)
            while (left < merges.size && merges[mergeLeftOrder[left]].firstColumn <= lastColumn)
                satisfy(mergeLeftOrder[left++], 4)
            while (right < merges.size && merges[mergeRightOrder[right]].lastColumn >= firstColumn)
                satisfy(mergeRightOrder[right++], 8)
            if (head == tail) break
            while (head < tail) {
                val merge = merges[pending[head++]]
                firstRow = minOf(firstRow, merge.firstRow)
                lastRow = maxOf(lastRow, merge.lastRow)
                firstColumn = minOf(firstColumn, merge.firstColumn)
                lastColumn = maxOf(lastColumn, merge.lastColumn)
            }
        }
        // Oversized closures remain visible; the existing Copy guard reports its cell limit.
        return initial.copy(firstRow = firstRow, firstColumn = firstColumn,
            lastRow = lastRow, lastColumn = lastColumn)
    }

    fun rowEdge(index: Int): Double = rowEdges?.get(index.coerceIn(0, sheet.rowCount)) ?: index.coerceIn(0, sheet.rowCount) * rowHeight
    fun columnEdge(index: Int): Double = columnEdges?.get(index.coerceIn(0, sheet.columnCount)) ?: index.coerceIn(0, sheet.columnCount) * columnWidth
    fun rowAt(position: Double): Int = at(position, rowEdges, rowHeight, sheet.rowCount)
    fun columnAt(position: Double): Int = at(position, columnEdges, columnWidth, sheet.columnCount)
    internal fun rowAt(position: Double, hint: Int): Int = hintedAt(position, rowEdges, rowHeight, sheet.rowCount, hint)
    internal fun columnAt(position: Double, hint: Int): Int = hintedAt(position, columnEdges, columnWidth, sheet.columnCount, hint)

    private fun hintedAt(position: Double, edges: DoubleArray?, step: Double, count: Int, hint: Int): Int {
        // An explicit half-open interval identifies the same cell as upper_bound, even beside hidden cells.
        if (edges != null && hint >= 0 && hint < count && hint < edges.lastIndex &&
            edges[hint] <= position && position < edges[hint + 1]) return hint
        return at(position, edges, step, count)
    }

    /** A covered merged cell resolves to the merge origin and its full visible bounds. */
    fun cellRange(row: Int, column: Int): SheetCellRange {
        val safeRow = row.coerceIn(0, sheet.rowCount - 1)
        val safeColumn = column.coerceIn(0, sheet.columnCount - 1)
        if (mergeBounds?.contains(safeRow, safeColumn) == true) {
            merges.firstOrNull { it.contains(safeRow, safeColumn) }?.let { return it }
        }
        return SheetCellRange(sheet.index, safeRow, safeColumn)
    }
    /** Single-cell copy resolves native merges directly; larger ranges need complete local geometry. */
    fun canCopySelection(range: SheetCellRange): Boolean {
        val selected = range.normalized()
        if (selected.sheet != sheet.index || selected.firstRow < 0 || selected.lastRow >= sheet.rowCount ||
            selected.firstColumn < 0 || selected.lastColumn >= sheet.columnCount) return false
        val omitted = omittedMergeBounds ?: return true
        return selected.cellCount == 1L || selected.lastRow < omitted.firstRow || selected.firstRow > omitted.lastRow ||
            selected.lastColumn < omitted.firstColumn || selected.firstColumn > omitted.lastColumn
    }
    private fun at(position: Double, edges: DoubleArray?, step: Double, count: Int): Int {
        if (!position.isFinite()) return 0
        if (edges == null) return floor(position / step).toInt().coerceIn(0, count - 1)
        var low = 0; var high = edges.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (edges[middle] <= position) low = middle + 1 else high = middle
        }
        return (low - 1).coerceIn(0, count - 1)
    }
    companion object { const val MAX_MERGES = 4096 }
}
data class SheetViewport(val sheet: Int, val x: Double, val y: Double, val scale: Double, val width: Int, val height: Int) {
    fun checked(): SheetViewport = apply {
        require(sheet in 0..1023 && x.isFinite() && y.isFinite() && x in 0.0..1e9 && y in 0.0..1e9 &&
            scale.isFinite() && scale in MIN_SCALE..MAX_SCALE && width in 1..MAX_EDGE && height in 1..MAX_EDGE &&
            width.toLong() * height <= MAX_PIXELS) { "Invalid worksheet viewport" }
    }
    companion object {
        const val MIN_SCALE = .0625
        const val MAX_SCALE = 256.0
        const val MAX_EDGE = 4096
        const val MAX_PIXELS = 8_000_000L
    }
}
/** Published pixels are immutable and may remain in Compose while a replacement is rendered. */
data class SheetRaster(val bitmap: Bitmap, val viewport: SheetViewport)
data class SheetFrame(val bitmap: Bitmap, val viewport: SheetViewport,
    val regions: List<SheetRaster> = listOf(SheetRaster(bitmap, viewport)))
