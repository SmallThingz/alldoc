package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.caverock.androidsvg.SVG
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramLinearGradientOpacityTest {
    @Test fun linearGradientFillAndStrokeUseTheirOwnOpacityAndKeepStopAndGroupAlpha() {
        // Both stops are half transparent. An outer .5 opacity gives alpha 64 at
        // paint opacity 1 and alpha 32 at paint opacity .5, independently of the other paint.
        val strokeHalf = render(fillOpacity = "1", strokeOpacity = ".5")
        val fillHalf = render(fillOpacity = ".5", strokeOpacity = "1")
        try {
            assertPaint(strokeHalf.getPixel(24, 16), expectedAlpha = 64)
            assertPaint(strokeHalf.getPixel(8, 16), expectedAlpha = 32)
            assertPaint(fillHalf.getPixel(24, 16), expectedAlpha = 32)
            assertPaint(fillHalf.getPixel(8, 16), expectedAlpha = 64)
            assertEquals(Color.TRANSPARENT, strokeHalf.getPixel(3, 3))
            assertEquals(Color.TRANSPARENT, fillHalf.getPixel(3, 3))
        } finally {
            fillHalf.recycle()
            strokeHalf.recycle()
        }
    }

    private fun render(fillOpacity: String, strokeOpacity: String): Bitmap {
        val source = """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="32">
            <defs><linearGradient id="ink" gradientUnits="userSpaceOnUse" x2="48" y2="0">
              <stop offset="0" stop-color="#2060a0" stop-opacity=".5"/>
              <stop offset="1" stop-color="#2060a0" stop-opacity=".5"/>
            </linearGradient></defs>
            <g opacity=".5"><rect x="12" y="8" width="24" height="16" stroke-width="12"
                fill="url(#ink)" stroke="url(#ink)" fill-opacity="$fillOpacity" stroke-opacity="$strokeOpacity"/></g>
            </svg>"""
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        try {
            SVG.getFromString(source).renderToCanvas(Canvas(bitmap))
            return bitmap
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    private fun assertPaint(actual: Int, expectedAlpha: Int) {
        assertTrue(abs(Color.alpha(actual) - expectedAlpha) <= 2)
        assertTrue(abs(Color.red(actual) - 32) <= 5)
        assertTrue(abs(Color.green(actual) - 96) <= 5)
        assertTrue(abs(Color.blue(actual) - 160) <= 5)
    }
}
