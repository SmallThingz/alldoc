package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.text.Spanned
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.InlineTextStyle
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.ReflowEncodedImage
import app.smallthingz.alldoc.core.ReflowImageKind
import app.smallthingz.alldoc.core.ReflowPicture
import app.smallthingz.alldoc.core.Section
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextSessionPlainExportTest {
    private val content = TextSession::class.java.getDeclaredField("content").apply { isAccessible = true }
    private val reading = TextSession::class.java.getDeclaredField("readingContent").apply { isAccessible = true }

    @Test fun styledExportSharesTheOpeningSnapshotUntilTheFirstSuccessfulTextRead() {
        val signal = CancellationSignal()
        val canceled = CancellationSignal().apply { cancel() }
        val expected = "[Document excerpt: remaining content omitted.]\n\n  Chapter  \n H🌱\n\n\tend \n\n\nEnd\n"
        for (format in listOf("ePuB", "RTF")) {
            val blocks = mutableListOf(Block("heading", " H🌱\n", level = 2, styles = listOf(InlineTextStyle(1, 2, bold = true))),
                Block("paragraph", "\tend "))
            val sections = mutableListOf(Section("  Chapter  ", blocks = blocks), Section("  "),
                Section("End", blocks = listOf(Block("paragraph", ""))))
            val document = Document(format, truncated = true, sections = sections)
            assertEquals(expected, document.toPlainText())
            if (format == "ePuB") assertEquals(expected, epubReadingContent(document).toString())
            val session = TextSession("example", "application/octet-stream", document, signal)
            session.use {
                val snapshot = reading.get(session)
                assertTrue(snapshot is Spanned)
                assertSame(snapshot, content.get(session))
                assertTrue(session.info.textAvailable && session.info.supportsPageText)
                blocks.clear()
                sections.clear()
                assertEquals(expected, session.bodyText(signal))
                val highSurrogate = expected.indexOf("🌱")
                assertEquals(expected.substring(0, highSurrogate), session.bodyTextPrefix(highSurrogate + 1, signal))
                assertThrows(OperationCanceledException::class.java) { session.text(canceled) }
                assertSame(snapshot, content.get(session))

                val pool = Executors.newFixedThreadPool(2)
                val start = CyclicBarrier(2)
                val read = Callable { start.await(); session.text(signal) }
                val results = try {
                    pool.invokeAll(listOf(read, read)).map { it.get() }
                } finally { pool.shutdownNow() }
                assertEquals(expected, results.first())
                assertSame(results.first(), results.last())
                assertSame(results.first(), content.get(session))
                assertSame(results.first(), session.text(signal))
                assertSame(snapshot, reading.get(session))
                assertThrows(OperationCanceledException::class.java) { session.text(canceled) }
            }
            assertThrows(IllegalStateException::class.java) { session.text(signal) }
        }
    }

    @Test fun cellAndMarkdownExportsKeepTheirOwnOpeningTextAndAvailability() {
        val signal = CancellationSignal()
        fun check(blocks: List<Block>, body: String, export: String, markdown: MarkdownDocument? = null) {
            for (format in listOf("EPUB", "RTF")) {
                val rows = blocks.map { it.copy(styles = listOf(InlineTextStyle(0, it.text.length, italic = true))) }.toMutableList()
                val document = Document(format, sections = listOf(Section("", blocks = rows)), markdown = markdown)
                assertEquals(export, document.toPlainText())
                TextSession("table", "application/octet-stream", document, signal).use { session ->
                    val atOpen = content.get(session)
                    assertEquals(export, atOpen)
                    assertTrue(reading.get(session) is Spanned)
                    rows.clear()
                    assertEquals(body, session.bodyText(signal))
                    assertEquals(export.isNotEmpty(), session.info.textAvailable)
                    assertEquals(export.isNotEmpty(), session.info.supportsPageText)
                    assertSame(atOpen, session.text(signal))
                }
            }
        }
        check(listOf(Block("cell", "", 2, 4)), "", "R3C5: ")
        check(listOf(Block("cell", "A", 0, 0), Block("cell", "B", 0, 1), Block("cell", "C", 1, 0)),
            "A\nB\nC", "A\tB\nC")
        check(listOf(Block("cell", "A", 2, 4), Block("cell", "B", 3, 1)), "A\nB", "R3C5: A\nR4C2: B")
        check(listOf(Block("heading", "visible")), "visible", "", MarkdownDocument(emptyList(), ""))
        check(listOf(Block("heading", "visible")), "visible", "[Document excerpt: remaining content omitted.]\n\nexport",
            MarkdownDocument.parse("**export**", truncated = true))
    }

    @Test fun pictureOnlyRtfKeepsPlainExportDeferredThroughPagination() {
        val signal = CancellationSignal()
        val image = ReflowEncodedImage(ReflowImageKind.PNG, 1, 1, ByteArray(0))
        val document = Document("RTF", sections = listOf(Section("", blocks = listOf(Block("paragraph", "Before"),
            Block("paragraph", "After")))), reflowPictures = listOf(ReflowPicture(0, 1, 1, image)))
        var decodes = 0
        TextSession("picture.rtf", "application/rtf", document, signal) {
            decodes++
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }.use { session ->
            val snapshot = reading.get(session)
            assertTrue(snapshot is Spanned)
            assertEquals(0, decodes)
            assertEquals("Before\nAfter", session.pageText(0, signal).text)
            assertEquals(1, decodes)
            assertSame(snapshot, content.get(session))
            assertEquals("Before\nAfter", session.text(signal))
            assertSame(content.get(session), session.text(signal))
        }
    }

    @Test fun emptyStyledTextPlainFormatsAndNamedSlidesKeepTheirAvailability() {
        val signal = CancellationSignal()
        TextSession("empty.epub", "application/epub+zip", Document("EPUB", sections = listOf(Section("  "))), signal).use {
            assertSame(reading.get(it), content.get(it))
            assertFalse(it.info.textAvailable)
            assertFalse(it.info.supportsPageText)
            assertEquals("", it.text(signal))
        }
        for (format in listOf("RTF", "fb2", "ODT", "DOCX")) {
            val document = Document(format, sections = listOf(Section("", blocks = listOf(Block("heading", "  ", level = 1)))))
            TextSession("blank", "application/octet-stream", document, signal).use {
                val atOpen = content.get(it)
                assertEquals("  ", atOpen)
                assertTrue(it.info.textAvailable && it.info.supportsPageText)
                assertSame(atOpen, it.text(signal))
            }
        }
        val blocks = mutableListOf<Block>()
        val slides = Document("ODP", sections = listOf(Section("Named", kind = "slide", blocks = blocks)))
        TextSession("slides.odp", "application/vnd.oasis.opendocument.presentation", slides, signal).use {
            assertTrue(it.info.textAvailable && it.info.supportsOutline)
            assertFalse(it.info.supportsPageText)
            assertEquals("", it.bodyText(signal))
            assertEquals("Named", it.text(signal))
            blocks += Block("paragraph", "later")
            assertEquals("Named\nlater", it.text(signal))
            assertEquals("", it.bodyText(signal))
        }
    }
}
