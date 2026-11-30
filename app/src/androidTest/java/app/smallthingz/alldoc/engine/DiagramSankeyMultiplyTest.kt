package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.caverock.androidsvg.SVG
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramSankeyMultiplyTest {
    @Test fun electricityLabelKeepsItsInkUnderTheSecondGradientRibbon() {
        val source = InstrumentationRegistry.getInstrumentation().context.assets
            .open("diagrams/sankey-electricity.svg").bufferedReader().use { it.readText() }
        assertEquals(3, Regex("""<g class="link" style="mix-blend-mode:multiply">""").findAll(source).count())
        val raster = DiagramGraphic(source, 600f, 400f).use { it.raster(2400, CancellationSignal()) }
        try {
            // At x=18.125, gradient 6 is (80.06,120.52,165.91). The E stem is #333.
            assertColor(Color.rgb(34, 38, 42), raster.getPixel(72, 724))
            assertColor(Color.rgb(168, 188, 210), raster.getPixel(72, 880))
        } finally { raster.recycle() }
    }

    @Test fun parentMaskBrightnessAndOpacityApplyToTheBlendedChildren() {
        val source = """<svg xmlns="http://www.w3.org/2000/svg" width="24" height="12">
            <defs><mask id="left" maskUnits="userSpaceOnUse" x="0" y="0" width="24" height="12">
            <rect width="12" height="12" fill="white"/></mask></defs>
            <g opacity=".5" mask="url(#left)" filter="brightness(200%)">
            <rect width="24" height="12" fill="#808080"/>
            <g style="mix-blend-mode:multiply"><rect width="24" height="12" fill="#808080"/></g></g>
            </svg>"""
        val bitmap = Bitmap.createBitmap(24, 12, Bitmap.Config.ARGB_8888)
        try {
            SVG.getFromString(source).renderToCanvas(Canvas(bitmap))
            assertColor(Color.argb(128, 128, 128, 128), bitmap.getPixel(6, 6), 4)
            assertColor(Color.TRANSPARENT, bitmap.getPixel(18, 6))
        } finally { bitmap.recycle() }
    }

    @Test fun nestedMultiplyUsesNativeLayersFromAndroidTen() {
        val source = """<svg xmlns="http://www.w3.org/2000/svg" width="16" height="12">
            <rect width="8" height="12" fill="#808080"/>
            <g style="mix-blend-mode:multiply"><rect width="12" height="12" fill="#808080"/>
            <g style="mix-blend-mode:multiply"><rect width="16" height="12" fill="#808080"/></g>
            </g></svg>"""
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.YELLOW)
            val document = SVG.getFromString(source)
            if (Build.VERSION.SDK_INT < 29) {
                val failure = runCatching { document.renderToCanvas(Canvas(bitmap)) }.exceptionOrNull()
                assertTrue(failure is UnsupportedOperationException)
                assertEquals("Nested group multiply requires Android 10 or later", failure?.message)
            } else {
                document.renderToCanvas(Canvas(bitmap))
                assertColor(Color.rgb(32, 32, 32), bitmap.getPixel(4, 6))
                assertColor(Color.rgb(64, 64, 64), bitmap.getPixel(10, 6))
                assertColor(Color.rgb(128, 128, 128), bitmap.getPixel(14, 6))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun multiplyCompositesOneClippedGroupOverTransparentAndTranslucentPixels() {
        val source = """<svg xmlns="http://www.w3.org/2000/svg" width="32" height="12">
            <defs><clipPath id="limit"><rect width="20" height="8"/></clipPath>
            <linearGradient id="ink"><stop stop-color="#a0c0e0" stop-opacity=".5"/>
            <stop offset="1" stop-color="#a0c0e0" stop-opacity=".5"/></linearGradient></defs>
            <style>.ribbon{mix-blend-mode:multiply}</style>
            <rect width="18" height="10" fill="#4080c0" fill-opacity=".5"/>
            <g class="ribbon" transform="translate(4 0)" clip-path="url(#limit)" opacity=".5">
            <rect width="12" height="8" fill="#c04020"/>
            <g><rect x="6" width="24" height="8" fill="url(#ink)"/></g></g>
            </svg>"""
        val doc = SVG.getFromString(source)
        val recording = doc.renderToPicture(32, 12)
        for (replay in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(32, 12, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                if (replay) canvas.drawPicture(recording) else doc.renderToCanvas(canvas)
                assertColor(Color.argb(128, 64, 128, 192), bitmap.getPixel(2, 4))
                assertColor(Color.argb(191, 101, 75, 83), bitmap.getPixel(7, 4), 4)
                assertColor(Color.argb(191, 95, 107, 139), bitmap.getPixel(12, 4), 4)
                assertColor(Color.argb(159, 78, 134, 194), bitmap.getPixel(16, 4), 4)
                assertColor(Color.argb(64, 160, 192, 224), bitmap.getPixel(20, 4), 4)
                assertColor(Color.TRANSPARENT, bitmap.getPixel(25, 4))
            } finally { bitmap.recycle() }
        }
    }

    private fun assertColor(expected: Int, actual: Int, tolerance: Int = 2) {
        for (shift in listOf(24, 16, 8, 0)) {
            val difference = abs((expected ushr shift and 255) - (actual ushr shift and 255))
            assertTrue("Expected ${expected.toUInt().toString(16)}, got ${actual.toUInt().toString(16)}", difference <= tolerance)
        }
    }
}
