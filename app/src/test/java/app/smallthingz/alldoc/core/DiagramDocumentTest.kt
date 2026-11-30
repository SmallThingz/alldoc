package app.smallthingz.alldoc.core

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** Admission and canonical source contracts; renderer/device qualification is separate. */
class DiagramDocumentTest {
    @Test fun diagramNamesAndMimeHintsReachTheOwnedDocumentFormats() {
        for ((extension, family, mime) in listOf(
            Triple("mmd", "mermaid", "text/vnd.mermaid"), Triple("MERMAID", "mermaid", "text/vnd.mermaid"),
            Triple("dot", "graphviz", "text/vnd.graphviz"), Triple("GV", "graphviz", "text/vnd.graphviz"),
        )) {
            val name = "diagram.$extension"
            assertEquals(name, family, DocumentFormats.find(name)?.id)
            assertEquals(name, mime, DocumentFormats.mimeType(name))
            assertTrue(name, DocumentFormats.supportedName(name))
            assertFalse(name, DocumentFormats.isNative(name))
            assertTrue(mime, mime in DocumentFormats.intentMimeTypes)
            assertTrue(mime, mime in DocumentFormats.pickerMimeTypes)
        }
        assertEquals("document.mmd", DocumentFormats.routingName("Shared diagram", " TEXT/VND.MERMAID; charset=UTF-8 "))
        assertEquals("document.gv", DocumentFormats.routingName("Shared diagram", "Text/Vnd.Graphviz"))
        val plain = DocumentProbe.Identification("text/plain")
        assertEquals("flow.mmd", DocumentProbe.documentName("flow.mmd", "text/plain", plain))
        assertEquals("document.mmd", DocumentProbe.documentName("Shared diagram", "text/vnd.mermaid", plain))
        assertEquals("document.doc", DocumentFormats.routingName("template.DOT", " APPLICATION/MSWORD ; version=1 "))
        assertEquals("document.gv", DocumentProbe.routingName("template.dot", "application/msword", "text/vnd.graphviz"))
        assertNull(DocumentProbe.documentName("template.dot", "application/msword", plain))
        assertEquals("document.pdf", DocumentProbe.documentName("misleading.dot", "application/msword",
            DocumentProbe.identify("%PDF-1.7\n".toByteArray())))
    }

    @Test fun wordMimeFromADotFilenameStillOpensRecognizedGraphSource() {
        val source = "// Exported diagram\nstrict digraph Example { start -> review; review -> done; }\n"
        withSource(source) { file ->
            val opened = DocumentParser.parse(file, "example.DOT", "Application/MSWord; version=1")
            assertEquals("graphviz", opened.format)
            val diagram = requireNotNull(opened.markdown).diagrams().single()
            assertEquals("dot", diagram.engine)
            assertEquals(source, diagram.source)
        }
    }

    @Test fun platformMmdCarriersKeepNamedDiagramAdmissionWithoutAdvertisingOtherFormats() {
        val source = "sequenceDiagram\n  Alice->>Bob: Owned diagram\n"
        withSource(source) { file ->
            val original = file.readBytes()
            for (carrier in listOf("chemical/x-macromodel-input", "application/vnd.chipnuts.karaoke-mmd")) {
                assertTrue("The ordinary picker must allow a provider-labelled MMD file", carrier in DocumentFormats.pickerMimeTypes)
                assertFalse("A picker carrier is not a supported semantic MIME", carrier in DocumentFormats.intentMimeTypes)
                assertEquals("Unrecognised names must not acquire Mermaid support from a carrier", "unrelated.bin",
                    DocumentFormats.routingName("unrelated.bin", carrier))
                assertThrows(IOException::class.java) { DocumentParser.parse(file, "unrelated.bin", carrier) }
                val document = DocumentParser.parse(file, "sequence.mmd", carrier)
                assertEquals("mermaid", document.format)
                assertEquals(source, document.toPlainText())
                assertEquals(source, requireNotNull(document.markdown).diagrams().single().source)
                assertEquals("text/vnd.mermaid", DocumentFormats.mimeType("sequence.mmd"))
                assertArrayEquals("Opening a carrier must preserve the source", original, file.readBytes())
            }
        }
    }

