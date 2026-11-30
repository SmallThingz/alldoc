package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.OfficeRasterDiagnostics
import app.smallthingz.alldoc.engine.OfficeSession
import app.smallthingz.alldoc.engine.OwnedSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.withDocumentNotes
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentPreviewDiagnosticsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun wrappedNativeCoversSkipMetadataAndPreserveAuthoredPixels() {
        for (pdf in listOf(true, false)) {
            val snapshot = File.createTempFile("preview-diagnostics-", if (pdf) ".pdf" else ".pptx", context.cacheDir)
            val delegate = RasterSession(pdf = pdf)
            val original = png(delegate.image)
            val generation = delegate.image.generationId
            try {
                snapshot.writeText("owned preview fixture")
                OwnedSession(withDocumentNotes(delegate, snapshot), snapshot).use { session ->
                    val cover = DocumentPreviews.nativePageCover(session, 0, CancellationSignal(), 32, 24)
                    try {
                        assertSame(delegate.image, cover.image)
                        assertNull(cover.regions) // Unknown coverage, not a claim of image-free content.
                        assertNull(cover.shadow)
                        for (mode in ReadingMode.entries) {
                            assertSame(cover.image, BitmapTheme.apply(cover.image, ThemeSettings(mode),
                                CancellationSignal(), cover.regions, shadow = cover.shadow))
                        }
                        assertEquals(generation, cover.image.generationId)
                        assertArrayEquals(original, png(cover.image))
                        assertEquals(1, delegate.renders)
                        assertEquals(0, delegate.regionReads)
                        assertEquals(0, delegate.shadowReads)
                        assertEquals(0, delegate.closes)
                        assertEquals("owned preview fixture", snapshot.readText())
                        assertFalse(delegate.image.isRecycled)
                    } finally { cover.recycle() }
                    assertTrue(delegate.image.isRecycled)
                    assertEquals(0, delegate.closes)
                }
                assertEquals(1, delegate.closes)
                assertFalse(snapshot.exists())
            } finally {
                delegate.releaseBitmap()
                snapshot.delete()
            }
        }
    }

    @Test fun cancelledWrappedCoverReleasesItsUnpublishedImageWithoutMetadataCalls() {
        val snapshot = File.createTempFile("preview-diagnostics-", ".pdf", context.cacheDir)
        val delegate = RasterSession(cancelAfterRender = true)
        try {
            OwnedSession(withDocumentNotes(delegate, snapshot), snapshot).use { session ->
                assertThrows(OperationCanceledException::class.java) {
                    DocumentPreviews.nativePageCover(session, 0, CancellationSignal(), 32, 24)
                }
                assertEquals(1, delegate.renders)
                assertEquals(0, delegate.regionReads)
                assertEquals(0, delegate.shadowReads)
                assertTrue(delegate.image.isRecycled)
                assertEquals(0, delegate.closes)
                assertTrue(snapshot.exists())
            }
            assertEquals(1, delegate.closes)
            assertFalse(snapshot.exists())
        } finally {
            delegate.releaseBitmap()
            snapshot.delete()
        }
    }

    @Test fun alreadyCancelledCoverDoesNotRenderOrTakeOwnershipOfAnImage() {
        val delegate = RasterSession()
        try {
            assertThrows(OperationCanceledException::class.java) {
                DocumentPreviews.nativePageCover(delegate, 0, CancellationSignal().apply { cancel() }, 32, 24)
            }
            assertEquals(0, delegate.renders)
            assertEquals(0, delegate.regionReads)
            assertEquals(0, delegate.shadowReads)
            assertFalse(delegate.image.isRecycled)
        } finally { delegate.releaseBitmap() }
    }

    @Test fun metadataFreeCoverUsesExistingCacheFormatWithoutChangingPngBytes() {
        val folder = File.createTempFile("preview-cover-cache-", "", context.cacheDir).apply {
            check(delete()); check(mkdir())
        }
        val delegate = RasterSession()
        try {
            val original = png(delegate.image)
            val file = File(folder, "${"a".repeat(64)}.png")
            val cover = DocumentPreviews.nativePageCover(delegate, 0, CancellationSignal(), 32, 24)
            try {
                DocumentPreviews.write(folder, file, cover.image, cover.regions,
                    shadow = cover.shadow, fontDependency = PreviewFontDependency.NONE)
                assertArrayEquals(original, file.readBytes())
                val cached = requireNotNull(DocumentPreviews.readCached(file, width = 32, height = 24,
                    acceptsFonts = { it == PreviewFontDependency.NONE }))
                try {
                    assertNull(cached.regions)
                    assertNull(cached.shadow)
                    assertEquals(PreviewFontDependency.NONE, cached.fontDependency)
                    assertTrue(cover.image.sameAs(cached.image))
                } finally { cached.recycle() }
                assertFalse(cover.image.isRecycled)
                assertEquals(0, delegate.regionReads)
                assertEquals(0, delegate.shadowReads)
            } finally { cover.recycle() }
            assertTrue(delegate.image.isRecycled)
        } finally { delegate.releaseBitmap(); folder.deleteRecursively() }
    }

    private fun png(image: Bitmap): ByteArray = ByteArrayOutputStream().use { output ->
        check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        output.toByteArray()
    }

    private class RasterSession(private val pdf: Boolean = true, private val cancelAfterRender: Boolean = false) :
        DocumentSession, OfficeRasterDiagnostics {
        val image = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 4 until 20) for (x in 4 until 28) setPixel(x, y, Color.rgb(175, 175, 175))
        }
        override val info = DocumentInfo("Preview fixture",
            if (pdf) "application/pdf" else "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            if (pdf) "pdf" else "PPTX", 1, false, "ORIGINAL_LAYOUT")
        var renders = 0
            private set
        var regionReads = 0
            private set
        var shadowReads = 0
            private set
        var closes = 0
            private set
        override fun pageAspect(index: Int, signal: CancellationSignal) = .75f
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            assertEquals(0, index)
            assertEquals(32, width)
            assertEquals(ReadingMode.ORIGINAL, settings.mode)
            renders++
            if (cancelAfterRender) signal.cancel()
            return image
        }
        override fun pageShadow(index: Int, bitmap: Bitmap, signal: CancellationSignal): Bitmap? {
            shadowReads++
            error("Cover must not request a diagnostic shadow or re-render its receipt")
        }
        override fun rasterRegions(index: Int, signal: CancellationSignal): List<RasterRegion>? {
            regionReads++
            error("Cover must not request the potentially expensive PDF content scan")
        }
        override fun renderRegionRaster(index: Int, region: PageRegion, signal: CancellationSignal,
            withShadow: Boolean): OfficeSession.RegionRaster? = error("Cover must not render another region")
        override fun text(signal: CancellationSignal): String = error("No text should be requested")
        override fun json(signal: CancellationSignal): String = error("No JSON should be requested")
        override fun close() { closes++ }
        fun releaseBitmap() { if (!image.isRecycled) image.recycle() }
    }
}
