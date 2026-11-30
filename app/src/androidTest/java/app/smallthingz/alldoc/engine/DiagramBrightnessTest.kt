package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.caverock.androidsvg.SVG
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramBrightnessTest {
    @Test fun exactTimelineEventWrappersBrightenTheirPaintedSubtrees() {
        val source = InstrumentationRegistry.getInstrumentation().context.assets
            .open("diagrams/timeline-expanded-reader-white.svg").bufferedReader().use { it.readText() }
        val rule = "#merman .eventWrapper{filter:brightness(120%);}"
        assertEquals(1, Regex(Regex.escape(rule)).findAll(source).count())
        val actual = timelineRaster(source)
        val control = timelineRaster(source.replace(rule, "#merman .eventWrapper{filter:none;}"))
        try {
            assertEquals(1590, actual.width)
            assertEquals(540, actual.height)
            for (left in listOf(900, 1100)) {
                var brighter = 0
                for (y in 375..425) for (x in left + 8..left + 145) {
                    val before = control.getPixel(x, y)
                    val after = actual.getPixel(x, y)
                    if (Color.red(after) > Color.red(before) + 5 || Color.green(after) > Color.green(before) + 5 ||
                        Color.blue(after) > Color.blue(before) + 5) brighter++
                }
                assertTrue("Expected brightened event ink near x=$left", brighter > 100)
            }
            for (y in 0 until 350) for (x in 0 until actual.width step 5) {
                assertEquals(control.getPixel(x, y), actual.getPixel(x, y))
            }
        } finally {
            control.recycle()
            actual.recycle()
        }
    }

    @Test fun finiteBrightnessUsesClampedSrgbAndKeepsIdentityAndZero() {
        for ((filter, expected) in listOf("brightness(120%)" to Color.rgb(255, 154, 77),
            "brightness()" to 0xfff08040.toInt(), "brightness(1)" to 0xfff08040.toInt(),
            "brightness(0)" to Color.BLACK)) {
            render("""<rect x="4" y="4" width="20" height="16" fill="#f08040" filter="$filter"/>""").useBitmap {
                assertColor(expected, it.getPixel(8, 8))
                assertEquals(Color.TRANSPARENT, it.getPixel(2, 2))
            }
        }
    }

    @Test fun brightnessFiltersCompositedColorOnceBeforeGroupOpacityAndPreservesClip() {
        // Source-over gives straight RGB (85,170,0) and alpha .75 in the overlap.
        // Doubling RGB clamps its green channel before the group's .5 opacity.
        val body = """<defs><clipPath id="edge"><rect x="0" y="0" width="20" height="24"/></clipPath></defs>
            <g transform="translate(6 4)" clip-path="url(#edge)" filter="brightness(200%)" opacity=".5">
                <rect x="0" y="0" width="20" height="16" fill="#f00" fill-opacity=".5"/>
                <rect x="8" y="0" width="20" height="16" fill="#0f0" fill-opacity=".5"/>
            </g>"""
        render(body).useBitmap {
            assertColor(Color.argb(96, 170, 255, 0), it.getPixel(18, 8), tolerance = 4)
            assertColor(Color.argb(64, 255, 0, 0), it.getPixel(9, 8))
            assertEquals(Color.TRANSPARENT, it.getPixel(28, 8))
            assertEquals(Color.TRANSPARENT, it.getPixel(2, 8))
        }
    }

    private fun timelineRaster(source: String): Bitmap = DiagramGraphic(source, 1590f, 539.76f).use {
        it.raster(1590, CancellationSignal())
    }

    private fun render(body: String): Bitmap {
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        try {
            SVG.getFromString("""<svg xmlns="http://www.w3.org/2000/svg" width="48" height="32">$body</svg>""")
                .renderToCanvas(Canvas(bitmap))
            return bitmap
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    private inline fun Bitmap.useBitmap(block: (Bitmap) -> Unit) {
        try { block(this) } finally { recycle() }
    }

    private fun assertColor(expected: Int, actual: Int, tolerance: Int = 2) {
        for (shift in listOf(24, 16, 8, 0)) {
            assertTrue("At shift $shift expected ${expected.toUInt().toString(16)}, was ${actual.toUInt().toString(16)}",
                abs((expected ushr shift and 255) - (actual ushr shift and 255)) <= tolerance)
        }
    }
}
