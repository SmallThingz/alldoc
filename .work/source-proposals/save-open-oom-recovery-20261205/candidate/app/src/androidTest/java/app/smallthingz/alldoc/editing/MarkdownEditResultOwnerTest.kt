package app.smallthingz.alldoc.editing

import android.app.Application
import android.content.ContextWrapper
import android.os.OperationCanceledException
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import app.smallthingz.alldoc.editing.MarkdownEditTransferRecords as Records
import app.smallthingz.alldoc.ui.MarkdownEditModel
import app.smallthingz.alldoc.ui.MarkdownEditResultSnapshot
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real request leases, draft checkpoints and publication; no Activity launch or provider grant. */
@RunWith(AndroidJUnit4::class)
class MarkdownEditResultOwnerTest {
    @Test fun recreationDuringAcceptedOpenKeepsOneLeaseAndRejectsTheOldAttachment() = runBlocking {
        val gate = Gate()
        val fixture = Fixture("open-recreation")
        try {
            val oldToken = fixture.start(inputGate = gate)
            gate.awaitEntered()
            fixture.assertRequestBusy()
            val currentToken = withContext(Dispatchers.Main) {
                assertEquals(MarkdownEditResultOwner.Phase.Opening, fixture.owner.state.value)
                fixture.owner.detach(oldToken)
                fixture.owner.attach().also {
                    assertTrue(fixture.owner.admit(it, fixture.binding))
                    assertFalse(fixture.owner.admit(oldToken, fixture.binding))
                    fixture.owner.detach(oldToken)
                    fixture.owner.cancel(oldToken)
                    assertTrue(fixture.owner.isAdmitted(it))
                    assertNull(fixture.owner.takePublished(oldToken))
                    assertNull(fixture.owner.takeReconciled(oldToken))
                }
            }
            assertEquals(1, fixture.opens.get())
            assertFalse(fixture.leaseClosed.isCompleted)
            gate.release()
            val editing = fixture.openEditor()
            assertEquals(fixture.binding.request.identity.requestId, editing.requestId)
            assertEquals(fixture.sourceText, editing.model.state.value.text)
            withContext(Dispatchers.Main) {
                assertTrue(fixture.owner.isAdmitted(currentToken))
                assertFalse(fixture.owner.isAdmitted(oldToken))
            }
            assertEquals(1, fixture.opens.get())
            assertEquals(1, fixture.inputReads.get())
            fixture.assertRequestBusy()
        } finally {
            gate.release()
            fixture.finish()
        }
        fixture.reopenRetained { session ->
            assertEquals(fixture.sourceText, session.draft.text)
            assertNull(session.published())
        }
    }

