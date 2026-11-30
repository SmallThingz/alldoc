package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSheetRasterTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun wrappersPreserveNativeSupportArgumentsAndBorrowedPixels() {
        val snapshot = File.createTempFile("native-sheet-capability-", ".xlsx", context.cacheDir)
        val image = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val viewport = SheetViewport(3, 512.0, 256.0, 1.25, 8, 6)
        val settings = ThemeSettings()
        val signal = CancellationSignal()
        val admitted = listOf(Rect(1, 2, 7, 6))
        val admission = SheetRenderAdmission(setOf("visible"))
        val regions = listOf(RasterRegion(.1f, .2f, .8f, .9f))
        var callbacks = 0
        val callback: (Bitmap, List<RasterRegion>?) -> Unit = { original, hints ->
            assertSame(image, original)
            assertSame(regions, hints)
            assertEquals(Color.CYAN, original.getPixel(2, 2))
            callbacks++
        }
        var calls = 0
        val capability = object : NativeSheetRaster {
            override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings,
                signal: CancellationSignal, admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?,
                admission: SheetRenderAdmission<*>?): Bitmap {
                assertSame(expectedViewport, viewport)
                assertSame(expectedSettings, settings)
                assertSame(expectedSignal, signal)
                assertSame(expectedAdmitted, admitted)
                assertSame(expectedCallback, onOriginal)
                assertSame(expectedAdmission, admission)
                calls++
                onOriginal?.invoke(image, regions)
                return image
            }
            private val expectedViewport = viewport
            private val expectedSettings = settings
            private val expectedSignal = signal
            private val expectedAdmitted = admitted
            private val expectedCallback = callback
            private val expectedAdmission = admission
        }
        val delegate = Workbook(capability)
        try {
            val notes = withDocumentNotes(delegate, snapshot)
            assertNotSame(delegate, notes)
            assertSame(capability, notes.nativeSheetRaster)
            OwnedSession(notes, snapshot).use { session ->
                val borrowed = requireNotNull(session.nativeSheetRaster)
                assertSame(capability, borrowed)
                assertSame(image, borrowed.renderSheetWithOriginal(viewport, settings, signal, admitted, callback, admission))
                assertEquals(1, calls)
                assertEquals(1, callbacks)
                assertEquals(0, delegate.fallbackCalls)
                assertEquals(0, delegate.closes)
                assertTrue(snapshot.exists())
                assertFalse(image.isRecycled)
            }
            assertEquals(1, delegate.closes)
            assertFalse(snapshot.exists())
            assertFalse("Only the caller owns the rendered bitmap", image.isRecycled)
        } finally { image.recycle(); snapshot.delete() }
    }

    @Test fun unsupportedWrappedWorksheetKeepsGenericRenderingDespiteProviderMembership() {
        val snapshot = File.createTempFile("generic-sheet-capability-", ".xlsx", context.cacheDir)
        val delegate = Workbook(null)
        var image: Bitmap? = null
        try {
            val notes = withDocumentNotes(delegate, snapshot)
            assertTrue(notes.info.supportsSheets)
            assertNull(notes.nativeSheetRaster)
            OwnedSession(notes, snapshot).use { session ->
                assertTrue(session.info.supportsSheets)
                assertNull(session.nativeSheetRaster)
                image = session.renderSheet(SheetViewport(3, 0.0, 0.0, 1.0, 8, 6), ThemeSettings(), CancellationSignal())
                assertEquals(1, delegate.fallbackCalls)
                assertEquals(0, delegate.closes)
                assertFalse(requireNotNull(image).isRecycled)
            }
            assertEquals(1, delegate.closes)
            assertFalse(snapshot.exists())
            assertFalse(requireNotNull(image).isRecycled)
        } finally { image?.recycle(); snapshot.delete() }
    }

    private class Workbook(override val nativeSheetRaster: NativeSheetRaster?) : DocumentSession, NativeSheetRasterSource {
        override val info = DocumentInfo("Worksheet", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "XLSX", 0, true, "STRUCTURED", supportsSheets = true)
        var fallbackCalls = 0
        var closes = 0
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            fallbackCalls++
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("No page render belongs to this worksheet regression")
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes++ }
    }
}
