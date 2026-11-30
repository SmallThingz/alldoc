package app.smallthingz.alldoc.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class FormatScopeTest {
    private val removed = "html htm xhtml vcf vcard ics ifb ical txt log".split(' ')
    private val removedMimes = listOf("text/html", "application/xhtml+xml", "text/vcard", "text/x-vcard", "text/calendar")

    @Test fun pdfThroughEpubAndEveryOpenDocumentAliasRemainRegistered() {
        val expected = mapOf(
            "pdf" to "pdf",
            "word" to "docx docm dotx dotm doc",
            "spreadsheet" to "xlsx xlsm xltx xltm xls",
            "presentation" to "pptx pptm ppsx ppsm potx potm ppt pps pot",
            "opendocument" to "odt ott odm oth ods ots odp otp odg otg fodt fods fodp fodg",
            "rtf" to "rtf", "epub" to "epub",
            "fictionbook" to "fb2", "markdown" to "md markdown", "tex" to "tex",
            "mermaid" to "mmd mermaid", "graphviz" to "dot gv", "iwork" to "pages numbers key",
        )
        assertEquals(expected.keys, DocumentFormats.all.map { it.id }.toSet())
        for ((family, names) in expected) {
            assertEquals(family, names.split(' ').toSet(), DocumentFormats.all.single { it.id == family }.extensions)
            for (extension in names.split(' ')) {
                val name = "Retained.$extension"
                val mime = requireNotNull(DocumentFormats.mimeType(name))
                assertEquals(family, DocumentFormats.find(name)?.id)
                assertTrue(name, DocumentProbe.supportedRecord(name, mime))
                assertTrue(name, DocumentProbe.supportedHistory(name, mime))
                assertTrue(mime, mime in DocumentFormats.intentMimeTypes)
                assertTrue(mime, mime in DocumentFormats.pickerMimeTypes)
            }
        }
        assertEquals("document.doc", DocumentFormats.routingName("template.dot", "application/msword"))
    }

    @Test fun removedNamesCannotBeRestoredByMimeSignaturesOrStaleMetadata() {
        for (extension in removed) for (mime in listOf(null, "text/plain", "text/markdown", "application/pdf")) {
            val name = "Old.${extension.uppercase()}"
            assertNull(DocumentFormats.find(name))
            assertNull(DocumentFormats.mimeType(name))
            assertFalse(DocumentProbe.supportedRecord(name, mime))
            assertFalse(DocumentProbe.supportedHistory(name, mime))
            for (detected in listOf(DocumentProbe.Identification("text/plain"),
                DocumentProbe.Identification("application/pdf"), DocumentProbe.Identification("application/x-ole-storage"),
                DocumentProbe.Identification(null, true))) {
                assertNull("$name / $mime / $detected", DocumentProbe.documentName(name, mime, detected))
                assertNull("$name / $mime / $detected", DocumentProbe.openingName(name, mime, detected))
            }
        }
        for (mime in removedMimes) {
            assertFalse(mime in DocumentFormats.intentMimeTypes)
            assertFalse(mime in DocumentFormats.pickerMimeTypes)
            val hint = " ${mime.uppercase()}; charset=UTF-8 "
            for (name in listOf("opaque", "renamed.md", "renamed.tex")) {
                assertFalse(DocumentProbe.supportedRecord(name, hint))
                assertFalse(DocumentProbe.supportedHistory(name, hint))
                assertNull(DocumentProbe.openingName(name, hint, DocumentProbe.identify("Readable text".toByteArray())))
                // A provider MIME is a hint: a verified supported signature still wins.
                assertEquals("document.pdf", DocumentProbe.openingName(name, hint, DocumentProbe.identify("%PDF-1.7".toByteArray())))
            }
        }
    }

    @Test fun removedSignaturesCannotFallBackToMarkdownTexOrOtherSupportedNames() {
        val bodies = listOf("<!doctype html><html><body>Removed</body></html>",
            "<!-- lead --><HTML><body>Removed</body></HTML>",
            "<?xml version=\"1.0\"?><!-- lead --><html xmlns=\"http://www.w3.org/1999/xhtml\"/>",
            "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Removed\r\nEND:VCARD",
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR")
        val encodings = listOf("UTF-8" to byteArrayOf(), "UTF-16LE" to byteArrayOf(-1, -2),
            "UTF-32BE" to byteArrayOf(0, 0, -2, -1))
        for (body in bodies) for ((charset, bom) in encodings) {
            val bytes = bom + body.toByteArray(java.nio.charset.Charset.forName(charset))
            val detected = DocumentProbe.identify(bytes)
            assertTrue(DocumentFormats.excludedMime(detected.mime))
            assertTrue(DocumentProbe.excludedContent(bytes, false))
            for (name in listOf("renamed.md", "renamed.tex", "renamed.pdf", "opaque")) {
                assertNull(DocumentProbe.documentName(name, "text/markdown", detected))
                assertNull(DocumentProbe.openingName(name, "application/pdf", detected))
                val file = File.createTempFile("scope-", ".fixture")
                try {
                    file.writeBytes(bytes)
                    assertThrows(IOException::class.java) { DocumentParser.parse(file, name, "text/markdown") }
                    assertArrayEquals(bytes, file.readBytes())
                } finally { file.delete() }
            }
        }
    }

    @Test fun epubEmbeddedXhtmlAndRetainedMarkupDoNotBecomeStandaloneHtml() {
        val bytes = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                for ((name, content) in listOf("META-INF/container.xml" to "<container/>",
                    "chapter.xhtml" to "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>Chapter</body></html>")) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
        val detected = DocumentProbe.identify(bytes)
        assertEquals("application/epub+zip", detected.mime)
        assertEquals("document.epub", DocumentProbe.openingName("book.epub", null, detected))
        assertFalse(DocumentProbe.excludedContent(bytes, false))
        for ((name, source) in listOf("book.fb2" to "<FictionBook><body><section><p>Kept</p></section></body></FictionBook>",
            "guide.md" to "# Kept\n\n<span hidden>Omitted</span>Visible")) {
            val file = File.createTempFile("retained-", ".fixture")
            try {
                file.writeText(source)
                val document = DocumentParser.parse(file, name)
                assertTrue(document.toPlainText().contains("Kept"))
                assertFalse(document.toPlainText().contains("Omitted"))
            } finally { file.delete() }
        }
    }
}
