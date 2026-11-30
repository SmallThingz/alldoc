package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import org.junit.Assert.*
import org.junit.Test

class ReaderTableChunkTest {
    @Test fun tablePaddingCoalescesWithinGlyphBudgetWithoutChangingCanonicalPlainOrCodeText() {
        val document = MarkdownDocument.parse("| H | V |\n|---|---|\n| " + "W".repeat(1000) +
            " | LONG_END |\n| a | SHORT_END |\n")
        val table = document.blocks.single { it.kind == MarkdownKind.TABLE }
        assertFalse(document.truncated)
        val padding = table.tableCells.zipWithNext().mapNotNull { (left, right) ->
            if (left.row == right.row && left.end < right.start) left.end until right.start else null
        }
        data class Part(val start: Int, val text: String)
        var cursor = 0
        val original = splitText(document.plainText, 8).map {
            Part(cursor, it).also { cursor += it.text.length }
        }
        fun onlyPadding(start: Int, length: Int) = padding.any { start >= it.first && start + length <= it.last + 1 }
        assertTrue(original.count { onlyPadding(it.start, it.text.length) } > 100)
        val chunks = readerTextChunks(document.plainText, document, 8)
        assertEquals(document.plainText, chunks.joinToString("") { it.text })
        assertTrue(chunks.all { it.text.length in 1..MAX_TEXT_CHUNK })
        assertTrue(chunks.size < original.size)
        assertTrue(chunks.count { onlyPadding(it.start, it.text.length) } <
            original.count { onlyPadding(it.start, it.text.length) })
        var expectedStart = 0
        for (chunk in chunks) {
            assertEquals(expectedStart, chunk.start)
            expectedStart += chunk.text.length
            assertEquals(table.tableCells, checkNotNull(chunk.block).tableCells)
        }
        for (chunk in chunks) {
            // Count authored source units plus one native placeholder per intersected padding run.
            val end = chunk.start + chunk.text.length
            val overlaps = padding.mapNotNull { gap ->
                val from = maxOf(chunk.start, gap.first)
                val until = minOf(end, gap.last + 1)
                if (from < until) from until until else null
            }
            val authored = chunk.text.length - overlaps.sumOf { it.last - it.first + 1 }
            assertTrue("Table glyphs and generated gutters must retain the target layout budget", authored + overlaps.size <= 8)
        }
        assertTrue(chunks.any { it.text.length > 8 })
        val plain = "first" + " ".repeat(300) + "last\n" + "z".repeat(40)
        assertEquals(splitText(plain, 8), readerTextChunks(plain, null, 8).map { it.text })
        val code = MarkdownDocument.parse("<pre><code>" + plain + "</code></pre>")
        assertEquals(MarkdownKind.CODE, code.blocks.single().kind)
        assertEquals(splitText(code.plainText, 8), readerTextChunks(code.plainText, code, 8).map { it.text })
    }
}
