package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument as PdfWriter
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Pixel preservation is a fallback contract, not proof of semantic PDF dark-mode support. */
@RunWith(AndroidJUnit4::class)
class PdfSessionColorPreservationTest {
    @Test fun flattenedPageAndRegionColorsDoNotDependOnReadingMode() = withPdf { session ->
        val signal = CancellationSignal()
        for (width in listOf(240, 720)) {
            val original = session.renderPage(0, width, ThemeSettings(ReadingMode.ORIGINAL), signal)
            try {
                for (mode in ReadingMode.entries) {
                    val settings = ThemeSettings(mode).resolved(true)
                    val candidate = session.renderPage(0, width, settings, signal)
                    try { assertTrue("page $width/$mode", original.sameAs(candidate)) }
                    finally { candidate.recycle() }
                    assertNull(session.pageThemeContext(0, settings, signal))
                }
            } finally { original.recycle() }
            val region = PageRegion(.05f, .20f, .80f, .70f, width, width)
            val originalRegion = session.renderRegion(0, region, ThemeSettings(ReadingMode.ORIGINAL), signal)
            try {
                val pixels = IntArray(originalRegion.width * originalRegion.height)
                originalRegion.getPixels(pixels, 0, originalRegion.width, 0, 0,
                    originalRegion.width, originalRegion.height)
                assertTrue("crop includes the blue embedded image", pixels.any {
                    Color.blue(it) > Color.red(it) + 100 && Color.green(it) > Color.red(it) + 50
                })
                for (mode in ReadingMode.entries) {
                    val candidate = session.renderRegion(0, region, ThemeSettings(mode).resolved(true), signal)
                    try { assertTrue("region $width/$mode", originalRegion.sameAs(candidate)) }
                    finally { candidate.recycle() }
                }
            } finally { originalRegion.recycle() }
        }
    }

    @Test fun canceledAndInvalidThemeCallsReleaseOwnedPixelsAndFreshCallsRecover() = withPdf { session ->
        val settings = ThemeSettings(ReadingMode.ADAPTIVE)
        val canceled = CancellationSignal().apply { cancel() }
        val canceledImage = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertThrows(OperationCanceledException::class.java) { session.themePage(0, canceledImage, settings, canceled) }
        assertTrue(canceledImage.isRecycled)
        val invalidImage = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertThrows(IllegalArgumentException::class.java) { session.themePage(1, invalidImage, settings, CancellationSignal()) }
        assertTrue(invalidImage.isRecycled)
        val current = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertSame(current, session.themePage(0, current, settings, CancellationSignal()))
        assertFalse(current.isRecycled)
        current.recycle()
        session.close()
        assertThrows(IllegalStateException::class.java) { session.pageThemeContext(0, settings, CancellationSignal()) }
        val closedImage = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertThrows(IllegalStateException::class.java) { session.themePage(0, closedImage, settings, CancellationSignal()) }
        assertTrue(closedImage.isRecycled)
    }

    private fun withPdf(block: (PdfSession) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-color-contract-", ".pdf", context.cacheDir)
        try {
            val writer = PdfWriter()
            try {
                val page = writer.startPage(PdfWriter.PageInfo.Builder(240, 320, 0).create())
                page.canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 18f }
                page.canvas.drawText("Readable source text", 12f, 32f, paint)
                val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(Color.rgb(30, 120, 210))
                    page.canvas.drawBitmap(image, 30f, 80f, null)
                } finally { image.recycle() }
                paint.color = Color.YELLOW
                page.canvas.drawRect(80f, 80f, 180f, 140f, paint)
                writer.finishPage(page)
                file.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            val pdf = PdfDocument.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name)
            PdfSession(pdf, file.name, emptyList()).use(block)
        } finally { file.delete() }
    }
}
