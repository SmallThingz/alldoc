package app.smallthingz.alldoc.core

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class MarkdownDocumentTest {
    @Test fun mathRequiresAnExplicitFenceAndKeepsExpressionAndTextOffsets() {
        val document = MarkdownDocument.parse("""
            Before the expression.

            ```math
            \frac{1}{2}
            ```

            ```math
            \frac{1}
            ```

            ```kotlin
            val result = 2
            ```

            <pre><code class="language-math">plain code</code></pre>

            After the expression.
        """.trimIndent())
        val math = document.diagrams()
        assertEquals(listOf("math", "math"), math.map { it.engine })
        assertEquals(listOf("\\frac{1}{2}", "\\frac{1}"), math.map { it.source })
        assertTrue(math.all { it.complete && document.plainText.substring(it.start, it.end) == it.source })
        assertTrue(document.exportText().contains("val result = 2"))
        assertTrue(document.exportText().contains("plain code"))
        assertTrue(document.plainText.startsWith("Before the expression."))
        assertTrue(document.plainText.endsWith("After the expression."))
        assertOffsets(document)
    }

    @Test fun unclosedAndExcerptMathFencesStaySourceOnly() {
        val unclosed = MarkdownDocument.parse("```math\n\\frac{1}{2}")
        assertFalse(unclosed.diagrams().single().complete)
        assertEquals("\\frac{1}{2}", unclosed.plainText)
        val empty = MarkdownDocument.parse("```math\n```\n")
        assertEquals("", empty.diagrams().single().source)
        assertFalse(MarkdownDocument.parse("```math\nx\n```", truncated = true).diagrams().single().complete)
    }

    @Test fun richSyntaxProducesSemanticBlocksAndSafeStyledLinks() {
        val source = """
            # AllDoc **reader**

            A *continuous* document with ~~old~~ text, `inline code`, and [a link][guide].

            > Quoted **advice**.

            3. First item
            4. Second item

            - [x] Done
            - [ ] Pending

            ```kotlin
            val answer = 42
            ```

            | Name | Result |
            | --- | --- |
            | **AllDoc** | Ready |

            [guide]: https://example.org/guide
        """.trimIndent()
        val result = MarkdownDocument.parse(source)
        assertEquals(MarkdownKind.HEADING, result.blocks.first().kind)
        assertEquals("AllDoc reader", result.blocks.first().content.text)
        assertTrue(result.blocks.any { it.kind == MarkdownKind.QUOTE && it.content.text == "Quoted advice." })
        assertEquals(listOf("3.", "4."), result.blocks.filter { it.marker.endsWith('.') }.map { it.marker })
        assertTrue(result.plainText.contains("☑ Done"))
        assertTrue(result.plainText.contains("☐ Pending"))
        assertTrue(result.blocks.any { it.kind == MarkdownKind.CODE && it.language == "kotlin" && it.content.text == "val answer = 42" })
        val table = result.blocks.single { it.kind == MarkdownKind.TABLE }
        assertEquals("AllDoc", table.rows[1][0].text)
        assertTrue(table.rows[1][0].spans.single().bold)
        val spans = result.blocks.flatMap { it.content.spans }
        assertTrue(spans.any { it.bold }); assertTrue(spans.any { it.italic })
        assertTrue(spans.any { it.strike }); assertTrue(spans.any { it.code })
        assertTrue(spans.any { it.link == "https://example.org/guide" })
        assertFalse(result.plainText.contains("**")); assertFalse(result.plainText.contains("[guide]"))
        assertEquals(result.plainText, result.toDocument().toPlainText())
        assertTrue(result.toJson().contains("\"continuous\":true,\"pageCount\":1"))
        assertTrue(result.toJson().contains("\"link\":\"https://example.org/guide\""))
        assertOffsets(result)
    }

    @Test fun escapesUnicodeAndLineBreaksSurviveWithoutExecutingHtml() {
        val result = MarkdownDocument.parse("\\*literal\\* &amp; café 😀 A\u0301\r\nsoft  \r\nhard\r\n\r\n<script>do_not_show()</script>\n\n" +
            "[bad](javascript:alert) [local](file:///secret) [good](mailto:reader@example.org) ![Diagram](https://example.org/x.png)")
        assertTrue(result.plainText.contains("*literal* & café 😀 A\u0301 soft\nhard"))
        assertFalse(result.plainText.contains("do_not_show"))
        assertTrue(result.plainText.contains("Diagram"))
        val links = result.blocks.flatMap { it.content.spans }.mapNotNull { it.link }
        assertEquals(listOf("mailto:reader@example.org"), links)
        assertTrue(result.warnings.any { it.contains("alternative text") })
        assertTrue(result.warnings.any { it.contains("HTML") })
        assertOffsets(result)
    }

    @Test fun rawHtmlHiddenSubtreesStayOutOfSemanticTextAndExports() {
        val result = MarkdownDocument.parse("# Guide\n\n" +
            "A<span hidden>draft <b>nested</b></span><input hidden type='checkbox' checked>B\n\n" +
            "<div hidden><p>Discarded block</p></div>\n\nTail")
        assertEquals("Guide\n\nAB\n\nTail", result.plainText)
        assertEquals(result.plainText, result.exportText())
        assertEquals(result.plainText, result.toDocument().toPlainText())
        assertFalse(result.toJson().contains("draft"))
        assertFalse(result.toJson().contains("Discarded"))
        assertFalse(result.truncated)
        assertOffsets(result)
        val searchable = MarkdownDocument.parse("A<span hidden='UnTiL-FoUnD'>kept</span>" +
            "<span hidden='unt\u0131l-found'>discarded</span>B")
        assertEquals("AkeptB", searchable.plainText)
        assertOffsets(searchable)
    }

    @Test fun longStyledParagraphsAndTablesStayBoundedAndKeepTheirContent() {
        val paragraph = "word 😀 ".repeat(4000).trimEnd()
        val rows = (1..100).joinToString("\n") { "| row$it | ${"value ".repeat(25)} |" }
        val result = MarkdownDocument.parse("**$paragraph**\n\n| Item | Value |\n|---|---|\n$rows")
        assertFalse(result.truncated)
        assertTrue(result.blocks.size > 4)
        assertTrue(result.blocks.all { it.content.text.length <= MarkdownDocument.MAX_BLOCK_TEXT })
        assertEquals(paragraph.trimEnd(), result.blocks.filter { it.kind != MarkdownKind.TABLE }.joinToString("") { it.content.text })
        val tableRows = result.blocks.filter { it.kind == MarkdownKind.TABLE }.flatMap { it.rows }
        assertEquals(101, tableRows.size)
        assertEquals("row100", tableRows.last()[0].text)
        assertTrue(result.blocks.filter { it.kind != MarkdownKind.TABLE }.all { block -> block.content.spans.any { it.bold } })
        assertOffsets(result)
    }

    @Test fun exceptionalRowsAndOversizedInputAreExplicitExcerpts() {
        val row = "x".repeat(9000)
        val table = MarkdownDocument.parse("| Heading |\n|---|\n| $row |")
        assertTrue(table.truncated)
        assertTrue(table.warnings.any { it.contains("excerpt") })
        assertTrue(table.toDocument().toPlainText().startsWith("[Document excerpt: remaining content omitted.]\n\n"))
        assertFalse(table.plainText.startsWith("[Document excerpt:"))
        val input = MarkdownDocument.parse("x".repeat(DocumentReadPolicy.TEXT_LIMIT + 20))
        assertTrue(input.truncated)
        assertTrue(input.plainText.length <= DocumentReadPolicy.TEXT_LIMIT)
        assertEquals("[Document excerpt: remaining content omitted.]\n\n" + input.plainText, input.toDocument().toPlainText())
        assertOffsets(input)
    }

    @Test fun tableOmissionsPreserveExcerptDisclosureAndACompleteFinalDiagram() {
        val tables = listOf(
            "<table><tr>" + "<td>cell</td>".repeat(33) + "</tr></table>",
            "| Heading |\n| --- |\n| " + "x".repeat(MarkdownDocument.MAX_BLOCK_TEXT + 1) + " |",
        )
        val payload = "flowchart LR\n  A --> B"
        for (table in tables) {
            val input = "$table\n\n```mermaid\n$payload\n```"
            val document = MarkdownDocument.parse(input)
            val diagram = document.diagrams().single()
            assertTrue(document.truncated)
            assertTrue(document.warnings.any { it.contains("excerpt") })
            assertTrue(document.exportText().startsWith("[Document excerpt: remaining content omitted.]\n\n"))
            assertEquals(document.plainText.length, diagram.end)
            assertEquals(payload, diagram.source)
            assertTrue(diagram.complete)
            assertOffsets(document)

            val tailExcerpt = MarkdownDocument.parse(input, truncated = true)
            assertFalse(tailExcerpt.diagrams().single().complete)
        }
    }

    @Test fun looseListParagraphsKeepTheirRoleAndDepthAfterNestedItems() {
        for ((first, second, markers) in listOf(
            Triple("1.", "2.", listOf("1.", "", "•", "", "2.")),
            Triple("100000000.", "100000001.", listOf("100000000.", "", "•", "", "100000001.")),
            Triple("-", "-", listOf("•", "", "•", "", "•")),
        )) {
            val indent = " ".repeat(first.length + 1)
            val result = MarkdownDocument.parse("$first First\n\n" +
                "${indent}Continued with **emphasis**.\n\n" +
                "$indent- Nested\n\n" +
                "${indent}After nested.\n\n$second Next")
            assertFalse(result.truncated)
            assertEquals(listOf("First", "Continued with emphasis.", "Nested", "After nested.", "Next"),
                result.blocks.map { it.content.text })
            assertTrue("Continuation paragraphs remain list items", result.blocks.all { it.kind == MarkdownKind.LIST_ITEM })
            assertEquals(markers, result.blocks.map { it.marker })
            assertEquals(listOf(markers.first(), markers.first(), "•", markers.first(), markers.last()),
                result.blocks.map { it.markerContext })
            assertEquals(listOf(0, 0, 1, 0, 0), result.blocks.map { it.level })
            assertTrue(result.blocks[1].content.spans.single().bold)
            assertEquals(result.plainText, result.exportText())
            assertOffsets(result)
        }
    }

    @Test fun chunkedListItemsKeepTheirMarkerContextWithoutRepeatingExportedLabels() {
        val content = "word ".repeat(4000).trimEnd()
        val result = MarkdownDocument.parse("100000000. **$content**\n\n           After")
        val chunks = result.blocks.dropLast(1)
        assertTrue("the fixture crosses the bounded block size", chunks.size >= 3)
        assertTrue(result.blocks.all { it.kind == MarkdownKind.LIST_ITEM && it.markerContext == "100000000." })
        assertEquals("100000000.", result.blocks.first().marker)
        assertTrue(result.blocks.drop(1).all { it.marker.isEmpty() })
        assertEquals(content, chunks.joinToString("") { it.content.text })
        assertTrue(chunks.all { it.content.spans.any { span -> span.bold } })
        assertEquals("$content\n\nAfter", result.plainText)
        assertEquals(result.plainText, result.exportText())
        assertEquals(1, Regex("\"marker\":").findAll(result.toJson()).count())
        assertFalse(result.toJson().contains("markerContext"))
        assertOffsets(result)
    }

    @Test fun cancellationAndStructuralLimitsAreEnforced() {
        try { MarkdownDocument.parse("# Stop", cancel = { true }); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        var checks = 0
        try { MarkdownDocument.parse("word ".repeat(10000), cancel = { ++checks > 10 }); fail("Expected parser cancellation") }
        catch (_: CancellationException) { assertTrue(checks > 10) }
        try { MarkdownDocument.parse("<div>".repeat(80) + "deep" + "</div>".repeat(80)); fail("Expected depth limit") }
        catch (_: IOException) { }
    }


    @Test fun oneTableKeepsColumnAlignmentAcrossRowAndTextBatchLimits() {
        for (valueSize in listOf(4, 205)) {
            val sourceRows = (1..65).map { listOf(it.toString(), "value_" + it + "x".repeat(valueSize)) }
            val result = MarkdownDocument.parse("| Identifier | Amount |\n|---|---|\n" +
                sourceRows.joinToString("\n") { "| " + it[0] + " | **" + it[1] + "** |" })
            val tables = result.blocks.filter { it.kind == MarkdownKind.TABLE }
            assertFalse(result.truncated)
            assertTrue(tables.size > 1)
            if (valueSize == 4) assertEquals(64, tables.first().rows.size)
            else assertTrue("text limit flushes before 64 rows", tables.first().rows.size < 64)
            assertTrue(tables.all { it.content.text.length <= MarkdownDocument.MAX_BLOCK_TEXT && it.rows.size <= 64 })
            assertEquals(listOf(listOf("Identifier", "Amount")) + sourceRows,
                tables.flatMap { block -> block.rows.map { row -> row.map { it.text } } })
            assertEquals(setOf(tables.first().start), tables.map { it.horizontalGroupStart }.toSet())
            assertEquals(1, tables.first().level)
            assertTrue(tables.drop(1).all { it.level == 0 })
            for (block in tables) {
                assertEquals(block.rows.size, block.content.text.lines().size)
                block.content.text.lines().zip(block.rows).forEach { (line, row) ->
                    assertEquals("second column stays aligned across chunks", 12, line.indexOf(row[1].text))
                }
                block.rows.filter { it[0].text != "Identifier" }.forEach { assertTrue(it[1].spans.single().bold) }
            }
            assertOffsets(result)
        }
    }

    @Test fun aLaterWideCellSetsEarlierColumnWidthsAndExceptionalTablesUseOneFallback() {
        val rows = (1..65).map { listOf(if (it == 65) "Late_identifier" else it.toString(), "value_" + it) }
        val result = MarkdownDocument.parse("| ID | Value |\n|---|---|\n" +
            rows.joinToString("\n") { "| " + it[0] + " | " + it[1] + " |" })
        val tables = result.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertFalse(result.truncated)
        assertEquals(66, tables.sumOf { it.rows.size })
        tables.forEach { block ->
            block.content.text.lines().zip(block.rows).forEach { (line, row) ->
                assertEquals("Late_identifier".length + 2, line.indexOf(row[1].text))
            }
        }
        assertOffsets(result)

        val wide = "x".repeat(4200)
        val fallback = MarkdownDocument.parse("| A | B | C |\n|---|---|---|\n| " + wide + " | b | c |\n| a | " + wide + " | c |")
        val fallbackTables = fallback.blocks.filter { it.kind == MarkdownKind.TABLE }
        assertFalse(fallback.truncated)
        assertEquals(3, fallbackTables.sumOf { it.rows.size })
        assertTrue(fallbackTables.all { it.content.text.length <= MarkdownDocument.MAX_BLOCK_TEXT })
        assertTrue(fallbackTables.flatMap { it.content.text.lines() }.all { it.count { char -> char == '\t' } == 2 })
        assertOffsets(fallback)
    }

    @Test fun inlineCodeRetainsAuthoredEdgeSpacesWhileProseStillTrims() {
        for ((source, expected) in listOf(
            "`  keep  `" to " keep ",
            "`   `" to "   ",
            "<p>  <code>  keep  </code>  </p>" to "  keep  ",
            "<p>  before <code>  keep  </code> after  </p>" to "before   keep  after",
            "<p><code>  lead</code> after</p>" to "  lead after",
            "<p>before <code>tail  </code></p>" to "before tail  ",
            "<p>  ordinary   prose  </p>" to "ordinary prose",
        )) {
            val result = MarkdownDocument.parse(source)
            assertFalse(result.truncated)
            assertEquals(expected, result.plainText)
            assertEquals(expected, result.exportText())
            if (source.contains('`') || source.contains("<code>"))
                assertTrue(result.blocks.single().content.spans.any { it.code })
            assertOffsets(result)
        }
    }

    @Test fun nestedHtmlTablesKeepOwnedRowsCellBoundariesAndSourceOffsets() {
        val table = "<table><tr><td><p>Before</p><table>" +
            "<tr><td>Inner A</td><td><strong>Inner B</strong></td><td></td></tr>" +
            "<tr><td></td><td>Inner C</td><td><code> Inner D </code></td></tr>" +
            "</table><p>After</p></td><td>Tail</td></tr></table>"
        val cell = "Before\nInner A\tInner B\t\n\tInner C\t Inner D \nAfter"
        for (html in listOf(table, table.replace("><", ">\n  <"))) {
            val result = MarkdownDocument.parse("# Header\n\n$html\n\nEnding")
            assertFalse(result.truncated)
            val block = result.blocks.single { it.kind == MarkdownKind.TABLE }
            assertEquals(listOf(listOf(cell, "Tail")), block.rows.map { row -> row.map { it.text } })
            assertEquals(listOf(0 to 0, 0 to 1), block.tableCells.map { it.row to it.column })
            assertEquals("$cell  Tail", block.content.text)
            assertEquals("Header\n\n$cell  Tail\n\nEnding", result.plainText)
            assertEquals(result.plainText, result.exportText())
            assertEquals(result.plainText, result.toDocument().toPlainText())
            assertEquals(1, Regex("Inner A").findAll(result.plainText).count())
            val first = block.rows.single().first()
            assertEquals("Inner B", first.spans.single { it.bold }.let { first.text.substring(it.start, it.end) })
            assertEquals(" Inner D ", first.spans.single { it.code }.let { first.text.substring(it.start, it.end) })
            for (entry in block.tableCells) assertEquals(block.rows[entry.row][entry.column].text,
                result.plainText.substring(entry.start, entry.end))
            assertOffsets(result)
        }
    }

    @Test fun tablePreKeepsAuthoredWhitespaceWithOrWithoutCodeWrapper() {
        for (content in listOf("  alpha\nbeta  \n", " \t ")) {
            for (pre in listOf("<pre>$content</pre>", "<pre><code>$content</code></pre>")) {
                val result = MarkdownDocument.parse("<table><tr><td>$pre</td><td>Tail</td></tr></table>")
                assertFalse(result.truncated)
                val block = result.blocks.single { it.kind == MarkdownKind.TABLE }
                val cell = block.rows.single().first()
                assertEquals(content, cell.text)
                assertTrue(cell.spans.any { it.code })
                assertEquals("$content  Tail", result.plainText)
                assertEquals(result.plainText, result.exportText())
                for (entry in block.tableCells) assertEquals(block.rows[entry.row][entry.column].text,
                    result.plainText.substring(entry.start, entry.end))
                assertOffsets(result)
            }
        }
    }

    @Test fun authoredBreaksAndNoncollapsibleSpacesSurviveProseAndTableEdges() {
        for ((markup, expected) in listOf(
            "<br>First<br><br>" to "\nFirst\n\n",
            "<br>" to "\n",
            "&nbsp;First&nbsp;" to "\u00a0First\u00a0",
            "&nbsp;" to "\u00a0",
            "\u202fFirst\u202f" to "\u202fFirst\u202f",
            "  ordinary   prose  " to "ordinary prose",
            "  <code>  keep  </code>  " to "  keep  ",
            "<br><strong>😀</strong><br>" to "\n😀\n",
        )) {
            val prose = MarkdownDocument.parse("<p>$markup</p>")
            val table = MarkdownDocument.parse("<table><tr><td>$markup</td><td>Tail</td></tr></table>")
            assertEquals(markup, expected, prose.plainText)
            val block = table.blocks.single { it.kind == MarkdownKind.TABLE }
            assertEquals(markup, expected, block.rows.single().first().text)
            assertEquals(markup, "$expected  Tail", table.plainText)
            for (entry in block.tableCells) assertEquals(block.rows[entry.row][entry.column].text,
                table.plainText.substring(entry.start, entry.end))
            for (result in listOf(prose, table)) {
                assertFalse(result.truncated)
                assertEquals(result.plainText, result.exportText())
                assertEquals(result.plainText, result.toDocument().toPlainText())
                assertTrue(result.toJson().contains("\"text\":" + buildString { jsonString(expected) }))
                assertOffsets(result)
                if (markup.contains("<strong>")) {
                    val content = result.blocks.single().content
                    val span = content.spans.single { it.bold }
                    assertEquals("😀", content.text.substring(span.start, span.end))
                }
            }
        }
    }

    private fun assertOffsets(document: MarkdownDocument) {
        for (block in document.blocks) {
            assertEquals(block.content.text, document.plainText.substring(block.start, block.start + block.content.text.length))
            for (span in block.content.spans) {
                assertTrue(span.start >= 0 && span.end > span.start && span.end <= block.content.text.length)
                assertFalse(span.start > 0 && block.content.text[span.start].isLowSurrogate() && block.content.text[span.start - 1].isHighSurrogate())
            }
        }
    }
}
