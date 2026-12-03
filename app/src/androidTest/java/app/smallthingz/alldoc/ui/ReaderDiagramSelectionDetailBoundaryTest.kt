package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.net.Uri
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.RenderedLabelPage
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.BitmapTheme
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.RegionThemeContext
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real model/view publication with an injected session; no native diagram renderer is invoked. */
@RunWith(AndroidJUnit4::class)
class ReaderDiagramSelectionDetailBoundaryTest {
    @Test fun selectedBitmapRetiresPublishedAndLateOrdinaryDetail() {
        // The render lock serializes detail and label workers. Cover both legal sides of
        // selection: a tile already published, and a cancelled worker still returning pixels.
        for (publishedFirst in listOf(true, false)) {
            val session = BoundarySession()
            val gate = Gate()
            ReaderPersistenceTest().Fixture().use { fixture ->
                try {
                    open(fixture, session)
                    lateinit var ordinaryContext: RegionThemeContext
                    fixture.act { ordinaryContext = requireNotNull(it.pageImages[0]?.themeContext) }
                    val wanted = PageRegion(.1f, .1f, .9f, .9f, 320, 320)
                    if (!publishedFirst) session.detailGate = gate
                    lateinit var oldDetail: Job
                    fixture.act {
                        it.requestVisibleRegions(mapOf(0 to wanted))
                        oldDetail = requireNotNull(workerJob(it, "detailing"))
                    }
                    if (publishedFirst) fixture.await { it.pageDetails[0] != null }
                    else assertTrue("Ordinary detail entered", gate.entered.await(5, TimeUnit.SECONDS))
                    val unavailable = AtomicInteger()
                    lateinit var labelsJob: Job
                    fixture.act {
                        if (!publishedFirst) {
                            // Normal empty viewport demand cancels the old worker while it owns
                            // the lock. Label rendering must wait for that worker to retire.
                            it.requestVisibleRegions(emptyMap())
                            assertTrue(oldDetail.isCancelled)
                        }
                        requestLabels(it, unavailable)
                        labelsJob = requireNotNull(workerJob(it, "selecting"))
                    }
                    gate.release.countDown()
                    join(oldDetail)
                    join(labelsJob)
                    fixture.await { it.pageImages[0]?.renderedLabels === session.labels }
                    fixture.act {
                        val selected = requireNotNull(it.pageImages[0])
                        assertSame(session.selected, selected.bitmap)
                        assertSame(session.labels, selected.renderedLabels)
                        assertNull(selected.themeContext)
                        assertFalse(selected.themeContextRequired)
                        assertNull("No ordinary tile may overlay the selected owner", it.pageDetails[0])
                        assertTrue(diagramPaintDetailAdmission(it, null).requested.isEmpty())
                        assertEquals(0, unavailable.get())
                    }
                    assertSame(ordinaryContext, session.detailContexts.first())
                    if (!publishedFirst) assertTrue("Cancelled unpublished pixels retire", requireNotNull(gate.bitmap).isRecycled)

                    // A direct demand must use the published selected base's null context,
                    // never recover the still-retained ordinary context from the session.
                    session.detailGate = null
                    lateinit var rejectedDetail: Job
                    fixture.act {
                        it.requestVisibleRegions(mapOf(0 to wanted))
                        rejectedDetail = requireNotNull(workerJob(it, "detailing"))
                    }
                    join(rejectedDetail)
                    fixture.act {
                        assertSame(session.selected, it.pageImages[0]?.bitmap)
                        assertNull(it.pageDetails[0])
                        assertNull(it.pageImages[0]?.themeContext)
                        it.requestVisibleRegions(emptyMap())
                    }
                    assertEquals(2, session.detailContexts.size)
                    assertNull("Selected publication must not reuse the old fit context", session.detailContexts.last())
                } finally { gate.release.countDown() }
            }
            assertEquals(1, session.closes.get())
        }
    }

