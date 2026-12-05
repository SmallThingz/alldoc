package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument as PdfWriter
import android.graphics.pdf.PdfRenderer
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.engine.DocumentOutlineEntry
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.OwnedSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PdfReaderBase
import app.smallthingz.alldoc.engine.PdfReaderDisplay
import app.smallthingz.alldoc.engine.PdfReaderDisplayOwner
import app.smallthingz.alldoc.engine.PdfReaderSource
import app.smallthingz.alldoc.engine.PdfSession
import app.smallthingz.alldoc.pdf.PageSize
import app.smallthingz.alldoc.pdf.PdfDocument
import app.smallthingz.alldoc.pdf.PdfPlatform
import app.smallthingz.alldoc.pdf.RasterPage
import app.smallthingz.alldoc.pdf.memoizePdfSourceColor
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** ReaderModel state and ownership tests, including a counted platform-backed PDF prefetch. */
@RunWith(AndroidJUnit4::class)
class ReaderPdfSourceStateTest {
    private class MetadataSession(pages: Int = 2) : Session() {
        override val info = super.info.copy(pageCount = pages, supportsOutline = true, supportsNotes = true)
        val chapter = DocumentOutlineEntry("Chapter", 1)
        val comment = DocumentNote("Comment", page = 0)
        val outlines = AtomicInteger()
        val noteReads = AtomicInteger()
        @Volatile var beforeAspect: (Int, CancellationSignal) -> Unit = { _, _ -> }

        override fun pageAspect(index: Int, signal: CancellationSignal): Float {
            beforeAspect(index, signal)
            return super.pageAspect(index, signal)
        }

        override fun outline(signal: CancellationSignal): List<DocumentOutlineEntry> {
            signal.throwIfCanceled()
            outlines.incrementAndGet()
            return listOf(chapter)
        }

        override fun notes(signal: CancellationSignal): DocumentNotes {
            signal.throwIfCanceled()
            noteReads.incrementAndGet()
            return DocumentNotes(listOf(comment))
        }

        fun loaded(reader: ReaderModel) = reader.outline == listOf(chapter) && reader.notes.entries == listOf(comment)

        fun assertOnce() {
            assertEquals(1, outlines.get())
            assertEquals(1, noteReads.get())
        }
    }

    private fun startTwoVisible(h: Harness) = h.act { reader ->
        reader.requestVisiblePages(0..1)
        reader.setRenderWidth(720)
    }

    private fun assertDeferred(reader: ReaderModel, session: MetadataSession) {
        assertSame(session.bases.first().image, reader.pageImages[0]?.bitmap)
        assertNull(reader.pageImages[1])
        assertFalse(reader.contentsLoading)
        assertTrue(reader.outline.isEmpty())
        assertFalse(reader.notesLoading)
        assertTrue(reader.notes.entries.isEmpty())
    }

    @Test fun documentRouteRebindKeepsVisibleNeighborRetryWhileCurrentPageIsBlank() {
        val session = MetadataSession(pages = 3)
        Harness(session, zoom = 2f).use { h ->
            val blank = h.gate()
            session.beforeAspect = { page, _ ->
                if (page == 1) error("Visible neighbor unavailable")
                if (page == 2) blank.block()
            }
            h.start()
            h.act { it.requestVisiblePages(0..1) }
            h.await { 1 in it.failedPages && idle(it) }
            lateinit var reader: ReaderModel
            h.act { reader = it }
            launchReaderTestActivity().use { scenario ->
                h.act {
                    it.requestVisiblePages(1..2)
                    it.updateCurrentPage(2)
                }
                blank.awaitEntered()
                try {
                    scenario.onActivity { activity ->
                        val route = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                        try {
                            activity.setContentView(route.view)
                            assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
                            assertTrue(reader.readerVisible && !reader.loading)
                            assertEquals(2, reader.page)
                            assertFalse(2 in reader.failedPages)
                            assertNull(reader.pageImages[2])
                            assertNull(reader.error)
                            assertTrue(1 in reader.failedPages)
                            route.bind(true)
                            // Inspect the route's synchronous rebind before RecyclerView posts a new range.
                            assertTrue("Rebinding must preserve the visible neighbor's Retry", 1 in reader.failedPages)
                        } finally { route.dispose() }
                    }
                } finally { blank.open() }
            }
        }
    }

    @Test fun automaticPdfMetadataYieldsToSecondVisibleBase() {
        val session = MetadataSession()
        Harness(session).use { h ->
            val b = h.gate()
            session.beforeAspect = { page, _ -> if (page == 1) b.block() }
            startTwoVisible(h)
            b.awaitEntered()
            h.act { assertDeferred(it, session) }
            b.open()
            h.await { session.loaded(it) && idle(it) && 1 in it.pageImages }
            h.act {
                val base = session.bases.single { call -> call.page == 1 }
                assertSame(base.image, it.pageImages[1]?.bitmap)
                assertSame(base.source, it.pageImages[1]?.pdfSource)
                assertEquals(base.color, base.image.getPixel(0, 0))
                session.assertOnce()
            }
        }
    }

    @Test fun explicitModelRequestsAdmitPdfMetadataWhileVisibleBaseIsBlocked() {
        val session = MetadataSession()
        Harness(session).use { h ->
            val b = h.gate()
            session.beforeAspect = { page, _ -> if (page == 1) b.block() }
            startTwoVisible(h)
            b.awaitEntered()
            h.act { reader ->
                assertDeferred(reader, session)
                // Exercise the loader entry points; toolbar visibility has a separate UI contract.
                reader.loadContents(reader.documentId)
                reader.setNotesVisible(true, reader.documentId)
            }
            h.await(session::loaded)
            b.open()
            h.await { idle(it) && 1 in it.pageImages }
            session.assertOnce()
        }
    }

    @Test fun fitZoomNarrowingAdmitsMetadataWhileSameAdjacentBaseStaysBlocked() {
        val session = MetadataSession()
        Harness(session, zoom = 1f).use { h ->
            val b = h.gate()
            lateinit var active: CancellationSignal
            session.beforeAspect = { page, signal -> if (page == 1) { active = signal; b.block() } }
            startTwoVisible(h)
            b.awaitEntered()
            h.act { reader ->
                assertDeferred(reader, session)
                val job = requireNotNull(taskJob(reader, "rendering"))
                reader.requestVisiblePages(0..0)
                assertTrue(reader.contentsLoading || reader.outline.isNotEmpty())
                assertTrue(reader.notesLoading || reader.notes.entries.isNotEmpty())
                assertSame(job, taskJob(reader, "rendering"))
                assertFalse(active.isCanceled)
            }
            h.await(session::loaded)
            h.act { assertNull(it.pageImages[1]); assertFalse(active.isCanceled) }
            b.open()
            h.await { idle(it) && 1 in it.pageImages }
            assertEquals(1, session.bases.count { it.page == 1 })
            session.assertOnce()
        }
    }

    @Test fun failedVisiblePdfBaseAdmitsMetadataBeforeAdjacentWorkAndAllowsRetry() {
        val session = MetadataSession(pages = 3)
        Harness(session, zoom = 1f).use { h ->
            val b = h.gate()
            val c = h.gate()
            val visits = AtomicInteger()
            var admittedAtC = false
            session.beforeAspect = { page, _ ->
                if (page == 1 && visits.incrementAndGet() == 1) {
                    b.block()
                    error("Second page unavailable")
                }
                if (page == 2) {
                    h.act { reader ->
                        admittedAtC = 1 in reader.failedPages &&
                            (reader.contentsLoading || reader.outline.isNotEmpty()) &&
                            (reader.notesLoading || reader.notes.entries.isNotEmpty())
                    }
                    c.block()
                }
            }
            startTwoVisible(h)
            b.awaitEntered()
            h.act { assertDeferred(it, session) }
            b.open()
            c.awaitEntered()
            assertTrue("Both scans must be admitted by the first optional aspect lookup", admittedAtC)
            h.await(session::loaded)
            h.act { assertNull(it.pageImages[2]); assertTrue(1 in it.failedPages) }
            c.open()
            h.await { idle(it) && 2 in it.pageImages }
            h.act { it.retryPage(1, it.documentId) }
            h.await { idle(it) && 1 in it.pageImages && 1 !in it.failedPages }
            assertEquals(2, visits.get())
            session.assertOnce()
        }
    }

    @Test(timeout = 20_000)
    fun visiblePdfBaseSuppressedFailureRestartsAfterFitMotionSettles() {
        val session = MetadataSession()
        Harness(session, zoom = 1f).use { h ->
            val firstAttempt = h.gate()
            val attempts = AtomicInteger()
            session.beforeAspect = { page, _ ->
                if (page == 1 && attempts.incrementAndGet() == 1) {
                    firstAttempt.block()
                    error("Second page unavailable during fit movement")
                }
            }
            startTwoVisible(h)
            firstAttempt.awaitEntered()
            val original = session.bases.single()
            h.act { reader ->
                assertEquals(0, reader.page)
                assertEquals(1f, reader.viewport.zoom, 0f)
                assertSame(original.image, reader.pageImages[0]?.bitmap)
                assertNull(reader.pageImages[1])
                reader.setZoomAnimation(true)
            }
            firstAttempt.open()
            h.await(::idle)
            h.act { reader ->
                assertEquals("Motion must defer another attempt", 1, attempts.get())
                assertNull(reader.pageImages[1])
                assertTrue("A failure suppressed during motion must not publish Retry", reader.failedPages.isEmpty())
                // Leave the page, fitted pose and visible range unchanged.
                reader.setZoomAnimation(false)
            }
            h.await { 1 in it.pageImages && idle(it) }
            h.act { reader ->
                assertEquals(2, attempts.get())
                assertEquals(listOf(0, 1), session.bases.map { it.page })
                val resumed = session.bases.last()
                assertSame(original.image, reader.pageImages[0]?.bitmap)
                assertSame(original.source, reader.pageImages[0]?.pdfSource)
                assertSame(resumed.image, reader.pageImages[1]?.bitmap)
                assertSame(resumed.source, reader.pageImages[1]?.pdfSource)
                assertEquals(resumed.color, resumed.image.getPixel(0, 0))
                assertTrue(reader.failedPages.isEmpty())
                assertTrue(session.details.isEmpty())
            }
        }
    }

    @Test fun coldOriginalReaderUsesTheAuthoredPageSizedByTheSameOpen() {
        val session = Session(authored = true)
        Harness(session, ReadingMode.ORIGINAL).use { h ->
            h.start()
            h.act { reader ->
                val image = requireNotNull(reader.pageImages[0])
                assertEquals(1, session.authoredRenders.size)
                assertEquals(0, session.aspectCalls.get())
                assertSame(session.authoredRenders.single(), image.bitmap)
                assertEquals(image.bitmap.width, image.renderWidth)
                assertEquals(.5f, requireNotNull(reader.pageAspects[0]), 0f)
                assertEquals(Color.CYAN, image.bitmap.getPixel(0, 0))
                assertNull(image.pdfSource)
                assertTrue(session.bases.isEmpty())
                assertFalse(reader.pageLoading)
            }
        }
    }

