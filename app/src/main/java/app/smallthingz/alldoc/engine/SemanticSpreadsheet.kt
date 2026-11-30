package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.CancellationSignal
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.scalarSafePrefixEnd
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.TreeMap

/** Saved values retain sparse coordinates. No formulas, macros or links execute. */
internal class SemanticSpreadsheet(document: Document, signal: CancellationSignal) {
    private companion object {
        // The repeat period of the PaperTexture shader in document units.
        const val PAPER_TEXTURE_PERIOD = 64.0
    }

    private class Sheet(val geometry: SheetGeometry, private val blocks: List<Block>) {
        // Publish only a complete index. A cancelled build can be retried by the next request.
        @Volatile private var rowIndex: TreeMap<Int, MutableList<Block>>? = null

        fun rows(signal: CancellationSignal): TreeMap<Int, MutableList<Block>> {
            signal.throwIfCanceled()
            rowIndex?.let { return it }
            return synchronized(this) {
                signal.throwIfCanceled()
                rowIndex ?: TreeMap<Int, MutableList<Block>>().also { rows ->
                    for ((offset, block) in blocks.withIndex()) {
                        if (offset % 256 == 0) signal.throwIfCanceled()
                        if (block.kind == "cell") rows.getOrPut(block.row) { ArrayList() }.add(block)
                    }
                    for (cells in rows.values) {
                        signal.throwIfCanceled()
                        if (cells.size > 1) cells.sortBy { it.column }
                    }
                    signal.throwIfCanceled()
                    rowIndex = rows
                }
            }
        }
    }

    private val sheets = buildMap {
        val rowCount = if (document.format == "XLS") 65_536 else SheetCellRange.MAX_ROWS
        val columnCount = if (document.format == "XLS") 256 else SheetCellRange.MAX_COLUMNS
        for ((index, section) in document.sections.withIndex()) {
            if (section.kind != "sheet") continue
            signal.throwIfCanceled()
            require(index in 0..SheetCellRange.MAX_SHEET) { "Too many worksheets" }
            var usedRows = 0
            var usedColumns = 0
            for ((offset, cell) in section.blocks.withIndex()) {
                if (offset % 256 == 0) signal.throwIfCanceled()
                if (cell.kind != "cell") continue
                require(cell.row in 0 until rowCount && cell.column in 0 until columnCount) { "Invalid worksheet cell" }
                usedRows = maxOf(usedRows, cell.row + 1)
                usedColumns = maxOf(usedColumns, cell.column + 1)
            }
            signal.throwIfCanceled()
            val info = SheetInfo(index, section.title, rowCount, columnCount, usedRows, usedColumns,
                columnCount * 120.0, rowCount * 28.0)
            put(index, Sheet(SheetGeometry(info), section.blocks))
        }
    }
    val info = WorkbookInfo(sheets.values.map { it.geometry.sheet }, sheets.keys.firstOrNull() ?: 0,
        (document.warnings + "Cell values only; styles, merged cells and drawing objects are not preserved." +
            if (document.truncated) listOf("Document excerpt: remaining content omitted.") else emptyList()).distinct())

    private fun sheet(index: Int): Sheet = sheets[index] ?: throw NoSuchElementException("Unknown worksheet $index")

    fun geometry(index: Int): SheetGeometry = sheet(index).geometry

