package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.CancellationSignal
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.graphics.PointF
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.ui.nativePageWordSelection
import java.io.File
import java.io.StringWriter
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Authored for physical Android qualification; not executed by the host witness. */
@RunWith(AndroidJUnit4::class)
class PlainTextWeakContextSessionTest {
    @Test fun numericContinuationKeepsOriginalArabicStrongContextAndCanonicalSource() {
        val canonical = "A" + "x".repeat(2045) + "\u0627 " + "12 34"
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "plain-weak-context-${UUID.randomUUID()}").apply { check(mkdir()) }
        val source = File(root, "weak-al-numbers.txt").apply { writeText(canonical) }
        val original = source.readBytes()
        val signal = CancellationSignal()
        try {
            PlainTextSession.open(source, source.name, signal).use { session ->
                assertEquals(2, session.pageCount(signal))
                val first = session.pageText(0, signal)
                val tail = session.pageText(1, signal)
                assertEquals(2048, first.text.length)
                assertEquals("12 34", tail.text)
                assertEquals(canonical, first.text + tail.text)
                assertTrue(first.complete && tail.complete)
                assertFalse(tail.text.any { it == '\u200e' || it == '\u200f' || it == '\u061c' })
                val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 20f; typeface = Typeface.MONOSPACE
                }
                val reference = StaticLayout.Builder.obtain(canonical, 0, canonical.length, paint, 576)
                    .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                    .setIncludePad(false).setLineSpacing(4f, 1f).build()
                assertEquals(1, reference.getParagraphDirection(reference.getLineForOffset(2048)))
                assertEquals("Both numbers must occupy the same actual reference line",
                    reference.getLineForOffset(2048), reference.getLineForOffset(2051))
                fun referenceBox(start: Int, end: Int): RectF {
                    val path = Path()
                    reference.getSelectionPath(start, end, path)
                    return RectF().also { path.computeBounds(it, true) }
                }
                val full12 = referenceBox(2048, 2050)
                val full34 = referenceBox(2051, 2053)
                assertTrue("The full native paragraph orders 34 visually before 12", full34.right <= full12.left)
                val box12 = tail.boxes.first { tail.text.substring(it.start, it.end) == "12" }
                val box34 = tail.boxes.first { tail.text.substring(it.start, it.end) == "34" }
                assertTrue("A synthetic page boundary must retain that authored numeric ordering", box34.right <= box12.left)
                assertFalse("Both digit runs themselves remain left-to-right", tail.isRtl(box12))
                assertFalse(tail.isRtl(box34))
                for ((word, box) in listOf("12" to box12, "34" to box34)) {
                    val selected = requireNotNull(nativePageWordSelection(1, tail,
                        PointF((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)))
                    assertEquals(word, selected.text)
                    assertEquals(box.left, selected.start.x, 0f)
                    assertEquals(box.right, selected.end.x, 0f)
                    val result = session.findText(word, 0, signal)
                    assertEquals(1L, result.totalCount)
                    val hit = requireNotNull(result.selected)
                    assertEquals(1, hit.page)
                    val offset = if (word == "12") 2048L else 2051L
                    assertEquals(offset, hit.sourceStart)
                    assertEquals(offset + 2, hit.sourceEnd)
                    assertEquals(word, tail.text.substring(hit.start, hit.end))
                }
                val bitmap = session.renderPage(1, 640, ThemeSettings(ReadingMode.ORIGINAL), signal)
                try {
                    assertTrue(ink(bitmap, box12) > 0)
                    assertTrue(ink(bitmap, box34) > 0)
                } finally { bitmap.recycle() }
                val text = StringWriter()
                session.writeText(text, signal)
                assertEquals(canonical, text.toString())
                val json = StringWriter()
                session.writeJson(json, signal)
                val document = JSONObject(json.toString())
                assertFalse(document.getBoolean("truncated"))
                assertEquals(canonical, document.getJSONArray("sections").getJSONObject(0)
                    .getJSONArray("blocks").getJSONObject(0).getString("text"))
            }
            assertArrayEquals(original, source.readBytes())
            assertEquals(listOf(source), root.listFiles()!!.toList())
        } finally { root.deleteRecursively() }
    }

    private fun ink(bitmap: Bitmap, box: TextBox): Int {
        var result = 0
        val left = floor(box.left * bitmap.width).toInt().coerceAtLeast(0)
        val right = ceil(box.right * bitmap.width).toInt().coerceAtMost(bitmap.width)
        val top = floor(box.top * bitmap.height).toInt().coerceAtLeast(0)
        val bottom = ceil(box.bottom * bitmap.height).toInt().coerceAtMost(bitmap.height)
        for (y in top until bottom) for (x in left until right) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.red(pixel) < 100 && Color.green(pixel) < 100 && Color.blue(pixel) < 100) result++
        }
        return result
    }
}
