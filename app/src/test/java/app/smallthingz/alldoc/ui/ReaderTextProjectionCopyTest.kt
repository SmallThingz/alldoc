package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownTextProjection
import org.junit.Assert.*
import org.junit.Test

class ReaderTextProjectionCopyTest {
    private fun project(value: String, start: Int = 0): MarkdownTextProjection {
        val text = StringBuilder()
        val offsets = ArrayList<Int>()
        offsets += 0
        fun insert(char: Char, offset: Int) { text.append(char); offsets += offset }
        insert(MarkdownTextProjection.FSI, 0)
        value.forEachIndexed { index, char ->
            text.append(char); offsets += index + 1
            if (char == ' ') {
                insert(MarkdownTextProjection.PDI, index + 1)
                insert(MarkdownTextProjection.POSITION, index + 1)
                insert('\n', index + 1)
                insert(MarkdownTextProjection.FSI, index + 1)
            }
        }
        insert(MarkdownTextProjection.PDI, value.length)
        return MarkdownTextProjection(start, value, text.toString(), offsets.toIntArray())
    }

    @Test fun markdownSelectionCopiesVisibleContentAcrossHiddenHtmlSubtrees() {
        val cases = listOf(
            ("A<span hidden>draft</span>B\n\n" +
                "<div hidden><p>Discarded block</p></div>\n\nTail") to "AB\n\nTail",
            ("A<span hidden>draft</span>B\n\n" +
                "<table><caption>Revenue <strong>(USD)</strong><span hidden>draft</span></caption>" +
                "<tr><td><p>Before</p><table><caption>Inner caption</caption>" +
                "<tr><td>Cell</td></tr></table><p>After</p></td><td>Tail cell</td></tr></table>\n\n" +
                "<table><caption hidden>Hidden caption</caption><tr><td>Visible row</td></tr></table>\n\nTail") to
                "AB\n\nRevenue (USD)\n\nBefore\nInner caption\nCell\nAfter  Tail cell\n\nVisible row\n\nTail",
            "<table><caption>Only caption</caption></table>" to "Only caption",
            ("<pre>  Before <code hidden>draft</code><code class='language-kotlin'>middle\n\ncode</code>" +
                " After <code>end</code>  </pre>") to "  Before middle\n\ncode After end  ",
            "```kotlin\nval answer = 42\n```" to "val answer = 42",
            ("<header><p>One</p><p>Two</p></header><dl><dt>Term</dt><dd>Definition</dd></dl>" +
                "<details open><summary>Summary</summary>Details</details>" +
                "<fieldset><legend>Group</legend>Value</fieldset>") to
                "One\n\nTwo\n\nTerm\n\nDefinition\n\nSummary\n\nDetails\n\nGroup\n\nValue",
            ("<table><tr><td><dl><dt>Cell term</dt><dd>Cell meaning</dd></dl></td>" +
                "<td>Tail</td></tr></table>") to "Cell term\nCell meaning  Tail",
            "<p>Un<strong>broken</strong> <span>inline</span> text.</p>" to "Unbroken inline text.",
            "<div>Before<br>After</div>" to "Before\nAfter",
            ("<a href='https://example.org'>\n\n<p>Linked first</p><p>Linked second</p>\n\n</a>") to
                "Linked first\nLinked second",
            ("<ol reversed start='0'><li>Zero</li><li hidden>draft</li><li value='-4'>Minus</li><li>Next</li></ol>" +
                "<ol reversed><li>Last</li><li>First</li></ol><ol start='-2'><li>Negative</li><li>Following</li></ol>" +
                "<ol start='2147483647'><li>Maximum</li><li>Beyond</li></ol>") to
                "Zero\n\nMinus\n\nNext\n\nLast\n\nFirst\n\nNegative\n\nFollowing\n\nMaximum\n\nBeyond",
        )
        for ((markup, expected) in cases) {
            val document = MarkdownDocument.parse(markup)
            assertFalse(document.truncated)
            assertEquals(expected, document.plainText)
            assertEquals(expected, document.exportText())
            assertEquals(expected, document.toDocument().toPlainText())
            val first = document.blocks.first()
            val last = document.blocks.last()
            val start = first.start
            val end = last.start + last.content.text.length
            assertEquals(expected, nativeSelectionCopy(document.plainText, start, end, document.plainText.length))
            assertEquals(expected, nativeSelectionCopy(document.plainText, end, start, document.plainText.length))
            for (hidden in listOf("draft", "Discarded block", "Hidden caption"))
                assertEquals(0, searchOffsets(document.plainText, hidden).size)
            for (query in listOf("Revenue (USD)", "Inner caption", "Only caption", "Before", "After end",
                "Term\n\nDefinition", "Summary\n\nDetails", "Cell term\nCell meaning", "Unbroken", "Linked first\nLinked second")) {
                if (query in expected) assertEquals(listOf(expected.indexOf(query)),
                    searchOffsets(document.plainText, query).toList())
            }
            for (block in document.blocks) assertEquals(block.content.text,
                document.plainText.substring(block.start, block.start + block.content.text.length))
            if ("Revenue (USD)" in expected) {
                val caption = document.blocks.single { it.content.text == "Revenue (USD)" }
                val bold = caption.content.spans.single { it.bold }
                assertEquals("(USD)", caption.content.text.substring(bold.start, bold.end))
                assertTrue(document.toJson().contains("\"text\":\"Revenue (USD)\""))
            }
            if (markup.startsWith("<pre>") || markup.startsWith("```")) {
                assertEquals("kotlin", document.blocks.single().language)
                assertTrue(document.toJson().contains("\"kind\":\"code\""))
            }
            if (markup.startsWith("<a ")) {
                val content = document.blocks.single().content
                assertEquals(listOf("Linked first", "Linked second"), content.spans.map {
                    assertEquals("https://example.org", it.link)
                    content.text.substring(it.start, it.end)
                })
            }
            if (markup.startsWith("<ol")) assertEquals(
                listOf("0.", "-4.", "-5.", "2.", "1.", "-2.", "-1.", "2147483647.", "2147483648."),
                document.blocks.map { it.marker })
        }
    }

