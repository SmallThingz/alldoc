package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.engine.PageText
import java.util.concurrent.CancellationException

class ReaderTextTest {
    @Test fun markdownHorizontalGroupsSurviveParserAndZoomChunksWithoutJoiningSeparateBlocks() {
        for (table in listOf(false, true)) {
            val rows = (0 until 100).map { "ROW_${it.toString().padStart(3, '0')} " + "wide ".repeat(24) }
            fun block(prefix: String) = if (table) "| Heading | Value |\n| --- | --- |\n" +
                rows.joinToString("\n") { "| $prefix $it | end |" }
                else "```\n" + rows.joinToString("\n") { "$prefix $it" } + "\n```"
            val document = app.smallthingz.alldoc.core.MarkdownDocument.parse(block("FIRST") + "\n\n" + block("SECOND"))
            val second = document.blocks.indexOfFirst { "SECOND" in it.content.text }
            assertTrue("Both authored blocks must cross parser bounds", second > 1 && second < document.blocks.lastIndex)
            val firstGroup = document.blocks.first().horizontalGroupStart
            val secondGroup = document.blocks[second].horizontalGroupStart
            assertNotEquals(firstGroup, secondGroup)
            assertTrue(document.blocks.take(second).all { it.horizontalGroupStart == firstGroup })
            assertTrue(document.blocks.drop(second).all { it.horizontalGroupStart == secondGroup })
            for (target in listOf(2400, 600, 8)) {
                val chunks = readerTextChunks(document.plainText, document, target)
                assertEquals(document.plainText, chunks.joinToString("") { it.text })
                assertTrue(chunks.all { it.block!!.horizontalGroupStart ==
                    if (it.start < secondGroup) firstGroup else secondGroup })
            }
        }
    }

    @Test fun zoomChunksKeepSourceOffsetsRichSpansAndOnlyTheFirstListMarker() {
        val text = "Bold 😀 content continues over several small layout chunks.\n\n"
        val block = app.smallthingz.alldoc.core.MarkdownBlock(app.smallthingz.alldoc.core.MarkdownKind.LIST_ITEM,
            app.smallthingz.alldoc.core.MarkdownText(text.trimEnd(), listOf(
                app.smallthingz.alldoc.core.MarkdownSpan(0, 12, bold = true),
                app.smallthingz.alldoc.core.MarkdownSpan(7, 30, italic = true))), 0, marker = "12.")
        val document = app.smallthingz.alldoc.core.MarkdownDocument(listOf(block), text)
        val chunks = readerTextChunks(text, document, 8)
        assertEquals(text, chunks.joinToString("") { it.text })
        assertEquals(1, chunks.count { it.block?.marker == "12." })
        assertTrue(chunks.all { it.block?.markerContext == "12." })
        for (chunk in chunks) {
            assertEquals(chunk.text, text.substring(chunk.start, chunk.start + chunk.text.length))
            assertFalse(chunk.text.first().isLowSurrogate())
            for (span in chunk.block!!.content.spans) {
                assertTrue(span.start in 0 until span.end && span.end <= chunk.text.length)
                val original = block.content.spans.single { it.bold == span.bold && it.italic == span.italic }
                assertTrue(chunk.start + span.start >= original.start)
                assertTrue(chunk.start + span.end <= original.end)
            }
        }
        assertEquals(12, chunks.sumOf { it.block!!.content.spans.filter { it.bold }.sumOf { it.end - it.start } })
    }

    @Test fun textAndPageZoomAreIndependentAndFinite() {
        val text = app.smallthingz.alldoc.state.TextPosition(40, .25f, 4f).normalized()
        assertEquals(4f, text.zoom, 0f)
        assertEquals(40, text.offset)
        assertEquals(1f, text.copy(zoom = Float.NaN).normalized().zoom, 0f)
        assertEquals(.5f, text.copy(zoom = -1f).normalized().zoom, 0f)
        assertEquals(8f, text.copy(zoom = 100f).normalized().zoom, 0f)
        assertEquals(32f, app.smallthingz.alldoc.state.ViewportState(zoom = 100f).normalized().zoom, 0f)
        assertEquals(32f, app.smallthingz.alldoc.state.SheetPosition(zoom = 100f).normalized().zoom, 0f)
    }