    @Test fun graphDeclarationsAreRecognizedWithoutTurningOrdinaryProseIntoDiagrams() {
        for (source in listOf("digraph AllDoc { library -> document; }", "graph { a -- b }",
            "// exported graph\n/* note */\nstrict digraph \"Document flow\" { a -> b }",
            "# 1 \"diagram.dot\"\ngraph Plain { a -- b }", "STRICT DIGRAPH Layout { a -> b }",
            "graph 42 { a -- b }", "DiGraph -.5 { a -> b }", "digraph résumé_尾 { a -> b }")) {
            val detected = DocumentProbe.identify(source.toByteArray())
            assertEquals(source, "text/vnd.graphviz", detected.mime)
            val name = requireNotNull(DocumentProbe.documentName("Shared document", null, detected))
            assertEquals(source, "graphviz", DocumentFormats.find(name)?.id)
        }
        for (source in listOf("A graph explains this document.", "graph theory is useful", "digraphical text", "flowchart LR\nA --> B"))
            assertEquals(source, "text/plain", DocumentProbe.mime(source.toByteArray()))
        val content = "val diagram = \"mermaid\"\nprintln(diagram)"
        val flow = MarkdownDocument.parse("Read the graph.\n\n```kotlin\n$content\n```\n\n`digraph { a -> b }`")
        assertTrue(flow.diagrams().isEmpty())
        assertTrue(flow.blocks.any { it.kind == MarkdownKind.CODE && it.language == "kotlin" && it.content.text == content })
        assertTrue(flow.plainText.contains("digraph { a -> b }"))
        assertEquals(flow.plainText, flow.exportText())
        assertNull(markdownDiagramEngine("mermaid-example"))
    }

    @Test fun languageAliasesPreserveUnicodeSourceAndCanonicalOffsets() {
        for ((language, engine) in listOf("mermaid" to "mermaid", "MMD" to "mermaid", "dot" to "dot",
            "GV" to "dot", "graphviz" to "dot")) {
            val body = if (engine == "mermaid") "flowchart LR\n  A[\"café 😀 e\u0301 <b>&\"] --> B[\"尾\"]"
                else "digraph { \"😀 e\u0301\" -> \"尾\" }"
            val flow = MarkdownDocument.parse("# 😀 Guide\n\n```$language\n$body\n```\n\nAfter")
            val diagram = flow.diagrams().single()
            assertEquals(language, engine, diagram.engine)
            assertEquals(language, body, diagram.source)
            assertEquals(language, body, flow.plainText.substring(diagram.start, diagram.end))
            assertEquals(language, flow.plainText.indexOf(body), diagram.start)
            assertEquals(language, diagram.start + body.length, diagram.end)
            assertEquals(language, flow.plainText, flow.exportText())
            assertFalse(language, flow.truncated)
        }
        assertEquals("mermaid", markdownDiagramEngine(" MERMAID "))
        assertEquals("dot", markdownDiagramEngine(" Graphviz "))
    }

    @Test fun oneLongFenceRemainsOneWholeDiagramAcrossBoundedParserChunks() {
        val source = "flowchart LR\n" + "  %% continuation 😀\n".repeat(700) + "  A --> B"
        assertTrue(source.length > MarkdownDocument.MAX_BLOCK_TEXT)
        val flow = MarkdownDocument.parse("Before\n\n```mermaid\n$source\n```\n\nAfter")
        val pieces = flow.blocks.filter { it.kind == MarkdownKind.CODE }
        assertTrue(pieces.size > 1)
        assertTrue(pieces.all { it.content.text.length <= MarkdownDocument.MAX_BLOCK_TEXT })
        assertEquals(1, pieces.map { it.horizontalGroupStart }.toSet().size)
        val diagram = flow.diagrams().single()
        assertEquals(source, diagram.source)
        assertEquals(source, pieces.joinToString("") { it.content.text })
        assertEquals(source, flow.plainText.substring(diagram.start, diagram.end))
        assertEquals("Before\n\n$source\n\nAfter", flow.plainText)
        assertFalse(flow.truncated)
    }

    @Test fun adjacentFencesOfTheSameLanguageRemainIndependentDiagrams() {
        val first = "flowchart LR\n  A --> B"; val second = "flowchart TD\n  C --> D"
        val flow = MarkdownDocument.parse("```mermaid\n$first\n```\n```mermaid\n$second\n```")
        val diagrams = flow.diagrams()
        assertEquals(listOf(first, second), diagrams.map { it.source })
        assertEquals(listOf("mermaid", "mermaid"), diagrams.map { it.engine })
        assertEquals(2, flow.blocks.filter { it.kind == MarkdownKind.CODE }.map { it.horizontalGroupStart }.toSet().size)
        assertTrue(diagrams[0].end < diagrams[1].start)
        for (diagram in diagrams) assertEquals(diagram.source, flow.plainText.substring(diagram.start, diagram.end))
    }

    @Test fun emptyRecognizedFencesKeepDistinctMetadataInsteadOfDisappearing() {
        val flow = MarkdownDocument.parse("```mermaid\n```\n```mermaid\n```")
        val diagrams = flow.diagrams()
        assertEquals(2, diagrams.size)
        assertEquals(listOf("", ""), diagrams.map { it.source })
        assertEquals(listOf(0, 2), diagrams.map { it.start })
        assertEquals(listOf(0, 2), diagrams.map { it.end })
        assertEquals("\n\n", flow.plainText)
        assertEquals(2, flow.blocks.size)
        assertTrue(flow.blocks.all { it.kind == MarkdownKind.CODE && it.content.text.isEmpty() })
        assertTrue(diagrams.all { it.complete && it.engine == "mermaid" })
    }

