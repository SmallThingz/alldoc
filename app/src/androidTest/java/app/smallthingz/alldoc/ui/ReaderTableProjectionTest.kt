package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.state.TextPosition
import org.junit.Assert.*
import org.junit.Test

/** Native StaticLayout/source-projection coverage; no retired Compose layout or copy owner. */
class ReaderTableProjectionTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()
    @Test fun nativeMixedWidthColumnsRemainSharedAcrossParserBatchesAndDensity() {
        val values = listOf("ASCII", "漢字", "😀", "e\u0301", "**bold Wide**", "*italic*",
            "<code>iii  </code>", "\u2069\u202eעברית", "\u2068אב")
        val document = MarkdownDocument.parse(buildString {
            append("| Left | Target |\n|---|---|\n")
            repeat(65) { row -> append("| ").append(if (row == 64) "**最後 WWWWWWWWWWWWWWWWWWWW**" else values[row % values.size]).append(" | Target |\n") }
        })
        val tables = document.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertFalse(document.truncated)
        assertEquals(2, tables.size)
        assertEquals(tables.first().horizontalGroupStart, tables.last().horizontalGroupStart)
        for (size in listOf(16f, 30f, 32f)) {
            deadline.check()
            val paint = paint(size)
            var expected: Float? = null
            val rows = mutableSetOf<Int>()
            for (block in tables) {
                val projected = NativeTableProjection.create(document, block, paint, 8192)
                val layout = projected.layout(paint)
                assertEquals(block.content.text, projected.projection.canonicalText)
                assertTrue(projected.width in 1..8192)
                for (cell in block.tableCells.filter { it.column == 1 }) {
                    val source = cell.start - block.start
                    assertEquals("Target", block.content.text.substring(source, cell.end - block.start))
                    val glyph = projected.projection.displayGlyph(source)
                    assertEquals(source, projected.projection.sourceBoundary(glyph))
                    val origin = layout.getPrimaryHorizontal(glyph)
                    assertTrue(origin.isFinite())
                    expected?.let { assertEquals("Parser batches share the measured column", it, origin, 1f) } ?: run { expected = origin }
                    rows += cell.row
                }
            }
            assertEquals((0..65).toSet(), rows)
        }
    }

    @Test fun nativeProjectionMapsStyledRtlControlsAndSourceCoordinates() {
        val document = MarkdownDocument.parse("| H | Value |\n|---|---|\n" +
            "| \u2069\u202eאב😀 | [TARGET_LINK](https://example.org) |\n" +
            "| \u2068אב | **TARGET_BOLD** |\n| <code> e\u0301 </code> | *TARGET_ITALIC* |\n| | TARGET_EMPTY |\n")
        val block = document.blocks.single { it.kind == MarkdownKind.TABLE }
        val paddingStart = block.tableCells[0].end
        val paddingEnd = block.tableCells[1].start
        assertTrue(paddingEnd - paddingStart > 2)
        val fragmentStart = paddingStart + 1
        var before: TextPosition? = null
        for (size in listOf(24f, 48f)) {
            deadline.check()
            val paint = paint(size)
            val full = NativeTableProjection.create(document, block, paint, 8192)
            val fragment = NativeTableProjection.create(document, block, paint, 8192, fragmentStart)
            val layout = full.layout(paint)
            val fragmented = fragment.layout(paint)
            assertEquals(document.plainText.substring(fragmentStart, block.start + block.content.text.length), fragment.projection.canonicalText)
            val canonical = nativeMarkdownText(block, block.content.text, Color.BLACK, size, Int.MAX_VALUE) { }
            val link = block.content.text.indexOf("TARGET_LINK")
            val bold = block.content.text.indexOf("TARGET_BOLD")
            val italic = block.content.text.indexOf("TARGET_ITALIC")
            assertEquals(1, canonical.getSpans(link, link + 11, ClickableSpan::class.java).size)
            assertTrue(canonical.getSpans(bold, bold + 11, StyleSpan::class.java).any { it.style and Typeface.BOLD != 0 })
            assertTrue(canonical.getSpans(italic, italic + 13, StyleSpan::class.java).any { it.style and Typeface.ITALIC != 0 })
            val targets = searchOffsets(block.content.text, "TARGET_")
            assertEquals(4, targets.size)
            for (source in targets) {
                val display = full.projection.displayGlyph(source)
                assertEquals(source, full.projection.sourceBoundary(display))
                val line = layout.getLineForOffset(display)
                val origin = layout.getPrimaryHorizontal(display)
                assertTrue(layout.getLineBottom(line) > layout.getLineTop(line))
                assertEquals(line, layout.getLineForVertical(layout.getLineTop(line)))
                assertTrue(full.projection.sourceBoundary(layout.getOffsetForHorizontal(line, origin)) in source..source + 1)
                val fragmentedOffset = fragment.projection.displayGlyph(block.start + source - fragmentStart)
                assertEquals("Fragment projection preserves target columns", origin, fragmented.getPrimaryHorizontal(fragmentedOffset), 1f)
            }
            for (cell in block.tableCells) for (absolute in cell.start until cell.end) {
                val local = absolute - block.start
                assertEquals("Authored controls and UTF-16 units remain canonical", local,
                    full.projection.sourceBoundary(full.projection.displayGlyph(local)))
            }
            val target = targets.first()
            val display = full.projection.displayGlyph(target)
            val x = layout.getPrimaryHorizontal(display)
            if (before == null) before = full.capture(layout, x, layout.getLineTop(layout.getLineForOffset(display)).toFloat(), TextPosition())
            else assertEquals("Enlarging text restores the same authored target", x, requireNotNull(full.restore(layout, before!!)).toFloat(), 1f)
            assertEquals(block.content.text, full.projection.canonicalText)
        }
    }

    // Request replacement/highlight stability moved to NativeMarkdownProjectionReplacementTest;
    // stale/foreign source ownership moved to NativeTextProjectionBindingTest and NativeTextProjectionSelectionTest.

    @Test fun widthLimitedPaddingFallbackKeepsNativeHeightAndCanonicalCopyBounded() {
        val document = MarkdownDocument.parse("| H | V |\n|---|---|\n| " + "W".repeat(6000) + " | LONG_END |\n| <code>a  b</code> | SHORT_END |\n")
        val cell = document.blocks.flatMap { it.tableCells }.single { it.column == 0 && document.plainText.substring(it.start, it.end) == "a  b" }
        val chunk = readerTextChunks(document.plainText, document, 8).single { cell.start in it.start until it.start + it.text.length }
        assertTrue(chunk.text.length > 4096 && chunk.text.length <= MAX_TEXT_CHUNK)
        val block = requireNotNull(chunk.block)
        val paint = paint(16f * 17.3f)
        // Native columns wrap into their finite allocation; generated source padding stays one gap.
        val projected = NativeTableProjection.create(document, block, paint, 8192, chunk.start, chunk.start + chunk.text.length)
        val layout = projected.layout(paint)
        assertEquals(chunk.text, projected.projection.canonicalText)
        assertTrue("Generated padding must not become thousands of native lines", layout.lineCount in 1..8 && layout.height in 1..4096)
        assertTrue(projected.projection.gaps.isNotEmpty())
        assertTrue(projected.width <= 8192)
        assertThrows("An unrepresentable native glyph must fail explicitly instead of silently overflowing",
            IllegalArgumentException::class.java) {
            NativeTableProjection.create(document, block, paint, 32, chunk.start, chunk.start + chunk.text.length)
        }
        assertEquals(chunk.text, nativeSelectionCopy(document.plainText, chunk.start, chunk.start + chunk.text.length, Int.MAX_VALUE))
        assertEquals(chunk.text.take(100), nativeSelectionCopy(document.plainText, chunk.start, chunk.start + 100, Int.MAX_VALUE))
        val preparedSelection = NativeSelectionText(document.plainText)
        launchReaderTestActivity().use { scenario ->
            deadline.check()
            scenario.onActivity { activity ->
                val selection = NativeTextSelection(RecyclerView(activity))
                val row = TextView(activity).apply { text = projected.display }
                try {
                    selection.updateSource(1, document.plainText)
                    assertTrue(selection.installPreparedText(1, preparedSelection))
                    selection.bindRow(row, chunk.start, chunk.text.length, projected.projection)
                    assertTrue(row.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
                    val displayEnd = projected.projection.displayText.length
                    assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, displayEnd)
                    }))
                    assertTrue(row.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY })
                    selection.updateSource(2, "replacement")
                    assertTrue("Retired source must lose its selection actions", row.createAccessibilityNodeInfo().actionList.none { it.label == "Start selection here" })
                    assertThrows(IllegalArgumentException::class.java) { selection.bindRow(row, chunk.start, chunk.text.length, projected.projection) }
                } finally { selection.close() }
            }
        }
    }

    private fun paint(size: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE }
}
