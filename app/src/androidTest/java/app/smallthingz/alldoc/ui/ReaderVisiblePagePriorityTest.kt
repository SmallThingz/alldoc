package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.CancellationSignal
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Model scheduling only: synthetic pixels, real admission/leases, no device timing claim. */
@RunWith(AndroidJUnit4::class)
class ReaderVisiblePagePriorityTest {
    @Test fun blankVisiblePagePreemptsRetainedUpgradeAndRejectsItsLatePixels() {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            val releaseResumed = CountDownLatch(1)
            val stale = AtomicReference<Bitmap>()
            val oldSignal = AtomicReference<CancellationSignal>()
            val upgradeCalls = AtomicInteger()
            try {
                open(fixture, session)
                fixture.act { it.setRenderWidth(720) }
                fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
                lateinit var original: Bitmap
                fixture.act { original = requireNotNull(it.bitmap) }
                session.afterRaster = { index, width, image, signal ->
                    if (index == 0 && width == 1920) {
                        if (upgradeCalls.getAndIncrement() == 0) {
                            stale.set(image)
                            oldSignal.set(signal)
                            entered.countDown()
                            // Deliberately ignore cancellation until the backend returns its bitmap.
                            check(release.await(15, TimeUnit.SECONDS))
                        } else {
                            resumed.countDown()
                            check(releaseResumed.await(15, TimeUnit.SECONDS))
                        }
                    }
                }
                fixture.act { it.setRenderWidth(960) }
                assertTrue("Current-page upgrade must enter the backend", entered.await(5, TimeUnit.SECONDS))
                lateinit var retiredJob: Job
                lateinit var replacementJob: Job
                fixture.act { reader ->
                    retiredJob = requireNotNull(renderJob(reader))
                    reader.requestVisiblePages(0..1)
                    assertEquals("Keep page 0 as the reading anchor", 0, reader.page)
                    assertTrue("Blank page 1 must preempt page 0's upgrade", oldSignal.get().isCanceled)
                    assertTrue(retiredJob.isCancelled)
                    replacementJob = requireNotNull(renderJob(reader))
                    assertNotSame(retiredJob, replacementJob)
                    assertSame("Existing pixels must survive cancellation", original, reader.bitmap)
                    assertNull(reader.pageImages[1])
                    repeat(20) { reader.requestVisiblePages(0..1) }
                    assertSame("Repeated callbacks must keep the queued first raster", replacementJob, renderJob(reader))
                    assertFalse(replacementJob.isCancelled)
                    assertTrue(reader.failedPages.isEmpty())
                }
                assertEquals("Native work remains serialized until the old call exits", listOf(0, 0), session.pages())
                release.countDown()
                assertTrue("Interrupted upgrade must resume after the blank page", resumed.await(5, TimeUnit.SECONDS))
                fixture.await { retiredJob.isCompleted && it.pageImages[1] != null }
                fixture.act { reader ->
                    assertEquals(listOf(0, 0, 1, 0), session.pages())
                    assertSame("Only new visible pixels publish before the retry finishes", original, reader.bitmap)
                    assertTrue("Late unpublished pixels must be recycled", stale.get().isRecycled)
                    assertFalse(original.isRecycled)
                    assertEquals(Color.BLUE, requireNotNull(reader.pageImages[1]).bitmap.getPixel(0, 0))
                    repeat(20) { reader.requestVisiblePages(0..1) }
                    assertSame("Satisfied visible pages must not preempt the retry", replacementJob, renderJob(reader))
                    assertFalse(replacementJob.isCancelled)
                }
                releaseResumed.countDown()
                fixture.await { it.pageImages[0]?.renderWidth == 1920 && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertNotSame(original, reader.bitmap)
                    assertFalse(original.isRecycled)
                    assertFalse(reader.pageLoading)
                    assertTrue(reader.failedPages.isEmpty())
                    assertTrue(reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                    val images = reader.pageImages.toMap()
                    repeat(5) {
                        reader.goToPage(1)
                        reader.goToPage(0)
                        reader.requestVisiblePages(0..1)
                    }
                    images.forEach { (index, image) -> assertSame(image.bitmap, reader.pageImages[index]?.bitmap) }
                    assertEquals("Repeated short scrolls reuse completed pixels", listOf(0, 0, 1, 0), session.pages())
                }
            } finally { release.countDown(); releaseResumed.countDown() }
        }
        assertEquals("Cancelled and replacement tasks must release their leases", 1, session.closes.get())
    }

