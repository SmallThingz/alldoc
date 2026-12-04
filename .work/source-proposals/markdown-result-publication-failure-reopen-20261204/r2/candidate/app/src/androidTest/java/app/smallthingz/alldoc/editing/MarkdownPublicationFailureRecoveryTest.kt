package app.smallthingz.alldoc.editing

import android.app.Application
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.api.MarkdownEditWire as Wire
import app.smallthingz.alldoc.editing.MarkdownEditTransferRecords as Records
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.ui.MarkdownEditResultSnapshot
import app.smallthingz.alldoc.ui.MarkdownHistoryTextField
import app.smallthingz.alldoc.ui.NativeMarkdownEditResultHost
import app.smallthingz.alldoc.ui.launchReaderTestActivity
import app.smallthingz.alldoc.ui.verifyTestDisplay
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView

/** Real owner/storage/host components; not Activity admission or Activity.render dispatch coverage. */
@RunWith(AndroidJUnit4::class)
class MarkdownPublicationFailureRecoveryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun intentDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint() {
        runCut(Cut.INTENT_DIRECTORY)
    }

    @Test fun payloadFileFailureRetiresInputAndRecoversAcceptedCheckpoint() {
        runCut(Cut.PAYLOAD_FILE)
    }

    @Test fun resultDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint() {
        runCut(Cut.RESULT_DIRECTORY)
    }

    private fun runCut(cut: Cut) {
        runBlocking {
            run {
                var ownedFixture: Fixture? = null
                var launchedScenario: ActivityScenario<ReaderTestActivity>? = null
                var host: NativeMarkdownEditResultHost? = null
                var primary: Throwable? = null
                try {
                    withTimeout(BODY_TIMEOUT_MILLIS) {
                        val fixture = Fixture(cut).also { ownedFixture = it }
                        val first = fixture.start(recovery = false)
                        val editing = withTimeout(20_000) {
                            first.owner.state.first { it is MarkdownEditResultOwner.Phase.Editing }
                        } as MarkdownEditResultOwner.Phase.Editing
                        withContext(Dispatchers.Main) { editing.model.openDraft(editing.draftId) }
                        withTimeout(20_000) {
                            editing.model.state.first { it.draft?.id == editing.draftId &&
                                it.writesReady && !it.loading && !it.recoveryChecking }
                        }
                        run {
                            val scenario = launchReaderTestActivity().also { launchedScenario = it }
                            lateinit var field: MarkdownHistoryTextField
                            lateinit var input: InputConnection
                            lateinit var returnButton: NativeMaterialButtonView
                            var publications = 0
                            var deliveries = 0
                            val accepted = CompletableDeferred<MarkdownEditResultSnapshot>()
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val mounted = NativeMarkdownEditResultHost(activity, editing.model,
                                    fixture.binding.request.identity.requestId, editing.draftId, null,
                                    { AppTheme.SYSTEM }, onCancelledAfterCheckpoint = {
                                        fail("This case must not navigate Back")
                                    }, publish = { snapshot ->
                                        publications++
                                        assertEquals("Only one explicit publication attempt", 1, publications)
                                        assertTrue(editing.model.ownsResultSnapshot(snapshot))
                                        fixture.armed.set(true)
                                        accepted.complete(snapshot)
                                        // The failure is inside real Session.publish, never a fake false callback.
                                        first.owner.publish(first.token, snapshot)
                                    }, onPublished = { deliveries++; fail("A failed sync must not deliver Edited") })
                                host = mounted
                                activity.setContentView(mounted.view)
                                mounted.start()
                                field = descendants(mounted.view).filterIsInstance<MarkdownHistoryTextField>().single()
                                returnButton = descendants(mounted.view).filterIsInstance<NativeMaterialButtonView>()
                                    .single { it.contentDescription?.toString() ==
                                        activity.getString(R.string.markdown_edit_result_return_edits) ||
                                        it.label.getText() == activity.getString(R.string.markdown_edit_result_return_edits) }
                                assertTrue(field.requestFocus())
                            }
                            awaitMain { field.historySettled && returnButton.isEnabled }
                            val start = fixture.original.indexOf("beta")
                            onMain {
                                field.setSelection(start, start + 4)
                                input = requireNotNull(field.onCreateInputConnection(EditorInfo()))
                                assertTrue(input.setComposingText("amber", 1))
                                assertFalse(field.historySettled)
                                assertTrue(returnButton.performClick())
                                assertEquals("Unsettled IME input cannot publish", 0, publications)
                                assertTrue(first.owner.state.value is MarkdownEditResultOwner.Phase.Editing)
                                assertTrue(input.finishComposingText())
                            }
                            awaitMain { field.historySettled && returnButton.isEnabled }
                            onMain {
                                assertEquals(fixture.edited, field.text.toString())
                                assertEquals(fixture.edited, editing.model.state.value.text)
                                field.setSelection(start + "amber".length)
                                assertTrue(returnButton.performClick())
                            }
                            val snapshot = withTimeout(20_000) { accepted.await() }
                            val failed = withTimeout(20_000) {
                                first.owner.state.first { it is MarkdownEditResultOwner.Phase.Failed }
                            } as MarkdownEditResultOwner.Phase.Failed
                            withTimeout(20_000) { first.closed.await() }
                            assertSame(fixture.failure, failed.failure)
                            assertEquals(1, fixture.injections.get())
                            assertEquals(1, first.closes.get())
                            assertEquals(fixture.edited, snapshot.text)
                            assertEquals(editing.draftId, snapshot.draftId)
                            assertArrayEquals(fixture.encodedEdited, snapshot.codec.encode(snapshot.text))
                            assertFalse(editing.model.ownsResultSnapshot(snapshot))
                            onMain {
                                assertNull(first.owner.takePublished(first.token))
                                assertNull(first.owner.takeReconciled(first.token))
                            }

                            // Explicit component disposal is the harness-owned action here. Production
                            // MarkdownEditResultActivity.render(Phase.Failed) is NOT invoked by this test.
                            val retainedView = requireNotNull(host).view
                            scenario.onActivity { activity ->
                                val retainedEditable = field.text
                                val retainedSelection = field.selectionStart to field.selectionEnd
                                requireNotNull(host).dispose()
                                activity.setContentView(FrameLayout(activity))
                                assertFalse(retainedView.isAttachedToWindow)
                                assertSame(retainedEditable, field.text)
                                assertEquals(retainedSelection, field.selectionStart to field.selectionEnd)
                                assertFalse(field.historySettled)
                                assertFalse(input.commitText("STALE INPUT MUST NOT ENTER RECOVERY", 1))
                                assertEquals(snapshot.text, field.text.toString())
                                assertEquals(snapshot.text, editing.model.state.value.text)
                                host = null
                            }
                            fixture.assertRetainedCheckpoint(snapshot)
                            onMain { first.owner.cancel(first.token) }
                            val terminal = withTimeout(20_000) {
                                first.owner.state.first { it is MarkdownEditResultOwner.Phase.Terminal }
                            } as MarkdownEditResultOwner.Phase.Terminal
                            assertTrue(terminal.result is Wire.Error)
                            assertEquals(Wire.ErrorCode.PUBLICATION_FAILED, (terminal.result as Wire.Error).code)
                            assertEquals(1, first.closes.get())

                            val recovered = fixture.start(recovery = true)
                            val ready = withTimeout(20_000) {
                                recovered.owner.state.first { it is MarkdownEditResultOwner.Phase.ResultReady }
                            } as MarkdownEditResultOwner.Phase.ResultReady
                            withTimeout(20_000) { recovered.closed.await() }
                            assertNull("A recovered result is not the old live editor snapshot", ready.snapshot)
                            assertTrue(ready.result is Wire.Edited)
                            val editedResult = ready.result as Wire.Edited
                            assertEquals(fixture.binding.request.identity, editedResult.identity)
                            assertEquals(snapshot.revision, editedResult.draftRevision)
                            assertEquals(MarkdownSourceCodec.hash(fixture.encodedEdited), editedResult.resultSha256)
                            assertEquals(fixture.encodedEdited.size.toLong(), editedResult.resultBytes)
                            assertEquals(true, editedResult.codec.bom)
                            assertEquals(Wire.Newline.CRLF, editedResult.codec.newline)
                            assertEquals(1, recovered.closes.get())
                            assertEquals("Recovery must not reopen the original provider/grant", 1, fixture.inputReads.get())
                            assertEquals(2, fixture.opens.get())
                            fixture.assertRetainedCheckpoint(snapshot)
                            assertArrayEquals(fixture.encodedEdited, fixture.file("edited.md").readBytes())
                            onMain {
                                assertNull(recovered.owner.takePublished(first.token))
                                assertNull(recovered.owner.takePublished(recovered.token))
                                val result = requireNotNull(recovered.owner.takeReconciled(recovered.token))
                                assertSame(ready.result, result)
                                assertNull(recovered.owner.takeReconciled(recovered.token))
                                assertNull(first.owner.takePublished(first.token))
                                assertFalse(input.commitText("STALE AFTER REOPEN", 1))
                                assertEquals(snapshot.text, field.text.toString())
                                assertEquals(0, deliveries)
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    // Independent cleanup attempts retain their errors even if an earlier phase
                    // timed out. No thread interrupt, force-stop or inferred lease release.
                    withContext(NonCancellable) {
                        var cleanupFailure: Throwable? = null
                        fun retain(failure: Throwable) {
                            val earlier = cleanupFailure
                            if (earlier == null) cleanupFailure = failure
                            else if (earlier !== failure) earlier.addSuppressed(failure)
                        }
                        try {
                            withTimeout(HOST_CLEANUP_MILLIS) {
                                withContext(Dispatchers.Main) { host?.dispose(); host = null }
                            }
                        } catch (failure: Throwable) { retain(failure) }
                        try {
                            withTimeout(OWNER_CLEANUP_MILLIS) { ownedFixture?.finish() }
                        } catch (failure: Throwable) { retain(failure) }
                        try {
                            withTimeout(SCENARIO_CLEANUP_MILLIS) { launchedScenario?.close() }
                        } catch (failure: Throwable) { retain(failure) }
                        cleanupFailure?.let { cleanup ->
                            val earlier = primary
                            if (earlier == null) throw cleanup
                            if (earlier !== cleanup) earlier.addSuppressed(cleanup)
                        }
                    }
                }
            }
        }
    }

    // Per-selector cooperative allowance: 180s body + 10/20/15s cleanup = 225s.
    // A future collector reserves a further 60s for caller/preservation restoration
    // (285s combined, below a 300s window). Blocking framework/OS I/O is NOT hard-preempted
    // by withTimeout; any unobserved closure remains failure/unknown, never a fabricated PASS.
    private companion object {
        const val BODY_TIMEOUT_MILLIS = 180_000L
        const val HOST_CLEANUP_MILLIS = 10_000L
        const val OWNER_CLEANUP_MILLIS = 20_000L
        const val SCENARIO_CLEANUP_MILLIS = 15_000L
    }

    private enum class Cut { INTENT_DIRECTORY, PAYLOAD_FILE, RESULT_DIRECTORY }

    private class Owned(val owner: MarkdownEditResultOwner, val token: Any,
        val models: ViewModelStore, val closed: CompletableDeferred<Unit>, val closes: AtomicInteger)

    private class Fixture(val cut: Cut) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        // Owned TEST-package cache only. No normal target filesDir, catalogue or user document.
        private val sandbox = File(instrumentation.context.cacheDir,
            "publication-failure-${cut.name}-${UUID.randomUUID()}").apply { check(mkdir()) }
        private val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir(): File = File(sandbox, "application-files").apply { check(isDirectory || mkdirs()) }
        }
        private val application = object : Application() { init { attachBaseContext(context) } }
        private val requests = File(sandbox, "requests")
        val original = "# Owned recovery\nOriginal beta.\n"
        val edited = original.replace("beta", "amber")
        private val codec = MarkdownSourceCodec(true, MarkdownNewline.CRLF)
        private val input = codec.encode(original)
        val encodedEdited = codec.encode(edited)
        val binding = Records.bind(Records.Caller(12001, "fixture.caller"),
            "fixture.caller.EditActivity", Wire.parseRequest(mapOf(
                "version" to Wire.VERSION, "requestId" to UUID.randomUUID().toString(),
                "sourceToken" to UUID.randomUUID().toString(), "inputSha256" to MarkdownSourceCodec.hash(input),
                "inputBytes" to input.size.toLong(), "displayName" to "Owned publication recovery.md",
                "maxResultBytes" to Wire.PROVIDER_MAX_BYTES, "encoding" to "UTF-8", "bom" to true,
                "newline" to MarkdownNewline.CRLF.name), "content://fixture.caller/input.md"))
        val armed = AtomicBoolean()
        val injections = AtomicInteger()
        val opens = AtomicInteger()
        val inputReads = AtomicInteger()
        val failure = IOException("Owned one-shot ${cut.name} sync failure")
        private val owners = mutableListOf<Owned>()

        private fun sync(directory: File) = FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        private fun cutIf(condition: Boolean) {
            if (condition && armed.get() && injections.compareAndSet(0, 1)) throw failure
        }

        suspend fun start(recovery: Boolean): Owned = withContext(Dispatchers.Main) {
            val closed = CompletableDeferred<Unit>()
            val closes = AtomicInteger()
            val io = if (recovery) MarkdownEditTransferIo(requests) else MarkdownEditTransferIo(requests,
                syncFile = { file, output ->
                    cutIf(cut == Cut.PAYLOAD_FILE && file.name == "edited.md.pending")
                    output.fd.sync()
                }, syncDirectory = { directory ->
                    val intentOnly = File(directory, "result.record.pending").isFile &&
                        !File(directory, "result.record").exists() && !File(directory, "edited.md").exists() &&
                        !File(directory, "edited.md.pending").exists()
                    cutIf(cut == Cut.INTENT_DIRECTORY && intentOnly ||
                        cut == Cut.RESULT_DIRECTORY && File(directory, "result.record").isFile)
                    sync(directory)
                })
            val owner = MarkdownEditResultOwner(application) { incoming, _ ->
                opens.incrementAndGet()
                val acquired = io.open(incoming) {
                    check(!recovery) { "Explicit recovery attempted to reopen the old input provider" }
                    inputReads.incrementAndGet()
                    input.inputStream()
                }
                io.Session(File(requests, incoming.request.identity.requestId), {
                    acquired.close()
                    check(closes.incrementAndGet() == 1) { "Session lease closed twice" }
                    closed.complete(Unit)
                }, incoming, acquired.source, acquired.draftStore, acquired.draft)
            }
            val models = ViewModelStore().apply { put("owned-publication", owner) }
            val token = owner.attach()
            Owned(owner, token, models, closed, closes).also {
                owners += it
                assertTrue(owner.admit(token, binding))
            }
        }

        fun file(name: String) = File(File(requests, binding.request.identity.requestId), name)

        suspend fun assertRetainedCheckpoint(snapshot: MarkdownEditResultSnapshot) = withContext(Dispatchers.IO) {
            assertArrayEquals(input, file("input.md").readBytes())
            val checkpoint = MarkdownDraftStore(file("drafts")).load(snapshot.draftId)
            assertEquals(snapshot.revision, checkpoint.revision)
            assertEquals(snapshot.source, checkpoint.source)
            assertEquals(snapshot.codec, checkpoint.codec)
            assertEquals(snapshot.text, checkpoint.text)
            assertArrayEquals(encodedEdited, checkpoint.codec.encode(checkpoint.text))
        }

        suspend fun finish() {
            withContext(Dispatchers.Main) { owners.forEach { it.models.clear() } }
            for (owned in owners) withTimeout(20_000) { owned.closed.await() }
            // Retain only this small owned fixture for inspection. Never delete unknown/user data.
        }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private suspend fun awaitMain(condition: () -> Boolean) {
        withTimeout(20_000) {
            while (true) {
                var ready = false
                onMain { ready = condition() }
                if (ready) return@withTimeout
                // Cooperate with the enclosing per-selector deadline between UI observations.
                delay(25)
            }
        }
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(descendants(root.getChildAt(index)))
    }
}