    @Test(timeout = 20_000)
    fun exactWidthPdfMarginFallbackReusesTheAuthoredProbeOnlyAfterMemoProof() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("pdf-margin-probe-", ".pdf", context.cacheDir)
        try {
            val writer = PdfWriter()
            try {
                val page = writer.startPage(PdfWriter.PageInfo.Builder(300, 420, 0).create())
                // Non-paper corners make the authored detector retain the full dimensions.
                page.canvas.drawColor(Color.CYAN)
                page.canvas.drawRect(100f, 120f, 200f, 300f, Paint().apply { color = Color.MAGENTA })
                writer.finishPage(page)
                source.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            fun base(memoized: Boolean): Bitmap {
                val platform = openCountingPlatform(source)
                var copy: Bitmap? = null
                try {
                    openCountedDocument(source, platform).use { pdf ->
                        if (memoized) memoizePdfSourceColor(pdf, 0)
                        val authored = PdfSession(pdf, source.name, emptyList())
                        val session = object : Session() {
                            override val info = super.info.copy(pageCount = 1, supportsMargins = true)
                            override val pdfReaderDisplay: PdfReaderDisplay get() = authored
                            override fun pageAspect(index: Int, signal: CancellationSignal) = authored.pageAspect(index, signal)
                            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                                assertEquals(ReadingMode.ORIGINAL, settings.mode)
                                return authored.renderPage(index, width, settings, signal)
                            }
                            override fun close() {
                                try { authored.close() } finally { super.close() }
                            }
                        }
                        Harness(session, ReadingMode.ADAPTIVE, zoom = 1f).use { h ->
                            h.act { it.setHideMargins(true) }
                            h.start()
                            h.act { reader ->
                                assertTrue(reader.hideMargins)
                                val image = requireNotNull(reader.pageImages[0])
                                val draws = platform.forPage(0).mapNotNull { it.bitmap }
                                assertEquals(if (memoized) 1 else 2, draws.size)
                                assertSame(draws.last(), image.bitmap)
                                if (!memoized) assertTrue(draws.first().isRecycled)
                                assertTrue(platform.leases.all { it.closed })
                                assertNull(image.crop)
                                assertEquals(720, image.renderWidth)
                                assertEquals(720, image.bitmap.width)
                                assertEquals(1008, image.bitmap.height)
                                assertFalse(requireNotNull(image.pdfSource).applied)
                                assertEquals(Color.CYAN, image.bitmap.getPixel(1, 1))
                                assertEquals(Color.MAGENTA, image.bitmap.getPixel(360, 504))
                                copy = checkNotNull(image.bitmap.copy(Bitmap.Config.ARGB_8888, false))
                            }
                        }
                    }
                    return checkNotNull(copy)
                } catch (failure: Throwable) {
                    copy?.recycle()
                    throw failure
                }
            }
            val cold = base(memoized = false)
            try {
                val warm = base(memoized = true)
                try { assertTrue("Reuse must preserve every authored pixel", cold.sameAs(warm)) }
                finally { warm.recycle() }
            } finally { cold.recycle() }
        } finally { source.delete() }
    }

    @Test(timeout = 20_000)
    fun originalPdfBaseIsRetainedWhenZoomRequestsTheSameCappedRaster() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("pdf-capped-base-", ".pdf", context.cacheDir)
        try {
            val writer = PdfWriter()
            try {
                val page = writer.startPage(PdfWriter.PageInfo.Builder(300, 450, 0).create())
                page.canvas.drawColor(Color.CYAN)
                writer.finishPage(page)
                source.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            val platform = openCountingPlatform(source)
            openCountedDocument(source, platform).use { pdf ->
                val authored = PdfSession(pdf, source.name, emptyList())
                val session = object : Session() {
                    override val info = super.info.copy(pageCount = 1)
                    override val pdfReaderDisplay: PdfReaderDisplay get() = authored
                    override fun pageAspect(index: Int, signal: CancellationSignal) = authored.pageAspect(index, signal)
                    override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                        authored.renderPage(index, width, settings, signal)
                    override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                        assertEquals(ReadingMode.ORIGINAL, settings.mode)
                        return authored.themePage(index, bitmap, settings, signal)
                    }
                    override fun close() {
                        try { authored.close() } finally { super.close() }
                    }
                }
                Harness(session, ReadingMode.ORIGINAL, zoom = 1f).use { h ->
                    val baseWidth = 771
                    val budget = 48L * 1024 * 1024
                    h.act { reader ->
                        reader.requestVisiblePages(0..0)
                        reader.setRenderWidth(baseWidth)
                    }
                    h.await { reader -> reader.pageImages[0] != null && idle(reader) }
                    val fit = requireNotNull(platform.forPage(0).single().bitmap)
                    assertEquals(771, fit.width)
                    assertEquals(1156, fit.height)
                    fun settleZoom(zoom: Float) {
                        h.act { reader ->
                            reader.setZoomAnimation(true)
                            reader.updateViewport(reader.viewport.copy(zoom = zoom))
                            reader.setZoomAnimation(false)
                        }
                        h.await { reader -> reader.viewport.zoom == zoom && idle(reader) }
                    }
                    settleZoom(3f)
                    val afterGrowth = platform.forPage(0)
                    assertEquals("A genuinely larger PDF raster must still draw", 2, afterGrowth.size)
                    val capped = requireNotNull(afterGrowth.last().bitmap)
                    assertEquals(2309, capped.width)
                    assertEquals(3464, capped.height)
                    h.act { reader ->
                        val base = requireNotNull(reader.pageImages[0])
                        assertSame(capped, base.bitmap)
                        assertEquals(2313, base.renderWidth)
                        // Source86 sizes its upgrade candidate from the rounded bitmap aspect.
                        val oldTarget = pageRenderWidth(baseWidth, 5f, capped.height.toFloat() / capped.width,
                            sideways = false, budget = budget)
                        assertEquals(2896, oldTarget)
                        assertTrue("Source86 must request another base draw for this fixture",
                            needsPageRaster(capped.allocationByteCount, budget, base.renderWidth, null) { oldTarget })
                        // The renderer uses unrounded source dimensions for this nominal target.
                        assertEquals(PageSize(2309, 3464), PageSize.fit(300, 450, oldTarget))
                    }

                    settleZoom(5f)
                    h.act { reader ->
                        assertEquals("No new platform page lease for the same capped raster", afterGrowth, platform.forPage(0))
                        assertSame(capped, reader.pageImages[0]?.bitmap)
                        assertEquals(Color.CYAN, capped.getPixel(capped.width / 2, capped.height / 2))
                        assertTrue(platform.leases.all { it.closed })
                    }
                }
            }
        } finally { source.delete() }
    }

    @Test(timeout = 20_000)
    fun pdfRasterUpgradeReusesKnownAspectWithoutPublishingCancelledPixels() {
        Harness().use { h ->
            h.start()
            val first = h.session.bases.single()
            assertEquals(1, h.session.aspectCalls.get())
            val blocked = h.gate()
            h.session.afterBase = { call -> if (call.ordinal == 2) blocked.block() }
            h.act { it.setRenderWidth(1080) }
            blocked.awaitEntered()
            val stale = h.session.bases[1]
            lateinit var retired: Job
            h.act { reader ->
                retired = requireNotNull(taskJob(reader, "rendering"))
                assertSame("A width upgrade must keep the existing drawable page", first.image, reader.bitmap)
                assertEquals("Known uncropped PDF geometry must not be queried again", 1, h.session.aspectCalls.get())
                assertTrue("The larger target must still produce new pixels", stale.image.width > first.image.width)
                reader.setAppearance(ThemeSettings(ReadingMode.HIGH_CONTRAST))
                assertTrue(retired.isCancelled)
                assertTrue(stale.signal.isCanceled)
            }
            blocked.open()
            h.await { reader -> retired.isCompleted && h.session.bases.size == 3 &&
                reader.bitmap === h.session.bases[2].image && idle(reader) }
            h.act { reader ->
                val replacement = h.session.bases[2]
                assertEquals("The new appearance reuses geometry, not old raster or source tokens", 1,
                    h.session.aspectCalls.get())
                assertTrue(stale.returned)
                assertTrue("Cancelled late raster must still be disposed", stale.image.isRecycled)
                assertNotSame(first.source, replacement.source)
                assertNotSame(stale.source, replacement.source)
                assertSame(replacement.source, reader.pageImages[0]?.pdfSource)
                assertSame(replacement.image, reader.bitmap)
                assertEquals(replacement.color, requireNotNull(reader.bitmap).getPixel(0, 0))
                assertFalse(replacement.image.isRecycled)
                assertEquals(.5f, requireNotNull(reader.pageAspects[0]), 0f)
                assertFalse(reader.pageLoading)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun coldVisibleOriginalFitUsesTighterBudgetAfterAspect() {
        val target = 3
        val aspects = mapOf(target to 3f)
        val aspectSignals = CopyOnWriteArrayList<CancellationSignal>()
        val draws = CopyOnWriteArrayList<Triple<Int, Bitmap, CancellationSignal>>()
        val session = object : Session(authored = true, rasterAspect = .25f, rasterAspects = aspects) {
            override val info = super.info.copy(pageCount = 5)
            @Volatile var holdTargetAspect: () -> Unit = {}

            override fun pageAspect(index: Int, signal: CancellationSignal): Float {
                val aspect = super.pageAspect(index, signal)
                if (index == target) {
                    aspectSignals += signal
                    holdTargetAspect()
                }
                return aspect
            }

            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                signal.throwIfCanceled()
                assertEquals(ReadingMode.ORIGINAL, settings.mode)
                val height = (width * (aspects[index] ?: .25f)).toInt().coerceAtLeast(1)
                val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                if (index == target) draws += Triple(width, image, signal)
                return image
            }
        }
        Harness(session, ReadingMode.ORIGINAL, zoom = 1f).use { h ->
            val aspect = h.gate()
            session.holdTargetAspect = aspect::block
            h.act { reader ->
                reader.setZoomAnimation(true)
                reader.requestMeasuredPageDemand(1..2, 2, true, reader.documentId)
                reader.setRenderWidth(1600)
            }
            h.await { 1 in it.pageImages && 2 in it.pageImages && idle(it) }

            lateinit var left: Bitmap
            lateinit var reading: Bitmap
            h.act { reader ->
                left = reader.pageImages.getValue(1).bitmap
                reading = reader.pageImages.getValue(2).bitmap
                assertNull(reader.pageImages[target])
                assertNull(reader.pageAspects[target])
                assertTrue(aspectSignals.isEmpty())
                assertTrue(draws.isEmpty())
                reader.requestMeasuredPageDemand(2..3, 2, true, reader.documentId)
            }
            aspect.awaitEntered()
            val signal = aspectSignals.single()
            lateinit var job: Job
            h.act { reader ->
                job = requireNotNull(taskJob(reader, "rendering"))
                assertTrue(job.isActive)
                reader.requestMeasuredPageDemand(1..3, 2, true, reader.documentId)
                assertSame(job, taskJob(reader, "rendering"))
                assertTrue(job.isActive)
                assertFalse(signal.isCanceled)
                assertNull(reader.pageImages[target])
                assertTrue(draws.isEmpty())
                assertEquals(2, reader.page)
                assertSame(left, reader.pageImages[1]?.bitmap)
                assertSame(reading, reader.bitmap)
            }

            aspect.open()
            h.await { job.isCompleted && target in it.pageImages && idle(it) }
            val (firstWidth, first, firstSignal) = draws.single()
            h.act { reader ->
                assertFalse(job.isCancelled)
                assertFalse(signal.isCanceled)
                assertSame(signal, firstSignal)
                assertSame(first, reader.pageImages[target]?.bitmap)
                assertEquals(firstWidth, first.width)
                assertEquals(firstWidth * 3, first.height)
                assertEquals(firstWidth * firstWidth * 12, first.allocationByteCount)
                reader.setZoomAnimation(false)
            }
            h.await { idle(it) }
            h.act { reader ->
                assertEquals(listOf(915), draws.map { it.first })
                assertEquals(1, aspectSignals.size)
                assertSame(first, reader.pageImages[target]?.bitmap)
                assertEquals(10_046_700, first.allocationByteCount)
                assertFalse(first.isRecycled)
                assertSame(left, reader.pageImages[1]?.bitmap)
                assertSame(reading, reader.pageImages[2]?.bitmap)
                assertSame(reading, reader.bitmap)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun coldOriginalFitPrefetchUsesOneLeaseAndRespectsVisibleDemand() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("pdf-fit-prefetch-", ".pdf", context.cacheDir)
        val colors = intArrayOf(Color.CYAN, Color.MAGENTA, Color.GREEN, Color.YELLOW, Color.RED, Color.BLUE)
        try {
            val writer = PdfWriter()
            try {
                colors.forEachIndexed { index, color ->
                    val info = if (index == 4) PdfWriter.PageInfo.Builder(32, 1024, index)
                        else PdfWriter.PageInfo.Builder(400, 100 * (index + 1), index)
                    val page = writer.startPage(info.create())
                    page.canvas.drawColor(color)
                    writer.finishPage(page)
                }
                source.outputStream().use(writer::writeTo)
            } finally { writer.close() }
            val platform = openCountingPlatform(source)
            openCountedDocument(source, platform).use { pdf ->
                checkFitPrefetchLeases(PdfSession(pdf, source.name, emptyList()), platform, colors)
            }
            assertTrue("Each opened page must provide exact dimensions and close",
                platform.leases.all { it.widthRead && it.heightRead && it.closed })
        } finally {
            source.delete()
        }
    }

    private fun checkFitPrefetchLeases(authored: PdfSession, platform: CountingPdfPlatform, colors: IntArray) {
        val combinedAttempts = CopyOnWriteArrayList<Int>()
        val splitAspects = CopyOnWriteArrayList<Int>()
        val semanticRequests = CopyOnWriteArrayList<Int>()
        val session = object : Session(authored = true) {
            override val info = super.info.copy(pageCount = authored.info.pageCount, supportsMargins = true)
            override fun matchesCachedAuthoredRaster(index: Int, bitmap: Bitmap, widthForAspect: (Float) -> Int) =
                authored.matchesCachedAuthoredRaster(index, bitmap, widthForAspect)
            override fun pageAspect(index: Int, signal: CancellationSignal): Float {
                splitAspects += index
                return authored.pageAspect(index, signal)
            }
            override fun renderAuthoredPage(index: Int, signal: CancellationSignal, widthForAspect: (Float) -> Int): Bitmap? {
                combinedAttempts += index
                // Model the optional combined operation declining on a still-unmeasured page.
                return if (index == 3) null else authored.renderAuthoredPage(index, signal, widthForAspect)
            }
            override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                assertEquals(ReadingMode.ORIGINAL, settings.mode)
                return authored.renderPage(index, width, settings, signal)
            }
            override fun readerBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal,
                roughness: Int): PdfReaderBase {
                semanticRequests += index
                return authored.readerBase(index, width, paper, ink, signal, roughness)
            }
            override fun close() {
                try { authored.close() } finally { super.close() }
            }
        }
        Harness(session, ReadingMode.ORIGINAL, zoom = 1f).use { h ->
            val promote = h.gate()
            val retire = h.gate()
            val direct = h.gate()
            platform.afterRaster = { lease ->
                when (lease.page) {
                    1 -> promote.block()
                    2 -> if (platform.forPage(2).size == 1) retire.block() else direct.block()
                }
            }
            h.act { reader ->
                reader.requestVisiblePages(0..0)
                reader.setRenderWidth(720)
            }
            promote.awaitEntered() // Both branches arrive after an actual PDFium draw.
            assertEquals("Cold adjacent page must open once, for both geometry and raster", 1, platform.forPage(1).size)
            assertEquals(listOf(0, 1), combinedAttempts.toList())
            assertTrue(splitAspects.isEmpty())
            val first = checkNotNull(platform.forPage(0).single().bitmap)
            val promoted = platform.forPage(1).single()
            h.act { reader ->
                assertSame(first, reader.bitmap)
                assertNull(reader.pageAspects[1])
                val job = requireNotNull(taskJob(reader, "rendering"))
                reader.requestVisiblePages(0..1)
                assertSame("Visible promotion keeps the already classified prefetch", job, taskJob(reader, "rendering"))
                assertFalse(promoted.closed)
                assertNull(reader.pageAspects[1])
                assertNull(reader.pageImages[1])
            }
            promote.open()
            retire.awaitEntered()
            val retired = platform.forPage(2).single()
            lateinit var retiredJob: Job
            h.act { reader ->
                val visible = requireNotNull(reader.pageImages[1])
                assertTrue(promoted.closed)
                assertSame(promoted.bitmap, visible.bitmap)
                assertEquals(.5f, requireNotNull(reader.pageAspects[1]), 0f)
                assertEquals(720, visible.renderWidth)
                assertEquals(360, visible.bitmap.height)
                assertEquals(colors[1], visible.bitmap.getPixel(360, 180))
                assertNull(visible.pdfSource)
                retiredJob = requireNotNull(taskJob(reader, "rendering"))
                reader.requestVisiblePages(0..0)
                assertTrue(retiredJob.isCancelled)
            }
            retire.open()
            h.await { retired.closed && retired.bitmap?.isRecycled == true && retiredJob.isCompleted && idle(it) }
            h.act { reader ->
                assertNull(reader.pageImages[2])
                assertNull(reader.pageAspects[2])
                assertTrue(reader.failedPages.isEmpty())
                reader.requestVisiblePages(0..2)
            }
            direct.awaitEntered()
            h.act { reader ->
                // The canceled lease warmed platform dimensions, but not the model's aspect.
                // A new visible request publishes that geometry before this separate raster returns.
                assertEquals(.75f, requireNotNull(reader.pageAspects[2]), 0f)
                assertNull(reader.pageImages[2])
                assertEquals(listOf(2), splitAspects.toList())
                assertEquals(listOf(0, 1, 2), combinedAttempts.toList())
                assertEquals(2, platform.forPage(2).size)
            }
            direct.open()
            h.await { 3 in it.pageImages && idle(it) }
            h.act { reader ->
                assertEquals(listOf(0, 1, 2, 3), combinedAttempts.toList())
                assertEquals(listOf(2, 3), splitAspects.toList())
                val fallback = platform.forPage(3)
                assertEquals("Declined combined path uses geometry then raster", 2, fallback.size)
                assertNull(fallback.first().bitmap)
                assertTrue(fallback.all { it.closed })
                assertSame(fallback.last().bitmap, reader.pageImages[3]?.bitmap)
                assertEquals(1f, requireNotNull(reader.pageAspects[3]), 0f)
                assertEquals(colors[3], requireNotNull(reader.pageImages[3]).bitmap.getPixel(360, 360))
                val directlyVisible = requireNotNull(reader.pageImages[2])
                assertSame(platform.forPage(2).last().bitmap, directlyVisible.bitmap)
                assertEquals(540, directlyVisible.bitmap.height)
                assertEquals(colors[2], directlyVisible.bitmap.getPixel(360, 270))
                assertSame(first, reader.bitmap)
                assertSame(promoted.bitmap, reader.pageImages[1]?.bitmap)
                assertTrue(reader.failedPages.isEmpty())
                assertTrue(semanticRequests.isEmpty())
                assertTrue(platform.leases.all { it.closed })
                platform.afterRaster = {}
                reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
            }
            h.await { it.pageImages[0]?.pdfSource != null && idle(it) }
            h.act { reader ->
                val fallback = requireNotNull(reader.pageImages[0])
                assertFalse("Unavailable semantic export must retain authored rendering",
                    requireNotNull(fallback.pdfSource).applied)
                assertEquals(colors[0], fallback.bitmap.getPixel(360, 90))
                assertSame(platform.forPage(0).last().bitmap, fallback.bitmap)
                assertEquals(2, platform.forPage(0).size)
                assertEquals(listOf(0, 1, 2, 3), combinedAttempts.toList())
                assertEquals(listOf(0, 1, 2, 3), semanticRequests.toList())
                assertTrue(reader.failedPages.isEmpty())

                reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
            }
            h.await { it.pageImages[0]?.unscaledAuthoredPdf == true && idle(it) }
            h.act { it.requestVisiblePages(1..4) }
            h.await { it.pageImages[4] != null && idle(it) }
            val tallLeases = platform.forPage(4)
            val tall = tallLeases.mapNotNull { it.bitmap }.single()
            h.act { reader ->
                val base = requireNotNull(reader.pageImages[4])
                assertSame(tall, base.bitmap)
                assertEquals(256, base.renderWidth)
                assertEquals(256, tall.width)
                assertEquals(8192, tall.height)
                assertEquals(colors[4], tall.getPixel(128, 4096))
                // Four visible pages plus two neighbours gave this base 8 MiB.
                // With one visible page its budget doubles, but PDFium still draws 256 x 8192.
                reader.updateCurrentPage(4)
                reader.requestVisiblePages(4..4)
            }
            h.await { idle(it) }
            h.act { reader ->
                assertEquals("Narrowing the fit window must not redraw the same capped PDF page",
                    tallLeases, platform.forPage(4))
                assertSame(tall, reader.bitmap)
                assertFalse(tall.isRecycled)
            }
        }
    }

    private class CountingPdfPlatform(private val platform: PdfPlatform) : PdfPlatform by platform {
        class Lease(val page: Int) {
            @Volatile var bitmap: Bitmap? = null
            @Volatile var widthRead = false
            @Volatile var heightRead = false
            @Volatile var closed = false
        }

        val leases = CopyOnWriteArrayList<Lease>()
        @Volatile var afterRaster: (Lease) -> Unit = {}
        fun forPage(page: Int) = leases.filter { it.page == page }

        override fun openPage(index: Int): RasterPage {
            val opened = platform.openPage(index)
            val lease = Lease(index)
            leases += lease
            return object : RasterPage by opened {
                override val width: Int get() = opened.width.also { lease.widthRead = true }
                override val height: Int get() = opened.height.also { lease.heightRead = true }

                override fun render(bitmap: Bitmap, matrix: Matrix, mode: Int) {
                    assertEquals(PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY, mode)
                    opened.render(bitmap, matrix, mode)
                    lease.bitmap = bitmap
                    afterRaster(lease)
                }

                override fun close() {
                    opened.close()
                    lease.closed = true
                }
            }
        }
    }

    private fun openCountingPlatform(source: File): CountingPdfPlatform {
        val fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val platform = try { PdfPlatform.open(fd, null) } catch (failure: Throwable) {
            try { fd.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        return CountingPdfPlatform(platform)
    }

    private fun openCountedDocument(source: File, platform: CountingPdfPlatform, immutable: Boolean = true): PdfDocument = try {
        // Match PdfReaderGeometryTest's constructor seam. No export descriptor deliberately
        // exercises authored PDFium fallback when a semantic display request is made.
        PdfDocument::class.java.getDeclaredConstructor(PdfPlatform::class.java, String::class.java,
            ParcelFileDescriptor::class.java, String::class.java, File::class.java)
            .apply { isAccessible = true }
            .newInstance(platform, source.name, null, null, source.takeIf { immutable })
    } catch (failure: Throwable) {
        try { platform.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }

    @Test fun cancelledColdOriginalRasterCannotPublishAfterAppearanceChanges() {
        val session = Session(authored = true)
        Harness(session, ReadingMode.ORIGINAL).use { h ->
            val blocked = h.gate()
            session.afterAuthored = { blocked.block() }
            h.act { reader ->
                reader.requestVisiblePages(0..0)
                reader.setRenderWidth(720)
            }
            blocked.awaitEntered()
            val retired = session.authoredRenders.single()
            h.act { reader ->
                assertNull(reader.bitmap)
                reader.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE))
            }
            blocked.open()
            h.await { reader -> reader.bitmap != null && retired.isRecycled && idle(reader) }
            h.act { reader ->
                val replacement = session.bases.single()
                assertSame(replacement.image, reader.bitmap)
                assertSame(replacement.source, reader.pageImages[0]?.pdfSource)
                assertFalse(reader.pageLoading)
            }
        }
    }

    @Test(timeout = 20_000)
    fun backwardFitVisitsReusePublishedPdfBasesAcrossVisibleWindowChanges() {
        val session = object : Session() {
            override val info = super.info.copy(pageCount = 10)
        }
        Harness(session, zoom = 1f).use { h ->
            h.start()
            // Warm the real model scheduler, including its adjacent-page prefetch.
            for (page in 1..8) {
                h.act { it.goToPage(page) }
                h.await { reader ->
                    (page - 1..page + 1).all { it in reader.pageImages } && idle(reader)
                }
            }
            val originals = session.bases.associateBy { it.page }
            assertEquals("Each of ten pages must render exactly once during the forward visit",
                (0..9).toList(), session.bases.map { it.page })
            h.act { reader ->
                assertTrue("Cheap fit rasters must retain more than two history pages",
                    (0..9).all { it in reader.pageImages })
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= 48L * 1024 * 1024)
            }
            // An expired backend detail token alone must not invalidate drawable fit pixels.
            // Actual detail-triggered reacquisition is covered by the separate eviction test.
            session.evicted = originals.getValue(0).source
            for (page in 8 downTo 0) {
                h.act { reader ->
                    reader.goToPage(page)
                    reader.requestVisiblePages(page..page + 1)
                }
                h.await { idle(it) }
                h.act { reader ->
                    val original = originals.getValue(page)
                    val base = requireNotNull(reader.pageImages[page])
                    assertSame("Backward visit must reuse the exact published raster", original.image, base.bitmap)
                    assertSame("A fit-only revisit must keep its source token", original.source, base.pdfSource)
                    assertSame(original.image, reader.bitmap)
                    assertEquals(original.color, base.bitmap.getPixel(0, 0))
                    assertFalse(base.bitmap.isRecycled)
                    assertFalse(reader.pageLoading)
                    assertTrue(reader.failedPages.isEmpty())
                    // Clear/re-evaluate attempt guards at both two-row and one-row budgets.
                    repeat(3) {
                        reader.requestVisiblePages(page..page)
                        reader.requestVisiblePages(page..page + 1)
                    }
                }
                h.await { idle(it) }
                h.act { reader ->
                    assertEquals("Retained fit backscroll/window changes must not regenerate a base",
                        10, session.bases.size)
                    assertTrue("Fit-only visits must not ask for backend detail", session.details.isEmpty())
                    originals.forEach { (index, original) ->
                        assertSame(original.image, requireNotNull(reader.pageImages[index]).bitmap)
                        assertSame(original.source, requireNotNull(reader.pageImages[index]).pdfSource)
                    }
                }
            }
        }
    }

    @Test(timeout = 20_000)
    fun fitFlingPrefetchKeepsTheMostRecentBackscrollRasterUnderPressure() {
        val session = object : Session(rasterAspect = 297f / 210f) {
            override val info = super.info.copy(pageCount = 7)
        }
        val budget = 48L * 1024 * 1024
        Harness(session, zoom = 1f).use { h ->
            h.act {
                it.requestVisiblePages(0..0)
                it.setRenderWidth(1600)
            }
            h.await { it.pageImages.keys == setOf(0, 1) && idle(it) }
            val recent = session.bases.single { it.page == 1 }
            val bytes = recent.image.allocationByteCount.toLong()
            assertEquals(listOf(0, 1), session.bases.map { it.page })
            assertTrue("Three fit bases must fit, but not four", 3 * bytes <= budget && 4 * bytes > budget)

            fun moveDuringFling(reader: ReaderModel, pages: IntProgression) {
                reader.setZoomAnimation(true)
                for (page in pages) {
                    reader.requestVisiblePages(page..page)
                    reader.updateCurrentPage(page)
                }
            }
            h.act { reader ->
                moveDuringFling(reader, 1..4)
                assertNull("The landing page is first requested while still coasting", reader.bitmap)
                assertEquals(listOf(0, 1), session.bases.map { it.page })
                reader.setZoomAnimation(false)
            }
            h.await { it.pageImages[4] != null && idle(it) }
            h.act { reader ->
                assertEquals("Render the landing page before its two speculative neighbours",
                    listOf(0, 1, 4, 5, 3), session.bases.map { it.page })
                assertSame("The second neighbour must not evict the recent return page",
                    recent.image, reader.pageImages[1]?.bitmap)
                assertSame(recent.source, reader.pageImages[1]?.pdfSource)
                assertEquals(setOf(1, 4, 5), reader.pageImages.keys)
                assertTrue("Rejected speculative pixels must be disposed",
                    session.bases.single { it.page == 3 }.image.isRecycled)
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)

                moveDuringFling(reader, 3 downTo 1)
                assertSame("Reverse demand can display retained pixels before settlement", recent.image, reader.bitmap)
                assertFalse(reader.pageLoading)
                reader.setZoomAnimation(false)
            }
            h.await { idle(it) }
            h.act { reader ->
                assertSame(recent.image, reader.bitmap)
                assertEquals(recent.color, recent.image.getPixel(0, 0))
                assertEquals(1, session.bases.count { it.page == 1 })
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                assertTrue(reader.failedPages.isEmpty())
                assertTrue(session.details.isEmpty())
            }
        }
    }

    @Test
    fun originalImmutablePdfMemoizesRejectedFitNeighborAndRendersOnPromotion() =
        checkOriginalPdfRejection(width = 1600, immutable = true)

    @Test
    fun originalImmutablePdfReusesAdmittedFitNeighborAtSmallWidth() =
        checkOriginalPdfRejection(width = 720, immutable = true)

    @Test
    fun originalMutablePdfDoesNotMemoizeRejectedFitNeighbor() =
        checkOriginalPdfRejection(width = 1600, immutable = false)

    @Test
    fun originalPdfDisplayCannotMemoizeRejectionForADifferentOwningRenderer() =
        checkOriginalPdfRejection(width = 1600, immutable = true, smallerWarmRaster = true)

    private fun checkOriginalPdfRejection(width: Int, immutable: Boolean, smallerWarmRaster: Boolean = false) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-original-admission-", ".pdf", context.cacheDir)
        val colors = intArrayOf(Color.CYAN, Color.MAGENTA, Color.GREEN, Color.YELLOW, Color.RED, Color.BLUE)
        try {
            val writer = PdfWriter()
            try {
                for ((index, color) in colors.withIndex()) {
                    val page = writer.startPage(PdfWriter.PageInfo.Builder(210, 297, index).create())
                    page.canvas.drawColor(color)
                    writer.finishPage(page)
                }
                file.outputStream().use(writer::writeTo)
            } finally { writer.close() }

            val platform = openCountingPlatform(file)
            openCountedDocument(file, platform, immutable).use { pdf ->
                val authored = PdfSession(pdf, file.name, emptyList())
                val session = if (smallerWarmRaster) object : DocumentSession by authored, PdfReaderDisplayOwner {
                    override val pdfReaderDisplay: PdfReaderDisplay get() = authored
                    override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
                        authored.renderPage(index, if (index == 3) width / 2 else width, settings, signal)
                } else OwnedSession(authored, file)
                val optionalBytes = CopyOnWriteArrayList<Long>()
                platform.afterRaster = { lease ->
                    if (lease.page == 3) optionalBytes += requireNotNull(lease.bitmap).allocationByteCount.toLong()
                }
                val budget = 48L * 1024 * 1024
                val pressure = width == 1600
                fun draws() = platform.leases.filter { it.bitmap != null }
                fun page3Draws() = draws().filter { it.page == 3 }
                Harness(mode = ReadingMode.ORIGINAL, zoom = 1f, openedSession = session).use { h ->
                    h.act { reader ->
                        reader.requestMeasuredPageDemand(1..1, 1, true, reader.documentId)
                        reader.setRenderWidth(width)
                    }
                    h.await { it.pageImages.keys == setOf(0, 1, 2) && idle(it) }
                    val recent = requireNotNull(draws().first().bitmap)
                    assertEquals(listOf(1, 2, 0), draws().map { it.page })

                    h.act { it.requestMeasuredPageDemand(4..5, 5, true, it.documentId) }
                    h.await { idle(it) }
                    assertEquals(listOf(1, 2, 0, 5, 4, 3), draws().map { it.page })
                    val firstOptional = page3Draws().single()
                    assertSame("Cold lookahead measures and draws in one lease", firstOptional, platform.forPage(3).single())
                    val optional = requireNotNull(firstOptional.bitmap)
                    val neighborBytes = optionalBytes.single()
                    val visibleBytes = draws().filter { it.page in 4..5 }
                        .sumOf { requireNotNull(it.bitmap).allocationByteCount.toLong() }
                    assertTrue(visibleBytes + neighborBytes <= budget)
                    assertEquals(pressure, visibleBytes + neighborBytes + recent.allocationByteCount > budget)
                    assertEquals(pressure, optional.isRecycled)

                    lateinit var retained: Map<Int, ReaderPageImage>
                    h.act { reader ->
                        retained = reader.pageImages
                        assertSame(recent, retained[1]?.bitmap)
                        assertEquals(if (pressure) setOf(1, 4, 5) else (0..5).toSet(), retained.keys)
                    }
                    if (smallerWarmRaster) {
                        // The cold draw came directly from PdfSession. The warm route belongs
                        // to the enclosing wrapper, which can draw a smaller admissible base.
                        h.act { it.requestMeasuredPageDemand(4..4, 5, true, it.documentId) }
                        h.await { idle(it) }
                        h.act { reader ->
                            assertEquals(listOf(1, 2, 0, 5, 4, 3, 3), draws().map { it.page })
                            val smaller = requireNotNull(page3Draws().last().bitmap)
                            assertTrue(optionalBytes.last() < neighborBytes)
                            assertTrue(visibleBytes + optionalBytes.last() + recent.allocationByteCount <= budget)
                            assertTrue(optional.isRecycled)
                            assertFalse(smaller.isRecycled)
                            assertSame(smaller, reader.pageImages[3]?.bitmap)
                            assertSame(recent, reader.pageImages[1]?.bitmap)
                            assertTrue(reader.failedPages.isEmpty())
                            assertTrue(platform.leases.all { it.closed })
                        }
                        return@use
                    }

                    if (pressure && immutable) {
                        // Drag the reading probe across the same two drawable rows and back.
                        // Restoring their order also restores the reason page 3 was rejected.
                        h.act { reader ->
                            reader.setZoomAnimation(true)
                            reader.requestMeasuredPageDemand(4..5, 4, true, reader.documentId)
                            assertSame(retained.getValue(4).bitmap, reader.bitmap)
                        }
                        h.act { reader ->
                            reader.requestMeasuredPageDemand(4..5, 5, true, reader.documentId)
                            assertSame(retained.getValue(5).bitmap, reader.bitmap)
                            assertEquals(1, page3Draws().size)
                            reader.setZoomAnimation(false)
                        }
                        h.await { idle(it) }
                        h.act { reader ->
                            assertEquals("Settling after the reversal must reuse the page-3 rejection",
                                1, page3Draws().size)
                            assertEquals(listOf(1, 2, 0, 5, 4, 3), draws().map { it.page })
                            assertSame(retained, reader.pageImages)
                            assertNull(reader.pageImages[3])
                            assertTrue(reader.failedPages.isEmpty())
                        }
                    }

                    // Both ranges project to wanted [5, 4, 3], visible [5, 4] and four slots.
                    for ((step, range) in listOf(4..4, 4..5, 4..4, 4..5).withIndex()) {
                        h.act { it.requestMeasuredPageDemand(range, 5, true, it.documentId) }
                        h.await { idle(it) }
                        h.act { reader ->
                            val expected = if (pressure && !immutable) step + 2 else 1
                            assertEquals(expected + 5, draws().size)
                            assertEquals(List(expected) { neighborBytes }, optionalBytes.toList())
                            assertTrue(page3Draws().all { it.closed && it.bitmap?.isRecycled == pressure })
                            assertEquals(retained.keys.toList(), reader.pageImages.keys.toList())
                            for ((index, image) in retained) assertSame(image, reader.pageImages[index])
                        }
                    }

                    h.act { reader ->
                        reader.setZoomAnimation(true)
                        reader.requestMeasuredPageDemand(3..4, 3, true, reader.documentId)
                    }
                    h.await { it.bitmap != null && idle(it) }
                    h.act { reader ->
                        val promoted = requireNotNull(reader.pageImages[3])
                        val expected = if (!pressure) 1 else if (immutable) 2 else 6
                        assertEquals(expected, page3Draws().size)
                        assertEquals(expected + 5, draws().size)
                        assertEquals(List(expected) { neighborBytes }, optionalBytes.toList())
                        assertSame(page3Draws().last().bitmap, promoted.bitmap)
                        if (!pressure) assertSame(optional, promoted.bitmap)
                        assertSame(promoted.bitmap, reader.bitmap)
                        assertEquals(colors[3], promoted.bitmap.getPixel(promoted.bitmap.width / 2, promoted.bitmap.height / 2))
                        assertNull(promoted.pdfSource)
                        assertTrue(promoted.unscaledAuthoredPdf)
                        assertFalse(promoted.bitmap.isRecycled)
                        assertFalse(reader.pageLoading)
                        assertTrue(reader.failedPages.isEmpty())
                        assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                    }
                }
                assertTrue(platform.leases.all { it.closed })
            }
        } finally { file.delete() }
    }

    @Test
    fun equivalentReverseFitWindowsSkipRejectedOptionalPdfRasterUnderPressure() =
        checkEquivalentReverseFitWindows(width = 1600, underPressure = true)

    @Test
    fun equivalentReverseFitWindowsReuseAdmittedOptionalPdfRasterAtSmallWidth() =
        checkEquivalentReverseFitWindows(width = 720, underPressure = false)

    @Test
    fun changedRetainedFitPdfImagesReadmitThePreviouslyRejectedOptionalPage() =
        checkEquivalentReverseFitWindows(width = 1600, underPressure = true, replaceHistory = true)

    private fun checkEquivalentReverseFitWindows(width: Int, underPressure: Boolean, replaceHistory: Boolean = false) {
        val session = object : Session(rasterAspect = 297f / 210f) {
            override val info = super.info.copy(pageCount = 6)
            override fun matchesCachedAuthoredRaster(index: Int, bitmap: Bitmap, widthForAspect: (Float) -> Int): Boolean {
                val aspect = 297f / 210f
                val expected = widthForAspect(aspect)
                return bitmap.width == expected && bitmap.height == (expected * aspect).toInt()
            }
        }
        val budget = 48L * 1024 * 1024
        val optionalBytes = CopyOnWriteArrayList<Long>()
        session.afterBase = { if (it.page == 3) optionalBytes += it.image.allocationByteCount.toLong() }
        Harness(session, zoom = 1f).use { h ->
            h.act { reader ->
                reader.requestMeasuredPageDemand(1..1, 1, true, reader.documentId)
                reader.setRenderWidth(width)
            }
            h.await { it.pageImages.keys == setOf(0, 1, 2) && idle(it) }
            val recent = session.bases.first()
            assertEquals(listOf(1, 2, 0), session.bases.map { it.page })

            // Page 5 can remain the reading anchor even when the measured range is 4..4.
            // At the document end both ranges have wanted order [5, 4, 3], visible
            // priority [5, 4], and four budget slots. Page 3 stays optional.
            h.act { reader -> reader.requestMeasuredPageDemand(4..5, 5, true, reader.documentId) }
            h.await { idle(it) }
            assertEquals(listOf(1, 2, 0, 5, 4, 3), session.bases.map { it.page })
            val firstOptional = session.bases.last()
            val landingBytes = session.bases.filter { it.page in 4..5 }
                .sumOf { it.image.allocationByteCount.toLong() }
            val neighborBytes = optionalBytes.single()
            assertEquals(landingBytes, 2 * neighborBytes)
            val returnBytes = recent.image.allocationByteCount.toLong()
            assertTrue("The hypothetical neighbor itself must fit after both visible bases",
                landingBytes + neighborBytes <= budget)
            assertEquals("Only the pressure case would lose the recent outside page",
                underPressure, landingBytes + neighborBytes + returnBytes > budget)

            lateinit var retained: Map<Int, ReaderPageImage>
            var document = -1L
            var generation = -1L
            val generationField = ReaderModel::class.java.getDeclaredField("renderGeneration")
                .apply { isAccessible = true }
            h.act { reader ->
                retained = reader.pageImages
                document = reader.documentId
                generation = generationField.getLong(reader)
                assertEquals(if (underPressure) listOf(5, 4, 1) else listOf(5, 4, 1, 2, 0, 3),
                    retained.keys.toList())
                assertSame(recent.image, retained[1]?.bitmap)
                assertTrue(firstOptional.returned)
                assertFalse("Check the landing signal before another task can start", firstOptional.signal.isCanceled)
                assertEquals(underPressure, firstOptional.image.isRecycled)
            }

            for (range in listOf(4..4, 4..5, 4..4, 4..5)) {
                h.act { reader -> reader.requestMeasuredPageDemand(range, 5, true, document) }
                h.await { idle(it) }
                h.act { reader ->
                    assertEquals(document, reader.documentId)
                    assertEquals(generation, generationField.getLong(reader))
                    assertEquals(5, reader.page)
                    assertEquals(retained.keys.toList(), reader.pageImages.keys.toList())
                    for ((index, image) in retained) assertSame(image, reader.pageImages[index])
                    val optional = session.bases.filter { it.page == 3 }
                    assertEquals("No additional page-3 draw after equivalent range $range", 1, optional.size)
                    assertEquals(6, session.bases.size)
                    assertEquals(listOf(neighborBytes), optionalBytes.toList())
                    assertTrue(optional.all { it.returned })
                    assertTrue(optional.all { it.image.isRecycled == underPressure })
                    assertFalse(reader.pageLoading)
                    assertTrue(reader.failedPages.isEmpty())
                }
            }

            if (replaceHistory) {
                // Change only the retained competitors by visiting page 0 and returning.
                // Stable motion defers optional work until the original demand is restored.
                h.act { reader ->
                    reader.setZoomAnimation(true, document)
                    reader.requestMeasuredPageDemand(0..0, 5, true, document)
                }
                h.await { it.pageImages[0] != null && idle(it) }
                h.act { it.requestMeasuredPageDemand(4..5, 5, true, document) }
                h.await { it.pageImages[4] != null && idle(it) }
                h.act { reader ->
                    assertEquals(generation, generationField.getLong(reader))
                    assertEquals(listOf(5, 4, 0), reader.pageImages.keys.toList())
                    assertSame(retained[5], reader.pageImages[5])
                    assertEquals(1, optionalBytes.size)
                    reader.setZoomAnimation(false, document)
                }
                h.await { it.pageImages[3] != null && idle(it) }
                h.act { reader ->
                    val admitted = session.bases.last()
                    assertEquals(listOf(1, 2, 0, 5, 4, 3, 0, 4, 3), session.bases.map { it.page })
                    assertEquals(listOf(neighborBytes, neighborBytes), optionalBytes.toList())
                    assertEquals(setOf(5, 4, 0, 3), reader.pageImages.keys)
                    assertSame(admitted.image, reader.pageImages[3]?.bitmap)
                    assertSame(admitted.source, reader.pageImages[3]?.pdfSource)
                    assertTrue(admitted.returned)
                    assertFalse(admitted.signal.isCanceled)
                    assertFalse(admitted.image.isRecycled)
                    assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                    assertTrue(reader.failedPages.isEmpty())
                }
                return@use
            }

            if (underPressure) {
                // This width change invalidates the render generation. Both widths cap to
                // the same requested raster here, and the retained competitors stay put.
                h.act { it.setRenderWidth(1599) }
                h.await { idle(it) }
                h.act { reader ->
                    assertEquals(generation + 1, generationField.getLong(reader))
                    assertEquals(document, reader.documentId)
                    for ((index, image) in retained) assertSame(image, reader.pageImages[index])
                    val retried = session.bases.last()
                    assertEquals(3, retried.page)
                    assertEquals(7, session.bases.size)
                    assertEquals(listOf(neighborBytes, neighborBytes), optionalBytes.toList())
                    assertTrue(retried.returned && !retried.signal.isCanceled && retried.image.isRecycled)
                }
                h.act { it.requestMeasuredPageDemand(4..4, 5, true, document) }
                h.await { idle(it) }
                assertEquals("The new generation can memoize its own rejection", 7, session.bases.size)
            }

            // Promote page 3 at the same base budget. Stable motion leaves optional lookahead
            // deferred, so the only possible new render in this phase is the missing visible base.
            h.act { reader ->
                reader.setZoomAnimation(true, document)
                reader.requestMeasuredPageDemand(3..4, 3, true, document)
            }
            h.await { it.bitmap != null && idle(it) }
            h.act { reader ->
                val promoted = session.bases.last()
                val page3 = session.bases.filter { it.page == 3 }
                val published = requireNotNull(reader.pageImages[3])
                assertEquals(3, promoted.page)
                assertEquals(if (underPressure) 3 else 1, page3.size)
                assertEquals(if (underPressure) 8 else 6, session.bases.size)
                assertEquals(List(page3.size) { neighborBytes }, optionalBytes.toList())
                assertSame(promoted.image, reader.bitmap)
                assertSame(promoted.source, published.pdfSource)
                assertEquals(promoted.color, promoted.image.getPixel(0, 0))
                assertTrue(promoted.returned)
                if (underPressure) assertFalse(promoted.signal.isCanceled)
                assertFalse(promoted.image.isRecycled)
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                assertFalse(reader.pageLoading)
                assertTrue(reader.failedPages.isEmpty())
                assertTrue(session.details.isEmpty())
            }
        }
    }

    @Test(timeout = 20_000)
    fun widerFitWindowResizesTheDrawableReverseNeighborBeforeRenderingNewLookahead() {
        val session = object : Session(rasterAspect = 297f / 210f) {
            override val info = super.info.copy(pageCount = 5)
        }
        val budget = 48L * 1024
        Harness(session, zoom = 1f).use { h ->
            h.act { reader ->
                // Exercise the production slot ratio with tiny fixture bitmaps.
                val field = ReaderModel::class.java.getDeclaredField("pageCacheBudget").apply { isAccessible = true }
                field.setLong(reader, budget)
                assertEquals(budget, field.getLong(reader))
                reader.goToPage(2)
                reader.setRenderWidth(720)
            }
            h.await { it.pageImages.keys == setOf(1, 2, 3) && idle(it) }
            val original = session.bases.single { it.page == 1 }
            val originalBytes = original.image.allocationByteCount.toLong()
            assertEquals(listOf(2, 3, 1), session.bases.map { it.page })
            assertTrue(originalBytes > budget / 4)

            val firstAdjacent = h.gate()
            val secondAdjacent = h.gate()
            session.afterBase = { call ->
                if (call.ordinal == 6) firstAdjacent.block()
                if (call.ordinal == 7) secondAdjacent.block()
            }
            h.act { it.requestVisiblePages(2..3) }
            firstAdjacent.awaitEntered()
            val resized = session.bases.last()
            assertEquals("Visible resizes lead, then the oversized cached reverse neighbor",
                listOf(2, 3, 1, 2, 3, 1), session.bases.map { it.page })
            h.act { reader ->
                assertSame("Keep the existing pixels while the neighbor resizes", original.image, reader.pageImages[1]?.bitmap)
                assertSame(original.source, reader.pageImages[1]?.pdfSource)
                assertFalse(original.image.isRecycled)
                assertNull(reader.pageImages[4])
            }

            firstAdjacent.open()
            secondAdjacent.awaitEntered()
            val lookahead = session.bases.last()
            val expandedBytes = session.bases.drop(3).sumOf { it.image.allocationByteCount.toLong() }
            val resizedBytes = resized.image.allocationByteCount.toLong()
            assertEquals(4, lookahead.page)
            assertTrue("The new window fits only after the original reverse neighbor shrinks",
                expandedBytes <= budget && expandedBytes - resizedBytes + originalBytes > budget)
            h.act { reader ->
                assertSame(resized.image, reader.pageImages[1]?.bitmap)
                assertSame(resized.source, reader.pageImages[1]?.pdfSource)
            }
            secondAdjacent.open()
            h.await { it.pageImages.keys == setOf(1, 2, 3, 4) && idle(it) }
            h.act { reader ->
                reader.setZoomAnimation(true)
                reader.requestMeasuredPageDemand(1..2, 1, true, reader.documentId)
                assertSame("A reverse visit must already have drawable pixels", resized.image, reader.bitmap)
                assertSame(resized.source, reader.pageImages[1]?.pdfSource)
                assertFalse(reader.pageLoading)
                assertEquals(listOf(2, 3, 1, 2, 3, 1, 4), session.bases.map { it.page })
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                assertTrue(reader.failedPages.isEmpty())
                reader.setZoomAnimation(false)
            }
            h.await { idle(it) }
            assertEquals(2, session.bases.count { it.page == 1 })
        }
    }

    @Test(timeout = 20_000)
    fun inFlightFitLookaheadCannotEvictTheReverseNeighborOfTheLatestWindow() {
        val session = object : Session(rasterAspects = mapOf(
            0 to 275f / 210f, 1 to 180f / 210f, 2 to 192f / 210f, 3 to 192f / 210f, 4 to 297f / 210f,
        )) {
            override val info = super.info.copy(pageCount = 5)
        }
        val budget = 48L * 1024 * 1024
        Harness(session, zoom = 1f).use { h ->
            h.act { it.setRenderWidth(1600) }
            h.await { it.pageImages.keys == setOf(0, 1) && idle(it) }
            val original = session.bases.first()
            val lookahead = h.gate()
            val reverseResize = h.gate()
            session.afterBase = { call ->
                if (call.ordinal == 5) lookahead.block()
                if (call.ordinal == 6) reverseResize.block()
            }
            h.act { it.requestMeasuredPageDemand(2..3, 2, true, it.documentId) }
            lookahead.awaitEntered()
            val staleLookahead = session.bases.last()
            assertEquals(listOf(0, 1, 2, 3, 4), session.bases.map { it.page })
            h.act { reader ->
                val sizes = (0..3).map { reader.pageImages.getValue(it).retainedBytes }
                assertEquals(listOf(13_408_000L, 8_774_400L, 9_356_800L, 9_356_800L), sizes)
                assertEquals(12_572_112L, staleLookahead.image.allocationByteCount.toLong())
                assertEquals(53_468_112L, sizes.sum() + staleLookahead.image.allocationByteCount)
                reader.requestMeasuredPageDemand(1..3, 2, true, reader.documentId)
                assertFalse("The old lookahead is still wanted and reaches publication", staleLookahead.signal.isCanceled)
                assertSame(original.image, reader.pageImages[0]?.bitmap)
            }
            lookahead.open()
            reverseResize.awaitEntered()
            val replacement = session.bases.last()
            assertEquals(0, replacement.page)
            h.act { reader ->
                assertSame("Page 0 stayed drawable when the in-flight result arrived", original.image, reader.pageImages[0]?.bitmap)
                assertSame(original.source, reader.pageImages[0]?.pdfSource)
                assertFalse(original.image.isRecycled)
                assertTrue("The now-unaffordable optional bitmap was never published", staleLookahead.image.isRecycled)
                assertNull(reader.pageImages[4])
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
            }

            reverseResize.open()
            h.await { it.pageImages.keys == setOf(0, 1, 2, 3, 4) && idle(it) }
            h.act { reader ->
                assertEquals(listOf(0, 1, 2, 3, 4, 0, 4), session.bases.map { it.page })
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= budget)
                reader.setZoomAnimation(true)
                reader.requestMeasuredPageDemand(0..1, 0, true, reader.documentId)
                assertSame(replacement.image, reader.bitmap)
                assertSame(replacement.source, reader.pageImages[0]?.pdfSource)
                assertFalse(reader.pageLoading)
                assertTrue(reader.failedPages.isEmpty())
                reader.setZoomAnimation(false)
            }
            h.await { idle(it) }
        }
    }

    @Test fun detailCancellationCannotOverwriteTheSuccessorMeasuredPair() {
        val session = object : Session() {
            override val info = super.info.copy(pageCount = 3)
        }
        Harness(session).use { h ->
            h.act { it.goToPage(2) }
            h.start(2..2)
            val firstDetail = h.gate()
            session.afterDetail = { if (it.ordinal == 1) firstDetail.block() }
            h.act { it.requestVisibleRegions(mapOf(2 to near)) }
            firstDetail.awaitEntered()
            val stale = session.details.single()
            lateinit var successor: Job
            var callbacks = 0
            h.act { reader ->
                stale.signal.setOnCancelListener {
                    callbacks++
                    reader.requestMeasuredPageDemand(2..2, 2, true, reader.documentId)
                    successor = requireNotNull(taskJob(reader, "detailing"))
                }
                try {
                    reader.requestMeasuredPageDemand(0..0, 0, true, reader.documentId)
                    assertEquals(1, callbacks)
                    assertEquals(2, reader.page)
                    assertEquals(2, reader.visibleReadingPage)
                    assertSame(successor, taskJob(reader, "detailing"))
                    val requests = ReaderModel::class.java.getDeclaredField("detailRequests").apply { isAccessible = true }
                    assertEquals(mapOf(2 to near), requests.get(reader))
                    assertEquals(listOf(2), session.bases.map { it.page })
                } finally { stale.signal.setOnCancelListener(null) }
            }
            firstDetail.open()
            h.await { it.pageDetails[2] != null && idle(it) }
            h.act { reader ->
                assertEquals(2, session.details.size)
                assertTrue(requireNotNull(stale.image).isRecycled)
                assertSame(session.details.last().image, reader.pageDetails[2]?.bitmap)
                assertSame(session.bases.single().source, session.details.last().source)
                assertEquals(2, reader.visibleReadingPage)
                assertEquals(setOf(2), reader.pageDetails.keys)
            }
        }
    }

    @Test fun paperRoughnessOnlyKeepsPdfBaseAndInFlightDetailUntilPaletteChanges() {
        val initial = ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 0)
        val rougher = initial.copy(paperRoughness = 9)
        val tinted = rougher.copy(tint = true, paperRoughness = 80)
        Harness(pdfPaperGrainQualified = true).use { h ->
            h.act { it.setAppearance(initial) }
            h.start()
            val firstBase = h.session.bases.single()
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            h.await { 0 in it.pageDetails && idle(it) }
            val firstDetail = h.session.details.single()
            val pending = h.gate()
            h.session.afterDetail = { if (it.ordinal == 2) pending.block() }
            h.act {
                assertFalse(pageDetailCovers(requireNotNull(it.pageDetails[0]).region, far, 1))
                it.requestVisibleRegions(mapOf(0 to far))
            }
            pending.awaitEntered()
            val secondDetail = h.session.details[1]
            h.act { reader ->
                val base = requireNotNull(reader.pageImages[0])
                val detail = requireNotNull(reader.pageDetails[0])
                val job = requireNotNull(taskJob(reader, "detailing"))
                assertTrue(job.isActive)
                assertSame(firstBase.source, secondDetail.source)
                assertSame(requireNotNull(firstDetail.image), detail.bitmap)

                reader.setAppearance(rougher)

                assertEquals(rougher, reader.appearanceForControls)
                assertSame(base, reader.pageImages[0])
                assertSame(firstBase.image, reader.bitmap)
                assertSame(detail, reader.pageDetails[0])
                assertSame(job, taskJob(reader, "detailing"))
                assertFalse(secondDetail.signal.isCanceled)
            }
            val secondImage = requireNotNull(secondDetail.image)
            pending.open()
            h.await { it.pageDetails[0]?.bitmap === secondImage && idle(it) }
            h.act { reader ->
                assertSame(firstBase.source, requireNotNull(reader.pageImages[0]).pdfSource)
                assertEquals(1, h.session.bases.size)
                assertEquals(2, h.session.details.size)
                reader.setAppearance(tinted)
            }
            h.await { reader ->
                val detail = h.session.details.getOrNull(2)
                detail?.image != null && reader.pageDetails[0]?.bitmap === detail.image && idle(reader)
            }
            h.act { reader ->
                assertEquals(2, h.session.bases.size)
                assertEquals(3, h.session.details.size)
                val newBase = h.session.bases[1]
                val palette = DocumentColors.palette(tinted)
                assertNotSame(firstBase.image, newBase.image)
                assertNotSame(firstBase.source, newBase.source)
                assertNotEquals(firstBase.source.paper, palette.background)
                assertNotEquals(firstBase.source.ink, palette.foreground)
                assertEquals(palette.background, newBase.source.paper)
                assertEquals(palette.foreground, newBase.source.ink)
                assertEquals(0, firstBase.source.roughness)
                assertEquals(80, newBase.source.roughness)
                assertSame(newBase.image, reader.bitmap)
                assertSame(newBase.source, requireNotNull(reader.pageImages[0]).pdfSource)
                assertSame(newBase.source, h.session.details[2].source)
                reader.setAppearance(tinted.copy(paperRoughness = 40))
            }
            h.await { reader ->
                val detail = h.session.details.getOrNull(3)
                detail?.image != null && reader.pageDetails[0]?.bitmap === detail.image && idle(reader)
            }
            h.act { reader ->
                assertEquals(3, h.session.bases.size)
                assertEquals(4, h.session.details.size)
                val beforeTexture = h.session.bases[1].source
                val afterTexture = h.session.bases[2].source
                assertEquals(40, afterTexture.roughness)
                assertEquals(beforeTexture.paper, afterTexture.paper)
                assertEquals(beforeTexture.ink, afterTexture.ink)
                assertNotSame(beforeTexture, afterTexture)
                assertSame(afterTexture, requireNotNull(reader.pageImages[0]).pdfSource)
                assertSame(afterTexture, h.session.details[3].source)
            }
        }
    }

    @Test fun evictedAppliedPdfKeepsPixelsWhenReacquireFallsBackUntilExplicitRetry() =
        checkAppliedFallbackContinuity(evictDetailToken = true)

    @Test fun appliedPdfUpgradeKeepsPixelsWhenBaseDrawFallsBackUntilExplicitRetry() =
        checkAppliedFallbackContinuity(evictDetailToken = false)

    private fun checkAppliedFallbackContinuity(evictDetailToken: Boolean) {
        val session = Session(continuityPixels = true)
        Harness(session, pdfPaperGrainQualified = true).use { h ->
            h.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 40)) }
            h.start()
            val first = session.bases.single()
            val generation = first.image.generationId
            assertTrue(first.source.applied)
            assertTrue(first.source.immutableSnapshot)
            assertEquals(40, first.source.roughness)
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            h.await { 0 in it.pageDetails && idle(it) }
            val originalDetail = requireNotNull(session.details.single().image)
            session.fallbackBaseOrdinals = setOf(2)
            if (evictDetailToken) session.evicted = first.source
            h.act { reader ->
                if (evictDetailToken) reader.requestVisibleRegions(mapOf(0 to far))
                else reader.setRenderWidth(1200)
            }
            h.await { 0 in it.failedPages && idle(it) }
            val rejected = session.bases[1]
            h.act { reader ->
                assertFalse(rejected.source.applied)
                assertEquals("Authored fallback deliberately has no paper texture", 0, rejected.source.roughness)
                val retained = requireNotNull(reader.pageImages[0])
                assertSame(first.image, retained.bitmap)
                assertSame(first.image, reader.bitmap)
                assertSame(first.source, retained.pdfAppliedSource)
                assertEquals(generation, first.image.generationId)
                assertEquals(first.color, first.image.getPixel(0, 0))
                assertEquals(Color.MAGENTA, first.image.getPixel(first.image.width / 2, first.image.height / 2))
                assertFalse(first.image.isRecycled)
                assertTrue("Only the unpublished authored fallback is disposed", rejected.image.isRecycled)
                assertFalse(reader.pageLoading)
                assertTrue(session.details.none { it.source === rejected.source })
                if (evictDetailToken) {
                    assertNull(retained.pdfSource)
                    assertTrue(retained.missingThemeContext)
                    assertFalse(0 in reader.pageDetails)
                } else {
                    assertSame(first.source, retained.pdfSource)
                    assertSame(originalDetail, reader.pageDetails[0]?.bitmap)
                }
                repeat(20) { reader.requestVisiblePages() }
                assertEquals("Repeated demand cannot loop failed refinement", 2, session.bases.size)
                reader.retryPage(0)
            }
            h.await { session.bases.size == 3 && it.pageImages[0]?.pdfSource === session.bases[2].source &&
                0 in it.pageDetails && idle(it) }
            h.act { reader ->
                val recovered = session.bases[2]
                assertTrue(recovered.source.applied)
                assertSame(recovered.image, reader.bitmap)
                assertSame(recovered.source, reader.pageImages[0]?.pdfAppliedSource)
                assertSame(recovered.source, session.details.last().source)
                assertEquals(first.color, recovered.image.getPixel(0, 0))
                assertEquals(Color.MAGENTA, recovered.image.getPixel(recovered.image.width / 2, recovered.image.height / 2))
                assertFalse(first.image.isRecycled)
                assertFalse(originalDetail.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun initialAuthoredFallbackStillPublishesAndDetailsWithoutPositiveProvenance() {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(1) }
        Harness(session).use { h ->
            h.start()
            h.act { reader ->
                val base = requireNotNull(reader.pageImages[0])
                assertFalse(requireNotNull(base.pdfSource).applied)
                assertNull(base.pdfAppliedSource)
                assertSame(session.bases.single().image, reader.bitmap)
                assertTrue(reader.failedPages.isEmpty())
                reader.requestVisibleRegions(mapOf(0 to near))
            }
            h.await { 0 in it.pageDetails && idle(it) }
            h.act { assertSame(session.bases.single().source, session.details.single().source) }
        }
    }

    @Test fun initialAuthoredPdfKeepsPixelsAcrossSettledZoomUntilExplicitRetry() =
        checkInitialAuthoredContinuity(evictDetailToken = false)

    @Test fun initialAuthoredPdfProvenanceSurvivesDetailTokenEviction() =
        checkInitialAuthoredContinuity(evictDetailToken = true)

    private fun checkInitialAuthoredContinuity(evictDetailToken: Boolean) {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(1) }
        Harness(session, pdfPaperGrainQualified = true).use { h ->
            h.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 40)) }
            h.start()
            val first = session.bases.single()
            val originalGeneration = first.image.generationId
            h.act { reader ->
                assertEquals(0, first.source.roughness)
                assertEquals(40, requireNotNull(reader.pageImages[0]).pdfRequestedRoughness)
                reader.requestVisibleRegions(mapOf(0 to near))
            }
            h.await { 0 in it.pageDetails && idle(it) }
            val firstDetail = requireNotNull(session.details.single().image)
            if (evictDetailToken) session.evicted = first.source
            h.act { reader ->
                if (evictDetailToken) reader.requestVisibleRegions(mapOf(0 to far))
                else {
                    reader.setZoomAnimation(true)
                    reader.updateViewport(reader.viewport.copy(zoom = 4f))
                    reader.setZoomAnimation(false)
                }
            }
            h.await { session.bases.size == 2 && 0 in it.failedPages && idle(it) }
            val rejected = session.bases[1]
            h.act { reader ->
                val image = requireNotNull(reader.pageImages[0])
                assertTrue(rejected.source.applied)
                if (!evictDetailToken) assertTrue(rejected.image.width > first.image.width)
                assertSame(first.image, image.bitmap)
                assertSame(first.source, image.pdfAuthoredSource)
                assertEquals(40, image.pdfRequestedRoughness)
                assertNull(image.pdfAppliedSource)
                assertEquals(originalGeneration, first.image.generationId)
                assertEquals(Color.WHITE, reader.bitmap!!.getPixel(0, 0))
                assertEquals(Color.MAGENTA, first.image.getPixel(first.image.width / 2, first.image.height / 2))
                assertTrue(rejected.image.isRecycled)
                assertFalse(first.image.isRecycled)
                assertFalse(firstDetail.isRecycled)
                assertTrue(session.details.none { it.source === rejected.source })
                if (evictDetailToken) {
                    assertNull(image.pdfSource)
                    assertTrue(image.missingThemeContext)
                } else assertSame(firstDetail, reader.pageDetails[0]?.bitmap)
                repeat(20) { reader.requestVisiblePages() }
                assertEquals("Identical demand cannot retry the rejected refinement", 2, session.bases.size)
                reader.retryPage(0, reader.documentId + 1)
                assertFalse(requireNotNull(reader.pageImages[0]).pdfAuthoredRetry)
                reader.retryPage(0)
            }
            h.await { session.bases.size == 3 && it.pageImages[0]?.pdfSource === session.bases[2].source &&
                0 in it.pageDetails && idle(it) }
            h.act { reader ->
                val recovered = session.bases[2]
                assertTrue(recovered.source.applied)
                assertSame(recovered.image, reader.bitmap)
                assertSame(recovered.source, reader.pageImages[0]?.pdfAppliedSource)
                assertNull(reader.pageImages[0]?.pdfAuthoredSource)
                assertFalse(requireNotNull(reader.pageImages[0]).pdfAuthoredRetry)
                assertSame(recovered.source, session.details.last().source)
                assertEquals(recovered.color, reader.bitmap!!.getPixel(0, 0))
                assertEquals(Color.MAGENTA, recovered.image.getPixel(recovered.image.width / 2, recovered.image.height / 2))
                assertFalse(first.image.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun authoredRetryThatFallsBackDoesNotAuthorizeAnotherAutomaticThemeFlip() {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(1, 3) }
        Harness(session, pdfPaperGrainQualified = true).use { h ->
            h.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 40)) }
            h.start()
            h.act { it.updateViewport(it.viewport.copy(zoom = 3f)) }
            h.await { session.bases.size == 2 && 0 in it.failedPages && idle(it) }
            h.act { it.retryPage(0) }
            h.await { session.bases.size == 3 && it.pageImages[0]?.pdfSource === session.bases[2].source && idle(it) }
            val retried = session.bases[2]
            h.act { reader ->
                assertFalse(retried.source.applied)
                assertEquals(40, requireNotNull(reader.pageImages[0]).pdfRequestedRoughness)
                assertFalse(requireNotNull(reader.pageImages[0]).pdfAuthoredRetry)
                reader.updateViewport(reader.viewport.copy(zoom = 5f))
            }
            h.await { session.bases.size == 4 && 0 in it.failedPages && idle(it) }
            h.act { reader ->
                assertSame(retried.image, reader.bitmap)
                assertEquals(Color.WHITE, reader.bitmap!!.getPixel(0, 0))
                assertTrue(session.bases[3].source.applied)
                assertTrue(session.bases[3].image.isRecycled)
                reader.retryPage(0)
            }
            h.await { session.bases.size == 5 && it.pageImages[0]?.pdfSource === session.bases[4].source && idle(it) }
            h.act { assertTrue(session.bases[4].source.applied); assertTrue(it.failedPages.isEmpty()) }
        }
    }

    @Test fun cancelledAuthoredRecoveryCannotAuthorizeTheNextAutomaticZoom() {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(1) }
        Harness(session).use { h ->
            h.start()
            val first = session.bases.single()
            h.act { it.updateViewport(it.viewport.copy(zoom = 3f)) }
            h.await { session.bases.size == 2 && 0 in it.failedPages && idle(it) }
            val pending = h.gate()
            session.afterBase = { if (it.ordinal == 3) pending.block() }
            h.act { it.retryPage(0) }
            pending.awaitEntered()
            h.act { reader ->
                assertFalse("Permission is consumed before native work returns",
                    requireNotNull(reader.pageImages[0]).pdfAuthoredRetry)
                reader.updateViewport(reader.viewport.copy(zoom = 5f))
                assertTrue(session.bases[2].signal.isCanceled)
            }
            pending.open()
            h.await { session.bases.size == 4 && 0 in it.failedPages && idle(it) }
            h.act { reader ->
                assertSame(first.image, reader.bitmap)
                assertSame(first.source, reader.pageImages[0]?.pdfAuthoredSource)
                assertTrue(session.bases[2].image.isRecycled)
                assertTrue(session.bases[3].image.isRecycled)
                assertFalse(first.image.isRecycled)
                reader.retryPage(0)
            }
            h.await { session.bases.size == 5 && it.pageImages[0]?.pdfSource === session.bases[4].source && idle(it) }
        }
    }

    @Test fun explicitRequestedPaperChangeRecoversInitialAuthoredPdf() {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(1) }
        Harness(session, pdfPaperGrainQualified = true).use { h ->
            h.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 40)) }
            h.start()
            val first = session.bases.single()
            h.act { it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE, paper = true, paperRoughness = 80)) }
            h.await { session.bases.size == 2 && it.pageImages[0]?.pdfSource === session.bases[1].source && idle(it) }
            h.act { reader ->
                val recovered = session.bases[1]
                assertTrue(recovered.source.applied)
                assertEquals(80, recovered.source.roughness)
                assertSame(recovered.image, reader.bitmap)
                assertNull(reader.pageImages[0]?.pdfAuthoredSource)
                assertFalse(first.image.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun explicitRetryStillCannotPublishFallbackOverPositivePdf() {
        val session = Session(continuityPixels = true).apply { fallbackBaseOrdinals = setOf(2, 3) }
        Harness(session).use { h ->
            h.start()
            val first = session.bases.single()
            h.act { it.setRenderWidth(1200) }
            h.await { session.bases.size == 2 && 0 in it.failedPages && idle(it) }
            h.act { it.retryPage(0) }
            h.await { session.bases.size == 3 && 0 in it.failedPages && idle(it) }
            h.act { reader ->
                assertSame(first.image, reader.bitmap)
                assertSame(first.source, reader.pageImages[0]?.pdfAppliedSource)
                assertFalse(requireNotNull(reader.pageImages[0]).pdfAuthoredRetry)
                assertTrue(session.bases[1].image.isRecycled)
                assertTrue(session.bases[2].image.isRecycled)
                reader.retryPage(0)
            }
            h.await { session.bases.size == 4 && it.pageImages[0]?.pdfSource === session.bases[3].source && idle(it) }
        }
    }

    @Test fun explicitPdfPaletteChangeDoesNotCarryTheOldPositiveContinuityConstraint() {
        val session = Session(continuityPixels = true)
        Harness(session).use { h ->
            h.start()
            val first = session.bases.single()
            session.fallbackBaseOrdinals = setOf(2)
            h.act { it.setAppearance(ThemeSettings(ReadingMode.SEPIA)) }
            h.await { session.bases.size == 2 && it.pageImages[0]?.pdfSource === session.bases[1].source && idle(it) }
            h.act { reader ->
                val replacement = session.bases[1]
                assertNotEquals(first.source.paper, replacement.source.paper)
                assertFalse(replacement.source.applied)
                assertSame(replacement.image, reader.bitmap)
                assertNull(requireNotNull(reader.pageImages[0]).pdfAppliedSource)
                assertFalse(first.image.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun detailsStaySourcePairedAcrossAnotherPageAndEvictionRecovery() {
        Harness().use { h ->
            h.start(0..1)
            val first = h.session.bases[0]
            val sibling = h.session.bases[1]
            assertEquals(listOf(0, 1), h.session.bases.map { it.page })
            assertNotSame(first.source, sibling.source)
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            h.await { it.pageDetails.containsKey(0) && idle(it) }
            val firstDetail = requireNotNull(h.session.details.single().image)
            h.act { reader ->
                assertSame("Detail must use page 0's displayed source, not the latest page's source",
                    first.source, h.session.details.single().source)
                assertSame(firstDetail, requireNotNull(reader.pageDetails[0]).bitmap)
                assertEquals(first.color, firstDetail.getPixel(0, 0))
                assertSame(sibling.source, requireNotNull(reader.pageImages[1]).pdfSource)
                assertEquals("A valid source must not need reacquisition", 2, h.session.bases.size)
            }
            val reacquire = h.gate()
            h.session.evicted = first.source
            h.session.afterBase = { call -> if (call.ordinal == 3) reacquire.block() }
            h.act { reader ->
                assertFalse("The new request must miss the previously published halo",
                    pageDetailCovers(requireNotNull(reader.pageDetails[0]).region, far, 1))
                reader.requestVisibleRegions(mapOf(0 to far))
            }
            reacquire.awaitEntered()
            h.act { reader ->
                val recovering = requireNotNull(reader.pageImages[0])
                assertSame("Eviction must keep the published base drawable", first.image, recovering.bitmap)
                assertSame(first.image, reader.bitmap)
                assertNull(recovering.pdfSource)
                assertTrue("copy(pdfSource = null) must preserve the required-source marker", recovering.pdfSourceRequired)
                assertTrue(recovering.missingThemeContext)
                assertFalse(reader.pageDetails.containsKey(0))
                assertFalse(firstDetail.isRecycled)
                assertFalse(reader.pageLoading)
                assertTrue(reader.failedPages.isEmpty())
                val active = requireNotNull(taskJob(reader, "rendering"))
                repeat(20) { reader.requestVisibleRegions(mapOf(0 to far)) }
                assertSame("Unchanged detail demand must not cancel source reacquisition", active, taskJob(reader, "rendering"))
                assertFalse(active.isCancelled)
                assertFalse(h.session.bases[2].signal.isCanceled)
                assertEquals(3, h.session.bases.size)
                assertEquals(2, h.session.details.size)
                assertSame(first.source, h.session.details[1].source)
                assertNull(h.session.details[1].image)
            }
            reacquire.open()
            h.await { reader ->
                reader.pageImages[0]?.pdfSource === h.session.bases.getOrNull(2)?.source &&
                    reader.pageDetails.containsKey(0) && idle(reader)
            }
            h.act { reader ->
                assertEquals(3, h.session.bases.size)
                assertEquals(3, h.session.details.size)
                val replacement = h.session.bases[2]
                val detail = h.session.details[2]
                assertNotSame(first.source, replacement.source)
                assertSame(replacement.image, reader.bitmap)
                assertSame("Recovery must preserve the other displayed page", sibling.image, reader.pageImages[1]?.bitmap)
                assertSame(replacement.source, detail.source)
                assertEquals(pageDetailHalo(far, 1), detail.region)
                assertSame(requireNotNull(detail.image), requireNotNull(reader.pageDetails[0]).bitmap)
                assertFalse(requireNotNull(reader.pageImages[0]).missingThemeContext)
                assertFalse(first.image.isRecycled)
                assertFalse(replacement.image.isRecycled)
                assertFalse(requireNotNull(detail.image).isRecycled)
                assertTrue(reader.failedPages.isEmpty())
                repeat(20) { reader.requestVisibleRegions(mapOf(0 to far)) }
                assertTrue("Satisfied source/detail must not schedule another render", idle(reader))
            }
            // A second main-thread observation catches work queued by the preceding callbacks.
            h.await { idle(it) }
            h.act { reader ->
                assertEquals(3, h.session.bases.size)
                assertEquals(3, h.session.details.size)
                assertSame(h.session.bases[2].source, requireNotNull(reader.pageImages[0]).pdfSource)
                assertSame(h.session.details[2].image, requireNotNull(reader.pageDetails[0]).bitmap)
            }
        }
    }

    @Test fun cancelledDirectPdfBaseIsRecycledWithoutPublishingItsOldAppearance() =
        checkCancelledPdfBase(authoredFallback = false)

    @Test fun cancelledAuthoredFallbackCannotOverwriteAppliedPixelsOrPoisonTheNewPalette() =
        checkCancelledPdfBase(authoredFallback = true)

    private fun checkCancelledPdfBase(authoredFallback: Boolean) {
        Harness().use { h ->
            if (authoredFallback) h.session.fallbackBaseOrdinals = setOf(2)
            h.start()
            val first = h.session.bases.single()
            val blocked = h.gate()
            val replacementBlocked = h.gate()
            h.session.afterBase = { call ->
                if (call.ordinal == 2) blocked.block()
                if (call.ordinal == 3) replacementBlocked.block()
            }
            h.act { it.setRenderWidth(960) }
            blocked.awaitEntered()
            val stale = h.session.bases[1]
            lateinit var retired: Job
            h.act { reader ->
                retired = requireNotNull(taskJob(reader, "rendering"))
                assertSame(first.image, reader.bitmap)
                reader.setAppearance(ThemeSettings(ReadingMode.SEPIA))
                assertTrue(stale.signal.isCanceled)
                assertTrue(retired.isCancelled)
                assertTrue(reader.pageImages.isEmpty())
                assertNull(reader.bitmap)
                assertFalse("The fake still owns the blocked return", stale.image.isRecycled)
            }
            assertEquals("Replacement work waits for the held render lock", 2, h.session.bases.size)
            blocked.open() // Fake returns its bitmap despite cancellation; it does not dispose it.
            replacementBlocked.awaitEntered()
            h.await { retired.isCompleted }
            h.act { reader ->
                assertTrue(stale.returned)
                assertTrue(stale.image.isRecycled)
                assertNull("Late old pixels must not appear while the replacement is withheld", reader.bitmap)
                assertTrue(reader.pageImages.isEmpty())
            }
            replacementBlocked.open()
            h.await { reader ->
                retired.isCompleted && h.session.bases.size == 3 &&
                    reader.pageImages[0]?.pdfSource === h.session.bases[2].source && idle(reader)
            }
            h.act { reader ->
                val replacement = h.session.bases[2]
                assertTrue("The fake must return normally after cancellation", stale.returned)
                assertTrue("ReaderModel's direct-result cleanup owns this disposal", stale.image.isRecycled)
                assertFalse("An older published bitmap may still be borrowed by a view", first.image.isRecycled)
                assertSame(replacement.image, reader.bitmap)
                assertFalse(replacement.image.isRecycled)
                assertNotEquals(stale.source.paper, replacement.source.paper)
                assertEquals(replacement.color, requireNotNull(reader.bitmap).getPixel(0, 0))
                assertEquals(1920, requireNotNull(reader.pageImages[0]).renderWidth)
                assertTrue(reader.failedPages.isEmpty())
                assertTrue(h.session.details.isEmpty())
            }
        }
    }

    @Test fun cancelledDirectPdfDetailIsRecycledAndCannotOverlayTheReplacementBase() {
        Harness().use { h ->
            h.start()
            val first = h.session.bases.single()
            val blocked = h.gate()
            val replacementBlocked = h.gate()
            h.session.afterDetail = { call -> if (call.ordinal == 1) blocked.block() }
            h.session.afterBase = { call -> if (call.ordinal == 2) replacementBlocked.block() }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            blocked.awaitEntered()
            val stale = h.session.details.single()
            val staleImage = requireNotNull(stale.image)
            lateinit var retired: Job
            h.act { reader ->
                retired = requireNotNull(taskJob(reader, "detailing"))
                reader.setAppearance(ThemeSettings(ReadingMode.SEPIA))
                assertTrue(stale.signal.isCanceled)
                assertTrue(retired.isCancelled)
                assertTrue(reader.pageDetails.isEmpty())
                assertFalse(staleImage.isRecycled)
            }
            assertEquals("The old detail still holds the render lock", 1, h.session.bases.size)
            blocked.open()
            replacementBlocked.awaitEntered()
            h.await { retired.isCompleted }
            h.act { reader ->
                assertTrue(stale.returned)
                assertTrue(staleImage.isRecycled)
                assertTrue("Late old detail must not publish before the replacement base", reader.pageDetails.isEmpty())
                assertTrue(reader.pageImages.isEmpty())
            }
            replacementBlocked.open()
            h.await { reader ->
                retired.isCompleted && h.session.bases.size == 2 && h.session.details.size == 2 &&
                    reader.pageImages[0]?.pdfSource === h.session.bases[1].source &&
                    reader.pageDetails[0]?.bitmap === h.session.details[1].image && idle(reader)
            }
            h.act { reader ->
                val replacement = h.session.bases[1]
                val detail = h.session.details[1]
                assertTrue("The fake must return normally after cancellation", stale.returned)
                assertTrue("The direct detail path must recycle its unpublished late result", staleImage.isRecycled)
                assertSame(first.source, stale.source)
                assertNotSame(stale.source, replacement.source)
                assertSame(replacement.source, detail.source)
                val published = requireNotNull(reader.pageDetails[0]).bitmap
                assertSame(requireNotNull(detail.image), published)
                assertFalse(published.isRecycled)
                assertEquals(replacement.color, published.getPixel(0, 0))
                assertSame(replacement.image, reader.bitmap)
                assertFalse(first.image.isRecycled)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun visiblePdfDetailSurvivesNeighborExitButRetiresWhenItsOwnPageLeaves() {
        Harness().use { h ->
            h.start(0..1)
            val base = h.session.bases.single { it.page == 0 }
            val retained = h.gate()
            val removed = h.gate()
            h.session.afterDetail = { call ->
                when (call.ordinal) {
                    1 -> retained.block()
                    2 -> removed.block()
                }
            }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            retained.awaitEntered()
            val first = h.session.details.single()
            h.act { reader ->
                val active = requireNotNull(taskJob(reader, "detailing"))
                reader.requestVisiblePages(0..0)
                assertSame(active, taskJob(reader, "detailing"))
                assertFalse(first.signal.isCanceled)
                assertSame(base.image, reader.pageImages[0]?.bitmap)
            }
            retained.open()
            h.await { reader -> reader.pageDetails[0]?.bitmap === first.image && idle(reader) }
            h.act { reader ->
                assertEquals(1, h.session.details.size)
                assertEquals(2, h.session.bases.size)
                assertSame(base.source, first.source)
                assertEquals(base.color, requireNotNull(first.image).getPixel(0, 0))
                reader.requestVisibleRegions(mapOf(0 to far))
            }
            removed.awaitEntered()
            val second = h.session.details[1]
            lateinit var retired: Job
            h.act { reader ->
                retired = requireNotNull(taskJob(reader, "detailing"))
                reader.requestVisiblePages(1..1)
                reader.updateCurrentPage(1)
                assertTrue(second.signal.isCanceled)
                assertTrue(retired.isCancelled)
                assertFalse(0 in reader.pageDetails)
            }
            removed.open()
            h.await { reader -> retired.isCompleted && idle(reader) }
            h.act { reader ->
                assertTrue(second.returned)
                assertTrue(requireNotNull(second.image).isRecycled)
                assertFalse(0 in reader.pageDetails)
                assertEquals(2, h.session.details.size)
                assertEquals(2, h.session.bases.size)
                assertTrue(reader.failedPages.isEmpty())
            }
        }
    }

    @Test fun visiblePdfDetailSurvivesWideningToWarmNeighbor() {
        Harness().use { h ->
            h.narrowWarmPdfWindow()
            val blocked = h.gate()
            h.session.afterDetail = { if (it.ordinal == 1) blocked.block() }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            blocked.awaitEntered()
            val first = h.session.details.single()
            lateinit var active: Job
            h.act { reader ->
                active = requireNotNull(taskJob(reader, "detailing"))
                val base = reader.pageImages.getValue(0)
                val neighbor = reader.pageImages.getValue(1)
                reader.requestMeasuredPageDemand(0..1, 0, true, reader.documentId)
                assertSame(active, taskJob(reader, "detailing"))
                assertFalse(first.signal.isCanceled)
                assertSame(base, reader.pageImages[0])
                assertSame(neighbor, reader.pageImages[1])
                assertSame(base.pdfSource, first.source)
            }
            blocked.open()
            h.await { active.isCompleted && idle(it) }
            h.act { reader ->
                assertEquals(1, h.session.details.size)
                assertEquals(2, h.session.bases.size)
                assertTrue(first.returned)
                val published = requireNotNull(first.image)
                assertSame(published, reader.pageDetails[0]?.bitmap)
                assertFalse(published.isRecycled)
                assertEquals(h.session.bases.first { it.page == 0 }.color, published.getPixel(0, 0))
            }
        }
    }

    @Test fun wideningToMissingPdfBaseCancelsDetailAndPublishesBaseFirst() =
        checkVisiblePdfDetailWithUnreadyNeighbor(warmNeighbor = false)

    @Test fun wideningToUndersizedPdfBaseCancelsDetailAndReplacesNeighbor() =
        checkVisiblePdfDetailWithUnreadyNeighbor(warmNeighbor = true)

    private fun checkVisiblePdfDetailWithUnreadyNeighbor(warmNeighbor: Boolean) {
        Harness().use { h ->
            if (warmNeighbor) {
                h.narrowWarmPdfWindow()
                h.act { it.setRenderWidth(1200) }
                h.await { it.pageImages[0]?.renderWidth == 2400 && idle(it) }
            } else h.start()
            val base = h.session.bases.last { it.page == 0 }
            val neighbor = h.session.bases.singleOrNull { it.page == 1 }
            val baseCount = h.session.bases.size
            val blocked = h.gate()
            val drawingBase = h.gate()
            val retryingDetail = if (warmNeighbor) null else h.gate()
            h.session.afterDetail = { if (it.ordinal == 1) blocked.block() else retryingDetail?.block() }
            h.session.afterBase = { if (it.page == 1) drawingBase.block() }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            blocked.awaitEntered()
            val stale = h.session.details.single()
            lateinit var retired: Job
            h.act { reader ->
                assertTrue(reader.failedPages.isEmpty())
                assertSame(base.image, reader.pageImages[0]?.bitmap)
                if (warmNeighbor) {
                    val cached = reader.pageImages.getValue(1)
                    assertSame(requireNotNull(neighbor).image, cached.bitmap)
                    assertFalse(cached.bitmap.isRecycled)
                    assertEquals(1440, cached.renderWidth)
                } else assertFalse(1 in reader.pageImages)
                retired = requireNotNull(taskJob(reader, "detailing"))
                reader.requestMeasuredPageDemand(0..1, 0, true, reader.documentId)
                assertTrue(stale.signal.isCanceled)
                assertTrue(retired.isCancelled)
            }
            blocked.open()
            drawingBase.awaitEntered()
            val replacement = h.session.bases.last()
            h.await { retired.isCompleted }
            h.act { reader ->
                assertTrue(stale.returned)
                assertTrue(requireNotNull(stale.image).isRecycled)
                assertEquals(1, replacement.page)
                assertSame(neighbor?.image, reader.pageImages[1]?.bitmap)
                if (!warmNeighbor) {
                    assertEquals(1, h.session.details.size)
                    assertTrue(reader.pageDetails.isEmpty())
                }
            }
            drawingBase.open()
            if (retryingDetail != null) {
                retryingDetail.awaitEntered()
                h.act { reader ->
                    assertSame(replacement.image, reader.pageImages[1]?.bitmap)
                    assertTrue(reader.pageDetails.isEmpty())
                }
                retryingDetail.open()
            }
            h.await { idle(it) }
            h.act { reader ->
                assertEquals(baseCount + 1, h.session.bases.size)
                assertSame(replacement.image, reader.pageImages[1]?.bitmap)
                assertEquals(if (warmNeighbor) 2400 else 1440, replacement.image.width)
                assertSame(base.image, reader.pageImages[0]?.bitmap)
                assertEquals(2, h.session.details.size)
                val retry = h.session.details.last()
                assertEquals(stale.region, retry.region)
                assertSame(base.source, retry.source)
                assertSame(requireNotNull(retry.image), reader.pageDetails[0]?.bitmap)
            }
        }
    }

    @Test fun wideningToFailedDrawablePdfBaseCancelsDetail() {
        Harness().use { h ->
            h.narrowWarmPdfWindow()
            val blocked = h.gate()
            h.session.afterDetail = { if (it.ordinal == 1) blocked.block() }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            blocked.awaitEntered()
            val stale = h.session.details.single()
            lateinit var retired: Job
            h.act { reader ->
                val neighbor = reader.pageImages.getValue(1)
                assertEquals(1440, neighbor.renderWidth)
                assertFalse(neighbor.bitmap.isRecycled)
                assertTrue(taskJob(reader, "rendering")?.isActive != true)
                assertTrue(reader.failedPages.isEmpty())
                // Narrowing prunes failure flags for this off-window neighbor. Set only the
                // flag after narrowing to isolate it on the same sized base as the warm case.
                ReaderModel::class.java.getDeclaredMethod("setFailedBasePages", Set::class.java)
                    .apply { isAccessible = true }.invoke(reader, setOf(1))
                retired = requireNotNull(taskJob(reader, "detailing"))
                reader.requestMeasuredPageDemand(0..1, 0, true, reader.documentId)
                assertTrue(stale.signal.isCanceled)
                assertTrue(retired.isCancelled)
                assertSame(neighbor, reader.pageImages[1])
                assertEquals(setOf(1), reader.failedPages)
            }
            blocked.open()
            h.await { retired.isCompleted && idle(it) }
            h.act { reader ->
                assertTrue(stale.returned)
                assertTrue(requireNotNull(stale.image).isRecycled)
                assertEquals(2, h.session.bases.size)
                assertEquals(2, h.session.details.size)
                val retry = h.session.details.last()
                assertSame(stale.source, retry.source)
                assertEquals(stale.region, retry.region)
                assertSame(requireNotNull(retry.image), reader.pageDetails[0]?.bitmap)
                assertEquals(setOf(1), reader.failedPages)
            }
        }
    }

    @Test fun laterPdfRegionOutsideHaloCancelsDetailKeptAcrossWidening() {
        Harness().use { h ->
            h.narrowWarmPdfWindow()
            val blocked = h.gate()
            val replacementBlocked = h.gate()
            h.session.afterDetail = {
                when (it.ordinal) {
                    1 -> blocked.block()
                    2 -> replacementBlocked.block()
                }
            }
            h.act { it.requestVisibleRegions(mapOf(0 to near)) }
            blocked.awaitEntered()
            val stale = h.session.details.single()
            lateinit var retired: Job
            h.act { reader ->
                retired = requireNotNull(taskJob(reader, "detailing"))
                reader.requestMeasuredPageDemand(0..1, 0, true, reader.documentId)
                assertSame(retired, taskJob(reader, "detailing"))
                assertFalse(stale.signal.isCanceled)
                assertFalse(pageDetailCovers(stale.region, far, 1))
                reader.requestVisibleRegions(mapOf(0 to far))
                assertTrue(stale.signal.isCanceled)
                assertTrue(retired.isCancelled)
            }
            blocked.open()
            replacementBlocked.awaitEntered()
            h.await { retired.isCompleted }
            h.act { reader ->
                assertTrue(stale.returned)
                assertTrue(requireNotNull(stale.image).isRecycled)
                assertTrue(reader.pageDetails.isEmpty())
            }
            replacementBlocked.open()
            h.await { idle(it) }
            h.act { reader ->
                assertEquals(2, h.session.bases.size)
                assertEquals(2, h.session.details.size)
                val replacement = h.session.details.last()
                assertSame(stale.source, replacement.source)
                assertTrue(pageDetailCovers(replacement.region, far, 1))
                assertSame(requireNotNull(replacement.image), reader.pageDetails[0]?.bitmap)
                assertEquals(replacement.region, reader.pageDetails[0]?.region)
            }
        }
    }

    @Test fun unchangedQueuedPdfDetailDrawsItsOriginalHalo() =
        checkQueuedPdfDetail(emptyList(), panA)

    @Test fun coveredQueuedPdfDetailUsesOriginalHaloForLatestDemand() =
        checkQueuedPdfDetail(listOf(panB), panA)

    @Test fun queuedPdfDetailSkipsHaloLeftBySuccessiveCoveredPans() =
        checkQueuedPdfDetail(listOf(panB, panC), panC)

    private fun checkQueuedPdfDetail(successors: List<PageRegion>, expectedDraw: PageRegion) {
        val session = DetailEntrySession()
        Harness(session).use { h ->
            h.start()
            val original = session.bases.single()
            lateinit var base: ReaderPageImage
            lateinit var owner: DetailOwner
            h.act { reader ->
                base = reader.pageImages.getValue(0)
                assertSame(original.source, base.pdfSource)
                withHeldRenderLock(reader) {
                    owner = startPanDetail(reader)
                    owner.submit(reader, successors)
                    assertTrue(session.entries.isEmpty())
                }
            }
            owner.awaitCompletion()
            h.act { reader ->
                assertTrue(idle(reader))
                assertFalse(owner.job.isCancelled)
                val entry = session.entries.single()
                assertEquals(pageDetailHalo(expectedDraw, 1), entry.region)
                assertSame(owner.signal, entry.signal)
                assertSame(original.source, entry.source)
                assertSame(base, reader.pageImages[0])
                assertSame(original, session.bases.single())
                assertPublishedDetail(reader, original, session.details.single(), entry.region, successors.lastOrNull() ?: panA)
            }
        }
    }

    @Test fun replacedPdfSourceCannotDispatchItsQueuedDetail() {
        val session = DetailEntrySession()
        Harness(session).use { h ->
            h.start()
            val original = session.bases.single()
            val replacing = h.gate()
            session.afterBase = { if (it.ordinal == 2) replacing.block() }
            lateinit var retired: DetailOwner
            h.act { reader ->
                withHeldRenderLock(reader) {
                    retired = startPanDetail(reader)
                    retired.submit(reader, listOf(panB, panC))
                    reader.setAppearance(ThemeSettings(ReadingMode.SEPIA))
                    assertTrue(retired.job.isCancelled)
                    assertTrue(retired.signal.isCanceled)
                    assertTrue(session.entries.isEmpty())
                }
            }
            replacing.awaitEntered()
            retired.awaitCompletion()
            h.act { reader ->
                assertTrue(session.entries.isEmpty())
                assertTrue(reader.pageDetails.isEmpty())
                assertNull(reader.pageImages[0])
            }
            replacing.open()
            h.await { it.pageDetails[0] != null && idle(it) }
            h.act { reader ->
                assertEquals(2, session.bases.size)
                val replacement = session.bases.last()
                assertNotSame(original.source, replacement.source)
                val entry = session.entries.single()
                assertSame(replacement.source, entry.source)
                assertNotSame(retired.signal, entry.signal)
                assertEquals(pageDetailHalo(panC, 1), entry.region)
                assertPublishedDetail(reader, replacement, session.details.single(), entry.region, panC)
            }
        }
    }

    @Test fun latestQueuedPdfDetailWithExpiredSourceReacquiresAndPublishes() {
        val session = DetailEntrySession()
        Harness(session).use { h ->
            h.start()
            val original = session.bases.single()
            val reacquiring = h.gate()
            session.afterBase = { if (it.ordinal == 2) reacquiring.block() }
            lateinit var owner: DetailOwner
            h.act { reader ->
                withHeldRenderLock(reader) {
                    owner = startPanDetail(reader)
                    owner.submit(reader, listOf(panB, panC))
                    session.evicted = original.source
                    assertTrue(session.entries.isEmpty())
                }
            }
            reacquiring.awaitEntered()
            owner.awaitCompletion()
            val halo = pageDetailHalo(panC, 1)
            h.act { reader ->
                val entry = session.entries.single()
                assertSame(original.source, entry.source)
                assertSame(owner.signal, entry.signal)
                assertEquals(halo, entry.region)
                val expired = session.details.single()
                assertSame(original.source, expired.source)
                assertTrue(expired.returned)
                assertNull(expired.image)
                val retained = reader.pageImages.getValue(0)
                assertSame(original.image, retained.bitmap)
                assertNull(retained.pdfSource)
                assertTrue(retained.missingThemeContext)
                assertTrue(reader.pageDetails.isEmpty())
            }
            reacquiring.open()
            h.await { it.pageDetails[0] != null && idle(it) }
            h.act { reader ->
                assertEquals(2, session.bases.size)
                val recovered = session.bases.last()
                assertNotSame(original.source, recovered.source)
                assertEquals(listOf(halo, halo), session.entries.map { it.region })
                assertSame(recovered.source, session.entries.last().source)
                assertEquals(2, session.details.size)
                assertPublishedDetail(reader, recovered, session.details.last(), halo, panC)
                reader.requestVisibleRegions(mapOf(0 to panC))
                assertTrue(idle(reader))
            }
        }
    }

    @Test fun alreadyEnteredPdfDetailIsDiscardedBeforeSameJobPublishesLatestHalo() {
        val session = DetailEntrySession()
        Harness(session).use { h ->
            h.start()
            val original = session.bases.single()
            val holdingA = h.gate()
            val enteringC = h.gate()
            session.afterDetail = { if (it.ordinal == 1) holdingA.block() }
            session.onEntry = { if (session.entries.size == 2) enteringC.block() }
            lateinit var base: ReaderPageImage
            lateinit var owner: DetailOwner
            h.act { reader ->
                base = reader.pageImages.getValue(0)
                owner = startPanDetail(reader)
            }
            holdingA.awaitEntered()
            val stale = session.details.single()
            val staleBitmap = requireNotNull(stale.image)
            h.act { reader ->
                assertSame(original.source, stale.source)
                assertSame(owner.signal, stale.signal)
                assertFalse(staleBitmap.isRecycled)
                owner.submit(reader, listOf(panB, panC))
                assertEquals(pageDetailHalo(panA, 1), session.entries.single().region)
            }
            holdingA.open()
            enteringC.awaitEntered()
            val expectedRegions = listOf(pageDetailHalo(panA, 1), pageDetailHalo(panC, 1))
            h.act { reader ->
                owner.assertCurrent(reader)
                assertEquals(expectedRegions, session.entries.map { it.region })
                for (entry in session.entries) {
                    assertSame(original.source, entry.source)
                    assertSame(owner.signal, entry.signal)
                }
                assertTrue(stale.returned)
                assertTrue(staleBitmap.isRecycled)
                assertSame(stale, session.details.single())
                assertTrue(reader.pageDetails.isEmpty())
                assertSame(base, reader.pageImages[0])
                assertSame(original.image, reader.bitmap)
            }
            enteringC.open()
            owner.awaitCompletion()
            h.act { reader ->
                assertTrue(idle(reader))
                assertFalse(owner.job.isCancelled)
                assertSame(original, session.bases.single())
                assertSame(base, reader.pageImages[0])
                assertEquals(expectedRegions, session.entries.map { it.region })
                assertEquals(2, session.details.size)
                assertPublishedDetail(reader, original, session.details.last(), expectedRegions.last(), panC)
            }
        }
    }

    // Observe the method boundary even for a cancelled call or a genuine null source lookup.
    private class DetailEntrySession : Session() {
        data class Entry(val source: PdfReaderSource, val region: PageRegion, val signal: CancellationSignal)
        val entries = CopyOnWriteArrayList<Entry>()
        @Volatile var onEntry: () -> Unit = {}

        override fun readerDetail(source: PdfReaderSource, region: PageRegion, signal: CancellationSignal): Bitmap? {
            entries.add(Entry(source, region, signal))
            onEntry()
            return super.readerDetail(source, region, signal)
        }
    }

    private fun withHeldRenderLock(reader: ReaderModel, block: () -> Unit) {
        val lock = ReaderModel::class.java.getDeclaredField("renderLock").apply { isAccessible = true }.get(reader) as Mutex
        val owner = Any()
        assertTrue("Expected an idle, warm reader", lock.tryLock(owner))
        try { block() } finally { lock.unlock(owner) }
    }

    private fun startPanDetail(reader: ReaderModel): DetailOwner {
        assertTrue(idle(reader))
        assertTrue(reader.pageDetails.isEmpty())
        val a = pageDetailHalo(panA, 1)
        assertTrue(pageDetailCovers(a, panB, 1))
        assertTrue(pageDetailCovers(pageDetailHalo(panB, 1), panC, 1))
        assertFalse(pageDetailCovers(a, panC, 1))
        reader.requestVisibleRegions(mapOf(0 to panA))
        // Task.start enters undispatched. With no base upgrade pending, A is captured before the IO hop.
        val task = ReaderModel::class.java.getDeclaredField("detailing").apply { isAccessible = true }.get(reader)
        val signal = task.javaClass.getDeclaredField("signal").apply { isAccessible = true }.get(task) as CancellationSignal
        return DetailOwner(requireNotNull(taskJob(reader, "detailing")), signal).also { it.assertCurrent(reader) }
    }

    private class DetailOwner(val job: Job, val signal: CancellationSignal) {
        fun assertCurrent(reader: ReaderModel) {
            assertSame(job, taskJob(reader, "detailing"))
            assertTrue(job.isActive)
            assertFalse(signal.isCanceled)
        }

        fun submit(reader: ReaderModel, successors: List<PageRegion>) {
            for (region in successors) {
                reader.requestVisibleRegions(mapOf(0 to region))
                assertCurrent(reader)
            }
        }

        fun awaitCompletion() {
            val done = CountDownLatch(1)
            val handle = job.invokeOnCompletion { done.countDown() }
            try { assertTrue("PDF detail job did not retire", done.await(5, TimeUnit.SECONDS)) }
            finally { handle.dispose() }
        }
    }

    private fun assertPublishedDetail(reader: ReaderModel, base: BaseCall, call: DetailCall,
        halo: PageRegion, demand: PageRegion) {
        assertTrue(call.returned)
        assertFalse(call.signal.isCanceled)
        assertSame(base.source, call.source)
        assertEquals(halo, call.region)
        val published = reader.pageDetails.getValue(0)
        val image = requireNotNull(call.image)
        assertSame(image, published.bitmap)
        assertFalse(image.isRecycled)
        assertEquals(halo, published.region)
        assertTrue(pageDetailCovers(published.region, demand, 1))
        val displayed = reader.pageImages.getValue(0)
        assertSame(base.source, displayed.pdfSource)
        assertSame(base.image, displayed.bitmap)
        assertSame(base.image, reader.bitmap)
        assertTrue(reader.failedPages.isEmpty())
    }

    private fun Harness.narrowWarmPdfWindow() {
        start(0..1)
        act { it.requestMeasuredPageDemand(0..0, 0, true, it.documentId) }
        await { idle(it) }
    }

    private class Gate {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        fun block() {
            entered.countDown()
            check(released.await(15, TimeUnit.SECONDS)) { "Test did not release its owned PDF gate" }
        }
        fun awaitEntered() { assertTrue("Expected PDF call did not enter", entered.await(5, TimeUnit.SECONDS)) }
        fun open() { released.countDown() }
    }

    /** Same scoped admission pattern as ReaderVisiblePagePriorityTest; no Lease substitution. */
    private class Harness(val session: Session = Session(), mode: ReadingMode = ReadingMode.ADAPTIVE, zoom: Float = 2f,
        pdfPaperGrainQualified: Boolean = false, private val openedSession: DocumentSession = session) : Closeable {
        private val fixture = ReaderPersistenceTest().Fixture(pdfPaperGrainQualified = pdfPaperGrainQualified)
        private val gates = mutableListOf<Gate>()
        init {
            try {
                fixture.launch(width = 0)
                act { reader -> reader.openPreparedDocument(null) { _, signal ->
                    signal.throwIfCanceled()
                    PreparedDocument("c".repeat(64), 0, openedSession.info.title, openedSession.info.mimeType,
                        openedSession, null, null)
                } }
                await { !it.loading && it.info != null }
                act { reader ->
                    ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.setBoolean(reader, true)
                    reader.setAppearance(ThemeSettings(mode))
                    reader.updateViewport(reader.viewport.copy(zoom = zoom))
                }
            } catch (failure: Throwable) {
                try { fixture.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun act(action: (ReaderModel) -> Unit) = fixture.act(action)
        fun await(ready: (ReaderModel) -> Boolean) = fixture.await { reader ->
            assertEquals("PDF display must not fall through to generic raster/theme/detail", 0, session.genericCalls.get())
            assertEquals("Fake cleanup must not masquerade as model disposal", 0, session.fakeDisposals.get())
            ready(reader)
        }
        fun start(visible: IntRange = 0..0) {
            act { it.requestVisiblePages(visible); it.setRenderWidth(720) }
            await { it.pageImages.keys.containsAll(visible.toList()) && idle(it) }
        }
        fun gate() = Gate().also(gates::add)
        override fun close() {
            gates.forEach { it.open() } // Release before the real fixture joins and closes its model.
            fixture.close()
            if (openedSession === session) {
                assertEquals("All borrowed PDF workers must release the session", 1, session.closes.get())
            }
            assertEquals("A gate failure is not successful model disposal", 0, session.fakeDisposals.get())
        }
    }

    private data class BaseCall(val ordinal: Int, val page: Int, val source: PdfReaderSource,
        val image: Bitmap, val color: Int, val signal: CancellationSignal) {
        @Volatile var returned = false
    }
    private data class DetailCall(val ordinal: Int, val source: PdfReaderSource, val region: PageRegion,
        val image: Bitmap?, val signal: CancellationSignal) {
        @Volatile var returned = false
    }

    private open class Session(private val authored: Boolean = false, private val rasterAspect: Float = .5f,
        private val continuityPixels: Boolean = false, private val rasterAspects: Map<Int, Float> = emptyMap()) :
        DocumentSession, PdfReaderDisplayOwner, PdfReaderDisplay {
        override val info = DocumentInfo("pdf-source-state.pdf", "application/pdf", "pdf", 2, false, "ORIGINAL_LAYOUT")
        override val pdfReaderDisplay: PdfReaderDisplay get() = this
        val bases = CopyOnWriteArrayList<BaseCall>()
        val details = CopyOnWriteArrayList<DetailCall>()
        val genericCalls = AtomicInteger()
        val aspectCalls = AtomicInteger()
        val authoredRenders = CopyOnWriteArrayList<Bitmap>()
        val fakeDisposals = AtomicInteger()
        val closes = AtomicInteger()
        @Volatile var fallbackBaseOrdinals: Set<Int> = emptySet()
        @Volatile var evicted: PdfReaderSource? = null
        @Volatile var afterAuthored: () -> Unit = {}
        @Volatile var afterBase: (BaseCall) -> Unit = {}
        @Volatile var afterDetail: (DetailCall) -> Unit = {}
        private fun rasterAspect(index: Int) = rasterAspects[index] ?: rasterAspect

        override fun pageAspect(index: Int, signal: CancellationSignal): Float {
            signal.throwIfCanceled()
            aspectCalls.incrementAndGet()
            return rasterAspect(index)
        }
        override fun renderAuthoredPage(index: Int, signal: CancellationSignal, widthForAspect: (Float) -> Int): Bitmap? {
            if (!authored) return null
            signal.throwIfCanceled()
            val width = widthForAspect(rasterAspect(index))
            val bitmap = Bitmap.createBitmap(width, (width * rasterAspect(index)).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.CYAN)
                authoredRenders += bitmap
                afterAuthored()
                return bitmap
            } catch (failure: Throwable) {
                fakeDisposals.incrementAndGet()
                bitmap.recycle()
                throw failure
            }
        }
        override fun readerBase(index: Int, width: Int, paper: Int, ink: Int, signal: CancellationSignal,
            roughness: Int): PdfReaderBase {
            signal.throwIfCanceled()
            val ordinal = bases.size + 1
            // Models the real readerBase contract after non-cancelled reopen/draw failure:
            // a valid authored bitmap with selection=null and roughness zero.
            val applied = ordinal !in fallbackBaseOrdinals
            val source = PdfReaderSource(this, index, if (applied) Any() else null, paper, ink,
                if (applied) roughness else 0, immutableSnapshot = true)
            val image = Bitmap.createBitmap(width, (width * rasterAspect(index)).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val color = if (!applied) Color.WHITE else if (continuityPixels) paper or (0xff shl 24)
                else Color.rgb(ordinal * 40, index * 80, 90)
            val call = BaseCall(ordinal, index, source, image, color, signal)
            try {
                image.eraseColor(color)
                // A fixed authored-image marker must not be recolored or cleared by continuity.
                if (continuityPixels) image.setPixel(image.width / 2, image.height / 2, Color.MAGENTA)
                bases += call
                afterBase(call)
                // No cancellation check here: tests require ReaderModel to reject/dispose late returns.
                val result = PdfReaderBase(image, source)
                call.returned = true
                return result
            } catch (failure: Throwable) { fakeDisposals.incrementAndGet(); image.recycle(); throw failure }
        }
        override fun readerDetail(source: PdfReaderSource, region: PageRegion, signal: CancellationSignal): Bitmap? {
            signal.throwIfCanceled()
            val base = bases.single { it.source === source }
            val image = if (source === evicted) null else Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
            val call = DetailCall(details.size + 1, source, region, image, signal)
            try {
                image?.eraseColor(base.color)
                details += call
                afterDetail(call)
                call.returned = true
                return image // Also deliberately return after cancellation for the direct-detail test.
            } catch (failure: Throwable) { fakeDisposals.incrementAndGet(); image?.recycle(); throw failure }
        }
        private fun unexpected(): Nothing {
            genericCalls.incrementAndGet()
            error("Unexpected generic PDF display route")
        }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap = unexpected()
        override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            if (!authored) return unexpected()
            signal.throwIfCanceled()
            assertEquals(ReadingMode.ORIGINAL, settings.mode)
            return bitmap
        }
        override fun renderRegion(index: Int, region: PageRegion, settings: ThemeSettings, signal: CancellationSignal): Bitmap = unexpected()
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes.incrementAndGet() }
    }

    companion object {
        private val panA = PageRegion(.25f, .25f, .5f, .5f, 768, 768)
        private val panB = panA.copy(left = .28125f, right = .53125f)
        private val panC = panA.copy(left = .3125f, right = .5625f)
        private val near = PageRegion(.05f, .05f, .25f, .25f, 128, 128)
        private val far = PageRegion(.75f, .75f, .95f, .95f, 128, 128)
        private fun taskJob(reader: ReaderModel, name: String): Job? {
            val task = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(reader)
            return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
        }
        private fun idle(reader: ReaderModel) =
            taskJob(reader, "rendering")?.isActive != true && taskJob(reader, "detailing")?.isActive != true
    }
}
