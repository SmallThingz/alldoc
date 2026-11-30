package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.text.StaticLayout
import android.text.TextPaint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.sources.OwnedHeadlessGuard
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EngineRenderingTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun odpFieldGuideKeepsFiveSlidesAndTheirOwnSpeakerNotes() {
        val file = File.createTempFile("alldoc-field-guide-", ".odp", context.cacheDir)
        try {
            context.assets.open("examples/office/office-guide.odp").use { input -> file.outputStream().use { input.copyTo(it) } }
            val signal = CancellationSignal()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            DocumentEngine.open(context, fd, "office-guide.odp", "application/vnd.oasis.opendocument.presentation", signal).use { reader ->
                assertEquals(5, reader.pageCount(signal))
                assertEquals((0..4).toList(), reader.outline(signal).map { it.page })
                assertFalse(reader.info.reflowable)
                assertEquals("POSITIONED_TEXT", reader.info.fidelity)
                assertEquals("TEXT_STRUCTURE", reader.textInfo.fidelity)
                assertEquals(9f / 16f, reader.pageAspect(1, signal), .001f)
                val notes = reader.notes(signal).entries.filter { it.kind == "speaker-note" }
                assertEquals(5, notes.size)
                for (i in 0..4) {
                    val text = requireNotNull(reader.pageText(i, signal)).text
                    assertTrue(text.contains("AllDoc / ${i + 1} of 5"))
                    assertFalse(text.contains("Speaker note"))
                    assertFalse(text.contains("Page ${i + 1}"))
                    assertTrue((0..4).filter { it != i }.none { text.contains("AllDoc / ${it + 1} of 5") })
                    assertEquals(listOf(i), (0..4).filter { notes[i].includesPage(it) })
                }
                val body = requireNotNull(reader.pageText(1, signal))
                val heading = "Read without interruption"
                assertEquals("$heading\nNormal view scrolls from top to bottom.\nAllDoc / 2 of 5", body.text)
                val headingBoxes = body.boxes.filter { it.start < heading.length }
                val bodyBoxes = body.boxes.filter { it.start > heading.length }
                assertTrue(headingBoxes.isNotEmpty() && bodyBoxes.isNotEmpty())
                assertTrue(headingBoxes.all { it.left >= .053f && it.top >= .126f && it.bottom < .318f })
                assertTrue(bodyBoxes.all { it.left >= .053f && it.top >= .380f && it.bottom < .700f })
                assertTrue(headingBoxes.first().bottom - headingBoxes.first().top >
                    (bodyBoxes.first().bottom - bodyBoxes.first().top) * 1.2f)
                val original = ThemeSettings(ReadingMode.ORIGINAL)
                val base = reader.renderPage(1, 800, original, signal)
                try {
                    val print = reader.renderPrintPage(1, 800, signal)
                    try { assertTrue(base.sameAs(print)) } finally { print.recycle() }
                    val region = PageRegion(0f, 0f, 1f, .5f, base.width, base.height)
                    val detail = requireNotNull(reader.renderRegion(1, region, original, signal))
                    try {
                        val ink = 0xff235d75.toInt()
                        fun inkTop(bitmap: Bitmap): Int = (0 until bitmap.height).first { y ->
                            (0 until bitmap.width).any { x -> bitmap.getPixel(x, y) == ink }
                        }
                        val top = inkTop(base)
                        assertTrue(top.toFloat() / base.height in .126f.. .318f)
                        assertEquals(top * 2.0, inkTop(detail).toDouble(), 4.0)
                    } finally { detail.recycle() }
                } finally { base.recycle() }
                assertEquals("Speaker note 2: Normal view scrolls from top to bottom.", notes[1].text)
                assertTrue(reader.text(signal).contains(notes[1].text))
            }
        } finally { file.delete() }
    }

    @Test fun semanticSlideContinuationAndEmptySlidesRetainTheirOwnPages() {
        val signal = CancellationSignal()
        val long = Block(kind = "paragraph", text = (1..120).joinToString("\n") { "line $it" })
        val source = Document("ODP", sections = listOf(Section("Blank 1", "slide"), Section("Long", "slide", listOf(long)),
            Section("After", "slide", listOf(Block("paragraph", "After body"))), Section("Blank 2", "slide"), Section("Blank 3", "slide")))
        TextSession("test.odp", "application/vnd.oasis.opendocument.presentation", source, signal).use { reader ->
            val first = reader.outline(signal).map { it.page }
            val count = reader.pageCount(signal)
            assertEquals(listOf(0, 1), first.take(2))
            assertTrue(first[2] > 2)
            assertEquals(listOf(first[2], first[2] + 1, first[2] + 2), first.drop(2))
            assertEquals(first.last() + 1, count)
            val note = DocumentNotes(listOf(DocumentNote("Long note", page = 1)))
            val mapped = requireNotNull(reader.bindSlideNotes(note, signal)).entries.single()
            assertEquals((first[1] until first[2]).toList(), (0 until count).filter(mapped::includesPage))
            assertTrue(reader.pageText(0, signal).text.isBlank())
            assertTrue(reader.pageText(first[2], signal).text.contains("After body"))
            assertTrue(reader.pageText(count - 1, signal).text.isBlank())
            assertEquals(source.toPlainText(), reader.text(signal))
        }
        val blank = Document("ODP", sections = listOf(Section("Blank one", "slide"), Section("Blank two", "slide")))
        TextSession("blank.odp", "application/vnd.oasis.opendocument.presentation", blank, signal).use { reader ->
            assertEquals(2, reader.pageCount(signal))
            assertTrue(reader.pageText(0, signal).text.isEmpty() && reader.pageText(1, signal).text.isEmpty())
            assertTrue(reader.info.textAvailable)
            assertFalse(reader.info.supportsPageText)
            assertEquals(blank.toPlainText(), reader.text(signal))
        }
        // Valid physical metadata may still be too short for the font actually shaped here.
        val tight = app.smallthingz.alldoc.core.OdpSlidePlacement(800_000, 450_000,
            listOf(app.smallthingz.alldoc.core.OdpTextFrame(0, 0, 500_000, 80_000, 0, 1)),
            listOf(app.smallthingz.alldoc.core.OdpParagraphStyle(28_000, true, 0x235d75)))
        val overflow = Document("ODP", sections = listOf(Section("Long", "slide", listOf(long), tight)))
        TextSession("overflow.odp", "application/vnd.oasis.opendocument.presentation", overflow, signal).use { reader ->
            assertEquals("TEXT_STRUCTURE", reader.info.fidelity)
            assertTrue(reader.info.reflowable)
            assertTrue(reader.pageCount(signal) > 1)
            assertTrue(reader.pageText(reader.pageCount(signal) - 1, signal).text.contains("line 120"))
        }
    }

    @Test fun descriptorSnapshotsStartAtByteZeroAndAdoptTheCallerHandle() {
        val file = File.createTempFile("alldoc-text-", ".md", context.cacheDir)
        val content = "Start of document\nEnglish, हिन्दी and 日本語.\nLast line."
        file.writeText(content)
        try {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val descriptor = fd.fileDescriptor
            Os.lseek(descriptor, 10, OsConstants.SEEK_SET)
            DocumentEngine.open(context, fd, "example.md", "text/markdown", CancellationSignal()).use { session ->
                assertFalse(descriptor.valid())
                content.lineSequence().forEach { assertTrue(session.text(CancellationSignal()).contains(it)) }
                val image = session.renderPage(0, 320, ThemeSettings(), CancellationSignal())
                try {
                    assertEquals(320, image.width)
                    assertEquals(DocumentColors.palette(ThemeSettings()).background, image.getPixel(0, 0))
                } finally { image.recycle() }
            }
            assertEquals(content, file.readText())
        } finally { file.delete() }
    }

    @Test fun textPageCountAndGeometryAreStableAcrossRendering() {
        val content = (0 until 500).joinToString("\n") { "Line $it: English, हिन्दी and 日本語." }
        val document = Document("text", sections = listOf(Section("", blocks = listOf(Block("paragraph", content)))))
        TextSession("Long.epub", "application/epub+zip", document, CancellationSignal()).use { session ->
            assertTrue(session.info.reflowable)
            assertEquals(0, session.info.pageCount)
            assertTrue(session.text(CancellationSignal()).contains(content))
            val pages = session.pageCount(CancellationSignal())
            assertTrue("Pages must include the entire document", pages > 1)
            assertEquals(pages, session.pageCount(CancellationSignal()))
            assertEquals("Intrinsic count stays lazy; callers use pageCount(signal)", 0, session.info.pageCount)
            assertEquals(900f / 640f, session.pageAspect(pages - 1, CancellationSignal()), .0001f)
            assertThrows(IllegalArgumentException::class.java) {
                session.pageAspect(pages, CancellationSignal())
            }
            assertThrows(OperationCanceledException::class.java) {
                session.pageAspect(0, CancellationSignal().apply { cancel() })
            }
            val image = session.renderPage(pages - 1, 320, ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
            try {
                assertEquals(450, image.height)
                val pixels = IntArray(image.width * image.height)
                image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                assertTrue("Last page must contain text", pixels.any { it != pixels[0] })
            } finally { image.recycle() }
            assertThrows(IllegalArgumentException::class.java) {
                session.renderPage(pages, 320, ThemeSettings(), CancellationSignal())
            }
        }
    }

    @Test fun textZoomRendersAdditionalPixelsWithoutRepaginatingOrExceedingBounds() {
        val content = (0 until 90).joinToString("\n") { "Fine detail $it: English, हिन्दी and 日本語." }
        val document = Document("EPUB", sections = listOf(Section("", blocks = listOf(Block("paragraph", content)))))
        TextSession("detail.epub", "application/epub+zip", document, CancellationSignal()).use { session ->
            val count = session.pageCount(CancellationSignal())
            for (requested in listOf(400, 2000, 4096)) {
                val image = session.renderPage(0, requested, ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
                try {
                    if (requested <= 2000) assertEquals("Requested detail must not be capped at1600", requested, image.width)
                    else assertTrue(image.width > 2000)
                    assertTrue(image.width.toLong() * image.height <= 8_000_000L)
                    assertTrue(image.height <= 8192)
                    assertEquals(900f / 640f, image.height.toFloat() / image.width, .002f)
                    val left = image.width / 20
                    val top = image.width / 20
                    val sampleWidth = minOf(image.width - left, image.width / 2)
                    val sampleHeight = minOf(image.height - top, image.width / 10)
                    val pixels = IntArray(sampleWidth * sampleHeight)
                    image.getPixels(pixels, 0, sampleWidth, left, top, sampleWidth, sampleHeight)
                    assertTrue("Native text must still be drawn at each requested resolution",
                        pixels.any { it != android.graphics.Color.WHITE })
                    assertEquals("Zoom does not change semantic page boundaries", count, session.pageCount(CancellationSignal()))
                } finally { image.recycle() }
            }
        }
    }

    @Test fun cancelledOpenClosesItsDescriptorWithoutChangingTheSource() {
        val file = File.createTempFile("alldoc-cancel-", ".md", context.cacheDir)
        file.writeText("Keep this file.")
        try {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val descriptor = fd.fileDescriptor
            try {
                DocumentEngine.open(context, fd, "example.md", "text/markdown", CancellationSignal().also { it.cancel() })
                fail("Canceled open returned a session")
            } catch (_: OperationCanceledException) {
                assertFalse(descriptor.valid())
                assertEquals("Keep this file.", file.readText())
            }
        } finally { file.delete() }
    }

    @Test fun invertTreatsEveryRenderedTextPixelIncludingColorEmoji() {
        val line = "AllDoc 🌈"
        val document = Document("text", sections = listOf(Section("", blocks = listOf(Block("paragraph", line)))))
        val signal = CancellationSignal()
        TextSession("Emoji.epub", "application/epub+zip", document, signal).use { session ->
            // Independent Android draw of this single 20px line at native page scale.
            // Color glyph edges composite onto each paper; their authored paint stays intact.
            fun assertPage(mode: ReadingMode, paper: Int, ink: Int) {
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 20f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    color = ink
                }
                val expected = Bitmap.createBitmap(640, 900, Bitmap.Config.ARGB_8888)
                try {
                    expected.eraseColor(paper)
                    val canvas = Canvas(expected)
                    canvas.translate(32f, 32f)
                    StaticLayout.Builder.obtain(line, 0, line.length, paint, expected.width - 64)
                        .setIncludePad(false).build().draw(canvas)

                    val actual = session.renderPage(0, expected.width, ThemeSettings(mode), signal)
                    try {
                        assertEquals("Page paper in $mode", paper, actual.getPixel(0, 0))
                        assertTrue("Every paper, ink, emoji and edge pixel in $mode", expected.sameAs(actual))
                        val pixels = IntArray(actual.width * actual.height)
                        actual.getPixels(pixels, 0, actual.width, 0, 0, actual.width, actual.height)
                        assertTrue("Opaque ordinary ink in $mode", ink in pixels)
                        assertTrue("The rainbow must contain chromatic glyph pixels in $mode", pixels.any {
                            val r = Color.red(it)
                            val g = Color.green(it)
                            val b = Color.blue(it)
                            maxOf(r, g, b) - minOf(r, g, b) > 40
                        })
                    } finally { actual.recycle() }
                } finally { expected.recycle() }
            }

            assertPage(ReadingMode.ORIGINAL, Color.WHITE, 0xff202124.toInt())
            assertPage(ReadingMode.INVERT, Color.BLACK, 0xffdfdedb.toInt())
        }
    }

    @Test fun largeWorksheetOpensWithExplicitBoundedTextExcerpt() {
        OwnedHeadlessGuard.admitIfRequested(OwnedHeadlessGuard.LARGE_WORKSHEET_EXCERPT)
        val file = File.createTempFile("alldoc-large-sheet-", ".xlsx", context.cacheDir)
        try {
            writePopulatedWorksheet(file)
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val descriptor = fd.fileDescriptor
            DocumentEngine.open(context, fd, "large.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", CancellationSignal()).use { session ->
                assertFalse(descriptor.valid())
                assertFalse("The visual workbook is not the bounded semantic excerpt",
                    session.info.warnings.any { it.contains("remaining worksheet data was not parsed") })
                assertTrue(session.textInfo.warnings.any { it.contains("remaining worksheet data was not parsed") })
                val text = session.text(CancellationSignal())
                assertTrue(text.startsWith("[Document excerpt:"))
                val document = JSONObject(session.json(CancellationSignal()))
                assertTrue(document.getBoolean("truncated"))
                val blocks = document.getJSONArray("sections").getJSONObject(0).getJSONArray("blocks")
                assertEquals(4096, blocks.length())
                assertEquals("0", blocks.getJSONObject(0).getString("text"))
                assertEquals("4095", blocks.getJSONObject(4095).getString("text"))
                assertTrue(session.pageCount(CancellationSignal()) > 0)
                val bitmap = session.renderPage(0, 320, ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    assertTrue("The opened excerpt must contain visible content", pixels.any { it != pixels[0] })
                } finally { bitmap.recycle() }
            }
        } finally { file.delete() }
    }

    @Test fun engineThemingReleasesTemporarySourcesOnReplacementAndCancellation() {
        val original = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        original.eraseColor(-1)
        val kept = themed(original, ThemeSettings(ReadingMode.ORIGINAL), CancellationSignal())
        assertSame(original, kept)
        assertFalse(original.isRecycled)
        kept.recycle()

        val replaced = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        replaced.eraseColor(-1)
        val result = themed(replaced, ThemeSettings(), CancellationSignal())
        try { assertTrue(replaced.isRecycled); assertFalse(result.isRecycled) }
        finally { result.recycle() }

        val canceled = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            themed(canceled, ThemeSettings(), CancellationSignal().also { it.cancel() })
            fail("Canceled theming returned")
        } catch (_: OperationCanceledException) { assertTrue(canceled.isRecycled) }
    }
}
