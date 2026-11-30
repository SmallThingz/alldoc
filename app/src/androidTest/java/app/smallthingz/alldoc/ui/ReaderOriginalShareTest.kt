package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentStore
import java.io.Closeable
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReaderOriginalShareTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(message: String, predicate: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000
        while (!predicate()) { assertTrue(message, SystemClock.uptimeMillis() < end); SystemClock.sleep(5) }
    }

    @Test fun cancellationAfterPublicationBeforeMainDeliveryCleansAndReleasesLease() {
        Fixture().use { fixture ->
            fixture.open("First.txt", "First admitted original")
            var launches = 0
            lateinit var share: Job
            main {
                share = fixture.activity.launch { fixture.reader.shareOriginal { launches++ } }
                // IO can publish its result, but cannot resume this main thread until the block returns.
                await("Share was not prepared") { fixture.records().isNotEmpty() }
                share.cancel() // Equivalent lifecycle cancellation during an Activity recreation.
            }
            runBlocking { share.join() }
            assertEquals(0, launches)
            assertTrue(fixture.records().isEmpty())
            assertTrue(fixture.blobs().isEmpty())
            main { assertFalse(fixture.reader.sharing); assertNull(fixture.reader.error) }
        }
    }

    @Test fun replacementBeforeDeliveryNeverLaunchesOldDocumentAndCleansItsCopy() {
        Fixture().use { fixture ->
            fixture.open("First.txt", "First admitted original")
            val replacement = File(fixture.scoped.root, "Second.txt").apply { writeText("Second original") }
            lateinit var share: Job
            var launches = 0
            main {
                share = fixture.activity.launch { fixture.reader.shareOriginal { launches++ } }
                await("Share was not prepared") { fixture.records().isNotEmpty() }
                fixture.reader.open(Uri.fromFile(replacement))
            }
            runBlocking { share.join() }
            fixture.awaitReader { !it.loading && it.currentTitle == replacement.name }
            assertEquals(0, launches)
            assertTrue(fixture.records().isEmpty()); assertTrue(fixture.blobs().isEmpty())
        }
    }

    @Test fun failedLaunchCleansNewRecordButKeepsPreviouslySharedOriginal() {
        Fixture().use { fixture ->
            fixture.open("Original.txt", "Already admitted bytes")
            var sent: Intent? = null
            fixture.share { throw ActivityNotFoundException("fixture no receiver") }
            assertTrue(fixture.records().isEmpty()); assertTrue(fixture.blobs().isEmpty())
            main { assertEquals("Couldn’t share the original file.", fixture.reader.error); fixture.reader.dismissError() }
            fixture.share { sent = it }
            val delivered = requireNotNull(sent)
            val previous = fixture.records().single().readBytes()
            fixture.share { throw ActivityNotFoundException("fixture failed repeat") }
            assertArrayEquals(previous, fixture.records().single().readBytes())
            assertEquals(1, fixture.blobs().size)
            assertEquals(delivered.getParcelableExtra<Uri>(Intent.EXTRA_STREAM), delivered.clipData!!.getItemAt(0).uri)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, delivered.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertEquals(0, delivered.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    @Test fun cleanupFilesystemFailureIsReportedWithoutEscapingTheActivityCoroutine() {
        Fixture().use { fixture ->
            fixture.open("Cleanup.txt", "Private cleanup failure original")
            fixture.share {
                val record = fixture.records().single()
                assertTrue(record.delete()); assertTrue(record.mkdir())
                File(record, "owned-obstruction").writeText("Prevent deleting only this fixture record")
                throw ActivityNotFoundException("fixture no receiver")
            }
            main {
                assertFalse(fixture.reader.sharing)
                assertEquals("Couldn’t clean up the unused share.", fixture.reader.error)
            }
        }
    }

    @Test fun unknownFrameworkOutcomeRetainsClaimedBytesWithoutReportingSuccess() {
        Fixture().use { fixture ->
            fixture.open("Original.txt", "Uncertain dispatch original")
            fixture.share { throw IllegalStateException("fixture ambiguous framework failure") }
            assertEquals(1, fixture.records().size); assertEquals(1, fixture.blobs().size)
            main { assertEquals("Couldn’t share the original file.", fixture.reader.error); assertFalse(fixture.reader.sharing) }
        }
    }

    @Test fun backCancelsWaitingCopyAndStaleCancelCannotRevokeTheNextHandoff() {
        Fixture().use { fixture ->
            fixture.open("Waiting.txt", "original-".repeat(32_768))
            fixture.holdCopy().use { held ->
                lateinit var first: Job
                lateinit var staleCancel: () -> Unit
                var launches = 0
                main {
                    first = fixture.activity.launch { fixture.reader.shareOriginal { launches++ } }
                    staleCancel = fixture.reader.cancelShareAction()
                    assertTrue(fixture.reader.sharing); assertFalse(fixture.reader.canExport)
                }
                held.awaitWaiter()
                main { fixture.reader.showReader(false) }
                runBlocking { kotlinx.coroutines.withTimeout(15_000) { first.join() } }
                assertEquals(0, launches)
                assertEquals(1L, held.release.count) // Cancellation completed while the producer remains held.
                main { assertFalse(fixture.reader.sharing); assertNull(fixture.reader.error); fixture.reader.showReader(true) }
                lateinit var next: Job
                main {
                    next = fixture.activity.launch {
                        fixture.reader.shareOriginal {
                            launches++
                            // The chooser can background the sender immediately after successful dispatch.
                            fixture.reader.setAppVisible(false)
                        }
                    }
                }
                held.awaitWaiter()
                main { staleCancel() }
                held.complete()
                runBlocking { kotlinx.coroutines.withTimeout(15_000) { next.join() } }
                assertEquals(1, launches)
                assertEquals(1, fixture.records().size); assertEquals(1, fixture.blobs().size)
                main { assertFalse(fixture.reader.sharing); assertNull(fixture.reader.error) }
            }
        }
    }

    @Test fun currentCancelLifecycleAndRetirementStopWaitingForTheCopy() {
        for (route in listOf("lifecycle", "replacement", "cancel", "background")) Fixture().use { fixture ->
            fixture.open("Waiting.txt", "original-".repeat(32_768))
            fixture.holdCopy().use { held ->
                lateinit var sharing: Job
                lateinit var cancel: () -> Unit
                var launches = 0
                val replacement = File(fixture.scoped.root, "Replacement.txt").apply { writeText("Replacement") }
                main {
                    sharing = fixture.activity.launch { fixture.reader.shareOriginal { launches++ } }
                    cancel = fixture.reader.cancelShareAction()
                }
                held.awaitWaiter()
                main {
                    when (route) {
                        "replacement" -> fixture.reader.open(Uri.fromFile(replacement))
                        "cancel" -> cancel()
                        "background" -> fixture.reader.setAppVisible(false)
                        else -> sharing.cancel()
                    }
                }
                runBlocking { kotlinx.coroutines.withTimeout(15_000) { sharing.join() } }
                assertEquals(1L, held.release.count)
                assertEquals(0, launches)
                main { assertFalse(fixture.reader.sharing); assertNull(fixture.reader.error) }
                if (route == "replacement") fixture.awaitReader { !it.loading && it.currentTitle == replacement.name }
            }
            assertTrue(fixture.records().isEmpty()); assertTrue(fixture.blobs().isEmpty())
        }
    }

    @Test fun canceledJobStillReportsAnActualCleanupFailureAndClearsItsRequest() {
        Fixture().use { fixture ->
            fixture.open("Canceled-cleanup.txt", "Original bytes remain readable")
            lateinit var sharing: Job
            var launches = 0
            val active = app.smallthingz.alldoc.sources.OriginalShares::class.java
                .getDeclaredField("active").apply { isAccessible = true }
            main {
                sharing = fixture.activity.launch { fixture.reader.shareOriginal { launches++ } }
                // Hold Main until prepare owns a ticket, not merely an unfinished metadata write.
                await("Share ticket was not published") {
                    val record = fixture.records().singleOrNull()
                    record != null && synchronized(app.smallthingz.alldoc.sources.OriginalShares) {
                        (active.get(null) as Map<*, *>).containsKey(record)
                    }
                }
                val record = fixture.records().single()
                assertTrue(record.delete()); assertTrue(record.mkdir())
                File(record, "owned-obstruction").writeText("Only this fixture's cleanup must fail")
                sharing.cancel()
            }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { sharing.join() } }
            assertTrue(sharing.isCancelled)
            assertEquals(0, launches)
            main {
                assertEquals("Couldn’t clean up the unused share.", fixture.reader.error)
                assertFalse(fixture.reader.sharing)
                assertTrue(fixture.reader.canShare)
                assertEquals("Canceled-cleanup.txt", fixture.reader.currentTitle)
            }
        }
    }

    private class HeldCopy(private val context: android.content.Context,
        source: app.smallthingz.alldoc.sources.OriginalSnapshot) : Closeable {
        val release = java.util.concurrent.CountDownLatch(1)
        private val payload = File(context.filesDir, "original-shares/blobs/${source.hash}")
        private val entered = java.util.concurrent.CountDownLatch(1)
        private val signal = android.os.CancellationSignal()
        private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        private var ticket: app.smallthingz.alldoc.sources.OriginalShares.Ticket? = null
        private val future = executor.submit<app.smallthingz.alldoc.sources.OriginalShares.Ticket> {
            var held = false
            app.smallthingz.alldoc.sources.OriginalShares.prepare(context, source, signal) {
                val staging = File(context.filesDir, "original-shares/pending")
                if (!held && staging.listFiles().orEmpty().any { it.length() > 0 }) {
                    held = true; entered.countDown(); check(release.await(15, TimeUnit.SECONDS))
                }
            }
        }
        init {
            try { check(entered.await(15, TimeUnit.SECONDS)) { "Copy did not reach its first written chunk" } }
            catch (failure: Throwable) {
                signal.cancel(); release.countDown(); executor.shutdown()
                try { check(executor.awaitTermination(15, TimeUnit.SECONDS)) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun awaitWaiter() {
            val field = app.smallthingz.alldoc.sources.OriginalShares::class.java.getDeclaredField("copies").apply { isAccessible = true }
            val end = SystemClock.uptimeMillis() + 15_000
            while (true) {
                val users = synchronized(app.smallthingz.alldoc.sources.OriginalShares) {
                    val slot = (field.get(null) as Map<*, *>)[payload]
                    slot?.javaClass?.getDeclaredField("users")?.apply { isAccessible = true }?.getInt(slot) ?: 0
                }
                if (users >= 2) return
                check(SystemClock.uptimeMillis() < end) { "Model never reserved the held copy" }
                SystemClock.sleep(5)
            }
        }
        fun complete() { release.countDown(); ticket = future.get(15, TimeUnit.SECONDS) }
        override fun close() {
            signal.cancel(); release.countDown()
            try {
                if (ticket == null) try { ticket = future.get(15, TimeUnit.SECONDS) }
                catch (failure: java.util.concurrent.ExecutionException) {
                    if (failure.cause !is android.os.OperationCanceledException) throw failure
                }
                ticket?.let { app.smallthingz.alldoc.sources.OriginalShares.finish(it, false) }
            } finally { executor.shutdown(); check(executor.awaitTermination(15, TimeUnit.SECONDS)) }
        }
    }

    private inner class Fixture : Closeable {
        val scoped = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        private val application = object : Application() { init { attachBaseContext(scoped) } }
        private val store = DocumentStore(scoped)
        private val sources = DocumentSources(scoped)
        private val owners = ViewModelStore()
        val activity = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var reader: ReaderModel
        init {
            store.saveCopySettings(CopySettings(enabled = false))
            main {
                reader = ReaderModel(application, store, sources)
                owners.put("share-fixture", reader)
            }
        }
        fun holdCopy(): HeldCopy {
            var source: app.smallthingz.alldoc.sources.OriginalSnapshot? = null
            main {
                // Use the reader's actual admitted snapshot, not its original source URI.
                val owner = ReaderModel::class.java.getDeclaredField("current").apply { isAccessible = true }.get(reader)
                source = owner.javaClass.getDeclaredField("original").apply { isAccessible = true }.get(owner)
                    as app.smallthingz.alldoc.sources.OriginalSnapshot
            }
            return HeldCopy(scoped, requireNotNull(source))
        }
        fun records() = File(scoped.filesDir, "original-shares").walkTopDown().filter { it.isFile && it.extension == "json" }.toList()
        fun blobs() = File(scoped.filesDir, "original-shares").walkTopDown().filter { it.isFile && it.parentFile?.name == "blobs" }.toList()
        fun open(name: String, body: String) {
            val file = File(scoped.root, name).apply { writeText(body) }
            main { reader.open(Uri.fromFile(file)) }
            awaitReader { !it.loading && it.info != null && it.currentTitle == name && it.canShare }
        }
        fun awaitReader(predicate: (ReaderModel) -> Boolean) = await("Reader did not settle") {
            var ready = false; main { ready = predicate(reader) }; ready
        }
        fun share(launch: (Intent) -> Unit) {
            lateinit var job: Job
            main { job = activity.launch { reader.shareOriginal(launch = launch) } }
            runBlocking { job.join() }
        }
        override fun close() {
            activity.cancel()
            var modelJob: Job? = null
            main { modelJob = reader.viewModelScope.coroutineContext[Job]; owners.clear() }
            runBlocking { activity.coroutineContext[Job]?.join(); modelJob?.join() }
            fun barrier(owner: Class<*>, name: String) {
                val worker = owner.getDeclaredField(name).apply { isAccessible = true }.get(null) as ExecutorService
                worker.submit {}.get(15, TimeUnit.SECONDS)
            }
            barrier(ReaderModel::class.java, "StateWorker")
            barrier(ReaderModel::class.java, "CloseWorker")
            barrier(DocumentPreviews::class.java, "worker")
            barrier(LibraryPreviews::class.java, "worker")
            store.close(); sources.close(); scoped.clear()
        }
    }
}
