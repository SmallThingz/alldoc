package app.smallthingz.alldoc.core

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** Core mapping/metadata contracts. Width oracles below are not native font or pixel tests. */
class MarkdownTableLayoutTest {
    @Test fun parserCellRangesStayAbsoluteAcrossRowAndTextBatchBoundaries() {
        for (valueSize in listOf(4, 205)) {
            val rows = listOf(listOf("Identifier", "Amount")) + (1..65).map {
                listOf(it.toString(), "value_" + it + "x".repeat(valueSize))
            }
            val document = MarkdownDocument.parse("Prelude 😀\n\n| Identifier | Amount |\n|---|---|\n" +
                rows.drop(1).joinToString("\n") { "| " + it[0] + " | **" + it[1] + "** |" })
            val tables = document.blocks.filter { it.kind == MarkdownKind.TABLE }
            assertFalse(document.truncated)
            assertTrue(tables.size > 1)
            if (valueSize == 4) assertEquals(64, tables.first().rows.size)
            else assertTrue("The 8192-unit budget must flush before the row cap", tables.first().rows.size < 64)
            assertEquals(setOf(tables.first().start), tables.map { it.horizontalGroupStart }.toSet())
            assertTrue(tables.first().start > "Prelude 😀".length)
            val cells = tables.flatMap { it.tableCells }
            assertEquals(rows.size * 2, cells.size)
            assertEquals((0 until rows.size).flatMap { row -> listOf(row to 0, row to 1) },
                cells.map { it.row to it.column })
            for (block in tables) {
                assertTrue(block.content.text.length <= MarkdownDocument.MAX_BLOCK_TEXT)
                assertEquals(block.rows.size * 2, block.tableCells.size)
                for (cell in block.tableCells) {
                    assertTrue(cell.start >= block.start)
                    assertTrue(cell.end <= block.start + block.content.text.length)
                    assertEquals(rows[cell.row][cell.column], document.plainText.substring(cell.start, cell.end))
                    assertEquals(cell.row == 0, cell.header)
                    if (cell.row > 0 && cell.column == 1) {
                        assertTrue(block.content.spans.any { span ->
                            span.bold && block.start + span.start == cell.start && block.start + span.end == cell.end
                        })
                    }
                }
            }
        }
    }

    @Test fun exactMaximumTableRowKeepsCanonicalRangeAndNextRowMetadata() {
        val maximum = "x".repeat(MarkdownDocument.MAX_BLOCK_TEXT - 2) + "😀"
        assertEquals(MarkdownDocument.MAX_BLOCK_TEXT, maximum.length)
        val document = MarkdownDocument.parse("Before\n\n| H |\n|---|\n| " + maximum + " |\n| tail |")
        val tables = document.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertFalse(document.truncated)
        assertEquals(3, tables.size)
        assertEquals(listOf("H", maximum, "tail"), tables.map { it.content.text })
        val cells = tables.map { it.tableCells.single() }
        assertEquals(listOf(0, 1, 2), cells.map { it.row })
        assertEquals(listOf(true, false, false), cells.map { it.header })
        assertEquals(maximum, document.plainText.substring(cells[1].start, cells[1].end))
        assertEquals(MarkdownDocument.MAX_BLOCK_TEXT, cells[1].end - cells[1].start)
        assertFalse(document.plainText[cells[1].end - 1].isHighSurrogate())
        assertEquals(cells[1].end + 2, cells[2].start)
        assertEquals("tail", document.plainText.substring(cells[2].start, cells[2].end))
    }

