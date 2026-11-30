package app.smallthingz.alldoc.theme

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.PageRegion
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SemanticRasterPreservationTest {
    @Test fun pdfWithOnlyRasterBoundsPreservesEveryPixelAtBaseAndDetailScales() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("semantic-raster-", ".pdf", context.cacheDir)
        val signal = CancellationSignal()
        val original = ThemeSettings(ReadingMode.ORIGINAL)
        val settings = ReadingMode.entries.flatMap { mode ->
            ImageTreatment.entries.map { treatment -> ThemeSettings(mode, treatment) }
        }
        try {
            file.writeBytes(insetImagePdf())
            DocumentEngine.openSnapshot(context, file, "semantic-raster.pdf", "application/pdf", signal).use { session ->
                assertEquals(listOf(RasterRegion(.25f, .25f, .75f, .75f)), session.rasterRegions(0, signal))
                for (size in listOf(256, 512)) {
                    val raw = session.renderPage(0, size, original, signal)
                    try {
                        assertEquals("Authored vector fill outside the image",
                            Color.BLACK, raw.getPixel(size * 3 / 16, size * 3 / 16))
                        assertEquals("White page outside the image", Color.WHITE, raw.getPixel(size / 8, size / 2))
                        assertEquals("White rim inside the image",
                            Color.WHITE, raw.getPixel(size / 4 + size / 32, size / 2))
                        val center = raw.getPixel(size / 2, size / 2)
                        assertTrue("The fixture must decode chromatic image pixels",
                            Color.blue(center) - Color.red(center) > 80)
                        for (appearance in settings) {
                            val base = session.renderPage(0, size, appearance, signal)
                            try { assertPlane("base $size $appearance", raw, base) }
                            finally { base.recycle() }
                        }
                    } finally { raw.recycle() }
                }

                // One viewport sees the vector fill, blank paper and image together.
                // The other viewport lies entirely inside the image.
                val crossing = PageRegion(.125f, .125f, .625f, .625f, 512, 512)
                val interior = PageRegion(.375f, .375f, .625f, .625f, 512, 512)
                for (region in listOf(crossing, interior)) {
                    val raw = requireNotNull(session.renderRegion(0, region, original, signal))
                    try {
                        if (region == crossing) {
                            assertEquals("Authored vector fill in detail", Color.BLACK, raw.getPixel(64, 64))
                            assertEquals("White page in detail", Color.WHITE, raw.getPixel(32, 64))
                        }
                        for (appearance in settings) {
                            val detail = requireNotNull(session.renderRegionWithContext(0, region, appearance, signal, null))
                            try { assertPlane("detail $region $appearance", raw, detail) }
                            finally { detail.recycle() }
                        }
                    } finally { raw.recycle() }
                }
            }
        } finally { file.delete() }
    }

    private fun assertPlane(label: String, raw: Bitmap, mapped: Bitmap) {
        assertEquals(label, raw.width, mapped.width)
        assertEquals(label, raw.height, mapped.height)
        val expected = IntArray(raw.width)
        val actual = IntArray(raw.width)
        for (y in 0 until raw.height) {
            raw.getPixels(expected, 0, raw.width, 0, y, raw.width, 1)
            mapped.getPixels(actual, 0, mapped.width, 0, y, mapped.width, 1)
            assertArrayEquals("$label row $y", expected, actual)
        }
    }

    private fun insetImagePdf(): ByteArray {
        val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            image.eraseColor(Color.WHITE)
            for (y in 8 until 56) for (x in 8 until 56) {
                image.setPixel(x, y, Color.rgb(18 + x % 16, 56 + y % 32, 190 + (x + y) % 48))
            }
            ByteArrayOutputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 100, it))
                it.toByteArray()
            }
        } finally { image.recycle() }

        fun bytes(value: String) = value.toByteArray(Charsets.US_ASCII)
        fun stream(data: ByteArray, dictionary: String = "") =
            bytes("<< /Length ${data.size} $dictionary >>\nstream\n") + data + bytes("\nendstream")
        val objects = listOf(
            bytes("<< /Type /Catalog /Pages 2 0 R >>"),
            bytes("<< /Type /Pages /Kids [3 0 R] /Count 1 >>"),
            bytes("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 256 256] " +
                "/Resources << /XObject << /Photo 5 0 R >> >> /Contents 4 0 R >>"),
            stream(bytes("0 0 0 rg 40 200 16 16 re f q 128 0 0 128 64 64 cm /Photo Do Q")),
            stream(jpeg, "/Type /XObject /Subtype /Image /Width 64 /Height 64 " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode"),
        )
        return ByteArrayOutputStream().use { out ->
            out.write(bytes("%PDF-1.4\n"))
            val offsets = objects.mapIndexed { index, data ->
                out.size().also {
                    out.write(bytes("${index + 1} 0 obj\n"))
                    out.write(data)
                    out.write(bytes("\nendobj\n"))
                }
            }
            val xref = out.size()
            out.write(bytes("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n"))
            offsets.forEach { out.write(bytes("${it.toString().padStart(10, '0')} 00000 n \n")) }
            out.write(bytes("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n"))
            out.toByteArray()
        }
    }
}
