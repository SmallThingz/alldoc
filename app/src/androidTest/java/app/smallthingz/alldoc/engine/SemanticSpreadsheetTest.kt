package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SemanticSpreadsheetTest {
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private fun document(vararg cells: Block, format: String = "ODS") =
        Document(format, sections = listOf(Section("Sheet", "sheet", cells.toList())))
    private fun cell(row: Int, column: Int, text: String = "Saved value") = Block("cell", text, row, column)
    private fun pixels(image: Bitmap) = IntArray(image.width * image.height).also {
        image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
    }

    @Test fun recordsWorksheetStageBaselines() {
        val rows = 512
        val columns = 96
        val source = Document("ODS", sections = listOf(
            Section("Metadata"),
            Section("Dense", "sheet", List(rows * columns) { offset ->
                cell(offset / columns, columns - 1 - offset % columns, "Cached value $offset")
            }),
            Section("Sparse", "sheet", listOf(cell(1_048_575, 16_383)))
        ))
        val signal = CancellationSignal()
        val viewport = SheetViewport(1, 20 * 120.0 + .125, 120 * 28.0 + .125, 1.0, 960, 560)
        val pans = List(12) { viewport.copy(x = viewport.x + it * 24, y = viewport.y + it * 7) }
        val zooms = List(12) { viewport.copy(scale = 1.0 + it * .25) }
        val selection = SheetCellRange(1, 120, 20, 139, 27)
        val samples = linkedMapOf<String, MutableList<Long>>()
        fun <T> measure(stage: String, record: Boolean, action: () -> T): T {
            val start = System.nanoTime()
            val result = action()
            val elapsed = System.nanoTime() - start
            if (record) samples.getOrPut(stage) { ArrayList() }.add(elapsed)
            return result
        }
        repeat(8) { iteration ->
            val record = iteration >= 3
            val workbook = measure("metadata", record) { SemanticSpreadsheet(source, signal) }
            assertEquals(listOf(1, 2), workbook.info.sheets.map { it.index })
            assertEquals(rows, measure("geometry", record) { workbook.geometry(1) }.sheet.usedRows)
            measure("first raster", record) { workbook.render(viewport, original, signal) }.recycle()
            for (pan in pans) measure("pan raster", record) { workbook.render(pan, original, signal) }.recycle()
            for (zoom in zooms) measure("zoom raster", record) { workbook.render(zoom, original, signal) }.recycle()
            assertEquals(20, measure("selection TSV", record) { workbook.sheetText(selection, signal) }.count { it == '\n' })
        }
        for ((stage, timings) in samples) {
            val sorted = timings.sorted()
            android.util.Log.i("SemanticSpreadsheet", "$stage ns: n=${sorted.size}, median=${sorted[sorted.size / 2]}, samples=$timings")
        }
    }

    @Test fun sparseSheetKeepsFarCoordinatesAndBlankSpaceWithoutInventingFormatting() {
        val source = Document("ODS", warnings = listOf("Cached formula values"), sections = listOf(
            Section("Metadata"), Section("Far", "sheet", listOf(cell(1_048_575, 16_383))),
            Section("Empty", "sheet")))
        val workbook = SemanticSpreadsheet(source, CancellationSignal())
        assertEquals(listOf(1, 2), workbook.info.sheets.map { it.index })
        val far = workbook.geometry(1)
        assertEquals(1_048_576, far.sheet.rowCount); assertEquals(16_384, far.sheet.columnCount)
        assertEquals(1_048_576, far.sheet.usedRows); assertEquals(16_384, far.sheet.usedColumns)
        assertEquals(1_048_575, far.rowAt(far.rowEdge(1_048_575)))
        assertEquals(16_383, far.columnAt(far.columnEdge(16_383)))
        val empty = workbook.geometry(2).sheet
        assertEquals(0, empty.usedRows); assertEquals(0, empty.usedColumns)
        assertEquals(far.sheet.rowCount, empty.rowCount)
        assertTrue(workbook.info.warnings.contains("Cached formula values"))
        assertTrue(workbook.info.warnings.any { "merged cells" in it && "not preserved" in it })
        val legacy = SemanticSpreadsheet(document(cell(65_535, 255), format = "XLS"), CancellationSignal()).geometry(0)
        assertEquals(65_536, legacy.sheet.rowCount); assertEquals(256, legacy.sheet.columnCount)
    }

    @Test fun farCellPixelsRemainIdenticalToOriginAtHighZoomAndFractionalOffsets() {
        val signal = CancellationSignal()
        val near = SemanticSpreadsheet(document(cell(0, 0)), signal)
        val far = SemanticSpreadsheet(document(cell(1_048_575, 16_383)), signal)
        for (scale in listOf(1.0, 8.0, 32.0)) for (mode in listOf(ReadingMode.ORIGINAL, ReadingMode.ADAPTIVE)) {
            val width = minOf(2400, (110 * scale).toInt())
            val height = (25 * scale).toInt()
            val viewport = SheetViewport(0, .125, .125, scale, width, height)
            val settings = ThemeSettings(mode)
            val expected = near.render(viewport, settings, signal)
            val actual = far.render(viewport.copy(x = 16_383 * 120.0 + .125, y = 1_048_575 * 28.0 + .125), settings, signal)
            try { assertArrayEquals("large coordinates at $scale, $mode", pixels(expected), pixels(actual)) }
            finally { expected.recycle(); actual.recycle() }
        }
    }

    @Test fun worksheetPaletteAppliesToPaperGridAndTextInEveryMode() {
        val signal = CancellationSignal()
        val workbook = SemanticSpreadsheet(document(cell(0, 0, "MMMM")), signal)
        val viewport = SheetViewport(0, 0.0, 8.0, 4.0, 320, 72)
        for (mode in ReadingMode.entries) {
            val settings = ThemeSettings(mode, paper = false)
            val palette = DocumentColors.palette(settings)
            val image = workbook.render(viewport, settings, signal)
            val grid = Bitmap.createBitmap(1, viewport.height, Bitmap.Config.ARGB_8888)
            try {
                grid.eraseColor(palette.background)
                Canvas(grid).drawLine(0f, 0f, 0f, viewport.height.toFloat(), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette.secondary
                    alpha = 32
                    strokeWidth = 1f
                })
                assertEquals("$mode paper", palette.background, image.getPixel(300, 24))
                assertEquals("$mode grid", grid.getPixel(0, 24), image.getPixel(0, 24))
                assertTrue("$mode text", pixels(image).contains(palette.foreground))
            } finally {
                image.recycle()
                grid.recycle()
            }
        }
    }

    @Test fun paperGrainUsesTheSameFarDocumentCoordinatesAcrossTilesAndZoom() {
        val signal = CancellationSignal()
        val workbook = SemanticSpreadsheet(document(), signal)
        val base = SheetViewport(0, 16_383 * 120.0 + 17.125, 1_048_575 * 28.0 + 8.125, 1.0, 24, 12)
        val tile = base.copy(x = base.x + 7, y = base.y + 3, width = 12, height = 6)
        val zoom = tile.copy(scale = 3.0, width = tile.width * 3, height = tile.height * 3)
        val settings = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paperRoughness = 100, paper = true, tint = true)
        val paper = DocumentColors.palette(settings).background
        val overview = workbook.render(base, settings, signal)
        val detail = workbook.render(tile, settings, signal)
        val magnified = workbook.render(zoom, settings, signal)
        try {
            assertTrue(pixels(detail).any { it != paper })
            for (y in 0 until tile.height) for (x in 0 until tile.width) {
                val expected = PaperTexture.pixel(paper, (tile.x + x + .5).toInt(), (tile.y + y + .5).toInt(),
                    settings.paperRoughness, paper)
                assertEquals("overview ($x, $y)", expected, overview.getPixel(x + 7, y + 3))
                assertEquals("shifted tile ($x, $y)", expected, detail.getPixel(x, y))
                // An odd scale ratio gives both rasters a pixel center at exactly the same document point.
                assertEquals("zoomed tile ($x, $y)", expected, magnified.getPixel(x * 3 + 1, y * 3 + 1))
            }
        } finally {
            overview.recycle()
            detail.recycle()
            magnified.recycle()
        }
    }

    @Test fun visibleColumnLookupMatchesSparseResultWithoutMovingOrMergingCells() {
        val signal = CancellationSignal()
        val target = 12_345
        val denseRow = (16_383 downTo 0).map { cell(9, it, if (it == target) "Visible" else "Other") }
        val full = SemanticSpreadsheet(Document("ODS", sections = listOf(Section("Sheet", "sheet", denseRow))), signal)
        val sparse = SemanticSpreadsheet(document(cell(9, target, "Visible")), signal)
        val viewport = SheetViewport(0, target * 120.0, 9 * 28.0, 4.0, 480, 112)
        val expected = sparse.render(viewport, original, signal)
        val actual = full.render(viewport, original, signal)
        try { assertArrayEquals(pixels(expected), pixels(actual)) }
        finally { expected.recycle(); actual.recycle() }
        val blank = sparse.render(viewport.copy(x = (target + 10) * 120.0, y = 50 * 28.0), original, signal)
        try {
            assertEquals(DocumentColors.palette(original).background, blank.getPixel(40, 40))
        } finally { blank.recycle() }
    }

    @Test fun deferredSheetAccessPreservesSparseTsvOrderingAndDuplicateValues() {
        val signal = CancellationSignal()
        val source = Document("ODS", sections = listOf(
            Section("Before", "sheet", listOf(cell(0, 0, "Another sheet"))),
            Section("Metadata"),
            Section("Selected", "sheet", listOf(
                cell(8, 4, "last"), cell(6, 3, "first\t\"line\"\r\n😀"),
                cell(6, 3, "duplicate"), cell(6, 2, "left")
            ))
        ))
        val workbook = SemanticSpreadsheet(source, signal)
        assertEquals(listOf(0, 2), workbook.info.sheets.map { it.index })
        assertEquals(9, workbook.geometry(2).sheet.usedRows)
        assertEquals("\t\n", workbook.sheetText(SheetCellRange(2, 99, 2, 99, 3), signal))
        val selection = SheetCellRange(2, 6, 2, 8, 4)
        val cancelled = CancellationSignal().apply { cancel() }
        try {
            workbook.sheetText(selection, cancelled)
            fail("Cancelled selection")
        } catch (_: OperationCanceledException) { }
        val expected = "left\t\"first\t\"\"line\"\"\r\n😀\"\t\n\t\t\n\t\tlast\n"
        assertEquals(expected, workbook.sheetText(selection, signal))
        assertEquals("Another sheet\n", workbook.sheetText(SheetCellRange(0, 0, 0), signal))
        assertEquals(expected, workbook.sheetText(selection, signal))
    }

    @Test fun copyLimitCountsUtf8QuotingAndRowSeparator() {
        val signal = CancellationSignal()
        val selection = SheetCellRange(0, 0, 0)
        val value = "😀".repeat((SheetCellRange.MAX_TEXT_BYTES - 8) / 4) + "a\"¢"
        val expected = "\"${value.replace("\"", "\"\"")}\"\n"
        assertEquals(SheetCellRange.MAX_TEXT_BYTES, expected.toByteArray(Charsets.UTF_8).size)
        assertEquals(expected, SemanticSpreadsheet(document(cell(0, 0, value)), signal).sheetText(selection, signal))
        try {
            SemanticSpreadsheet(document(cell(0, 0, value + "a")), signal).sheetText(selection, signal)
            fail("Selection exceeds the UTF-8 byte limit")
        } catch (failure: IllegalArgumentException) {
            assertEquals("Selection exceeds worksheet copy limit", failure.message)
        }
    }

    @Test fun displayPrefixAndLineBreaksRemainPixelEquivalent() {
        val signal = CancellationSignal()
        val prefix = "row\r\n" + "x".repeat(250)
        val viewport = SheetViewport(0, .125, .125, 4.0, 480, 112)
        val formatted = SemanticSpreadsheet(document(cell(0, 0, prefix + "😀suffix")), signal)
        val plain = SemanticSpreadsheet(document(cell(0, 0, prefix.replace('\r', ' ').replace('\n', ' '))), signal)
        val expected = plain.render(viewport, original, signal)
        val actual = formatted.render(viewport, original, signal)
        try { assertArrayEquals(pixels(expected), pixels(actual)) }
        finally { expected.recycle(); actual.recycle() }
    }

    @Test fun invalidCoordinatesAndCancellationCannotAllocateAWholeGrid() {
        val cancelled = CancellationSignal().apply { cancel() }
        try { SemanticSpreadsheet(document(cell(0, 0)), cancelled); fail("Cancelled construction") }
        catch (_: OperationCanceledException) { }
        for (invalid in listOf(cell(Int.MAX_VALUE, 0), cell(0, 16_384), cell(-1, 0))) {
            try { SemanticSpreadsheet(document(invalid), CancellationSignal()); fail("Invalid coordinates") }
            catch (_: IllegalArgumentException) { }
        }
        val tooMany = Document("ODS", sections = List(1024) { Section("Metadata") } + Section("Beyond contract", "sheet"))
        try { SemanticSpreadsheet(tooMany, CancellationSignal()); fail("Unrenderable sheet ID") }
        catch (_: IllegalArgumentException) { }
        val sheet = SemanticSpreadsheet(document(cell(0, 0)), CancellationSignal())
        try { sheet.render(SheetViewport(0, 0.0, 0.0, 1.0, 120, 28), original, cancelled); fail("Cancelled rendering") }
        catch (_: OperationCanceledException) { }
    }

    @Test fun truncatedSemanticGridCarriesTheExcerptWarningInEveryMetadataView() {
        val excerpt = "Document excerpt: remaining content omitted."
        for (format in listOf("XLS", "XLSX", "ODS")) for (existing in listOf(emptyList(), listOf(excerpt))) {
            val source = document(cell(0, 0), format = format).copy(truncated = true, warnings = existing)
            val signal = CancellationSignal()
            TextSession("Excerpt.$format", "application/octet-stream", source, signal).use { session ->
                assertEquals(1, session.info.warnings.count { it == excerpt })
                assertEquals(1, session.textInfo.warnings.count { it == excerpt })
                assertEquals(1, session.printInfo(signal).warnings.count { it == excerpt })
                assertEquals(1, requireNotNull(session.workbook(signal)).warnings.count { it == excerpt })
                assertTrue(session.text(signal).startsWith("[$excerpt]"))
            }
        }
        val complete = SemanticSpreadsheet(document(cell(0, 0)), CancellationSignal())
        assertFalse(complete.info.warnings.contains(excerpt))
    }

    @Test fun textSessionKeepsPrintAndExportsSeparateFromTheWorksheetViewport() {
        val source = document(cell(4, 3, "Cached formula result"), format = "XLS")
        val signal = CancellationSignal()
        TextSession("Legacy.xls", "application/vnd.ms-excel", source, signal).use { session ->
            assertTrue(session.info.supportsSheets)
            assertEquals(5, requireNotNull(session.workbook(signal)).sheets.single().usedRows)
            assertEquals(source.toPlainText(), session.text(signal))
            assertEquals(source.toJson(), session.json(signal))
            assertTrue(session.pageCount(signal) > 0)
            val grid = session.renderSheet(SheetViewport(0, 3 * 120.0, 4 * 28.0, 1.0, 120, 28), original, signal)
            val print = session.renderPrintPage(0, 320, signal)
            try { assertEquals(120, grid.width); assertEquals(28, grid.height); assertEquals(320, print.width); assertTrue(print.height > print.width) }
            finally { grid.recycle(); print.recycle() }
        }
    }
}
