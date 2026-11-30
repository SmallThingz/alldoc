package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramRectShadowCropTest {
    @Test fun croppedShadowMatchesFullFallbackAtClipAndFractionallyScaledTileEdges() {
        val region = PageRegion(.5f, .25f, .75f, .75f, 201, 241)
        val croppedGraphic = DiagramGraphic(diagram(), 800f, 480f)
        val fallbackGraphic = DiagramGraphic(diagram("vector-effect=\"non-scaling-stroke\""), 800f, 480f)
        val noShadowGraphic = DiagramGraphic(diagram(effect = "none"), 800f, 480f)
        croppedGraphic.use { cropped -> fallbackGraphic.use { fallback -> noShadowGraphic.use { control ->
            val cancellation = CancellationSignal()
            val actual = cropped.rasterRegion(region, 800, 480, cancellation)
            val original = fallback.rasterRegion(region, 800, 480, cancellation)
            val plain = control.rasterRegion(region, 800, 480, cancellation)
            try {
                assertEquals(region.width, actual.width)
                assertEquals(region.height, actual.height)
                val croppedPixels = pixels(actual)
                val fallbackPixels = pixels(original)
                val unfilteredPixels = pixels(plain)
                val channels = intArrayOf(16, 8, 0)
                var halo = 0
                for (index in croppedPixels.indices) {
                    val pixel = croppedPixels[index]
                    if (Color.red(pixel) < Color.red(unfilteredPixels[index]) - 5) halo++
                    for (shift in channels) {
                        val difference = abs((pixel ushr shift and 255) - (fallbackPixels[index] ushr shift and 255))
                        if (difference > 2) fail("Different mask sampling at $index / $shift")
                    }
                }
                assertTrue("Outside source must still cast into the visible tile", halo > 30)
                assertEquals(Color.WHITE, actual.getPixel(0, 141)) // Clipped below the filter's visible area.
            } finally {
                plain.recycle()
                original.recycle()
                actual.recycle()
            }
        } } }
    }

    @Test fun preCancelledShadowRasterDoesNotPublishAndGraphicCanBeRetried() {
        var completed = 0
        DiagramGraphic(diagram(), 800f, 480f, onRasterReady = { completed++ }).use { graphic ->
            val cancelled = CancellationSignal().apply { cancel() }
            assertThrows(OperationCanceledException::class.java) { graphic.raster(400, cancelled).recycle() }
            assertEquals(0, completed)
            val rendered = graphic.raster(400, CancellationSignal())
            rendered.recycle()
            assertEquals(1, completed)
        }
    }

    private fun diagram(attributes: String = "", effect: String = "drop-shadow(7px 1px 2px rgba(20,80,140,1))") =
        """<svg xmlns="http://www.w3.org/2000/svg" width="800" height="480" viewBox="0 0 800 480">
            <defs><clipPath id="window"><rect x="401" y="120" width="199" height="125"/></clipPath></defs>
            <g clip-path="url(#window)"><rect x="350" y="156" width="48" height="140"
                transform="translate(.25 .5)" fill="#824020" filter="$effect" $attributes/></g>
            </svg>"""

    private fun pixels(bitmap: Bitmap): IntArray = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
}