    @Test fun everyDisplayedBoundaryCopiesOnlyItsCanonicalRangeInEitherDirection() {
        // Includes authored isolation, combining text, RTL, and a supplementary flag sequence.
        val canonical = "a\u0301 \u2068אב\u2069 🇦🇺"
        val source = "prefix $canonical tail"
        val projection = project(canonical, 7)
        for (first in 0..projection.displayText.length) for (last in 0..projection.displayText.length) {
            val from = nativeSelectionBoundary(source, projection.canonicalStart + projection.sourceBoundary(first))
            val until = nativeSelectionBoundary(source, projection.canonicalStart + projection.sourceBoundary(last))
            val expected = if (from == until) null else source.substring(minOf(from, until), maxOf(from, until))
            assertEquals(expected, nativeSelectionCopy(source, from, until, source.length))
        }
    }

    @Test fun mappedAndOrdinaryEndpointsIncludeCanonicalContentAcrossEvictedLayouts() {
        val source = "A B\nHIDDEN\nTAIL"
        val projection = project("A B")
        val anchor = projection.canonicalStart + projection.sourceBoundary(projection.displayGlyph(2))
        val focus = 15
        assertEquals("B\nHIDDEN\nTAIL", nativeSelectionCopy(source, anchor, focus, source.length))
        assertEquals("B\nHIDDEN\nTAIL", nativeSelectionCopy(source, focus, anchor, source.length))
        assertNull(nativeSelectionCopy(source, anchor, focus, 12))
        assertNull(nativeSelectionCopy(source, anchor, source.length + 1, source.length))
    }
}
