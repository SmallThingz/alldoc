package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.ImageSession
import app.smallthingz.alldoc.engine.OwnedSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PreviewSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real saved-image decoder/model/wrappers; the existing opener seam excludes container parsing. */
@RunWith(AndroidJUnit4::class)
class ReaderSavedPreviewRasterReuseTest {
    @Test fun cappedSavedJpegReusesPublishedBaseAcrossSettledAndAnimatedZoom() {
        for (mode in listOf(ReadingMode.ORIGINAL, ReadingMode.ADAPTIVE)) {
            lateinit var opened: Opened
            lateinit var base: Bitmap
            ReaderPersistenceTest().Fixture().use { fixture ->
                opened = open(fixture, 640, 480, ThemeSettings(mode, paper = false, tint = false))
                base = page(fixture)
                assertEquals(640, base.width)
                assertEquals(480, base.height)
                val before = pixels(base)
                val requests = opened.session.widths.toList()
                assertEquals(listOf(720), requests.filter { it >= 720 })
                assertTrue("The real smaller cover decode must leave the base proof usable",
                    requests.any { it < 640 })
                for ((value, animated) in listOf(2f to false, 3f to true, 1f to true, 4f to false)) {
                    zoom(fixture, value, animated)
                    fixture.act {
                        assertEquals(value, it.viewport.zoom, 0f)
                        assertSame(base, it.pageImages[0]?.bitmap)
                        assertFalse(it.pageLoading)
                        assertNull(it.error)
                        assertNull(it.pageImages[0]?.renderedLabels)
                    }
                    assertFalse(base.isRecycled)
                    assertArrayEquals(before, pixels(base))
                    assertEquals("Nominal width changes must not decode the capped source again",
                        requests, opened.session.widths.toList())
                }
                val impostor = requireNotNull(base.copy(requireNotNull(base.config), false))
                try {
                    assertFalse("Equal pixels from another bitmap do not prove ownership",
                        opened.session.matchesCachedPageRaster(0, impostor, 1440))
                } finally { impostor.recycle() }
                assertTrue(opened.session.matchesCachedPageRaster(0, base, 1440))
                assertEquals(opened.sourceHash, sha(opened.original))
            }
            assertEquals(1, opened.session.closes.get())
            assertFalse("Closed ImageSession must reject the previously published base",
                opened.session.matchesCachedPageRaster(0, base, 1440))
            assertFalse("OwnedSession retires its private input", opened.snapshot.exists())
        }
    }

