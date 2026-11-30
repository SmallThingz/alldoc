package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.StringWriter
import java.io.Writer
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android shaping/rendering; every fixture and derived file belongs to this test alone. */
@RunWith(AndroidJUnit4::class)
class PlainTextSessionTest {
    @Test fun completeTailAndCyclicSearchBeyondOldPrefix() {
        val marker = "UniqueTailNeedle"
        val expected = marker + "\n" + "abcdefghij ".repeat(60_000) + "\n" + marker +
            "\n" + "klmnopqrst ".repeat(60_000) + "\n" + marker
        val offsets = buildList {
            var from = 0
            while (true) {
                val next = expected.indexOf(marker, from)
                if (next < 0) break
                add(next)
                from = next + marker.length
            }
        }
        assertEquals(3, offsets.size)
        assertTrue(offsets[1] > 512 * 1024)
        withSource(expected.toByteArray(Charsets.UTF_8)) { snapshot ->
            PlainTextSession.open(snapshot, "complete.txt", CancellationSignal()).use { session ->
                assertTrue(session.info.windowedText)
                assertTrue(session.info.supportsPageSearch)
                assertEquals("COMPLETE_TEXT", session.info.fidelity)
                assertTrue(session.info.warnings.isEmpty())
                val count = session.pageCount(CancellationSignal())
                assertTrue(count > 1)
                val last = session.pageText(count - 1, CancellationSignal())
                assertTrue(last.complete)
                assertTrue(last.text.endsWith(marker))
                for (ordinal in listOf(0L, 1L, 2L, -1L, 3L)) {
                    val result = session.findText(marker.lowercase(), ordinal, CancellationSignal())
                    val selectedOrdinal = Math.floorMod(ordinal, 3L)
                    val selected = requireNotNull(result.selected)
                    assertEquals(3L, result.totalCount)
                    assertEquals(selectedOrdinal, result.selectedOrdinal)
                    assertEquals(offsets[selectedOrdinal.toInt()].toLong(), selected.sourceStart)
                    assertEquals(selected.sourceStart + marker.length, selected.sourceEnd)
                    val page = session.pageText(selected.page, CancellationSignal())
                    val fragment = page.text.substring(selected.start, selected.end)
                    assertTrue("Selected geometry belongs to the actual match", marker.contains(fragment))
                    assertTrue(fragment.isNotEmpty())
                    assertTrue((page.glyphs + page.boxes).any {
                        it.start < selected.end && it.end > selected.start
                    })
                }
            }
            assertArrayEquals(expected.toByteArray(Charsets.UTF_8), snapshot.readBytes())
        }
    }

    @Test fun equivalentCaseEditsReuseCompletedIndexWhileDifferentQueriesReplaceIt() {
        val text = "Needle head\n" + "unmatched payload ".repeat(40_000) + "NEEDLE tail\nOther result"
        withSource(text.toByteArray()) { snapshot ->
            PlainTextSession.open(snapshot, "case-edits.txt", CancellationSignal()).use { session ->
                fun checkpoint() = requireNotNull(snapshot.parentFile).listFiles()!!.single {
                    it.name.startsWith("alldoc-text-search-")
                }
                val first = session.findText("needle", 0, CancellationSignal())
                assertEquals(2L, first.totalCount)
                assertEquals(0L, requireNotNull(first.selected).sourceStart)
                val originalIndex = checkpoint()
                val originalBytes = originalIndex.readBytes()
                for ((query, ordinal) in listOf("NEEDLE" to 1L, "nEeDlE" to 0L, "needle" to -1L)) {
                    val result = session.findText(query, ordinal, CancellationSignal())
                    val expected = if (ordinal == 0L) 0 else text.lastIndexOf("NEEDLE")
                    assertEquals(2L, result.totalCount)
                    val match = requireNotNull(result.selected)
                    assertEquals(expected.toLong(), match.sourceStart)
                    assertEquals(expected + 6L, match.sourceEnd)
                    assertEquals("Equivalent edits must reuse the actual completed checkpoint file", originalIndex, checkpoint())
                    assertArrayEquals(originalBytes, originalIndex.readBytes())
                }
                val different = session.findText("other", 0, CancellationSignal())
                assertEquals(1L, different.totalCount)
                assertEquals(text.indexOf("Other").toLong(), requireNotNull(different.selected).sourceStart)
                assertNotEquals("A different literal must build its own checkpoint index", originalIndex, checkpoint())
                assertFalse("The replaced query index remains owned until successful replacement, then is retired", originalIndex.exists())
            }
            assertTrue(requireNotNull(snapshot.parentFile).listFiles()!!.none { it.name.startsWith("alldoc-text-search-") })
            assertEquals(text, snapshot.readText())
        }
    }

