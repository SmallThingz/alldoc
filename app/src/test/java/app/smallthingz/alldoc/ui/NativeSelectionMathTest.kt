package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownTextProjection
import app.smallthingz.alldoc.engine.DiagramTextGeometry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSelectionMathTest {
    @Test fun partialUsecaseCopiesAllKnownLabelsBetweenLabelEndpointsOnly() {
        val source = "Before\n\n```mermaid\nusecase-beta\n\"note-0\"\nnote for note_0 \"Generated note\"\n```\n\nAfter"
        val markdown = MarkdownDocument.parse(source)
        val diagrams = markdown.diagrams()
        val start = diagrams.single().start
        val labels = MarkdownRangeLabels("Generated note", complete = false)
        val first = MarkdownRangePoint(start, 0, labels.text)
        val last = MarkdownRangePoint(start, labels.text.length, labels.text)
        fun copy(anchor: MarkdownRangePoint, focus: MarkdownRangePoint) =
            renderedMarkdownCopy(markdown.plainText, diagrams, anchor, focus, { labels }, 1000)

        assertEquals("Generated note", copy(first, last))
        assertEquals("Generated note", copy(last, first))
        assertNull(copy(MarkdownRangePoint(0), MarkdownRangePoint(markdown.plainText.length)))
    }

    @Test fun renderedMarkdownCopySplicesEachFenceOccurrenceAndPreservesParagraphBreaks() {
        val flow = "```mermaid\nflowchart LR\n    Start --> Review\n    Review --> Done\n```"
        val sequence = "```mermaid\nsequenceDiagram\n    Alice->>John: Hello John, how are you?\n" +
            "    John-->>Alice: Great!\n    Alice-)John: See you later!\n```"
        val markdown = MarkdownDocument.parse("## A1 - Flowchart\n\n$flow\n\n## B - Sequence\n\n" +
            "$sequence\n\n## A2 - Repeated flowchart\n\n$flow")
        val diagrams = markdown.diagrams()
        val (a, b, repeated) = diagrams
        assertEquals(a.source, repeated.source)
        val flowLabels = MarkdownRangeLabels("Start\nReview\nDone", false)
        val sequenceText = "Alice\nJohn\nHello John, how are you?\nGreat!\nSee you later!\nAlice\nJohn"
        // Model both a complete selected inventory and a coverage_unverified receipt for the same B.
        fun copy(start: MarkdownRangePoint, end: MarkdownRangePoint, fullB: Boolean = true,
            missing: Int = -1, limit: Int = 1000) = renderedMarkdownCopy(markdown.plainText, diagrams, start, end, {
                when (it.start) {
                    missing -> null
                    b.start -> MarkdownRangeLabels(sequenceText, fullB)
                    else -> flowLabels
                }
            }, limit)
        val first = MarkdownRangePoint(a.start, 13)
        val last = MarkdownRangePoint(repeated.start, 5)
        val expected = "Done\n\nB - Sequence\n\n$sequenceText\n\nA2 - Repeated flowchart\n\nStart"
        assertEquals(expected, copy(first, last))
        assertEquals(expected, copy(last, first))
        assertNull(copy(first, last, fullB = false))
        assertEquals("Alice\nJohn\n\nA2 - Repeated flowchart\n\nStart", copy(
            MarkdownRangePoint(b.start, sequenceText.lastIndexOf("Alice")), last, fullB = false))
        assertEquals("A1 - Flowchart\n\nStart", copy(MarkdownRangePoint(0), MarkdownRangePoint(a.start, 5)))
        assertEquals("Start", copy(last, MarkdownRangePoint(repeated.start, 0), missing = a.start))
        assertNull(copy(first, last, missing = b.start))
        assertNull(copy(first, last, limit = expected.length - 1))
        assertNull(copy(MarkdownRangePoint(a.start + 1), last))
    }

    @Test fun mixedCopyKeepsCanonicalTableAndUnavailableFencesAndRequiresRealImageLabels() {
        val fence = "flowchart LR\n  A --> B"
        val math = "\\frac{1}{2}"
        val markdown = MarkdownDocument.parse(
            "```mermaid\n$fence\n```\n\nLead\n\n| Key | Value |\n| --- | --- |\n| row | data |" +
                "\n\n```dot\n```\n\n```math\n$math",
        )
        val diagrams = markdown.diagrams()
        val (rendered, empty, incomplete) = diagrams
        assertTrue(rendered.complete)
        assertTrue(empty.complete && empty.renderSource.isEmpty())
        assertTrue(!incomplete.complete)
        val canonicalTail = "Lead\n\nKey  Value\nrow  data\n\n\n\n$math"
        assertEquals("$fence\n\n$canonicalTail", markdown.plainText)
        val prose = MarkdownRangePoint(rendered.end + 2)
        val first = MarkdownRangePoint(0)
        val last = MarkdownRangePoint(markdown.plainText.length)
        val completeReceipt = MarkdownRangeLabels("A\nB", complete = true)
        val expected = "${completeReceipt.text}\n\n$canonicalTail"

        fun copy(anchor: MarkdownRangePoint, focus: MarkdownRangePoint, receipt: MarkdownRangeLabels?,
            limit: Int = expected.length): String? =
            renderedMarkdownCopy(markdown.plainText, diagrams, anchor, focus, {
                assertSame(rendered, it)
                receipt
            }, limit)

        assertEquals(canonicalTail, copy(prose, last, null))
        assertEquals("frac{1}{2}", copy(MarkdownRangePoint(incomplete.start + 1), last, null))
        assertEquals(expected, copy(first, last, completeReceipt))
        assertEquals(expected, copy(last, first, completeReceipt))
        assertNull(copy(first, last, null))
        assertNull(copy(first, last, completeReceipt.copy(complete = false)))
        assertNull(copy(first, last, completeReceipt, expected.length - 1))
        assertNull(copy(MarkdownRangePoint(empty.start, 0), last, completeReceipt))
        assertNull(copy(MarkdownRangePoint(incomplete.start, 0), last, completeReceipt))
    }

    @Test fun copyAcrossBothHeadingsRequiresTheCompleteA1InventoryAndNeverConsultsB() {
        val flow = "```mermaid\nflowchart LR\n    Start --> Review\n    Review --> Done\n```"
        val input = "## A1 - Flowchart\n\n$flow\n\n## B - Sequence\n\n" +
            "```mermaid\nsequenceDiagram\n    Alice->>John: Message\n```\n\n## A2 - Repeated flowchart\n\n$flow"
        val markdown = MarkdownDocument.parse(input)
        val diagrams = markdown.diagrams()
        assertEquals(3, diagrams.size)
        val oldWire = requireNotNull(javaClass.getResourceAsStream("/mermaid-selection/flow-a1-partial.json"))
            .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()).getJSONObject("textGeometry") }
        val oldPage = requireNotNull(DiagramTextGeometry.read(oldWire).pageText)
        assertEquals("Start\nReview\nDone", oldPage.text)
        assertEquals(15, oldPage.glyphs.size)
        val start = MarkdownRangePoint(markdown.plainText.indexOf("A1 - Flowchart"))
        val end = MarkdownRangePoint(markdown.plainText.indexOf("B - Sequence") + "B - Sequence".length)
        val expected = "A1 - Flowchart\n\nStart\nReview\nDone\n\nB - Sequence"
        assertEquals(47, expected.toByteArray().size)
        for ((a, b) in listOf(start to end, end to start)) {
            fun copy(complete: Boolean) = renderedMarkdownCopy(markdown.plainText, diagrams, a, b, { diagram ->
                assertEquals(diagrams.first().start, diagram.start)
                MarkdownRangeLabels(oldPage.text, complete)
            }, expected.length)
            assertNull(copy(oldPage.complete))
            assertEquals(expected, copy(true))
        }
    }

    @Test fun canonicalRangesCopyAcrossRowsInEitherDirection() {
        val source = "first\r\nsecond\nthird"
        assertEquals("st\r\nsecond\nt", nativeSelectionCopy(source, 3, 15, 100))
        assertEquals("st\r\nsecond\nt", nativeSelectionCopy(source, 15, 3, 100))
        assertNull(nativeSelectionCopy(source, 3, 15, 11))
        assertNull(nativeSelectionCopy(source, -1, 15, 100))
        assertNull(nativeSelectionCopy(source, 3, 3, 100))
    }

    @Test fun projectedBoundariesCopyCanonicalTextWithoutGeneratedCharacters() {
        val canonical = "A B"
        val projection = MarkdownTextProjection(0, canonical, "A\u2069\n\u2068 B", intArrayOf(0, 1, 1, 1, 1, 2, 3))
        for (a in 0..projection.displayText.length) for (b in 0..projection.displayText.length) {
            val first = projection.sourceBoundary(a)
            val last = projection.sourceBoundary(b)
            val expected = if (first == last) null else canonical.substring(minOf(first, last), maxOf(first, last))
            assertEquals(expected, nativeSelectionCopy(canonical, first, last, canonical.length))
        }
    }

    @Test fun boundariesNeverSplitSurrogatePairs() {
        val source = "a\uD83C\uDDE6\uD83C\uDDFAz"
        assertEquals(1, nativeSelectionBoundary(source, 2))
        assertEquals(3, nativeSelectionBoundary(source, 4))
        assertEquals(0, nativeSelectionBoundary(source, -4))
        assertEquals(source.length, nativeSelectionBoundary(source, source.length + 4))
    }

    @Test fun accessibilityRangesExpandPartialGraphemesInEitherDirection() {
        for (symbol in listOf("👍🏽", "🇨🇦", "👨‍👩‍👧‍👦", "✈️", "1️⃣", "e\u0301")) {
            val source = "North $symbol South"
            val prepared = NativeSelectionText(source)
            val start = 6
            val end = start + symbol.length
            for (first in start until end) for (last in first + 1..end) {
                for ((anchor, focus) in listOf(first to last, last to first)) {
                    val range = nativeSelectionGraphemeRange(prepared, anchor, focus)
                    assertEquals(if (anchor < focus) start to end else end to start, range)
                    assertEquals(symbol, nativeSelectionCopy(source, range.first, range.second, source.length))
                }
            }
            for (at in start until end) {
                assertEquals(start to start, nativeSelectionGraphemeRange(prepared, at, at))
            }
            assertEquals(end to end, nativeSelectionGraphemeRange(prepared, end, end))
            assertEquals(0 to 5, nativeSelectionGraphemeRange(prepared, 0, 5))
        }
        assertEquals(0 to 0, nativeSelectionGraphemeRange(NativeSelectionText(""), 0, 0))
    }

    @Test fun preparedRangesKeepUnicodeContextAcrossRowOffsets() {
        // A recycled/projected row beginning at offset 8 must not regroup the second and third RI.
        val prepared = NativeSelectionText("North 🇦🇧🇨 South")
        assertEquals(6 to 10, nativeSelectionGraphemeRange(prepared, 8, 10))
        assertEquals(10 to 12, nativeSelectionGraphemeRange(prepared, 10, 12))
        assertEquals(12 to 6, nativeSelectionGraphemeRange(prepared, 11, 8))
    }

    @Test fun touchAtOversizedClusterRowEdgesCopiesWholeClusterInBothEndpointDirections() {
        val cluster = "a" + "\u0301".repeat(MAX_TEXT_CHUNK * 2)
        val source = "North $cluster South"
        val prepared = NativeSelectionText(source)
        val first = 6
        val last = first + cluster.length
        val chunks = splitText(source)
        assertEquals(source, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= MAX_TEXT_CHUNK })
        val splitEdges = chunks.runningFold(0) { offset, chunk -> offset + chunk.length }
            .filter { it > first && it < last }
        assertTrue("Exercise real row boundaries inside one >8192-unit grapheme", splitEdges.isNotEmpty())
        fun check(anchor: Int, focus: Int, expectedAnchor: Int, expectedFocus: Int, copied: String) {
            val range = requireNotNull(nativeSelectionTouchRange(prepared, MarkdownRangePoint(anchor), MarkdownRangePoint(focus)))
            assertEquals(MarkdownRangePoint(expectedAnchor) to MarkdownRangePoint(expectedFocus), range)
            assertEquals(copied, nativeSelectionCopy(source, range.first.source, range.second.source, source.length))
        }
        for (edge in splitEdges) {
            check(0, edge, 0, last, "North $cluster")
            check(edge, 0, last, 0, "North $cluster")
            check(source.length, edge, source.length, first, "$cluster South")
            check(edge, source.length, first, source.length, "$cluster South")
        }
    }

    @Test fun touchSnappingKeepsExactEdgesDirectionAndCollapsedCaret() {
        val prepared = NativeSelectionText("North 👍🏽 South")
        val first = MarkdownRangePoint(6)
        val last = MarkdownRangePoint(10)
        assertEquals(first to last, nativeSelectionTouchRange(prepared, first, last))
        assertEquals(last to first, nativeSelectionTouchRange(prepared, last, first))
        assertEquals(first to first, nativeSelectionTouchRange(prepared, first, first))
        assertEquals(first to first, nativeSelectionTouchRange(prepared, MarkdownRangePoint(8), MarkdownRangePoint(8)))
        assertEquals(first to last, nativeSelectionTouchRange(prepared, MarkdownRangePoint(7), MarkdownRangePoint(9)))
        assertEquals(last to first, nativeSelectionTouchRange(prepared, MarkdownRangePoint(9), MarkdownRangePoint(7)))
    }

    @Test fun mixedTouchRangesSnapOnlyCanonicalProseAndRequireItsPreparedMap() {
        val prepared = NativeSelectionText("North 👍🏽 South")
        val before = MarkdownRangePoint(0, 2, "label")
        val after = MarkdownRangePoint(prepared.text.length, 3, "label")
        val inside = MarkdownRangePoint(8)
        val forward = requireNotNull(nativeSelectionTouchRange(prepared, before, inside))
        assertSame(before, forward.first)
        assertEquals(MarkdownRangePoint(10), forward.second)
        val backward = requireNotNull(nativeSelectionTouchRange(prepared, after, inside))
        assertSame(after, backward.first)
        assertEquals(MarkdownRangePoint(6), backward.second)
        assertNull(nativeSelectionTouchRange(null, before, inside))
        assertNull(nativeSelectionTouchRange(null, inside, after))
        assertEquals(before to after, nativeSelectionTouchRange(null, before, after))
    }

    @Test fun decomposedAccentsRemainInWholeWordsAndCanonicalCopy() {
        // The accented letter is at the beginning, middle, and end of the word respectively.
        for (word in listOf("e\u0301lan", "pe\u0301che", "cafe\u0301")) {
            val source = "[$word] rest"
            for (offset in word.indices) assertWordCopy(source, offset + 1, 1..word.length, word)
        }
    }

    @Test fun spacingAndEnclosingMarksRemainWithTheirWord() {
        for (word in listOf("\u0915\u093E\u092E", "a\u20DDb")) {
            val source = "[$word] rest"
            for (offset in word.indices) assertWordCopy(source, offset + 1, 1..word.length, word)
        }
    }

    @Test fun longPressCopiesOneWholeSymbolBetweenWordsAtEveryUtf16Offset() {
        for (symbol in listOf("👍🏽", "🇨🇦", "👨‍👩‍👧‍👦", "✈️", "1️⃣", "#️⃣")) {
            val source = "a${symbol}b${symbol}c"
            for (start in listOf(1, 2 + symbol.length)) {
                for (offset in symbol.indices) assertWordCopy(source, start + offset,
                    start until start + symbol.length, symbol)
            }
            val middle = symbol.length + 1
            assertWordCopy(source, 0, 0..0, "a")
            assertWordCopy(source, middle, middle..middle, "b")
            assertWordCopy(source, source.lastIndex, source.lastIndex..source.lastIndex, "c")
        }
    }

    @Test fun wordRangesPreservePunctuationUnderscoresAndUtf16Boundaries() {
        assertNull(nativeSelectionWordRange("", Int.MIN_VALUE))
        assertNull(nativeSelectionWordRange("", Int.MAX_VALUE))
        val source = "a_9,\uD83D\uDE00 z"
        for (offset in 0..2) assertWordCopy(source, offset, 0..2, "a_9")
        assertWordCopy(source, 3, 3..3, ",")
        for (offset in 4..5) assertWordCopy(source, offset, 4..5, "\uD83D\uDE00")
        assertWordCopy(source, 6, 6..6, " ")
        assertWordCopy(source, Int.MIN_VALUE, 0..2, "a_9")
        assertWordCopy(source, Int.MAX_VALUE, 7..7, "z")
        // A supplementary letter remains part of a word, including a press on its low surrogate.
        val supplementaryWord = "x\uD801\uDC00_y"
        for (offset in supplementaryWord.indices) {
            assertWordCopy(supplementaryWord, offset, 0..4, supplementaryWord)
        }
    }

    private fun assertWordCopy(source: String, offset: Int, expected: IntRange, expectedCopy: String) {
        val range = requireNotNull(nativeSelectionWordRange(source, offset))
        assertEquals("Word range at UTF-16 offset $offset", expected, range)
        assertEquals(expectedCopy, nativeSelectionCopy(source, range.first, range.last + 1, source.length))
        assertEquals(expectedCopy, nativeSelectionCopy(source, range.last + 1, range.first, source.length))
    }
}
