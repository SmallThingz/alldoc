package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import androidx.lifecycle.viewModelScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Exercise production admission/backoff with a scaled fixture budget, not large allocations. */
@RunWith(AndroidJUnit4::class)
class ReaderPageAdmissionTest {
    @Test fun rejectedVisibleFirstRasterSettlesToRetryAndRecoversAfterCapacityIsFreed() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = Session().apply {
            beforeRender = { page, attempt, signal ->
                if (page == 0 && attempt == 2) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "Downsize gate was not released" }
                    signal.throwIfCanceled()
                }
            }
        }
        ReaderPersistenceTest().Fixture().use { fixture ->
            try {
                openControlled(fixture, session)
                val original = session.calls.single().image
                fixture.act { reader ->
                    assertEquals(256, original.width)
                    assertEquals(128, original.height)
                    assertEquals(BUDGET, original.allocationByteCount.toLong())
                    reader.requestVisiblePages(0..1)
                }
                assertTrue("The current-base reduction must be held before publication", entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    val rejected = session.calls.single { it.page == 1 }
                    assertTrue(original.allocationByteCount.toLong() + rejected.bytes > BUDGET)
                    assertTrue(rejected.image.isRecycled)
                    assertSame(original, reader.bitmap)
                    assertFalse(original.isRecycled)
                    assertEquals(setOf(1), reader.failedPages)
                    assertNull(reader.pageImages[1])
                    val active = renderJob(reader)
                    repeat(30) { reader.requestVisiblePages(0..1) }
                    reader.retryPage(1, reader.documentId - 1)
                    assertSame("Equal demand and stale Retry must not cancel the downsize", active, renderJob(reader))
                    assertEquals(listOf(0, 1, 0), session.requests.toList())
                    assertEquals(setOf(1), reader.failedPages)
                    assertTrue(recoverySpent(reader).isEmpty())
                }
                release.countDown()
                // Old code also settles: assert the fourth render directly, rather than timing out on missing pixels.
                fixture.await { session.requests.size >= 3 && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals(listOf(0, 1, 0, 1), session.requests.toList())
                    assertEquals(listOf(256, 181, 181, 181), session.calls.map { it.width })
                    val smaller = session.calls[2].image
                    assertTrue(smaller.allocationByteCount.toLong() + session.calls[1].bytes <= BUDGET)
                    assertSame(smaller, reader.bitmap)
                    assertSame(session.calls[3].image, reader.pageImages.getValue(1).bitmap)
                    assertFalse(original.isRecycled)
                    assertFalse(smaller.isRecycled)
                    assertFalse(reader.pageImages.getValue(1).bitmap.isRecycled)
                    assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= BUDGET)
                    assertTrue(reader.failedPages.isEmpty())
                    assertEquals(setOf(1), recoverySpent(reader))
                    assertFalse(reader.pageLoading)
                    assertNull(reader.error)
                    val settled = renderJob(reader)
                    repeat(30) { reader.requestVisiblePages(0..1) }
                    assertSame(settled, renderJob(reader))
                    assertEquals(4, session.requests.size)
                }
            } finally { release.countDown() }
        }
        assertEquals("The existing worker and automatic retry release the session", 1, session.closes.get())
    }

    @Test fun capacityRecoveryRequiresTheMeasuredSufficientThreshold() = checkCapacityThreshold(rejectAgain = false)

    @Test fun aSecondCapacityRejectionCannotRearmAcrossThresholdOscillation() = checkCapacityThreshold(rejectAgain = true)

    private fun checkCapacityThreshold(rejectAgain: Boolean) {
        val session = Session().apply {
            // Keep the original current base after the first capacity rejection. The test can
            // then publish exact charges through the same scoped cache seam used by allocation tests.
            beforeRender = { page, attempt, _ ->
                if (page == 0 && attempt == 2) throw IOException("Keep the current base for the threshold fixture")
            }
            dimensions = { page, width, attempt ->
                if (rejectAgain && page == 1 && attempt == 2) 128 to 128 else width to width / 2
            }
        }
        ReaderPersistenceTest().Fixture().use { fixture ->
            openControlled(fixture, session)
            fixture.act { it.requestVisiblePages(0..1) }
            fixture.await { session.requests.size == 3 && renderJob(it)?.isActive != true }
            lateinit var original: ReaderPageImage
            lateinit var above: ReaderPageImage
            lateinit var exact: ReaderPageImage
            lateinit var below: ReaderPageImage
            fixture.act { reader ->
                assertEquals(setOf(0, 1), reader.failedPages)
                assertEquals(setOf(1), pendingCapacity(reader))
                original = reader.pageImages.getValue(0)
                val rejectedBytes = session.calls.single { it.page == 1 }.bytes
                val threshold = BUDGET - rejectedBytes
                above = imageWithCharge(original, threshold + 4)
                exact = imageWithCharge(original, threshold)
                below = imageWithCharge(original, threshold - 1024)
                assertTrue(above.retainedBytes + rejectedBytes > BUDGET)
                assertEquals(BUDGET, exact.retainedBytes + rejectedBytes)
                replaceImages(reader, LinkedHashMap(reader.pageImages))
                reader.requestVisiblePages(0..1)
                assertEquals(3, session.requests.size)
                replaceImages(reader, mapOf(0 to above))
                repeat(30) { reader.requestVisiblePages(0..1) }
                assertEquals("A smaller cache is not sufficient until the measured threshold", 3, session.requests.size)
                assertTrue(recoverySpent(reader).isEmpty())
                replaceImages(reader, mapOf(0 to exact))
                reader.requestVisiblePages(0..1)
            }
            fixture.await { renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals("The sufficient transition owns exactly one extra request", 4, session.requests.size)
                assertEquals(setOf(1), recoverySpent(reader))
                assertTrue(pendingCapacity(reader).isEmpty())
                assertFalse(original.bitmap.isRecycled)
                assertFalse(exact.bitmap.isRecycled)
                if (rejectAgain) {
                    val rejected = session.calls.last()
                    assertEquals(1, rejected.page)
                    assertTrue(exact.retainedBytes + rejected.bytes > BUDGET)
                    assertTrue(rejected.image.isRecycled)
                    assertNull(reader.pageImages[1])
                    assertEquals(setOf(0, 1), reader.failedPages)
                    val settled = renderJob(reader)
                    repeat(30) {
                        replaceImages(reader, mapOf(0 to above)); reader.requestVisiblePages(0..1)
                        replaceImages(reader, mapOf(0 to below)); reader.requestVisiblePages(0..1)
                    }
                    assertSame(settled, renderJob(reader))
                    assertEquals("Repeated sufficient/insufficient transitions cannot refill the allowance", 4, session.requests.size)
                    reader.retryPage(1, reader.documentId - 1)
                    assertEquals(4, session.requests.size)
                    assertTrue(1 in reader.failedPages)
                    reader.retryPage(1)
                } else {
                    assertTrue(1 in reader.pageImages)
                    assertEquals(setOf(0), reader.failedPages) // A real current-page render error is not cleared.
                    repeat(30) { reader.requestVisiblePages(0..1) }
                    assertEquals(4, session.requests.size)
                }
            }
            fixture.await { 1 in it.pageImages && renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals(if (rejectAgain) 5 else 4, session.requests.size)
                assertEquals(setOf(0), reader.failedPages)
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= BUDGET)
            }
        }
        assertEquals(1, session.closes.get())
    }

    @Test fun capacityChangesNeverRetryRendererErrorsOrOom() {
        for (automatic in listOf(false, true)) for (oom in listOf(false, true)) {
            val session = Session().apply {
                beforeRender = { page, attempt, _ ->
                    if (page == 1 && attempt == if (automatic) 2 else 1) {
                        if (oom) throw OutOfMemoryError("Controlled page failure")
                        throw IOException("Controlled page failure")
                    }
                }
            }
            ReaderPersistenceTest().Fixture().use { fixture ->
                openControlled(fixture, session)
                fixture.act { it.requestVisiblePages(0..1) }
                val failedAttempt = if (automatic) 2 else 1
                fixture.await { session.requests.count { page -> page == 1 } == failedAttempt && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertTrue(1 in reader.failedPages)
                    assertNull(reader.pageImages[1])
                    assertTrue(pendingCapacity(reader).isEmpty())
                    assertEquals(if (automatic) setOf(1) else emptySet<Int>(), recoverySpent(reader))
                    val original = reader.pageImages.getValue(0)
                    val small = imageWithCharge(original, BUDGET / 4)
                    repeat(30) {
                        replaceImages(reader, mapOf(0 to original)); reader.requestVisiblePages(0..1)
                        replaceImages(reader, mapOf(0 to small)); reader.requestVisiblePages(0..1)
                    }
                }
                fixture.await { renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals("Capacity never clears actual renderer failure: auto=$automatic oom=$oom",
                        failedAttempt, session.requests.count { it == 1 })
                    assertTrue(1 in reader.failedPages)
                    reader.retryPage(1)
                }
                fixture.await { 1 in it.pageImages && renderJob(it)?.isActive != true }
                fixture.act { reader ->
                    assertEquals(failedAttempt + 1, session.requests.count { it == 1 })
                    assertFalse(1 in reader.failedPages)
                    assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= BUDGET)
                }
            }
            assertEquals(1, session.closes.get())
        }
    }

    @Test fun cancelledAutomaticRecoveryCannotPublishOrLeakAcrossDocumentOwnership() {
        for (replaceDocument in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val old = Session().apply {
                beforeRender = { page, attempt, signal ->
                    if (page == 1 && attempt == 2) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS)) { "Recovery gate was not released" }
                        signal.throwIfCanceled()
                    }
                }
            }
            val next = Session()
            ReaderPersistenceTest().Fixture().use { fixture ->
                try {
                    openControlled(fixture, old)
                    fixture.act { it.requestVisiblePages(0..1) }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    lateinit var job: Job
                    fixture.act { reader ->
                        assertEquals(setOf(1), recoverySpent(reader))
                        job = requireNotNull(renderJob(reader))
                        reader.setAppVisible(false)
                        if (replaceDocument) reader.openPreparedDocument(null) { _, signal ->
                            signal.throwIfCanceled()
                            PreparedDocument("e".repeat(64), 0, next.info.title, next.info.mimeType, next, null, null)
                        }
                    }
                    release.countDown()
                    fixture.await { job.isCompleted && (!replaceDocument || !it.loading && it.info != null) }
                    fixture.act { reader ->
                        assertEquals(listOf(0, 1, 0, 1), old.requests.toList())
                        assertEquals("Cancelled recovery never returns publishable pixels", 3, old.calls.size)
                        assertNull(reader.pageImages[1])
                        assertTrue(old.calls[1].image.isRecycled)
                        assertFalse(old.calls[2].image.isRecycled)
                        if (replaceDocument) {
                            assertTrue(pendingCapacity(reader).isEmpty())
                            assertTrue(recoverySpent(reader).isEmpty())
                            assertTrue(next.requests.isEmpty())
                            assertTrue(reader.pageImages.isEmpty())
                        } else {
                            assertEquals(setOf(1), recoverySpent(reader))
                            val generation = renderGeneration(reader)
                            reader.setRenderWidth(721)
                            assertTrue(renderGeneration(reader) > generation)
                            assertTrue(pendingCapacity(reader).isEmpty())
                            assertTrue(recoverySpent(reader).isEmpty())
                            assertEquals(4, old.requests.size)
                        }
                    }
                } finally { release.countDown() }
            }
            assertEquals("The cancelled worker must release the old owner exactly once", 1, old.closes.get())
            assertEquals(if (replaceDocument) 1 else 0, next.closes.get())
        }
    }

    @Test fun cancelledScopeStillEntersRasterCleanupAndReleasesBorrowedSession() {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { reader -> reader.openPreparedDocument(null) { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument("f".repeat(64), 0, session.info.title, session.info.mimeType, session, null, null)
            } }
            fixture.await { !it.loading && it.info != null }
            fixture.act { reader ->
                requireNotNull(reader.viewModelScope.coroutineContext[Job]).cancel()
                reader.setRenderWidth(720)
                assertNotNull("A cancelled scope still enters the undispatched task", renderJob(reader))
                assertTrue(requireNotNull(renderJob(reader)).isCancelled)
            }
            fixture.await { renderJob(it)?.isCompleted == true }
            fixture.act { reader ->
                assertTrue("Cancelled scope must not execute the raster backend", session.calls.isEmpty())
                assertTrue(reader.pageImages.isEmpty())
                assertEquals("The live model still owns the session before teardown", 0, session.closes.get())
            }
        }
        // A cancelled-before-body LAZY implementation leaks the borrow made by startPageRender.
        assertEquals("Task finally must return the borrow before model retirement", 1, session.closes.get())
    }

    private data class Call(val page: Int, val width: Int, val image: Bitmap, val bytes: Long)
    private fun openControlled(fixture: ReaderPersistenceTest.Fixture, session: Session) {
        fixture.launch(width = 0)
        fixture.act { reader -> reader.openPreparedDocument(null) { _, signal ->
            signal.throwIfCanceled()
            PreparedDocument("d".repeat(64), 0, session.info.title, session.info.mimeType, session, null, null)
        } }
        fixture.await { !it.loading && it.info != null }
        fixture.act { reader ->
            val budget = ReaderModel::class.java.getDeclaredField("pageCacheBudget").apply { isAccessible = true }
            budget.setLong(reader, BUDGET)
            assertEquals("The fixture budget seam must be writable", BUDGET, budget.getLong(reader))
            ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.setBoolean(reader, true)
            reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
            reader.updateViewport(reader.viewport.copy(zoom = 2f))
            reader.setRenderWidth(720)
        }
        fixture.await { 0 in it.pageImages && renderJob(it)?.isActive != true }
    }

    private fun imageWithCharge(base: ReaderPageImage, bytes: Long): ReaderPageImage {
        require(bytes > 0 && bytes % 4 == 0L && bytes / 4 <= Int.MAX_VALUE)
        val bitmap = Bitmap.createBitmap(1, (bytes / 4).toInt(), Bitmap.Config.ARGB_8888)
        assertEquals("The controlled threshold must use exact real allocation bytes", bytes, bitmap.allocationByteCount.toLong())
        return base.copy(bitmap = bitmap).also { assertEquals(bytes, it.retainedBytes) }
    }

    private class Session : DocumentSession {
        override val info = DocumentInfo("admission.pdf", "application/pdf", "pdf", 2, false, "ORIGINAL_LAYOUT")
        override val rendersPageAppearanceDirectly = true
        val calls = CopyOnWriteArrayList<Call>()
        val requests = CopyOnWriteArrayList<Int>()
        var beforeRender: (Int, Int, CancellationSignal) -> Unit = { _, _, _ -> }
        var dimensions: (Int, Int, Int) -> Pair<Int, Int> = { _, width, _ -> width to width / 2 }
        val closes = AtomicInteger()
        override fun pageAspect(index: Int, signal: CancellationSignal) = .5f.also { signal.throwIfCanceled() }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            val attempt = requests.count { it == index } + 1
            requests += index
            beforeRender(index, attempt, signal)
            signal.throwIfCanceled()
            val (actualWidth, actualHeight) = dimensions(index, width, attempt)
            val image = Bitmap.createBitmap(actualWidth, actualHeight, Bitmap.Config.ARGB_8888)
            calls += Call(index, width, image, image.allocationByteCount.toLong())
            return image
        }
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes.incrementAndGet() }
    }

    companion object {
        private const val BUDGET = 128L * 1024
        private fun renderJob(reader: ReaderModel): Job? {
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(reader)
            return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job?
        }
        private fun replaceImages(reader: ReaderModel, images: Map<Int, ReaderPageImage>) {
            ReaderModel::class.java.getDeclaredMethod("replacePageImages", Map::class.java)
                .apply { isAccessible = true }.invoke(reader, images)
        }
        private fun pendingCapacity(reader: ReaderModel): Set<*> =
            (ReaderModel::class.java.getDeclaredField("capacityRejectedBases").apply { isAccessible = true }.get(reader) as Map<*, *>).keys
        private fun recoverySpent(reader: ReaderModel): Set<*> =
            ReaderModel::class.java.getDeclaredField("capacityRecoverySpent").apply { isAccessible = true }.get(reader) as Set<*>
        private fun renderGeneration(reader: ReaderModel): Long =
            ReaderModel::class.java.getDeclaredField("renderGeneration").apply { isAccessible = true }.getLong(reader)
    }
}
