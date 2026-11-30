package app.smallthingz.alldoc.engine

import android.content.Intent
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.DocumentFormats
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentAdmissionTest {
    @Test fun standaloneDiagramsAreAdmittedAndCloseTheirDescriptors() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtures = listOf(
            "graph.dot" to Triple("text/vnd.graphviz", "graphviz", "digraph G { a -> b }".toByteArray()),
            "graph.mmd" to Triple("text/vnd.mermaid", "mermaid", "flowchart LR\nA --> B".toByteArray()))
        for ((name, fixture) in fixtures) {
            val (mime, format, bytes) = fixture
            val file = File.createTempFile("supported-", ".fixture", context.cacheDir).apply { writeBytes(bytes) }
            try {
                val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val handle = descriptor.fileDescriptor
                DocumentEngine.open(context, descriptor, name, mime, CancellationSignal()).use { session ->
                    assertEquals("$name must retain its document MIME", mime, session.info.mimeType)
                    assertEquals("$name must select the expected reader", format, session.info.format)
                    val signal = CancellationSignal()
                    val text = session.text(signal)
                    assertEquals("$name must retain its complete source text", bytes.toString(Charsets.UTF_8), text)
                    if (format == "graphviz" || format == "mermaid") {
                        assertEquals("Diagram admission must select its page reader", "DIAGRAM", session.info.fidelity)
                        assertEquals(1, session.pageCount(CancellationSignal()))
                    }
                }
                assertFalse("Successful admission consumes its descriptor", handle.valid())
                assertArrayEquals("Admission must preserve source bytes", bytes, file.readBytes())
            } finally { file.delete() }
        }
    }

    @Test fun emptyCalendarIsRejectedAndClosesItsDescriptor() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = "BEGIN:VCALENDAR\nEND:VCALENDAR".toByteArray()
        val file = File.createTempFile("empty-calendar-", ".fixture", context.cacheDir).apply { writeBytes(bytes) }
        try {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val handle = descriptor.fileDescriptor
            val failure = assertThrows(IOException::class.java) {
                DocumentEngine.open(context, descriptor, "event.ics", "text/calendar", CancellationSignal()).use { }
            }
            assertEquals("This file type is not supported.", failure.message)
            assertFalse("Empty-content rejection consumes its descriptor", handle.valid())
            assertArrayEquals("Empty-content rejection must preserve source bytes", bytes, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun standaloneNonDocumentsAreRejectedAndCloseTheirDescriptors() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val picker = ActivityResultContracts.OpenDocument().createIntent(context, DocumentFormats.pickerMimeTypes)
        assertTrue("Named XML documents must be selectable with either generic XML MIME",
            picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty().toList().containsAll(listOf("application/xml", "text/xml")))
        assertFalse("The picker carrier must not advertise generic XML support", "text/xml" in DocumentFormats.intentMimeTypes)
        for ((asset, mime) in listOf(
            "examples/office/office-guide.fodt" to "application/vnd.oasis.opendocument.text-flat-xml",
            "examples/text/coastal-story.fb2" to "application/x-fictionbook+xml")) {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            val file = File.createTempFile("xml-carrier-", ".fixture", context.cacheDir).apply { writeBytes(bytes) }
            try {
                val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val handle = descriptor.fileDescriptor
                DocumentEngine.open(context, descriptor, asset.substringAfterLast('/'), "text/xml", CancellationSignal()).use { session ->
                    assertEquals("Carrier MIME must resolve to the document type", mime, session.info.mimeType)
                    val signal = CancellationSignal()
                    val text = session.text(signal)
                    assertTrue("The supported document must retain extractable content", text.isNotBlank())
                    val page = requireNotNull(session.pageText(0, signal))
                    fun wordHeight(word: String): Float = page.boxes.first {
                        page.text.substring(it.start, it.end) == word
                    }.let { it.bottom - it.top }
                    if (mime == "application/x-fictionbook+xml") {
                        assertEquals(text, session.bodyText(signal))
                        assertEquals(text, page.text)
                        assertTrue("The authored book title is larger than the chapter title", wordHeight("AllDoc") > wordHeight("North"))
                        assertTrue("The chapter title is larger than the prose", wordHeight("North") > wordHeight("The"))
                    } else {
                        assertEquals("ODT", session.info.format)
                        assertEquals(2, session.pageCount(signal))
                        val second = requireNotNull(session.pageText(1, signal))
                        assertTrue(second.text.startsWith("Second page\n"))
                        val body = session.bodyText(signal)
                        assertEquals(body, page.text + second.text)
                        assertTrue(text.startsWith(body + "\n\nNotes\n"))
                        assertTrue(text.endsWith("Example review comment."))
                        assertTrue("The OpenDocument heading is larger than the prose", wordHeight("AllDoc") > wordHeight("Five"))
                    }
                }
                assertFalse("Successful admission also consumes its descriptor", handle.valid())
                assertArrayEquals("Reading through a carrier must preserve source bytes", bytes, file.readBytes())
            } finally { file.delete() }
        }
        val fixtures = linkedMapOf(
            "fake.doc" to ("application/msword" to "Not a Word document".toByteArray()),
            "main.kt" to ("text/x-kotlin" to "fun main() = Unit".toByteArray()),
            "data.json" to ("application/json" to "{\"value\":1}".toByteArray()),
            "table.csv" to ("text/csv" to "name,value\nitem,1".toByteArray()),
            "data.xml" to ("application/xml" to "<objects><item/></objects>".toByteArray()),
            "data-text.xml" to ("text/xml" to "<?xml version=\"1.0\"?><objects><item/></objects>".toByteArray()),
            "mail.eml" to ("message/rfc822" to "Subject: Note\nContent-Type: text/plain\n\nMessage".toByteArray()),
            "certificate.pem" to ("application/x-pem-file" to "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----".toByteArray()),
            "scene.obj" to ("model/obj" to "v 0 0 0".toByteArray()),
            "picture.svg" to ("image/svg+xml" to "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"4\"/>".toByteArray()))
        val image = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
        try {
            fixtures["picture.png"] = "image/png" to ByteArrayOutputStream().also {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }.toByteArray()
        } finally { image.recycle() }
        for ((name, mime) in listOf("sample.psd" to "image/vnd.adobe.photoshop", "sample.tiff" to "image/tiff"))
            fixtures[name] = mime to instrumentation.context.assets.open("office/$name").use { it.readBytes() }
        for (name in listOf("notes.txt", "mail.eml", "picture.png")) {
            val payload = if (name == "notes.txt") "Ordinary text".toByteArray() else fixtures.getValue(name).second
            val archive = ByteArrayOutputStream().also { output ->
                ZipOutputStream(output).use { zip ->
                    for ((entry, bytes) in listOf("padding" to ByteArray(512 * 1024), name to payload)) {
                        zip.putNextEntry(ZipEntry(entry)); zip.write(bytes); zip.closeEntry()
                    }
                }
            }.toByteArray()
            fixtures["$name.zip"] = "application/zip" to archive
        }
        for ((name, fixture) in fixtures) {
            val file = File.createTempFile("unsupported-", ".fixture", context.cacheDir).apply { writeBytes(fixture.second) }
            try {
                val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val handle = descriptor.fileDescriptor
                assertThrows("$name must not open as a document", IOException::class.java) {
                    DocumentEngine.open(context, descriptor, name, fixture.first, CancellationSignal()).use { }
                }
                assertFalse("Failed admission consumes its descriptor", handle.valid())
                assertArrayEquals("Failure must not modify the source", fixture.second, file.readBytes())
            } finally { file.delete() }
        }
    }
}
