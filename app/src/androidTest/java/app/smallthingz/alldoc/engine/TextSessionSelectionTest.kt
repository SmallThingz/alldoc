package app.smallthingz.alldoc.engine

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.text.StaticLayout
import android.text.TextPaint
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.core.Block
import app.smallthingz.alldoc.core.Document
import app.smallthingz.alldoc.core.Section
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextSessionSelectionTest {
    @Test fun pageWordsPreserveUnicodeAndFollowRenderedInkAcrossPageBreaks() {
        val signal = CancellationSignal()
        val document = Document("epub", sections = listOf(Section("", blocks = listOf(Block("p",
            (0 until 90).joinToString("\n") { "Line$it café e\u0301lan שלום 😀 selection" })))))
        TextSession("selection.epub", "application/epub+zip", document, signal).use { session ->
            val count = session.pageCount(signal)
            assertTrue("The fixture must cross a rendered page boundary", count > 1)
            val pages = (0 until count).map { session.pageText(it, signal) }
            assertEquals("Page-local copy text must neither lose nor duplicate boundary characters",
                session.text(signal), pages.joinToString("") { it.text })
            assertTrue(pages.all { it.complete })
            val first = pages.first()
            for (word in listOf("café", "e\u0301lan", "שלום", "😀")) {
                assertTrue("Unicode word $word must remain selectable as a complete range",
                    first.boxes.any { first.text.substring(it.start, it.end) == word })
            }
            val settings = ThemeSettings(ReadingMode.ORIGINAL)
            val paper = DocumentColors.palette(settings).background
            for ((index, page) in pages.withIndex()) {
                val bitmap = session.renderPage(index, 640, settings, signal)
                try {
                    // First/last visual words catch page-y translation; Hebrew also checks RTL bounds.
                    val samples = listOfNotNull(page.boxes.firstOrNull(), page.boxes.lastOrNull(),
                        page.boxes.firstOrNull { page.text.substring(it.start, it.end) == "שלום" }).distinct()
                    assertTrue(samples.isNotEmpty())
                    for (box in samples) {
                        val left = floor(box.left * bitmap.width).toInt().coerceAtLeast(0)
                        val right = ceil(box.right * bitmap.width).toInt().coerceAtMost(bitmap.width)
                        val top = floor(box.top * bitmap.height).toInt().coerceAtLeast(0)
                        val bottom = ceil(box.bottom * bitmap.height).toInt().coerceAtMost(bitmap.height)
                        var ink = false
                        for (y in top until bottom) for (x in left until right) {
                            if (bitmap.getPixel(x, y) != paper) ink = true
                        }
                        assertTrue("Page $index range ${page.text.substring(box.start, box.end)} must cover rendered ink", ink)
                    }
                } finally { bitmap.recycle() }
            }
            assertThrows(OperationCanceledException::class.java) {
                session.pageText(0, CancellationSignal().apply { cancel() })
            }
            assertThrows(IllegalArgumentException::class.java) { session.pageText(count, signal) }
        }
    }

    @Test fun actualStaticLayoutProvidesWholeGraphemeEdgesForSingleCharacterCopy() {
        val value = "AllDoc  e\u0301 😀 👩‍👩‍👧‍👦 🇦🇺"
        val paint = TextPaint().apply { textSize = 24f }
        val layout = StaticLayout.Builder.obtain(value, 0, value.length, paint, 576)
            .setIncludePad(false).build()
        val page = staticLayoutPageText(layout, 640, 900, 32, 0, layout.height, CancellationSignal())
        assertEquals(value, page.text)
        assertTrue(page.complete)
        assertTrue(page.glyphs.isNotEmpty())
        for (expected in listOf("A", "e\u0301", "😀", "👩‍👩‍👧‍👦", "🇦🇺")) {
            val box = page.selectionBoxes.first { page.text.substring(it.start, it.end) == expected }
            val selected = requireNotNull(app.smallthingz.alldoc.ui.nativePageRangeSelection(0, page,
                android.graphics.PointF(box.left, (box.top + box.bottom) / 2f),
                android.graphics.PointF(box.right, (box.top + box.bottom) / 2f),
                android.graphics.PointF(640f, 900f)))
            assertEquals(expected, selected.text)
            val path = android.graphics.Path()
            val bounds = android.graphics.RectF()
            layout.getSelectionPath(box.start, box.end, path)
            path.computeBounds(bounds, true)
            assertEquals((32f + bounds.left) / 640f, box.left, .000001f)
            assertEquals((32f + bounds.right) / 640f, box.right, .000001f)
        }
        assertEquals(value, app.smallthingz.alldoc.ui.nativePageAllSelection(0, page)?.text)
        assertTrue(page.selectionBoxes.filter { page.text.substring(it.start, it.end) == " " }.size >= 4)
    }

    @Test fun selectionLimitsReturnAnExplicitValidPrefixWithoutSplittingSurrogates() {
        fun selection(text: String): PageText {
            val paint = TextPaint().apply { textSize = 1f }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 576)
                .setIncludePad(false).build()
            assertTrue("The bounded-limit fixture must fit on its one source page", layout.height <= 836)
            return staticLayoutPageText(layout, 640, 900, 32, 0, layout.height, CancellationSignal())
        }
        val text = "x".repeat(PageText.MAX_CHARACTERS - 1) + "😀 tail"
        val characters = selection(text)
        assertFalse(characters.complete)
        assertEquals(PageText.MAX_CHARACTERS - 1, characters.text.length)
        assertTrue(text.startsWith(characters.text))
        assertFalse(characters.text.last().isHighSurrogate())
        assertTrue(characters.boxes.all { it.end <= characters.text.length })
        assertTrue(characters.glyphs.size <= PageText.MAX_GLYPHS)

        val combining = selection("x".repeat(PageText.MAX_CHARACTERS - 1) + "e\u0301 tail")
        assertFalse(combining.complete)
        assertEquals(PageText.MAX_CHARACTERS - 1, combining.text.length)

        val words = "a ".repeat(PageText.MAX_BOXES + 1)
        val limited = selection(words)
        assertFalse(limited.complete)
        assertEquals(PageText.MAX_BOXES, limited.boxes.size)
        assertTrue(words.startsWith(limited.text))
        assertTrue(limited.text.length < words.length)
        assertTrue(limited.boxes.all { it.end <= limited.text.length })
    }

    @Test fun continuationPagesKeepNativeOverrideDirectionAndExactCanonicalCopy() {
        for ((opener, word, rtl) in listOf(
            Triple('\u202e', "ABC", true), Triple('\u202d', "אבג", false),
        )) {
            val signal = CancellationSignal()
            val canonical = "$opener" + List(900) { word }.joinToString(" ") + "\u202c"
            val document = Document("epub", sections = listOf(Section("", blocks = listOf(Block("p", canonical)))))
            TextSession("continued.epub", "application/epub+zip", document, signal).use { session ->
                val count = session.pageCount(signal)
                assertTrue("The authored paragraph must span at least two rendered pages", count > 1)
                val pages = (0 until count).map { session.pageText(it, signal) }
                assertEquals(session.text(signal), pages.joinToString("") { it.text })
                val continuation = pages[1]
                assertFalse("The continuation witness must not contain its paragraph opener",
                    continuation.text.contains(opener))
                val box = continuation.boxes.first { continuation.text.substring(it.start, it.end) == word }
                assertEquals("Keep original page UTF-16 bounds", word, continuation.text.substring(box.start, box.end))
                val original = session.text(signal)
                val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 20f
                    typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                }
                val native = StaticLayout.Builder.obtain(original, 0, original.length, paint, 576)
                    .setIncludePad(false).setLineSpacing(4f, 1f).build()
                val sourceOffset = pages[0].text.length + box.start
                assertEquals("The complete native paragraph must still carry the authored override",
                    rtl, native.isRtlCharAt(sourceOffset))
                assertEquals(rtl, continuation.isRtl(box))
                val selection = requireNotNull(app.smallthingz.alldoc.ui.nativePageWordSelection(1, continuation,
                    android.graphics.PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)))
                assertEquals(word, selection.text)
                assertEquals(if (rtl) box.right else box.left, selection.start.x, 0f)
                assertEquals(if (rtl) box.left else box.right, selection.end.x, 0f)

                val bitmap = session.renderPage(1, 640, ThemeSettings(ReadingMode.ORIGINAL), signal)
                try {
                    val left = floor(box.left * bitmap.width).toInt().coerceAtLeast(0)
                    val right = ceil(box.right * bitmap.width).toInt().coerceAtMost(bitmap.width)
                    val top = floor(box.top * bitmap.height).toInt().coerceAtLeast(0)
                    val bottom = ceil(box.bottom * bitmap.height).toInt().coerceAtMost(bitmap.height)
                    var dark = 0
                    for (y in top until bottom) for (x in left until right) {
                        val pixel = bitmap.getPixel(x, y)
                        if (android.graphics.Color.red(pixel) < 100 && android.graphics.Color.green(pixel) < 100 &&
                            android.graphics.Color.blue(pixel) < 100) dark++
                    }
                    assertTrue("The continuation geometry must enclose actual native text ink", dark > 5)
                } finally { bitmap.recycle() }
            }
        }
    }
}
