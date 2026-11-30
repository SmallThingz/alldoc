package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagramCssShadowTest {
    private val emitted = "drop-shadow(1px 2px 2px rgba(185, 185, 185, 1))"

    @Test fun ownedMermaidA1ShowsGaussianHaloAndRetainsItsArtwork() {
        // Exact native generated SVG from the owned Start → Review → Done A1 diagram.
        val authored = InstrumentationRegistry.getInstrumentation().context.assets
            .open("diagrams/mermaid-neo-a1.svg").bufferedReader().use { it.readText() }
        val default = Regex("drop-shadow\\(1px\\s+2px\\s+2px\\s+rgba\\(185,\\s*185,\\s*185,\\s*1\\)\\)")
        assertEquals(5, default.findAll(authored).count())
        // The drawn glyph wrappers and paths must keep their actual priority annotations.
        assertEquals(18, Regex("filter:none!important").findAll(authored).count())
        val control = default.replace(authored, "none")
        DiagramGraphic(authored, 552f, 64f).use { graphic ->
            val actual = graphic.raster(552, CancellationSignal())
            val plain = DiagramGraphic(control, 552f, 64f).use { it.raster(552, CancellationSignal()) }
            val bottom = PageRegion(0f, 57f / 64f, 1f, 1f, 552, 7)
            val tile = graphic.rasterRegion(bottom, 552, 64, CancellationSignal())
            val roundedTile = graphic.rasterRegion(bottom.copy(width = 551), 552, 64, CancellationSignal())
            try {
                assertEquals(552, actual.width)
                assertEquals(64, actual.height)
                for (x in listOf(84, 276, 468)) {
                    assertEquals(plain.getPixel(x, 26), actual.getPixel(x, 26))
                    assertTrue(plain.getPixel(x, 26) != Color.WHITE)
                    assertTrue("Expected outlined label ink near x=$x", (x - 33..x + 33).any { inkX ->
                        (25..43).any { inkY -> Color.red(actual.getPixel(inkX, inkY)) < 110 }
                    })
                    val falloff = (58..62 step 2).map { y ->
                        assertEquals(Color.WHITE, plain.getPixel(x, y))
                        val pixel = actual.getPixel(x, y)
                        assertEquals(Color.red(pixel), Color.green(pixel))
                        assertEquals(Color.red(pixel), Color.blue(pixel))
                        assertTrue(kotlin.math.abs(Color.red(pixel) - Color.red(tile.getPixel(x, y - 57))) <= 2)
                        val roundedPixel = roundedTile.getPixel(x * 551 / 552, y - 57)
                        assertTrue(kotlin.math.abs(Color.red(pixel) - Color.red(roundedPixel)) <= 5)
                        Color.red(pixel)
                    }
                    assertTrue("First halo band: $falloff", falloff[0] in 202..238)
                    assertTrue("Second halo band: $falloff", falloff[1] in 232..251)
                    assertTrue("Outer halo band: $falloff", falloff[2] in 250..255)
                    assertTrue(falloff[0] + 5 < falloff[1] && falloff[1] < falloff[2])
                }
            } finally {
                roundedTile.recycle()
                tile.recycle()
                plain.recycle()
                actual.recycle()
            }
        }
    }

    @Test fun cssShadowRespectsComputedNoneAndRejectsUnsupportedEffects() {
        val supported = raster(emitted)
        val overridden = raster(emitted, ".node .shape { filter:none; }")
        val dormant = raster("url(https://example.invalid/filter)", ".node .shape { filter:none; }")
        try {
            assertEquals(0xffc02010.toInt(), supported.getPixel(30, 25))
            assertEquals(overridden.getPixel(30, 25), supported.getPixel(30, 25))
            assertTrue(supported.getPixel(30, 32) != Color.WHITE)
            assertEquals(Color.WHITE, overridden.getPixel(30, 32))
            assertEquals(Color.WHITE, dormant.getPixel(30, 32))
        } finally {
            supported.recycle()
            overridden.recycle()
            dormant.recycle()
        }
        for (unsupported in listOf(
            "url(https://example.invalid/filter)", "url(#missing)", "blur(2px)",
            "$emitted blur(2px)", "drop-shadow(1px 2px -2px rgba(185,185,185,1))",
            "drop-shadow(1em 2px 2px rgba(185,185,185,1))",
            "drop-shadow(1px 2px 999px rgba(185,185,185,1))",
            "drop-shadow(1px 2px 2px rgba(185,185,185,2))",
        )) {
            assertThrows("Applied effect must fail: $unsupported", IllegalArgumentException::class.java) {
                raster(unsupported).recycle()
            }
        }
    }

    @Test fun cssShadowUsesAuthoredOffsetColorAndAlpha() {
        val actual = raster("drop-shadow(0px 7px 1.5px rgba(0,80,170,.5))")
        try {
            assertEquals(Color.WHITE, actual.getPixel(30, 8))
            assertEquals(0xffc02010.toInt(), actual.getPixel(30, 25))
            val shadow = actual.getPixel(30, 33)
            assertTrue(Color.red(shadow) in 120..142)
            assertTrue(Color.green(shadow) in 161..180)
            assertTrue(Color.blue(shadow) in 205..222)
        } finally {
            actual.recycle()
        }
    }

    @Test fun subpixelSigmaRetainsABlurredEdge() {
        val actual = raster("drop-shadow(0px 0px .5px rgba(0,0,0,1))")
        val sharp = raster("drop-shadow(0px 0px 0px rgba(0,0,0,1))")
        try {
            assertEquals(Color.WHITE, sharp.getPixel(30, 30))
            assertTrue(Color.red(actual.getPixel(30, 30)) in 200..253)
            assertEquals(sharp.getPixel(30, 25), actual.getPixel(30, 25))
        } finally {
            sharp.recycle()
            actual.recycle()
        }
    }

    private fun raster(filter: String, override: String = ""): Bitmap {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="64" height="48" viewBox="0 0 64 48">
            <style>.shape {filter:$filter;} $override</style>
            <g class="node"><rect class="shape" x="12" y="12" width="36" height="18" fill="#c02010"/></g>
            </svg>"""
        return DiagramGraphic(svg, 64f, 48f).use { it.raster(64, CancellationSignal()) }
    }
}
