package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Source-prepared tests: synthetic sessions exercise real admission, catalog and state paths. */
@RunWith(AndroidJUnit4::class)
class ReaderOpenAdmissionOrderTest {
    @Test fun cancellationDuringPaginationPreventsCatalogAndStateAdmission() = cancelledPagination("signal")

    @Test fun jobOnlyCancellationDuringPaginationPreventsCatalogAndStateAdmission() = cancelledPagination("job")

    @Test fun supersededPaginationCannotPublishOverTheSuccessor() = cancelledPagination("supersede")

    private fun cancelledPagination(mode: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = Session {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Pagination release timed out" }
            // Deliberately ignore cancellation here: ReaderModel must gate the next step.
        }
        ReaderPersistenceTest().Fixture().use { fixture ->
            val input = input(fixture.context.root)
            val uri = Uri.fromFile(input)
            val hash = hash(input)
            fixture.launch(width = 0)
            lateinit var opening: Job
            var successor: Job? = null
            try {
                fixture.act { reader ->
                    reader.openPreparedDocument(uri) { _, _ -> prepared(input, hash, session) }
                    opening = openingJob(reader)
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.act { reader ->
                    when (mode) {
                        "job" -> opening.cancel()
                        "supersede" -> {
                            reader.rejectOpen("Successor rejected")
                            successor = openingJob(reader)
                        }
                        else -> reader.cancelLoading()
                    }
                }
                release.countDown()
                join(opening)
                successor?.let { join(it) }
                fixture.stateBarrier()
                assertEquals(1, session.closes.get())
                assertEquals(0, session.renders.get())
                assertNull(fixture.store.get(hash))
                LibraryCatalog(fixture.context).use { assertNull(it.location(uri.toString())) }
                fixture.act { reader ->
                    assertNull(reader.info)
                    assertNull(reader.documentHash)
                    assertTrue(reader.pageImages.isEmpty())
                    if (mode == "supersede") assertEquals("Successor rejected", reader.error)
                }
                if (mode == "job") assertFalse("This case must exercise Job cancellation independently", session.signal!!.isCanceled)
            } finally { release.countDown() }
        }
    }

    @Test fun failedPaginationCannotAdmitCatalogOrRecentsAndClosesExactlyOnce() {
        val session = Session { throw IOException("Pagination fixture failed") }
        ReaderPersistenceTest().Fixture().use { fixture ->
            val input = input(fixture.context.root)
            val hash = hash(input)
            fixture.launch(width = 0)
            lateinit var opening: Job
            fixture.act { reader ->
                reader.openPreparedDocument(Uri.fromFile(input)) { _, _ -> prepared(input, hash, session) }
                opening = openingJob(reader)
            }
            join(opening)
            fixture.stateBarrier()
            fixture.act { reader ->
                assertEquals("Pagination fixture failed", reader.error)
                assertFalse(reader.loading)
                assertNull(reader.info)
            }
            assertEquals(1, session.closes.get())
            assertEquals(0, session.renders.get())
            assertNull(fixture.store.get(hash))
            LibraryCatalog(fixture.context).use { assertNull(it.location(Uri.fromFile(input).toString())) }
        }
    }

    @Test fun successfulAdmissionUsesQueuedSettingsAndRestoresPoseBeforeFirstRaster() {
        lateinit var session: Session
        ReaderPersistenceTest().Fixture().use { fixture ->
            val input = input(fixture.context.root)
            val uri = Uri.fromFile(input)
            val hash = hash(input)
            val copySettings = CopySettings(enabled = false, maxCount = 11)
            val appearance = ThemeSettings(ReadingMode.ORIGINAL)
            val pose = ViewportState(2f, .3f, .7f, 0)
            fixture.store.open(hash, DocumentMetadata(input.name, "application/pdf", input.length(), uri.toString(), null),
                DocumentState(page = 2, viewport = pose, appearance = appearance))
            session = Session(beforeRaster = { index, settings ->
                assertEquals("Use the paginated count before clamping the restored page", 2, index)
                assertEquals(appearance, settings)
                LibraryCatalog(fixture.context).use {
                    assertEquals("Catalog admission must precede raster dispatch", hash, it.location(uri.toString())?.hash)
                }
            })
            fixture.launch(width = 0)
            lateinit var opening: Job
            fixture.act { reader ->
                reader.updateCopySettings(copySettings)
                reader.openPreparedDocument(uri) { options, _ ->
                    assertEquals("Preparation must see the latest ordered settings", copySettings, options)
                    prepared(input, hash, session)
                }
                opening = openingJob(reader)
            }
            join(opening)
            fixture.act { reader ->
                assertNull(reader.error)
                assertEquals(3, reader.info!!.pageCount)
                assertEquals(2, reader.page)
                assertEquals(pose, reader.viewport)
                assertEquals(appearance, reader.settings)
                assertTrue(reader.recentDocuments.any { it.hash == hash })
                reader.setRenderWidth(64)
            }
            fixture.await { it.bitmap != null && !it.pageLoading }
            fixture.stateBarrier()
            assertEquals(3, fixture.store.get(hash)!!.fixedPageTotal!!.count)
            assertEquals(1, session.paginations.get())
            assertTrue(session.renders.get() > 0)
        }
        assertEquals(1, session.closes.get())
    }

    private class Session(
        private val beforeRaster: (Int, ThemeSettings) -> Unit = { _, _ -> },
        private val paginate: () -> Unit = {},
    ) : DocumentSession {
        override val info = DocumentInfo("admission.pdf", "application/pdf", "pdf", 1, false, "ORIGINAL_LAYOUT")
        override val rendersPageAppearanceDirectly = true
        val closes = AtomicInteger()
        val renders = AtomicInteger()
        val paginations = AtomicInteger()
        @Volatile var signal: CancellationSignal? = null
        override fun pageCount(signal: CancellationSignal): Int {
            assertNotSame(Looper.getMainLooper(), Looper.myLooper())
            this.signal = signal
            paginations.incrementAndGet()
            paginate()
            return 3
        }
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            assertNotSame(Looper.getMainLooper(), Looper.myLooper())
            if (renders.getAndIncrement() == 0) beforeRaster(index, settings)
            return Bitmap.createBitmap(width, width, Bitmap.Config.ARGB_8888)
        }
        override fun text(signal: CancellationSignal) = ""
        override fun json(signal: CancellationSignal) = "{}"
        override fun close() { closes.incrementAndGet() }
    }

    private fun input(root: File) = File(root, "admission.pdf").apply { writeText("%PDF-1.4\nOwned synthetic admission fixture\n") }
    private fun hash(input: File) = MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString()
    private fun prepared(input: File, hash: String, session: Session) = PreparedDocument(hash, input.length(), input.name,
        session.info.mimeType, session, Uri.fromFile(input), null)
    private fun join(job: Job) = runBlocking { withTimeout(10_000) { job.join() } }
    private fun openingJob(reader: ReaderModel): Job {
        val task = ReaderModel::class.java.getDeclaredField("opening").apply { isAccessible = true }.get(reader)
        return task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as Job
    }
}