    @Test fun savedJpegStillUpgradesBelowItsCeilingAndRendersOwnedDetail() {
        val settings = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)
        lateinit var opened: Opened
        ReaderPersistenceTest().Fixture().use { fixture ->
            opened = open(fixture, 2000, 1500, settings)
            val fit = page(fixture)
            assertEquals(720, fit.width)
            assertEquals(540, fit.height)
            zoom(fixture, 2f, true)
            val larger = page(fixture)
            assertNotSame(fit, larger)
            assertEquals(1440, larger.width)
            assertEquals(1080, larger.height)
            assertEquals(listOf(720, 1440), opened.session.widths.filter { it >= 720 })
            comparePage(opened.original, larger, 1440, settings)

            zoom(fixture, 3f, false)
            val capped = page(fixture)
            assertNotSame(larger, capped)
            assertEquals(2000, capped.width)
            assertEquals(1500, capped.height)
            assertEquals(listOf(720, 1440, 2160), opened.session.widths.filter { it >= 720 })
            comparePage(opened.original, capped, 2160, settings)
            val requests = opened.session.widths.toList()
            zoom(fixture, 4f, true)
            assertSame(capped, page(fixture))
            assertEquals(requests, opened.session.widths.toList())

            val wanted = PageRegion(.2f, .2f, .7f, .7f, 480, 360)
            settle(fixture) { it.requestVisibleRegions(mapOf(0 to wanted)) }
            lateinit var detail: ReaderPageDetail
            fixture.act {
                detail = requireNotNull(it.pageDetails[0])
                assertSame(capped, it.pageImages[0]?.bitmap)
                assertTrue(pageDetailCovers(detail.region, wanted, 1))
                assertEquals("EMBEDDED_PREVIEW_ONLY", it.info?.fidelity)
                assertFalse(requireNotNull(it.info).textAvailable)
                assertFalse(requireNotNull(it.info).supportsRenderedLabels)
            }
            assertEquals(listOf(detail.region), opened.session.details.toList())
            assertNotSame(capped, detail.bitmap)
            val signal = CancellationSignal()
            ImageSession(opened.original, "reference.key", "image/jpeg", signal).use { reference ->
                // The model adds its production halo. Compare that actual crop, not the requested crop.
                val expected = requireNotNull(reference.renderRegionWithContext(0, detail.region, settings, signal, null))
                try { assertArrayEquals(pixels(expected), pixels(detail.bitmap)) }
                finally { expected.recycle() }
            }
            assertEquals("Detail must not cause another full-page decode", requests, opened.session.widths.toList())
            settle(fixture) { it.requestVisibleRegions(emptyMap()) }
            assertEquals(opened.sourceHash, sha(opened.original))
        }
        assertEquals(1, opened.session.closes.get())
        assertFalse(opened.snapshot.exists())
    }

    private data class Opened(val session: CountedSession, val original: File, val snapshot: File, val sourceHash: String)

    private fun open(fixture: ReaderPersistenceTest.Fixture, width: Int, height: Int, settings: ThemeSettings): Opened {
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        val original = File(fixture.context.root, "saved-preview.jpg")
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(source)
            val paint = Paint()
            for (y in 0 until height step 31) for (x in 0 until width step 37) {
                paint.color = Color.rgb((x + 3 * y) % 256, (2 * x + y) % 256, (x + y + 89) % 256)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + 37).toFloat(), (y + 31).toFloat(), paint)
            }
            original.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
        } finally { source.recycle() }
        val hash = sha(original)
        val uri = Uri.fromFile(original)
        val snapshot = File(fixture.context.root, "owned-preview.jpg")
        lateinit var counted: CountedSession
        val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
            signal.throwIfCanceled()
            original.copyTo(snapshot)
            val image = ImageSession(snapshot, "saved.key", "image/jpeg", signal)
            counted = CountedSession(OwnedSession(PreviewSession(image, "key", "application/vnd.apple.keynote",
                "QuickLook/Thumbnail.jpg", emptyList()), snapshot))
            PreparedDocument(hash, original.length(), "saved.key", counted.info.mimeType, counted, uri, null)
        }
        fixture.act {
            it.setAppearance(settings)
            ReaderModel::class.java.declaredMethods.single { method -> method.name == "openDocument" }
                .apply { isAccessible = true }.invoke(it, uri, null, opener)
        }
        fixture.await { it.info != null && !it.loading }
        settle(fixture) { it.choosePageView(false); it.requestVisiblePages(0..0); it.setRenderWidth(720) }
        return Opened(counted, original, snapshot, hash)
    }

    private class CountedSession(private val delegate: DocumentSession) : DocumentSession by delegate {
        val widths = CopyOnWriteArrayList<Int>()
        val details = CopyOnWriteArrayList<PageRegion>()
        val closes = AtomicInteger()
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            check(Looper.myLooper() != Looper.getMainLooper())
            widths += width
            return delegate.renderPage(index, width, settings, signal)
        }
        override fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings,
            signal: CancellationSignal, context: RegionThemeContext?): Bitmap? {
            check(Looper.myLooper() != Looper.getMainLooper())
            details += region
            return delegate.renderRegionWithContext(index, region, settings, signal, context)
        }
        override fun close() { closes.incrementAndGet(); delegate.close() }
    }

    private fun zoom(fixture: ReaderPersistenceTest.Fixture, value: Float, animated: Boolean) = settle(fixture) {
        if (animated) it.setZoomAnimation(true)
        it.updateViewport(it.viewport.copy(zoom = value))
        if (animated) it.setZoomAnimation(false)
    }

    private fun workerJob(reader: ReaderModel, name: String): Job? {
        val task = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
    }

    private fun settle(fixture: ReaderPersistenceTest.Fixture, action: (ReaderModel) -> Unit) {
        var jobs = emptyList<Job>()
        fixture.act {
            action(it)
            jobs = listOfNotNull(workerJob(it, "rendering"), workerJob(it, "detailing")).distinct()
        }
        // A retained base keeps pageLoading=false during upgrades: join the actual workers.
        runBlocking { withTimeout(15_000) { jobs.forEach { it.join() } } }
        fixture.await { reader ->
            !reader.loading && !reader.pageLoading && reader.pageImages[0] != null &&
                listOf("rendering", "detailing").all { workerJob(reader, it)?.isCompleted != false }
        }
    }

    private fun page(fixture: ReaderPersistenceTest.Fixture): Bitmap {
        lateinit var bitmap: Bitmap
        fixture.act { bitmap = requireNotNull(it.pageImages[0]).bitmap }
        return bitmap
    }

    private fun comparePage(file: File, actual: Bitmap, width: Int, settings: ThemeSettings) {
        val signal = CancellationSignal()
        ImageSession(file, "reference.key", "image/jpeg", signal).use { reference ->
            val expected = reference.renderPage(0, width, settings, signal)
            try { assertArrayEquals(pixels(expected), pixels(actual)) }
            finally { expected.recycle() }
        }
    }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
}