    @Test fun anotherBlankVisiblePageDoesNotCancelAnActiveFirstRaster() =
        checkBlankPagePriority(makePendingCurrent = false)

    @Test fun missingCurrentPageStillPreemptsAnotherBlankVisiblePage() =
        checkBlankPagePriority(makePendingCurrent = true)

    private fun checkBlankPagePriority(makePendingCurrent: Boolean) {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val signal = AtomicReference<CancellationSignal>()
            try {
                open(fixture, session)
                fixture.act { it.setRenderWidth(720) }
                fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
                session.afterRaster = { index, _, _, cancellation ->
                    if (index == 2) {
                        signal.set(cancellation)
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                fixture.act { it.requestVisiblePages(2..2) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    val active = renderJob(reader)
                    // pageOrder is now [0,1,2]; pending page 1 differs from active page 2.
                    reader.requestVisiblePages(1..2)
                    repeat(20) { reader.requestVisiblePages(1..2) }
                    assertSame("Two missing visible pages need progress, not restart churn", active, renderJob(reader))
                    assertFalse(signal.get().isCanceled)
                    assertNull(reader.pageImages[1])
                    assertNull(reader.pageImages[2])
                    assertNotNull(reader.bitmap)
                    if (makePendingCurrent) {
                        // Keep page 2 in the visible range to isolate the missingCurrent branch.
                        reader.updateCurrentPage(1)
                        assertTrue("The reading anchor retains its existing higher priority", signal.get().isCanceled)
                        assertNotSame(active, renderJob(reader))
                        assertNull(reader.bitmap)
                        assertTrue(reader.pageLoading)
                    }
                }
                release.countDown()
                fixture.await { it.pageImages.keys.containsAll(listOf(1, 2)) && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals(if (makePendingCurrent) listOf(0, 2, 1, 2) else listOf(0, 2, 1), session.pages())
                    assertFalse(reader.pageLoading)
                    assertTrue(reader.failedPages.isEmpty())
                }
            } finally { release.countDown() }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun visibleUpgradesWithUsablePixelsDoNotPreemptEachOther() {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val signal = AtomicReference<CancellationSignal>()
            try {
                open(fixture, session)
                fixture.act { it.requestVisiblePages(0..1); it.setRenderWidth(720) }
                fixture.await { it.pageImages.size == 2 && renderJob(it)?.isActive != true }
                val oldImages = mutableMapOf<Int, Bitmap>()
                fixture.act { reader -> reader.pageImages.forEach { (index, image) -> oldImages[index] = image.bitmap } }
                session.afterRaster = { index, width, _, cancellation ->
                    if (index == 0 && width == 1920) {
                        signal.set(cancellation)
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                fixture.act { it.setRenderWidth(960) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    val active = renderJob(reader)
                    repeat(20) { reader.requestVisiblePages(0..1) }
                    assertSame(active, renderJob(reader))
                    assertFalse(signal.get().isCanceled)
                    oldImages.forEach { (index, image) -> assertSame(image, reader.pageImages[index]?.bitmap) }
                }
                release.countDown()
                fixture.await { it.pageImages.values.all { image -> image.renderWidth == 1920 } && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals(listOf(0, 1, 0, 1), session.pages())
                    oldImages.forEach { (index, image) ->
                        assertNotSame(image, reader.pageImages[index]?.bitmap)
                        assertFalse(image.isRecycled)
                    }
                    assertTrue(reader.failedPages.isEmpty())
                }
            } finally { release.countDown() }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun fitMotionRendersMissingVisiblePixelsBeforeSettlementWithoutPrefetch() {
        val session = Session(pageCount = 5)
        ReaderPersistenceTest().Fixture().use { fixture ->
            openAtFit(fixture, session)
            lateinit var first: Bitmap
            fixture.act { reader ->
                first = requireNotNull(reader.pageImages[0]).bitmap
                reader.updatePagePosition(0, .25f)
                reader.setZoomAnimation(true) // The real page surface also sends this for fit drag/coast.
                reader.requestVisiblePages(2..2) // Keep page 0 current until visible-only page 2 publishes.
            }
            // Do not settle motion to satisfy this wait: that is the old blank-until-coast-ends bug.
            fixture.await { it.pageImages[2] != null && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals(listOf(0, 1, 2), session.pages())
                assertEquals("A visible-only render cannot move the reading page", 0, reader.page)
                assertEquals(0, reader.anchorPage)
                assertEquals(.25f, reader.pageFraction, 0f)
                assertSame(first, reader.bitmap)
                val visible = requireNotNull(reader.pageImages[2]).bitmap
                assertEquals(Color.BLUE, visible.getPixel(0, 0))
                reader.updateCurrentPage(2)
                reader.updatePagePosition(2, .375f)
                assertSame(first, reader.pageImages[0]?.bitmap)
                assertFalse(first.isRecycled)
                repeat(20) { reader.requestVisiblePages(2..2) }
                assertSame(visible, reader.bitmap)
                assertTrue("Fit motion must still defer adjacent page 3", 3 !in reader.pageImages)
                assertEquals(listOf(0, 1, 2), session.pages())
                assertEquals(2, reader.page)
                assertEquals(2, reader.anchorPage)
                assertEquals(.375f, reader.pageFraction, 0f)
                assertEquals(1f, reader.viewport.zoom, 0f)
                assertEquals("b".repeat(64), reader.documentHash)
                assertTrue(reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                assertTrue(reader.failedPages.isEmpty())
                reader.setZoomAnimation(false)
            }
            fixture.await { it.pageImages[3] != null && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals("Settlement resumes optional work once", listOf(0, 1, 2, 3), session.pages())
                reader.setZoomAnimation(true)
                reader.requestVisiblePages(0..0)
                reader.updateCurrentPage(0)
                assertSame("Reverse visit must keep the original cached pixels", first, reader.bitmap)
                assertEquals(listOf(0, 1, 2, 3), session.pages())
                reader.setZoomAnimation(false)
            }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun measuredReverseWindowStartsItsReadingPageBeforeAnotherBlankRow() {
        val session = Session(pageCount = 6)
        ReaderPersistenceTest().Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val firstDispatchAnchor = AtomicInteger(-1)
            try {
                open(fixture, session)
                fixture.act { reader -> reader.goToPage(4); reader.setRenderWidth(720) }
                fixture.await { it.pageImages.keys == setOf(4) && renderJob(it)?.isActive != true }
                val signal = AtomicReference<CancellationSignal>()
                session.afterRaster = { index, _, _, cancellation ->
                    if (index == 2) {
                        signal.set(cancellation)
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                fixture.act { reader ->
                    val previous = renderTask(reader).let { task ->
                        task.javaClass.getDeclaredField("signal").apply { isAccessible = true }.get(task) as CancellationSignal
                    }
                    // Task startup retires the prior signal before entering the new render body.
                    // Observe the committed anchor even if discarded work never reaches IO.
                    previous.setOnCancelListener { firstDispatchAnchor.compareAndSet(-1, reader.page) }
                    try {
                        val displayed = reader.visibleReadingPage
                        reader.setZoomAnimation(true)
                        reader.requestMeasuredPageDemand(1..2, 2, false, reader.documentId - 1)
                        assertEquals(4, reader.page)
                        assertFalse(previous.isCanceled)
                        reader.requestMeasuredPageDemand(1..2, 2, false, reader.documentId)
                        assertEquals(2, firstDispatchAnchor.get())
                        assertEquals(2, reader.page)
                        assertEquals(displayed, reader.visibleReadingPage)
                        assertTrue(reader.pageLoading)
                    } finally { previous.setOnCancelListener(null) }
                }
                assertTrue("The new reading page must enter raster first during stable motion", entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    val active = renderJob(reader)
                    repeat(5) { reader.requestMeasuredPageDemand(1..2, 2, true, reader.documentId) }
                    assertSame(active, renderJob(reader))
                    assertFalse(signal.get().isCanceled)
                    assertEquals(2, reader.visibleReadingPage)
                    assertEquals(listOf(4, 2), session.pages())
                }
                release.countDown()
                fixture.await { it.pageImages.keys.containsAll(setOf(1, 2)) && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals("The other blank row follows without a discarded first raster", listOf(4, 2, 1), session.pages())
                    assertSame(reader.pageImages[2]?.bitmap, reader.bitmap)
                    assertTrue(reader.failedPages.isEmpty())
                    reader.setZoomAnimation(false)
                }
            } finally { release.countDown() }
        }
        assertEquals(1, session.closes.get())
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 30_000)
    fun mountedRouteDispatchesTheMeasuredRangeAndReadingPageTogether() {
        val session = Session(pageCount = 6)
        ReaderPersistenceTest().Fixture().use { fixture ->
            open(fixture, session)
            fixture.act { it.requestVisiblePages(0..5); it.setRenderWidth(720) }
            fixture.await { it.pageImages.size == 6 && renderJob(it)?.isActive != true }
            ReaderFixtureIsolation.admit().use({}) { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                lateinit var layout: LinearLayoutManager
                var mounted: NativeReaderDocumentRoute? = null
                fun awaitView(condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 5_000
                    while (true) {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        assertTrue("The mounted page geometry must settle", SystemClock.elapsedRealtime() < deadline)
                        SystemClock.sleep(16)
                    }
                }
                try {
                    scenario.onActivity { activity ->
                        val reader = fixture.reader
                        route = NativeReaderDocumentRoute(activity, reader, {}, {}, {}).also { mounted = it }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(route.view, FrameLayout.LayoutParams(240, 520))
                        })
                        route.bind(true)
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                    }
                    awaitView { pages.isShown && !pages.isLayoutRequested && pages.pageGeometry(0) != null }
                    scenario.onActivity {
                        layout = pages.layoutManager as LinearLayoutManager
                        layout.scrollToPositionWithOffset(1, 0)
                    }
                    awaitView {
                        !pages.isLayoutRequested && layout.findFirstVisibleItemPosition() == 1 &&
                            layout.findViewByPosition(2) != null
                    }
                    scenario.onActivity {
                        val first = requireNotNull(layout.findViewByPosition(1))
                        val second = requireNotNull(layout.findViewByPosition(2))
                        val probe = pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 3
                        val gap = (second.top - first.bottom).coerceAtLeast(0)
                        assertTrue(probe - pages.paddingTop > gap + 8)
                        pages.scrollBy(0, second.top - probe + 8)
                    }
                    awaitView {
                        !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                            layout.findFirstVisibleItemPosition() == 1 && fixture.reader.visibleReadingPage == 2 &&
                            renderJob(fixture.reader)?.isActive != true
                    }
                    scenario.onActivity {
                        val reader = fixture.reader
                        val measured = layout.findFirstVisibleItemPosition()..layout.findLastVisibleItemPosition()
                        assertEquals(1, measured.first)
                        assertTrue(2 in measured && 5 !in measured)
                        reader.setZoomAnimation(true)
                        reader.updateCurrentPage(5, displayed = false)
                        reader.requestVisiblePages(5..5)
                        assertTrue(renderJob(reader)?.isActive != true)
                        val task = renderTask(reader)
                        val signal = task.javaClass.getDeclaredField("signal").apply { isAccessible = true }.get(task) as CancellationSignal
                        var firstDispatch = -1
                        signal.setOnCancelListener { if (firstDispatch < 0) firstDispatch = reader.page }
                        try {
                            // Evict the fixture's visible bases from the model without rebinding
                            // their already mounted rows. The real RecyclerView scroll reports demand.
                            ReaderModel::class.java.getDeclaredMethod("replacePageImages", Map::class.java)
                                .apply { isAccessible = true }.invoke(reader, reader.pageImages.filterKeys { it !in measured })
                            pages.scrollBy(0, 1)
                            assertEquals("The route must start raster with the measured anchor already installed", 2, firstDispatch)
                            assertEquals(1, layout.findFirstVisibleItemPosition())
                            assertEquals(2, reader.page)
                            assertEquals(2, reader.visibleReadingPage)
                            assertTrue(reader.pageLoading)
                        } finally {
                            signal.setOnCancelListener(null)
                            reader.setZoomAnimation(false)
                        }
                    }
                    fixture.await { it.pageImages[2] != null && renderJob(it)?.isActive != true }
                } finally { scenario.onActivity { mounted?.dispose() } }
            }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun failedFitMotionBaseWaitsForExplicitRetryWithoutRepeatedAllocations() {
        val session = Session(pageCount = 5)
        ReaderPersistenceTest().Fixture().use { fixture ->
            openAtFit(fixture, session)
            session.afterRaster = { index, _, _, _ ->
                if (index == 2) throw java.io.IOException("Controlled fit-motion raster failure")
            }
            fixture.act { reader ->
                reader.setZoomAnimation(true)
                reader.requestVisiblePages(2..2)
                reader.updateCurrentPage(2)
            }
            fixture.await(allowError = true) { 2 in it.failedPages && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals("Controlled fit-motion raster failure", reader.error)
                repeat(20) { reader.requestVisiblePages(2..2) }
                assertEquals(listOf(0, 1, 2), session.pages())
                assertTrue(renderJob(reader)?.isActive != true)
                assertNull(reader.pageImages[2])
                assertFalse(reader.pageLoading)
                assertNotNull(reader.pageImages[0])
                reader.dismissError(expectedMessage = "Controlled fit-motion raster failure")
                assertNull(reader.error)
                assertTrue("Dismissing the error does not itself retry", 2 in reader.failedPages)
                session.afterRaster = { _, _, _, _ -> }
                reader.retryPage(2)
            }
            fixture.await { it.pageImages[2] != null && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals(listOf(0, 1, 2, 2), session.pages())
                assertTrue(reader.failedPages.isEmpty())
                assertFalse(reader.pageLoading)
                assertEquals(Color.BLUE, requireNotNull(reader.bitmap).getPixel(0, 0))
                assertTrue(3 !in reader.pageImages)
                reader.setZoomAnimation(false)
            }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun pinchAfterFitMotionAdmissionDiscardsTheOldTierBeforeSettlement() = checkMotionTierChange(atFit = true)

    @Test fun pinchAfterStablePdfZoomAdmissionDiscardsTheOldTierBeforeSettlement() = checkMotionTierChange(atFit = false)

    private fun checkMotionTierChange(atFit: Boolean) {
        val initialZoom = if (atFit) 1f else 2f
        val nextZoom = initialZoom + 1f
        val initialPages = if (atFit) listOf(0, 1) else listOf(0)
        val session = Session(pageCount = 5)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldTier = AtomicReference<Bitmap>()
        ReaderPersistenceTest().Fixture().use { fixture ->
            try {
                if (atFit) openAtFit(fixture, session) else {
                    open(fixture, session)
                    fixture.act { it.setRenderWidth(720) }
                    fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
                }
                session.afterRaster = { index, width, image, _ ->
                    if (index == 2 && width == (720 * initialZoom).toInt()) {
                        oldTier.set(image)
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                    }
                }
                fixture.act { reader ->
                    reader.setZoomAnimation(true)
                    reader.requestVisiblePages(2..2)
                    reader.updateCurrentPage(2)
                }
                assertTrue("Visible stable-target work must start during motion", entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    reader.updateViewport(reader.viewport.copy(zoom = nextZoom))
                    repeat(5) { reader.requestVisiblePages(2..2) }
                }
                release.countDown()
                fixture.await { renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertTrue("An unpublished obsolete motion tier must be recycled", oldTier.get().isRecycled)
                    assertNull(reader.pageImages[2])
                    assertEquals("No intermediate zoom raster or neighbour", initialPages + 2, session.pages())
                    assertTrue(reader.failedPages.isEmpty())
                    reader.setZoomAnimation(false)
                }
                fixture.await { it.pageImages[2]?.renderWidth == (720 * nextZoom).toInt() && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals(initialPages + listOf(2, 2), session.pages())
                    assertEquals(nextZoom, reader.viewport.zoom, 0f)
                    assertEquals(2, reader.page)
                    assertFalse(reader.pageLoading)
                    assertTrue(reader.failedPages.isEmpty())
                }
            } finally { release.countDown() }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun stablePdfZoomRendersMissingVisiblePixelsBeforeSettlement() = checkStableZoomVisible("application/pdf")

    @Test fun stableWordZoomRendersMissingVisiblePixelsBeforeSettlement() =
        checkStableZoomVisible("application/vnd.openxmlformats-officedocument.wordprocessingml.document")

    @Test fun stablePptxZoomRendersMissingVisiblePixelsBeforeSettlement() =
        checkStableZoomVisible("application/vnd.openxmlformats-officedocument.presentationml.presentation")

    private fun checkStableZoomVisible(mimeType: String) {
        val session = Session(mimeType = mimeType)
        ReaderPersistenceTest().Fixture().use { fixture ->
            open(fixture, session)
            fixture.act { it.setRenderWidth(720) }
            fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
            lateinit var first: Bitmap
            fixture.act { reader ->
                first = requireNotNull(reader.bitmap)
                reader.updatePagePosition(0, .25f)
                reader.setZoomAnimation(true)
                reader.requestVisiblePages(1..1)
            }
            // No motion-end callback may make this pass: the old guard waits for it.
            fixture.await { it.pageImages[1] != null && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                val visible = requireNotNull(reader.pageImages[1]).bitmap
                assertEquals(listOf(0, 1), session.pages())
                assertEquals(Color.BLUE, visible.getPixel(0, 0))
                assertEquals(1440, reader.pageImages[1]?.renderWidth)
                assertEquals(0, reader.page)
                assertEquals(0, reader.anchorPage)
                assertEquals(.25f, reader.pageFraction, 0f)
                assertSame(first, reader.bitmap)
                reader.updateCurrentPage(1)
                repeat(20) { reader.requestVisiblePages(1..1) }
                assertSame(visible, reader.bitmap)
                assertFalse(first.isRecycled)
                assertTrue(2 !in reader.pageImages)
                assertEquals(2f, reader.viewport.zoom, 0f)
                assertEquals("b".repeat(64), reader.documentHash)
                assertTrue(reader.pageImages.values.sumOf { it.bitmap.allocationByteCount.toLong() } <= 48L * 1024 * 1024)
                assertFalse(reader.pageLoading)
                assertTrue(reader.failedPages.isEmpty())
                reader.setZoomAnimation(false)
            }
            fixture.await { renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals(listOf(0, 1), session.pages())
                reader.goToPage(0)
                assertSame(first, reader.bitmap)
            }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun changingPdfZoomKeepsMissingPagesDeferredUntilSettlement() = checkDeferredZoom(rotation = false)

    @Test fun changingRotationKeepsMissingPagesDeferredUntilSettlement() = checkDeferredZoom(rotation = true)

    private fun checkDeferredZoom(rotation: Boolean) {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            open(fixture, session) // Existing helper deliberately uses zoom 2, with no neighbours.
            fixture.act { it.setRenderWidth(720) }
            fixture.await { it.pageImages[0] != null && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                reader.setZoomAnimation(true)
                reader.updateViewport(if (rotation) reader.viewport.copy(rotation = 1) else reader.viewport.copy(zoom = 3f))
                reader.requestVisiblePages(1..1)
                reader.updateCurrentPage(1)
                repeat(20) { reader.requestVisiblePages(1..1) }
                assertEquals(listOf(0), session.pages())
                assertNull(reader.pageImages[1])
                assertTrue(renderJob(reader)?.isActive != true)
                reader.setZoomAnimation(false)
            }
            fixture.await { it.pageImages[1] != null && renderJob(it)?.isActive != true }
            assertEquals(listOf(0, 1), session.pages())
        }
        assertEquals(1, session.closes.get())
    }

    private fun openAtFit(fixture: ReaderPersistenceTest.Fixture, session: Session) {
        open(fixture, session)
        fixture.act { reader ->
            reader.updateViewport(reader.viewport.copy(zoom = 1f))
            reader.setRenderWidth(720)
        }
        fixture.await { it.pageImages.keys.containsAll(listOf(0, 1)) && renderJob(it)?.isActive != true }
        assertEquals(listOf(0, 1), session.pages())
    }

    private fun open(fixture: ReaderPersistenceTest.Fixture, session: Session) {
        fixture.launch(width = 0)
        fixture.act { reader -> reader.openPreparedDocument(null) { _, signal ->
            signal.throwIfCanceled()
            PreparedDocument("b".repeat(64), 0, session.info.title, session.info.mimeType, session, null, null)
        } }
        fixture.await { !it.loading && it.info != null }
        fixture.act { reader ->
            // Isolate raster priority from optional recents-cover work; no session/lease reflection.
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.setBoolean(reader, true)
            reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
            reader.updateViewport(reader.viewport.copy(zoom = 2f)) // Disable adjacent prefetch.
        }
    }

    private fun renderTask(reader: ReaderModel): Any =
        ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(reader)

    private fun renderJob(reader: ReaderModel): Job? {
        val task = renderTask(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
    }

    private class Session(pageCount: Int = 3, mimeType: String = "application/pdf") : DocumentSession {
        override val info = DocumentInfo("priority.pdf", mimeType, "pdf", pageCount, false, "ORIGINAL_LAYOUT")
        val closes = AtomicInteger()
        private val calls = CopyOnWriteArrayList<Int>()
        @Volatile var afterRaster: (Int, Int, Bitmap, CancellationSignal) -> Unit = { _, _, _, _ -> }
        fun pages() = calls.toList()
        override fun pageAspect(index: Int, signal: CancellationSignal) = .5f.also { signal.throwIfCanceled() }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            calls += index
            val image = Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(if (index == 0) Color.RED else Color.BLUE)
                afterRaster(index, width, image, signal)
                return image
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes.incrementAndGet() }
    }
}