    /** Exact saved fallback values for the selected cells, using the same TSV rules as the native workbook. */
    fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
        signal.throwIfCanceled()
        val sheet = sheet(range.sheet)
        val info = sheet.geometry.sheet
        val selected = range.checked(info)
        val rows = if (selected.firstRow < info.usedRows && selected.firstColumn < info.usedColumns)
            sheet.rows(signal) else null
        val result = StringBuilder()
        var bytes = 0
        var visited = 0
        for (row in selected.firstRow..selected.lastRow) {
            val cells = rows?.get(row)
            var offset = cells?.let { lowerColumn(it, selected.firstColumn) } ?: 0
            for (column in selected.firstColumn..selected.lastColumn) {
                if (visited++ % 256 == 0) signal.throwIfCanceled()
                if (column > selected.firstColumn) {
                    require(++bytes <= SheetCellRange.MAX_TEXT_BYTES) { "Selection exceeds worksheet copy limit" }
                    result.append('\t')
                }
                while (cells != null && offset < cells.size && cells[offset].column < column) offset++
                val value = cells?.getOrNull(offset)?.takeIf { it.column == column }?.text.orEmpty()
                val added = value.worksheetTextBytes(SheetCellRange.MAX_TEXT_BYTES - bytes, signal)
                val quote = added < 0
                bytes += kotlin.math.abs(added)
                if (quote) {
                    result.append('"')
                    for (character in value) {
                        if (character == '"') result.append('"')
                        result.append(character)
                    }
                    result.append('"')
                } else {
                    result.append(value)
                }
            }
            require(++bytes <= SheetCellRange.MAX_TEXT_BYTES) { "Selection exceeds worksheet copy limit" }
            result.append('\n')
        }
        signal.throwIfCanceled()
        return result.toString()
    }

    // A negative length marks a quoted value. UTF-8 encodes an unmatched surrogate as '?'.
    private fun String.worksheetTextBytes(limit: Int, signal: CancellationSignal): Int {
        var bytes = 0
        var quote = false
        var offset = 0
        var nextCancellationCheck = 256
        while (offset < length) {
            if (offset >= nextCancellationCheck) {
                signal.throwIfCanceled()
                nextCancellationCheck += 256
            }
            val character = this[offset++]
            when {
                character == '"' || character == '\t' || character == '\n' || character == '\r' -> {
                    if (!quote) bytes += 2
                    quote = true
                    bytes += if (character == '"') 2 else 1
                }
                character.code < 0x80 -> bytes++
                character.code < 0x800 -> bytes += 2
                character.isHighSurrogate() && offset < length && this[offset].isLowSurrogate() -> {
                    offset++
                    bytes += 4
                }
                character.isSurrogate() -> bytes++
                else -> bytes += 3
            }
            require(bytes <= limit) { "Selection exceeds worksheet copy limit" }
        }
        return if (quote) -bytes else bytes
    }

    fun render(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
        viewport.checked(); signal.throwIfCanceled()
        val sheet = sheet(viewport.sheet)
        val geometry = sheet.geometry
        val colors = DocumentColors.palette(settings)
        val image = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(colors.background)
            val canvas = Canvas(image)
            // Keep the shader phase precise even when the full document origin cannot fit in a Float.
            val unitsPerPixel = (1.0 / viewport.scale).toFloat()
            PaperTexture.background(canvas, image.width, image.height, settings,
                originX = (viewport.x % PAPER_TEXTURE_PERIOD).toFloat(),
                originY = (viewport.y % PAPER_TEXTURE_PERIOD).toFloat(),
                scaleX = unitsPerPixel, scaleY = unitsPerPixel)
            canvas.scale(viewport.scale.toFloat(), viewport.scale.toFloat())
            val right = minOf(geometry.sheet.width, viewport.x + viewport.width / viewport.scale)
            val bottom = minOf(geometry.sheet.height, viewport.y + viewport.height / viewport.scale)
            if (viewport.x < right && viewport.y < bottom) {
                val firstRow = geometry.rowAt(viewport.y); val lastRow = geometry.rowAt(bottom)
                val firstColumn = geometry.columnAt(viewport.x); val lastColumn = geometry.columnAt(right)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = colors.secondary; alpha = 32; strokeWidth = unitsPerPixel
                }
                // Subtract in Double first: large sheet coordinates cannot retain pixel precision in Float.
                val visibleWidth = (right - viewport.x).toFloat()
                val visibleHeight = (bottom - viewport.y).toFloat()
                for (row in firstRow..minOf(geometry.sheet.rowCount, lastRow + 1)) {
                    signal.throwIfCanceled()
                    val y = (geometry.rowEdge(row) - viewport.y).toFloat()
                    canvas.drawLine(0f, y, visibleWidth, y, paint)
                }
                for (column in firstColumn..minOf(geometry.sheet.columnCount, lastColumn + 1)) {
                    signal.throwIfCanceled()
                    val x = (geometry.columnEdge(column) - viewport.x).toFloat()
                    canvas.drawLine(x, 0f, x, visibleHeight, paint)
                }
                val info = geometry.sheet
                val rows = if (firstRow < info.usedRows && firstColumn < info.usedColumns)
                    sheet.rows(signal).subMap(firstRow, true, lastRow, true) else emptyMap()
                paint.color = colors.foreground; paint.textSize = 14f; paint.typeface = Typeface.DEFAULT
                val cellWidth = geometry.columnWidth.toFloat()
                val cellHeight = geometry.rowHeight.toFloat()
                for ((row, cells) in rows) {
                    signal.throwIfCanceled()
                    val y = (geometry.rowEdge(row) - viewport.y).toFloat()
                    var offset = lowerColumn(cells, firstColumn)
                    while (offset < cells.size && cells[offset].column <= lastColumn) {
                        if (offset % 128 == 0) signal.throwIfCanceled()
                        val cell = cells[offset++]
                        val x = (geometry.columnEdge(cell.column) - viewport.x).toFloat()
                        val saved = canvas.save()
                        canvas.clipRect(x + 4, y, x + cellWidth - 4, y + cellHeight)
                        val text = cell.text
                        val end = text.scalarSafePrefixEnd(256)
                        var lineEnd = 0
                        while (lineEnd < end && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
                        if (lineEnd < end) {
                            val singleLine = text.substring(0, end).replace('\n', ' ').replace('\r', ' ')
                            canvas.drawText(singleLine, x + 4, y + 19, paint)
                        } else {
                            canvas.drawText(text, 0, end, x + 4, y + 19, paint)
                        }
                        canvas.restoreToCount(saved)
                    }
                }
            }
            signal.throwIfCanceled()
        } catch (failure: Throwable) { image.recycle(); throw failure }
        return image
    }

    private fun lowerColumn(cells: List<Block>, column: Int): Int {
        var low = 0; var high = cells.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (cells[middle].column < column) low = middle + 1 else high = middle
        }
        return low
    }
}
