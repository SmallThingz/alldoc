package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.nativePageWordSelection
import android.graphics.PointF
import java.io.File
import java.io.StringWriter
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android layouts/paint and canonical copy/search; no fixture platform shims. */
@RunWith(AndroidJUnit4::class)
class PlainTextBidiSessionTest {
    private fun source(text: String, block: (PlainTextSession) -> Unit) {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "plain-bidi-${UUID.randomUUID()}")
        check(root.mkdirs())
        val file = File(root, "source.txt").apply { writeText(text) }
        val original = file.readBytes()
        try {
            PlainTextSession.open(file, file.name, CancellationSignal()).use(block)
            assertArrayEquals(original, file.readBytes())
            assertEquals("All paragraph/isolate/checkpoint files remain owned through close", listOf(file), root.listFiles()!!.toList())
        } finally { root.deleteRecursively() }
    }

    @Test fun continuedOverridesAndNestedIsolatesKeepNativeDirectionCanonicalCopyAndFind() {
        for ((opener, word, rtl) in listOf(
            Triple("\u202e", "ABC", true), Triple("\u202d", "אבג", false),
            Triple("\u2067\u202e", "ABC", true), Triple("\u2066\u202d", "אבג", false),
        )) {
            val canonical = opener + "$word ".repeat(1400) + "\u202c\u2069 canonical tail🙂e\u0301"
            source(canonical) { session ->
                val signal = CancellationSignal()
                val count = session.pageCount(signal)
                assertTrue(count > 1)
                val pages = (0 until count).map { session.pageText(it, signal) }
                assertEquals(canonical, pages.joinToString("") { it.text })
                assertTrue(pages.all { it.complete })
                val continuation = pages[1]
                assertFalse(continuation.text.contains(opener.last()))
                val box = continuation.boxes.first { continuation.text.substring(it.start, it.end) == word }
                assertEquals("Original override survives a synthetic page boundary", rtl, continuation.isRtl(box))
                val selection = requireNotNull(nativePageWordSelection(1, continuation,
                    PointF((box.left + box.right) / 2, (box.top + box.bottom) / 2)))
                assertEquals(word, selection.text)
                assertEquals(if (rtl) box.right else box.left, selection.start.x, 0f)
                assertEquals(if (rtl) box.left else box.right, selection.end.x, 0f)
                val last = continuation.glyphs.last { it.end > it.start && continuation.text.substring(it.start, it.end).any(Char::isLetter) }
                val bitmap = session.renderPage(1, 640, ThemeSettings(ReadingMode.ORIGINAL), signal)
                try {
                    assertTrue("Direction-aware first word bounds enclose painted ink", ink(bitmap, box) > 5)
                    assertTrue("Synthetic controls do not exhaust optional geometry before the final source glyph", ink(bitmap, last) > 0)
                } finally { bitmap.recycle() }
                val ordinal = 700L
                val match = session.findText(word, ordinal, signal)
                assertEquals(1400L, match.totalCount)
                val hit = requireNotNull(match.selected)
                assertEquals(opener.length + ordinal * (word.length + 1L), hit.sourceStart)
                assertEquals(hit.sourceStart + word.length, hit.sourceEnd)
                val page = session.pageText(hit.page, signal)
                assertEquals(word, page.text.substring(hit.start, hit.end))
                assertEquals(rtl, page.isRtl(page.boxes.first { it.start <= hit.start && it.end >= hit.end }))
                val exported = StringWriter()
                session.writeText(exported, signal)
                assertEquals(canonical, exported.toString())
            }
        }
    }

    @Test fun originalParagraphBaseControlsContinuationAlignmentWithoutAnOverride() {
        val canonical = "אבג " + "ABC ".repeat(650)
        source(canonical) { session ->
            val signal = CancellationSignal()
            assertEquals(2, session.pageCount(signal))
            val continuation = session.pageText(1, signal)
            assertFalse(continuation.text.contains("אבג"))
            val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 20f; typeface = Typeface.MONOSPACE
            }
            val reference = StaticLayout.Builder.obtain(continuation.text, 0, continuation.text.length, paint, 576)
                .setTextDirection(TextDirectionHeuristics.RTL).setIncludePad(false).setLineSpacing(4f, 1f).build()
            val expected = staticLayoutPageText(reference, 640, reference.height + 64, 32, 0, reference.height, signal)
            assertEquals(expected.text, continuation.text)
            val actualWords = continuation.boxes.filter { continuation.text.substring(it.start, it.end) == "ABC" }
            val expectedWords = expected.boxes.filter { expected.text.substring(it.start, it.end) == "ABC" }
            assertEquals(expectedWords.size, actualWords.size)
            actualWords.zip(expectedWords).forEach { (actual, wanted) ->
                assertEquals(wanted.left, actual.left, .001f)
                assertEquals(wanted.right, actual.right, .001f)
                assertEquals(wanted.top, actual.top, .001f)
                assertEquals(wanted.bottom, actual.bottom, .001f)
            }
        }
    }

    @Test fun mixedParagraphBasesAndCanonicalCrLfRemainDistinctFromLineSeparators() {
        val canonical = "ABC\r\nאבג\rXYZ\u2029דהו\n\u202eJKL\u2028MNO\nPQR"
        source(canonical) { session ->
            val signal = CancellationSignal()
            assertEquals(1, session.pageCount(signal))
            val page = session.pageText(0, signal)
            assertEquals(canonical, page.text)
            fun word(value: String) = page.boxes.first { page.text.substring(it.start, it.end) == value }
            assertTrue(word("ABC").left < .1f)
            assertTrue(word("אבג").right > .9f)
            assertTrue(word("XYZ").left < .1f)
            assertTrue(word("דהו").right > .9f)
            assertTrue("U+2028 does not end the override", page.isRtl(word("MNO")))
            assertFalse("Paragraph separator resets the override", page.isRtl(word("PQR")))
            val hit = requireNotNull(session.findText("אבג\rXYZ", 0, signal).selected)
            assertEquals(canonical.indexOf("אבג").toLong(), hit.sourceStart)
            assertEquals("אבג\rXYZ", page.text.substring(hit.start, hit.end))
        }
    }

    private fun ink(bitmap: Bitmap, box: TextBox): Int {
        val left = floor(box.left * bitmap.width).toInt().coerceAtLeast(0)
        val right = ceil(box.right * bitmap.width).toInt().coerceAtMost(bitmap.width)
        val top = floor(box.top * bitmap.height).toInt().coerceAtLeast(0)
        val bottom = ceil(box.bottom * bitmap.height).toInt().coerceAtMost(bitmap.height)
        var count = 0
        for (y in top until bottom) for (x in left until right) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.red(pixel) < 100 && Color.green(pixel) < 100 && Color.blue(pixel) < 100) count++
        }
        return count
    }
}
