package app.smallthingz.alldoc.core

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class DocumentParserTest {
    private fun parse(content: String, name: String): Document {
        val file = File.createTempFile("alldoc-core-", ".data", File("build/tmp/core-tests").also { it.mkdirs() })
        return try { file.writeText(content); DocumentParser.parse(file, name) } finally { file.delete() }
    }
    @Test fun extensionlessNamesUseNormalizedMimeHints() {
        for ((mime, extension) in listOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
            "application/msword" to "doc", "application/vnd.ms-excel" to "xls",
            "application/vnd.ms-powerpoint" to "ppt", "application/vnd.apple.pages" to "pages",
            "application/vnd.apple.numbers" to "numbers", "application/vnd.apple.keynote" to "key",
            "text/markdown" to "md", "application/pdf" to "pdf",
            "application/vnd.oasis.opendocument.text" to "odt")) {
            assertEquals("document.$extension", DocumentFormats.routingName("Shared document", mime))
        }
        assertTrue(DocumentFormats.isPdf("Shared document", " APPLICATION/PDF; version=1.7"))
        assertEquals("report.docx", DocumentFormats.routingName("report.docx", "application/pdf"))
        assertEquals("readme", DocumentFormats.routingName("readme", "application/octet-stream"))
    }
    @Test fun exportsPreserveStructureAndEscaping() {
        val document = Document("xlsx", sections = listOf(Section("Sheet", "sheet", listOf(
            Block("cell", "a\t\"b", 0, 0), Block("cell", "two", 0, 1), Block("cell", "next", 1, 0)))))
        assertEquals("Sheet\na\t\"b\ttwo\nnext", document.toPlainText())
        assertTrue(document.toJson().contains("\"text\":\"a\\t\\\"b\""))
        assertTrue(document.toJson().contains("\"column\":1"))
    }
    @Test fun semanticTextExportKeepsAuthoredWhitespaceAndOnlyRemovesGeneratedTail() {
        for (value in listOf("tail  ", "tail\t", " \t ", "tail\n\n", "尾😀 \t\n", "\u00a0")) {
            val document = Document("epub", sections = listOf(Section("", blocks = listOf(Block("paragraph", value)))))
            assertEquals(value, document.toPlainText())
            assertTrue(document.toJson().contains("\"text\":"))
        }
        val dense = Document("xls", sections = listOf(Section("", "sheet", listOf(
            Block("cell", "left ", 0, 0), Block("cell", "", 0, 1)))))
        assertEquals("left \t", dense.toPlainText())
        val sparse = Document("ods", sections = listOf(Section("", "sheet", listOf(Block("cell", "value\t ", 2, 3)))))
        assertEquals("R3C4: value\t ", sparse.toPlainText())
        val finalEmptySection = Document("epub", sections = listOf(
            Section("Title", blocks = listOf(Block("paragraph", "value "))), Section("")))
        assertEquals("Title\nvalue ", finalEmptySection.toPlainText())
        assertEquals("", Document("epub").toPlainText())
        assertEquals("[Document excerpt: remaining content omitted.]", Document("epub", truncated = true).toPlainText())
    }

    @Test fun sparseTableTextRetainsCoordinatesWithoutPadding() {
        val document = Document("xlsx", sections = listOf(Section("Sheet", "sheet", listOf(
            Block("cell", "Name", 0, 0), Block("cell", "Value", 0, 2), Block("cell", "Last", 99, 16383)))))
        assertEquals("Sheet\nR1C1: Name\nR1C3: Value\nR100C16384: Last", document.toPlainText())
    }
    @Test fun utf16BomAndCombinedUnicodeStayIntact() {
        val expected = "क्षि 🇦🇺 é"
        val bytes = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + expected.toByteArray(Charsets.UTF_16LE)
        assertEquals(expected, DocumentParser.decode(bytes, false))
    }
    @Test fun excerptDoesNotSplitUtf8Scalar() {
        val content = "x".repeat(DocumentParser.TEXT_LIMIT - 1) + "😀"
        assertEquals("x".repeat(DocumentParser.TEXT_LIMIT - 1), DocumentParser.decode(content.toByteArray(), true))
    }
    @Test(expected = IOException::class) fun binaryNotReportedAsText() { DocumentParser.decode(byteArrayOf(1, 0, 2), false) }
    @Test fun fictionBookKeepsTableTextAndSubtitle() {
        val doc = parse("<FictionBook><body><section><subtitle>Observations</subtitle><table><tr><th>Location</th><th>Count</th></tr><tr><td>North <emphasis>cove</emphasis></td><td>12</td></tr></table><p>End</p></section></body></FictionBook>", "table.fb2")
        assertEquals("Observations\nLocation\tCount\nNorth cove\t12\nEnd", doc.toPlainText())
        assertEquals("heading", doc.sections.single().blocks.first().kind)
        assertEquals(3, doc.sections.single().blocks.first().level)
        assertEquals(4, doc.sections.single().blocks.count { it.kind == "cell" })
        assertEquals(1, doc.sections.single().blocks.last { it.kind == "cell" }.column)
    }
    @Test fun applePreviewPrefersFullDocumentOverSmallThumbnails() {
        val file = File.createTempFile("alldoc-preview-", ".pages", File("build/tmp/core-tests").also { it.mkdirs() })
        try {
            val preference = listOf("QuickLook/Preview.pdf", "preview.jpg", "preview-web.jpg", "QuickLook/Thumbnail.jpg", "preview-micro.jpg")
            for (first in preference.indices) {
                java.util.zip.ZipOutputStream(file.outputStream()).use { output ->
                    for (name in preference.drop(first).reversed()) {
                        output.putNextEntry(java.util.zip.ZipEntry(name)); output.write(name.toByteArray()); output.closeEntry()
                    }
                }
                val sink = java.io.ByteArrayOutputStream()
                val document = DocumentParser.iwork(file, { false }) { name ->
                    assertEquals(preference[first], name)
                    sink
                }
                assertArrayEquals(preference[first].toByteArray(), sink.toByteArray())
                assertEquals(preference.drop(first).reversed(), document.sections.single().blocks.map { it.text })
            }
        } finally { file.delete() }
    }
    @Test fun missingApplePreviewKeepsItsWarningAndDoesNotOpenOutput() {
        val file = File.createTempFile("alldoc-preview-", ".key", File("build/tmp/core-tests").also { it.mkdirs() })
        try {
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("Index/Document.iwa"))
                zip.closeEntry()
            }
            val document = DocumentParser.iwork(file, { false }) { error("Unexpected preview output") }
            assertTrue(document.sections.single().blocks.isEmpty())
            assertTrue(document.warnings.single().contains("no supported embedded preview"))
        } finally { file.delete() }
    }

    @Test fun cancelledApplePreviewClosesItsPartialSink() {
        val file = File.createTempFile("alldoc-preview-", ".key", File("build/tmp/core-tests").also { it.mkdirs() })
        try {
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("preview.jpg"))
                zip.write(ByteArray(32 * 1024))
                zip.closeEntry()
            }
            var count = 0
            var closed = false
            try {
                DocumentParser.iwork(file, { count > 0 }) {
                    object : java.io.OutputStream() {
                        override fun write(b: Int) { count++ }
                        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
                        override fun close() { closed = true }
                    }
                }
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                assertTrue(count in 1 until 32 * 1024)
                assertTrue(closed)
            }
        } finally { file.delete() }
    }

    @Test fun applePreviewRetainsTheWriteFailureWhenSinkCloseAlsoFails() {
        val file = File.createTempFile("alldoc-preview-", ".pages", File("build/tmp/core-tests").also { it.mkdirs() })
        val writeFailure = IOException("Preview destination write failed")
        val closeFailure = IOException("Preview destination close failed")
        try {
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("preview.jpg"))
                zip.write(1)
                zip.closeEntry()
            }
            try {
                DocumentParser.iwork(file, { false }) {
                    object : java.io.OutputStream() {
                        override fun write(b: Int) { throw writeFailure }
                        override fun close() { throw closeFailure }
                    }
                }
                fail("Expected output failure")
            } catch (error: IOException) {
                assertSame(writeFailure, error)
                assertTrue(error.suppressed.contains(closeFailure))
            }
        } finally { file.delete() }
    }

    @Test fun applePreviewRejectsAnOrdinaryChecksumMismatchAfterClosingOutput() {
        val file = File.createTempFile("alldoc-preview-", ".pages", File("build/tmp/core-tests").also { it.mkdirs() })
        val payload = "saved preview payload".toByteArray()
        try {
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("preview.jpg").apply {
                    method = java.util.zip.ZipEntry.STORED
                    size = payload.size.toLong()
                    crc = java.util.zip.CRC32().apply { update(payload) }.value
                })
                zip.write(payload)
                zip.closeEntry()
            }
            val bytes = file.readBytes()
            val offset = bytes.indices.single { i -> i + payload.size <= bytes.size && payload.indices.all { bytes[i + it] == payload[it] } }
            bytes[offset] = (bytes[offset].toInt() xor 1).toByte()
            file.writeBytes(bytes)
            var closed = false
            try {
                DocumentParser.iwork(file, { false }) {
                    object : java.io.OutputStream() {
                        override fun write(b: Int) {}
                        override fun close() { closed = true }
                    }
                }
                fail("Expected checksum failure")
            } catch (error: IOException) {
                assertEquals("Corrupted embedded preview.", error.message)
                assertTrue(closed)
            }
        } finally { file.delete() }
    }

    @Test fun fictionBookKeepsHeadingsAndParagraphs() {
        val doc = parse("""<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"><body>
            <title><p>Book title</p></title>
            <section><title><p>Chapter</p></title><p>Hello <emphasis>world</emphasis></p>
            <subtitle>Interlude</subtitle><section><title><p>Nested chapter</p></title><p>Next.</p></section></section>
            <section><title><p>Sibling chapter</p></title><p>End.</p></section>
            </body></FictionBook>""".trimIndent(), "book.fb2")
        val expected = "Book title\nChapter\nHello world\nInterlude\nNested chapter\nNext.\nSibling chapter\nEnd."
        assertEquals(expected, doc.toPlainText())
        assertEquals(listOf(1, 2, 0, 3, 3, 0, 2, 0), doc.sections.single().blocks.map { it.level })
        val ranges = ArrayList<String>()
        assertEquals(expected, doc.toPlainText { block, start, end ->
            if (block.kind == "heading") ranges += expected.substring(start, end)
        })
        assertEquals(listOf("Book title", "Chapter", "Interlude", "Nested chapter", "Sibling chapter"), ranges)
    }

    @Test fun fictionBookDescriptionHistoryDoesNotBecomeReadingText() {
        val doc = parse("""<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
            <description><title-info><book-title>Catalog title</book-title>
                <annotation><p>Catalog synopsis</p></annotation></title-info>
                <document-info><history><p>Previous version: Monday.</p>
                    <p>Editorial history.</p></history></document-info></description>
            <body><section><title><p>Current chapter</p></title>
                <p>The meeting is on <emphasis>Tuesday</emphasis>.</p></section></body>
            </FictionBook>""".trimIndent(), "history.fb2")
        assertEquals("Current chapter\nThe meeting is on Tuesday.", doc.toPlainText())
        assertEquals(listOf("heading", "paragraph"), doc.sections.single().blocks.map { it.kind })
        val json = doc.toJson()
        for (omitted in listOf("Catalog title", "Catalog synopsis", "Previous version", "Editorial history")) {
            assertFalse(json.contains(omitted))
        }
        assertTrue(json.contains("The meeting is on Tuesday."))
        assertFalse(doc.truncated)
    }
    @Test fun fictionBookKeepsEveryBodyIncludingNotesAndInlineCopyText() {
        val doc = parse("""<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"
                xmlns:l="http://www.w3.org/1999/xlink">
            <body><section><title><p>Main text</p></title>
                <annotation><p>Section introduction.</p></annotation>
                <p>Un<emphasis>broken</emphasis> &amp; <a l:href="#note-1" type="note">1</a> 😀 </p>
                <poem><stanza><v>First <strong>line</strong></v><v>Second line</v></stanza></poem>
            </section></body>
            <body name="notes"><section id="note-1"><title><p>1</p></title>
                <p>Note <emphasis>detail</emphasis>.</p></section></body>
            </FictionBook>""".trimIndent(), "bodies.fb2")
        assertEquals("Main text\nSection introduction.\nUnbroken & 1 😀 \nFirst line\nSecond line\n1\nNote detail.", doc.toPlainText())
        assertEquals(listOf("heading", "paragraph", "paragraph", "paragraph", "paragraph", "heading", "paragraph"),
            doc.sections.single().blocks.map { it.kind })
        val json = doc.toJson()
        assertTrue(json.contains("Unbroken & 1 😀 "))
        assertTrue(json.contains("Note detail."))
        assertFalse(doc.truncated)
    }
    @Test(expected = Exception::class) fun fictionBookRejectsDoctype() { parse("<!DOCTYPE FictionBook><FictionBook/>", "book.fb2") }
    @Test fun fictionBookHonoursBomWithoutReinterpretingEncodingDeclaration() {
        val text = "<?xml version='1.0' encoding='UTF-16'?><FictionBook><body><section><p>Unicode क्षि</p></section></body></FictionBook>"
        val file = File.createTempFile("alldoc-fb2-", ".fb2", File("build/tmp/core-tests").also { it.mkdirs() })
        try {
            file.writeBytes(byteArrayOf(0xff.toByte(), 0xfe.toByte()) + text.toByteArray(Charsets.UTF_16LE))
            assertEquals("Unicode क्षि", DocumentParser.parse(file).toPlainText())
        } finally { file.delete() }
    }
    @Test fun metadataCapsPreserveUnicodeAndReportOmittedTitles() {
        assertEquals("", "😀".takeScalarSafe(0))
        assertEquals("", "😀".takeScalarSafe(1))
        assertEquals("😀", "😀".takeScalarSafe(2))
        for (limit in listOf(120, 200, 256)) {
            val prefix = "x".repeat(limit - 1)
            assertEquals(prefix, (prefix + "😀 tail").takeScalarSafe(limit))
            val exact = "x".repeat(limit - 2) + "😀"
            assertEquals(exact, (exact + " tail").takeScalarSafe(limit))
        }
    }
    @Test(expected = CancellationException::class) fun cancellationStopsBeforeInput() { DocumentParser.parse(File("missing"), cancel = { true }) }
    @Test fun truncatedExportCannotBeConfusedWithFullText() { assertTrue(Document("text", truncated = true).toPlainText().contains("excerpt", true)) }
}