    @Test fun parserRetainsEmptyHeaderMiddleAndFinalCellCoordinates() {
        val expected = listOf(listOf("", "Middle", ""), listOf("first", "", "last"), listOf("", "", ""))
        val document = MarkdownDocument.parse("Before\n\n<table><thead><tr><th></th><th>Middle</th><th></th></tr></thead>" +
            "<tbody><tr><td>first</td><td></td><td>last</td></tr><tr><td></td><td></td><td></td></tr></tbody></table>")
        val table = document.blocks.single { it.kind == MarkdownKind.TABLE }
        assertFalse(document.truncated)
        assertEquals(expected, table.rows.map { row -> row.map { it.text } })
        assertEquals(9, table.tableCells.size)
        assertEquals(expected.flatten(), table.tableCells.map { document.plainText.substring(it.start, it.end) })
        assertEquals(6, table.tableCells.count { it.start == it.end })
        assertEquals(listOf(0, 0, 0, 1, 1, 1, 2, 2, 2), table.tableCells.map { it.row })
        assertEquals(listOf(0, 1, 2, 0, 1, 2, 0, 1, 2), table.tableCells.map { it.column })
        assertTrue(table.tableCells.take(3).all { it.header })
        assertTrue(table.tableCells.drop(3).none { it.header })
        assertEquals(table.start, table.tableCells.first().start)
        assertEquals(table.start + table.content.text.length, table.tableCells.last().end)
        assertTrue(table.tableCells.zipWithNext().all { (left, right) -> left.end <= right.start })
        val columns = MarkdownTableColumns.allocate(floatArrayOf(10f, 12f, 8f), 50, 3, 1)
        val wrapped = ArrayList<Pair<Int, Int>>()
        val projection = projectMarkdownTable(table.start, table.content.text, table.tableCells, columns) { from, until, width ->
            assertTrue("Empty cells must not reach native measurement", from < until)
            wrapped += from to until
            val text = document.plainText.substring(from, until)
            val measured = when (text) { "Middle" -> 5f; "first" -> 3f; "last" -> 4f; else -> error("Unexpected cell") }
            assertTrue(measured <= width)
            listOf(MarkdownTableLine(from, until, measured))
        }
        assertEquals(table.tableCells.filter { it.start < it.end }.map { it.start to it.end }, wrapped)
        assertProjection(table.content.text, projection)
        // Leading empty header, empty middle/final cells and the wholly empty row keep fixed targets.
        assertEquals(listOf(10f, 3f, 7f, 3f, 7f, 3f, 12f, 3f, 10f, 3f, 12f, 3f), projection.gaps.map { it.width })
        assertEquals(listOf(0, 13, 28), (0..2).map(columns::left))

        // Raw HTML may start with data cells and put individual headers in later rows.
        fun authoredTable(headers: Boolean) = "<table><tbody>" + (0..64).joinToString("") { row ->
            "<tr>" + (0 until if (row == 0 || row == 64) 32 else 2).joinToString("") { column ->
                val tag = if (headers && (row == 1 && column == 0 || row == 64 && column == 31)) "th" else "td"
                "<$tag>r${row}c${column}</$tag>"
            } + "</tr>"
        } + "</tbody></table>"
        val authored = MarkdownDocument.parse(authoredTable(true))
        val plain = MarkdownDocument.parse(authoredTable(false))
        val batches = authored.blocks.filter { it.kind == MarkdownKind.TABLE }
        val authoredCells = batches.flatMap { it.tableCells }
        assertFalse(authored.truncated)
        assertFalse(plain.truncated)
        assertEquals(2, batches.size)
        assertEquals(listOf(64, 1), batches.map { it.rows.size })
        assertEquals(listOf(0, 1), batches.map { it.level })
        assertEquals(190, authoredCells.size)
        assertEquals(authored.plainText, plain.plainText)
        assertEquals(plain.blocks.flatMap { it.tableCells }.map { it.copy(header = false) },
            authoredCells.map { it.copy(header = false) })
        for (cell in authoredCells) {
            assertEquals(cell.row == 1 && cell.column == 0 || cell.row == 64 && cell.column == 31, cell.header)
            assertEquals("r${cell.row}c${cell.column}", authored.plainText.substring(cell.start, cell.end))
        }
    }

