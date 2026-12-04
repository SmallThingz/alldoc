package app.smallthingz.alldoc.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.style.ReplacementSpan
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.roundToInt

class NativeTableProjectionTest {
    // Separate list views for document measurement and fragment projection keep the counters
    // on actual reads. Cell StaticLayout and final fragment layout run with counting disabled.
    private class Work(size: Float) : TextPaint(Paint.ANTI_ALIAS_FLAG) {
        var phases = 0
        var blocks = 0
        var cells = 0
        val advances = mutableListOf<String>()
        private var inColumns = false

        init {
            textSize = size
            typeface = Typeface.MONOSPACE
        }

        fun document(parsed: MarkdownDocument): MarkdownDocument {
            val measured = parsed.blocks.map { block ->
                block.copy(tableCells = TableReadList(block.tableCells) { cells++ })
            }
            return parsed.copy(blocks = TableReadList(measured) { index ->
                if (index == 0) phases++
                blocks++
                inColumns = true
            })
        }

        fun fragment(block: MarkdownBlock) = block.copy(tableCells = TableReadList(block.tableCells) { inColumns = false })

        override fun measureText(text: String): Float {
            if (inColumns) advances.add(text)
            return super.measureText(text)
        }
    }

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
        val widths = mutableSetOf<Int>()
        for (size in listOf(16f, 24f, 32f)) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE }
            val columns = NativeTableProjection.measureColumns(document, tables.first().horizontalGroupStart, paint, 8192)
            widths.add(columns.totalWidth)
            var expected: Float? = null
            val rows = mutableSetOf<Int>()
            for (block in tables) {
                val independent = NativeTableProjection.create(document, block, paint, 8192)
                val projected = NativeTableProjection.project(document, block, paint, columns, block.start,
                    block.start + block.content.text.length)
                compareFragments(independent, projected, paint)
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
        assertEquals(3, widths.size)
    }

    private val late = "Extremely wide late entry WWWWWWWWWWW"

    private fun parsedTables(): MarkdownDocument {
        val values = listOf("ASCII", "漢字", "😀", "e\u0301", "עברית", "WWW", "", "a<br><br>b", "\u2067אב\u2069")
        return MarkdownDocument.parse(buildString {
            append("Before\n\n<table><tr><th>Left</th><th>Target</th></tr>")
            repeat(65) { row ->
                val value = if (row == 64) late else values[row % values.size]
                append("<tr><td>$value</td><td>Target</td>")
                if (row == 64) append("<td>Late column</td>")
                append("</tr>")
            }
            append("</table>\n\nBetween\n\n<table><tr><td>")
            append("W".repeat(145)).append("</td></tr></table>")
        })
    }

    @Test fun oneScanMeasuresEveryLogicalLineIncludingTheLateAdditionalColumn() {
        val parsed = parsedTables()
        val tables = parsed.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertEquals(3, tables.size)
        val (a, b, other) = tables
        val group = a.horizontalGroupStart
        assertEquals(group, b.horizontalGroupStart)
        assertNotEquals(group, other.horizontalGroupStart)
        assertTrue(a.tableCells.none { it.column == 2 } && b.tableCells.any { it.column == 2 })
        val cells = a.tableCells + b.tableCells
        val values = cells.map { parsed.plainText.substring(it.start, it.end) }
        assertTrue("" in values && "a\n\nb" in values && late in values)
        val lines = cells.size + values.sumOf { value -> value.count { it == '\n' } }
        assertEquals(5, parsed.blocks.size)
        assertEquals(133, cells.size)
        assertEquals(147, lines)
        val advances = values.flatMap { it.split('\n') } + listOf("  ", "M")
        val size = 24f
        val sizing = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; typeface = Typeface.MONOSPACE }
        val bounded = (44 * sizing.measureText("M")).roundToInt()
        for (limit in listOf(bounded, 8192)) {
            val old = Work(size)
            val fresh = Work(size)
            val independentDoc = old.document(parsed)
            val sharedDoc = fresh.document(parsed)
            val columns = NativeTableProjection.measureColumns(sharedDoc, group, fresh, limit)
            assertEquals(3, columns.widths.size)
            if (limit == 8192) {
                val reference = TextPaint(fresh)
                assertEquals(ceil(reference.measureText(late)).toInt(), columns.widths.first())
            } else assertEquals(limit, columns.totalWidth)

            val rows = mutableSetOf<Int>()
            for (block in listOf(b, a)) {
                val independent = NativeTableProjection.create(independentDoc, old.fragment(block), old, limit)
                val shared = NativeTableProjection.project(sharedDoc, fresh.fragment(block), fresh, columns,
                    block.start, block.start + block.content.text.length)
                compareFragments(independent, shared, fresh)
                val layout = shared.layout(fresh)
                if (limit == bounded && block == b) {
                    val cell = block.tableCells.single { it.row == 65 && it.column == 0 }
                    val start = shared.projection.displayGlyph(cell.start - block.start)
                    val end = shared.projection.displayGlyph(cell.end - 1 - block.start)
                    assertTrue(layout.getLineForOffset(end) > layout.getLineForOffset(start))
                }
                for (cell in block.tableCells.filter { it.column == 1 }) {
                    val local = cell.start - block.start
                    assertEquals("Target", block.content.text.substring(local, cell.end - block.start))
                    val glyph = shared.projection.displayGlyph(local)
                    if (limit == 8192) assertEquals(columns.left(1).toFloat(), layout.getPrimaryHorizontal(glyph), 1f)
                    assertEquals(local, shared.projection.sourceBoundary(glyph))
                    rows.add(cell.row)
                }
            }
            assertEquals((0..65).toSet(), rows)
            assertEquals(2, old.phases)
            assertEquals(2 * parsed.blocks.size, old.blocks)
            assertEquals(2 * cells.size, old.cells)
            assertEquals(2 * lines + 4, old.advances.size)
            assertEquals(advances + advances, old.advances)
            assertEquals(1, fresh.phases)
            assertEquals(parsed.blocks.size, fresh.blocks)
            assertEquals(cells.size, fresh.cells)
            assertEquals(lines + 2, fresh.advances.size)
            assertEquals(advances, fresh.advances)
        }
    }

    private fun compareFragments(reference: NativeTableProjection, actual: NativeTableProjection, paint: TextPaint) {
        val left = reference.projection
        val right = actual.projection
        assertNotSame(left, right)
        assertNotSame(reference.display, actual.display)
        assertEquals(left.canonicalStart, right.canonicalStart)
        assertEquals(left.canonicalText, right.canonicalText)
        assertEquals(reference.display.toString(), actual.display.toString())
        assertEquals(left.gaps, right.gaps)
        assertEquals(reference.width, actual.width)
        for (i in 0..left.displayText.length) assertEquals(left.sourceBoundary(i), right.sourceBoundary(i))
        val referenceLayout = reference.layout(paint)
        val actualLayout = actual.layout(paint)
        assertEquals(referenceLayout.lineCount, actualLayout.lineCount)
        for (i in 0..left.canonicalText.length) {
            val glyph = left.displayGlyph(i)
            assertEquals(glyph, right.displayGlyph(i))
            assertEquals(i, right.sourceBoundary(glyph))
            if (i < right.canonicalText.length) assertEquals(right.canonicalText[i], right.displayText[glyph])
            assertEquals(referenceLayout.getLineForOffset(glyph), actualLayout.getLineForOffset(glyph))
        }
        val source = right.canonicalText.indexOfFirst { it.isLetter() }
        assertTrue(source >= 0)
        val saved = TextPosition(horizontalOffset = right.canonicalStart + source, horizontalFraction = .375f)
        assertEquals(requireNotNull(reference.restore(referenceLayout, saved)), requireNotNull(actual.restore(actualLayout, saved)))
        fun spans(table: NativeTableProjection) = with(table.display) {
            getSpans(0, length, ReplacementSpan::class.java).map {
                val start = getSpanStart(it)
                val end = getSpanEnd(it)
                Triple(start, end, it.getSize(paint, this, start, end, null))
            }
        }
        val sizes = spans(reference)
        assertTrue(sizes.isNotEmpty())
        assertEquals(sizes, spans(actual))
    }

    @Test fun clippedFragmentAndRtlFractionUseTheirOwnNativeLayout() {
        val doc = parsedTables()
        val block = doc.blocks.first { it.kind == MarkdownKind.TABLE }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; typeface = Typeface.MONOSPACE }
        val word = block.content.text.indexOf("עברית")
        assertTrue(word > 0)
        val start = block.start + word + 1
        val end = block.tableCells.first { it.start > start && it.column == 1 }.end - 1
        val position = TextPosition(horizontalOffset = start + 1, horizontalFraction = .375f)
        for (limit in listOf(480, 8192)) {
            val columns = NativeTableProjection.measureColumns(doc, block.horizontalGroupStart, paint, limit)
            val clipped = NativeTableProjection.project(doc, block, paint, columns, start, end)
            val independent = NativeTableProjection.create(doc, block, paint, limit, start, end)
            compareFragments(independent, clipped, paint)
            assertEquals(doc.plainText.substring(start, end), clipped.projection.canonicalText)
            val layout = clipped.layout(paint)
            val glyph = clipped.projection.displayGlyph(1)
            assertTrue(layout.isRtlCharAt(glyph))
            val x = layout.getPrimaryHorizontal(glyph)
            val next = layout.getPrimaryHorizontal(clipped.projection.displayGlyph(2))
            val expected = (minOf(x, next) + position.horizontalFraction * kotlin.math.abs(next - x)).roundToInt()
            assertEquals(expected, requireNotNull(clipped.restore(layout, position)))
            assertEquals(independent.restore(independent.layout(paint), position), clipped.restore(layout, position))
        }
    }

    @Test fun reusedProjectionChecksCancellationAtEntryAndRejectsInvalidGroupCells() {
        val doc = parsedTables()
        val tables = doc.blocks.filter { it.kind == MarkdownKind.TABLE }
        val (a, b) = tables
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f }
        val job = Job()
        val check = { job.ensureActive() }
        val columns = NativeTableProjection.measureColumns(doc, a.horizontalGroupStart, paint, 8192, check)
        val current = NativeTableProjection.project(doc, b, paint, columns, b.start, b.start + b.content.text.length, check)
        assertTrue(current.layout(paint).lineCount > 0)
        job.cancel()
        val unread = a.copy(tableCells = TableReadList(a.tableCells) { fail("Cancelled sibling started reading cells") })
        assertThrows(CancellationException::class.java) {
            NativeTableProjection.project(doc, unread, paint, columns, a.start, a.start + a.content.text.length, check)
        }

        val invalid = b.copy(tableCells = b.tableCells + b.tableCells.last().copy(end = doc.plainText.length + 1))
        val broken = doc.copy(blocks = doc.blocks.map { if (it === b) invalid else it })
        assertThrows(IllegalArgumentException::class.java) {
            NativeTableProjection.create(broken, a, paint, 8192)
        }
    }

    @Test fun cancellationStopsInsideMeasurementAndProjectionCellTraversal() {
        val doc = parsedTables()
        val a = doc.blocks.first { it.kind == MarkdownKind.TABLE }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f }
        fun interrupt(job: Job) = a.copy(tableCells = TableReadList(a.tableCells) { index ->
            if (index == 1) job.cancel()
            assertTrue("Traversal passed the cancelled cell", index <= 1)
        })

        val measuring = Job()
        val interrupted = interrupt(measuring)
        val input = doc.copy(blocks = doc.blocks.map { if (it === a) interrupted else it })
        assertThrows(CancellationException::class.java) {
            NativeTableProjection.measureColumns(input, a.horizontalGroupStart, paint, 8192) { measuring.ensureActive() }
        }
        val columns = NativeTableProjection.measureColumns(doc, a.horizontalGroupStart, paint, 8192)
        val projecting = Job()
        assertThrows(CancellationException::class.java) {
            NativeTableProjection.project(doc, interrupt(projecting), paint, columns, a.start,
                a.start + a.content.text.length) { projecting.ensureActive() }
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

internal class TableReadList<T>(private val source: List<T>, private val read: (Int) -> Unit) : AbstractList<T>() {
    override val size get() = source.size
    override fun get(index: Int): T {
        read(index)
        return source[index]
    }
}