    @Test fun openingMemoryFailureAfterSessionAcquisitionReleasesLeaseAndCannotBecomeCancellation() = runBlocking {
        for (cancelDuringFailure in listOf(false, true)) {
            val fixture = Fixture("open-memory-$cancelDuringFailure")
            val gate = Gate()
            val injected = OutOfMemoryError("Controlled appearance provider memory failure")
            val armed = AtomicBoolean(true)
            val reads = AtomicInteger()
            try {
                val originalToken = fixture.start(appearanceRead = {
                    reads.incrementAndGet()
                    gate.hold()
                    if (armed.compareAndSet(true, false)) throw injected
                })
                // This is the real appearance provider, reached only after owner.session is assigned.
                gate.awaitEntered()
                assertEquals(MarkdownEditResultOwner.Phase.Opening, fixture.owner.state.value)
                fixture.assertRequestBusy()
                assertFalse(fixture.leaseClosed.isCompleted)
                val originalInput = fixture.file("input.md").readBytes()
                val drafts = requireNotNull(fixture.file("drafts").listFiles())
                    .filter { it.name.endsWith(".draft") }.associate { it.name to it.readBytes() }
                assertEquals(1, drafts.size)
                val currentToken = withContext(Dispatchers.Main) {
                    if (cancelDuringFailure) {
                        fixture.owner.cancel(originalToken)
                        originalToken
                    } else {
                        fixture.owner.detach(originalToken)
                        fixture.owner.attach().also { token ->
                            assertTrue(fixture.owner.admit(token, fixture.binding))
                            fixture.owner.cancel(originalToken)
                            assertTrue(fixture.owner.isAdmitted(token))
                            assertEquals(MarkdownEditResultOwner.Phase.Opening, fixture.owner.state.value)
                        }
                    }
                }
                if (cancelDuringFailure) withTimeout(20_000) { fixture.cancellationObserved.await() }
                assertFalse("The opener still owns the real lease while the provider is blocked", fixture.leaseClosed.isCompleted)
                fixture.assertRequestBusy()
                gate.release()
                if (!cancelDuringFailure) {
                    val failed = withTimeout(20_000) {
                        fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Failed }
                    } as MarkdownEditResultOwner.Phase.Failed
                    assertSame(injected, failed.failure.cause)
                    withTimeout(20_000) { fixture.leaseClosed.await() }
                    withContext(Dispatchers.Main) {
                        assertNull(fixture.owner.takePublished(currentToken))
                        assertNull(fixture.owner.takeReconciled(currentToken))
                        // A matching recreated admission must not restart the failed opener.
                        assertTrue(fixture.owner.admit(currentToken, fixture.binding))
                        assertSame(failed, fixture.owner.state.value)
                        fixture.owner.cancel(currentToken)
                    }
                }
                val terminal = withTimeout(20_000) {
                    fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Terminal }
                } as MarkdownEditResultOwner.Phase.Terminal
                val result = requireNotNull(terminal.result)
                assertTrue("An independent OOM must not be reported as caller cancellation", result is Wire.Error)
                assertEquals(Wire.ErrorCode.UNSUPPORTED_INPUT, (result as Wire.Error).code)
                assertEquals(fixture.binding.request.identity, result.identity)
                withTimeout(20_000) { fixture.leaseClosed.await() }
                assertFalse(armed.get())
                assertEquals(1, reads.get())
                withContext(Dispatchers.Main) {
                    if (currentToken !== originalToken) assertNull(fixture.owner.takeTerminal(originalToken))
                    assertSame(result, fixture.owner.takeTerminal(currentToken))
                    assertNull(fixture.owner.takeTerminal(currentToken))
                }
                fixture.reopenRetained { session ->
                    assertEquals(fixture.sourceText, session.draft.text)
                    assertEquals(setOf(session.draft.id + ".draft"), drafts.keys)
                    assertArrayEquals(fixture.input, session.source.bytes)
                    assertNull(session.published())
                }
                assertArrayEquals(fixture.input, originalInput)
                assertArrayEquals(originalInput, fixture.file("input.md").readBytes())
                val after = requireNotNull(fixture.file("drafts").listFiles()).filter { it.name.endsWith(".draft") }
                assertEquals(drafts.keys, after.map { it.name }.toSet())
                after.forEach { assertArrayEquals(requireNotNull(drafts[it.name]), it.readBytes()) }
                assertFalse(fixture.file("result.record").exists())
                assertFalse(fixture.file("result.record.pending").exists())
                assertFalse(fixture.file("edited.md").exists())
                assertFalse(fixture.file("edited.md.pending").exists())
                assertEquals(1, fixture.opens.get())
                assertEquals(1, fixture.inputReads.get())
            } finally {
                gate.release()
                fixture.finish()
            }
        }
    }

    @Test fun publicationSurvivesAwaiterCancellationAndRequiresTheNewAttachmentsExplicitReturn() = runBlocking {
        val gate = Gate()
        val fixture = Fixture("publish-recreation")
        try {
            val oldToken = fixture.start(publicationGate = gate)
            val editing = fixture.openEditor()
            val text = "# Returned fixture\nExact edited bytes survive rotation.\n"
            val snapshot = fixture.saveSnapshot(editing.model, text)
            val caller = launch(Dispatchers.Main) { fixture.owner.publish(oldToken, snapshot) }
            gate.awaitEntered()
            assertEquals(MarkdownEditResultOwner.Phase.Publishing, fixture.owner.state.value)
            fixture.assertRequestBusy()
            val currentToken = withContext(Dispatchers.Main) {
                fixture.owner.detach(oldToken)
                fixture.owner.attach().also {
                    assertTrue(fixture.owner.admit(it, fixture.binding))
                    assertNull(fixture.owner.takePublished(oldToken))
                    assertNull(fixture.owner.takeReconciled(it))
                }
            }
            caller.cancelAndJoin()
            assertFalse(fixture.leaseClosed.isCompleted)
            assertEquals(MarkdownEditResultOwner.Phase.Publishing, fixture.owner.state.value)
            gate.release()
            val ready = withTimeout(20_000) {
                fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.ResultReady }
            } as MarkdownEditResultOwner.Phase.ResultReady
            assertSame(snapshot, ready.snapshot)
            withTimeout(20_000) { fixture.leaseClosed.await() }
            assertArrayEquals(snapshot.codec.encode(text), fixture.file("edited.md").readBytes())
            fixture.reopenRetained { session ->
                assertEquals(Wire.resultFields(ready.result), Wire.resultFields(requireNotNull(session.published())))
            }
            val delivered = withContext(Dispatchers.Main) {
                assertNull(fixture.owner.takePublished(oldToken))
                assertNull(fixture.owner.takePublished(currentToken))
                assertTrue(fixture.owner.isAdmitted(currentToken))
                requireNotNull(fixture.owner.takeReconciled(currentToken)).also {
                    assertNull(fixture.owner.takeReconciled(currentToken))
                }
            }
            assertTrue(delivered is Wire.Edited)
            assertEquals(Wire.resultFields(ready.result), Wire.resultFields(delivered))
            assertEquals(1, fixture.opens.get())
            assertEquals(1, fixture.inputReads.get())
        } finally {
            gate.release()
            fixture.finish()
        }
    }

    @Test fun publicationMemoryFailureLeavesPublishingAndReleasesTheLeaseWithoutReturningEdits() = runBlocking {
        val fixture = Fixture("publish-memory-failure")
        val injected = OutOfMemoryError("Controlled retained publication memory failure")
        val armed = AtomicBoolean(true)
        try {
            val token = fixture.start(publicationFailure = {
                if (armed.compareAndSet(true, false)) throw injected
            })
            val editing = fixture.openEditor()
            val text = "# Retained after memory failure\nExact accepted bytes remain recoverable.\n"
            val snapshot = fixture.saveSnapshot(editing.model, text)
            assertFalse(withContext(Dispatchers.Main) { fixture.owner.publish(token, snapshot) })
            val failed = withTimeout(20_000) {
                fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Failed }
            } as MarkdownEditResultOwner.Phase.Failed
            assertFalse("The real payload-sync seam must have injected the failure", armed.get())
            assertSame(injected, failed.failure.cause)
            withTimeout(20_000) { fixture.leaseClosed.await() }
            withContext(Dispatchers.Main) {
                assertNull(fixture.owner.takePublished(token))
                assertNull(fixture.owner.takeReconciled(token))
                assertFalse(fixture.owner.publish(token, snapshot))
                fixture.owner.cancel(token)
            }
            withTimeout(20_000) { fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Terminal } }
            withContext(Dispatchers.Main) {
                val result = requireNotNull(fixture.owner.takeTerminal(token))
                assertTrue(result is Wire.Error)
                assertEquals(Wire.ErrorCode.PUBLICATION_FAILED, (result as Wire.Error).code)
                assertNull(fixture.owner.takeTerminal(token))
            }
            // Reacquire the real lease and recover the exact accepted publication, not a new edit.
            fixture.reopenRetained { session ->
                assertEquals(text, session.draft.text)
                val result = requireNotNull(session.published())
                assertTrue(result is Wire.Edited)
                assertEquals(MarkdownSourceCodec.hash(snapshot.codec.encode(text)),
                    (result as Wire.Edited).resultSha256)
            }
            assertArrayEquals(snapshot.codec.encode(text), fixture.file("edited.md").readBytes())
            assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
            assertEquals(1, fixture.opens.get())
            assertEquals(1, fixture.inputReads.get())
        } finally {
            fixture.finish()
        }
    }

    @Test fun cancellationDuringAcceptedInputWaitsForTheWorkerBeforeReleasingItsLease() = runBlocking {
        for (respectsCancellation in listOf(false, true)) {
            val gate = Gate()
            val fixture = Fixture("cancel-opening-$respectsCancellation")
            try {
                val token = fixture.start(inputGate = gate, respectInputCancellation = respectsCancellation)
                gate.awaitEntered()
                withContext(Dispatchers.Main) { fixture.owner.cancel(token) }
                withTimeout(20_000) { fixture.cancellationObserved.await() }
                assertFalse(fixture.leaseClosed.isCompleted)
                fixture.assertRequestBusy()
                withContext(Dispatchers.Main) { assertNull(fixture.owner.takeTerminal(token)) }
                gate.release()
                val terminal = withTimeout(20_000) {
                    fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Terminal }
                } as MarkdownEditResultOwner.Phase.Terminal
                assertTrue(terminal.result is Wire.Cancelled)
                withTimeout(20_000) { fixture.leaseClosed.await() }
                if (respectsCancellation) {
                    assertFalse(fixture.file("input.md").exists())
                    assertFalse(fixture.file("input.md.pending").exists())
                } else assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
                assertFalse(fixture.file("result.record").exists())
                assertFalse(fixture.file("result.record.pending").exists())
                assertFalse(fixture.file("edited.md").exists())
                assertFalse(fixture.file("edited.md.pending").exists())
                withContext(Dispatchers.Main) {
                    assertEquals(Wire.resultFields(requireNotNull(terminal.result)),
                        Wire.resultFields(requireNotNull(fixture.owner.takeTerminal(token))))
                    assertNull(fixture.owner.takeTerminal(token))
                }
            } finally {
                gate.release()
                fixture.finish()
            }
            // Reacquiring the actual same request lease proves release after either completion path.
            if (respectsCancellation) fixture.reopenAfterCancelledInput()
            else fixture.reopenRetained { assertNull(it.published()) }
            assertEquals(1, fixture.inputReads.get())
        }
    }

    @Test fun backDuringRecreatedAdmissionCancelsOnlyAfterMatchingBindingAndDrainsTheLease() = runBlocking {
        val gate = Gate()
        val fixture = Fixture("back-recreated-admission")
        try {
            val oldToken = fixture.start(inputGate = gate)
            gate.awaitEntered()
            val currentToken = withContext(Dispatchers.Main) {
                fixture.owner.detach(oldToken)
                val rejectedToken = fixture.owner.attach()
                assertTrue(fixture.owner.handleBack(rejectedToken))
                val wrongBinding = Records.bind(fixture.binding.caller, "fixture.caller.OtherActivity",
                    fixture.binding.request)
                try {
                    fixture.owner.admit(rejectedToken, wrongBinding)
                    fail("A different recreated binding cannot authorize cancellation")
                } catch (_: IOException) { }
                assertFalse(fixture.owner.isAdmitted(rejectedToken))
                assertFalse(fixture.cancellationObserved.isCompleted)
                fixture.owner.detach(rejectedToken)

                fixture.owner.attach().also { token ->
                    assertTrue(fixture.owner.handleBack(oldToken))
                    assertTrue(fixture.owner.handleBack(token))
                    assertTrue(fixture.owner.handleBack(token))
                    assertFalse(fixture.owner.isAdmitted(token))
                    assertEquals(MarkdownEditResultOwner.Phase.Opening, fixture.owner.state.value)
                    assertNull(fixture.owner.takeTerminal(token))
                    assertTrue(fixture.owner.admit(token, fixture.binding))
                }
            }
            withTimeout(20_000) { fixture.cancellationObserved.await() }
            fixture.assertRequestBusy()
            assertFalse(fixture.leaseClosed.isCompleted)
            gate.release()
            val terminal = withTimeout(20_000) {
                fixture.owner.state.first { it is MarkdownEditResultOwner.Phase.Terminal }
            } as MarkdownEditResultOwner.Phase.Terminal
            val result = requireNotNull(terminal.result)
            assertTrue(result is Wire.Cancelled)
            assertEquals(fixture.binding.request.identity, result.identity)
            assertTrue(fixture.leaseClosed.isCompleted)
            withContext(Dispatchers.Main) {
                assertNull(fixture.owner.takeTerminal(oldToken))
                assertSame(result, fixture.owner.takeTerminal(currentToken))
                assertNull(fixture.owner.takeTerminal(currentToken))
            }
            fixture.reopenRetained { session ->
                assertEquals(fixture.sourceText, session.draft.text)
                assertNull(session.published())
            }
            assertEquals(1, fixture.opens.get())
        } finally {
            gate.release()
            fixture.finish()
        }
    }

    @Test fun finalDisposalDrainsTheAcceptedCheckpointAndLatestTailBeforeLeaseRelease() = runBlocking {
        val gate = Gate()
        val fixture = Fixture("dispose-checkpoint")
        try {
            val token = fixture.start(checkpointGate = gate)
            val editing = fixture.openEditor()
            val first = "# Accepted checkpoint A\n"
            val tail = "# Latest retained tail B\n"
            val initialRevision = requireNotNull(editing.model.state.value.draft).revision
            val editorLifetime = requireNotNull(editing.model.viewModelScope.coroutineContext[Job])
            withContext(Dispatchers.Main) {
                fixture.checkpointGateArmed.set(true)
                editing.model.updateText(first)
                editing.model.requestCheckpoint()
            }
            gate.awaitEntered()
            withContext(Dispatchers.Main) {
                assertTrue(editing.model.state.value.checkpointing)
                editing.model.updateText(tail)
                fixture.clearOwner()
                assertFalse(fixture.owner.isAdmitted(token))
                assertNull(fixture.owner.takePublished(token))
            }
            // Cancellation of the real child ViewModel proves disposal reached its writer-drain seam.
            withTimeout(20_000) {
                while (!editorLifetime.isCancelled) delay(10)
            }
            assertFalse(fixture.leaseClosed.isCompleted)
            fixture.assertRequestBusy()
            gate.release()
            withTimeout(20_000) { fixture.leaseClosed.await() }
            assertTrue(editorLifetime.isCompleted)
            fixture.reopenRetained { session ->
                assertEquals(editing.draftId, session.draft.id)
                assertEquals(tail, session.draft.text)
                assertEquals(initialRevision + 2, session.draft.revision)
                assertNull(session.published())
            }
            assertArrayEquals(fixture.input, fixture.file("input.md").readBytes())
            assertFalse(fixture.file("result.record").exists())
            assertEquals(1, fixture.opens.get())
            assertEquals(1, fixture.inputReads.get())
        } finally {
            gate.release()
            fixture.finish()
        }
    }

    private class Gate {
        private val entered = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)
        private val once = AtomicBoolean()
        fun hold() {
            if (!once.compareAndSet(false, true)) return
            entered.complete(Unit)
            if (!release.await(20, TimeUnit.SECONDS)) throw IOException("Owned lifecycle fixture gate timed out")
        }
        suspend fun awaitEntered() = withTimeout(20_000) { entered.await() }
        fun release() { release.countDown() }
    }

    private class Fixture(label: String) {
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(base.cacheDir, "markdown-result-$label-${UUID.randomUUID()}").apply { check(mkdirs()) }
        private var appearanceRead: (() -> Unit)? = null
        private val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                if (name == "app-appearance") appearanceRead?.invoke()
                return super.getSharedPreferences(name, mode)
            }
        }
        private val application = object : Application() {
            init { attachBaseContext(context) }
            override fun getApplicationContext(): android.content.Context =
                if (appearanceRead != null) this else super.getApplicationContext()
        }
        private val requests = File(root, "requests")
        val sourceText = "# Owned lifecycle fixture\nOriginal amber.\n"
        val input = MarkdownSourceCodec(true, MarkdownNewline.CRLF).encode(sourceText)
        val binding: Records.Binding = Records.bind(Records.Caller(12001, "fixture.caller"),
            "fixture.caller.EditActivity", Wire.parseRequest(mapOf(
                "version" to Wire.VERSION, "requestId" to UUID.randomUUID().toString(),
                "sourceToken" to UUID.randomUUID().toString(), "inputSha256" to MarkdownSourceCodec.hash(input),
                "inputBytes" to input.size.toLong(), "displayName" to "Owned lifecycle fixture.md",
                "maxResultBytes" to Wire.PROVIDER_MAX_BYTES, "encoding" to "UTF-8", "bom" to true,
                "newline" to MarkdownNewline.CRLF.name), "content://fixture.caller/input.md"))
        val opens = AtomicInteger()
        val inputReads = AtomicInteger()
        val checkpointGateArmed = AtomicBoolean()
        val leaseClosed = CompletableDeferred<Unit>()
        val cancellationObserved = CompletableDeferred<Unit>()
        lateinit var owner: MarkdownEditResultOwner
        private val models = ViewModelStore()
        private var cleared = false

        suspend fun start(inputGate: Gate? = null, publicationGate: Gate? = null,
            checkpointGate: Gate? = null, respectInputCancellation: Boolean = false,
            publicationFailure: (() -> Unit)? = null, appearanceRead: (() -> Unit)? = null): Any {
            this.appearanceRead = appearanceRead
            val io = MarkdownEditTransferIo(requests, syncFile = { file, output ->
                if (file.name == "edited.md.pending") {
                    publicationGate?.hold()
                    publicationFailure?.invoke()
                }
                output.fd.sync()
            })
            return withContext(Dispatchers.Main) {
                owner = MarkdownEditResultOwner(application) { incoming, signal ->
                    opens.incrementAndGet()
                    signal.setOnCancelListener { cancellationObserved.complete(Unit) }
                    val acquired = try {
                        io.open(incoming) {
                            inputReads.incrementAndGet()
                            inputGate?.hold()
                            if (respectInputCancellation) signal.throwIfCanceled()
                            input.inputStream()
                        }
                    } catch (failure: OperationCanceledException) {
                        // No Session returned. The real opener has unwound its lease-close path;
                        // the cancellation test independently reacquires that same lease afterward.
                        if (respectInputCancellation && signal.isCanceled && failure.suppressed.isEmpty())
                            leaseClosed.complete(Unit)
                        throw failure
                    }
                    val requestDirectory = File(requests, incoming.request.identity.requestId)
                    val store = if (checkpointGate == null) acquired.draftStore else MarkdownDraftStore(
                        File(requestDirectory, "drafts"), replace = { from, to ->
                            if (checkpointGateArmed.compareAndSet(true, false)) checkpointGate.hold()
                            Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        })
                    // Transfer the real acquired lease into the same real Session, adding only a close receipt
                    // and, in one case, the existing real-store checkpoint callback.
                    io.Session(requestDirectory, { acquired.close(); leaseClosed.complete(Unit) }, incoming,
                        acquired.source, store, acquired.draft)
                }
                models.put("request", owner)
                owner.attach().also { assertTrue(owner.admit(it, binding)) }
            }
        }

        suspend fun openEditor(): MarkdownEditResultOwner.Phase.Editing {
            val editing = withTimeout(20_000) {
                owner.state.first { it is MarkdownEditResultOwner.Phase.Editing }
            } as MarkdownEditResultOwner.Phase.Editing
            withContext(Dispatchers.Main) { editing.model.openDraft(editing.draftId) }
            withTimeout(20_000) {
                editing.model.state.first { !it.loading && !it.recoveryChecking &&
                    it.draft?.id == editing.draftId && it.writesReady && !it.readOnly }
            }
            return editing
        }

        suspend fun saveSnapshot(model: MarkdownEditModel, text: String): MarkdownEditResultSnapshot =
            withContext(Dispatchers.Main) {
                model.updateText(text)
                assertTrue(model.flushForLeave())
                val state = model.state.value
                requireNotNull(model.resultSnapshot(requireNotNull(state.draft).id, state.editorAdmission))
            }

        suspend fun assertRequestBusy() = withContext(Dispatchers.IO) {
            try {
                MarkdownEditTransferIo(requests).open(binding) {
                    throw AssertionError("A contender must not read input while the original lease is held")
                }.use { throw AssertionError("The request lease was released before accepted work drained") }
            } catch (_: MarkdownEditTransferIo.RequestBusy) { }
        }

        suspend fun reopenRetained(check: (MarkdownEditTransferIo.Session) -> Unit) = withContext(Dispatchers.IO) {
            MarkdownEditTransferIo(requests).open(binding) {
                throw AssertionError("Retained request recovery must not reopen the former input URI")
            }.use(check)
        }

        suspend fun reopenAfterCancelledInput() = withContext(Dispatchers.IO) {
            var supplied = 0
            MarkdownEditTransferIo(requests).open(binding) {
                supplied++
                input.inputStream()
            }.use {
                assertArrayEquals(input, it.source.bytes)
                assertEquals(sourceText, it.draft.text)
                assertNull(it.published())
            }
            assertEquals(1, supplied)
            assertArrayEquals(input, file("input.md").readBytes())
        }

        fun file(name: String): File = File(File(requests, binding.request.identity.requestId), name)
        fun clearOwner() { if (!cleared) { cleared = true; models.clear() } }
        suspend fun finish() = withContext(NonCancellable) {
            withContext(Dispatchers.Main) { clearOwner() }
            withTimeout(20_000) { leaseClosed.await() }
        }
    }
}
