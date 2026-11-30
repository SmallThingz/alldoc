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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Exercise production admission/backoff with a scaled fixture budget, not large allocations. */
@RunWith(AndroidJUnit4::class)
class ReaderPageAdmissionTest {
    @Test fun rejectedVisibleFirstRasterSettlesToRetryAndRecoversAfterCapacityIsFreed() {
        val session = Session()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.act { reader -> reader.openPreparedDocument(null) { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument("d".repeat(64), 0, session.info.title, session.info.mimeType, session, null, null)
            } }
            fixture.await { !it.loading && it.info != null }
            fixture.act { reader ->
                // Scale the same 48 MiB / 24 MiB relationship to 128 KiB / 64 KiB.
                // This scoped model alone is affected; production limits are unchanged.
                val budget = ReaderModel::class.java.getDeclaredField("pageCacheBudget").apply { isAccessible = true }
                budget.setLong(reader, BUDGET)
                assertEquals("The fixture budget seam must be writable", BUDGET, budget.getLong(reader))
                ReaderModel::class.java.getDeclaredField("previewSaved").apply { isAccessible = true }.setBoolean(reader, true)
                reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                reader.updateViewport(reader.viewport.copy(zoom = 2f)) // No adjacent prefetch.
                reader.setRenderWidth(720)
            }
            fixture.await { it.pageImages.containsKey(0) && renderJob(it)?.isActive != true }
            val original = session.calls.single().image
            fixture.act { reader ->
                assertEquals("Fail the fixture if an optimized build ignores the budget seam", 256, original.width)
                assertEquals(128, original.height)
                assertEquals(BUDGET, original.allocationByteCount.toLong())
                assertSame(original, reader.bitmap)
                reader.requestVisiblePages(0..1)
            }

            // Both old and proposed code finish this three-call sequence. The regression
            // oracle below is the explicit failure-state assertion, not an await timeout.
            fixture.await { reader ->
                session.calls.size >= 3 && reader.pageImages[0]?.bitmap !== original &&
                    reader.pageImages.containsKey(0) && renderJob(reader)?.isActive != true
            }
            fixture.act { reader ->
                assertEquals("First pixels retain priority over shrinking the cached page", listOf(0, 1, 0), session.calls.map { it.page })
                assertEquals(listOf(256, 181, 181), session.calls.map { it.width })
                val rejected = session.calls[1].image
                val rejectedBytes = session.calls[1].bytes // Bitmap getters need not remain legal after recycle.
                val smaller = session.calls[2].image
                assertTrue("The first candidate cannot fit beside the old full-budget base",
                    original.allocationByteCount.toLong() + rejectedBytes > BUDGET)
                assertTrue("The subsequent base reduction frees enough space for a retry",
                    smaller.allocationByteCount.toLong() + rejectedBytes <= BUDGET)
                assertTrue("Unpublished rejected pixels must be recycled", rejected.isRecycled)
                assertFalse("Published pixels may still be borrowed by a view", original.isRecycled)
                assertSame(smaller, reader.bitmap)
                assertNull(reader.pageImages[1])
                assertTrue(1 in attempts(reader))
                assertFalse(reader.pageLoading) // Current page 0 has pixels; this is not viewport readiness.
                assertNull(reader.error)
                assertTrue("Rejected visible page must expose Retry rather than permanent Loading page", 1 in reader.failedPages)
                assertEquals(setOf(1), reader.failedPages)
                val settled = renderJob(reader)
                repeat(30) { reader.requestVisiblePages(0..1) }
                assertSame("Unchanged demand must retain admission backoff", settled, renderJob(reader))
                assertTrue(renderJob(reader)?.isActive != true)
                reader.retryPage(1, reader.documentId - 1)
                assertTrue("A stale Retry must not clear the current failure", 1 in reader.failedPages)
                assertSame(settled, renderJob(reader))
            }
            fixture.await { renderJob(it)?.isActive != true }
            fixture.act { reader ->
                assertEquals(listOf(0, 1, 0), session.calls.map { it.page })
                assertNull(reader.pageImages[1])
                assertTrue(1 in reader.failedPages)
                reader.retryPage(1)
            }
            fixture.await { reader ->
                reader.pageImages.keys.containsAll(listOf(0, 1)) && renderJob(reader)?.isActive != true
            }
            fixture.act { reader ->
                assertEquals(listOf(0, 1, 0, 1), session.calls.map { it.page })
                assertTrue(reader.failedPages.isEmpty())
                assertSame(session.calls[2].image, requireNotNull(reader.pageImages[0]).bitmap)
                assertSame(session.calls[3].image, requireNotNull(reader.pageImages[1]).bitmap)
                assertFalse(requireNotNull(reader.pageImages[1]).bitmap.isRecycled)
                assertTrue(reader.pageImages.values.sumOf { it.retainedBytes } <= BUDGET)
                val settled = renderJob(reader)
                repeat(30) { reader.requestVisiblePages(0..1) }
                assertSame("Published retry pixels must satisfy stable demand", settled, renderJob(reader))
                assertTrue(renderJob(reader)?.isActive != true)
            }
            fixture.await { renderJob(it)?.isActive != true }
            fixture.act { assertEquals("No automatic render loop after recovery", 4, session.calls.size) }
        }
        assertEquals("Rejected work and explicit retry must release their leases", 1, session.closes.get())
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
    private class Session : DocumentSession {
        override val info = DocumentInfo("admission.pdf", "application/pdf", "pdf", 2, false, "ORIGINAL_LAYOUT")
        override val rendersPageAppearanceDirectly = true
        val calls = CopyOnWriteArrayList<Call>()
        val closes = AtomicInteger()
        override fun pageAspect(index: Int, signal: CancellationSignal) = .5f.also { signal.throwIfCanceled() }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            val image = Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888)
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
        private fun attempts(reader: ReaderModel): Set<*> =
            ReaderModel::class.java.getDeclaredField("attemptedPages").apply { isAccessible = true }.get(reader) as Set<*>
    }
}