    @Test fun crossPageLiteralRetainsGlobalOffsetsAndMeasuredFragment() {
        val marker = "CrossPageNeedle"
        val start = 2046
        val expected = "a".repeat(start) + marker + "z".repeat(2300)
        withSource(expected.toByteArray(Charsets.UTF_8)) { snapshot ->
            PlainTextSession.open(snapshot, "cross-page.txt", CancellationSignal()).use { session ->
                val first = session.pageText(0, CancellationSignal())
                assertTrue("Fixture must actually straddle a page", first.text.length > start &&
                    first.text.length < start + marker.length)
                val result = session.findText(marker, 0, CancellationSignal())
                val hit = requireNotNull(result.selected)
                assertEquals(1L, result.totalCount)
                assertEquals(start.toLong(), hit.sourceStart)
                assertEquals((start + marker.length).toLong(), hit.sourceEnd)
                assertEquals(0, hit.page)
                assertEquals(start, hit.start)
                assertEquals(first.text.length, hit.end)
                assertEquals(marker.take(first.text.length - start), first.text.substring(hit.start, hit.end))
                assertTrue((first.glyphs + first.boxes).any { it.start < hit.end && it.end > hit.start })
                val reconstructed = buildString {
                    repeat(session.pageCount(CancellationSignal())) {
                        val page = session.pageText(it, CancellationSignal())
                        assertTrue(page.complete)
                        append(page.text)
                    }
                }
                assertEquals(expected, reconstructed)
            }
        }
    }