    @Test fun projectionPreservesEveryCanonicalUtf16UnitIncludingAuthoredControls() {
        val first = "\u2068A😀\u2069\ufffc\u200e\u200f"
        val second = "ב\u0301"
        val canonical = first + "  " + second + "\n"
        val start = 73
        val cells = listOf(
            MarkdownTableCell(0, 0, start, start + first.length, true),
            MarkdownTableCell(0, 1, start + first.length + 2, start + first.length + 2 + second.length, true),
        )
        val columns = MarkdownTableColumns.allocate(floatArrayOf(9f, 6f), 50, 4, 1)
        val projection = projectMarkdownTable(start, canonical, cells, columns) { from, until, _ ->
            listOf(MarkdownTableLine(from, until, if (from == start) 7f else 3f))
        }
        assertEquals(start, projection.canonicalStart)
        assertProjection(canonical, projection)
        assertEquals(listOf(2f, 4f), projection.gaps.map { it.width })
        assertEquals("  ", projection.gaps.last().let { projection.displayText.substring(it.start, it.end) })
        for (offset in canonical.indices) {
            val glyph = projection.displayGlyph(offset)
            assertEquals("Authored controls are source units too", offset + 1, projection.sourceBoundary(glyph + 1))
        }
        assertTrue(projection.displayText.length > canonical.length)
        assertEquals(0, projection.sourceBoundary(-1))
        assertEquals(canonical.length, projection.sourceBoundary(Int.MAX_VALUE))
        assertEquals(projection.displayText.length, projection.displayGlyph(canonical.length))
        val range = projection.displayRange(0, first.length)
        assertEquals(projection.displayGlyph(0), range.first)
        assertEquals(projection.displayGlyph(first.lastIndex), range.last)
        assertTrue(projection.displayRange(first.length, first.length).isEmpty())
    }

    @Test fun authoredUnmatchedIsolatesStayInsideCellWrapperAndKeepCanonicalUnits() {
        val columns = MarkdownTableColumns.allocate(floatArrayOf(20f), 20, 0, 1)
        for (canonical in listOf("\u2069\u202eעברית", "\u2068עברית", "\u2067\u2066עברית", "\u2069\u2069😀")) {
            val isolated = isolateMarkdownCell(41, canonical)
            val projected = projectMarkdownTable(41, canonical,
                listOf(MarkdownTableCell(0, 0, 41, 41 + canonical.length, false)), columns) { from, until, _ ->
                listOf(MarkdownTableLine(from, until, 9f))
            }
            for (projection in listOf(isolated, projected)) {
                assertEquals(41, projection.canonicalStart)
                assertProjection(canonical, projection)
                assertEquals(MarkdownTextProjection.FSI, projection.displayText.first())
                assertEquals(0, projection.sourceBoundary(1))
                assertEquals(MarkdownTextProjection.PDI, projection.displayText.last())
                assertEquals(canonical.length, projection.sourceBoundary(projection.displayText.lastIndex))
                var depth = 0
                for (index in projection.displayText.indices) {
                    when (projection.displayText[index]) {
                        '\u2066', '\u2067', MarkdownTextProjection.FSI -> depth++
                        MarkdownTextProjection.PDI -> depth--
                    }
                    if (index == projection.displayText.lastIndex) assertEquals(0, depth)
                    else assertTrue("Authored isolates must not escape the outer wrapper", depth >= 1)
                }
            }
        }
    }

    @Test fun authoredNewlineResetsIsolateContainmentWithoutLosingSourceUnits() {
        val canonical = "\u2068אב\n\u2069\u202eגד😀"
        val projection = isolateMarkdownCell(9, canonical)
        assertProjection(canonical, projection)
        assertEquals(1, projection.displayText.count { it == '\n' })
        val newline = projection.displayText.indexOf('\n')
        assertEquals(canonical.indexOf('\n'), projection.sourceBoundary(newline))
        assertEquals(canonical.indexOf('\n') + 1, projection.sourceBoundary(newline + 1))
        var depth = 0
        for (index in projection.displayText.indices) {
            when (projection.displayText[index]) {
                '\u2066', '\u2067', MarkdownTextProjection.FSI -> depth++
                MarkdownTextProjection.PDI -> depth--
                '\n' -> assertEquals("Each authored paragraph must finish its isolate scope", 0, depth)
            }
            assertTrue(depth >= 0)
            if (depth == 0 && index != projection.displayText.lastIndex && index != newline)
                assertEquals("Only the delimiter may separate wrapper scopes", newline - 1, index)
        }
        assertEquals(0, depth)
        assertEquals(MarkdownTextProjection.FSI, projection.displayText[newline + 1])
    }

