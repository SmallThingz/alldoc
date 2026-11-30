package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramNeoLookTest {
    @Test fun groupedDraftAndPreviewCastShadowsOnThePlanningPanel() {
        val asset = InstrumentationRegistry.getInstrumentation().context.assets
        val source = asset.open("diagrams/neo-grouped-flow.svg").bufferedReader().use { it.readText() }
        val selector = "#merman [data-look=\"neo\"].node rect,#merman [data-look=\"neo\"].cluster rect,#merman [data-look=\"neo\"].node polygon"
        val effect = "drop-shadow(1px 2px 2px rgba(185, 185, 185, 1))"
        val rule = "$selector{stroke:#9370DB;filter:$effect;}"
        assertEquals(1, Regex(Regex.escape(rule)).findAll(source).count())
        val withShadows = raster(source)
        try {
            val plain = raster(source.replace(rule, rule.replace(effect, "none")))
            try {
                assertEquals(947, withShadows.width)
                assertEquals(278, withShadows.height)
                for (centerX in listOf(216, 731)) {
                    // Interior fill and label ink are identical. Only the exterior halo varies.
                    assertEquals(Color.rgb(236, 236, 255), withShadows.getPixel(centerX, 138))
                    for (y in 146..184) for (x in centerX - 30..centerX + 30) {
                        assertEquals(plain.getPixel(x, y), withShadows.getPixel(x, y))
                    }
                    // Bottom edge is y=214 at this viewport. Background is the pale Planning panel.
                    val background = Color.rgb(255, 255, 222)
                    for (y in listOf(217, 222, 233)) assertEquals(background, plain.getPixel(centerX, y))
                    val near = Color.red(withShadows.getPixel(centerX, 217))
                    val middle = Color.red(withShadows.getPixel(centerX, 222))
                    val far = Color.red(withShadows.getPixel(centerX, 233))
                    assertTrue("Expected a fading gray shadow under x=$centerX, found $near,$middle,$far",
                        near in 195..243 && middle >= near + 3 && far >= middle && far >= 252)
                }
            } finally { plain.recycle() }
        } finally { withShadows.recycle() }
    }

    private fun raster(source: String): Bitmap = DiagramGraphic(source, 473.6f, 139f).use {
        it.raster(947, CancellationSignal())
    }
}
