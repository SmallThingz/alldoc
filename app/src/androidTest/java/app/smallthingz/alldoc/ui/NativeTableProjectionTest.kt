package app.smallthingz.alldoc.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.state.TextPosition
import org.junit.Assert.*
import org.junit.Test

class NativeTableProjectionTest {
    @Test fun mixedWidthColumnsStayAlignedAcrossParserBatchesAndTextSizes() {
        val values = listOf("ASCII", "漢字", "😀", "e\u0301", "עברית", "WWW")
        val document = MarkdownDocument.parse(buildString {
            append("| Left | Target |\n|---|---|\n")
            repeat(65) { row ->
                val value = if (row == 64) "Extremely wide late entry WWWWWWWWWWW" else values[row % values.size]
                append("| ").append(value).append(" | Target |\n")
            }
        })
        val tables = document.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertEquals(2, tables.size)
        assertEquals(tables.first().horizontalGroupStart, tables.last().horizontalGroupStart)
        for (size in listOf(16f, 24f, 32f)) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE }
            var expected: Float? = null
            val rows = mutableSetOf<Int>()
            for (block in tables) {
                val projected = NativeTableProjection.create(document, block, paint, 8192)
                val layout = projected.layout(paint)
                for (cell in block.tableCells.filter { it.column == 1 }) {
                    val local = cell.start - block.start
                    assertEquals("Target", block.content.text.substring(local, cell.end - block.start))
                    val glyph = projected.projection.displayGlyph(local)
                    val actual = layout.getPrimaryHorizontal(glyph)
                    if (expected == null) expected = actual else assertEquals(expected!!, actual, 1f)
                    rows.add(cell.row)
                    assertEquals(local, projected.projection.sourceBoundary(glyph))
                }
            }
            assertEquals((0..65).toSet(), rows)
        }
    }

    @Test fun sourceAnchorsSurviveCaptureAndRestoreAcrossTextSizes() {
        val document = MarkdownDocument.parse("| Name | Value |\n|---|---|\n| Alpha | TARGET_NEEDLE |\n")
        val block = document.blocks.single { it.kind == MarkdownKind.TABLE }
        val sourceOffset = block.content.text.indexOf("TARGET_NEEDLE")
        assertTrue(sourceOffset >= 0)
        var position: TextPosition? = null
        for (size in listOf(16f, 32f, 16f)) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE }
            val projected = NativeTableProjection.create(document, block, paint, 8192)
            val layout = projected.layout(paint)
            val glyph = projected.projection.displayGlyph(sourceOffset)
            val line = layout.getLineForOffset(glyph)
            val x = layout.getPrimaryHorizontal(glyph)
            if (position == null) {
                position = projected.capture(layout, x, layout.getLineTop(line).toFloat(), TextPosition())
                assertEquals(block.start + sourceOffset, position.horizontalOffset)
            } else {
                assertEquals(x, requireNotNull(projected.restore(layout, position)).toFloat(), 1f)
            }
        }
    }

    @Test fun rightToLeftSourceGlyphRemainsAnchoredWhenTableWidthChanges() {
        val document = MarkdownDocument.parse("| Name | Value |\n|---|---|\n| " +
            "W".repeat(200) + " | אבגדה |\n")
        val block = document.blocks.single { it.kind == MarkdownKind.TABLE }
        val source = block.content.text.indexOf("אבגדה") + 2
        assertTrue(source >= 2)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; typeface = Typeface.MONOSPACE }
        val saved = TextPosition(horizontalOffset = block.start + source)
        val widths = mutableSetOf<Int>()
        for (limit in listOf(600, 8192)) {
            val table = NativeTableProjection.create(document, block, paint, limit)
            val layout = table.layout(paint)
            val glyph = table.projection.displayGlyph(source)
            val line = layout.getLineForOffset(glyph)
            assertTrue("The witness must use a right-to-left native glyph", layout.isRtlCharAt(glyph))
            assertTrue(line in 0 until layout.lineCount)
            val scroll = requireNotNull(table.restore(layout, saved))
            assertEquals("The same source glyph stays at the viewport origin", 0f,
                layout.getPrimaryHorizontal(glyph) - scroll, 1f)
            widths.add(table.width)
        }
        assertEquals("The fixture must exercise two table widths", 2, widths.size)
    }
}
