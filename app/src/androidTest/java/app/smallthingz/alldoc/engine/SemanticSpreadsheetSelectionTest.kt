package app.smallthingz.alldoc.engine

import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.Section
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SemanticSpreadsheetSelectionTest {
    private fun cell(row: Int, column: Int, text: String) = Block("cell", text, row, column)
    private fun document(vararg cells: Block) = Document("ODS",
        sections = listOf(Section("Selected", "sheet", cells.toList())))

    @Test fun selectedSparseCellsCopyAsExactQuotedTsvRatherThanPlainExport() {
        val source = document(cell(0, 0, "Alpha"), cell(0, 2, "tab\tline\n\"quote\""), cell(1, 1, "Ω 日本 😀"))
        val signal = CancellationSignal()
        val range = SheetCellRange(0, 0, 0, 2, 2)
        val expected = "Alpha\t\t\"tab\tline\n\"\"quote\"\"\"\n\tΩ 日本 😀\t\n\t\t\n"
        val semantic = SemanticSpreadsheet(source, signal)
        assertEquals(expected, semantic.sheetText(range, signal))
        TextSession("Selected.ods", "application/vnd.oasis.opendocument.spreadsheet", source, signal).use {
            assertEquals(expected, it.sheetText(range, signal))
            assertNotEquals("Selection must not fall back to the document export", source.toPlainText(), it.sheetText(range, signal))
        }
    }

    @Test fun copyLimitsBoundsAndCancellationFailWithoutPartialText() {
        val exact = "x".repeat(SheetCellRange.MAX_TEXT_BYTES - 1)
        val signal = CancellationSignal()
        assertEquals(exact + "\n", SemanticSpreadsheet(document(cell(0, 0, exact)), signal)
            .sheetText(SheetCellRange(0, 0, 0), signal))
        assertThrows(IllegalArgumentException::class.java) {
            SemanticSpreadsheet(document(cell(0, 0, exact + "x")), signal)
                .sheetText(SheetCellRange(0, 0, 0), signal)
        }
        val sheet = SemanticSpreadsheet(document(cell(0, 0, "value")), signal)
        assertEquals("value" + "\t".repeat(16_383) + "\n",
            sheet.sheetText(SheetCellRange(0, 0, 0, 0, 16_383), signal))
        assertThrows(IllegalArgumentException::class.java) { sheet.sheetText(SheetCellRange(0, 0, 0, 1_048_575, 0), signal) }
        assertThrows(IllegalArgumentException::class.java) { sheet.sheetText(SheetCellRange(0, 0, 0, 0, 16_384), signal) }
        val cancelled = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) { sheet.sheetText(SheetCellRange(0, 0, 0), cancelled) }
    }
}