    @Test fun zoomReplacementRejectsPendingAndPublishedLabelGeometry() {
        val session = BoundarySession()
        val gate = Gate()
        ReaderPersistenceTest().Fixture().use { fixture ->
            try {
                open(fixture, session)
                session.labelGate = gate
                val unavailable = AtomicInteger()
                lateinit var pending: Job
                fixture.act {
                    requestLabels(it, unavailable)
                    pending = requireNotNull(workerJob(it, "selecting"))
                }
                assertTrue("Selected render entered", gate.entered.await(5, TimeUnit.SECONDS))
                // Invalidate its captured render generation while its worker still owns the lock.
                fixture.act { it.updateViewport(ViewportState(zoom = 2f)) }
                gate.release.countDown()
                join(pending)
                fixture.await { it.pageImages[0]?.bitmap?.width == 1440 && !it.pageLoading }
                fixture.act {
                    assertNull(it.pageImages[0]?.renderedLabels)
                    assertEquals(1, unavailable.get())
                    assertTrue("Late label bitmap cannot publish against the new generation", requireNotNull(gate.bitmap).isRecycled)
                }

                session.labelGate = null
                fixture.act { it.updateViewport(ViewportState()) }
                fixture.await { it.pageImages[0]?.bitmap?.width == 720 && !it.pageLoading }
                lateinit var accepted: Job
                fixture.act {
                    requestLabels(it, unavailable)
                    accepted = requireNotNull(workerJob(it, "selecting"))
                }
                join(accepted)
                fixture.await { it.pageImages[0]?.renderedLabels === session.labels }
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    var createdPages: NativeReaderPages? = null
                    lateinit var controller: NativePageSelectionController
                    try {
                        scenario.onActivity { activity ->
                            pages = NativeReaderPages(activity, callbacks(fixture.reader.documentId))
                            createdPages = pages
                            activity.setContentView(pages)
                            pages.bind(state(fixture.reader))
                            controller = NativeReaderPages::class.java.getDeclaredField("selection")
                                .apply { isAccessible = true }.get(pages) as NativePageSelectionController
                        }
                        fixture.await { pages.pageGeometry(0) != null && pages.displayedPageBitmap(0) === session.selected }
                        scenario.onActivity {
                            assertNull("Selected glyph pixels have no ordinary detail demand", pages.pageVisibleRegion(0))
                            assertTrue(controller.beginWord(0, PointF(.3f, .3f), PointF(), PointF(1f, 1f)))
                            assertSame(session.labels, requireNotNull(controller.selection).cachedPage)
                        }
                        fixture.act { it.updateViewport(ViewportState(zoom = 2f)) }
                        fixture.await { it.pageImages[0]?.bitmap?.width == 1440 && it.pageImages[0]?.renderedLabels == null }
                        lateinit var replacementContext: RegionThemeContext
                        scenario.onActivity {
                            val next = state(fixture.reader)
                            replacementContext = requireNotNull(next.images[0]?.themeContext)
                            assertNull(next.selectionText(0))
                            pages.bind(next)
                            assertNull("A new ordinary base cannot retain selected glyph coordinates", controller.selection)
                            assertNull(controller.copyText)
                        }
                        lateinit var detail: Job
                        fixture.act {
                            it.requestVisibleRegions(mapOf(0 to PageRegion(.2f, .2f, .8f, .8f, 320, 320)))
                            detail = requireNotNull(workerJob(it, "detailing"))
                        }
                        join(detail)
                        fixture.act {
                            assertNotNull(it.pageDetails[0])
                            assertNull(it.pageImages[0]?.renderedLabels)
                            assertSame(replacementContext, it.pageImages[0]?.themeContext)
                        }
                        assertSame("Detail belongs to the replacement base", replacementContext, session.detailContexts.last())
                    } finally { scenario.onActivity { createdPages?.dispose() } }
                }
            } finally { gate.release.countDown() }
        }
        assertEquals(1, session.closes.get())
    }

    private fun requestLabels(reader: ReaderModel, unavailable: AtomicInteger) {
        val identity = reader.documentId
        // Do not hide a generation/base guard defect behind a test-owned current predicate.
        reader.requestRenderedLabels(0, identity, RenderedLabelRequest(
            current = { reader.documentId == identity }, unavailable = { unavailable.incrementAndGet() }))
    }

    private fun workerJob(reader: ReaderModel, name: String): Job? {
        val task = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
    }

    private fun join(job: Job) = runBlocking { withTimeout(15_000) { job.join() } }

    private fun open(fixture: ReaderPersistenceTest.Fixture, session: BoundarySession) {
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        val input = File(fixture.context.root, "selection-boundary.dot").apply { writeText("digraph { A -> B; }\n") }
        val bytes = input.readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val uri = Uri.fromFile(input)
        // Existing ReaderDiagramCoverPriorityTest opener seam; no document/native parser.
        val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
            signal.throwIfCanceled()
            PreparedDocument(hash, bytes.size.toLong(), input.name, session.info.mimeType, session, uri, null)
        }
        fixture.act {
            it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false))
            ReaderModel::class.java.declaredMethods.single { method -> method.name == "openDocument" }
                .apply { isAccessible = true }.invoke(it, uri, null, opener)
        }
        fixture.await { it.info != null && !it.loading }
        fixture.act { it.choosePageView(false); it.setRenderWidth(720) }
        fixture.await { it.pageImages[0]?.bitmap?.width == 720 && it.pageImages[0]?.themeContext != null && !it.pageLoading }
    }

    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var bitmap: Bitmap? = null
        fun hold(image: Bitmap) {
            bitmap = image
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS)) { "Fixture worker was not released" }
            // Deliberately return even after cancellation: publication must police stale pixels.
        }
    }

    private class BoundarySession : DocumentSession {
        override val info = DocumentInfo("selection-boundary.dot", "text/vnd.graphviz", "graphviz", 1, true,
            "DIAGRAM", supportsPageText = false, supportsRenderedLabels = true)
        override val fittedPageRasterWidthLimit = 1600
        val closes = AtomicInteger()
        val detailContexts = CopyOnWriteArrayList<RegionThemeContext?>()
        private val box = TextBox(0, 5, .2f, .2f, .6f, .4f)
        val labels = PageText("Start", listOf(box), complete = false, glyphs = listOf(box), scope = PageTextScope.RENDERED_LABELS)
        @Volatile var selected: Bitmap? = null
        @Volatile var detailGate: Gate? = null
        @Volatile var labelGate: Gate? = null
        private var context: RegionThemeContext? = null
        override fun pageAspect(index: Int, signal: CancellationSignal) = 1f
        override fun text(signal: CancellationSignal) = "Start"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            return image(width, width, Color.BLUE)
        }
        override fun themePage(index: Int, bitmap: Bitmap, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            context = BitmapTheme.prepareContext(bitmap, settings, signal)
            return bitmap
        }
        override fun pageThemeContext(index: Int, settings: ThemeSettings, signal: CancellationSignal) = context
        override fun renderPageWithLabels(index: Int, width: Int, appearance: ThemeSettings,
            signal: CancellationSignal): RenderedLabelPage {
            signal.throwIfCanceled()
            val bitmap = image(width, width, Color.MAGENTA)
            try {
                selected = bitmap
                labelGate?.hold(bitmap)
                return RenderedLabelPage(bitmap, labels)
            } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        }
        override fun renderRegionWithContext(index: Int, region: PageRegion, settings: ThemeSettings,
            signal: CancellationSignal, context: RegionThemeContext?): Bitmap? {
            detailContexts += context
            if (context == null) return null
            signal.throwIfCanceled()
            val bitmap = image(region.width, region.height, Color.GREEN)
            try { detailGate?.hold(bitmap); return bitmap }
            catch (failure: Throwable) { bitmap.recycle(); throw failure }
        }
        override fun close() { closes.incrementAndGet() }
        private fun image(width: Int, height: Int, color: Int) =
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    }

    private fun state(reader: ReaderModel) = NativeReaderPagesState(
        identity = reader.documentId, count = 1, page = 0, fraction = 0f, viewport = reader.viewport,
        positionRevision = 0L, images = reader.pageImages, aspects = mapOf(0 to 1f), details = reader.pageDetails,
        text = emptyMap(), failedPages = reader.failedPages, searchHighlight = null, horizontal = false,
        active = true, accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
        leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(), supportsRenderedLabels = true)

    private fun callbacks(identity: Long) = NativeReaderPagesCallbacks(
        allowed = { it == identity }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
        viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> }, selectPageText = null,
        visibleRegions = { _, _ -> })
}