    @Test fun truncatedFinalDiagramIsIncompleteWhileEarlierRetainedDiagramsRemainComplete() {
        val first = "flowchart LR\n  A --> B"; val last = "flowchart TD\n  C --> D"
        val flow = MarkdownDocument.parse("```mermaid\n$first\n```\n\nBetween\n\n```mermaid\n$last", truncated = true)
        val diagrams = flow.diagrams()
        assertEquals(listOf(first, last), diagrams.map { it.source })
        assertEquals(listOf(true, false), diagrams.map { it.complete })
        assertEquals(flow.plainText.length, diagrams.last().end)
        assertTrue(flow.exportText().startsWith("[Document excerpt: remaining content omitted.]\n\n"))
        val beforeProse = MarkdownDocument.parse("```mermaid\n$first\n```\n\nRetained prose", truncated = true)
        assertTrue(beforeProse.diagrams().single().complete)
        val completeSource = MarkdownDocument.parse("```mermaid\n$last\n```")
        assertTrue(completeSource.diagrams().single().complete)
    }

    @Test fun standaloneDiagramsRetainAllSourceWhitespaceAndUnicode() {
        for ((name, engine, source) in listOf(
            Triple("flow.mmd", "mermaid", "flowchart LR\r\n  A[\"😀 café\"] --> B\r\n"),
            Triple("flow.mermaid", "mermaid", "flowchart TD\n  A --> B  \n"),
            Triple("flow.dot", "dot", "digraph {\n  \"😀\" -> \"尾\";\n}\n"),
            Triple("flow.gv", "dot", "graph { a -- b }\n"),
        )) {
            val document = parse(source, name)
            val flow = requireNotNull(document.markdown)
            assertEquals(name, source, flow.plainText)
            assertEquals(name, source, flow.exportText())
            assertEquals(name, source, document.toPlainText())
            assertEquals(name, source, flow.diagrams().single().source)
            assertEquals(name, engine, flow.diagrams().single().engine)
            assertEquals(name, 0, flow.diagrams().single().start)
            assertEquals(name, source.length, flow.diagrams().single().end)
            assertFalse(name, document.truncated)
            val format = if (engine == "dot") "graphviz" else "mermaid"
            assertEquals(name, format, document.format)
            assertEquals(name, "SOURCE_TEXT", document.fidelity)
            assertTrue(name, document.toJson().startsWith("{\"version\":1,\"format\":\"$format\",\"fidelity\":\"SOURCE_TEXT\"," +
                "\"continuous\":false,\"pageCount\":1,\"truncated\":false,"))
        }
        assertTrue(MarkdownDocument.parse("# Heading").toDocument().toJson().startsWith(
            "{\"version\":1,\"format\":\"md\",\"fidelity\":\"SEMANTIC_LAYOUT\",\"continuous\":true,"))
    }

    @Test fun standaloneDiagramByteLimitFailsInsteadOfRenderingAnExcerpt() {
        val prefix = "flowchart LR\n%% "
        val source = prefix + "x".repeat(DocumentParser.DIAGRAM_SOURCE_LIMIT - prefix.length)
        assertEquals(DocumentParser.DIAGRAM_SOURCE_LIMIT, source.toByteArray().size)
        val accepted = parse(source, "limit.mmd")
        assertEquals(source, requireNotNull(accepted.markdown).plainText)
        assertFalse(accepted.truncated)
        for (oversized in listOf(source + "x", source.dropLast(1) + "😀")) {
            try { parse(oversized, "too-large.mmd"); fail("Oversized diagram must not become a source excerpt") }
            catch (_: IOException) { }
        }
    }

    @Test fun diagramParsingHonorsCancellation() {
        withSource("flowchart LR\n  A --> B") { file ->
            try { DocumentParser.parse(file, "flow.mmd", cancel = { true }); fail("Expected diagram cancellation") }
            catch (_: CancellationException) { }
        }
        var checks = 0
        try {
            MarkdownDocument.parse("```mermaid\nflowchart LR\n" + "%% comment\n".repeat(1000) + "  A --> B\n```",
                cancel = { ++checks > 10 })
            fail("Expected Markdown diagram cancellation")
        } catch (_: CancellationException) { assertTrue(checks > 10) }
    }

    private fun parse(source: String, name: String): Document = withSource(source) { DocumentParser.parse(it, name) }
    private fun <T> withSource(source: String, block: (File) -> T): T {
        val directory = File("build/tmp/core-tests").also { it.mkdirs() }
        val file = File.createTempFile("diagram-core-", ".data", directory)
        return try { file.writeText(source); block(file) } finally { file.delete() }
    }
}