    @Test fun cjkWrappingUsesActualHeightAndPaintsFinalGlyph() {
        val sentinel = "FINAL"
        val expected = "漢".repeat(1900) + "\n" + sentinel
        withSource(expected.toByteArray(Charsets.UTF_8)) { snapshot ->
            PlainTextSession.open(snapshot, "wrapped.txt", CancellationSignal()).use { session ->
                assertEquals(1, session.pageCount(CancellationSignal()))
                val page = session.pageText(0, CancellationSignal())
                assertTrue(page.complete)
                assertEquals(expected, page.text)
                assertTrue("CJK wraps beyond a fixed paper-shaped preview", session.pageAspect(0, CancellationSignal()) > 1.5f)
                val endBoxes = page.glyphs.ifEmpty { page.boxes }.filter { it.end > expected.length - sentinel.length }
                assertTrue("Final glyph has measured geometry", endBoxes.isNotEmpty())
                val last = endBoxes.last()
                assertTrue("Final glyph stays inside the complete page", last.bottom < 1f && last.bottom > last.top)
                val bitmap = session.renderPage(0, 640, ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
                try {
                    assertTrue(bitmap.height > bitmap.width * 1.5f)
                    assertTrue("Final measured glyph must also be painted", inkInside(bitmap, last) > 0)
                    val detail = session.renderRegion(0,
                        PageRegion(0f, 0f, 1f, 1f, bitmap.width, bitmap.height),
                        ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
                    try {
                        assertTrue("Detail rendering preserves the same complete page", bitmap.sameAs(detail))
                    } finally { detail.recycle() }
                } finally { bitmap.recycle() }
            }
        }
    }

    @Test fun invertDrawsTheSameSemanticInkOnAdoptedDirectAndDetailPages() {
        val signal = CancellationSignal()
        val settings = ThemeSettings(ReadingMode.INVERT)
        val colors = DocumentColors.palette(settings)
        withSource("MMMM Semantic ink".toByteArray()) { snapshot ->
            PlainTextSession.open(snapshot, "invert.txt", signal).use { session ->
                val source = session.renderPage(0, 640, ThemeSettings(ReadingMode.ORIGINAL), signal)
                val adopted = session.themePage(0, source, settings, signal)
                try {
                    assertSame(source, adopted)
                    val direct = session.renderPage(0, 640, settings, signal)
                    try {
                        assertTrue(direct.sameAs(adopted))
                        val region = PageRegion(0f, 0f, .5f, 1f, direct.width, direct.height * 2)
                        val zoom = session.renderRegion(0, region, settings, signal)
                        try {
                            for (bitmap in listOf(direct, zoom)) {
                                assertEquals(colors.background, bitmap.getPixel(0, 0))
                                val pixels = IntArray(bitmap.width * bitmap.height)
                                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                                assertTrue("Opaque glyph cores must use semantic ink", colors.foreground in pixels)
                            }
                        } finally { zoom.recycle() }
                    } finally { direct.recycle() }
                } finally { adopted.recycle() }
            }
        }
    }

    @Test fun streamedExportsPreserveAllDecodedCharactersAndCallerWriterOwnership() {
        val expected = "Ω 日本 😀 \"quoted\" \\ slash\r\n".repeat(25_000) + "FINAL_UTF16_TAIL\r\n"
        val encoded = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + expected.toByteArray(Charsets.UTF_16LE)
        withSource(encoded) { snapshot ->
            PlainTextSession.open(snapshot, "utf16.txt", CancellationSignal()).use { session ->
                val text = TrackingWriter()
                session.writeText(text, CancellationSignal())
                assertEquals(expected, text.toString())
                assertFalse(text.wasFlushed)
                assertFalse(text.wasClosed)
                val json = TrackingWriter()
                session.writeJson(json, CancellationSignal())
                assertFalse(json.wasFlushed)
                assertFalse(json.wasClosed)
                val document = JSONObject(json.toString())
                assertEquals(1, document.getInt("version"))
                assertEquals("TEXT", document.getString("format"))
                assertEquals("COMPLETE_TEXT", document.getString("fidelity"))
                assertFalse(document.getBoolean("truncated"))
                assertEquals(expected, document.getJSONArray("sections").getJSONObject(0)
                    .getJSONArray("blocks").getJSONObject(0).getString("text"))
                val textError = assertThrows(UnsupportedOperationException::class.java) { session.text(CancellationSignal()) }
                assertTrue(textError.message.orEmpty().contains("requires streamed text output"))
                val jsonError = assertThrows(UnsupportedOperationException::class.java) { session.json(CancellationSignal()) }
                assertTrue(jsonError.message.orEmpty().contains("requires streamed JSON output"))
            }
            assertArrayEquals(encoded, snapshot.readBytes())
        }
    }

    @Test fun cancelledWorkPreservesSessionAndCloseDeletesOnlyDerivedFiles() {
        val expected = "cached needle\n" + "ordinary content ".repeat(50_000) + "\nCACHED NEEDLE"
        val encoded = expected.toByteArray(Charsets.UTF_8)
        withSource(encoded) { snapshot ->
            val sibling = File(snapshot.parentFile, "unrelated-owned-fixture.bin").apply { writeBytes(byteArrayOf(7, 2, 9)) }
            val originals = setOf(snapshot.name, sibling.name)
            val cancelledOpen = CancellationSignal().apply { cancel() }
            assertThrows(OperationCanceledException::class.java) {
                PlainTextSession.open(snapshot, "cancelled.txt", cancelledOpen)
            }
            assertEquals(originals, requireNotNull(snapshot.parentFile.list()).toSet())
            PlainTextSession.open(snapshot, "cancel.txt", CancellationSignal()).use { session ->
                val initial = session.findText("cached needle", 0, CancellationSignal())
                assertEquals(2L, initial.totalCount)
                val cancelled = CancellationSignal().apply { cancel() }
                assertThrows(OperationCanceledException::class.java) { session.findText("ordinary", 0, cancelled) }
                val next = session.findText("cached needle", 1, CancellationSignal())
                assertEquals(2L, next.totalCount)
                assertEquals(expected.lastIndexOf("CACHED NEEDLE").toLong(), requireNotNull(next.selected).sourceStart)
                val exportSignal = CancellationSignal()
                val interrupted = object : Writer() {
                    var written = 0
                    var closed = false
                    var flushed = false
                    override fun write(chars: CharArray, offset: Int, length: Int) {
                        written += length
                        exportSignal.cancel()
                    }
                    override fun close() { closed = true }
                    override fun flush() { flushed = true }
                }
                assertThrows(OperationCanceledException::class.java) { session.writeText(interrupted, exportSignal) }
                assertTrue(interrupted.written > 0)
                assertTrue("Cancellation interrupts before the whole source is copied", interrupted.written < expected.length)
                assertFalse(interrupted.closed)
                assertFalse(interrupted.flushed)
                val recovered = TrackingWriter()
                session.writeText(recovered, CancellationSignal())
                assertEquals(expected, recovered.toString())
                assertTrue(session.pageText(0, CancellationSignal()).text.startsWith("cached needle"))
            }
            assertEquals("Closing removes every derived index/spool, not originals", originals,
                requireNotNull(snapshot.parentFile.list()).toSet())
            assertArrayEquals(encoded, snapshot.readBytes())
            assertArrayEquals(byteArrayOf(7, 2, 9), sibling.readBytes())
        }
    }

    @Test fun notesWrapperStreamsDecoratedExportsInsteadOfDelegatingPastNotes() {
        // The flat-ODF annotation shape is shared with DocumentNotesTest; no native renderer is needed.
        val xml = """<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:dc="http://purl.org/dc/elements/1.1/"><office:body><office:text><text:p>Visible.<office:annotation><dc:creator>Sam</dc:creator><text:p>Retain this note.</text:p></office:annotation></text:p></office:text></office:body></office:document-content>"""
        withSource(xml.toByteArray(Charsets.UTF_8)) { snapshot ->
            var closed = false
            val delegate = object : DocumentSession {
                override val info = DocumentInfo("Notes", "application/vnd.oasis.opendocument.text-flat-xml",
                    "FODT", 1, true, "TEXT_STRUCTURE", reflowable = true)
                override fun text(signal: CancellationSignal) = "Visible."
                override fun json(signal: CancellationSignal) = "{\"sections\":[]}"
                override fun writeText(writer: Writer, signal: CancellationSignal) {
                    error("The notes wrapper must not call the undecorated writer")
                }
                override fun writeJson(writer: Writer, signal: CancellationSignal) {
                    error("The notes wrapper must not call the undecorated writer")
                }
                override fun renderPage(index: Int, width: Int, settings: ThemeSettings,
                    signal: CancellationSignal): Bitmap = error("No rendering needed")
                override fun close() { closed = true }
            }
            withDocumentNotes(delegate, snapshot).use { session ->
                assertEquals("Retain this note.", session.notes(CancellationSignal()).entries.single().text)
                val text = TrackingWriter()
                session.writeText(text, CancellationSignal())
                assertEquals(session.text(CancellationSignal()), text.toString())
                assertTrue(text.toString().contains("Retain this note."))
                assertFalse(text.wasClosed)
                assertFalse(text.wasFlushed)
                val json = TrackingWriter()
                session.writeJson(json, CancellationSignal())
                assertEquals(session.json(CancellationSignal()), json.toString())
                assertEquals("Retain this note.", JSONObject(json.toString()).getJSONArray("notes")
                    .getJSONObject(0).getString("text"))
                assertFalse(json.wasClosed)
                assertFalse(json.wasFlushed)
            }
            assertTrue(closed)
            assertEquals(xml, snapshot.readText(Charsets.UTF_8))
        }
    }

    private fun withSource(bytes: ByteArray, block: (File) -> Unit) {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "plain-text-session-${UUID.randomUUID()}")
        assertTrue(directory.mkdir())
        try {
            val snapshot = File(directory, "original.snapshot").apply { writeBytes(bytes) }
            block(snapshot)
        } finally {
            assertTrue("Remove only this test's private fixtures", directory.deleteRecursively())
        }
    }

    private class TrackingWriter : StringWriter() {
        var wasClosed = false
        var wasFlushed = false
        override fun close() { wasClosed = true }
        override fun flush() { wasFlushed = true }
    }

    private fun inkInside(bitmap: Bitmap, box: TextBox): Int {
        val left = floor(box.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val right = ceil(box.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val top = floor(box.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val bottom = ceil(box.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
        val background = bitmap.getPixel(0, 0)
        var ink = 0
        for (y in top until bottom) for (x in left until right) if (bitmap.getPixel(x, y) != background) ink++
        return ink
    }
}
