package app.smallthingz.alldoc.core

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TexSourceTest {
    @Test fun minimalArticleKeepsExactSourceAndSeparatesEveryPreview() {
        val first = "\\[\r\n\\int_0^1 x^2\\,dx = \\frac{1}{3}\r\n\\]"
        val second = "\$\$\r\n\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}\r\n\$\$"
        val source = "\\documentclass{article}\r\n\\begin{document}\r\nRead the result 🌱.\r\n\r\n" +
            "$first\r\n\r\nHere is a matrix.\r\n$second\r\n\\end{document}\r\n"
        val document = parse(source)
        val flow = requireNotNull(document.markdown)
        assertEquals(TexSource.FORMAT, document.format)
        assertEquals(TexSource.ARTICLE_FIDELITY, document.fidelity)
        assertEquals(listOf("Showing a minimal TeX article preview. Full LaTeX typesetting is unavailable."), document.warnings)
        assertEquals(source, document.toPlainText())
        assertEquals(source, flow.blocks.joinToString("") { it.content.text })
        assertTrue(document.toJson().contains("\"continuous\":true"))
        assertFalse(flow.usesDiagramFonts)
        assertEquals(listOf(true, false, true, false, true), flow.blocks.map { it.softWrap })
        val diagrams = flow.diagrams()
        assertEquals(listOf(first, second), diagrams.map { it.source })
        for ((index, display) in listOf(first, second).withIndex()) {
            assertEquals(source.indexOf(display), diagrams[index].start)
            assertEquals(display, source.substring(diagrams[index].start, diagrams[index].end))
            assertEquals(display.substring(2, display.length - 2), diagrams[index].renderSource)
        }
    }

    @Test fun unnumberedEnvironmentsKeepSourceTextAndUseTheSameNativeMathBody() {
        val body = "\r\n\\frac{1}{2}\r\n"
        val basic = "\\begin{displaymath}$body\\end{displaymath}"
        val ams = "\\begin{equation*}$body\\end{equation*}"
        val bracket = "\\[$body\\]"
        val source = "\\documentclass{article}\r\n\\usepackage{amsmath}\r\n\\begin{document}\r\n" +
            "A fraction 🌱.\r\n$basic\r\n$ams\r\n$bracket\r\n\\end{document}\r\n"
        val document = parse(source)
        val diagrams = requireNotNull(document.markdown).diagrams()
        assertEquals(TexSource.ARTICLE_FIDELITY, document.fidelity)
        assertEquals(source, document.toPlainText())
        assertEquals(listOf(basic, ams, bracket), diagrams.map { it.source })
        for (diagram in diagrams) {
            assertEquals(body, diagram.renderSource)
            assertEquals(source.indexOf(diagram.source), diagram.start)
            assertEquals(diagram.source, source.substring(diagram.start, diagram.end))
        }
        assertEquals(body, parse(basic).markdown?.diagrams()?.single()?.renderSource)
    }

    @Test fun unnumberedMultilineMathRendersTheAuthoredAlignmentAndGatheringEnvironments() {
        val align = "\\begin{align*}\r\na &= b+c \\\\\r\n &= d\r\n\\end{align*}"
        val gather = "\\begin{gather*}\r\na=b+c \\\\\r\nx+y=z\r\n\\end{gather*}"
        val prefix = "\\documentclass{article}\r\n\\usepackage{amsmath}\r\n\\begin{document}\r\nTwo steps 🌱.\r\n"
        val source = "$prefix$align\r\nTwo independent lines.\r\n$gather\r\n\\end{document}\r\n"
        val document = parse(source)
        val diagrams = requireNotNull(document.markdown).diagrams()
        assertEquals(TexSource.ARTICLE_FIDELITY, document.fidelity)
        assertEquals(source, document.toPlainText())
        assertEquals(listOf(align, gather), diagrams.map { it.source })
        assertEquals(listOf(align, gather), diagrams.map { it.renderSource })
        for (diagram in diagrams) {
            assertEquals(source.indexOf(diagram.source), diagram.start)
            assertEquals(diagram.source, source.substring(diagram.start, diagram.end))
        }
        for (unsupported in listOf(source.replace("\\usepackage{amsmath}", ""),
                source.replace("{align*}", "{align}"), source.replace("{gather*}", "{gather}"),
                source.replace(" &= d", " &= d\\tag{A}"), source.replace("\\end{align*}", "\\end{gather*}"))) {
            val fallback = parse(unsupported)
            assertEquals(TexSource.SOURCE_FIDELITY, fallback.fidelity)
            assertEquals(unsupported, fallback.toPlainText())
            val fallbackFlow = requireNotNull(fallback.markdown)
            assertTrue(fallbackFlow.diagrams().isEmpty())
            assertNull(fallbackFlow.texArticleBody)
        }
    }

    @Test fun unsupportedNumberingOrMismatchedEnvironmentsPreserveTheWholeFile() {
        val prefix = "\\documentclass{article}\n\\usepackage{amsmath}\n\\begin{document}\n"
        val suffix = "\n\\[x+1\\]\n\\end{document}\n"
        val bodies = listOf(
            "\\begin{equation}x\\end{equation}",
            "\\begin{equation*}x\\tag{A}\\end{equation*}",
            "\\begin{displaymath}x\\end{equation*}",
            "\\begin{equation*}\\begin{matrix}x\\end{equation*}\\end{matrix}",
        )
        for (source in bodies.map { prefix + it + suffix } + "\\begin{equation*}x\\end{equation*}") {
            val document = parse(source)
            assertEquals(TexSource.SOURCE_FIDELITY, document.fidelity)
            assertEquals(source, document.toPlainText())
            assertTrue(requireNotNull(document.markdown).diagrams().isEmpty())
        }
    }

    @Test fun formulaFreeArticleUsesTheSameStrictEnvelopeAndKeepsOriginalSource() {
        val body = "Ordinary prose 🌱.\r\n\r\nA second paragraph."
        val source = "\\documentclass{article}\r\n\\usepackage{amsmath}\r\n\\begin{document}$body\\end{document}\r\n"
        withTex(source) { file ->
            val document = requireNotNull(DocumentParser.texPreview(file) { false })
            val flow = requireNotNull(document.markdown)
            assertEquals(TexSource.ARTICLE_FIDELITY, document.fidelity)
            assertEquals(body, source.substring(requireNotNull(flow.texArticleBody)))
            assertTrue(flow.diagrams().isEmpty())
            assertEquals(source, document.toPlainText())
            assertEquals(source, flow.blocks.single().content.text)
        }
        for (unsupported in listOf(source.replace(body, "\\section{Unimplemented}\n$body"),
            source.replace(body, ""), source.replace("amsmath", "unknownpackage"), body)) {
            withTex(unsupported) { file -> assertNull(DocumentParser.texPreview(file) { false }) }
            assertEquals(unsupported, parse(unsupported).toPlainText())
        }
    }

    @Test fun nonordinaryProseKeepsItsLiteralSourceAndEquationPreview() {
        val source = "\\documentclass{article}\n\\begin{document}\nDo~not hide this notation.\n\\[x+1\\]\n\\end{document}\n"
        val document = parse(source)
        val flow = requireNotNull(document.markdown)
        assertEquals(TexSource.PREVIEW_FIDELITY, document.fidelity)
        assertEquals(listOf("Showing TeX source with previews of supported display equations."), document.warnings)
        assertNull(flow.texArticleBody)
        assertEquals(1, flow.diagrams().size)
        assertEquals(source, document.toPlainText())
    }

    @Test fun onlyOrdinaryTexSpacingCanSeparateThePreambleCommands() {
        val article = "\\documentclass{article}"
        val packages = "\\usepackage{amsmath}"
        val rest = "\\begin{document}\n\\[x+1\\]\n\\end{document}"
        for (gap in listOf("\u00a0", "\u2003", "\u000c")) {
            for (source in listOf("$article$gap$packages\n$rest", "$article\n$packages$gap$rest")) {
                assertEquals(TexSource.SOURCE_FIDELITY, parse(source).fidelity)
            }
        }
    }

    @Test fun unsupportedOrAmbiguousStructureRemainsLiteralIncludingValidSiblings() {
        val sibling = "\\[x+1\\]"
        val sources = listOf(
            "This is ordinary English.\n",
            "\\documentclass{article}\n\\usepackage[leqno]{amsmath}\n\\begin{document}\n$sibling\n\\end{document}\n",
            "\\documentclass{article}\n\\usepackage{mathtools}\n\\begin{document}\n$sibling\n\\end{document}\n",
            "\\[\\newcommand{\\R}{R}\\R\\]\n$sibling\n",
            "\\[\\DeclareRobustCommand{\\R}{R}\\R\\]\n$sibling\n",
            "\\[\\newenvironment{widget}{}{}\\]\n$sibling\n",
            "\\[a\\(b\\)\\]\n$sibling\n",
            "\\[E=mc^2\\notag\\]\n$sibling\n",
            "\\[x % fake closing \\]\n\\]\n$sibling\n",
            "\\[\\begin{matrix}a\\]\n\\[b\\end{matrix}\\]\n",
            "\\[{\\begin{matrix}}{a\\end{matrix}}\\]\n$sibling\n",
            "\\[x+{1\\]\n\\[x}+1\\]\n",
            "Before $sibling after\n",
            "$sibling\n".repeat(33),
        )
        for (source in sources) {
            val document = parse(source)
            assertEquals(source, document.toPlainText())
            assertEquals(source, TexSource.SOURCE_FIDELITY, document.fidelity)
            assertEquals(source, emptyList<MarkdownDiagram>(), document.markdown?.diagrams())
            assertTrue(requireNotNull(document.markdown).blocks.none { it.softWrap })
        }
        val escaped = "\\[ 90\\% + \\$5 \\]"
        assertEquals(escaped, parse(escaped).markdown?.diagrams()?.single()?.source)
    }

    @Test fun admissionPreservesTexHintOnlyForTextAndPreviewIsByteBounded() {
        val tex = "\\[x+1\\]"
        assertEquals("note.tex", DocumentProbe.documentName("note.tex", "text/plain", DocumentProbe.identify(tex.toByteArray())))
        assertEquals("document.tex", DocumentProbe.documentName("note", "text/x-tex", DocumentProbe.identify(tex.toByteArray())))
        assertNull(DocumentProbe.documentName("note.mathdoc", "text/plain", DocumentProbe.identify(tex.toByteArray())))
        assertEquals("document.pdf", DocumentProbe.documentName("note.tex", TexSource.MIME,
            DocumentProbe.identify("%PDF-1.7".toByteArray())))
        assertNull(DocumentProbe.documentName("note.tex", TexSource.MIME,
            DocumentProbe.identify("<!DOCTYPE html><html>".toByteArray())))
        withTex("🌱".repeat(16_384) + "\n$tex\n") { file ->
            assertNull(DocumentParser.texPreview(file) { false })
            val document = DocumentParser.parse(file)
            assertEquals(TexSource.SOURCE_FIDELITY, document.fidelity)
            assertEquals(file.readText(), document.toPlainText())
        }
    }

    @Test fun strictTextAdmissionRejectsControlCharactersAndMalformedTail() {
        withTex("\\[x+1\\]\nForbidden control: \u0085\n") { file ->
            assertThrows(IOException::class.java) { DocumentParser.texPreview(file) { false } }
        }
        withTex("\\[x+1\\]\n" + "text\n".repeat(2_000)) { file ->
            file.appendBytes(byteArrayOf(0xc3.toByte()))
            assertThrows(IOException::class.java) { DocumentParser.texPreview(file) { false } }
        }
    }

    private fun parse(source: String): Document = withTex(source) { DocumentParser.parse(it) }

    private fun <T> withTex(source: String, block: (File) -> T): T {
        val file = File.createTempFile("alldoc-source-", ".tex")
        try { file.writeText(source); return block(file) }
        finally { file.delete() }
    }
}