    @Test fun wrappedCellContinuationsKeepFollowingColumnAndCanonicalOrder() {
        val columns = MarkdownTableColumns.allocate(floatArrayOf(4f, 2f), 12, 3, 1)
        val cells = listOf(MarkdownTableCell(0, 0, 40, 44, false), MarkdownTableCell(0, 1, 46, 47, false))
        val requested = ArrayList<Triple<Int, Int, Int>>()
        val projection = projectMarkdownTable(40, "abcd  Z", cells, columns) { from, until, width ->
            requested += Triple(from, until, width)
            if (from == 40) listOf(MarkdownTableLine(40, 42, 3f), MarkdownTableLine(42, 44, 2f))
            else listOf(MarkdownTableLine(from, until, 1f))
        }
        assertEquals(listOf(Triple(40, 44, 4), Triple(46, 47, 2)), requested)
        assertProjection("abcd  Z", projection)
        assertEquals(1, projection.displayText.count { it == '\n' })
        assertEquals(listOf(2f, 3f), projection.gaps.map { it.width })
        assertEquals("  ", projection.gaps.last().let { projection.displayText.substring(it.start, it.end) })
        assertTrue(projection.displayGlyph(4) > projection.displayGlyph(3))
        assertTrue(projection.displayGlyph(6) > projection.gaps.last().end)
    }

    @Test fun fragmentsStartingInsidePaddingOrCellsKeepTheirAbsoluteColumnOrigin() {
        val columns = MarkdownTableColumns.allocate(floatArrayOf(10f, 5f), 30, 3, 1)
        val cells = listOf(MarkdownTableCell(0, 0, 100, 101, false), MarkdownTableCell(0, 1, 105, 107, false))
        val padding = projectMarkdownTable(102, "   BC", cells, columns) { from, until, _ ->
            assertEquals(105, from); assertEquals(107, until)
            listOf(MarkdownTableLine(from, until, 2f))
        }
        assertProjection("   BC", padding)
        assertEquals(listOf(10.75f, 2.25f), padding.gaps.map { it.width })
        assertEquals(MarkdownTextProjection.POSITION, padding.displayText[padding.gaps.first().start])
        assertEquals("   ", padding.gaps.last().let { padding.displayText.substring(it.start, it.end) })
        assertEquals(0, padding.sourceBoundary(padding.gaps.first().end))
        val middle = projectMarkdownTable(106, "C", cells, columns) { from, until, width ->
            assertEquals(106, from); assertEquals(107, until); assertEquals(5, width)
            listOf(MarkdownTableLine(from, until, 1f))
        }
        assertProjection("C", middle)
        assertEquals(listOf(13f), middle.gaps.map { it.width })
        assertEquals(0, middle.sourceBoundary(middle.gaps.single().end))
    }

    @Test fun authoredNewlineIsConsumedOnceAndDoesNotBecomeGeneratedContent() {
        val cells = listOf(MarkdownTableCell(0, 0, 0, 3, false), MarkdownTableCell(0, 1, 5, 6, false))
        val columns = MarkdownTableColumns.allocate(floatArrayOf(4f, 2f), 12, 3, 1)
        val projection = projectMarkdownTable(0, "a\nb  Z", cells, columns) { from, until, _ ->
            if (from == 0) listOf(MarkdownTableLine(0, 2, 1f), MarkdownTableLine(2, 3, 1f))
            else listOf(MarkdownTableLine(from, until, 1f))
        }
        assertProjection("a\nb  Z", projection)
        assertEquals(1, projection.displayText.count { it == '\n' })
        val newline = projection.displayGlyph(1)
        assertEquals('\n', projection.displayText[newline])
        assertEquals(1, projection.sourceBoundary(newline))
        assertEquals(2, projection.sourceBoundary(newline + 1))
        assertEquals(listOf(3f, 3f), projection.gaps.map { it.width })
    }