    @Test fun chunkingPreservesContentAndSurrogatePairs() {
        val text = "x".repeat(2399) + "😀" + "é\n".repeat(1800) + "End"
        val chunks = splitText(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
    }
    @Test fun chunkingKeepsCombiningMarksWithTheirBase() {
        val text = "x".repeat(2399) + "e\u0301rest"
        val chunks = splitText(text)
        assertEquals(text, chunks.joinToString(""))
        assertEquals(2399, chunks[0].length)
        assertTrue(chunks[1].startsWith("e\u0301"))
    }
    @Test fun oversizedGraphemeDoesNotSplitOrStallChunking() {
        val cluster = "a" + "\u0301".repeat(5000)
        val text = cluster + " end"
        val chunks = splitText(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.first().startsWith(cluster))
        assertTrue(chunks.none(String::isEmpty))
    }
    @Test fun malformedSurrogatesBeforeLargeClustersStillMakeProgressWithoutLosingSource() {
        for (prefix in listOf("\uD800", "Lead\uDBFF", "\uDC00")) {
            val text = prefix + "a" + "\u0301".repeat(5000)
            var checks = 0
            val chunks = splitText(text) {
                if (++checks > 16) throw CancellationException("Chunking failed to make forward progress")
            }
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.length in 1..MAX_TEXT_CHUNK })
        }
    }
    @Test fun excessiveClustersKeepBoundedLayoutUnitsAndOriginalSearchOffsets() {
        for (cluster in listOf("a" + "\u0301".repeat(MAX_TEXT_CHUNK * 2),
            "a" + "\uDB40\uDD00".repeat(MAX_TEXT_CHUNK))) {
            val text = "Lead\n" + cluster + " 😀 tail"
            val chunks = splitText(text)
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { it.length in 1..MAX_TEXT_CHUNK })
            assertTrue(chunks.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
            var offset = 0
            val starts = IntArray(chunks.size) { index -> offset.also { offset += chunks[index].length } }
            val matches = searchOffsets(text, "tail")
            assertArrayEquals(intArrayOf(text.indexOf("tail")), matches)
            val index = chunkIndex(starts, matches.single())
            assertEquals("tail", chunks[index].substring(matches.single() - starts[index]))
        }
    }
    @Test fun internalChunkBreakDoesNotAddABlankLineOrRemoveAuthoredBlankLines() {
        assertEquals("first", visibleTextChunk("first\n", false))
        assertEquals("first", visibleTextChunk("first\r\n", false))
        assertEquals("first\n", visibleTextChunk("first\n\n", false))
        assertEquals("first\r\n", visibleTextChunk("first\r\n\r\n", false))
        assertEquals("first\n", visibleTextChunk("first\n", true))
        assertEquals("first", visibleTextChunk("first", false))
    }
    @Test fun formulaFreeTexArticleMeasuresOnlyItsProse() {
        val source = "\\documentclass{article}\n\\begin{document}\nA paragraph.\n\nThe next paragraph.\n\\end{document}"
        val document = TexSource.document(source, truncated = false, allowPreviews = true) { false }
        val flow = requireNotNull(document.markdown)
        val prose = readerTextChunks(source, flow, 2400).single()
        assertEquals(MarkdownKind.PARAGRAPH, prose.block?.kind)
        assertEquals("A paragraph.\n\nThe next paragraph.", prose.text)
        assertEquals(source.indexOf(prose.text), prose.start)
        assertEquals(source, readerTextChunks(source, null, 2400).single().text)
    }

    @Test fun admittedTexArticleProjectsBodyWhileFindAndCopyKeepSourceCoordinates() {
        val first = "A fraction 🌱."
        val equation = "\\begin{equation*}\r\n\\frac{x+y}{2}\r\n\\end{equation*}"
        val last = "One more paragraph."
        // Adjacent prose verifies that the parser's envelope bounds own this decision.
        val source = "\\documentclass{article}\r\n\\usepackage{amsmath}\r\n\\begin{document}$first\r\n\r\n" +
            "$equation\r\n\r\n$last\\end{document}\r\n"
        val document = TexSource.document(source, truncated = false, allowPreviews = true) { false }
        val flow = requireNotNull(document.markdown)
        val body = requireNotNull(flow.texArticleBody)
        assertEquals(source.indexOf(first), body.first)
        assertEquals(source.indexOf(last) + last.length, body.last + 1)
        assertEquals(source, document.toPlainText())
        assertEquals(source, flow.blocks.joinToString("") { it.content.text })
        val visible = readerTextChunks(source, flow, 2400)
        assertEquals(listOf(first, equation, last), visible.map { it.text })
        assertEquals(listOf(MarkdownKind.PARAGRAPH, MarkdownKind.CODE, MarkdownKind.PARAGRAPH),
            visible.map { it.block?.kind })
        for (chunk in readerTextChunks(source, flow, 8)) {
            assertTrue(chunk.start in body)
            assertEquals(chunk.text, source.substring(chunk.start, chunk.start + chunk.text.length))
        }
        assertEquals(source, readerTextChunks(source, null, 8).joinToString("") { it.text })
        assertArrayEquals(intArrayOf(), readerTextSearchOffsets(source, "usepackage", body))
        assertArrayEquals(intArrayOf(source.indexOf("usepackage")), readerTextSearchOffsets(source, "usepackage", null))
        assertArrayEquals(intArrayOf(source.indexOf(last)), readerTextSearchOffsets(source, last, body))
        val start = visible.first().start
        val end = visible.last().start + last.length
        assertEquals("$first\r\n\r\n$equation\r\n\r\n$last", nativeSelectionCopy(source, start, end, PageText.MAX_CHARACTERS))
        assertEquals("$first\r\n\r\n(x+y)/2\r\n\r\n$last", renderedMarkdownCopy(source, flow.diagrams(),
            MarkdownRangePoint(start), MarkdownRangePoint(end), { MarkdownRangeLabels("(x+y)/2", true) }, PageText.MAX_CHARACTERS))
    }

    @Test fun semanticSpacingKeepsCanonicalSeparatorsAndCrossBlockCopySearch() {
        val document = app.smallthingz.alldoc.core.MarkdownDocument.parse("# abcdefgh\n\nParagraph\n\nTail")
        for (target in listOf(8, 2400)) {
            val chunks = readerTextChunks(document.plainText, document, target)
            assertEquals(document.plainText, chunks.joinToString("") { it.text })
            assertEquals(listOf(16f, 12f), chunks.map(::readerMarkdownSpacingAfterSp).filter { it > 0f })
            assertEquals(4, chunks.sumOf { it.generatedSeparatorLength })
            for ((index, chunk) in chunks.withIndex()) {
                val visible = visibleReaderTextChunk(chunk, index == chunks.lastIndex)
                assertEquals(visible, document.plainText.substring(chunk.start, chunk.start + visible.length))
            }
            val boundary = "gh\n\nPara"
            val start = document.plainText.indexOf(boundary)
            assertArrayEquals(intArrayOf(start), searchOffsets(document.plainText, boundary))
            assertEquals(boundary, nativeSelectionCopy(document.plainText, start, start + boundary.length, PageText.MAX_CHARACTERS))
            if (target == 8) {
                val separatorOnly = chunks.single { it.start == 9 }
                assertEquals("\n", separatorOnly.text)
                assertEquals("", visibleReaderTextChunk(separatorOnly, false))
                assertEquals(16f, readerMarkdownSpacingAfterSp(separatorOnly), 0f)
            }
        }
    }

    @Test fun semanticSpacingPreservesAuthoredBlankLinesAndParserContinuations() {
        val first = app.smallthingz.alldoc.core.MarkdownBlock(app.smallthingz.alldoc.core.MarkdownKind.PARAGRAPH,
            app.smallthingz.alldoc.core.MarkdownText("authored\n\n"), 0)
        val continuation = app.smallthingz.alldoc.core.MarkdownBlock(app.smallthingz.alldoc.core.MarkdownKind.PARAGRAPH,
            app.smallthingz.alldoc.core.MarkdownText("continued"), first.content.text.length)
        val next = app.smallthingz.alldoc.core.MarkdownBlock(app.smallthingz.alldoc.core.MarkdownKind.PARAGRAPH,
            app.smallthingz.alldoc.core.MarkdownText("next"), continuation.start + continuation.content.text.length + 2)
        val source = first.content.text + continuation.content.text + "\n\n" + next.content.text
        val document = app.smallthingz.alldoc.core.MarkdownDocument(listOf(first, continuation, next), source)
        val chunks = readerTextChunks(source, document, 2400)
        assertEquals(source, chunks.joinToString("") { it.text })
        assertEquals(0, chunks[0].generatedSeparatorLength)
        assertEquals("authored\n", visibleReaderTextChunk(chunks[0], false))
        assertEquals(0f, readerMarkdownSpacingAfterSp(chunks[0]), 0f)
        assertEquals("continued", visibleReaderTextChunk(chunks[1], false))
        assertEquals(12f, readerMarkdownSpacingAfterSp(chunks[1]), 0f)
        assertEquals("next", visibleReaderTextChunk(chunks[2], true))
        assertEquals(0f, readerMarkdownSpacingAfterSp(chunks[2]), 0f)
        // Other block kinds keep their existing visible-prefix and spacing contracts.
        for (kind in listOf(app.smallthingz.alldoc.core.MarkdownKind.CODE,
            app.smallthingz.alldoc.core.MarkdownKind.TABLE, app.smallthingz.alldoc.core.MarkdownKind.QUOTE,
            app.smallthingz.alldoc.core.MarkdownKind.LIST_ITEM)) {
            val chunk = chunks[1].copy(block = chunks[1].block!!.copy(kind = kind))
            assertEquals(visibleTextChunk(chunk.text, false), visibleReaderTextChunk(chunk, false))
            assertEquals(0f, readerMarkdownSpacingAfterSp(chunk), 0f)
        }
    }

    @Test fun longUnbrokenTextKeepsOffsetsAndChunkingCanBeCancelled() {
        val text = "start\n" + "x".repeat(512 * 1024)
        val chunks = splitText(text)
        assertEquals(text, chunks.joinToString(""))
        assertEquals("start\n", chunks.first())
        assertTrue(chunks.drop(1).all { it.length in 1..2400 })
        var checks = 0
        assertThrows(CancellationException::class.java) {
            splitText(text) { if (++checks == 4) throw CancellationException("Stopped") }
        }
        assertEquals(4, checks)
    }

    @Test fun searchFindsTextAcrossChunksAndLocatesItsBlock() {
        val text = "x".repeat(2395) + "Across boundary" + "x".repeat(2600)
        val chunks = splitText(text)
        val starts = IntArray(chunks.size)
        for (index in 1 until chunks.size) starts[index] = starts[index - 1] + chunks[index - 1].length
        val matches = searchOffsets(text, "ACROSS BOUNDARY")
        assertArrayEquals(intArrayOf(2395), matches)
        assertEquals(0, chunkIndex(starts, matches[0]))
        assertEquals(1, chunkIndex(starts, starts[1]))
    }
    @Test fun searchMatchRowsCoverCanonicalCrossChunkTextWithoutTheNextBoundary() {
        val document = app.smallthingz.alldoc.core.MarkdownDocument.parse("# abcdefgh\n\nParagraph\n\nTail")
        val chunks = readerTextChunks(document.plainText, document, 8)
        val starts = IntArray(chunks.size) { chunks[it].start }
        val queries = listOf("abcdefgh", "gh\n\nPara", "Paragraph", "graph\n\nTail")
        for (query in queries) {
            val offset = document.plainText.indexOf(query)
            assertTrue(offset >= 0)
            val covered = requireNotNull(searchMatchChunkRange(starts, offset, query.length)).toList()
            val actualSourceOverlap = chunks.indices.filter { index ->
                val chunk = chunks[index]
                chunk.start < offset + query.length && offset < chunk.start + chunk.text.length
            }
            assertEquals("Only canonical chunks intersecting $query require changed emphasis", actualSourceOverlap, covered)
        }
        val separator = chunks.indexOfFirst { it.start == 9 }
        assertTrue(separator >= 0)
        assertEquals("", visibleReaderTextChunk(chunks[separator], false))
        assertTrue("An invisible generated-separator chunk remains in the canonical affected range",
            separator in requireNotNull(searchMatchChunkRange(starts, 6, "gh\n\nPara".length)))
        assertEquals("A match ending at the next chunk start excludes that next row", 0..0,
            searchMatchChunkRange(starts, 0, starts[1]))
        assertEquals("A cross-chunk hit ending exactly at the body boundary excludes the body", 0..1,
            searchMatchChunkRange(starts, 6, starts[2] - 6))
        // Two non-overlapping canonical hits can still share a rendered row.
        val sameRowText = "needle needle"
        val hits = searchOffsets(sameRowText, "needle")
        assertArrayEquals(intArrayOf(0, 7), hits)
        val sameRowStarts = intArrayOf(0, 10)
        val previous = requireNotNull(searchMatchChunkRange(sameRowStarts, hits[0], 6))
        val next = requireNotNull(searchMatchChunkRange(sameRowStarts, hits[1], 6))
        assertEquals(0..0, previous)
        assertEquals(0..1, next)
        assertEquals(setOf(0), previous.toSet().intersect(next.toSet()))
        val separated = intArrayOf(0, 6, 12, 18)
        assertEquals(0..0, searchMatchChunkRange(separated, 0, 6))
        assertEquals(1..1, searchMatchChunkRange(separated, 6, 6))
        assertEquals(3..3, searchMatchChunkRange(separated, 18, 6))
    }

    @Test fun searchMatchRowsRejectAbsentRangesAndDoNotOverflowCanonicalOffsets() {
        val starts = intArrayOf(0, 8, 16)
        assertNull(searchMatchChunkRange(IntArray(0), 0, 1))
        assertNull(searchMatchChunkRange(starts, -1, 1))
        assertNull(searchMatchChunkRange(starts, 0, 0))
        assertNull(searchMatchChunkRange(starts, 0, -1))
        assertEquals(1..2, searchMatchChunkRange(starts, 8, Int.MAX_VALUE))
        assertEquals(2..2, searchMatchChunkRange(starts, Int.MAX_VALUE - 2, 8))
        assertEquals(0..1, searchMatchChunkRange(intArrayOf(Int.MAX_VALUE - 1, Int.MAX_VALUE), Int.MAX_VALUE - 1, 2))
    }

    @Test fun searchBoundsResultsAndTreatsEmptyInputConsistently() {
        assertEquals(0, searchOffsets("text", "").size)
        assertEquals(0, searchOffsets("", "text").size)
        assertEquals(10000, searchOffsets("ab".repeat(15000), "AB").size)
        assertArrayEquals(intArrayOf(0, 4), searchOffsets("caféCAFÉ", "café"))
    }

    @Test fun selectedSourceEndpointsRemoveOnlyArtificialJoinsAndKeepRepeatedSpaces() {
        val text = "alpha  beta alpha  beta"
        assertEquals("alpha  beta", nativeSelectionCopy(text, 0, 11, PageText.MAX_CHARACTERS))
        assertEquals("alpha  beta", nativeSelectionCopy(text, 11, 0, PageText.MAX_CHARACTERS))
        assertEquals("alpha  beta", nativeSelectionCopy(text, 12, 23, PageText.MAX_CHARACTERS))
    }

    @Test fun selectedSourceEndpointsIncludeRealCrLfAndEmptyBoundaryEndpoints() {
        val text = "left\r\nright"
        fun selected(leftStart: Int, rightEnd: Int) = nativeSelectionCopy(text, leftStart, 6 + rightEnd, PageText.MAX_CHARACTERS)
        assertEquals("ft\r\nri", selected(2, 2))
        assertEquals("\r\nri", selected(4, 2))
        assertEquals("ft\r\n", selected(2, 0))
        assertEquals("\r\n", selected(4, 0))
    }

    @Test fun selectedSourceEndpointsCoverUncomposedMiddleWithoutLayingItOut() {
        val middle = "\r\n\r\n" + "café e\u0301lan שלום 😀 ".repeat(80) + "\n"
        val text = "head" + middle + "tail"
        val tail = text.length - 4
        assertEquals(text.substring(2, tail + 2), nativeSelectionCopy(text, 2, tail + 2, PageText.MAX_CHARACTERS))
    }

    @Test fun canonicalEndpointsSurviveRowEvictionAndHandleCrossing() {
        // Selection offsets live in the document, independent of attached rows.
        val source = "left  right"
        assertEquals("ft  ri", nativeSelectionCopy(source, 2, 8, PageText.MAX_CHARACTERS))
        assertEquals("ft  ri", nativeSelectionCopy(source, 8, 2, PageText.MAX_CHARACTERS))
        assertEquals("ft  rig", nativeSelectionCopy(source, 2, 9, PageText.MAX_CHARACTERS))
    }

    @Test fun invalidOrClearedEndpointsCannotCopy() {
        val source = "left  right"
        assertNull(nativeSelectionCopy(source, -1, 8, PageText.MAX_CHARACTERS))
        assertNull(nativeSelectionCopy(source, 2, source.length + 1, PageText.MAX_CHARACTERS))
        assertNull(nativeSelectionCopy(source, 2, 2, PageText.MAX_CHARACTERS))
    }

    @Test fun selectedSourceEndpointsRefuseOversizeWithoutReturningATruncatedCopy() {
        val text = "a".repeat(PageText.MAX_CHARACTERS) + "b"
        assertEquals(PageText.MAX_CHARACTERS,
            requireNotNull(nativeSelectionCopy(text, 0, PageText.MAX_CHARACTERS, PageText.MAX_CHARACTERS)).length)
        assertNull(nativeSelectionCopy(text, 0, text.length, PageText.MAX_CHARACTERS))
    }
}
