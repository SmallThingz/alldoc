package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.caverock.androidsvg.SVG
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramRectRadiusTest {
    @Test fun exactBankingSystemUsesItsInlineTwelvePixelCornerRadius() {
        val source = InstrumentationRegistry.getInstrumentation().context.assets.open("diagrams/c4-banking-system.svg")
            .bufferedReader().use { it.readText() }
        val directive = "rx:12px !important;ry:12px !important"
        assertEquals(1, Regex(Regex.escape(directive)).findAll(source).count())
        val actual = bankingRaster(source)
        val oldGeometry = bankingRaster(source.replace(directive, ""))
        try {
            var differences = 0
            for (y in 242..255) for (x in 466..479) {
                if (actual.getPixel(x, y) != oldGeometry.getPixel(x, y)) differences++
            }
            assertTrue("Banking System's painted corner must differ from the 5px XML control", differences > 10)
            assertEquals(oldGeometry.getPixel(510, 264), actual.getPixel(510, 264))
        } finally {
            oldGeometry.recycle()
            actual.recycle()
        }
    }

    @Test fun rectangleCssChoosesImportanceThenSpecificityAndKeepsLegalFallbacks() {
        val css = "<style>.box{rx:9px!important;ry:7px;} #shape{rx:5px;ry:13px;}</style>"
        assertArrayEquals(bitmap(rect("rx=\"9\" ry=\"11\"")), bitmap(css + rect("rx=\"1\" ry=\"1\" style=\"rx:4px;ry:11px\"")))
        val withInlineImportant = css + rect("rx=\"1\" ry=\"1\" style=\"rx:12px!important;ry:-1px!important;ry:calc(1px + 2px)\"")
        assertArrayEquals(bitmap(rect("rx=\"12\" ry=\"13\"")), bitmap(withInlineImportant))
        assertArrayEquals(bitmap(rect("rx=\"30\" ry=\"18\"")), bitmap(rect("style=\"rx:500px;ry:500px\"")))
    }

    @Test fun percentagesUseAxisSpecificViewportAndOnlyExplicitInheritance() {
        assertArrayEquals(bitmap(rect("rx=\"10\" ry=\"12\"")), bitmap(rect("style=\"rx:10%;ry:20%\"")))
        assertArrayEquals(bitmap(rect("rx=\"12\" ry=\"12\"")), bitmap(rect("rx=\"3\" style=\"rx:auto;ry:20%\"")))
        assertArrayEquals(bitmap(rect("")), bitmap(rect("rx=\"12\" ry=\"7\" style=\"rx:initial;ry:unset\"")))
        val parent = "<g style=\"rx:11px;ry:7px\">"
        assertArrayEquals(bitmap(rect("")), bitmap(parent + rect("") + "</g>"))
        assertArrayEquals(bitmap(rect("rx=\"11\" ry=\"7\"")), bitmap(parent + rect("style=\"rx:inherit;ry:inherit\"") + "</g>"))
    }

    private fun bankingRaster(source: String): Bitmap = DiagramGraphic(source, 832f, 521.44f).use {
        it.raster(832, CancellationSignal())
    }

    private fun rect(attributes: String) = """<rect id="shape" class="box" x="10" y="10" width="60" height="36" $attributes/>"""

    private fun bitmap(body: String): IntArray {
        val bitmap = Bitmap.createBitmap(100, 60, Bitmap.Config.ARGB_8888)
        try {
            SVG.getFromString("""<svg xmlns="http://www.w3.org/2000/svg" width="100" height="60" viewBox="0 0 100 60">$body</svg>""")
                .renderToCanvas(Canvas(bitmap))
            return IntArray(6000).also { bitmap.getPixels(it, 0, 100, 0, 0, 100, 60) }
        } finally { bitmap.recycle() }
    }
}
