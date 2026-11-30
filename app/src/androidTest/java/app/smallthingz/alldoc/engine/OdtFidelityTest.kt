package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlin.math.ceil
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OdtFidelityTest {
    private val paragraphs = listOf(
        "AllDoc field guide",
        "Five minutes outside. A notebook, a map, and a good place to read.",
        "Normal view scrolls from top to bottom. Present view shows one page at a time.",
        "Second page",
        "Keep a short reading list. Mark the ideas worth revisiting.",
        "Unicode: café, Ω, 日本, क्षि, 😀.",
    )
    private val original = ThemeSettings(ReadingMode.ORIGINAL)
    private val dark = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
    private val authoredHeading = 0xff235d75.toInt()

    @Test fun bundledOdtKeepsAuthoredBreakColorAndSelectionAcrossAppearances() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "office-guide.odt"
        val bytes = context.assets.open("examples/office/$name").use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("Bundled ODT fixture", "4f8182e98a4fbf49b87fc9b8db1026bb2bd901bd8a309634ffaffb3dde5c617c", hash)
        val file = File.createTempFile("odt-fidelity-", ".odt", context.cacheDir)
        try {
            file.writeBytes(bytes)
            val signal = CancellationSignal()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            DocumentEngine.open(context, fd, name, "application/vnd.oasis.opendocument.text", signal).use { session ->
                assertEquals("ODT", session.info.format)
                assertEquals(2, session.pageCount(signal))
                assertEquals(2, session.printInfo(signal).pageCount)
                val first = requireNotNull(session.pageText(0, signal))
                val second = requireNotNull(session.pageText(1, signal))
                val firstBody = "Document\n" + paragraphs.take(3).joinToString("\n", postfix = "\n")
                val secondBody = paragraphs.drop(3).joinToString("\n")
                val body = firstBody + secondBody
                assertEquals(firstBody, first.text)
                assertEquals(secondBody, second.text)
                assertEquals(0L, requireNotNull(first.sourceStart))
                assertEquals(firstBody.length.toLong(), requireNotNull(second.sourceStart))
                val emoji = second.glyphs.single { second.text.substring(it.start, it.end) == "😀" }
                assertEquals(body.indexOf("😀"), firstBody.length + emoji.start)
                assertEquals(2, emoji.end - emoji.start)

                val text = session.text(signal)
                val json = session.json(signal)
                assertEquals(body, session.bodyText(signal))
                assertEquals(body + "\n\nNotes\nDocument · AllDoc\nExample review comment.", text)
                val exported = JSONObject(json)
                assertEquals("ODT", exported.getString("format"))
                val sections = exported.getJSONArray("sections")
                assertEquals(1, sections.length())
                val blocks = sections.getJSONObject(0).getJSONArray("blocks")
                assertEquals(paragraphs, (0 until blocks.length()).map { blocks.getJSONObject(it).getString("text") })
                assertEquals("heading", blocks.getJSONObject(0).getString("kind"))
                val notes = exported.getJSONArray("notes")
                assertEquals(1, notes.length())
                assertEquals("Example review comment.", notes.getJSONObject(0).getString("text"))

                checkPage(session, signal, 0, first, "AllDoc")
                checkPage(session, signal, 1, second, "Second")
                assertEquals(first, session.pageText(0, signal))
                assertEquals(second, session.pageText(1, signal))
                assertEquals(body, session.bodyText(signal))
                assertEquals(text, session.text(signal))
                assertEquals(json, session.json(signal))
            }
            assertArrayEquals("Rendering and printing must preserve the supplied source", bytes, file.readBytes())
        } finally {
            file.delete()
        }
    }

    @Test fun firstAndConsecutiveBreaksKeepSectionLabelAndUtf16Offsets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("odt-breaks-", ".fodt", context.cacheDir)
        try {
            file.writeText("""<office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
                xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0"
                xmlns:fo="urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0"
                office:version="1.2" office:mimetype="application/vnd.oasis.opendocument.text">
                <office:automatic-styles><style:style style:name="Break" style:family="paragraph">
                <style:paragraph-properties fo:break-before="page"/></style:style></office:automatic-styles>
                <office:body><office:text>
                <text:p text:style-name="Break">First 😀</text:p>
                <text:p text:style-name="Break"/>
                <text:p text:style-name="Break">Last Ω</text:p>
                </office:text></office:body></office:document>""")
            val signal = CancellationSignal()
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            DocumentEngine.open(context, fd, file.name, "text/xml", signal).use { session ->
                val expected = listOf("Document\nFirst 😀\n", "\n", "Last Ω")
                assertEquals(expected.size, session.pageCount(signal))
                assertEquals(expected.joinToString(""), session.bodyText(signal))
                var start = 0L
                for ((page, slice) in expected.withIndex()) {
                    val measured = requireNotNull(session.pageText(page, signal))
                    assertEquals("page $page", slice, measured.text)
                    assertEquals("UTF-16 start of page $page", start, requireNotNull(measured.sourceStart))
                    start += slice.length
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun checkPage(session: DocumentSession, signal: CancellationSignal, page: Int, text: PageText, word: String) {
        val box = text.boxes.single { text.text.substring(it.start, it.end) == word }
        val width = 960
        session.renderPage(page, width, original, signal).inspect { base ->
            val pixelsWide = ceil((box.right - box.left) * base.width * 2).toInt()
            val pixelsHigh = ceil((box.bottom - box.top) * base.height * 2).toInt()
            val region = PageRegion(box.left, box.top, box.right, box.bottom, pixelsWide, pixelsHigh)
            for (appearance in listOf(original, dark)) {
                val palette = DocumentColors.palette(appearance)
                val ink = if (page == 0 && appearance == original) authoredHeading else palette.foreground
                fun checkBase(bitmap: Bitmap) {
                    val left = (box.left * bitmap.width).toInt()
                    val top = (box.top * bitmap.height).toInt()
                    val right = ceil(box.right * bitmap.width).toInt()
                    val bottom = ceil(box.bottom * bitmap.height).toInt()
                    assertInkAndPaper(bitmap, left, top, right, bottom, ink, palette.background, "$word base")
                    // Both fixture pages end high on the sheet. Later paragraphs must not bleed below the page break.
                    val blankFrom = ceil(text.boxes.maxOf { it.bottom } * bitmap.height).toInt() + 2
                    assertTrue("Fixture must leave blank paper", blankFrom < bitmap.height)
                    val row = IntArray(bitmap.width)
                    for (y in blankFrom until bitmap.height) {
                        bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                        assertTrue("$word unexpected ink below its page content at row $y", row.all { it == palette.background })
                    }
                }
                if (appearance == original) checkBase(base)
                else session.renderPage(page, width, appearance, signal).inspect(::checkBase)
                requireNotNull(session.renderRegion(page, region, appearance, signal)).inspect { detail ->
                    assertEquals(pixelsWide, detail.width)
                    assertEquals(pixelsHigh, detail.height)
                    assertInkAndPaper(detail, 0, 0, detail.width, detail.height, ink, palette.background, "$word detail")
                }
            }
            session.renderPrintPageWithText(page, width, false, signal).bitmap.inspect { print ->
                assertTrue("$word color print must match its Original page after dark detail", base.sameAs(print))
            }
        }
    }

    private fun assertInkAndPaper(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int,
        ink: Int, paper: Int, label: String) {
        val width = right - left
        val height = bottom - top
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, left, top, width, height)
        // Only count solid interiors. Antialiasing at glyph edges varies with the font and scale.
        assertTrue("$label must paint the expected ink in the measured word", pixels.count { it == ink } >= 10)
        assertTrue("$label must contain the expected paper around the ink", pixels.count { it == paper } >= 10)
    }

    private inline fun Bitmap.inspect(check: (Bitmap) -> Unit) {
        try { check(this) } finally { recycle() }
    }
}