    @Test fun surrogateSplittingInsertionsAndInvalidNativeWrapsAreRejected() {
        expectInvalid {
            MarkdownTextProjection(0, "😀", "\ud83d\u2068\ude00", intArrayOf(0, 1, 1, 2))
        }
        expectInvalid { MarkdownTextProjection(0, "ab", "ab", intArrayOf(0, 2, 2)) }
        expectInvalid { MarkdownTextProjection(0, "a", "xa", intArrayOf(0, 0, 1)) }
        val columns = MarkdownTableColumns.allocate(floatArrayOf(3f), 3, 0, 1)
        val cells = listOf(MarkdownTableCell(0, 0, 0, 2, false))
        expectInvalid {
            projectMarkdownTable(0, "😀", cells, columns) { _, _, _ ->
                listOf(MarkdownTableLine(0, 1, 1f), MarkdownTableLine(1, 2, 1f))
            }
        }
        expectInvalid {
            projectMarkdownTable(0, "ab", cells, columns) { _, _, _ -> listOf(MarkdownTableLine(0, 2, Float.NaN)) }
        }
        expectInvalid {
            projectMarkdownTable(0, "ab", cells, columns) { _, _, _ -> listOf(MarkdownTableLine(0, 2, 4f)) }
        }
        expectInvalid {
            projectMarkdownTable(0, "ab", cells, columns) { _, _, _ -> listOf(MarkdownTableLine(1, 2, 1f)) }
        }
    }

    @Test fun fractionalCellAdvancesDoNotAccumulateAcrossThirtyTwoColumns() {
        val canonical = List(32) { "x" }.joinToString("  ")
        val start = 9
        val cells = (0 until 32).map { column -> MarkdownTableCell(0, column, start + column * 3, start + column * 3 + 1, false) }
        val columns = MarkdownTableColumns.allocate(FloatArray(32) { 11.75f }, 500, 1, 1)
        assertEquals(List(32) { 12 }, columns.widths)
        val projection = projectMarkdownTable(start, canonical, cells, columns) { from, until, _ ->
            listOf(MarkdownTableLine(from, until, 11.75f))
        }
        assertProjection(canonical, projection)
        val gaps = projection.gaps.associateBy { it.start }
        val glyphs = cells.associateBy { projection.displayGlyph(it.start - start) }
        var at = 0
        var physicalX = 0f
        var visited = 0
        while (at < projection.displayText.length) {
            val gap = gaps[at]
            if (gap != null) { physicalX += gap.width; at = gap.end; continue }
            val cell = glyphs[at]
            if (cell != null) {
                assertEquals("Every column must include even a quarter-pixel positioning remainder",
                    columns.left(cell.column).toFloat(), physicalX, .0001f)
                physicalX += 11.75f
                visited++
            } else assertTrue(projection.displayText[at] in setOf(MarkdownTextProjection.FSI, MarkdownTextProjection.PDI))
            at++
        }
        assertEquals(32, visited)
        assertEquals(columns.left(31) + 11.75f, physicalX, .0001f)
    }

