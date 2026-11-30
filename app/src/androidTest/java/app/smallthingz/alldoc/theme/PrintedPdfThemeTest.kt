package app.smallthingz.alldoc.theme

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.pdf.PdfDocument
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrintedPdfThemeTest {
    @Test fun actualPrintedPdfPreservesInsetImageAndSurroundingPage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("theme/office-normal-print.pdf").use { it.readBytes() }
        assertEquals(245071, bytes.size)
        assertEquals("e320d0aa5a67fca8a09f2a735a25cf29760c56e4109dacdd1a98f73f2ab09657",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        val file = File.createTempFile("printed-theme-", ".pdf", context.cacheDir)
        try {
            file.writeBytes(bytes)
            PdfDocument.configure(context)
            PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name).use { pdf ->
                assertEquals(2, pdf.pageCount)
                val signal = CancellationSignal()
                // The system clip is the complete 612x792 page. Its image is genuinely inset;
                // no producer/name special case or fabricated full-page footprint is acceptable.
                val regions = requireNotNull(pdf.rasterRegions(0, signal)) {
                    "The actual printed PDF's nonrestricting clip must retain proven image bounds"
                }
                val image = regions.single()
                assertEquals(25.894f / 612f, image.left, .000001f)
                assertEquals(0f, image.top, 0f)
                assertEquals((25.894f + 560.212f) / 612f, image.right, .000001f)
                assertEquals(1f, image.bottom, 0f)
                val source = pdf.renderPage(0, 1080, signal)
                try {
                    val generation = source.generationId
                    val original = bitmapStorage(source)
                    val region = PageRegion(0f, 0f, .25f, .25f, 512, 512)
                    val detail = pdf.renderRegion(0, region, signal)
                    try {
                        val detailPixels = bitmapStorage(detail)
                        val detailGeneration = detail.generationId
                        for (settings in bitmapThemeSettings()) {
                            val themeContext = BitmapTheme.prepareContext(source, settings, signal, regions)
                            assertNull(themeContext.scans)
                            assertNull(themeContext.pdfPanel)
                            assertSame(source, BitmapTheme.apply(source, settings, signal, regions))
                            assertSame(source, BitmapTheme.applySerial(source, settings, signal, context = themeContext))
                            assertSame(source, BitmapTheme.apply(source, settings, signal, context = themeContext, pdfCover = true))
                            assertSame(detail, BitmapTheme.apply(detail, settings, signal, context = themeContext, region = region))
                        }
                        assertArrayEquals(detailPixels, bitmapStorage(detail))
                        assertEquals(detailGeneration, detail.generationId)
                        assertFalse(detail.isRecycled)
                    } finally { detail.recycle() }
                    assertArrayEquals(original, bitmapStorage(source))
                    assertEquals(generation, source.generationId)
                    assertFalse(source.isRecycled)
                } finally { source.recycle() }
            }
            assertArrayEquals("The opened exported PDF remains unchanged", bytes, file.readBytes())
        } finally { file.delete() }
    }
}