class NativeDocumentTest {
    @org.junit.Before fun requireNativeHostOptIn() {
        org.junit.Assume.assumeTrue("Native host tests require explicit opt-in",
            java.lang.Boolean.getBoolean("alldoc.nativeHostTests"))
    }
    private fun native(bytes: ByteArray, name: String): Document {
        org.junit.Assume.assumeTrue(NativeDocuments.isAvailable())
        return NativeDocuments.preview(bytes, name, null)
    }
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bytes).use { output ->
            entries.forEach { (name, text) -> output.putNextEntry(java.util.zip.ZipEntry(name)); output.write(text.toByteArray()); output.closeEntry() }
        }
        return bytes.toByteArray()
    }
    @Test fun nativeCellExportsKeepLeadingAndEmptyParagraphs() {
        val word = "<document><body><tbl><tr><tc><p/><p><r><t>value</t></r></p><p/><p/></tc><tc><p/><p/></tc><tc><p><r><t>next</t></r></p></tc></tr></tbl></body></document>"
        val ods = "<document><body><spreadsheet><table name='Sheet'><table-row><table-cell><p/><p>value</p><p/><p/></table-cell><table-cell><p/><p/></table-cell><table-cell><p>next</p></table-cell></table-row></table></spreadsheet></body></document>"
        for ((bytes, name, title) in listOf(
            Triple(zip("word/document.xml" to word), "cells.docx", "Document"),
            Triple(zip("content.xml" to ods), "cells.ods", "Sheet"))) {
            val doc = native(bytes, name)
            assertEquals(listOf("\nvalue\n\n", "\n", "next"), doc.sections.single().blocks.map { it.text })
            assertEquals("$title\n\nvalue\n\n\t\n\tnext", doc.toPlainText())
            assertTrue(doc.toJson().contains("\"text\":\"\\nvalue\\n\\n\""))
            assertTrue(doc.toJson().contains("\"text\":\"\\n\""))
            assertFalse(doc.truncated)
        }
    }
    @Test fun wordBodyAndUnicodeAreReadThroughJni() {
        val bytes = zip("word/document.xml" to "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:body><w:p><w:r><w:t>Hello क्षि 😀</w:t></w:r></w:p></w:body></w:document>")
        assertTrue(native(bytes, "sample.docx").toPlainText().contains("Hello क्षि 😀"))
    }
    @Test fun openDocumentKeepsParagraphs() {
        val bytes = zip("content.xml" to "<office:document-content xmlns:office='urn:oasis:names:tc:opendocument:xmlns:office:1.0' xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0'><office:body><office:text><text:p>Open document</text:p></office:text></office:body></office:document-content>")
        assertTrue(native(bytes, "sample.odt").toPlainText().contains("Open document"))
    }
    @Test fun openDocumentInlineTextBoxesKeepSurroundingTextInExports() {
        val body = "<text:p>Before<draw:frame text:anchor-type='as-char'><draw:text-box><text:p>Box first</text:p><text:p/><text:p>Box second</text:p></draw:text-box></draw:frame>After</text:p><text:p>Last</text:p>"
        val xml = "<office:document-content xmlns:office='urn:oasis:names:tc:opendocument:xmlns:office:1.0' xmlns:draw='urn:oasis:names:tc:opendocument:xmlns:drawing:1.0' xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0'><office:body><office:text>$body</office:text></office:body></office:document-content>"
        for ((bytes, name) in listOf(zip("content.xml" to xml) to "textbox.odt",
            xml.replace("office:document-content", "office:document").toByteArray() to "textbox.fodt")) {
            val doc = native(bytes, name)
            assertEquals(listOf("Before\nBox first\n\nBox second\nAfter", "Last"), doc.sections.single().blocks.map { it.text })
            assertEquals("Document\nBefore\nBox first\n\nBox second\nAfter\nLast", doc.toPlainText())
            assertTrue(doc.toJson().contains("\"text\":\"Before\\nBox first\\n\\nBox second\\nAfter\""))
            assertFalse(doc.truncated)
        }
    }
    @Test fun openDocumentProseAndExplicitSpacingStayDistinctInExports() {
        val body = "<text:p>  Alpha\n <text:span> beta </text:span>  gamma  </text:p>" +
            "<text:p><text:s text:c='2'/>A<text:s/> <text:span>B</text:span><text:tab/>C<text:line-break/>D<text:s text:c='2'/></text:p>" +
            "<text:p> &#160; <text:span>X</text:span> &#160; </text:p>"
        val xml = "<office:document-content xmlns:office='urn:oasis:names:tc:opendocument:xmlns:office:1.0' xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0'><office:body><office:text>$body</office:text></office:body></office:document-content>"
        val expected = listOf("Alpha beta gamma", "  A  B\tC\nD  ", "\u00a0 X \u00a0")
        for ((bytes, name) in listOf(zip("content.xml" to xml) to "spaces.odt",
            xml.replace("office:document-content", "office:document").toByteArray() to "spaces.fodt")) {
            val doc = native(bytes, name)
            assertEquals(expected, doc.sections.single().blocks.map { it.text })
            assertEquals("Document\n" + expected.joinToString("\n"), doc.toPlainText())
            expected.forEach { value -> assertTrue(doc.toJson().contains("\"text\":" + buildString { jsonString(value) })) }
            assertFalse(doc.truncated)
        }
    }
    @Test fun openDocumentDrawingExposesPageText() {
        val bytes = zip("content.xml" to "<office:document-content xmlns:office='urn:oasis:names:tc:opendocument:xmlns:office:1.0' xmlns:draw='urn:oasis:names:tc:opendocument:xmlns:drawing:1.0' xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0'><office:body><office:drawing><draw:page draw:name='Page'><text:p>Diagram label</text:p></draw:page></office:drawing></office:body></office:document-content>")
        val doc = native(bytes, "sample.odg")
        assertEquals("ODG", doc.format)
        assertTrue(doc.toPlainText().contains("Diagram label"))
    }
    @Test fun flatOpenDocumentAllowsLeadingXmlWhitespace() {
        val bodies = listOf(
            "fodt" to "<office:text><text:p>Words</text:p></office:text>",
            "fods" to "<office:spreadsheet><table:table><table:table-row><table:table-cell office:value-type='string'><text:p>Words</text:p></table:table-cell></table:table-row></table:table></office:spreadsheet>",
            "fodp" to "<office:presentation><draw:page><text:p>Words</text:p></draw:page></office:presentation>",
            "fodg" to "<office:drawing><draw:page><text:p>Words</text:p></draw:page></office:drawing>")
        for ((extension, body) in bodies) {
            val xml = "<office:document xmlns:office='urn:oasis:names:tc:opendocument:xmlns:office:1.0' xmlns:text='urn:oasis:names:tc:opendocument:xmlns:text:1.0' xmlns:table='urn:oasis:names:tc:opendocument:xmlns:table:1.0' xmlns:draw='urn:oasis:names:tc:opendocument:xmlns:drawing:1.0'><office:body>$body</office:body></office:document>"
            for (prefix in listOf("", "\n \t\r", "\uFEFF", "\uFEFF\n ")) {
                val document = native((prefix + xml).toByteArray(), "sample.$extension")
                assertTrue(document.toPlainText().contains("Words"))
                assertFalse(document.truncated)
            }
        }
    }
    @Test fun wordBlockLimitMarksOmittedEmptyParagraphs() {
        val paragraph = "<w:p><w:r><w:t>Words</w:t></w:r></w:p>"
        for ((tail, truncated) in listOf("" to false, "<w:p/>" to true, paragraph to true)) {
            val xml = "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:body>" +
                paragraph.repeat(4096) + tail + "</w:body></w:document>"
            val document = native(zip("word/document.xml" to xml), "sample.docx")
            assertEquals(4096, document.sections.single().blocks.size)
            assertEquals(truncated, document.truncated)
        }
    }
    @Test fun rtfRowsRetainFinalEmptyCellsAndAuthoredTabsInExports() {
        val doc = native("""{\rtf1 A\cell\cell\row\cell\cell\row B\tab\cell\row}""".toByteArray(), "cells.rtf")
        assertEquals(listOf("A\t", "\t", "B\t"), doc.sections.single().blocks.map { it.text })
        assertEquals("Document\nA\t\n\t\nB\t", doc.toPlainText())
        assertTrue(doc.toJson().contains("\"text\":\"A\\t\""))
        assertTrue(doc.toJson().contains("\"text\":\"\\t\""))
        assertFalse(doc.truncated)
    }
    @Test fun epubListOrdinalsSurvivePackageParsingAndExports() {
        val doc = native(zip(
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            "OPS/package.opf" to """<package xmlns="http://www.idpf.org/2007/opf"><manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="chapter"/></spine></package>""",
            "OPS/chapter.xhtml" to """<html xmlns="http://www.w3.org/1999/xhtml"><body><ol start="7"><li><p>First</p></li><li value="20"><p>Second</p></li></ol></body></html>"""
        ), "lists.epub")
        assertEquals(listOf("7. First", "20. Second"), doc.sections.single().blocks.map { it.text })
        assertEquals("Chapter 1\n7. First\n20. Second", doc.toPlainText())
        assertTrue(doc.toJson().contains("\"text\":\"7. First\""))
        assertTrue(doc.toJson().contains("\"text\":\"20. Second\""))
        assertFalse(doc.truncated)
    }
    @Test fun rtfSectionBreaksKeepExportedParagraphsSeparate() {
        val doc = native("""{\rtf1 First\sect Second\par Third}""".toByteArray(), "sections.rtf")
        assertEquals(listOf("First", "Second", "Third"), doc.sections.single().blocks.map { it.text })
        assertEquals("Document\nFirst\nSecond\nThird", doc.toPlainText())
        assertFalse(doc.truncated)
    }
    @Test fun rtfFirstPageRunningTextIsOmittedFromExports() {
        val source = """{\rtf1\ansi\titlepg{\headerf First header\par}{\footerf First footer\par}Body\par}"""
        val doc = native(source.toByteArray(), "first-page.rtf")
        assertEquals(listOf("Body"), doc.sections.single().blocks.map { it.text })
        assertEquals("Document\nBody", doc.toPlainText())
        assertFalse(doc.toJson().contains("First header"))
        assertFalse(doc.toJson().contains("First footer"))
        assertTrue(doc.warnings.any { it.contains("headers, footers") })
    }
    @Test fun rtfUnicodeWorks() { assertTrue(native("{\\rtf1\\ansi Hello \\u233?}".toByteArray(), "sample.rtf").toPlainText().contains("Hello é")) }
    @Test fun rtfEmphasisPreservesSemanticExportsAndSupplementaryOffsets() {
        val styled = native("""{\rtf1 A{\b B{\i \u-10179?\u-8704?}}C\par\i tail}""".toByteArray(), "mixed.rtf")
        val plain = native("""{\rtf1 AB\u-10179?\u-8704?C\par tail}""".toByteArray(), "plain.rtf")
        assertEquals("Document\nAB😀C\ntail", styled.toPlainText())
        assertEquals(plain.toPlainText(), styled.toPlainText())
        assertEquals(plain.toJson(), styled.toJson())
        val blocks = styled.sections.single().blocks
        assertEquals(listOf(InlineTextStyle(1, 2, bold = true), InlineTextStyle(2, 4, bold = true, italic = true)), blocks[0].styles)
        assertEquals(listOf(InlineTextStyle(0, 4, italic = true)), blocks[1].styles)
    }
    @Test fun malformedInputIsAnError() {
        org.junit.Assume.assumeTrue(NativeDocuments.isAvailable())
        try { native(byteArrayOf(0x50, 0x4b, 0x03, 0x04), "broken.docx"); fail("Malformed archive succeeded") }
        catch (expected: NativeDocuments.PreviewException) { assertEquals("MALFORMED", expected.code) }
    }
    @Test fun unsafePackageNamesAreRejected() {
        org.junit.Assume.assumeTrue(NativeDocuments.isAvailable())
        try { native(zip("../word/document.xml" to "text"), "broken.docx"); fail("Unsafe package succeeded") }
        catch (expected: NativeDocuments.PreviewException) { assertTrue(expected.code in setOf("MALFORMED", "UNSUPPORTED")) }
    }
}