    @Test fun columnAllocationBoundsMeasuredWidthsAndKeepsDeterministicRemainders() {
        val ordinary = MarkdownTableColumns.allocate(floatArrayOf(7.2f, 2.1f), 20, 3, 2)
        assertEquals(listOf(8, 3), ordinary.widths)
        assertEquals(11, ordinary.left(1))
        assertEquals(14, ordinary.totalWidth)
        val compressed = MarkdownTableColumns.allocate(floatArrayOf(10f, 10f, 10f), 10, 1, 1)
        assertEquals(listOf(3, 3, 2), compressed.widths)
        assertEquals(10, compressed.totalWidth)
        val extreme = MarkdownTableColumns.allocate(floatArrayOf(Float.MAX_VALUE, 1f, 0f), 10, 2, 2)
        assertEquals(listOf(2, 2, 2), extreme.widths)
        assertEquals(10, extreme.totalWidth)
        val narrow = MarkdownTableColumns.allocate(FloatArray(32) { 1000f }, 32, Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(List(32) { 1 }, narrow.widths)
        assertEquals(0, narrow.gap)
        assertEquals(32, narrow.totalWidth)
        val widest = MarkdownTableColumns.allocate(FloatArray(32), 8192, Int.MAX_VALUE, Int.MAX_VALUE)
        assertTrue(widest.widths.all { it >= 1 })
        assertTrue(widest.totalWidth <= 8192)
        for (preferred in listOf(floatArrayOf(), FloatArray(33), floatArrayOf(-1f), floatArrayOf(Float.NaN), floatArrayOf(Float.POSITIVE_INFINITY))) {
            expectInvalid { MarkdownTableColumns.allocate(preferred, 100, 2, 1) }
        }
        expectInvalid { MarkdownTableColumns.allocate(floatArrayOf(1f), 8193, 0, 1) }
        expectInvalid { MarkdownTableColumns.allocate(floatArrayOf(1f, 1f), 1, 0, 1) }
    }

    @Test fun projectionChecksCancellationDuringCellAndWrappedLineTraversalAndBoundsInput() {
        val columns = MarkdownTableColumns.allocate(floatArrayOf(4f), 4, 0, 1)
        var measured = false
        try {
            projectMarkdownTable(0, "x", listOf(MarkdownTableCell(0, 0, 0, 1, false)), columns,
                check = { throw CancellationException("stop") }) { from, until, _ ->
                measured = true; listOf(MarkdownTableLine(from, until, 1f))
            }
            fail("Expected cancellation before measurement")
        } catch (_: CancellationException) { assertFalse(measured) }
        var checks = 0
        var wrapCalls = 0
        val canonical = "x".repeat(128)
        try {
            projectMarkdownTable(0, canonical, listOf(MarkdownTableCell(0, 0, 0, canonical.length, false)), columns,
                check = { if (++checks == 7) throw CancellationException("stop") }) { from, until, _ ->
                wrapCalls++; (from until until).map { MarkdownTableLine(it, it + 1, 1f) }
            }
            fail("Expected cancellation during wrapped lines")
        } catch (_: CancellationException) {
            assertEquals(7, checks)
            assertEquals(1, wrapCalls)
        }
        expectInvalid {
            projectMarkdownTable(0, "x".repeat(MarkdownDocument.MAX_BLOCK_TEXT + 1), emptyList(), columns) { _, _, _ ->
                fail("Oversized canonical fragments must fail before measurement"); emptyList()
            }
        }
    }

    private fun assertProjection(canonical: String, projection: MarkdownTextProjection) {
        assertEquals(canonical, projection.canonicalText)
        val restored = StringBuilder()
        var prior = 0
        for (index in projection.displayText.indices) {
            val from = projection.sourceBoundary(index)
            val until = projection.sourceBoundary(index + 1)
            assertEquals(prior, from)
            assertTrue(until == from || until == from + 1)
            if (until > from) {
                assertEquals(canonical[from], projection.displayText[index])
                restored.append(projection.displayText[index])
                assertEquals(index, projection.displayGlyph(from))
            } else {
                assertFalse(from > 0 && from < canonical.length &&
                    canonical[from - 1].isHighSurrogate() && canonical[from].isLowSurrogate())
            }
            prior = until
        }
        assertEquals(canonical.length, prior)
        assertEquals(canonical, restored.toString())
        assertTrue(projection.gaps.zipWithNext().all { (left, right) -> left.end <= right.start })
    }

    private fun expectInvalid(action: () -> Unit) {
        try { action(); fail("Expected invalid layout input to be rejected") }
        catch (_: IllegalArgumentException) { }
    }
}
