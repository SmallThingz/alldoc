package app.smallthingz.alldoc.core

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class MarkdownDisplayMathTest {
    @Test fun standaloneMathKeepsTeXAndSurroundingMarkdown() {
        val dollar = '$'
        val tex = "\\begin{aligned}\n  x &= \\frac{1}{2} \\\\\n  y &= 2  \n\\end{aligned}"
        val markdown = "Before ${dollar}10 and [photo](https://example.org/photo).\n${dollar}${dollar}  \n$tex\n  ${dollar}${dollar}\nAfter &amp; **bold**."
        val doc = MarkdownDocument.parse(markdown.replace("\n", "\r\n"))
        val diagram = doc.diagrams().single()
        assertEquals("math", diagram.engine)
        assertTrue(diagram.complete)
        assertEquals(tex, diagram.source)
        assertEquals(tex, diagram.renderSource)
        assertEquals(tex, doc.plainText.substring(diagram.start, diagram.end))
        assertEquals("Before ${dollar}10 and photo.\n\n$tex\n\nAfter & bold.", doc.exportText())
        assertEquals("https://example.org/photo", doc.blocks.first().content.spans.single().link)
        assertTrue(doc.blocks.last().content.spans.single().bold)
    }

    @Test fun singleLineDisplayUsesTheSameTeXAsAMathFence() {
        val delimiter = "$$"
        val tex = "\\frac{1}{2} + x"
        val source = "Before **strong**.\n  $delimiter$tex$delimiter  \nAfter.\n\n```math\n$tex\n```"
        val document = MarkdownDocument.parse(source.replace("\n", "\r\n"))
        val displays = document.diagrams()
        assertEquals(listOf(tex, tex), displays.map { it.renderSource })
        assertTrue(displays.all { it.complete && it.engine == "math" })
        assertTrue(document.blocks.first().content.spans.single().bold)
        assertEquals("Before strong.\n\n$tex\n\nAfter.\n\n$tex", document.exportText())
        displays.forEach { assertEquals(tex, document.plainText.substring(it.start, it.end)) }
    }

    @Test fun displayEdgesKeepAuthoredBreaksInsideTheSurroundingProse() {
        val delimiter = "$$"
        val equation = "\\text{\\${'$'}5}"
        val source = "A  \nB  \n  $delimiter$equation$delimiter  \n<br>C  \nD"
        val doc = MarkdownDocument.parse(source)
        assertEquals(equation, doc.diagrams().single().source)
        assertEquals("A\nB\n\n$equation\n\n\nC\nD", doc.exportText())
        val adjacent = MarkdownDocument.parse("${delimiter}x$delimiter\n${delimiter}y$delimiter", truncated = true)
        assertEquals(listOf("x", "y"), adjacent.diagrams().map { it.source })
        assertEquals(listOf(true, false), adjacent.diagrams().map { it.complete })
    }

    @Test fun singleLineDisplayLeavesOtherDollarUsesAlone() {
        val delimiter = "$$"
        val sources = listOf(
            "Before ${delimiter}x$delimiter", "${delimiter}x$delimiter after.",
            "${delimiter}x$delimiter and ${delimiter}y$delimiter", "${delimiter}   $delimiter",
            "> ${delimiter}x$delimiter", "- ${delimiter}x$delimiter", "`${delimiter}x$delimiter`",
            "    ${delimiter}x$delimiter", "\\${delimiter}x$delimiter", "${delimiter}x\ny$delimiter", "${delimiter}x\\$delimiter",
        )
        for (source in sources) assertTrue(source, MarkdownDocument.parse(source).diagrams().isEmpty())
    }

    @Test fun ordinaryDollarUsesAndContainedMathKeepTheirExistingProjection() {
        val dollar = '$'
        val source = """
            Currency ${dollar}50 and inline ${dollar}${dollar}x${dollar}${dollar}.

            \${dollar}${dollar}
            Escaped.
            ${dollar}${dollar}

            > ${dollar}${dollar}
            > x
            > ${dollar}${dollar}

            - Nested
              ${dollar}${dollar}
              y
              ${dollar}${dollar}

            ```text
            ${dollar}${dollar}
            z
            ${dollar}${dollar}
            ```

                ${dollar}${dollar}
                indented
                ${dollar}${dollar}

            <pre>
            ${dollar}${dollar}
            html
            ${dollar}${dollar}
            </pre>

            ${dollar}${dollar}
            Unclosed.
        """.trimIndent()
        val doc = MarkdownDocument.parse(source)
        assertTrue(doc.diagrams().isEmpty())
        assertTrue(doc.exportText().contains("Currency ${dollar}50"))
        assertTrue(doc.exportText().contains("${dollar}${dollar}\nz\n${dollar}${dollar}"))
        assertTrue(doc.exportText().contains("${dollar}${dollar}\nindented\n${dollar}${dollar}"))
        assertTrue(doc.exportText().contains("${dollar}${dollar}\nhtml\n${dollar}${dollar}"))
    }

    @Test fun mathCompletenessAndCancellationReuseDocumentBounds() {
        val source = "${'$'}${'$'}\nx\n${'$'}${'$'}"
        val excerpt = MarkdownDocument.parse(source, truncated = true)
        assertFalse(excerpt.diagrams().single().complete)
        assertTrue(excerpt.exportText().startsWith("[Document excerpt:"))
        assertThrows(CancellationException::class.java) { MarkdownDocument.parse(source, cancel = { true }) }
    }
}
