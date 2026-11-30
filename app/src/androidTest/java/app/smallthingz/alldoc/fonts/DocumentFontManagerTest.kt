package app.smallthingz.alldoc.fonts

import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentFontManagerTest {
    private data class Generation(val value: String, val document: String?)
    private class Fixture(immediate: Boolean = true) : Closeable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.targetContext
        private val directory = File(context.cacheDir, "owned-font-manager-${UUID.randomUUID()}").apply { check(mkdirs()) }
        private val supervisor = SupervisorJob()
        private val scope = CoroutineScope((if (immediate) Dispatchers.Main.immediate else Dispatchers.Main) + supervisor)
        val regularBytes = "owned regular font bytes; inspector injected".toByteArray()
        val boldBytes = "owned bold font bytes; inspector injected".toByteArray()
        val regular = asset("owned-regular", regularBytes, 400, "Regular")
        val bold = asset("owned-bold", boldBytes, 700, "Bold")
        val catalog = DocumentFontCatalog(listOf(regular, bold)) { error("The controlled transfer must never load a network catalog notice") }
        val store = DocumentFontStore(directory, DocumentFontInspector { file, check ->
            check()
            val bytes = file.readBytes()
            val face = when {
                bytes.contentEquals(regularBytes) -> regular.face
                bytes.contentEquals(boldBytes) -> bold.face
                else -> throw IOException("Not an owned manager fixture")
            }
            InspectedDocumentFont(DocumentFontFormat.TTF, listOf(face))
        }, java.util.concurrent.Executor { it.run() })
        val states = LinkedBlockingQueue<DocumentFontSettingsState>()
        val generations = LinkedBlockingQueue<Generation>()
        lateinit var manager: DocumentFontManager
            private set
        var acceptGeneration: (String) -> Unit = {}
        fun create(download: (String, CancellationSignal, (Long, Long) -> Unit) -> DocumentFontInventory) = main {
            manager = DocumentFontManager(context, scope, store, catalog,
                onChange = { states.add(manager.state) },
                onGenerationChanged = { generation ->
                    generations.add(Generation(generation, manager.state.currentDocument?.snapshotId))
                    acceptGeneration(generation)
                }, download = download)
        }
        fun <T> main(block: () -> T): T {
            var result: Result<T>? = null
            instrumentation.runOnMainSync { result = runCatching(block) }
            return requireNotNull(result).getOrThrow()
        }
        fun awaitState(predicate: (DocumentFontSettingsState) -> Boolean): DocumentFontSettingsState {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                val remaining = until - System.nanoTime()
                check(remaining > 0) { "Timed out waiting for the owned manager state" }
                val state = states.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: error("Timed out waiting for the owned manager state")
                if (predicate(state)) return state
            }
        }
        fun generation(): Generation = generations.poll(10, TimeUnit.SECONDS)
            ?: error("Timed out waiting for the owned generation callback")
        fun install(id: String, signal: CancellationSignal, progress: (Long, Long) -> Unit): DocumentFontInventory {
            val asset = requireNotNull(catalog.asset(id))
            val bytes = if (id == regular.id) regularBytes else boldBytes
            signal.throwIfCanceled()
            val result = store.install(bytes.inputStream(), asset.origin, asset.bytes,
                expectedSha256 = asset.sha256, expectedBytes = asset.bytes, check = { signal.throwIfCanceled() })
            progress(asset.bytes, asset.bytes)
            return result
        }
        override fun close() {
            if (::manager.isInitialized) main { manager.close() }
            runBlocking { withTimeout(10_000) { supervisor.cancelAndJoin() } }
            check(directory.deleteRecursively()) { "Owned manager fixture cleanup failed" }
        }
        private fun asset(id: String, bytes: ByteArray, weight: Int, style: String) = CatalogFontAsset(
            id, "https://example.invalid/$id.ttf", sha(bytes), bytes.size.toLong(),
            FontFaceMetadata("Carlito", style, weight, false, 0),
            DocumentFontOrigin(id, "Owned $style", "fixture", "Owned fixture notice", imported = false))
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun report(id: String) = DocumentFontDocumentState(id, "Owned document", DocumentFontReportStatus.AVAILABLE,
        listOf(DocumentFontMissingFace("regular", "Calibri", "Regular", match = DocumentFontMatch.SUBSTITUTE),
            DocumentFontMissingFace("bold", "Calibri", "Bold", match = DocumentFontMatch.SUBSTITUTE)))
    private val requests = linkedMapOf("regular" to DocumentFontRequest("Calibri", 400, false),
        "bold" to DocumentFontRequest("Calibri", 700, false))

    @Test fun partialCancellationPublishesCurrentDocumentOnceAndRetrySkipsCommittedFont() {
        val firstBoldEntered = CountDownLatch(1)
        val releaseFirstBold = CountDownLatch(1)
        val retryBoldEntered = CountDownLatch(1)
        val releaseRetryBold = CountDownLatch(1)
        val oldProgress = AtomicReference<((Long, Long) -> Unit)?>(null)
        val boldAttempts = AtomicInteger()
        val calls = Collections.synchronizedList(mutableListOf<String>())
        Fixture().use { fixture ->
            try {
                fixture.create { id, signal, progress ->
                    calls.add(id)
                    if (id == fixture.bold.id) {
                        if (boldAttempts.incrementAndGet() == 1) {
                            oldProgress.set(progress)
                            firstBoldEntered.countDown()
                            check(releaseFirstBold.await(10, TimeUnit.SECONDS)) { "First controlled transfer was not released" }
                            signal.throwIfCanceled()
                            error("The first bold transfer must have been canceled")
                        }
                        retryBoldEntered.countDown()
                        check(releaseRetryBold.await(10, TimeUnit.SECONDS)) { "Retry controlled transfer was not released" }
                    }
                    fixture.install(id, signal, progress)
                }
                fixture.main { fixture.manager.refresh() }
                fixture.awaitState { it.ready }
                val originalGeneration = fixture.generation().value
                fixture.main {
                    fixture.manager.bindDocument(report("document-A"), requests)
                    fixture.manager.downloadAvailable("document-A")
                }
                assertTrue(firstBoldEntered.await(10, TimeUnit.SECONDS))
                assertEquals(listOf(fixture.regular.sha256), fixture.store.inventory().installed.map { it.sha256 })
                fixture.main { }
                assertTrue("A committed first file does not publish a per-face generation", fixture.generations.isEmpty())
                val canceledId = fixture.main { requireNotNull(fixture.manager.state.operation).id }
                fixture.main {
                    fixture.manager.bindDocument(report("document-B"), requests)
                    fixture.manager.cancel(canceledId)
                }
                releaseFirstBold.countDown()
                fixture.awaitState { it.operation?.let { operation -> operation.id == canceledId && !operation.running } == true }
                val partial = fixture.generation()
                assertEquals("document-B", partial.document)
                assertEquals(fixture.store.inventory().generation, partial.value)
                assertNotEquals(originalGeneration, partial.value)
                fixture.main { }
                assertTrue("One final generation callback for the canceled batch", fixture.generations.isEmpty())
                val canceled = fixture.main { fixture.manager.state }
                assertTrue(requireNotNull(canceled.operation).canRetry)
                assertEquals("Font download canceled", canceled.operation?.label)
                assertNull(canceled.operation?.diagnostic)
                assertTrue(requireNotNull(canceled.operation?.error).contains("completed fonts remain installed"))
                assertEquals("document-B", canceled.currentDocument?.snapshotId)
                assertNull(canceled.currentDocument?.missingFaces?.single { it.id == "regular" }?.downloadMatch)
                assertNotNull(canceled.currentDocument?.missingFaces?.single { it.id == "bold" }?.downloadMatch)
                assertEquals("Only the remaining uninstalled bold asset is offered by both actions",
                    canceledId, canceled.currentDocument?.retryDownloadOperationId)
                fixture.main {
                    fixture.manager.downloadAvailable("document-B")
                    assertSame("Equivalent Download must retain the operation and its Retry", canceled, fixture.manager.state)
                }
                requireNotNull(oldProgress.get()).invoke(fixture.bold.bytes, fixture.bold.bytes)
                fixture.main { }
                assertEquals("Late progress cannot revive the canceled operation", canceled, fixture.main { fixture.manager.state })

                fixture.main { fixture.manager.retry(canceledId) }
                assertTrue(retryBoldEntered.await(10, TimeUnit.SECONDS))
                val retryId = fixture.main { requireNotNull(fixture.manager.state.operation).id }
                assertNotEquals(canceledId, retryId)
                requireNotNull(oldProgress.get()).invoke(fixture.bold.bytes, fixture.bold.bytes)
                fixture.main { }
                assertEquals("Old progress cannot replace the new operation owner", retryId,
                    fixture.main { fixture.manager.state.operation?.id })
                releaseRetryBold.countDown()
                fixture.awaitState { it.operation?.let { operation -> operation.id == retryId && !operation.running } == true }
                val completed = fixture.generation()
                assertEquals("document-B", completed.document)
                assertEquals(fixture.store.inventory().generation, completed.value)
                assertNotEquals(partial.value, completed.value)
                fixture.main { }
                assertTrue("One final generation callback for the retry batch", fixture.generations.isEmpty())
                assertEquals(listOf(fixture.regular.id, fixture.bold.id, fixture.bold.id), calls.toList())
                assertEquals(setOf(fixture.regular.sha256, fixture.bold.sha256), fixture.store.inventory().installed.map { it.sha256 }.toSet())
                assertNull(fixture.main { fixture.manager.state.operation?.error })
                assertEquals("Document fonts updated", fixture.main { fixture.manager.state.operation?.label })
                assertNull(fixture.main { fixture.manager.state.operation?.diagnostic })
                assertFalse(fixture.main { requireNotNull(fixture.manager.state.operation).canRetry })
            } finally {
                releaseFirstBold.countDown()
                releaseRetryBold.countDown()
            }
        }
    }

    @Test fun dnsFailureStopsDownloadRetainsFullDiagnosticAndOnlyExplicitRetryInstallsFonts() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val attempts = AtomicInteger()
        val dnsMessage = "Unable to resolve owned-font.example.invalid: " + "owned DNS diagnostic detail ".repeat(16)
        val cause = IOException("Owned resolver cause remains available")
        val suppressed = IOException("Owned resolver cleanup detail remains available")
        val failure = java.net.UnknownHostException(dnsMessage).apply {
            initCause(cause)
            addSuppressed(suppressed)
        }
        Fixture().use { fixture ->
            fixture.create { id, signal, progress ->
                calls.add(id)
                if (attempts.incrementAndGet() == 1) {
                    signal.throwIfCanceled()
                    throw failure
                }
                fixture.install(id, signal, progress)
            }
            fixture.main { fixture.manager.refresh() }
            fixture.awaitState { it.ready }
            val initialGeneration = fixture.generation().value
            fixture.main {
                fixture.manager.bindDocument(report("document-dns"), requests)
                fixture.manager.downloadAvailable("document-dns")
            }
            val running = requireNotNull(fixture.awaitState { it.operation?.running == true }.operation)
            val operationId = running.id
            assertEquals("Downloading document fonts", running.label)
            assertTrue(running.running)
            assertTrue(running.canCancel)
            assertNull(running.diagnostic)
            val failedState = fixture.awaitState {
                it.operation?.let { operation -> operation.id == operationId && !operation.running } == true
            }
            val failed = requireNotNull(failedState.operation)
            assertEquals("Font download failed", failed.label)
            assertFalse(failed.running)
            assertFalse(failed.canCancel)
            assertTrue(failed.canRetry)
            assertEquals("Could not reach the font server. Check your connection, then retry.", failed.error)
            val diagnostic = requireNotNull(failed.diagnostic)
            assertTrue(diagnostic.contains("java.net.UnknownHostException"))
            assertTrue("The original message must not be truncated", diagnostic.contains(dnsMessage))
            assertTrue(diagnostic.contains(requireNotNull(cause.message)))
            assertTrue(diagnostic.contains(requireNotNull(suppressed.message)))
            val failedGeneration = fixture.generation()
            assertEquals(initialGeneration, failedGeneration.value)
            assertEquals("document-dns", failedGeneration.document)
            fixture.main { }
            assertEquals("Failure finalization must not automatically retry", listOf(fixture.regular.id), calls.toList())
            assertEquals(1, attempts.get())
            assertTrue(fixture.store.inventory().installed.isEmpty())
            assertTrue(requireNotNull(fixture.main { fixture.manager.state.inventory }).installed.isEmpty())
            assertEquals(failed, fixture.main { fixture.manager.state.operation })
            fixture.main {
                val same = fixture.manager.state
                assertEquals(operationId, same.currentDocument?.retryDownloadOperationId)
                fixture.manager.downloadAvailable("document-dns")
                assertSame("A stale duplicate Download does not start another transfer", same, fixture.manager.state)
                fixture.manager.bindDocument(report("empty").copy(missingFaces = emptyList()))
                assertNull("An empty offer never replaces Retry", fixture.manager.state.currentDocument?.retryDownloadOperationId)
                fixture.manager.bindDocument(report("subset").copy(missingFaces = report("subset").missingFaces.take(1)),
                    requests.filterKeys { it == "regular" })
                assertNull("A subset cannot stand in for the complete failed request",
                    fixture.manager.state.currentDocument?.retryDownloadOperationId)
                assertEquals(failed, fixture.manager.state.operation)
                fixture.manager.bindDocument(report("document-dns"), requests)
                assertEquals(operationId, fixture.manager.state.currentDocument?.retryDownloadOperationId)
            }
            assertEquals(listOf(fixture.regular.id), calls.toList())

            fixture.main { fixture.manager.retry(operationId) }
            val retrying = requireNotNull(fixture.awaitState {
                it.operation?.let { operation -> operation.id != operationId && operation.running } == true
            }.operation)
            assertEquals("Downloading document fonts", retrying.label)
            assertNull(retrying.error)
            assertNull(retrying.diagnostic)
            val retryId = retrying.id
            assertNotEquals(operationId, retryId)
            val completed = fixture.awaitState {
                it.operation?.let { operation -> operation.id == retryId && !operation.running } == true
            }
            assertEquals(fixture.store.inventory().generation, fixture.generation().value)
            val done = requireNotNull(completed.operation)
            assertEquals("Document fonts updated", done.label)
            assertFalse(done.canRetry)
            assertNull(fixture.main { fixture.manager.state.currentDocument?.retryDownloadOperationId })
            assertNull(done.error)
            assertNull(done.diagnostic)
            assertEquals(listOf(fixture.regular.id, fixture.regular.id, fixture.bold.id), calls.toList())
            assertEquals(setOf(fixture.regular.sha256, fixture.bold.sha256),
                fixture.store.inventory().installed.map { it.sha256 }.toSet())
        }
    }

    @Test fun differentCurrentDocumentStyleRemainsDownloadableAfterAnotherStyleFails() {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        Fixture().use { fixture ->
            fixture.create { id, signal, progress ->
                calls.add(id)
                if (id == fixture.regular.id) throw IOException("Owned regular font transfer failed")
                fixture.install(id, signal, progress)
            }
            fixture.main { fixture.manager.refresh() }
            fixture.awaitState { it.ready }
            fixture.generation()
            fixture.main {
                fixture.manager.bindDocument(report("regular-document").copy(
                    missingFaces = report("regular-document").missingFaces.filter { it.id == "regular" }),
                    requests.filterKeys { it == "regular" })
                fixture.manager.downloadAvailable("regular-document")
            }
            val failed = requireNotNull(fixture.awaitState { it.operation?.canRetry == true }.operation)
            fixture.generation()
            fixture.main {
                assertEquals(failed.id, fixture.manager.state.currentDocument?.retryDownloadOperationId)
                fixture.manager.bindDocument(report("bold-document").copy(
                    missingFaces = report("bold-document").missingFaces.filter { it.id == "bold" }),
                    requests.filterKeys { it == "bold" })
                assertNull("Different style assets retain their own Download action",
                    fixture.manager.state.currentDocument?.retryDownloadOperationId)
                assertEquals(failed, fixture.manager.state.operation)
                fixture.manager.downloadAvailable("bold-document")
                assertNotEquals(failed.id, fixture.manager.state.operation?.id)
                fixture.manager.retry(failed.id) // A retained button for the older operation must not replay it.
            }
            fixture.awaitState { it.operation?.let { value -> value.id != failed.id && !value.running } == true }
            fixture.generation()
            fixture.main {
                assertEquals("bold-document", fixture.manager.state.currentDocument?.snapshotId)
                assertNull(fixture.manager.state.currentDocument?.retryDownloadOperationId)
                assertFalse(requireNotNull(fixture.manager.state.operation).canRetry)
            }
            assertEquals(listOf(fixture.regular.id, fixture.bold.id), calls.toList())
            assertEquals(listOf(fixture.bold.sha256), fixture.store.inventory().installed.map { it.sha256 })
        }
    }

    @Test fun refreshReconcilesSameGenerationAfterRejectedSessionAndIntermediateStoreGeneration() {
        Fixture().use { fixture ->
            var sessionGeneration = "unreconciled"
            var rejectNextSession = true
            fixture.create { _, _, _ -> error("This refresh-only case must not download") }
            fixture.main {
                // A rejected native/session refresh is represented at the callback boundary, not by a native engine mock.
                fixture.acceptGeneration = { generation ->
                    if (rejectNextSession) rejectNextSession = false else sessionGeneration = generation
                }
                fixture.manager.refresh()
            }
            val generationA = fixture.generation().value
            fixture.main { }
            assertEquals("unreconciled", fixture.main { sessionGeneration })
            fixture.main { fixture.manager.refresh() }
            assertEquals("An unchanged inventory must still notify the current session", generationA, fixture.generation().value)
            fixture.main { }
            assertEquals(generationA, fixture.main { sessionGeneration })

            fixture.install(fixture.regular.id, CancellationSignal()) { _, _ -> }
            fixture.store.acquire {}.use { retainedB ->
                assertNotEquals(generationA, retainedB.generation)
                fixture.main { sessionGeneration = retainedB.generation }
                val returnedA = fixture.store.remove(fixture.regular.sha256)
                assertEquals(generationA, returnedA.generation)
                assertTrue("A real borrowed B snapshot survives the store returning to A", retainedB.faces.single().file.isFile)
                fixture.main { fixture.manager.refresh() }
                assertEquals(generationA, fixture.generation().value)
                fixture.main { }
                assertEquals("A -> B -> A cannot suppress reconciliation of a retained B session", generationA, fixture.main { sessionGeneration })
                assertEquals(generationA, fixture.main { fixture.manager.state.inventory?.generation })
                assertTrue(fixture.generations.isEmpty())
            }
        }
    }

    @Test fun immediateCancelOnQueuedMainStillFinalizesAcceptedWorkAndAllowsRefresh() {
        val releaseTransfer = CountDownLatch(1)
        Fixture(immediate = false).use { fixture ->
            try {
                fixture.create { _, signal, _ ->
                    check(releaseTransfer.await(10, TimeUnit.SECONDS)) { "Immediate-cancel transfer was not released" }
                    signal.throwIfCanceled()
                    error("The immediate-cancel transfer must never commit")
                }
                fixture.main { fixture.manager.refresh() }
                val initial = fixture.generation().value
                val operationId = fixture.main {
                    fixture.manager.bindDocument(report("cancel-before-dispatch"), requests)
                    fixture.manager.downloadAvailable("cancel-before-dispatch")
                    val id = requireNotNull(fixture.manager.state.operation).id
                    fixture.manager.cancel(id)
                    id
                }
                releaseTransfer.countDown()
                val final = fixture.awaitState { state -> state.operation?.let { it.id == operationId && !it.running } == true }
                assertTrue(requireNotNull(final.operation).canRetry)
                assertEquals("Font download canceled", final.operation?.label)
                assertNull(final.operation?.diagnostic)
                assertTrue(requireNotNull(final.operation?.error).contains("Canceled"))
                val generation = fixture.generation()
                assertEquals(initial, generation.value)
                assertEquals("cancel-before-dispatch", generation.document)
                assertTrue(fixture.store.inventory().installed.isEmpty())
                fixture.main { fixture.manager.refresh() }
                assertEquals("The accepted work owner is cleared even if canceled before queued Main can start it",
                    initial, fixture.generation().value)
            } finally { releaseTransfer.countDown() }
        }
    }
}
