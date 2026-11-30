package app.smallthingz.alldoc.theme

import app.smallthingz.alldoc.engine.PageRegion

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.rasterRegionsFor
import org.junit.Assert.*
import org.junit.Test

class RasterRegionThemeTest {
    private fun asset(name: String, width: Int, height: Int): Bitmap {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("theme/$name.rgb").use { it.readBytes() }
        assertEquals(width * height * 3, bytes.size)
        val colors = IntArray(width * height) { at -> Color.rgb(bytes[at * 3].toInt() and 255,
            bytes[at * 3 + 1].toInt() and 255, bytes[at * 3 + 2].toInt() and 255) }
        return Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
    }

    @Test fun rasterMetadataCannotChangeFlattenedPageOrDetailPixels() {
        val source = asset("office-heading", 640, 40)
        val crop = Bitmap.createBitmap(source, 160, 10, 320, 20)
        val geometry = PageRegion(.25f, .25f, .75f, .75f, crop.width, crop.height)
        try {
            val original = bitmapStorage(source)
            val detail = bitmapStorage(crop)
            val generation = source.generationId
            val detailGeneration = crop.generationId
            val coverages = listOf(null, emptyList(), listOf(RasterRegion(.125f, .25f, .625f, .75f)),
                listOf(RasterRegion(0f, 0f, 1f, 1f)), listOf(RasterRegion(Float.NaN, 0f, 1f, 1f)))
            for (settings in bitmapThemeSettings()) for (coverage in coverages) {
                val signal = CancellationSignal()
                val context = BitmapTheme.prepareContext(source, settings, signal, coverage, null, inferPdfPanel = true)
                assertSame(settings, context.settings)
                assertNull(context.sourceRegions)
                assertNull(context.backdrops)
                assertNull(context.sourceBounds)
                assertNull(context.scans)
                assertNull(context.ink)
                assertNull(context.pdfPanel)
                for (y in 0 until context.height) for (x in 0 until context.width) {
                    assertEquals(PixelTheme.Tile.KEEP, context.treatment(x, y))
                }
                assertSame(source, BitmapTheme.apply(source, settings, signal, rasterRegions = coverage))
                assertSame(source, BitmapTheme.apply(source, settings, signal, context = context))
                assertSame(crop, BitmapTheme.apply(crop, settings, signal, rasterRegions = coverage, context = context, region = geometry))
            }
            assertArrayEquals(original, bitmapStorage(source))
            assertArrayEquals(detail, bitmapStorage(crop))
            assertEquals(generation, source.generationId)
            assertEquals(detailGeneration, crop.generationId)
        } finally { crop.recycle(); source.recycle() }
    }

    @Test fun sourceMetadataAcquisitionIncludesExplicitImagePoliciesButSkipsBypassModes() {
        var requests = 0
        val hints = listOf(RasterRegion(.2f, .1f, .8f, .9f))
        val session = object : app.smallthingz.alldoc.engine.DocumentSession {
            override val info = app.smallthingz.alldoc.engine.DocumentInfo("Owned", "application/pdf", "PDF", 1, false, "fixture")
            override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion> {
                signal.throwIfCanceled(); assertEquals(0, index); requests++; return hints
            }
            override fun text(signal: CancellationSignal) = ""
            override fun json(signal: CancellationSignal) = "{}"
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                error("Metadata admission must not render a second page")
            override fun close() = Unit
        }
        for (policy in ImageTreatment.entries) for (mode in ReadingMode.entries) {
            val before = requests
            val selected = policy != ImageTreatment.RECOLOR && mode != ReadingMode.ORIGINAL && mode != ReadingMode.INVERT
            assertEquals(if (selected) hints else null, session.rasterRegionsFor(0, ThemeSettings(mode, policy), CancellationSignal()))
            assertEquals(before + if (selected) 1 else 0, requests)
        }
        assertThrows(android.os.OperationCanceledException::class.java) {
            session.rasterRegionsFor(0, ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.KEEP), CancellationSignal().apply { cancel() })
        }
    }

}
