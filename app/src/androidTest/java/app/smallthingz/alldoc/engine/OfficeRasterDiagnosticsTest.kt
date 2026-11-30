package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfficeRasterDiagnosticsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun ownedNotesWrapperPreservesPairedRastersAndCallerOwnership() {
        val snapshot = File.createTempFile("raster-diagnostics-", ".pptx", context.cacheDir)
        val original = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        val pageMask = Bitmap.createBitmap(8, 6, Bitmap.Config.ALPHA_8)
        val regionBitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        val regionMask = Bitmap.createBitmap(4, 3, Bitmap.Config.ALPHA_8)
        val bitmaps = listOf(original, pageMask, regionBitmap, regionMask)
        val paired = OfficeSession.RegionRaster(regionBitmap, regionMask, null, "paired receipt")
        val unmasked = OfficeSession.RegionRaster(regionBitmap, null, null, "unmasked receipt")
        val region = PageRegion(.1f, .2f, .8f, .9f, 4, 3)
        val signal = CancellationSignal()
        var pageCalls = 0
        val regionFlags = mutableListOf<Boolean>()
        val delegate = object : StubSession(), OfficeRasterDiagnostics {
            override fun pageShadow(index: Int, bitmap: Bitmap, signal: CancellationSignal): Bitmap? {
                assertEquals(3, index)
                assertSame(original, bitmap)
                assertSame(expectedSignal, signal)
                pageCalls++
                return pageMask
            }
            override fun renderRegionRaster(index: Int, region: PageRegion, signal: CancellationSignal,
                withShadow: Boolean): OfficeSession.RegionRaster? {
                assertEquals(5, index)
                assertSame(expectedRegion, region)
                assertSame(expectedSignal, signal)
                regionFlags += withShadow
                return if (withShadow) paired else unmasked
            }
            private val expectedRegion = region
            private val expectedSignal = signal
        }
        try {
            snapshot.writeText("owned diagnostic fixture")
            val notes = withDocumentNotes(delegate, snapshot)
            assertNotSame(delegate, notes)
            assertTrue(notes.info.supportsNotes)
            OwnedSession(notes, snapshot).use { session ->
                val diagnostics = session as OfficeRasterDiagnostics
                assertSame(pageMask, diagnostics.pageShadow(3, original, signal))
                val rendered = diagnostics.renderRegionRaster(5, region, signal, withShadow = true)
                assertSame(paired, rendered)
                assertSame(regionBitmap, rendered?.bitmap)
                assertSame(regionMask, rendered?.shadow)
                assertSame(unmasked, diagnostics.renderRegionRaster(5, region, signal, withShadow = false))
                val cancelled = CancellationSignal().apply { cancel() }
                for (wrapper in listOf(notes as OfficeRasterDiagnostics, diagnostics)) {
                    assertThrows(OperationCanceledException::class.java) { wrapper.pageShadow(3, original, cancelled) }
                    assertThrows(OperationCanceledException::class.java) { wrapper.renderRegionRaster(5, region, cancelled, true) }
                }
                assertEquals(1, pageCalls)
                assertEquals(listOf(true, false), regionFlags)
                assertEquals(0, delegate.closeCount)
                assertEquals("owned diagnostic fixture", snapshot.readText())
                bitmaps.forEach { assertFalse(it.isRecycled) }
            }
            assertEquals(1, delegate.closeCount)
            assertFalse(snapshot.exists())
            bitmaps.forEach { assertFalse(it.isRecycled) }
        } finally {
            bitmaps.forEach { it.recycle() }
            snapshot.delete()
        }
    }

    @Test fun unsupportedDiagnosticsReturnNullAndStillHonorCancellation() {
        val snapshot = File.createTempFile("raster-diagnostics-", ".pptx", context.cacheDir)
        val original = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        val delegate = StubSession()
        val region = PageRegion(.1f, .2f, .8f, .9f, 4, 3)
        try {
            val notes = withDocumentNotes(delegate, snapshot)
            OwnedSession(notes, snapshot).use { session ->
                val diagnostics = session as OfficeRasterDiagnostics
                val signal = CancellationSignal()
                assertNull(diagnostics.pageShadow(0, original, signal))
                assertNull(diagnostics.renderRegionRaster(0, region, signal, withShadow = true))
                signal.cancel()
                for (wrapper in listOf(notes as OfficeRasterDiagnostics, diagnostics)) {
                    assertThrows(OperationCanceledException::class.java) { wrapper.pageShadow(0, original, signal) }
                    assertThrows(OperationCanceledException::class.java) { wrapper.renderRegionRaster(0, region, signal, true) }
                }
                assertEquals(0, delegate.closeCount)
                assertTrue(snapshot.exists())
                assertFalse(original.isRecycled)
            }
            assertEquals(1, delegate.closeCount)
            assertFalse(snapshot.exists())
            assertFalse(original.isRecycled)
        } finally {
            original.recycle()
            snapshot.delete()
        }
    }

    private open class StubSession : DocumentSession {
        override val info = DocumentInfo("Diagnostic fixture", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "PPTX", 6, false, "VISUAL_BEST_EFFORT")
        var closeCount = 0
            private set
        override fun text(signal: CancellationSignal): String = error("No text should be requested")
        override fun json(signal: CancellationSignal): String = error("No JSON should be requested")
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Diagnostics must not trigger another render")
        override fun close() { closeCount++ }
    }
}
