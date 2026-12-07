package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.ImageView
import android.text.Spannable
import android.text.Selection
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.editing.MarkdownCopyState
import app.smallthingz.alldoc.editing.MarkdownEditSource
import app.smallthingz.alldoc.editing.MarkdownOwnedImportAdmission
import app.smallthingz.alldoc.editing.MarkdownDraftStore
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.TextPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ThemeSettings
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeChip
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontWeight
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.unit.Density
import smallthingz.ui.unit.sp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MarkdownEditModelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun button(root: View, label: String): View? {
        if (root is NativeMaterialButtonView && (root.contentDescription?.toString() == label || root.label.getText() == label)) return root
        if (root is NativeChip && root.text.toString() == label && label in listOf("Edit", "Source", "Preview") &&
            root.accessibilityClassName == "android.widget.Button") return root
        if (root is ViewGroup) for (index in 0 until root.childCount)
            button(root.getChildAt(index), label)?.let { return it }
        return null
    }
    private fun modeChoice(root: View, label: String, selected: Boolean, enabled: Boolean): NativeChip {
        val choice = requireNotNull(button(root, label)) as NativeChip
        assertEquals(selected, choice.isSelected)
        assertEquals(enabled, choice.isEnabled)
        assertFalse(choice.isChecked)
        val node = choice.createAccessibilityNodeInfo()
        try {
            assertEquals("android.widget.Button", node.className)
            assertEquals(selected, node.isSelected)
            assertEquals(enabled, node.isEnabled)
            assertFalse(node.isCheckable)
            assertFalse(node.isChecked)
        } finally { node.recycle() }
        if (!enabled) {
            assertFalse(choice.performClick())
            assertFalse(choice.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        return choice
    }
    private fun editor(root: View): NativeTextField? {
        if (root is NativeTextField) return root
        if (root is ViewGroup) for (index in 0 until root.childCount)
            editor(root.getChildAt(index))?.let { return it }
        return null
    }

    private inner class Fixture : Closeable {
        private val base = instrumentation.targetContext
        val root = File(base.cacheDir, "markdown-model-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
        private val context = object : ContextWrapper(base) { override fun getFilesDir(): File = root }
        private val application = object : Application() { init { attachBaseContext(context) } }
        private var owner: ViewModelStore? = null
        lateinit var model: MarkdownEditModel
        init { start() }
        private fun start() = main {
            model = MarkdownEditModel(application)
            owner = ViewModelStore().also { it.put("editor", model) }
        }
        fun await(condition: (MarkdownEditState) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition(model.state.value)) return
                SystemClock.sleep(25)
            }
            error("Editor did not settle: ${model.state.value.error}")
        }
        fun flush() = runBlocking { withContext(Dispatchers.Main) { assertTrue(model.flushForLeave()) } }
        fun prepare(id: String) = runBlocking { withContext(Dispatchers.Main) { requireNotNull(model.prepareSaveCopy(id)) } }
        fun pickerResult(token: String) {
            var task: Job? = null
            main {
                model.acceptSaveCopy(token, null)
                task = MarkdownEditModel::class.java.getDeclaredField("output").apply { isAccessible = true }.get(model) as Job?
            }
            runBlocking { task?.join() }
        }
        fun restart() { stop(); start() }
        fun clearOwner(): List<Job> {
            val tasks = mutableListOf<Job>()
            main {
                tasks += requireNotNull(model.viewModelScope.coroutineContext[Job])
                checkpointOwner(model)?.let(tasks::add)
                owner?.clear(); owner = null
                checkpointOwner(model)?.let(tasks::add)
            }
            return tasks.distinct()
        }
        private fun stop() {
            val tasks = clearOwner()
            runBlocking { withTimeout(20_000) { tasks.forEach { it.join() } } }
        }
        override fun close() { stop(); check(root.deleteRecursively()) }
    }

    private fun recordHashes(root: File): Map<String, String> = root.listFiles().orEmpty()
        .filter { it.isFile }.associate { it.name to MarkdownSourceCodec.hash(it.readBytes()) }

    private fun storeMutex(model: MarkdownEditModel) = MarkdownEditModel::class.java
        .getDeclaredField("storeMutex").apply { isAccessible = true }.get(model) as Mutex

    private fun checkpointOwner(model: MarkdownEditModel) = MarkdownEditModel::class.java
        .getDeclaredField("checkpointOwner").apply { isAccessible = true }.get(model) as Job?

    @Test fun strictRecoveryMemoryFailureKeepsDirtyTextAndPendingCopyUntilExplicitRetry() =
        recoveryMemoryFailure(RecoveryMemoryFailure.STRICT)

    @Test fun diagnosticFormattingMemoryFailureDoesNotStartFallbackInspection() =
        recoveryMemoryFailure(RecoveryMemoryFailure.DIAGNOSTIC)

    @Test fun fallbackInspectionMemoryFailureKeepsDirtyTextAndPendingCopyUntilExplicitRetry() =
        recoveryMemoryFailure(RecoveryMemoryFailure.INSPECTION)

    @Test fun cancelledRecoveryDoesNotPublishALaterMemoryFailureAsSuccessfulHydration() =
        recoveryMemoryFailure(RecoveryMemoryFailure.STRICT, cancelOwner = true)

    private enum class RecoveryMemoryFailure { STRICT, DIAGNOSTIC, INSPECTION }

    private fun recoveryMemoryFailure(phase: RecoveryMemoryFailure, cancelOwner: Boolean = false) {
        Fixture().use { fixture ->
            val bytes = "# Saved before recovery\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "memory.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val id = requireNotNull(fixture.model.state.value.draft).id
            fixture.prepare(id)
            val before = fixture.model.state.value
            val pending = requireNotNull(before.pendingCopy)
            val directory = File(fixture.root, "markdown-drafts")
            val storeField = MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
            val original = storeField.get(fixture.model) as MarkdownDraftStore
            val checkpointMutex = MarkdownEditModel::class.java.getDeclaredField("checkpointMutex")
                .apply { isAccessible = true }.get(fixture.model) as Mutex
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val inspections = java.util.concurrent.atomic.AtomicInteger()
            // A unique, pre-created root reaches the existing first parent-sync hook before recovery.
            val injectedRoot = if (phase == RecoveryMemoryFailure.INSPECTION) directory else
                File(fixture.root, "recovery-memory-${UUID.randomUUID()}").apply { check(mkdirs()) }
            val injected = MarkdownDraftStore(injectedRoot, syncDirectory = {
                if (phase != RecoveryMemoryFailure.INSPECTION) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Synthetic recovery gate was not released" }
                    if (phase == RecoveryMemoryFailure.DIAGNOSTIC) {
                        throw object : java.io.IOException("synthetic strict recovery failure") {
                            override fun printStackTrace(writer: java.io.PrintWriter) {
                                throw OutOfMemoryError("synthetic diagnostic formatting failure")
                            }
                        }
                    }
                    throw OutOfMemoryError("synthetic strict recovery failure")
                }
            }, inspectionEntries = { _, checkCancelled ->
                checkCancelled()
                inspections.incrementAndGet()
                if (phase == RecoveryMemoryFailure.INSPECTION) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Synthetic inspection gate was not released" }
                    checkCancelled()
                    throw OutOfMemoryError("synthetic inspection failure")
                }
                emptyList()
            })
            var corrupt: File? = null
            lateinit var recovery: Job
            runBlocking { checkpointMutex.lock() }
            try {
                if (phase == RecoveryMemoryFailure.INSPECTION)
                    corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("synthetic invalid record") }
                main {
                    fixture.model.updateText("local text retained during recovery\n")
                    storeField.set(fixture.model, injected)
                    val scope = requireNotNull(fixture.model.viewModelScope.coroutineContext[Job])
                    val previous = scope.children.toSet()
                    fixture.model.retryRecovery()
                    recovery = scope.children.single { it !in previous }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                if (cancelOwner) main { recovery.cancel() }
                release.countDown()
                runBlocking { withTimeout(20_000) { recovery.join() } }
                val failed = fixture.model.state.value
                assertFalse(failed.recoveryChecking)
                assertFalse(failed.writesReady)
                assertSame(before.draft, failed.draft)
                assertEquals("local text retained during recovery\n", failed.text)
                assertTrue(failed.dirty)
                assertSame(pending, failed.pendingCopy)
                assertEquals(before.editorAdmission, failed.editorAdmission)
                assertEquals(if (phase == RecoveryMemoryFailure.INSPECTION) 1 else 0, inspections.get())
                if (cancelOwner) {
                    assertTrue(recovery.isCancelled)
                    assertEquals(before.recoveryError, failed.recoveryError)
                    assertEquals(before.hydrated, failed.hydrated)
                    assertEquals(before.draftsUnavailable, failed.draftsUnavailable)
                } else {
                    assertFalse(recovery.isCancelled)
                    assertTrue(failed.hydrated)
                    assertTrue(failed.draftsUnavailable)
                    assertTrue(failed.recoveryError?.startsWith("Not enough memory to load saved drafts.") == true)
                    assertNull(failed.recoveryInspection)
                }
                runBlocking { withContext(Dispatchers.Main) { assertNull(fixture.model.prepareSaveCopy(id)) } }
                corrupt?.let { check(it.delete()) }; corrupt = null
                main { storeField.set(fixture.model, original); fixture.model.retryRecovery() }
                fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
                val recovered = fixture.model.state.value
                assertNull(recovered.recoveryError)
                assertSame(before.draft, recovered.draft)
                assertEquals("local text retained during recovery\n", recovered.text)
                assertTrue(recovered.dirty)
                assertEquals(pending.requestId, recovered.pendingCopy?.requestId)
                assertEquals(pending.revision, recovered.pendingCopy?.revision)
                assertArrayEquals(pending.bytes, requireNotNull(recovered.pendingCopy).bytes)
            } finally {
                release.countDown()
                main { storeField.set(fixture.model, original) }
                corrupt?.let { check(it.delete()) }
                checkpointMutex.unlock()
            }
        }
    }

    @Test fun partialCatalogRemainsReadOnlyAndRetainsTheExactReturnedPickerUntilStrictRecovery() {
        Fixture().use { fixture ->
            val bytes = "# Recoverable\n\nsource text\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "recover.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val draft = requireNotNull(fixture.model.state.value.draft)
            val launch = fixture.prepare(draft.id)
            val directory = File(fixture.root, "markdown-drafts")
            val corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("not a checkpoint") }
            main { fixture.model.retryRecovery() }
            fixture.await { it.hydrated && !it.recoveryChecking && !it.writesReady }
            val pin = requireNotNull(fixture.model.state.value.recoveryInspection).drafts.single()
            val before = recordHashes(directory)
            var acquired = false
            val returned = Uri.parse("content://fixture.invalid/document/never-opened")
            main {
                fixture.model.begin { acquired = true; error("Source acquisition is forbidden while ownership is unknown") }
                fixture.model.updateText("must not replace current text")
                fixture.model.requestCheckpoint()
                fixture.model.acceptSaveCopy(launch.requestId, returned)
                fixture.model.cancelPendingPicker(launch.requestId, "Must not consume this returned result")
                fixture.model.acknowledgeUncertain(launch.requestId)
                fixture.model.openInspectedDraft(pin)
            }
            fixture.await { it.recoveryDraft != null && !it.loading }
            runBlocking { withContext(Dispatchers.Main) { assertNull(fixture.model.prepareSaveCopy(draft.id)) } }
            assertFalse(acquired)
            assertEquals(String(bytes), fixture.model.state.value.text)
            assertEquals(String(bytes), fixture.model.state.value.recoveryDraft?.text)
            assertTrue(fixture.model.state.value.readOnly)
            assertEquals(launch.requestId, fixture.model.state.value.pendingCopy?.requestId)
            assertEquals(returned, fixture.model.state.value.returnedPicker?.destination)
            main { fixture.model.acceptSaveCopy(launch.requestId, null) }
            assertEquals(returned, fixture.model.state.value.returnedPicker?.destination)
            assertFalse(fixture.model.state.value.writingCopy)
            assertEquals(before, recordHashes(directory))
            main { fixture.model.showPreview(true) }
            fixture.await { it.preview != null && !it.previewLoading }
            assertTrue(requireNotNull(fixture.model.state.value.preview).plainText.contains("Recoverable"))
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        assertEquals(View.VISIBLE, requireNotNull(button(route.view, "Retry recovery")).visibility)
                        assertFalse(requireNotNull(button(route.view, "Save copy")).isEnabled)
                        assertEquals(View.GONE, requireNotNull(editor(route.view)).visibility)
                        modeChoice(route.view, "Preview", selected = true, enabled = false)
                        modeChoice(route.view, "Source", selected = false, enabled = true).performClick()
                        route.bind(true)
                        modeChoice(route.view, "Source", selected = true, enabled = false)
                        modeChoice(route.view, "Preview", selected = false, enabled = true)
                        val source = NativeReaderEditRoute::class.java.getDeclaredField("preview")
                            .apply { isAccessible = true }.get(route) as NativeReaderTextView
                        assertTrue(source.isEnabled)
                        assertEquals(View.VISIBLE, source.visibility)
                        val selection = NativeReaderTextView::class.java.getDeclaredField("selection")
                            .apply { isAccessible = true }.get(source) as NativeTextSelection
                        assertTrue(NativeTextSelection::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.getBoolean(selection))
                        NativeTextSelection::class.java.getDeclaredMethod("setSelection", Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(selection, 0, 6)
                        assertTrue(selection.hasSelection()) // No clipboard action is performed.
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
            assertTrue(corrupt.delete()) // Only the synthetic corrupt fixture is removed.
            main { fixture.model.retryRecovery() }
            fixture.await { it.writesReady && !it.recoveryChecking }
            // Strict recovery restores authority, but an inspected snapshot is still not a writable draft.
            assertTrue(fixture.model.state.value.readOnly)
            assertEquals(returned, fixture.model.state.value.returnedPicker?.destination)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, fixture.model.state.value.pendingCopy?.state)
            assertFalse(fixture.model.state.value.writingCopy)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, MarkdownDraftStore(directory).pendingCopy()?.state)
        }
    }

    @Test fun dirtyTextAndSelectedSnapshotSurviveFailedInspectionAndStaleOpenCompletion() {
        Fixture().use { fixture ->
            val bytes = "saved first\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "first.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val directory = File(fixture.root, "markdown-drafts")
            val store = MarkdownDraftStore(directory)
            val secondBytes = "saved second\n".toByteArray()
            val second = store.create(MarkdownEditSource(secondBytes, "second.md", MarkdownSourceCodec.hash(secondBytes)))
            val corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("bad") }
            main {
                fixture.model.updateText("unsaved current buffer\n")
                fixture.model.retryRecovery()
            }
            fixture.await { !it.writesReady && !it.recoveryChecking }
            assertTrue(fixture.model.state.value.dirty)
            val admission = fixture.model.state.value.editorAdmission
            val localId = requireNotNull(fixture.model.state.value.draft).id
            main {
                fixture.model.retainEditorCommit(localId, admission, "unsaved current buffer\nlast accepted input")
                fixture.model.retainEditorCommit(localId, admission - 1, "stale editor must not replace text")
                fixture.model.updateText("new edits remain denied")
            }
            assertEquals("unsaved current buffer\nlast accepted input", fixture.model.state.value.text)
            val pins = requireNotNull(fixture.model.state.value.recoveryInspection).drafts
            val secondPin = pins.single { it.id == second.id }
            val firstPin = pins.single { it.id != second.id }
            main { fixture.model.openInspectedDraft(firstPin) }
            fixture.await { it.recoveryDraft?.pin == firstPin && !it.loading }
            val firstSnapshot = fixture.model.state.value.recoveryDraft
            main {
                fixture.model.showPreview(true)
                assertTrue(fixture.model.state.value.previewLoading)
                fixture.model.retainEditorCommit(localId, admission, "unsaved current buffer\nlast accepted input\nfinal IME commit")
            }
            fixture.await { !it.previewLoading && it.preview != null }
            assertTrue(requireNotNull(fixture.model.state.value.preview).plainText.contains("saved first"))
            assertSame(firstSnapshot, fixture.model.state.value.recoveryDraft)
            val inspectedPreviewPosition = TextPosition(offset = 3, fraction = .25f, zoom = 1.5f)
            val inspectedSourcePosition = TextPosition(offset = 1, zoom = .75f)
            main {
                val lease = requireNotNull(fixture.model.bindTextViewport(fixture.model.state.value.previewKey,
                    MarkdownTextViewportKind.PREVIEW))
                fixture.model.rememberTextViewport(lease, inspectedPreviewPosition)
                fixture.model.retainEditorCommit(localId, admission, "unsaved current buffer\nlast accepted input\nfinal IME commit\nstill retained")
                assertEquals(inspectedPreviewPosition, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW))
                fixture.model.showPreview(false)
                val sourceLease = requireNotNull(fixture.model.bindTextViewport(fixture.model.state.value.previewKey,
                    MarkdownTextViewportKind.SOURCE))
                assertEquals(TextPosition(), fixture.model.textViewportPosition(MarkdownTextViewportKind.SOURCE))
                fixture.model.rememberTextViewport(sourceLease, inspectedSourcePosition)
                fixture.model.rememberTextViewport(lease, TextPosition())
                fixture.model.showPreview(true)
                assertNull(fixture.model.bindTextViewport(fixture.model.state.value.previewKey, MarkdownTextViewportKind.PREVIEW))
                assertEquals(inspectedPreviewPosition, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW))
            }
            fixture.await { !it.previewLoading && it.preview != null }
            main {
                fixture.model.showPreview(false)
                assertEquals(inspectedSourcePosition, fixture.model.textViewportPosition(MarkdownTextViewportKind.SOURCE))
            }
            val secondFile = File(directory, "${second.id}.draft")
            val originalRecord = secondFile.readBytes()
            secondFile.writeBytes(originalRecord + byteArrayOf(0))
            main { fixture.model.openInspectedDraft(secondPin) }
            fixture.await { !it.loading && it.error != null }
            assertSame(firstSnapshot, fixture.model.state.value.recoveryDraft)
            assertEquals("unsaved current buffer\nlast accepted input\nfinal IME commit\nstill retained", fixture.model.state.value.text)
            secondFile.writeBytes(originalRecord) // Restore only this synthetic record.
            val mutex = storeMutex(fixture.model)
            runBlocking { mutex.lock() }
            try {
                main {
                    fixture.model.openInspectedDraft(secondPin)
                    fixture.model.showRetainedText() // Retires the queued selection without discarding local text.
                }
            } finally { mutex.unlock() }
            instrumentation.waitForIdleSync()
            fixture.await { !it.loading }
            assertNull(fixture.model.state.value.recoveryDraft)
            assertEquals("unsaved current buffer\nlast accepted input\nfinal IME commit\nstill retained", fixture.model.state.value.displayedText)
            runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.flushForLeave()) } }
            assertNull(runBlocking { withContext(Dispatchers.Main) { fixture.model.prepareReloadSavedDraft() } })
            assertTrue(corrupt.delete())
            main { fixture.model.retryRecovery() }
            fixture.await { it.writesReady && !it.recoveryChecking }
            fixture.flush()
            assertEquals("unsaved current buffer\nlast accepted input\nfinal IME commit\nstill retained", store.load(firstPin.id).text)
        }
    }

    @Test fun retiredInspectionLeavesTheMutexQueueWithoutReadingOrReplacingCurrentText() {
        Fixture().use { fixture ->
            val bytes = "# Saved source\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "cancel.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val directory = File(fixture.root, "markdown-drafts")
            File(directory, "${UUID.randomUUID()}.draft").writeText("synthetic corrupt peer")
            main { fixture.model.retryRecovery() }
            fixture.await { !it.writesReady && !it.recoveryChecking }
            val pin = requireNotNull(fixture.model.state.value.recoveryInspection).drafts.single()
            val before = recordHashes(directory)
            val previousError = fixture.model.state.value.error
            val previousRecoveryError = fixture.model.state.value.recoveryError
            val mutex = storeMutex(fixture.model)
            runBlocking { mutex.lock() }
            try {
                lateinit var inspection: Job
                main {
                    fixture.model.openInspectedDraft(pin)
                    inspection = MarkdownEditModel::class.java.getDeclaredField("inspectedDraftWork")
                        .apply { isAccessible = true }.get(fixture.model) as Job
                    assertTrue(inspection.isActive)
                    fixture.model.showRetainedText()
                }
                // Completion while the lock is still held proves the old read left the queue.
                // The prior NonCancellable stored() path cannot meet this condition.
                runBlocking { withTimeout(2_000) { inspection.join() } }
                assertTrue(inspection.isCancelled)
                assertTrue(mutex.isLocked)
                assertFalse(fixture.model.state.value.loading)
                assertNull(fixture.model.state.value.recoveryDraft)
                assertEquals(String(bytes), fixture.model.state.value.text)
                assertEquals(previousError, fixture.model.state.value.error)
                assertEquals(previousRecoveryError, fixture.model.state.value.recoveryError)
                assertEquals(before, recordHashes(directory))
            } finally { mutex.unlock() }
        }
    }

    @Test fun cancellingFallbackInspectionRetainsTheIndependentCheckpointFailure() {
        Fixture().use { fixture ->
            val bytes = "saved text\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "failed-write.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val directory = File(fixture.root, "markdown-drafts")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val injected = MarkdownDraftStore(directory, inspectionEntries = { root, checkCancelled ->
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "Synthetic inspection gate was not released" }
                checkCancelled()
                requireNotNull(root.listFiles()).toList()
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
                    .set(fixture.model, injected)
            }
            val corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("synthetic invalid record") }
            val before = recordHashes(directory)
            val completion = AtomicReference<Throwable?>()
            lateinit var checkpoint: Job
            try {
                main {
                    fixture.model.updateText("retained local changes\n")
                    fixture.model.requestCheckpoint()
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                main {
                    checkpoint = MarkdownEditModel::class.java.getDeclaredField("checkpoint")
                        .apply { isAccessible = true }.get(fixture.model) as Job
                    checkpoint.invokeOnCompletion { completion.set(it) }
                    fixture.model.requestCheckpoint() // Cancels obsolete inspection; recovery denies a new write.
                }
            } finally { release.countDown() }
            runBlocking { withTimeout(2_000) { checkpoint.join() } }
            val cancelled = requireNotNull(completion.get())
            assertTrue(cancelled is CancellationException)
            assertFalse(fixture.model.state.value.checkpointing)
            assertFalse(fixture.model.state.value.recoveryChecking)
            assertFalse(fixture.model.state.value.writesReady)
            assertEquals("retained local changes\n", fixture.model.state.value.text)
            val failed = requireNotNull(MarkdownEditModel::class.java.getDeclaredField("failedCheckpoint")
                .apply { isAccessible = true }.get(fixture.model))
            val originalFailure = failed.javaClass.getDeclaredField("observedFailure")
                .apply { isAccessible = true }.get(failed)
            assertTrue(originalFailure is java.io.IOException)
            assertEquals(before, recordHashes(directory))
            assertTrue(corrupt.delete()) // The synthetic damaged peer is the only removed record.
            main { fixture.model.retryRecovery() }
            fixture.await { it.writesReady && !it.recoveryChecking }
            fixture.flush()
            assertEquals("retained local changes\n", requireNotNull(fixture.model.state.value.draft).text)
        }
    }

    @Test fun queuedCheckpointAndCopyPreparationRecheckAuthorityAfterTheStoreMutex() {
        Fixture().use { fixture ->
            val bytes = "saved\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "queue.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val directory = File(fixture.root, "markdown-drafts")
            val draft = requireNotNull(fixture.model.state.value.draft)
            val mutex = storeMutex(fixture.model)
            runBlocking { mutex.lock() }
            val corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("bad") }
            try {
                main {
                    fixture.model.updateText("queued edit\n")
                    fixture.model.requestCheckpoint()
                }
                fixture.await { it.checkpointing }
                main { fixture.model.retryRecovery() }
                assertFalse(fixture.model.state.value.writesReady)
            } finally { mutex.unlock() }
            fixture.await { !it.recoveryChecking && !it.checkpointing }
            assertEquals("queued edit\n", fixture.model.state.value.text)
            assertEquals("saved\n", requireNotNull(fixture.model.state.value.recoveryInspection).drafts
                .single().let { MarkdownDraftStore(directory).readInspectedDraft(it).text })
            assertTrue(corrupt.delete())
            main { fixture.model.retryRecovery() }
            fixture.await { it.writesReady && !it.recoveryChecking }
            fixture.flush()
            runBlocking {
                mutex.lock()
                val prepared = async(Dispatchers.Main) { fixture.model.prepareSaveCopy(draft.id) }
                try {
                    fixture.await { it.preparingCopy }
                    main { fixture.model.retryRecovery() }
                } finally { mutex.unlock() }
                assertNull(prepared.await())
            }
            fixture.await { it.writesReady && !it.recoveryChecking }
            assertNull(MarkdownDraftStore(directory).pendingCopy())
        }
    }

    @Test fun unresolvedTerminalReceiptBlocksAnotherCopyAfterCatalogRefresh() {
        listOf(false, true).forEach { failBeforeReplacement -> Fixture().use { fixture ->
            val bytes = "# Receipt ownership\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "receipt.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val draftId = requireNotNull(fixture.model.state.value.draft).id
            val directory = File(fixture.root, "markdown-drafts")
            val failNextSync = java.util.concurrent.atomic.AtomicBoolean(false)
            val replacements = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                replacements.incrementAndGet()
                if (failBeforeReplacement && failNextSync.compareAndSet(true, false))
                    throw java.io.IOException("Synthetic terminal replacement failure")
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }, syncDirectory = {
                if (!failBeforeReplacement && failNextSync.compareAndSet(true, false))
                    throw java.io.IOException("Synthetic terminal directory-sync failure")
            })
            main { MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected) }
            val first = fixture.prepare(draftId)
            failNextSync.set(true)
            fixture.pickerResult(first.requestId) // A cancelled picker never opens an output destination.
            assertTrue(fixture.model.state.value.copyReceiptPending)
            val destination = Uri.parse("content://fixture.invalid/document/receipt-must-settle-first")
            val beforeRepeat = recordHashes(directory)
            val replacementsBeforeRepeat = replacements.get()
            main {
                fixture.model.acceptSaveCopy(first.requestId, destination)
                fixture.model.resumeReturnedPicker()
                assertNull(MarkdownEditModel::class.java.getDeclaredField("output")
                    .apply { isAccessible = true }.get(fixture.model))
            }
            val retainedResult = requireNotNull(fixture.model.state.value.returnedPicker)
            assertEquals(destination, retainedResult.destination)
            assertEquals(beforeRepeat, recordHashes(directory))
            assertEquals(replacementsBeforeRepeat, replacements.get())
            main { fixture.model.showDrafts() }
            fixture.await { it.writesReady && !it.recoveryChecking && it.draft == null }
            if (failBeforeReplacement) {
                assertEquals(first.requestId, fixture.model.state.value.pendingCopy?.requestId)
                assertEquals(MarkdownCopyState.AWAITING_PICKER, fixture.model.state.value.pendingCopy?.state)
            } else assertNull(fixture.model.state.value.pendingCopy)
            main { fixture.model.openDraft(draftId) }
            fixture.await { it.draft?.id == draftId && !it.loading }
            runBlocking { withContext(Dispatchers.Main) { assertNull(fixture.model.prepareSaveCopy(draftId)) } }
            assertEquals(first.requestId, injected.load(draftId).attempt?.requestId)
            main { fixture.model.retryCopyReceipt() }
            fixture.await { !it.copyReceiptPending }
            assertNull(fixture.model.state.value.pendingCopy)
            assertEquals(first.requestId, injected.load(draftId).attempt?.requestId)
            assertSame(retainedResult, fixture.model.state.value.returnedPicker)
            runBlocking { withContext(Dispatchers.Main) {
                assertNull(fixture.model.prepareSaveCopy(draftId))
                val retirement = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                assertTrue(fixture.model.retireReturnedPicker(retirement))
            } }
            val second = fixture.prepare(draftId)
            assertTrue(second.requestId != first.requestId)
            assertEquals(second.requestId, injected.pendingCopy()?.requestId)
        } }
    }

    @Test fun lateReturnedResultAfterAcceptedCancellationRequiresExactExplicitRetirement() {
        Fixture().use { fixture ->
            val bytes = "# Returned result\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "returned.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val draftId = requireNotNull(fixture.model.state.value.draft).id
            val directory = File(fixture.root, "markdown-drafts")
            val first = fixture.prepare(draftId)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockNextMove = java.util.concurrent.atomic.AtomicBoolean(true)
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (blockNextMove.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Synthetic cancellation gate was not released" }
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            main { MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected) }
            val returned = Uri.parse("content://fixture.invalid/document/untouched")
            var output: Job? = null
            try {
                main { fixture.model.cancelPendingPicker(first.requestId, "Stopped waiting") }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                main {
                    fixture.model.acceptSaveCopy(first.requestId, returned)
                    output = MarkdownEditModel::class.java.getDeclaredField("output").apply { isAccessible = true }.get(fixture.model) as Job?
                }
            } finally { release.countDown() }
            runBlocking { output?.join() }
            fixture.await { it.pendingCopy == null }
            val held = requireNotNull(fixture.model.state.value.returnedPicker)
            assertEquals(returned, held.destination)
            assertFalse(fixture.model.state.value.copyReceiptPending)
            assertEquals(MarkdownCopyState.CANCELLED, injected.load(draftId).attempt?.state)
            runBlocking { withContext(Dispatchers.Main) { assertNull(fixture.model.prepareSaveCopy(draftId)) } }
            lateinit var cancelled: MarkdownRetirePickerRequest
            main {
                cancelled = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                fixture.model.cancelReturnedPickerRetirement(cancelled)
            }
            runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.retireReturnedPicker(cancelled)) } }
            assertSame(held, fixture.model.state.value.returnedPicker)
            lateinit var stale: MarkdownRetirePickerRequest
            main {
                stale = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                fixture.model.showDrafts()
            }
            fixture.await { !it.recoveryChecking && it.writesReady && it.draft == null }
            runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.retireReturnedPicker(stale)) } }
            assertSame(held, fixture.model.state.value.returnedPicker)
            main { fixture.model.openDraft(draftId) }
            fixture.await { it.draft?.id == draftId && !it.loading }
            val admittedBase = requireNotNull(fixture.model.state.value.draft)
            val checkpointMutex = MarkdownEditModel::class.java.getDeclaredField("checkpointMutex")
                .apply { isAccessible = true }.get(fixture.model) as Mutex
            runBlocking { checkpointMutex.lock() }
            var before: Map<String, String>
            try {
                main { fixture.model.updateText("# Unsaved local text\n") }
                injected.checkpoint(draftId, admittedBase.revision, "# Independent checkpoint\n")
                before = recordHashes(directory)
                runBlocking { withContext(Dispatchers.Main) {
                    val confirmed = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                    assertTrue(fixture.model.retireReturnedPicker(confirmed))
                } }
                val retainedBase = requireNotNull(fixture.model.state.value.draft)
                assertEquals(admittedBase.revision, retainedBase.revision)
                assertEquals(admittedBase.text, retainedBase.text)
                assertSame(admittedBase.source, retainedBase.source)
                assertSame(admittedBase.codec, retainedBase.codec)
                assertEquals("# Unsaved local text\n", fixture.model.state.value.text)
                assertEquals(before, recordHashes(directory))
            } finally { checkpointMutex.unlock() }
            assertNull(fixture.model.state.value.returnedPicker)
            assertEquals(first.requestId, fixture.model.state.value.retiredPickerResult?.requestId)
            assertEquals(returned, fixture.model.state.value.retiredPickerResult?.destination)
            assertEquals(MarkdownCopyState.CANCELLED, fixture.model.state.value.retiredPickerResult?.recordedState)
            runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.flushForLeave()) } }
            fixture.await { !it.checkpointing && !it.recoveryChecking && it.writesReady }
            assertTrue(fixture.model.state.value.canReloadSavedDraft)
            assertEquals("# Unsaved local text\n", fixture.model.state.value.text)
            assertEquals("# Independent checkpoint\n", injected.load(draftId).text)
            assertEquals(before, recordHashes(directory))
            runBlocking { withContext(Dispatchers.Main) {
                val reload = requireNotNull(fixture.model.prepareReloadSavedDraft())
                assertTrue(fixture.model.reloadSavedDraft(reload))
            } }
            assertTrue(fixture.prepare(draftId).requestId != first.requestId)
        }
    }

    @Test fun returnedResultCannotBeDismissedFromActiveOrMissingRequestEvidence() {
        Fixture().use { fixture ->
            val bytes = "# Active request\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "active.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady }
            val draftId = requireNotNull(fixture.model.state.value.draft).id
            val directory = File(fixture.root, "markdown-drafts")
            val first = fixture.prepare(draftId)
            val corrupt = File(directory, "${UUID.randomUUID()}.draft").apply { writeText("Synthetic unavailable peer") }
            main { fixture.model.retryRecovery() }
            fixture.await { !it.writesReady && !it.recoveryChecking }
            val destination = Uri.parse("content://fixture.invalid/document/held")
            main { fixture.model.acceptSaveCopy(first.requestId, destination) }
            val held = requireNotNull(fixture.model.state.value.returnedPicker)
            assertTrue(corrupt.delete())
            main { fixture.model.retryRecovery() }
            fixture.await { it.writesReady && !it.recoveryChecking }
            runBlocking { withContext(Dispatchers.Main) {
                val request = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                assertFalse(fixture.model.retireReturnedPicker(request))
            } }
            assertSame(held, fixture.model.state.value.returnedPicker)
            val store = MarkdownDraftStore(directory)
            assertEquals(first.requestId, store.pendingCopy()?.requestId)
            store.cancelPicker(first.requestId)
            store.beginCopy(draftId, requireNotNull(fixture.model.state.value.draft).revision)
            val before = recordHashes(directory)
            runBlocking { withContext(Dispatchers.Main) {
                val request = requireNotNull(fixture.model.prepareReturnedPickerRetirement())
                assertFalse(fixture.model.retireReturnedPicker(request))
                assertNull(fixture.model.prepareSaveCopy(draftId))
            } }
            assertSame(held, fixture.model.state.value.returnedPicker)
            assertEquals(before, recordHashes(directory))
            assertFalse(fixture.model.state.value.writingCopy)
        }
    }

    @Test fun fontHoldTracksEditorAdmissionAcrossPreviewPickerStopAndCompletedExit() {
        Fixture().use { fixture ->
            val originalText = "# Owned font interaction\n"
            val bytes = originalText.toByteArray()
            val sourceFile = File(fixture.root, "font-interaction-original.md").apply { writeBytes(bytes) }
            main { fixture.model.begin { MarkdownEditSource(bytes, sourceFile.name,
                MarkdownSourceCodec.hash(bytes), Uri.fromFile(sourceFile).toString()) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val draftId = requireNotNull(fixture.model.state.value.draft).id
            val firstAdmission = fixture.model.state.value.editorAdmission
            val edited = originalText + "\nCheckpoint before returning to Drafts.\n"
            val afterBack = edited + "\nCheckpoint before Back.\n"
            val backCompleted = CountDownLatch(1)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var route: NativeReaderEditRoute? = null
                var documentIdentity: Long? = 101L
                var requestedCopy: String? = null
                val events = mutableListOf<Triple<Any, Boolean, Long>>()
                val destroyedConfigurations = mutableListOf<Boolean>()
                var disposedRoutes = 0
                var disposeCurrent: () -> Unit = {}
                fun assertEvents(vararg expected: Pair<Boolean, Long>) {
                    assertEquals(expected.toList(), events.map { it.second to it.third })
                    events.firstOrNull()?.first?.let { owner -> events.forEach { assertSame(owner, it.first) } }
                }
                fun mount(activity: ReaderTestActivity) {
                    lateinit var created: NativeReaderEditRoute
                    created = NativeReaderEditRoute(activity, fixture.model,
                        onBack = {
                            // Model this Activity's completed host pop, never a replacement route's pop.
                            created.bind(false, retainedInStack = false)
                            backCompleted.countDown()
                        }, onSaveCopy = { requestedCopy = it }, appTheme = { AppTheme.SYSTEM },
                        fontDocumentIdentity = { documentIdentity },
                        onFontInteraction = { owner, held, identity ->
                            assertSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                            events.add(Triple(owner, held, identity))
                        })
                    var routeDisposed = false
                    val disposeOnce = {
                        if (!routeDisposed) {
                            routeDisposed = true
                            created.dispose()
                            disposedRoutes++
                            if (route === created) route = null
                        }
                    }
                    activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                        override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                            destroyedConfigurations.add(activity.isChangingConfigurations)
                            disposeOnce()
                        }
                    })
                    disposeCurrent = disposeOnce
                    route = created
                    activity.setContentView(created.view)
                    created.bind(true, retainedInStack = true)
                }
                try {
                    scenario.onActivity { activity ->
                        mount(activity)
                        assertEvents(true to 101L)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        val field = requireNotNull(editor(current.view))
                        assertTrue(field.requestFocusFromTouch())
                        field.clearFocus()
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L)
                        requireNotNull(button(current.view, "Preview")).performClick()
                    }
                    fixture.await { it.previewVisible && !it.previewLoading && it.preview != null }
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L)
                        val save = requireNotNull(button(current.view, "Save copy"))
                        assertTrue(save.isEnabled)
                        save.performClick()
                        assertEquals(draftId, requestedCopy)
                    }
                    val launch = fixture.prepare(draftId)
                    scenario.onActivity {
                        requireNotNull(route).bind(true, retainedInStack = true)
                        assertEquals(launch.requestId, fixture.model.state.value.pendingCopy?.requestId)
                        assertEvents(true to 101L)
                    }
                    lateinit var originalRoute: NativeReaderEditRoute
                    scenario.onActivity { originalRoute = requireNotNull(route) }
                    scenario.recreate()
                    scenario.onActivity { activity ->
                        assertEquals(listOf(true), destroyedConfigurations)
                        assertEquals(1, disposedRoutes)
                        assertNull(route)
                        assertEvents(true to 101L)
                        assertEquals(firstAdmission, fixture.model.state.value.editorAdmission)
                        assertEquals(launch.requestId, fixture.model.state.value.pendingCopy?.requestId)
                        mount(activity)
                        assertFalse("Recreation mounted a new view owner", originalRoute === route)
                        assertEvents(true to 101L)
                        assertTrue(fixture.model.state.value.previewVisible)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                    scenario.onActivity {
                        assertEvents(true to 101L)
                        requireNotNull(route).bind(false, retainedInStack = true)
                        assertEvents(true to 101L)
                    }
                    fixture.pickerResult(launch.requestId)
                    assertNull(fixture.model.state.value.pendingCopy)
                    assertEquals(MarkdownCopyState.CANCELLED, fixture.model.state.value.draft?.attempt?.state)
                    scenario.onActivity { assertEvents(true to 101L) }
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L)
                        requireNotNull(button(current.view, "Edit")).performClick()
                        current.bind(true, retainedInStack = true)
                        assertFalse(fixture.model.state.value.previewVisible)
                    }
                    fixture.flush()

                    // The existing owned-store gate distinguishes requested Drafts from completed departure.
                    val mutex = storeMutex(fixture.model)
                    runBlocking { mutex.lock() }
                    try {
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            requireNotNull(editor(current.view)).append("\nCheckpoint before returning to Drafts.\n")
                            assertEquals(edited, fixture.model.state.value.text)
                            fixture.model.requestCheckpoint()
                            requireNotNull(button(current.view, "Drafts")).performClick()
                        }
                        fixture.await { it.checkpointing }
                        scenario.onActivity {
                            requireNotNull(route).bind(true, retainedInStack = true)
                            assertEquals(draftId, fixture.model.state.value.draft?.id)
                            assertEvents(true to 101L)
                        }
                    } finally { mutex.unlock() }
                    fixture.await { it.draft == null && !it.loading && !it.checkpointing }
                    scenario.onActivity {
                        requireNotNull(route).bind(true, retainedInStack = true)
                        assertEvents(true to 101L, false to 101L)
                        fixture.model.openDraft(draftId)
                    }
                    fixture.await { it.draft?.id == draftId && it.editorAdmission > firstAdmission &&
                        !it.loading && it.writesReady && !it.recoveryChecking }
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L, false to 101L, true to 101L)
                        val admission = fixture.model.state.value.editorAdmission
                        documentIdentity = 202L
                        current.bind(true, retainedInStack = true)
                        current.bind(false, retainedInStack = true)
                        current.bind(true, retainedInStack = true)
                        assertEquals(admission, fixture.model.state.value.editorAdmission)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L)
                        current.bind(false, retainedInStack = false)
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L, true to 202L)
                    }
                    runBlocking { mutex.lock() }
                    try {
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            requireNotNull(editor(current.view)).append("\nCheckpoint before Back.\n")
                            assertEquals(afterBack, fixture.model.state.value.text)
                            fixture.model.requestCheckpoint()
                            assertTrue(current.handleBack())
                        }
                        fixture.await { it.checkpointing }
                        scenario.onActivity {
                            assertEquals("Back is still waiting for its accepted checkpoint", 1L, backCompleted.count)
                            assertEvents(true to 101L, false to 101L, true to 101L, false to 101L, true to 202L)
                        }
                    } finally { mutex.unlock() }
                    assertTrue("Ordinary Back must complete its checkpoint before the host pops the route",
                        backCompleted.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L, true to 202L, false to 202L)
                        documentIdentity = null
                        current.bind(true, retainedInStack = true)
                        documentIdentity = 202L
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L, true to 202L, false to 202L)
                        current.bind(false, retainedInStack = false)
                        current.bind(true, retainedInStack = true)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L,
                            true to 202L, false to 202L, true to 202L)
                        disposeCurrent()
                        assertNull(route)
                        assertEquals(2, disposedRoutes)
                        assertEvents(true to 101L, false to 101L, true to 101L, false to 101L,
                            true to 202L, false to 202L, true to 202L, false to 202L)
                    }
                    assertArrayEquals(bytes, sourceFile.readBytes())
                    assertEquals(afterBack, MarkdownDraftStore(File(fixture.root, "markdown-drafts")).load(draftId).text)
                } finally { scenario.onActivity { disposeCurrent() } }
            }
        }
    }

    @Test fun pinnedCopyKeepsItsBytesWhileNewEditsAndStalePickerResultsCannotConsumeIt() {
        Fixture().use { fixture ->
            val bytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "# Original\r\n".toByteArray()
            val original = bytes.copyOf()
            val sourceFile = File(fixture.root, "original.md").apply { writeBytes(bytes) }
            main { fixture.model.begin { MarkdownEditSource(bytes, "notes.md", MarkdownSourceCodec.hash(bytes), Uri.fromFile(sourceFile).toString()) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val id = requireNotNull(fixture.model.state.value.draft).id
            main { fixture.model.updateText("# First edit\n") }
            val launch = fixture.prepare(id)
            val pin = requireNotNull(fixture.model.state.value.pendingCopy)
            assertArrayEquals(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "# First edit\r\n".toByteArray(), pin.bytes)
            main { fixture.model.updateText("# Newer edit\n") }
            fixture.flush()
            fixture.pickerResult(UUID.randomUUID().toString())
            assertEquals(launch.requestId, fixture.model.state.value.pendingCopy?.requestId)
            assertEquals("# Newer edit\n", fixture.model.state.value.text)
            assertNull(fixture.model.state.value.draft?.lastCopiedRevision)
            assertArrayEquals(original, bytes)
            fixture.pickerResult(launch.requestId)
            assertNull(fixture.model.state.value.pendingCopy)
            assertEquals(MarkdownCopyState.CANCELLED, fixture.model.state.value.draft?.attempt?.state)
            assertArrayEquals(original, sourceFile.readBytes())
            assertTrue(sourceFile.delete()) // Synthetic fixture: recovery must not reopen its now-missing source.
            fixture.restart()
            main { fixture.model.openDraft(id) }
            fixture.await { it.draft?.id == id && !it.loading && it.writesReady && !it.recoveryChecking }
            assertEquals("# Newer edit\n", fixture.model.state.value.text)
            assertArrayEquals(original, bytes)
            main { fixture.model.showPreview(true) }
            fixture.await { !it.previewLoading && it.preview != null }
            assertTrue(requireNotNull(fixture.model.state.value.preview).plainText.contains("Newer edit"))
            assertNull(fixture.model.state.value.error)
        }
    }

    @Test fun restoredPickerKeepsTheExactTokenAndPinnedRevisionWithoutLaunchingOutput() {
        Fixture().use { fixture ->
            val bytes = "# Draft\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "draft.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val id = requireNotNull(fixture.model.state.value.draft).id
            val launch = fixture.prepare(id)
            fixture.restart()
            fixture.await { it.hydrated }
            val pending = fixture.model.state.value.pendingCopy
            assertNotNull(pending)
            assertEquals(launch.requestId, pending?.requestId)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, pending?.state)
            assertArrayEquals(bytes, pending?.bytes)
            assertTrue(fixture.model.state.value.hasRecoverableDrafts)
            assertTrue(!fixture.model.state.value.writingCopy)
            fixture.pickerResult(launch.requestId)
            assertNull(fixture.model.state.value.pendingCopy)
        }
    }

    @Test fun verifiedOwnedImportAmbiguityPreservesBothDraftsAndExplicitOpenRestoresEditedCopyPin() {
        awaitReaderArtworkTexture()
        Fixture().use { fixture ->
            val bytes = "# Owned QA fixture\n\nUndo anchor: amber.\n".toByteArray()
            val hash = MarkdownSourceCodec.hash(bytes)
            val name = "owned-qa-km01.md"
            // Synthetic URI identities have no provider; the loader supplies complete bytes once.
            val originalUri = "content://app.smallthingz.alldoc.test.original/qa-km01.md"
            val importUri = "content://app.smallthingz.alldoc.test.owned/qa-km01.md"
            main { fixture.model.begin { MarkdownEditSource(bytes, name, hash, originalUri, importUri) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val editedId = requireNotNull(fixture.model.state.value.draft).id
            val editedText = bytes.toString(Charsets.UTF_8) + "QAKM731\n"
            main { fixture.model.updateText(editedText) }
            val launch = fixture.prepare(editedId)
            val pin = requireNotNull(fixture.model.state.value.pendingCopy)
            val directory = File(fixture.root, "markdown-drafts")
            val alias = MarkdownDraftStore(directory).create(MarkdownEditSource(bytes, name, hash, importUri))
            assertFalse(editedId == alias.id)
            assertEquals(bytes.toString(Charsets.UTF_8), alias.text)
            val third = MarkdownDraftStore(directory).create(MarkdownEditSource(bytes, name, hash,
                sourceUri = "$originalUri/another-origin", importUri = importUri))
            val unrelated = MarkdownDraftStore(directory).create(MarkdownEditSource(bytes, "011Sample001.md", hash,
                sourceUri = "content://app.smallthingz.alldoc.test.original/unrelated.md"))
            val matchingIds = setOf(editedId, alias.id, third.id)
            val allIds = matchingIds + unrelated.id
            fixture.restart()
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking &&
                it.pendingCopy?.requestId == launch.requestId }

            val before = directory.listFiles().orEmpty().filter { it.isFile }
                .associate { it.name to it.readBytes() }
            assertEquals(allIds.map { "$it.draft" }.toSet(), before.keys)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val tracked = MarkdownDraftStore(directory, replace = { from, to ->
                publications.incrementAndGet()
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
                    .set(fixture.model, tracked)
            }
            fun assertRecordsUnchanged() {
                assertEquals(before.keys, directory.listFiles().orEmpty().filter { it.isFile }.map { it.name }.toSet())
                before.forEach { (name, record) -> assertArrayEquals(record, File(directory, name).readBytes()) }
                assertEquals(0, publications.get())
            }
            val sourceLoads = java.util.concurrent.atomic.AtomicInteger()
            main {
                fixture.model.begin {
                    check(sourceLoads.incrementAndGet() == 1) { "Explicit draft reopen must not reload its URI" }
                    MarkdownEditSource(bytes, name, hash, sourceUri = importUri,
                        ownedImport = MarkdownOwnedImportAdmission(importUri))
                }
            }
            fixture.await { !it.loading && it.draftChoiceRequired }
            val ambiguous = fixture.model.state.value
            assertTrue(ambiguous.draftChoiceRequired)
            assertEquals(matchingIds, ambiguous.listedDrafts.map { it.id }.toSet())
            assertEquals(matchingIds, ambiguous.draftChoices.map { it.id }.toSet())
            assertEquals(allIds, ambiguous.drafts.map { it.id }.toSet())
            assertEquals("Choose a saved draft to continue.", ambiguous.notice)
            assertNull(ambiguous.error)
            assertNull(ambiguous.draft)
            assertEquals("", ambiguous.text)
            assertFalse(ambiguous.writingCopy)
            assertEquals(1, sourceLoads.get())
            assertEquals(pin.requestId, ambiguous.pendingCopy?.requestId)
            assertArrayEquals(pin.bytes, requireNotNull(ambiguous.pendingCopy).bytes)
            assertRecordsUnchanged()

            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var route: NativeReaderEditRoute? = null
                var appearance = app.smallthingz.alldoc.state.AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
                try {
                    scenario.onActivity { activity ->
                        val current = NativeReaderEditRoute(activity, fixture.model, {}, {}, { appearance.theme },
                            appAppearance = { appearance })
                        route = current
                        // Local fixture direction only; do not change the device locale or settings.
                        current.view.layoutDirection = View.LAYOUT_DIRECTION_LTR
                        activity.setContentView(current.view); current.bind(true)
                        val title = NativeReaderEditRoute::class.java.getDeclaredField("title")
                            .apply { isAccessible = true }.get(current) as TextView
                        val list = NativeReaderEditRoute::class.java.getDeclaredField("draftList")
                            .apply { isAccessible = true }.get(current) as androidx.recyclerview.widget.RecyclerView
                        assertEquals("Matching drafts", title.text.toString())
                        assertEquals(3, list.adapter?.itemCount)
                        val allDrafts = requireNotNull(button(current.view, "All drafts"))
                        assertEquals(View.VISIBLE, allDrafts.visibility)
                        assertTrue(allDrafts.isEnabled)
                        assertTrue(allDrafts.performClick())
                    }
                    fixture.await { !it.draftChoiceRequired && it.writesReady && !it.recoveryChecking &&
                        it.listedDrafts.map { row -> row.id }.toSet() == allIds }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        val list = NativeReaderEditRoute::class.java.getDeclaredField("draftList")
                            .apply { isAccessible = true }.get(current) as androidx.recyclerview.widget.RecyclerView
                        assertEquals(4, list.adapter?.itemCount)
                        assertTrue(fixture.model.state.value.draftChoices.isEmpty())
                    }
                    fun artwork(view: ImageView): IntArray {
                        val drawable = requireNotNull(view.drawable)
                        val bounds = android.graphics.Rect(drawable.bounds)
                        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
                        try {
                            drawable.setBounds(0, 0, 64, 64)
                            drawable.draw(android.graphics.Canvas(bitmap))
                            return IntArray(64 * 64).also { bitmap.getPixels(it, 0, 64, 0, 0, 64, 64) }
                        } finally { drawable.bounds = bounds; bitmap.recycle() }
                    }
                    fun images(view: View): List<ImageView> = buildList {
                        if (view is ImageView) add(view)
                        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(images(view.getChildAt(i)))
                    }
                    var retainedChevron: ImageView? = null
                    var retainedArtwork: android.graphics.drawable.Drawable? = null
                    var retainedRowId: Long? = null
                    var firstPixels: IntArray? = null
                    for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK, AppTheme.LIGHT)) {
                        scenario.onActivity {
                            appearance = appearance.copy(theme = theme)
                            requireNotNull(route).bind(true)
                        }
                        val deadline = SystemClock.uptimeMillis() + 5_000
                        var observed = false
                        while (!observed && SystemClock.uptimeMillis() < deadline) {
                            scenario.onActivity { activity ->
                                val current = requireNotNull(route)
                                val list = NativeReaderEditRoute::class.java.getDeclaredField("draftList")
                                    .apply { isAccessible = true }.get(current) as androidx.recyclerview.widget.RecyclerView
                                if (!list.isAttachedToWindow || !list.isShown || !list.hasWindowFocus() ||
                                    list.isLayoutRequested || list.isComputingLayout || list.hasPendingAdapterUpdates())
                                    return@onActivity
                                val holder = list.findViewHolderForAdapterPosition(0) ?: return@onActivity
                                val chevron = images(holder.itemView).single()
                                if (!chevron.isShown || chevron.isLayoutRequested || chevron.width <= 0 || chevron.height <= 0)
                                    return@onActivity
                                retainedRowId?.let { assertEquals(it.toLong(), holder.itemId) }
                                // Stable IDs preserve row identity, not RecyclerView holder allocation.
                                // A reused ImageView keeps its existing grain owner; a replacement is valid.
                                if (retainedChevron === chevron) {
                                    assertSame("Reused draft accessory retains its grain owner", retainedArtwork, chevron.drawable)
                                }
                                retainedRowId = holder.itemId
                                retainedChevron = chevron
                                retainedArtwork = chevron.drawable
                                val palette = NativeControlStyle(NativeReaderTheme.palette(activity, appearance)).palette
                                val icon = app.smallthingz.alldoc.R.drawable.ic_reader_chevron_right
                                assertReaderArtworkGrained(chevron, icon, palette.muted, "Draft accessory $theme", useColorFilter = true)
                                // Compare with the public shared renderer at the current preset. Merely
                                // detecting non-flat pixels would miss an omitted Light-to-Dark rebind.
                                val expected = ImageView(activity).apply {
                                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                                    setImageDrawable(smallthingz.ui.alldoc.AllDocAppearance.foregroundIcon(this,
                                        activity.getDrawable(icon)?.mutate()?.apply { isAutoMirrored = true }, palette))
                                    setColorFilter(palette.muted)
                                }
                                val pixels = artwork(chevron)
                                assertArrayEquals("Draft glyph follows the current foreground preset", artwork(expected), pixels)
                                if (theme == AppTheme.LIGHT) {
                                    firstPixels?.let { assertArrayEquals("Light return restores exact glyph pixels", it, pixels) }
                                    firstPixels = firstPixels ?: pixels
                                }
                                observed = true
                            }
                            if (!observed) SystemClock.sleep(25)
                        }
                        assertTrue("Mounted draft accessory did not settle for $theme", observed)
                        assertRecordsUnchanged()
                    }
                } finally { scenario.onActivity { route?.dispose() } }
            }
            assertEquals(1, sourceLoads.get())
            assertRecordsUnchanged()

            main { fixture.model.openDraft(editedId) }
            fixture.await { it.draft?.id == editedId && !it.loading && it.writesReady && !it.recoveryChecking }
            val reopened = fixture.model.state.value
            val draft = requireNotNull(reopened.draft)
            val restoredPin = requireNotNull(reopened.pendingCopy)
            assertEquals(editedText, reopened.text)
            assertEquals(originalUri, draft.source.sourceUri)
            assertEquals(importUri, draft.source.importUri)
            assertEquals(pin.requestId, draft.attempt?.requestId)
            assertEquals(pin.revision, draft.attempt?.revision)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, draft.attempt?.state)
            assertEquals(pin.requestId, restoredPin.requestId)
            assertEquals(pin.revision, restoredPin.revision)
            assertEquals(pin.hash, restoredPin.hash)
            assertEquals(MarkdownCopyState.AWAITING_PICKER, restoredPin.state)
            assertArrayEquals(pin.bytes, restoredPin.bytes)
            assertFalse(reopened.writingCopy)
            assertFalse(reopened.draftChoiceRequired)
            assertTrue(reopened.draftChoices.isEmpty())
            assertNull(reopened.error)
            assertEquals(1, sourceLoads.get())
            assertRecordsUnchanged()

            // An expected choice must not hide diagnostics from an ordinary source failure.
            main {
                fixture.model.begin {
                    check(sourceLoads.incrementAndGet() == 2)
                    throw java.io.IOException("Owned QA source unavailable",
                        IllegalStateException("Owned QA diagnostic cause"))
                }
            }
            fixture.await { !it.loading && it.error != null }
            val failed = fixture.model.state.value
            assertFalse(failed.draftChoiceRequired)
            assertTrue(failed.draftChoices.isEmpty())
            assertNull(failed.notice)
            val failureDetails = requireNotNull(failed.error)
            assertTrue(failureDetails.startsWith("Couldn’t start editing."))
            assertTrue(failureDetails.contains("java.io.IOException: Owned QA source unavailable"))
            assertTrue(failureDetails.contains("Caused by: java.lang.IllegalStateException: Owned QA diagnostic cause"))
            assertEquals(2, sourceLoads.get())
            assertEquals(pin.requestId, failed.pendingCopy?.requestId)
            assertArrayEquals(pin.bytes, requireNotNull(failed.pendingCopy).bytes)
            assertFalse(failed.writingCopy)
            assertRecordsUnchanged()
        }
    }

    @Test fun emptyRecoveryGuidanceRemainsFullyReachableAtLargeTextAndShortHeight() {
        Fixture().use { fixture ->
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            val directory = File(fixture.root, "markdown-drafts")
            val malformedBytes = "synthetic malformed checkpoint".toByteArray()
            val malformed = File(directory, "${UUID.randomUUID()}.draft").apply { writeBytes(malformedBytes) }
            main { fixture.model.retryRecovery() }
            fixture.await { it.hydrated && !it.writesReady && !it.recoveryChecking && it.recoveryInspection != null }
            assertTrue(requireNotNull(fixture.model.state.value.recoveryInspection).drafts.isEmpty())
            assertFalse(fixture.model.state.value.showingDocument)
            assertNull(fixture.model.state.value.draft)
            val before = recordHashes(directory)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        requireNotNull(button(route.view, "Show details")).performClick()
                        val empty = NativeReaderEditRoute::class.java.getDeclaredField("emptyDrafts")
                            .apply { isAccessible = true }.get(route) as TextView
                        assertEquals(View.VISIBLE, empty.visibility)
                        assertTrue(empty.text.toString().contains("Retry recovery"))
                        // Exercise actual shared text metrics without changing the device's font setting.
                        fun largeText(view: View) {
                            if (view is TextView) {
                                val lineHeight = view.lineHeight
                                view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, view.textSize * 2f)
                                view.setLineHeight(lineHeight * 2)
                            }
                            if (view is ViewGroup) for (index in 0 until view.childCount) largeText(view.getChildAt(index))
                        }
                        largeText(route.view)
                        val density = activity.resources.displayMetrics.density
                        val width = (280 * density).toInt()
                        val height = (240 * density).toInt()
                        route.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        route.view.layout(0, 0, width, height)
                        val scroll = NativeReaderEditRoute::class.java.getDeclaredField("viewport")
                            .apply { isAccessible = true }.get(route) as android.widget.ScrollView
                        assertTrue(scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
                        val layout = requireNotNull(empty.layout)
                        assertTrue(layout.lineCount > 1)
                        assertEquals(empty.text.length, layout.getLineEnd(layout.lineCount - 1))
                        assertTrue("The entire recovery guidance and its padding must fit inside the label",
                            empty.totalPaddingTop + layout.height + empty.compoundPaddingBottom <= empty.height)
                        for (line in 0 until layout.lineCount) {
                            assertEquals(0, layout.getEllipsisCount(line))
                            val lineBounds = android.graphics.Rect(empty.compoundPaddingLeft,
                                empty.totalPaddingTop + layout.getLineTop(line),
                                empty.width - empty.compoundPaddingRight,
                                empty.totalPaddingTop + layout.getLineBottom(line))
                            empty.requestRectangleOnScreen(android.graphics.Rect(lineBounds), true)
                            val visible = android.graphics.Rect()
                            assertTrue(empty.getLocalVisibleRect(visible))
                            assertTrue("Recovery guidance line $line must be fully reachable", visible.contains(lineBounds))
                        }
                        fun reachable(control: View) {
                            assertEquals(View.VISIBLE, control.visibility)
                            assertTrue(control.isEnabled)
                            if (control is TextView) {
                                val controlLayout = requireNotNull(control.layout)
                                assertEquals(control.text.length, controlLayout.getLineEnd(controlLayout.lineCount - 1))
                                for (line in 0 until controlLayout.lineCount) assertEquals(0, controlLayout.getEllipsisCount(line))
                                assertTrue(control.totalPaddingTop + controlLayout.height + control.compoundPaddingBottom <= control.height)
                            }
                            val bounds = android.graphics.Rect(0, 0, control.width, control.height)
                            control.requestRectangleOnScreen(android.graphics.Rect(bounds), true)
                            val visible = android.graphics.Rect()
                            assertTrue(control.getLocalVisibleRect(visible))
                            assertTrue("Recovery controls must be fully reachable", visible.contains(bounds))
                        }
                        reachable(requireNotNull(button(route.view, "Retry recovery")))
                        reachable(NativeReaderEditRoute::class.java.getDeclaredField("back")
                            .apply { isAccessible = true }.get(route) as View)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
            assertArrayEquals(malformedBytes, malformed.readBytes())
            assertEquals(before, recordHashes(directory))
        }
    }

    @Test fun staleEditorCannotOverwriteAnIndependentCheckpointOnRetry() {
        Fixture().use { fixture ->
            val bytes = "original\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "shared.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val draft = requireNotNull(fixture.model.state.value.draft)
            val otherOwner = MarkdownDraftStore(File(fixture.root, "markdown-drafts"))
            otherOwner.checkpoint(draft.id, draft.revision, "newer independent text\n")
            main { fixture.model.updateText("my unsaved text\n"); fixture.model.requestCheckpoint() }
            fixture.await { it.writesReady && !it.recoveryChecking && !it.checkpointing && it.error != null }
            repeat(2) {
                runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.flushForLeave()) } }
                assertEquals("my unsaved text\n", fixture.model.state.value.text)
                assertEquals("newer independent text\n", otherOwner.load(draft.id).text)
                assertNotNull(fixture.model.state.value.error)
            }
            val admission = fixture.model.state.value.editorAdmission
            lateinit var failedReload: MarkdownReloadRequest
            main { failedReload = requireNotNull(fixture.model.prepareReloadSavedDraft()) }
            val checkpoint = File(fixture.root, "markdown-drafts/${draft.id}.draft")
            val held = File(fixture.root, "markdown-drafts/${draft.id}.held")
            Files.move(checkpoint.toPath(), held.toPath()) // Only this synthetic fixture is made unavailable.
            try {
                runBlocking { withContext(Dispatchers.Main) { assertFalse(fixture.model.reloadSavedDraft(failedReload)) } }
                assertEquals("my unsaved text\n", fixture.model.state.value.text)
                assertEquals(admission, fixture.model.state.value.editorAdmission)
            } finally { Files.move(held.toPath(), checkpoint.toPath()) }
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        requireNotNull(button(route.view, "Show details")).performClick()
                        val diagnostic = NativeReaderEditRoute::class.java.getDeclaredField("errorText")
                            .apply { isAccessible = true }.get(route) as TextView
                        val retainedDiagnostic = diagnostic.text as Spannable
                        Selection.setSelection(retainedDiagnostic, 0, 8)
                        fixture.model.reportInputFailure("The local edit remains available.")
                        route.bind(true)
                        assertSame(retainedDiagnostic, diagnostic.text)
                        assertEquals(0, Selection.getSelectionStart(diagnostic.text))
                        assertEquals(8, Selection.getSelectionEnd(diagnostic.text))
                        val source = requireNotNull(editor(route.view))
                        val retainedSource = source.text
                        source.setSelection(2, 6)
                        // Double only this owned view tree's text/line metrics: no global font setting.
                        val fontResolver = createFontFamilyResolver(activity)
                        fun largeText(view: View) {
                            if (view is NativeMaterialButtonView) {
                                view.bindTypography(TextStyle(fontSize = 28.sp, lineHeight = 40.sp, fontWeight = FontWeight.SemiBold),
                                    Density(activity), fontResolver)
                            } else if (view is TextView) {
                                val lineHeight = view.lineHeight
                                view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, view.textSize * 2f)
                                view.setLineHeight(lineHeight * 2)
                            }
                            if (view is ViewGroup) for (index in 0 until view.childCount) largeText(view.getChildAt(index))
                        }
                        largeText(route.view)
                        val density = activity.resources.displayMetrics.density
                        val width = (280 * density).toInt()
                        val height = (240 * density).toInt()
                        route.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        route.view.layout(0, 0, width, height)
                        val scroll = NativeReaderEditRoute::class.java.getDeclaredField("viewport")
                            .apply { isAccessible = true }.get(route) as android.widget.ScrollView
                        assertTrue(scroll is smallthingz.ui.scroll.NativeScrollIndicatorScrollView)
                        assertTrue(scroll.clipToPadding && scroll.clipChildren)
                        assertTrue(scroll.height > 0)
                        assertTrue(scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
                        fun assertIndicatorGutter() {
                            val style = smallthingz.ui.reverb.ReverbDesign.appearance.scrollIndicator
                            val innerEdge = scroll.width - (style.rightInsetDp + style.widthDp) * density
                            assertTrue("Editor/preview content cannot underpaint the thumb AA",
                                scroll.getChildAt(0).right <= innerEdge - 1f)
                            assertEquals(0, scroll.paddingLeft)
                            assertEquals(0, scroll.paddingTop)
                            assertEquals(0, scroll.paddingBottom)
                        }
                        assertIndicatorGutter()
                        source.requestFocus()
                        assertTrue(source.hasFocus())
                        val retainedFocus = route.view.findFocus()
                        val retainedOffset = scroll.scrollY
                        route.bind(true)
                        assertSame(retainedFocus, route.view.findFocus())
                        assertEquals(retainedOffset, scroll.scrollY)
                        assertSame(retainedSource, source.text)
                        assertEquals(2, source.selectionStart); assertEquals(6, source.selectionEnd)
                        fun reachable(control: View) {
                            assertEquals(View.VISIBLE, control.visibility)
                            control.requestRectangleOnScreen(android.graphics.Rect(0, 0, control.width, control.height), true)
                            val visible = android.graphics.Rect()
                            assertTrue(control.getGlobalVisibleRect(visible))
                            assertTrue(visible.width() > 0 && visible.height() > 0)
                            if (control.height <= scroll.height) assertEquals(control.height, visible.height())
                            if (control is NativeChip) {
                                val textLayout = requireNotNull(control.layout)
                                assertEquals(control.text.length, textLayout.getLineEnd(textLayout.lineCount - 1))
                                for (line in 0 until textLayout.lineCount) assertEquals(0, textLayout.getEllipsisCount(line))
                                assertTrue(control.totalPaddingTop + textLayout.height + control.compoundPaddingBottom <= control.height)
                            }
                            if (control is NativeMaterialButtonView && control.label.getText().isNotEmpty()) {
                                val label = control.label
                                val paragraph = requireNotNull(label.currentParagraph)
                                assertEquals(label.getText().length, paragraph.getLineEnd(paragraph.lineCount - 1))
                                assertFalse(paragraph.didExceedMaxLines)
                                assertTrue(label.paddingTop + paragraph.height + label.paddingBottom <= label.height + .5f)
                            }
                            if (control is NativeChip || control is NativeMaterialButtonView) {
                                assertTrue(control.width >= (48 * density).toInt())
                                assertTrue(control.height >= (48 * density).toInt())
                            }
                        }
                        for (label in listOf("Drafts", "Edit", "Preview", "Undo", "Redo", "Save copy", "Hide details", "Retry", "Reload saved draft"))
                            reachable(requireNotNull(button(route.view, label)))
                        for (direction in listOf(View.LAYOUT_DIRECTION_RTL, View.LAYOUT_DIRECTION_LTR)) {
                            route.view.layoutDirection = direction
                            route.view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                            route.view.layout(0, 0, width, height)
                            assertIndicatorGutter()
                            assertSame(retainedFocus, route.view.findFocus())
                            assertSame(retainedSource, source.text)
                            assertEquals(2, source.selectionStart); assertEquals(6, source.selectionEnd)
                            for (label in listOf("Edit", "Preview", "Save copy")) {
                                val control = requireNotNull(button(route.view, label))
                                reachable(control)
                                val parent = control.parent as ViewGroup
                                assertTrue(control.left >= parent.paddingLeft)
                                assertTrue(control.right <= parent.width - parent.paddingRight)
                            }
                        }
                        reachable(NativeReaderEditRoute::class.java.getDeclaredField("back")
                            .apply { isAccessible = true }.get(route) as View)
                        reachable(source)
                        assertTrue(source.height >= source.lineHeight + source.compoundPaddingTop + source.compoundPaddingBottom)
                        assertSame(retainedSource, source.text)
                        assertEquals(2, source.selectionStart); assertEquals(6, source.selectionEnd)
                        assertSame(retainedDiagnostic, diagnostic.text)
                        assertEquals(0, Selection.getSelectionStart(diagnostic.text))
                        assertEquals(8, Selection.getSelectionEnd(diagnostic.text))
                        reachable(requireNotNull(button(route.view, "Reload saved draft")))
                        requireNotNull(button(route.view, "Reload saved draft")).performClick()
                        val dialog = requireNotNull(route.currentReloadDialog)
                        requireNotNull(button(requireNotNull(dialog.window).decorView, "Cancel")).performClick()
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals("my unsaved text\n", fixture.model.state.value.text)
                    assertEquals(admission, fixture.model.state.value.editorAdmission)
                    scenario.onActivity {
                        requireNotNull(button(route.view, "Reload saved draft")).performClick()
                        val dialog = requireNotNull(route.currentReloadDialog)
                        requireNotNull(editor(route.view)).append("changed after confirmation")
                        requireNotNull(button(requireNotNull(dialog.window).decorView, "Discard and reload")).performClick()
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals("my unsaved text\nchanged after confirmation", fixture.model.state.value.text)
                    assertEquals(admission, fixture.model.state.value.editorAdmission)
                    scenario.onActivity {
                        requireNotNull(button(route.view, "Reload saved draft")).performClick()
                        val dialog = requireNotNull(route.currentReloadDialog)
                        requireNotNull(button(requireNotNull(dialog.window).decorView, "Discard and reload")).performClick()
                    }
                    fixture.await { it.editorAdmission > admission && !it.dirty }
                    assertEquals(draft.id, fixture.model.state.value.draft?.id)
                    assertEquals("newer independent text\n", fixture.model.state.value.text)
                    assertEquals("newer independent text\n", otherOwner.load(draft.id).text)
                    scenario.onActivity {
                        val field = requireNotNull(editor(route.view))
                        assertEquals("newer independent text\n", field.text.toString())
                        field.append("new admission edit\n")
                        fixture.model.requestCheckpoint()
                    }
                    fixture.await { !it.dirty && !it.checkpointing }
                    assertEquals("newer independent text\nnew admission edit\n", otherOwner.load(draft.id).text)
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun visibleUndoRedoRestoreActualEditorAndRejectedReplayPreservesSelectionAndHistory() {
        Fixture().use { fixture ->
            val original = "alpha beta\n"
            val edited = "alpha amber\n"
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "visible-undo.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val backCompleted = CountDownLatch(1)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var route: NativeReaderEditRoute? = null
                lateinit var field: MarkdownHistoryTextField
                try {
                    scenario.onActivity { activity ->
                        val created = NativeReaderEditRoute(activity, fixture.model, { backCompleted.countDown() }, {}, { AppTheme.SYSTEM })
                        route = created
                        activity.setContentView(created.view); created.bind(true)
                        field = requireNotNull(editor(created.view)) as MarkdownHistoryTextField
                        assertTrue(field.nativeHistoryDisabled)
                        assertTrue(field.requestFocus())
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        assertEquals(original, field.text.toString())
                        assertFalse(requireNotNull(button(current.view, "Undo")).isEnabled)
                        assertFalse(requireNotNull(button(current.view, "Redo")).isEnabled)
                        field.setSelection(10, 6)
                        field.editableText.replace(6, 10, "amber")
                        field.setSelection(11)
                        assertEquals(edited, field.text.toString())
                        assertEquals(edited, fixture.model.state.value.text)
                    }
                    // The field publishes accepted text before its posted history settlement.
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        val undo = requireNotNull(button(current.view, "Undo"))
                        val redo = requireNotNull(button(current.view, "Redo"))
                        assertTrue(undo is NativeMaterialButtonView); assertTrue(redo is NativeMaterialButtonView)
                        assertTrue(undo.isShown); assertTrue(redo.isShown)
                        assertTrue(undo.isEnabled); assertFalse(redo.isEnabled)
                        assertTrue(undo.performClick())
                        assertEquals(original, field.text.toString())
                        assertEquals(original, fixture.model.state.value.text)
                        assertEquals(10, field.selectionStart); assertEquals(6, field.selectionEnd)
                        assertFalse(undo.isEnabled); assertTrue(redo.isEnabled)
                        assertTrue(redo.performClick())
                        assertEquals(edited, field.text.toString())
                        assertEquals(edited, fixture.model.state.value.text)
                        assertEquals(11, field.selectionStart); assertEquals(11, field.selectionEnd)
                        assertTrue(undo.isEnabled); assertFalse(redo.isEnabled)
                        field.setSelection(1)
                        val normalFilters = field.filters
                        var rejectedCalls = 0
                        val rejectReplay = android.text.InputFilter { _, _, _, dest, dstart, dend ->
                            rejectedCalls++
                            dest.subSequence(dstart, dend).toString()
                        }
                        field.filters = normalFilters + rejectReplay
                        try {
                            assertTrue(undo.performClick())
                            assertEquals(1, rejectedCalls)
                            assertEquals(edited, field.text.toString())
                            assertEquals(edited, fixture.model.state.value.text)
                            assertEquals(1, field.selectionStart); assertEquals(1, field.selectionEnd)
                            assertTrue(undo.isEnabled); assertFalse(redo.isEnabled)
                            assertTrue(fixture.model.canUndoEditorHistory)
                            assertFalse(fixture.model.canRedoEditorHistory)
                        } finally { field.filters = normalFilters }
                        assertTrue(undo.performClick())
                        assertEquals(original, field.text.toString())
                        assertEquals(original, fixture.model.state.value.text)
                        assertEquals(10, field.selectionStart); assertEquals(6, field.selectionEnd)
                        assertFalse(undo.isEnabled); assertTrue(redo.isEnabled)
                        assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                        assertEquals(admitted.draft?.id, fixture.model.state.value.draft?.id)
                        assertTrue(current.handleBack())
                    }
                    assertTrue("Ordinary Back must finish the accepted checkpoint", backCompleted.await(20, TimeUnit.SECONDS))
                    val saved = requireNotNull(fixture.model.state.value.draft)
                    val store = MarkdownDraftStore(File(fixture.root, "markdown-drafts"))
                    assertEquals(original, store.load(saved.id).text)
                    val retiredField = field
                    scenario.onActivity {
                        requireNotNull(route).dispose()
                        route = null
                    }
                    // Ordinary reader Edit resolves the original source again, not an openDraft
                    // shortcut or the edited buffer. Its unchanged saved draft may retain history.
                    main { fixture.model.begin { MarkdownEditSource(bytes, "visible-undo.md", MarkdownSourceCodec.hash(bytes)) } }
                    fixture.await { it.draft?.id == saved.id && it.editorAdmission > admitted.editorAdmission &&
                        !it.loading && it.writesReady && !it.recoveryChecking }
                    val reopened = fixture.model.state.value
                    assertEquals(saved, reopened.draft)
                    scenario.onActivity { activity ->
                        val created = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        route = created
                        activity.setContentView(created.view); created.bind(true)
                        field = requireNotNull(editor(created.view)) as MarkdownHistoryTextField
                        assertFalse(retiredField === field)
                        assertFalse(retiredField.inputBindingAvailable)
                        assertTrue(field.requestFocus())
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        val undo = requireNotNull(button(current.view, "Undo"))
                        val redo = requireNotNull(button(current.view, "Redo"))
                        assertEquals(original, field.text.toString())
                        assertTrue(redo.isShown); assertTrue(redo.isEnabled); assertFalse(undo.isEnabled)
                        assertTrue(redo.performClick())
                        assertEquals(edited, field.text.toString())
                        assertEquals(edited, fixture.model.state.value.text)
                        assertEquals(11, field.selectionStart); assertEquals(11, field.selectionEnd)
                        assertTrue(undo.isEnabled); assertFalse(redo.isEnabled)
                        assertTrue(undo.performClick())
                        assertEquals(original, field.text.toString())
                        assertEquals(original, fixture.model.state.value.text)
                        assertEquals(10, field.selectionStart); assertEquals(6, field.selectionEnd)
                        assertFalse(undo.isEnabled); assertTrue(redo.isEnabled)
                    }
                    fixture.flush()
                    val currentSaved = requireNotNull(fixture.model.state.value.draft)
                    // The same draft ID alone is insufficient: another accepted checkpoint
                    // supersedes the retained replay buffer and must start with no history.
                    val independent = store.checkpoint(currentSaved.id, currentSaved.revision, "independent source text\n")
                    main { fixture.model.begin { MarkdownEditSource(bytes, "visible-undo.md", MarkdownSourceCodec.hash(bytes)) } }
                    fixture.await { it.draft == independent && it.editorAdmission > reopened.editorAdmission &&
                        !it.loading && it.writesReady && !it.recoveryChecking }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        assertEquals(independent.text, field.text.toString())
                        assertEquals(independent.text, fixture.model.state.value.text)
                        assertTrue(field.isShown); assertTrue(field.isEnabled)
                        assertFalse(requireNotNull(button(current.view, "Undo")).isEnabled)
                        assertFalse(requireNotNull(button(current.view, "Redo")).isEnabled)
                    }
                } finally { scenario.onActivity { route?.dispose() } }
            }
        }
    }

    @Test fun retiredInputBatchCannotRebindAnotherDraftAndDisposeStillCheckpointsAndStopsCollection() {
        Fixture().use { fixture ->
            val original = "first authored draft\n"
            val next = "second authored draft\n"
            val finalText = next + "accepted final tail\n"
            val originalBytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(originalBytes, "first-batch-owner.md", MarkdownSourceCodec.hash(originalBytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val oldDraft = requireNotNull(admitted.draft)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var route: NativeReaderEditRoute? = null
                var disposed = false
                val pickerRequests = mutableListOf<String>()
                lateinit var field: MarkdownHistoryTextField
                lateinit var connection: android.view.inputmethod.InputConnection
                lateinit var retainedBuffer: android.text.Editable
                lateinit var collector: Job
                val finalOwner = AtomicReference<Job>()
                try {
                    scenario.onActivity { activity ->
                        val created = NativeReaderEditRoute(activity, fixture.model, {}, { pickerRequests += it }, { AppTheme.SYSTEM })
                        route = created
                        activity.setContentView(created.view); created.bind(true)
                        field = requireNotNull(editor(created.view)) as MarkdownHistoryTextField
                        collector = NativeReaderEditRoute::class.java.getDeclaredField("collector")
                            .apply { isAccessible = true }.get(created) as Job
                        assertTrue(field.requestFocus())
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(original, field.text.toString())
                        assertTrue(field.inputBindingAvailable)
                        connection = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        assertTrue(connection.beginBatchEdit())
                        val oldEditable = field.editableText
                        // Public TextView replacement changes Editable ownership without changing
                        // the authored text or accepting another model edit.
                        field.setText(original)
                        retainedBuffer = field.editableText
                        assertFalse(oldEditable === retainedBuffer)
                        assertEquals(original, fixture.model.state.value.text)
                        assertFalse(fixture.model.state.value.dirty)
                        assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                        assertTrue(field.inputBindingAvailable)
                        val nextBytes = next.toByteArray()
                        fixture.model.begin { MarkdownEditSource(nextBytes, "second-batch-owner.md", MarkdownSourceCodec.hash(nextBytes)) }
                    }
                    fixture.await { it.draft?.id != null && it.draft.id != oldDraft.id &&
                        !it.loading && it.writesReady && !it.recoveryChecking }
                    instrumentation.waitForIdleSync()
                    val nextState = fixture.model.state.value
                    val nextDraft = requireNotNull(nextState.draft)
                    scenario.onActivity {
                        val current = requireNotNull(route)
                        assertEquals(next, fixture.model.state.value.text)
                        assertTrue(nextState.editorAdmission > admitted.editorAdmission)
                        assertFalse(field.inputBindingAvailable)
                        val failure = requireNotNull(field.inputBindingFailure)
                        assertTrue(failure is IllegalStateException)
                        assertEquals("The previous input batch no longer owns its Editable.", failure.message)
                        assertSame(retainedBuffer, field.editableText)
                        assertEquals(original, field.text.toString())
                        assertEquals(View.GONE, field.visibility)
                        assertFalse(field.isShown); assertFalse(field.isEnabled)
                        assertEquals(oldDraft.id, NativeReaderEditRoute::class.java.getDeclaredField("boundDraft")
                            .apply { isAccessible = true }.get(current))
                        assertEquals(admitted.editorAdmission, NativeReaderEditRoute::class.java.getDeclaredField("boundAdmission")
                            .apply { isAccessible = true }.getLong(current))
                        val status = NativeReaderEditRoute::class.java.getDeclaredField("status")
                            .apply { isAccessible = true }.get(current) as TextView
                        assertTrue(status.text.toString().contains("Editing is unavailable in this view"))
                        val diagnostic = NativeReaderEditRoute::class.java.getDeclaredField("errorText")
                            .apply { isAccessible = true }.get(current) as TextView
                        assertTrue(diagnostic.text.toString().contains(failure.message.orEmpty()))
                        val save = requireNotNull(button(current.view, "Save copy"))
                        assertFalse(save.isEnabled)
                        save.performClick()
                        assertTrue(pickerRequests.isEmpty())
                        assertFalse(connection.commitText("stale batch input", 1))
                        assertSame(retainedBuffer, field.editableText)
                        assertEquals(original, field.text.toString())
                        assertEquals(nextDraft, fixture.model.state.value.draft)
                        assertEquals(next, fixture.model.state.value.text)
                        assertEquals(nextState.editorAdmission, fixture.model.state.value.editorAdmission)
                        val saved = android.os.Bundle().apply {
                            putString("markdownDraft", oldDraft.id)
                            putInt("markdownSelectionStart", 2); putInt("markdownSelectionEnd", 3)
                        }
                        current.saveState(saved)
                        assertEquals(nextDraft.id, saved.getString("markdownDraft"))
                        assertFalse(saved.containsKey("markdownSelectionStart"))
                        assertFalse(saved.containsKey("markdownSelectionEnd"))
                        val oldSelection = field.selectionStart to field.selectionEnd
                        val requested = if (oldSelection.first == 0) 1 else 0
                        current.restoreState(android.os.Bundle().apply {
                            putString("markdownDraft", nextDraft.id)
                            putInt("markdownSelectionStart", requested)
                            putInt("markdownSelectionEnd", requested)
                        })
                        assertEquals(oldSelection.first, field.selectionStart)
                        assertEquals(oldSelection.second, field.selectionEnd)
                        assertSame(retainedBuffer, field.editableText)
                        assertEquals(next, fixture.model.state.value.text)
                        assertTrue(collector.isActive)
                        // An already accepted model tail makes disposal's checkpoint observable;
                        // the refused widget never receives this newer admission or text.
                        fixture.model.updateText(finalText)
                        assertTrue(fixture.model.state.value.dirty)
                        current.dispose(); disposed = true
                        finalOwner.set(requireNotNull(checkpointOwner(fixture.model)))
                        assertTrue(collector.isCancelled)
                        assertFalse(field.inputBindingAvailable)
                        assertSame(failure, field.inputBindingFailure)
                        assertSame(retainedBuffer, field.editableText)
                        assertFalse(connection.commitText("stale after dispose", 1))
                    }
                    runBlocking { withTimeout(20_000) { requireNotNull(finalOwner.get()).join() } }
                    fixture.await { it.draft?.id == nextDraft.id && it.text == finalText &&
                        !it.dirty && !it.checkpointing }
                    val directory = File(fixture.root, "markdown-drafts")
                    val store = MarkdownDraftStore(directory)
                    assertEquals(oldDraft, store.load(oldDraft.id))
                    assertEquals(finalText, store.load(nextDraft.id).text)
                    assertEquals(nextState.editorAdmission, fixture.model.state.value.editorAdmission)
                    assertNull(checkpointOwner(fixture.model))
                    assertTrue(collector.isCancelled)
                    scenario.onActivity { activity ->
                        val reopened = NativeReaderEditRoute(activity, fixture.model, {}, { pickerRequests += it }, { AppTheme.SYSTEM })
                        try {
                            activity.setContentView(reopened.view); reopened.bind(true)
                            val reopenedField = requireNotNull(editor(reopened.view)) as MarkdownHistoryTextField
                            assertTrue(reopenedField.inputBindingAvailable)
                            assertEquals(finalText, reopenedField.text.toString())
                            val save = requireNotNull(button(reopened.view, "Save copy"))
                            assertTrue(save.isEnabled)
                            assertTrue(save.performClick())
                            assertEquals(listOf(nextDraft.id), pickerRequests)
                        } finally { reopened.dispose() }
                    }
                } finally { if (!disposed) scenario.onActivity { route?.dispose() } }
            }
        }
    }

    @Test fun heldSavePressCannotCrossEditorAdmissionWhenIntermediateStatesAreSkipped() {
        Fixture().use { fixture ->
            val first = "first save owner\n"
            val second = "second save owner\n"
            val firstBytes = first.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(firstBytes, "first-save-owner.md", MarkdownSourceCodec.hash(firstBytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val firstDraft = requireNotNull(admitted.draft)
            val pickerRequests = mutableListOf<String>()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var route: NativeReaderEditRoute? = null
                lateinit var save: View
                try {
                    scenario.onActivity { activity ->
                        val current = NativeReaderEditRoute(activity, fixture.model, {}, { pickerRequests += it }, { AppTheme.SYSTEM })
                        route = current
                        activity.setContentView(current.view); current.bind(true)
                        // Force a single render of the replacement admission, as when intermediate emissions are skipped.
                        val collector = NativeReaderEditRoute::class.java.getDeclaredField("collector")
                            .apply { isAccessible = true }.get(current) as Job
                        collector.cancel()
                        save = requireNotNull(button(current.view, "Save copy"))
                    }
                    runBlocking {
                        withTimeout(20_000) {
                            withContext(Dispatchers.Main) {
                                while (!save.isAttachedToWindow || !save.isShown || !save.isLaidOut ||
                                    save.width <= 0 || save.height <= 0) {
                                    kotlinx.coroutines.delay(16)
                                }
                            }
                        }
                    }
                    scenario.onActivity { activity ->
                        assertTrue(save.isAttachedToWindow && save.isShown && save.isLaidOut)
                        assertTrue(save.width > 0 && save.height > 0)
                        assertTrue(save.isEnabled)
                        save.isFocusableInTouchMode = true
                        assertTrue(save.requestFocus())
                        assertSame(save, activity.currentFocus)
                        assertTrue(save.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                        val secondBytes = second.toByteArray()
                        fixture.model.begin { MarkdownEditSource(secondBytes, "second-save-owner.md", MarkdownSourceCodec.hash(secondBytes)) }
                    }
                    fixture.await { it.draft?.id != null && it.draft.id != firstDraft.id &&
                        it.editorAdmission > admitted.editorAdmission && !it.loading && it.writesReady && !it.recoveryChecking }
                    val secondDraft = requireNotNull(fixture.model.state.value.draft)
                    scenario.onActivity { activity ->
                        val current = requireNotNull(route)
                        assertEquals(first, requireNotNull(editor(current.view)).text.toString())
                        assertTrue(save.isEnabled)
                        current.bind(true)
                        assertSame(save, button(current.view, "Save copy"))
                        assertEquals(second, requireNotNull(editor(current.view)).text.toString())
                        assertTrue(save.isEnabled)
                        assertSame(save, activity.currentFocus)
                        save.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                        assertTrue(pickerRequests.isEmpty())

                        assertTrue(save.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                        current.bind(true)
                        assertSame(save, activity.currentFocus)
                        assertTrue(save.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                        assertEquals(listOf(secondDraft.id), pickerRequests)

                        fixture.model.openDraft(firstDraft.id)
                    }
                    fixture.await { it.draft?.id == firstDraft.id && !it.loading && it.writesReady && !it.recoveryChecking }
                    scenario.onActivity {
                        assertEquals(second, requireNotNull(editor(requireNotNull(route).view)).text.toString())
                        assertTrue(save.isEnabled)
                        save.performClick()
                        assertEquals(listOf(secondDraft.id), pickerRequests)
                    }
                } finally { scenario.onActivity { route?.dispose() } }
            }
        }
    }

    @Test fun delayedCheckpointAfterUndoAutomaticallyPersistsLiveTextWithoutLosingHistory() {
        Fixture().use { fixture ->
            val original = "original\n"
            val suffix = "accepted edit\n"
            val edited = original + suffix
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "undo-race.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val draft = requireNotNull(admitted.draft)
            val directory = File(fixture.root, "markdown-drafts")
            val field = Any()
            val firstEntered = CountDownLatch(1)
            val firstRelease = CountDownLatch(1)
            val secondEntered = CountDownLatch(1)
            val secondRelease = CountDownLatch(1)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val firstBytes = AtomicReference<ByteArray>()
            val firstObserved = AtomicReference<app.smallthingz.alldoc.editing.MarkdownReadOnlyDraft>()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                val publication = publications.incrementAndGet()
                if (publication == 1) {
                    firstEntered.countDown()
                    check(firstRelease.await(20, TimeUnit.SECONDS))
                } else if (publication == 2) {
                    secondEntered.countDown()
                    check(secondRelease.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                if (publication == 1) {
                    firstBytes.set(to.readBytes())
                    // Same writer thread reenters the directory monitor. These public inspection
                    // methods only read the actual committed binary record; they never recover it.
                    val inspector = MarkdownDraftStore(directory)
                    val inspection = inspector.inspectCommitted()
                    check(inspection.issues.isEmpty())
                    firstObserved.set(inspector.readInspectedDraft(inspection.drafts.single { it.id == draft.id }))
                }
            })
            var firstCheckpoint: Job? = null
            try {
                main {
                    MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                    fixture.model.bindEditorHistoryField(field, draft.id, admitted.editorAdmission)
                    val anchor = requireNotNull(fixture.model.beginEditorHistoryMutation(field))
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, edited)
                    fixture.model.finishEditorHistoryMutation(anchor, original.length, "", suffix,
                        MarkdownEditHistory.Selection(original.length, original.length),
                        MarkdownEditHistory.Selection(edited.length, edited.length), MarkdownEditHistory.Merge.NONE)
                    assertTrue(fixture.model.canUndoEditorHistory)
                    fixture.model.requestCheckpoint()
                    firstCheckpoint = requireNotNull(checkpointOwner(fixture.model))
                }
                assertTrue(firstEntered.await(20, TimeUnit.SECONDS))
                main {
                    val undo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                    val current = fixture.model.state.value.text
                    assertEquals(undo.removed, current.substring(undo.start, undo.start + undo.removed.length))
                    val accepted = current.replaceRange(undo.start, undo.start + undo.removed.length, undo.inserted)
                    assertEquals(original, accepted)
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, accepted)
                    assertTrue(fixture.model.finishEditorHistoryReplay(field, undo, accepted, undo.selection))
                    assertEquals(original, fixture.model.state.value.text)
                    assertFalse(fixture.model.state.value.dirty)
                    assertFalse(fixture.model.canUndoEditorHistory)
                    assertTrue(fixture.model.canRedoEditorHistory)
                }
                firstRelease.countDown()
                assertTrue(secondEntered.await(20, TimeUnit.SECONDS))
                runBlocking { withTimeout(20_000) { requireNotNull(firstCheckpoint).join() } }
                val persistedEdit = requireNotNull(firstObserved.get())
                val publishedBytes = requireNotNull(firstBytes.get())
                assertEquals(edited, persistedEdit.text)
                assertEquals(draft.revision + 1, persistedEdit.pin.revision)
                assertEquals(MarkdownSourceCodec.hash(publishedBytes), persistedEdit.pin.recordSha256)
                // The second writer is held before replacement. Reading immutable target bytes
                // avoids trying to acquire its directory monitor from this test thread.
                assertArrayEquals(publishedBytes, File(directory, "${draft.id}.draft").readBytes())
                main {
                    val after = fixture.model.state.value
                    assertEquals(original, after.text)
                    assertEquals(edited, after.draft?.text)
                    assertEquals(persistedEdit.pin.revision, after.draft?.revision)
                    assertEquals(admitted.editorAdmission, after.editorAdmission)
                    assertTrue(after.dirty)
                    assertTrue(after.checkpointing)
                    assertTrue(fixture.model.canRedoEditorHistory)
                    assertFalse(fixture.model.canUndoEditorHistory)
                }
                secondRelease.countDown()
                // No flush or explicit checkpoint request: Undo's ordinary debounce must persist S.
                fixture.await { !it.checkpointing && !it.dirty && it.draft?.text == original }
                val persistedUndo = MarkdownDraftStore(directory).load(draft.id)
                assertEquals(original, persistedUndo.text)
                assertEquals(persistedEdit.pin.revision + 1, persistedUndo.revision)
                assertEquals(2, publications.get())
                main {
                    assertEquals(original, fixture.model.state.value.text)
                    assertEquals(persistedUndo, fixture.model.state.value.draft)
                    assertFalse(fixture.model.state.value.dirty)
                    assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                    val redo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.REDO))
                    assertEquals(redo.removed, original.substring(redo.start, redo.start + redo.removed.length))
                    assertEquals(edited, original.replaceRange(redo.start, redo.start + redo.removed.length, redo.inserted))
                    assertEquals(MarkdownEditHistory.Selection(edited.length, edited.length), redo.selection)
                    fixture.model.abandonEditorHistoryReplay(field, redo)
                    assertTrue(fixture.model.canRedoEditorHistory)
                }
            } finally { firstRelease.countDown(); secondRelease.countDown() }
        }
    }

    @Test fun immediateDraftListAfterUndoWaitsForOlderCheckpointAndPersistsCurrentText() {
        Fixture().use { fixture ->
            val original = "retained before leaving\n"
            val suffix = "accepted A\n"
            val edited = original + suffix
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "undo-leave.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val draft = requireNotNull(admitted.draft)
            val directory = File(fixture.root, "markdown-drafts")
            val field = Any()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (publications.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            try {
                main {
                    MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                    fixture.model.bindEditorHistoryField(field, draft.id, admitted.editorAdmission)
                    val anchor = requireNotNull(fixture.model.beginEditorHistoryMutation(field))
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, edited)
                    fixture.model.finishEditorHistoryMutation(anchor, original.length, "", suffix,
                        MarkdownEditHistory.Selection(original.length, original.length),
                        MarkdownEditHistory.Selection(edited.length, edited.length), MarkdownEditHistory.Merge.NONE)
                    fixture.model.requestCheckpoint()
                }
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main {
                    val undo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                    val accepted = edited.replaceRange(undo.start, undo.start + undo.removed.length, undo.inserted)
                    assertEquals(original, accepted)
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, accepted)
                    assertTrue(fixture.model.finishEditorHistoryReplay(field, undo, accepted, undo.selection))
                    assertFalse(fixture.model.state.value.dirty)
                    assertTrue(fixture.model.state.value.checkpointing)
                    fixture.model.showDrafts()
                }
                // Let the navigation coroutine reach the held checkpoint mutex. It must not
                // treat temporarily clean S as permission to clear the current editor.
                instrumentation.waitForIdleSync()
                main {
                    val waiting = fixture.model.state.value
                    assertEquals(draft, waiting.draft)
                    assertEquals(original, waiting.text)
                    assertEquals(admitted.editorAdmission, waiting.editorAdmission)
                    assertFalse(waiting.loading)
                    assertTrue(waiting.checkpointing)
                    assertTrue(fixture.model.canRedoEditorHistory)
                }
                assertEquals(1, publications.get())
                release.countDown()
                fixture.await { it.draft == null && !it.loading && !it.checkpointing &&
                    it.writesReady && !it.recoveryChecking && it.drafts.any { summary -> summary.id == draft.id } }
                val persisted = MarkdownDraftStore(directory).load(draft.id)
                assertEquals(original, persisted.text)
                assertEquals(draft.revision + 2, persisted.revision)
                assertEquals(2, publications.get())
                main { fixture.model.openDraft(draft.id) }
                fixture.await { it.draft?.id == draft.id && !it.loading && it.writesReady }
                assertEquals(original, fixture.model.state.value.text)
                assertEquals(persisted, fixture.model.state.value.draft)
                assertFalse(fixture.model.state.value.dirty)
                assertTrue(fixture.model.state.value.editorAdmission > admitted.editorAdmission)
                assertEquals(2, publications.get())
            } finally { release.countDown() }
        }
    }

    @Test fun failedOlderCheckpointAfterUndoKeepsCurrentEditorAndDoesNotNavigateOrRetry() {
        Fixture().use { fixture ->
            val original = "retained after failed leave\n"
            val suffix = "accepted A\n"
            val edited = original + suffix
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "undo-failed-leave.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val draft = requireNotNull(admitted.draft)
            val directory = File(fixture.root, "markdown-drafts")
            val field = Any()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val failNextSync = java.util.concurrent.atomic.AtomicBoolean(false)
            val syncFailures = java.util.concurrent.atomic.AtomicInteger()
            val recoverySyncs = java.util.concurrent.atomic.AtomicInteger()
            val failure = java.io.IOException("Synthetic published-checkpoint directory-sync failure")
            val owner = AtomicReference<Job>()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                val first = publications.incrementAndGet() == 1
                if (first) {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                // A replace exception after a successful move is reconciled as success by the store.
                // Fail the actual durability receipt, armed only after this first publication.
                if (first) failNextSync.set(true)
            }, syncDirectory = {
                if (failNextSync.compareAndSet(true, false)) {
                    syncFailures.incrementAndGet()
                    throw failure
                }
                if (syncFailures.get() != 0) recoverySyncs.incrementAndGet()
            })
            try {
                main {
                    MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                    fixture.model.bindEditorHistoryField(field, draft.id, admitted.editorAdmission)
                    val anchor = requireNotNull(fixture.model.beginEditorHistoryMutation(field))
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, edited)
                    fixture.model.finishEditorHistoryMutation(anchor, original.length, "", suffix,
                        MarkdownEditHistory.Selection(original.length, original.length),
                        MarkdownEditHistory.Selection(edited.length, edited.length), MarkdownEditHistory.Merge.NONE)
                    fixture.model.requestCheckpoint()
                    owner.set(requireNotNull(checkpointOwner(fixture.model)))
                }
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main {
                    val undo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                    val accepted = edited.replaceRange(undo.start, undo.start + undo.removed.length, undo.inserted)
                    assertEquals(original, accepted)
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, accepted)
                    assertTrue(fixture.model.finishEditorHistoryReplay(field, undo, accepted, undo.selection))
                    assertFalse(fixture.model.state.value.dirty)
                    assertTrue(fixture.model.state.value.checkpointing)
                    fixture.model.showDrafts()
                }
                instrumentation.waitForIdleSync()
                main {
                    val waiting = fixture.model.state.value
                    assertEquals(draft, waiting.draft)
                    assertEquals(original, waiting.text)
                    assertEquals(admitted.editorAdmission, waiting.editorAdmission)
                    assertFalse(waiting.loading)
                    assertTrue(waiting.checkpointing)
                }
                assertEquals(1, publications.get())
                release.countDown()
                runBlocking { withTimeout(20_000) { requireNotNull(owner.get()).join() } }
                // The one-shot sync failure allows the ordinary recovery listing to finish.
                // A recovered catalog does not authorize the queued navigation or retry A.
                fixture.await { it.writesReady && !it.recoveryChecking && !it.checkpointing }
                instrumentation.waitForIdleSync()
                main {
                    val retained = fixture.model.state.value
                    assertEquals(draft, retained.draft)
                    assertEquals(original, retained.text)
                    assertEquals(admitted.editorAdmission, retained.editorAdmission)
                    assertFalse(retained.loading)
                    assertFalse(retained.recoveryListing)
                    assertFalse(retained.draftsUnavailable)
                    assertNull(retained.recoveryDraft)
                    assertNull(retained.recoveryError)
                    assertTrue(retained.canReloadSavedDraft)
                    assertTrue(retained.error?.contains(failure.message.orEmpty()) == true)
                    assertTrue(retained.notice?.contains("Review draft recovery before leaving") == true)
                    assertNull(checkpointOwner(fixture.model))
                    assertTrue(MarkdownEditModel::class.java.getDeclaredField("checkpointStopped")
                        .apply { isAccessible = true }.getBoolean(fixture.model))
                    val failed = requireNotNull(MarkdownEditModel::class.java.getDeclaredField("failedCheckpoint")
                        .apply { isAccessible = true }.get(fixture.model))
                    val tail = requireNotNull(MarkdownEditModel::class.java.getDeclaredField("acceptedCheckpoint")
                        .apply { isAccessible = true }.get(fixture.model))
                    for (receipt in listOf(failed, tail)) {
                        assertEquals(draft.id, receipt.javaClass.getDeclaredField("id").apply { isAccessible = true }.get(receipt))
                        assertEquals(draft.revision, receipt.javaClass.getDeclaredField("revision").apply { isAccessible = true }.getLong(receipt))
                        assertEquals(edited, receipt.javaClass.getDeclaredField("text").apply { isAccessible = true }.get(receipt))
                    }
                    assertEquals(admitted.editorAdmission, tail.javaClass.getDeclaredField("admission")
                        .apply { isAccessible = true }.getLong(tail))
                    val observed = failed.javaClass.getDeclaredField("observedFailure")
                        .apply { isAccessible = true }.get(failed) as Exception
                    assertEquals("CheckpointDurabilityException", observed.javaClass.simpleName)
                    assertSame(failure, observed.cause)
                }
                val published = MarkdownDraftStore(directory).load(draft.id)
                assertEquals(edited, published.text)
                assertEquals(draft.revision + 1, published.revision)
                runBlocking {
                    withContext(Dispatchers.Main) {
                        assertFalse(fixture.model.canRetryStoppedCheckpoint)
                        fixture.model.retryCheckpoint()
                    }
                }
                assertEquals(published, MarkdownDraftStore(directory).load(draft.id))
                assertEquals(1, syncFailures.get())
                assertTrue(recoverySyncs.get() >= 1)
                assertEquals(1, publications.get())
                val beforeReload = recordHashes(directory)
                val failedField = MarkdownEditModel::class.java.getDeclaredField("failedCheckpoint").apply { isAccessible = true }
                val acceptedField = MarkdownEditModel::class.java.getDeclaredField("acceptedCheckpoint").apply { isAccessible = true }
                val stoppedField = MarkdownEditModel::class.java.getDeclaredField("checkpointStopped").apply { isAccessible = true }
                val retainedFailure = requireNotNull(failedField.get(fixture.model))
                val retainedTail = requireNotNull(acceptedField.get(fixture.model))
                ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                    var route: NativeReaderEditRoute? = null
                    try {
                        scenario.onActivity { activity ->
                            val created = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                            route = created
                            activity.setContentView(created.view); created.bind(true)
                        }
                        instrumentation.waitForIdleSync()
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            assertFalse(fixture.model.state.value.dirty)
                            assertEquals(original, requireNotNull(editor(current.view)).text.toString())
                            val reload = requireNotNull(button(current.view, "Reload saved draft"))
                            assertTrue(reload is NativeMaterialButtonView)
                            assertEquals(View.VISIBLE, reload.visibility)
                            assertTrue(reload.isShown); assertTrue(reload.isEnabled)
                            reload.requestRectangleOnScreen(android.graphics.Rect(0, 0, reload.width, reload.height), true)
                            val visible = android.graphics.Rect()
                            assertTrue(reload.getGlobalVisibleRect(visible))
                            assertTrue(visible.width() > 0 && visible.height() > 0)
                            assertTrue(reload.performClick())
                            val dialog = requireNotNull(current.currentReloadDialog)
                            assertTrue(dialog.isShowing)
                            assertTrue(requireNotNull(button(requireNotNull(dialog.window).decorView, "Cancel")).performClick())
                        }
                        instrumentation.waitForIdleSync()
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            assertNull(current.currentReloadDialog)
                            assertEquals(original, requireNotNull(editor(current.view)).text.toString())
                            val cancelled = fixture.model.state.value
                            assertEquals(draft, cancelled.draft)
                            assertEquals(original, cancelled.text)
                            assertEquals(admitted.editorAdmission, cancelled.editorAdmission)
                            assertFalse(cancelled.dirty)
                            assertTrue(cancelled.canReloadSavedDraft)
                            assertSame(retainedFailure, failedField.get(fixture.model))
                            assertSame(retainedTail, acceptedField.get(fixture.model))
                            assertTrue(stoppedField.getBoolean(fixture.model))
                        }
                        assertEquals(beforeReload, recordHashes(directory))
                        assertEquals(published, MarkdownDraftStore(directory).load(draft.id))
                        assertEquals(1, publications.get())
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            assertTrue(requireNotNull(button(current.view, "Reload saved draft")).performClick())
                            val dialog = requireNotNull(current.currentReloadDialog)
                            assertTrue(dialog.isShowing)
                            assertTrue(requireNotNull(button(requireNotNull(dialog.window).decorView, "Discard and reload")).performClick())
                        }
                        fixture.await { it.editorAdmission > admitted.editorAdmission && !it.dirty &&
                            !it.checkpointing && it.writesReady && !it.recoveryChecking }
                        instrumentation.waitForIdleSync()
                        scenario.onActivity {
                            val current = requireNotNull(route)
                            val reloaded = fixture.model.state.value
                            assertEquals(published, reloaded.draft)
                            assertEquals(edited, reloaded.text)
                            assertEquals(edited, requireNotNull(editor(current.view)).text.toString())
                            assertFalse(reloaded.canReloadSavedDraft)
                            assertNull(reloaded.error)
                            assertNull(current.currentReloadDialog)
                            assertEquals(View.GONE, requireNotNull(button(current.view, "Reload saved draft")).visibility)
                            assertNull(failedField.get(fixture.model))
                            assertNull(acceptedField.get(fixture.model))
                            assertFalse(stoppedField.getBoolean(fixture.model))
                            assertNull(checkpointOwner(fixture.model))
                        }
                        assertEquals(beforeReload, recordHashes(directory))
                        assertEquals(published, MarkdownDraftStore(directory).load(draft.id))
                        assertEquals(1, syncFailures.get())
                        assertEquals(1, publications.get())
                    } finally { scenario.onActivity { route?.dispose() } }
                }
            } finally { release.countDown() }
        }
    }

    @Test fun explicitRetryAfterUnpublishedLifecycleCheckpointSerializesLatestTextAndAcceptedTail() {
        Fixture().use { fixture ->
            val original = "# Original\n"
            val bytes = original.toByteArray()
            val failedText = "# First edit\n"
            val retryText = "# Latest at Retry\n"
            val tail = "# Edit during Retry\n"
            main { fixture.model.begin { MarkdownEditSource(bytes, "retry.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val directory = File(fixture.root, "markdown-drafts")
            val draft = requireNotNull(fixture.model.state.value.draft)
            val retryEntered = CountDownLatch(1)
            val releaseRetry = CountDownLatch(1)
            val attempts = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                when (attempts.incrementAndGet()) {
                    1 -> throw java.io.IOException("Fixture failed before the first move")
                    2 -> {
                        retryEntered.countDown()
                        check(releaseRetry.await(20, TimeUnit.SECONDS))
                    }
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            try {
                main {
                    MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                    fixture.model.updateText(failedText)
                    fixture.model.requestCheckpoint()
                }
                fixture.await { it.writesReady && !it.recoveryChecking && !it.checkpointing && it.error != null }
                assertEquals(draft, MarkdownDraftStore(directory).load(draft.id))
                runBlocking {
                    withContext(Dispatchers.Main) {
                        assertTrue(fixture.model.canRetryStoppedCheckpoint)
                        fixture.model.updateText(retryText)
                        assertFalse(fixture.model.flushForLeave())
                        assertEquals(1, attempts.get())
                        fixture.model.retryCheckpoint()
                    }
                }
                assertTrue(retryEntered.await(20, TimeUnit.SECONDS))
                runBlocking {
                    withContext(Dispatchers.Main) {
                        fixture.model.retryCheckpoint()
                        assertEquals(2, attempts.get())
                        fixture.model.updateText(tail)
                        fixture.model.requestCheckpoint()
                    }
                }
                releaseRetry.countDown()
                fixture.await { !it.dirty && !it.checkpointing && it.draft?.revision == draft.revision + 2 }
                fixture.flush()
                val stored = MarkdownDraftStore(directory).load(draft.id)
                assertEquals(tail, stored.text)
                assertEquals(draft.revision + 2, stored.revision)
                assertEquals(draft.source, stored.source)
                assertEquals(3, attempts.get())
                assertNull(fixture.model.state.value.error)
                main { assertFalse(fixture.model.canRetryStoppedCheckpoint) }
            } finally {
                releaseRetry.countDown()
            }
        }
    }

    @Test fun explicitRetryPreservesIndependentRevisionEvenWhenItMatchesTheFailedText() {
        Fixture().use { fixture ->
            val bytes = "# Original\n".toByteArray()
            val failedText = "# Same bytes from another writer\n"
            val localText = "# Keep my newer unsaved text\n"
            main { fixture.model.begin { MarkdownEditSource(bytes, "retry-conflict.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val draft = requireNotNull(fixture.model.state.value.draft)
            val directory = File(fixture.root, "markdown-drafts")
            val attempts = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { _, _ ->
                attempts.incrementAndGet()
                throw java.io.IOException("Fixture failed before the move")
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                fixture.model.updateText(failedText)
                fixture.model.requestCheckpoint()
            }
            fixture.await { it.writesReady && !it.recoveryChecking && !it.checkpointing && it.error != null }
            val independentStore = MarkdownDraftStore(directory)
            val independent = independentStore.checkpoint(draft.id, draft.revision, failedText)
            val retry = runBlocking {
                withContext(Dispatchers.Main) {
                    assertTrue(fixture.model.canRetryStoppedCheckpoint)
                    fixture.model.updateText(localText)
                    fixture.model.retryCheckpoint()
                    requireNotNull(checkpointOwner(fixture.model))
                }
            }
            runBlocking { withTimeout(20_000) { retry.join() } }
            assertEquals(independent, independentStore.load(draft.id))
            assertEquals(localText, fixture.model.state.value.text)
            assertTrue(fixture.model.state.value.dirty)
            assertEquals(1, attempts.get())
            main { assertFalse(fixture.model.canRetryStoppedCheckpoint) }
        }
    }

    @Test fun closingEditorWhileOlderCheckpointRunsPersistsTheAcceptedUndoTail() {
        Fixture().use { fixture ->
            val original = "saved before close\n"
            val suffix = "accepted A\n"
            val edited = original + suffix
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "undo-close.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val draft = requireNotNull(admitted.draft)
            val directory = File(fixture.root, "markdown-drafts")
            val field = Any()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (publications.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            try {
                main {
                    MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                    fixture.model.bindEditorHistoryField(field, draft.id, admitted.editorAdmission)
                    val anchor = requireNotNull(fixture.model.beginEditorHistoryMutation(field))
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, edited)
                    fixture.model.finishEditorHistoryMutation(anchor, original.length, "", suffix,
                        MarkdownEditHistory.Selection(original.length, original.length),
                        MarkdownEditHistory.Selection(edited.length, edited.length), MarkdownEditHistory.Merge.NONE)
                    fixture.model.requestCheckpoint()
                }
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main {
                    val undo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                    val accepted = edited.replaceRange(undo.start, undo.start + undo.removed.length, undo.inserted)
                    assertEquals(original, accepted)
                    fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, accepted)
                    assertTrue(fixture.model.finishEditorHistoryReplay(field, undo, accepted, undo.selection))
                    assertFalse(fixture.model.state.value.dirty)
                    assertTrue(fixture.model.state.value.checkpointing)
                }
                val tasks = fixture.clearOwner()
                assertTrue(tasks.any { it.isActive })
                release.countDown()
                runBlocking { withTimeout(20_000) { tasks.forEach { it.join() } } }
                val persisted = MarkdownDraftStore(directory).load(draft.id)
                assertEquals(original, persisted.text)
                assertEquals(draft.revision + 2, persisted.revision)
                assertEquals(2, publications.get())
                assertEquals(original, fixture.model.state.value.text)
                assertEquals(persisted, fixture.model.state.value.draft)
                assertFalse(fixture.model.state.value.dirty)
                assertNull(checkpointOwner(fixture.model))
            } finally { release.countDown() }
        }
    }

    @Test fun unchangedAbandonedAndRejectedUndoRedoKeepAcceptedTextAndHistoryAvailable() {
        Fixture().use { fixture ->
            val original = "saved\n"
            val suffix = "typed"
            val edited = original + suffix
            val bytes = original.toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "rejected-undo.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val admitted = fixture.model.state.value
            val draft = requireNotNull(admitted.draft)
            val field = Any()
            main {
                fixture.model.bindEditorHistoryField(field, draft.id, admitted.editorAdmission)
                val anchor = requireNotNull(fixture.model.beginEditorHistoryMutation(field))
                fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, edited)
                fixture.model.finishEditorHistoryMutation(anchor, original.length, "", suffix,
                    MarkdownEditHistory.Selection(original.length, original.length),
                    MarkdownEditHistory.Selection(edited.length, edited.length), MarkdownEditHistory.Merge.NONE)
                val abandoned = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                fixture.model.abandonEditorHistoryReplay(field, abandoned)
                assertEquals(edited, fixture.model.state.value.text)
                assertTrue(fixture.model.canUndoEditorHistory)
                assertFalse(fixture.model.canRedoEditorHistory)
                val rejectedUndo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                // The widget rejected the replacement: there is no accepted-text callback.
                assertFalse(fixture.model.finishEditorHistoryReplay(field, rejectedUndo, edited,
                    MarkdownEditHistory.Selection(edited.length, edited.length)))
                assertEquals(edited, fixture.model.state.value.text)
                assertTrue(fixture.model.canUndoEditorHistory)
                assertFalse(fixture.model.canRedoEditorHistory)
                val undo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.UNDO))
                val accepted = edited.replaceRange(undo.start, undo.start + undo.removed.length, undo.inserted)
                assertEquals(original, accepted)
                fixture.model.retainEditorCommit(draft.id, admitted.editorAdmission, accepted)
                assertTrue(fixture.model.finishEditorHistoryReplay(field, undo, accepted, undo.selection))
                assertTrue(fixture.model.canRedoEditorHistory)
                assertFalse(fixture.model.canUndoEditorHistory)
                val rejectedRedo = requireNotNull(fixture.model.prepareEditorHistoryReplay(field, MarkdownEditHistory.Direction.REDO))
                assertFalse(fixture.model.finishEditorHistoryReplay(field, rejectedRedo, original, undo.selection))
                assertEquals(original, fixture.model.state.value.text)
                assertTrue(fixture.model.canRedoEditorHistory)
                assertFalse(fixture.model.canUndoEditorHistory)
                assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                assertEquals(draft, fixture.model.state.value.draft)
            }
            assertEquals(original, MarkdownDraftStore(File(fixture.root, "markdown-drafts")).load(draft.id).text)
        }
    }

    @Test fun finalCheckpointCapturesRetainedImeCommitBeforeClearAndRejectsInputAfterClose() {
        Fixture().use { fixture ->
            val bytes = "original\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "final.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val id = requireNotNull(fixture.model.state.value.draft).id
            val directory = File(fixture.root, "markdown-drafts")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val publications = java.util.concurrent.atomic.AtomicInteger()
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (publications.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                fixture.model.updateText("accepted A\n") // Let the ordinary debounce own A before the final handoff.
            }
            try {
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main {
                    fixture.model.updateText("accepted B\n"); fixture.model.requestCheckpoint()
                    // A retained IME callback arrives after the stop request, before clear captures it.
                    fixture.model.retainEditorCommit(id, fixture.model.state.value.editorAdmission, "accepted C\n")
                    assertEquals("accepted C\n", fixture.model.state.value.text)
                }
                val tasks = fixture.clearOwner()
                assertTrue(tasks.any { it.isActive })
                release.countDown()
                runBlocking { withTimeout(20_000) { tasks.forEach { it.join() } } }
                assertEquals(2, publications.get())
                assertEquals("accepted C\n", MarkdownDraftStore(directory).load(id).text)
                val settled = fixture.model.state.value
                val records = recordHashes(directory)
                assertNull(settled.notice)
                main {
                    fixture.model.retainEditorCommit(id, settled.editorAdmission, "unaccepted D\n")
                    fixture.model.requestCheckpoint()
                }
                assertEquals("accepted C\n", fixture.model.state.value.text)
                assertSame(settled.draft, fixture.model.state.value.draft)
                assertFalse(fixture.model.state.value.dirty)
                assertNotNull(fixture.model.state.value.notice)
                assertNull(checkpointOwner(fixture.model))
                assertEquals(2, publications.get())
                assertEquals(records, recordHashes(directory))
                fixture.restart()
                fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
                main { fixture.model.openDraft(id) }
                fixture.await { it.draft?.id == id && !it.loading }
                assertEquals("accepted C\n", fixture.model.state.value.text)
            } finally { release.countDown() }
        }
    }

    @Test fun finalCheckpointDoesNotRegainRevokedRecoveryAuthorityAfterClear() {
        Fixture().use { fixture ->
            val bytes = "saved\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "held.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val directory = File(fixture.root, "markdown-drafts")
            val id = requireNotNull(fixture.model.state.value.draft).id
            val before = recordHashes(directory)
            val mutex = storeMutex(fixture.model)
            runBlocking { mutex.lock() }
            var released = false
            try {
                main {
                    fixture.model.updateText("accepted but recovery held\n"); fixture.model.requestCheckpoint()
                    fixture.model.retryRecovery()
                    assertFalse(fixture.model.state.value.writesReady)
                }
                val tasks = fixture.clearOwner()
                mutex.unlock(); released = true
                runBlocking { withTimeout(20_000) { tasks.forEach { it.join() } } }
                assertEquals(before, recordHashes(directory))
                assertEquals("saved\n", MarkdownDraftStore(directory).load(id).text)
                assertEquals("accepted but recovery held\n", fixture.model.state.value.text)
            } finally { if (!released) mutex.unlock() }
        }
    }

    @Test fun failedFinalCheckpointKeepsNewerAcceptedTextAndTerminatesWithoutRetry() {
        Fixture().use { fixture ->
            val bytes = "saved\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "failure.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val directory = File(fixture.root, "markdown-drafts")
            val id = requireNotNull(fixture.model.state.value.draft).id
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val attempts = java.util.concurrent.atomic.AtomicInteger()
            val failure = java.io.IOException("synthetic final checkpoint failure")
            val injected = MarkdownDraftStore(directory, replace = { _, _ ->
                attempts.incrementAndGet(); entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                throw failure
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                fixture.model.updateText("accepted A\n"); fixture.model.requestCheckpoint()
            }
            try {
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main { fixture.model.updateText("newer accepted B\n"); fixture.model.requestCheckpoint() }
                val tasks = fixture.clearOwner()
                release.countDown()
                runBlocking { withTimeout(20_000) { tasks.forEach { it.join() } } }
                assertEquals(1, attempts.get())
                assertEquals("saved\n", MarkdownDraftStore(directory).load(id).text)
                assertEquals("newer accepted B\n", fixture.model.state.value.text)
                assertTrue(fixture.model.state.value.error?.contains(failure.message.orEmpty()) == true)
                assertTrue(fixture.model.state.value.dirty)
                assertFalse(fixture.model.state.value.writesReady)
                assertNull(checkpointOwner(fixture.model))
                val failed = MarkdownEditModel::class.java.getDeclaredField("failedCheckpoint").apply { isAccessible = true }
                val accepted = MarkdownEditModel::class.java.getDeclaredField("acceptedCheckpoint").apply { isAccessible = true }
                val receipt = requireNotNull(failed.get(fixture.model))
                val tail = requireNotNull(accepted.get(fixture.model))
                val error = fixture.model.state.value.error
                val records = recordHashes(directory)
                main {
                    fixture.model.retainEditorCommit(id, fixture.model.state.value.editorAdmission, "unaccepted terminal C\n")
                    fixture.model.requestCheckpoint()
                }
                assertEquals("newer accepted B\n", fixture.model.state.value.text)
                assertSame(receipt, failed.get(fixture.model))
                assertSame(tail, accepted.get(fixture.model))
                assertEquals(error, fixture.model.state.value.error)
                assertNotNull(fixture.model.state.value.notice)
                assertNull(checkpointOwner(fixture.model))
                assertEquals(1, attempts.get())
                assertEquals(records, recordHashes(directory))
            } finally { release.countDown() }
        }
    }

    @Test fun delayedCheckpointCannotEraseANewerPreviewFailure() {
        Fixture().use { fixture ->
            val bytes = "original\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "draft.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val store = MarkdownDraftStore(File(fixture.root, "markdown-drafts"), replace = { from, to ->
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            main {
                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, store)
                fixture.model.updateText("<div>".repeat(80) + "deep" + "</div>".repeat(80))
                fixture.model.requestCheckpoint()
            }
            try {
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                main { fixture.model.showPreview(true) }
                fixture.await { !it.previewLoading && it.error?.startsWith("Preview unavailable") == true }
                val diagnostic = fixture.model.state.value.error
                release.countDown()
                fixture.await { !it.checkpointing && !it.dirty }
                assertSame(diagnostic, fixture.model.state.value.error)
                assertNull(fixture.model.state.value.preview)
                ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                    var route: NativeReaderEditRoute? = null
                    var retryKey = -1L
                    try {
                        scenario.onActivity { activity ->
                            val current = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                                .also { route = it }
                            activity.setContentView(current.view); current.bind(true)
                            val retry = requireNotNull(button(current.view, "Retry"))
                            assertEquals(View.VISIBLE, retry.visibility)
                            assertTrue(retry.isEnabled)
                            val previousKey = fixture.model.state.value.previewKey
                            assertTrue(retry.performClick())
                            retryKey = fixture.model.state.value.previewKey
                            assertEquals(previousKey + 1L, retryKey)
                            assertNull(fixture.model.state.value.error)
                            assertTrue(fixture.model.state.value.previewLoading)
                            current.bind(true)
                            assertEquals(View.GONE, retry.visibility)
                            // A retained native click must recheck eligibility after its error clears.
                            // The parser cannot publish its result within this same Main callback.
                            retry.performClick()
                            assertEquals("A stale Retry must not restart the current preview", retryKey,
                                fixture.model.state.value.previewKey)
                            assertNull(fixture.model.state.value.error)
                            assertTrue(fixture.model.state.value.previewLoading)
                        }
                        fixture.await { !it.previewLoading && it.error?.startsWith("Preview unavailable") == true }
                        assertEquals("The genuine parser failure belongs to the single admitted retry", retryKey,
                            fixture.model.state.value.previewKey)
                    } finally { scenario.onActivity { route?.dispose() } }
                }
            } finally { release.countDown() }
        }
    }

    @Test fun editorPreviewRethemesDiagramPaperWithAppAppearanceWithoutChangingDraft() {
        Fixture().use { fixture ->
            val bytes = "# Owned theme preview\n\n```mermaid\nflowchart LR\n A[Draft] --> B[Preview]\n```\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "theme-preview.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            main { fixture.model.showPreview(true) }
            fixture.await { it.preview != null && !it.previewLoading }
            val state = fixture.model.state.value
            val canonicalPreview = requireNotNull(state.preview)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                var appearance = AppTheme.DARK
                fun diagramPaper(view: View): Int? {
                    if (!view.isShown) return null
                    if (view is ImageView && !view.isLayoutRequested && view.width > 0 && view.height > 0) {
                        val bitmap = (view.drawable as? BitmapDrawable)?.bitmap
                        if (bitmap != null && !bitmap.isRecycled) return bitmap.getPixel(0, 0)
                    }
                    if (view is ViewGroup) for (index in 0 until view.childCount)
                        diagramPaper(view.getChildAt(index))?.let { return it }
                    return null
                }
                fun awaitPaper(expected: Int) {
                    val deadline = SystemClock.uptimeMillis() + 20_000
                    var observed: Int? = null
                    while (SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity {
                            val preview = NativeReaderEditRoute::class.java.getDeclaredField("preview")
                                .apply { isAccessible = true }.get(route) as NativeReaderTextView
                            observed = diagramPaper(preview)
                        }
                        if (observed == expected) return
                        SystemClock.sleep(25)
                    }
                    assertEquals("Preview diagram paper must follow the current app appearance", expected, observed)
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { appearance })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    for (theme in listOf(AppTheme.DARK, AppTheme.LIGHT, AppTheme.DARK)) {
                        scenario.onActivity {
                            appearance = theme
                            route.bind(true)
                            modeChoice(route.view, "Preview", selected = true, enabled = false)
                        }
                        awaitPaper(DocumentColors.palette(ThemeSettings().resolved(theme == AppTheme.DARK)).background)
                        assertSame("Appearance must retain the parsed canonical preview", canonicalPreview, fixture.model.state.value.preview)
                        assertEquals(state.previewKey, fixture.model.state.value.previewKey)
                        assertEquals(state.text, fixture.model.state.value.text)
                        assertEquals(state.draft?.id, fixture.model.state.value.draft?.id)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun retainedEditorRestoresSelectionAfterRouteRecreationAndKeepsEditableAcrossPreview() {
        Fixture().use { fixture ->
            val bytes = ("# Retained editor\n\n" + (0 until 80).joinToString("\n\n") {
                "Paragraph $it keeps enough ordinary text to scroll and review the draft."
            } + "\n\n```mermaid\nflowchart LR\n  A --> B\n```").toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "draft.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                val saved = Bundle()
                var retained: android.text.Editable? = null
                lateinit var retainedEdit: NativeChip
                lateinit var retainedPreview: NativeChip
                var oldBinding: MarkdownTextViewportBinding? = null
                lateinit var expected: TextPosition
                val checkpointGate = MarkdownEditModel::class.java.getDeclaredField("checkpointMutex")
                    .apply { isAccessible = true }.get(fixture.model) as Mutex
                var checkpointGateHeld = false
                var primaryFailure: Throwable? = null
                lateinit var visibleState: MarkdownEditState
                lateinit var visibleRow: View
                var visibleGeneration = 0L
                var hiddenPreparation: Job? = null
                val hiddenPublications = mutableListOf<Int>()
                var observedRows: androidx.recyclerview.widget.RecyclerView.Adapter<*>? = null
                val hiddenObserver = object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
                    override fun onChanged() { hiddenPublications += requireNotNull(observedRows).itemCount }
                }
                fun preview() = NativeReaderEditRoute::class.java.getDeclaredField("preview")
                    .apply { isAccessible = true }.get(route) as NativeReaderTextView
                fun binding() = NativeReaderEditRoute::class.java.getDeclaredField("viewportBinding")
                    .apply { isAccessible = true }.get(route) as MarkdownTextViewportBinding?
                fun awaitViewport(condition: (NativeReaderTextView) -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 20_000
                    while (SystemClock.uptimeMillis() < deadline) {
                        var ready = false
                        scenario.onActivity {
                            val view = preview()
                            val restoring = NativeReaderTextView::class.java.getDeclaredField("restoring")
                                .apply { isAccessible = true }.getBoolean(view)
                            val preparing = NativeReaderTextView::class.java.getDeclaredField("prepare")
                                .apply { isAccessible = true }.get(view) as Job?
                            val zooming = NativeReaderTextView::class.java.getDeclaredField("zoomAnimator")
                                .apply { isAccessible = true }.get(view) as android.animation.ValueAnimator?
                            ready = preparing?.isActive != true && zooming?.isRunning != true && !restoring &&
                                !view.isLayoutRequested && !view.isComputingLayout && view.childCount > 0 && condition(view)
                        }
                        if (ready) return
                        SystemClock.sleep(25)
                    }
                    error("Preview viewport did not settle")
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        retainedEdit = modeChoice(route.view, "Edit", selected = true, enabled = false)
                        retainedPreview = modeChoice(route.view, "Preview", selected = false, enabled = true)
                        assertTrue(button(route.view, "Save copy") is NativeMaterialButtonView)
                        val palette = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.SYSTEM)).palette
                        assertEquals(palette.accent, retainedEdit.currentTextColor)
                        route.bind(false)
                        modeChoice(route.view, "Edit", selected = true, enabled = false)
                        modeChoice(route.view, "Preview", selected = false, enabled = false)
                        assertFalse(fixture.model.state.value.previewVisible)
                        route.bind(true)
                        val field = requireNotNull(editor(route.view))
                        // Keep the real checkpoint publication until the visible preview has settled.
                        check(checkpointGate.tryLock()); checkpointGateHeld = true
                        field.append("\n\nUnsaved source selection remains owned.")
                        field.setSelection(2, 10); retained = field.text
                        fixture.model.requestCheckpoint()
                        requireNotNull(button(route.view, "Preview")).performClick()
                    }
                    fixture.await { it.preview != null && !it.previewLoading }
                    awaitViewport { true }
                    scenario.onActivity { activity ->
                        assertSame(retainedEdit, modeChoice(route.view, "Edit", selected = false, enabled = true))
                        assertSame(retainedPreview, modeChoice(route.view, "Preview", selected = true, enabled = false))
                        val palette = NativeControlStyle(NativeReaderTheme.palette(activity, AppTheme.SYSTEM)).palette
                        assertEquals(palette.accent, retainedPreview.currentTextColor)
                        visibleState = fixture.model.state.value
                        assertTrue(visibleState.dirty)
                        assertEquals(1, requireNotNull(visibleState.preview).diagrams().size)
                        visibleRow = requireNotNull(preview().getChildAt(0))
                        visibleGeneration = NativeReaderTextView::class.java.getDeclaredField("generation")
                            .apply { isAccessible = true }.getLong(preview())
                        checkpointGate.unlock(); checkpointGateHeld = false
                    }
                    fixture.await { !it.dirty && !it.checkpointing }
                    scenario.onActivity {
                        // A genuine status-only publication must retain the visible prepared rows.
                        route.bind(true)
                        assertSame(visibleState.preview, fixture.model.state.value.preview)
                        assertEquals(visibleState.previewKey, fixture.model.state.value.previewKey)
                        assertEquals(visibleGeneration, NativeReaderTextView::class.java.getDeclaredField("generation")
                            .apply { isAccessible = true }.getLong(preview()))
                        assertSame(visibleRow, preview().getChildAt(0))
                        preview().scrollBy(0, preview().height)
                        val action = preview().createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                        assertTrue(preview().performAccessibilityAction(action.id, null))
                    }
                    awaitViewport { it.captureInteractionViewport().zoom == 1.25f && it.captureInteractionViewport().offset > 0 }
                    scenario.onActivity {
                        expected = preview().captureViewport()
                        assertTrue(expected.offset > 0); assertEquals(1.25f, expected.zoom, 0f)
                        oldBinding = requireNotNull(binding())
                        observedRows = requireNotNull(preview().adapter).also { it.registerAdapterDataObserver(hiddenObserver) }
                        requireNotNull(button(route.view, "Edit")).performClick(); route.bind(true)
                        hiddenPreparation = NativeReaderTextView::class.java.getDeclaredField("prepare")
                            .apply { isAccessible = true }.get(preview()) as Job?
                        assertSame(retainedEdit, modeChoice(route.view, "Edit", selected = true, enabled = false))
                        assertSame(retainedPreview, modeChoice(route.view, "Preview", selected = false, enabled = true))
                        val field = requireNotNull(editor(route.view))
                        assertSame(retained, field.text)
                        assertEquals(2, field.selectionStart); assertEquals(10, field.selectionEnd)
                    }
                    // Let the exact hidden preparation finish instead of cancelling it by reopening immediately.
                    runBlocking { requireNotNull(hiddenPreparation).join() }
                    assertFalse("Hidden preparation must complete normally", requireNotNull(hiddenPreparation).isCancelled)
                    scenario.onActivity {
                        assertEquals(View.GONE, preview().visibility)
                        assertTrue("The retained adapter must publish the hidden transition", hiddenPublications.isNotEmpty())
                        assertTrue("Edit must not republish the old preview rows", hiddenPublications.all { it == 0 })
                        assertEquals(0, requireNotNull(preview().adapter).itemCount)
                        assertNull(fixture.model.state.value.preview)
                        assertEquals(expected, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW))
                        requireNotNull(observedRows).unregisterAdapterDataObserver(hiddenObserver); observedRows = null
                        val field = requireNotNull(editor(route.view))
                        assertSame(retained, field.text)
                        assertEquals(2, field.selectionStart); assertEquals(10, field.selectionEnd)
                        requireNotNull(button(route.view, "Preview")).performClick()
                    }
                    fixture.await { it.preview != null && !it.previewLoading }
                    awaitViewport { it.captureInteractionViewport() == expected }
                    scenario.onActivity {
                        assertEquals(expected.offset, preview().captureViewport().offset)
                        assertFalse(fixture.model.ownsTextViewport(requireNotNull(oldBinding)))
                        fixture.model.rememberTextViewport(requireNotNull(oldBinding), TextPosition())
                        assertEquals(expected, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW))
                        oldBinding = requireNotNull(binding())
                        route.saveState(saved)
                        assertFalse("Preview must not save source focus", saved.containsKey("markdownSourceFocusAdmission"))
                        route.dispose()
                        assertFalse(retainedEdit.isEnabled); assertFalse(retainedEdit.performClick())
                        assertFalse(retainedPreview.isEnabled); assertFalse(retainedPreview.performClick())
                    }
                    scenario.recreate()
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        // The real host restores before mounting and activating the route.
                        route.restoreState(saved); activity.setContentView(route.view); route.bind(true)
                        assertFalse(requireNotNull(editor(route.view)).hasFocus())
                        assertFalse(fixture.model.ownsTextViewport(requireNotNull(oldBinding)))
                        fixture.model.rememberTextViewport(requireNotNull(oldBinding), TextPosition())
                        assertEquals(expected, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW))
                    }
                    awaitViewport { it.captureInteractionViewport() == expected }
                    scenario.onActivity {
                        assertEquals(expected.offset, preview().captureViewport().offset)
                        val field = requireNotNull(editor(route.view))
                        assertEquals(2, field.selectionStart); assertEquals(10, field.selectionEnd)
                        val currentEditable = field.text
                        requireNotNull(button(route.view, "Edit")).performClick(); route.bind(true)
                        field.append("\n\nA new source revision resets the old preview position.")
                        field.setSelection(2, 10)
                        requireNotNull(button(route.view, "Preview")).performClick()
                        assertSame(currentEditable, field.text)
                        assertEquals(2, field.selectionStart); assertEquals(10, field.selectionEnd)
                    }
                    fixture.await { it.preview != null && !it.previewLoading }
                    awaitViewport { it.captureInteractionViewport() == TextPosition() }
                    scenario.onActivity { assertEquals(0, preview().captureViewport().offset) }

                    val sourceSaved = Bundle()
                    var sourceText = ""
                    scenario.onActivity {
                        requireNotNull(button(route.view, "Edit")).performClick(); route.bind(true)
                        val field = requireNotNull(editor(route.view))
                        field.setSelection(2, 10)
                        assertTrue(field.requestFocusFromTouch())
                        sourceText = field.text.toString()
                    }
                    // Activity save can follow Stop, after lifecycle binding disables editor input.
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                    scenario.onActivity {
                        route.saveState(sourceSaved)
                        assertTrue(sourceSaved.containsKey("markdownSourceFocusAdmission"))
                        route.dispose()
                    }
                    scenario.recreate()
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        route.restoreState(sourceSaved)
                        activity.setContentView(route.view); route.bind(true)
                    }
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                    var restoredFocus = false
                    fixture.await {
                        scenario.onActivity {
                            val field = requireNotNull(editor(route.view))
                            restoredFocus = field.isAttachedToWindow && field.hasFocus()
                        }
                        restoredFocus
                    }
                    assertTrue("The previously owned source must regain focus after recreation", restoredFocus)
                    scenario.onActivity { activity ->
                        val field = requireNotNull(editor(route.view))
                        assertEquals(sourceText, field.text.toString())
                        assertEquals(sourceText, fixture.model.state.value.text)
                        assertEquals(2, field.selectionStart); assertEquals(10, field.selectionEnd)
                        val editable = field.text
                        val previewControl = requireNotNull(button(route.view, "Preview"))
                        assertTrue(previewControl.requestFocusFromTouch())
                        route.bind(true)
                        assertTrue("Consumed restoration cannot steal later keyboard control focus", previewControl.hasFocus())
                        assertFalse(field.hasFocus())
                        assertSame(editable, field.text)
                        val controlsSaved = Bundle().also(route::saveState)
                        assertFalse("A focused action must not be serialized as source focus",
                            controlsSaved.containsKey("markdownSourceFocusAdmission"))

                        route.dispose()
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        route.restoreState(sourceSaved)
                        val outside = readerAction(activity, "Other control", nativeSystemControlPalette(activity)) {}
                        activity.setContentView(android.widget.FrameLayout(activity).apply {
                            addView(route.view, android.widget.FrameLayout.LayoutParams(-1, -1))
                            addView(outside, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM))
                        })
                        assertTrue(outside.requestFocusFromTouch())
                        route.bind(true)
                        assertTrue("A competing Activity sibling must keep its focus", outside.hasFocus())
                        assertFalse(requireNotNull(editor(route.view)).hasFocus())
                        assertEquals(sourceText, requireNotNull(editor(route.view)).text.toString())
                        route.bind(true)
                        assertTrue("Suppressed restoration must not replay on another bind", outside.hasFocus())
                        outside.close()
                    }
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    var cleanupFailure: Throwable? = null
                    fun cleanup(action: () -> Unit) {
                        try { action() } catch (failure: Throwable) {
                            val primary = primaryFailure ?: cleanupFailure
                            if (primary == null) cleanupFailure = failure
                            else if (primary !== failure) primary.addSuppressed(failure)
                        }
                    }
                    cleanup { scenario.onActivity {
                        observedRows?.unregisterAdapterDataObserver(hiddenObserver); observedRows = null
                    } }
                    cleanup { scenario.onActivity {
                        if (checkpointGateHeld) { checkpointGate.unlock(); checkpointGateHeld = false }
                    } }
                    cleanup { scenario.onActivity { route.dispose() } }
                    cleanupFailure?.let { throw it }
                }
            }
        }
    }

    @Test fun previewDisclosesEveryFidelityWarningWithoutChangingSourceSelection() {
        Fixture().use { fixture ->
            val bytes = "<math><mi>x</mi></math>\n\n![Reference diagram](https://example.invalid/diagram.png)\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "preview-warnings.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            main { fixture.model.showPreview(true) }
            fixture.await { it.preview != null && !it.previewLoading }
            val warnings = requireNotNull(fixture.model.state.value.preview).warnings
            assertEquals(listOf("Active and unsupported embedded HTML is omitted.",
                "External and embedded Markdown images are represented by their alternative text."), warnings)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                var routeCreated = false
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        routeCreated = true
                        activity.setContentView(route.view); route.bind(true)
                        val source = requireNotNull(editor(route.view))
                        val retainedSource = source.text
                        source.setSelection(3, 9)
                        val diagnostic = NativeReaderEditRoute::class.java.getDeclaredField("errorText")
                            .apply { isAccessible = true }.get(route) as TextView
                        val show = requireNotNull(button(route.view, "Show details"))
                        assertEquals(View.VISIBLE, show.visibility)
                        // The status keeps its concise summary; all warnings are disclosed on demand.
                        assertEquals(View.GONE, diagnostic.visibility)
                        assertTrue(show.performClick())
                        assertEquals(View.VISIBLE, diagnostic.visibility)
                        assertEquals(Int.MAX_VALUE, diagnostic.maxLines)
                        assertNull(diagnostic.ellipsize)
                        assertEquals(warnings.joinToString("\n"), diagnostic.text.toString())
                        val retainedDiagnostic = diagnostic.text as Spannable
                        Selection.setSelection(retainedDiagnostic, 0, 8)
                        route.bind(true)
                        assertSame(retainedDiagnostic, diagnostic.text)
                        assertEquals(0, Selection.getSelectionStart(diagnostic.text))
                        assertEquals(8, Selection.getSelectionEnd(diagnostic.text))
                        assertSame(retainedSource, source.text)
                        assertEquals(bytes.toString(Charsets.UTF_8), source.text.toString())
                        assertEquals(3, source.selectionStart)
                        assertEquals(9, source.selectionEnd)
                        assertTrue(requireNotNull(button(route.view, "Edit")).performClick())
                        route.bind(true)
                        assertFalse(fixture.model.state.value.previewVisible)
                        assertEquals(View.GONE, diagnostic.visibility)
                        assertEquals(View.GONE, requireNotNull(button(route.view, "Hide details")).visibility)
                        assertSame(retainedSource, source.text)
                        assertEquals(3, source.selectionStart)
                        assertEquals(9, source.selectionEnd)
                    }
                } finally { scenario.onActivity { if (routeCreated) route.dispose() } }
            }
        }
    }

    @Test fun editedTextInvalidatesItsPreviewInEveryEmissionWithoutRetiringAnInspectedPreview() {
        Fixture().use { fixture ->
            fun observeMutation(action: () -> Unit): List<MarkdownEditState> {
                val observed = mutableListOf<MarkdownEditState>()
                main {
                    // Resume in the setter so Main-thread conflation cannot hide an intermediate state.
                    val observer = fixture.model.viewModelScope.launch(Dispatchers.Unconfined,
                        start = CoroutineStart.UNDISPATCHED) {
                        fixture.model.state.collect { observed += it }
                    }
                    try { action() } finally { observer.cancel() }
                }
                return observed
            }
            fun assertInvalidated(text: String, action: () -> Unit) {
                val previous = fixture.model.state.value
                val oldPreview = requireNotNull(previous.preview)
                val observed = observeMutation(action)
                assertSame(previous, observed.first())
                val changed = observed.filter { it.text == text }
                assertTrue("The edit must publish its new text", changed.isNotEmpty())
                assertNull("The first new-text state must retire the old preview", changed.first().preview)
                assertTrue(changed.first().previewLoading)
                assertTrue("No new-text emission may expose the old preview", changed.none { it.preview === oldPreview })
            }
            val bytes = "![Original image](https://example.invalid/old.png)\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "preview-currentness.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            main { fixture.model.showPreview(true) }
            fixture.await { it.preview != null && !it.previewLoading }
            assertTrue(requireNotNull(fixture.model.state.value.preview).warnings.isNotEmpty())
            val edited = "# Changed source\n"
            assertInvalidated(edited) { fixture.model.updateText(edited) }
            fixture.await { it.preview != null && !it.previewLoading }
            assertTrue(requireNotNull(fixture.model.state.value.preview).warnings.isEmpty())
            fixture.flush()

            val directory = File(fixture.root, "markdown-drafts")
            File(directory, "${UUID.randomUUID()}.draft").writeText("bad")
            main { fixture.model.retryRecovery() }
            fixture.await { !it.writesReady && !it.recoveryChecking && it.recoveryInspection != null }
            assertNull(fixture.model.state.value.recoveryDraft)
            assertTrue(fixture.model.state.value.previewVisible)
            val localId = requireNotNull(fixture.model.state.value.draft).id
            val admission = fixture.model.state.value.editorAdmission
            val retained = "$edited\nFinal admitted IME input\n"
            assertInvalidated(retained) { fixture.model.retainEditorCommit(localId, admission, retained) }
            fixture.await { it.preview != null && !it.previewLoading }
            assertTrue(requireNotNull(fixture.model.state.value.preview).plainText.contains("Final admitted IME input"))

            val pin = requireNotNull(fixture.model.state.value.recoveryInspection).drafts.single { it.id == localId }
            main { fixture.model.openInspectedDraft(pin) }
            fixture.await { it.recoveryDraft?.pin == pin && !it.loading }
            main { fixture.model.showPreview(true) }
            fixture.await { it.preview != null && !it.previewLoading }
            val inspected = fixture.model.state.value
            val position = TextPosition(offset = 3, fraction = .25f, zoom = 1.5f)
            main {
                val lease = requireNotNull(fixture.model.bindTextViewport(inspected.previewKey, MarkdownTextViewportKind.PREVIEW))
                fixture.model.rememberTextViewport(lease, position)
            }
            val finalRetained = "$retained\nAnother admitted input\n"
            val observed = observeMutation { fixture.model.retainEditorCommit(localId, admission, finalRetained) }
                .filter { it.text == finalRetained }
            assertTrue(observed.isNotEmpty())
            observed.forEach {
                assertEquals(edited, it.displayedText)
                assertSame(inspected.recoveryDraft, it.recoveryDraft)
                assertSame(inspected.preview, it.preview)
                assertEquals(inspected.previewKey, it.previewKey)
                assertFalse(it.previewLoading)
            }
            main { assertEquals(position, fixture.model.textViewportPosition(MarkdownTextViewportKind.PREVIEW)) }
        }
    }


    @Test fun externalEditorBackPreservesCheckpointOwnershipAndRestoresWithoutTheOriginal() {
        for (failSync in listOf(false, true)) {
            ReaderPersistenceTest().Fixture().use { readerFixture ->
                val original = "# External Back fixture\n\nRetained draft.\n"
                val edited = original + "accepted editor marker\n"
                val source = File(readerFixture.context.root, "external-back.md").apply { writeText(original) }
                readerFixture.launch(width = 0)
                readerFixture.act { it.open(Uri.fromFile(source)) }
                readerFixture.await { it.canEditMarkdown && !it.loading && it.readerVisible }
                Fixture().use { fixture ->
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val publications = java.util.concurrent.atomic.AtomicInteger()
                    val failNextSync = java.util.concurrent.atomic.AtomicBoolean()
                    val failure = java.io.IOException("Synthetic external-Back directory-sync failure")
                    val directory = File(fixture.root, "markdown-drafts")
                    val injected = MarkdownDraftStore(directory, replace = { from, to ->
                        val first = publications.incrementAndGet() == 1
                        if (first) { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        if (first && failSync) failNextSync.set(true)
                    }, syncDirectory = { if (failNextSync.compareAndSet(true, false)) throw failure })
                    ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                        var app: NativeReaderApp? = null
                        var external = true
                        var exits = 0
                        var heldRestore: Mutex? = null
                        fun mount(activity: ReaderTestActivity, saved: Bundle? = null) {
                            app = NativeReaderApp(activity, readerFixture.reader, null,
                                onOpen = {}, onExport = { _, _ -> }, onShare = {}, onChooseStorage = {}, onPrint = {},
                                onLibraryAccess = {}, onInternalOpen = { external = false }, onFullscreen = {},
                                externalDocument = { external }, savedState = saved, editing = fixture.model,
                                onExternalBack = { identity ->
                                    assertEquals(readerFixture.reader.documentId, identity)
                                    assertFalse(fixture.model.state.value.dirty)
                                    assertFalse(fixture.model.state.value.checkpointing)
                                    exits++
                                    true
                                }).also { activity.setContentView(it.view); it.start() }
                        }
                        fun stack(): List<String> = Bundle().also { requireNotNull(app).saveState(it) }
                            .getStringArrayList("nativeReaderRoutes").orEmpty()
                        try {
                            scenario.onActivity { activity -> mount(activity) }
                            fixture.await {
                                var ready = false
                                main { ready = nativeTestViews(requireNotNull(app).view).any {
                                    it.contentDescription?.toString() == "Edit Markdown" && it.isShown && it.isEnabled
                                } }
                                ready
                            }
                            main {
                                assertTrue(nativeTestViews(requireNotNull(app).view).single {
                                    it.contentDescription?.toString() == "Edit Markdown" && it.isShown
                                }.performClick())
                                assertTrue("Editing the external document keeps its entry origin", external)
                            }
                            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
                            val draft = requireNotNull(fixture.model.state.value.draft)
                            main {
                                MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
                                    .set(fixture.model, injected)
                                fixture.model.updateText(edited)
                                fixture.model.requestCheckpoint()
                            }
                            assertTrue(entered.await(20, TimeUnit.SECONDS))
                            main {
                                assertTrue(requireNotNull(app).back())
                                assertEquals(listOf("home", "reader", "edit"), stack())
                                assertTrue(requireNotNull(editor(requireNotNull(app).view)).isShown)
                                assertFalse(requireNotNull(editor(requireNotNull(app).view)).isEnabled)
                                assertEquals(0, exits)
                                // A newer external request arrives while the old editor's leave awaits its writer.
                                readerFixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                                    .setDataAndType(Uri.parse("content://fixture.invalid/newer-external-back"), "text/markdown"))
                            }
                            release.countDown()
                            fixture.await {
                                var enabled = false
                                main { enabled = editor(requireNotNull(app).view)?.isEnabled == true }
                                !it.checkpointing && !it.recoveryChecking && enabled
                            }
                            val saved = Bundle()
                            main {
                                assertEquals("A superseded leave must not pop or finish", listOf("home", "reader", "edit"), stack())
                                assertEquals(0, exits)
                                assertEquals(edited, fixture.model.state.value.text)
                                val pending = requireNotNull(readerFixture.reader.pendingExternalOpen.value)
                                assertTrue(readerFixture.reader.consumeExternalOpen(pending))
                                if (failSync) {
                                    assertTrue(fixture.model.state.value.error?.contains(failure.message.orEmpty()) == true)
                                    assertTrue(fixture.model.state.value.dirty)
                                    val mounted = NativeReaderHost::class.java.getDeclaredField("mounted")
                                        .apply { isAccessible = true }.get(requireNotNull(app).view) as Map<*, *>
                                    val route = mounted["edit"] as NativeReaderEditRoute
                                    assertTrue(requireNotNull(button(route.view, "Reload saved draft")).performClick())
                                    assertTrue(requireNotNull(route.currentReloadDialog).isShowing)
                                    assertTrue(requireNotNull(app).back())
                                    assertNull("Back dismisses the editor dialog before attempting leave", route.currentReloadDialog)
                                    assertEquals(edited, fixture.model.state.value.text)
                                    assertEquals(0, exits)
                                    assertTrue(requireNotNull(app).back())
                                    assertEquals(0, exits)
                                    assertEquals(listOf("home", "reader", "edit"), stack())
                                } else {
                                    requireNotNull(app).saveState(saved)
                                    saved.putBoolean("externalDocument", external)
                                    assertTrue(requireNotNull(app).back())
                                }
                            }
                            assertEquals(original, source.readText())
                            if (!failSync) {
                                assertEquals(edited, MarkdownDraftStore(directory).load(draft.id).text)
                                fixture.await {
                                    var returned = false
                                    main { returned = stack() == listOf("home", "reader") }
                                    returned
                                }
                                main {
                                    assertEquals(0, exits)
                                    assertTrue(external)
                                    assertTrue(requireNotNull(app).back())
                                    assertEquals(1, exits)
                                    assertTrue(readerFixture.reader.readerVisible)
                                    requireNotNull(app).dispose()
                                }
                                // Fresh models model process restoration; the original is deliberately unavailable.
                                assertTrue(source.delete())
                                readerFixture.launch(width = 0)
                                fixture.restart()
                                fixture.await { it.hydrated && !it.loading && !it.recoveryChecking }
                                main { heldRestore = storeMutex(fixture.model).also { assertTrue(it.tryLock()) } }
                                scenario.recreate()
                                scenario.onActivity { activity ->
                                    external = saved.getBoolean("externalDocument")
                                    mount(activity, saved)
                                    assertEquals(listOf("home", "edit"), stack())
                                    assertTrue(requireNotNull(app).back())
                                    assertEquals(1, exits)
                                    assertFalse(requireNotNull(editor(requireNotNull(app).view)).isEnabled)
                                }
                                main { requireNotNull(heldRestore).unlock(); heldRestore = null }
                                fixture.await {
                                    var finished = false
                                    main { finished = exits == 2 }
                                    finished
                                }
                                main {
                                    assertEquals(draft.id, fixture.model.state.value.draft?.id)
                                    assertEquals(edited, fixture.model.state.value.text)
                                    assertNull(readerFixture.reader.source)
                                    assertEquals(0L, readerFixture.reader.documentId)
                                    assertFalse(readerFixture.reader.readerVisible)
                                    assertTrue(requireNotNull(app).back())
                                    assertEquals(2, exits)
                                }
                            }
                        } finally {
                            release.countDown()
                            main { heldRestore?.unlock(); app?.dispose() }
                        }
                    }
                }
            }
        }
    }

    private fun externalOpenEditorApp(activity: ReaderTestActivity, reader: ReaderModel,
        editing: MarkdownEditModel, saved: Bundle = Bundle().apply {
            putStringArrayList("nativeReaderRoutes", arrayListOf("home", "edit"))
        }): NativeReaderApp = NativeReaderApp(activity, reader, null,
        onOpen = {}, onExport = { _, _ -> }, onShare = {}, onChooseStorage = {}, onPrint = {},
        onLibraryAccess = {}, onInternalOpen = {}, onFullscreen = {},
        externalDocument = { false }, savedState = saved, editing = editing).also {
            activity.setContentView(it.view)
            it.start()
        }

    @Test fun externalOpenBarrierWaitsForAcceptedCheckpointWithoutHidingTheEditor() {
        ReaderPersistenceTest().Fixture().use { readerFixture ->
            readerFixture.launch(width = 0)
            Fixture().use { fixture ->
                val original = "owned editor before external open\n"
                val edited = original + "accepted local text\n"
                val bytes = original.toByteArray()
                main { fixture.model.begin { MarkdownEditSource(bytes, "external-held.md", MarkdownSourceCodec.hash(bytes)) } }
                fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
                val admitted = fixture.model.state.value
                val draft = requireNotNull(admitted.draft)
                val directory = File(fixture.root, "markdown-drafts")
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val publications = java.util.concurrent.atomic.AtomicInteger()
                val injected = MarkdownDraftStore(directory, replace = { from, to ->
                    if (publications.incrementAndGet() == 1) {
                        entered.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                    }
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                })
                ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                    var app: NativeReaderApp? = null
                    var admission: kotlinx.coroutines.Deferred<Boolean>? = null
                    var queued: android.content.Intent? = null
                    try {
                        scenario.onActivity { activity ->
                            app = externalOpenEditorApp(activity, readerFixture.reader, fixture.model)
                        }
                        fixture.await {
                            var shown = false
                            main { shown = editor(requireNotNull(app).view)?.isShown == true }
                            shown
                        }
                        main {
                            MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                            fixture.model.updateText(edited)
                            fixture.model.requestCheckpoint()
                        }
                        assertTrue(entered.await(20, TimeUnit.SECONDS))
                        main {
                            // This real navigation waits behind the held checkpoint before setting
                            // loading=true. A ready-looking current buffer must not bypass its admission.
                            fixture.model.openDraft(draft.id)
                            assertFalse(fixture.model.state.value.loading)
                            assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                            readerFixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                                .setDataAndType(Uri.parse("content://fixture.invalid/external-held"), "text/markdown"))
                            queued = requireNotNull(readerFixture.reader.pendingExternalOpen.value)
                            admission = fixture.model.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                                requireNotNull(app).prepareExternalOpen()
                            }
                        }
                        instrumentation.waitForIdleSync()
                        main {
                            assertFalse(requireNotNull(admission).isCompleted)
                            assertEquals(draft, fixture.model.state.value.draft)
                            assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                            assertEquals(edited, fixture.model.state.value.text)
                            assertTrue(fixture.model.state.value.checkpointing)
                            assertFalse(fixture.model.state.value.loading)
                            assertTrue(requireNotNull(editor(requireNotNull(app).view)).isShown)
                            assertFalse(requireNotNull(editor(requireNotNull(app).view)).isEnabled)
                            assertSame(queued, readerFixture.reader.pendingExternalOpen.value)
                            assertNull(readerFixture.reader.source)
                        }
                        // A second external admission must refuse this route's own in-flight leave;
                        // it must not start another flush or consume either queued request.
                        assertFalse(runBlocking { withTimeout(20_000) {
                            withContext(Dispatchers.Main) { requireNotNull(app).prepareExternalOpen() }
                        } })
                        assertEquals(1, publications.get())
                        release.countDown()
                        assertTrue(runBlocking { withTimeout(20_000) { requireNotNull(admission).await() } })
                        val persisted = MarkdownDraftStore(directory).load(draft.id)
                        assertEquals(edited, persisted.text)
                        assertEquals(draft.revision + 1, persisted.revision)
                        assertEquals(1, publications.get())
                        main {
                            assertEquals(persisted, fixture.model.state.value.draft)
                            assertTrue("Queued openDraft must finish its actual admission before external acceptance",
                                fixture.model.state.value.editorAdmission > admitted.editorAdmission)
                            assertEquals(edited, fixture.model.state.value.text)
                            assertFalse(fixture.model.state.value.loading)
                            assertFalse(fixture.model.state.value.dirty)
                            assertFalse(fixture.model.state.value.checkpointing)
                            assertTrue(requireNotNull(editor(requireNotNull(app).view)).isShown)
                            assertTrue(requireNotNull(editor(requireNotNull(app).view)).isEnabled)
                            // Admission alone neither consumes the request nor opens its URI.
                            assertSame(queued, readerFixture.reader.pendingExternalOpen.value)
                            assertNull(readerFixture.reader.source)
                        }
                    } finally {
                        release.countDown()
                        main { app?.dispose(); admission?.cancel() }
                        runBlocking { withTimeout(20_000) { admission?.join() } }
                    }
                }
            }
        }
    }

    @Test fun externalOpenBarrierKeepsFailedCheckpointAndCurrentEditorVisible() {
        ReaderPersistenceTest().Fixture().use { readerFixture ->
            readerFixture.launch(width = 0)
            Fixture().use { fixture ->
                val original = "owned editor before failed external open\n"
                val edited = original + "accepted text with uncertain durability\n"
                val bytes = original.toByteArray()
                main { fixture.model.begin { MarkdownEditSource(bytes, "external-failed.md", MarkdownSourceCodec.hash(bytes)) } }
                fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
                val admitted = fixture.model.state.value
                val draft = requireNotNull(admitted.draft)
                val directory = File(fixture.root, "markdown-drafts")
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val publications = java.util.concurrent.atomic.AtomicInteger()
                val failNextSync = java.util.concurrent.atomic.AtomicBoolean()
                val failures = java.util.concurrent.atomic.AtomicInteger()
                val failure = java.io.IOException("Synthetic external-open checkpoint directory-sync failure")
                val injected = MarkdownDraftStore(directory, replace = { from, to ->
                    val first = publications.incrementAndGet() == 1
                    if (first) {
                        entered.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                    }
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    if (first) failNextSync.set(true)
                }, syncDirectory = {
                    if (failNextSync.compareAndSet(true, false)) {
                        failures.incrementAndGet()
                        throw failure
                    }
                })
                ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                    var app: NativeReaderApp? = null
                    var admission: kotlinx.coroutines.Deferred<Boolean>? = null
                    var queued: android.content.Intent? = null
                    try {
                        scenario.onActivity { activity -> app = externalOpenEditorApp(activity, readerFixture.reader, fixture.model) }
                        fixture.await {
                            var shown = false
                            main { shown = editor(requireNotNull(app).view)?.isShown == true }
                            shown
                        }
                        main {
                            MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                            fixture.model.updateText(edited)
                            fixture.model.requestCheckpoint()
                        }
                        assertTrue(entered.await(20, TimeUnit.SECONDS))
                        main {
                            readerFixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                                .setDataAndType(Uri.parse("content://fixture.invalid/external-failed"), "text/markdown"))
                            queued = requireNotNull(readerFixture.reader.pendingExternalOpen.value)
                            admission = fixture.model.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                                requireNotNull(app).prepareExternalOpen()
                            }
                        }
                        instrumentation.waitForIdleSync()
                        main { assertFalse(requireNotNull(admission).isCompleted) }
                        release.countDown()
                        assertFalse(runBlocking { withTimeout(20_000) { requireNotNull(admission).await() } })
                        fixture.await { !it.checkpointing && !it.recoveryChecking }
                        main {
                            val current = fixture.model.state.value
                            assertEquals(draft.id, current.draft?.id)
                            assertEquals(admitted.editorAdmission, current.editorAdmission)
                            assertEquals(edited, current.text)
                            assertTrue(current.dirty)
                            assertTrue(current.error?.contains(failure.message.orEmpty()) == true)
                            assertTrue(current.notice?.contains("Review draft recovery before leaving") == true)
                            assertTrue(requireNotNull(editor(requireNotNull(app).view)).isShown)
                            assertTrue(MarkdownEditModel::class.java.getDeclaredField("checkpointStopped")
                                .apply { isAccessible = true }.getBoolean(fixture.model))
                            assertNotNull(MarkdownEditModel::class.java.getDeclaredField("failedCheckpoint")
                                .apply { isAccessible = true }.get(fixture.model))
                            // This calls the real App barrier, not Main's collector: App must not consume.
                            // Main separately consumes a failed same request to prevent automatic retry.
                            assertSame(queued, readerFixture.reader.pendingExternalOpen.value)
                            assertNull(readerFixture.reader.source)
                        }
                        assertEquals(1, publications.get())
                        assertEquals(1, failures.get())
                    } finally {
                        release.countDown()
                        main { app?.dispose(); admission?.cancel() }
                        runBlocking { withTimeout(20_000) { admission?.join() } }
                    }
                }
            }
        }
    }

    @Test fun externalOpenQueueRejectsSupersededRequestAndDisposedOrPausedHost() {
        ReaderPersistenceTest().Fixture().use { readerFixture ->
            readerFixture.launch(width = 0)
            Fixture().use { fixture ->
                val original = "owned editor across host recreation\n"
                val edited = original + "accepted while first request waits\n"
                val bytes = original.toByteArray()
                main { fixture.model.begin { MarkdownEditSource(bytes, "external-recreated.md", MarkdownSourceCodec.hash(bytes)) } }
                fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
                val admitted = fixture.model.state.value
                val draft = requireNotNull(admitted.draft)
                val directory = File(fixture.root, "markdown-drafts")
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val publications = java.util.concurrent.atomic.AtomicInteger()
                val injected = MarkdownDraftStore(directory, replace = { from, to ->
                    if (publications.incrementAndGet() == 1) {
                        entered.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                    }
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                })
                ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                    var app: NativeReaderApp? = null
                    var oldAdmission: kotlinx.coroutines.Deferred<Boolean>? = null
                    var first: android.content.Intent? = null
                    var latest: android.content.Intent? = null
                    val saved = Bundle()
                    val firstUri = Uri.parse("content://fixture.invalid/external-first")
                    val latestUri = Uri.parse("content://fixture.invalid/external-latest")
                    try {
                        scenario.onActivity { activity -> app = externalOpenEditorApp(activity, readerFixture.reader, fixture.model) }
                        fixture.await {
                            var shown = false
                            main { shown = editor(requireNotNull(app).view)?.isShown == true }
                            shown
                        }
                        main {
                            MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }.set(fixture.model, injected)
                            fixture.model.updateText(edited)
                            fixture.model.requestCheckpoint()
                        }
                        assertTrue(entered.await(20, TimeUnit.SECONDS))
                        main {
                            val incoming = android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(firstUri, "text/markdown")
                            readerFixture.reader.queueExternalOpen(incoming)
                            first = requireNotNull(readerFixture.reader.pendingExternalOpen.value)
                            incoming.setDataAndType(latestUri, "text/plain")
                            assertEquals(firstUri, requireNotNull(first).data)
                            assertEquals("text/markdown", requireNotNull(first).type)
                            val oldApp = requireNotNull(app)
                            oldAdmission = fixture.model.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                                oldApp.prepareExternalOpen()
                            }
                            readerFixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                                .setDataAndType(latestUri, "text/markdown"))
                            latest = requireNotNull(readerFixture.reader.pendingExternalOpen.value)
                            assertFalse(readerFixture.reader.consumeExternalOpen(requireNotNull(first)))
                            readerFixture.reader.restoreExternalOpen(first)
                            assertSame(latest, readerFixture.reader.pendingExternalOpen.value)
                            oldApp.saveState(saved)
                            assertTrue(NativeReaderApp.restoresEditor(saved))
                            oldApp.dispose()
                            app = null
                        }
                        assertFalse(requireNotNull(oldAdmission).isCompleted)
                        scenario.recreate()
                        scenario.onActivity { activity -> app = externalOpenEditorApp(activity, readerFixture.reader, fixture.model, saved) }
                        fixture.await {
                            var shown = false
                            main { shown = editor(requireNotNull(app).view)?.isShown == true }
                            shown
                        }
                        scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                        assertFalse(runBlocking { withContext(Dispatchers.Main) { requireNotNull(app).prepareExternalOpen() } })
                        main {
                            assertSame(latest, readerFixture.reader.pendingExternalOpen.value)
                            assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                            assertEquals(edited, fixture.model.state.value.text)
                            assertNull(readerFixture.reader.source)
                        }
                        release.countDown()
                        assertFalse(runBlocking { withTimeout(20_000) { requireNotNull(oldAdmission).await() } })
                        assertEquals(edited, MarkdownDraftStore(directory).load(draft.id).text)
                        scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                        assertTrue(runBlocking { withTimeout(20_000) {
                            withContext(Dispatchers.Main) { requireNotNull(app).prepareExternalOpen() }
                        } })
                        main {
                            assertSame(latest, readerFixture.reader.pendingExternalOpen.value)
                            assertFalse(readerFixture.reader.consumeExternalOpen(requireNotNull(first)))
                            assertTrue(readerFixture.reader.consumeExternalOpen(requireNotNull(latest)))
                            assertNull(readerFixture.reader.pendingExternalOpen.value)
                            readerFixture.reader.restoreExternalOpen(first)
                            assertNull(readerFixture.reader.pendingExternalOpen.value)
                            assertTrue(requireNotNull(editor(requireNotNull(app).view)).isShown)
                            assertEquals(draft.id, fixture.model.state.value.draft?.id)
                            assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                            assertFalse(fixture.model.state.value.dirty)
                            assertNull(readerFixture.reader.source)
                        }
                        assertEquals(1, publications.get())
                        // Direct production App/queue APIs only. This does not simulate Main's
                        // collectLatest cancellation or execute its onNewIntent/openIntent wiring.
                    } finally {
                        release.countDown()
                        main { app?.dispose(); oldAdmission?.cancel() }
                        runBlocking { withTimeout(20_000) { oldAdmission?.join() } }
                    }
                }
            }
        }
    }

    @Test fun currentManagedLeaveKeepsTheSameEditorForCancelledAAndAcceptedB() {
        Fixture().use { fixture ->
            val bytes = "same physical editor\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "managed.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var a: NativeReaderEditRoute.ManagedLeave
                lateinit var b: NativeReaderEditRoute.ManagedLeave
                val answeredA = CountDownLatch(1)
                val answeredB = CountDownLatch(1)
                val replies = mutableListOf<Pair<String, Boolean>>()
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        assertTrue(ime.beginBatchEdit())
                        assertTrue(ime.setComposingText("composed ", 1))
                        a = requireNotNull(route.holdManagedLeave({
                            route.view.isAttachedToWindow && route.view.rootView === activity.window.decorView.rootView
                        }, { true }) { replies += "A" to it; answeredA.countDown() })
                        route.bind(true) // ordinary redraw must not turn an unchanged hold into a refusal
                        a.start()
                        assertFalse(ime.commitText("retired A", 1))
                    }
                    assertTrue(answeredA.await(20, TimeUnit.SECONDS))
                    scenario.onActivity { activity ->
                        assertTrue(a.consume()); assertTrue(a.getAsBoolean())
                        val id = fixture.model.state.value.draft?.id
                        val admission = fixture.model.state.value.editorAdmission
                        a.release() // cancel before publication, not before the accepted checkpoint
                        assertFalse(a.getAsBoolean()); assertSame(field, editor(route.view))
                        assertTrue(field.isEnabled)
                        val fresh = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        assertTrue(fresh.commitText("fresh ", 1))
                        assertEquals(id, fixture.model.state.value.draft?.id)
                        assertEquals(admission, fixture.model.state.value.editorAdmission)
                        b = requireNotNull(route.holdManagedLeave({
                            route.view.isAttachedToWindow && route.view.rootView === activity.window.decorView.rootView
                        }, { true }) { replies += "B" to it; answeredB.countDown() })
                        b.start()
                    }
                    assertTrue(answeredB.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertEquals(listOf("A" to true, "B" to true), replies)
                        assertTrue(b.consume()); assertFalse(b.consume())
                        a.release(); assertFalse(a.consume()); assertFalse(a.getAsBoolean())
                        assertSame(b, route.publicationFence()); assertTrue(b.getAsBoolean())
                        assertSame(field, editor(route.view))
                        assertEquals(field.text.toString(), fixture.model.state.value.text)
                        route.dispose(); assertFalse(b.getAsBoolean())
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun consumedAdmissionFailureIsOneShotAndCannotChangeTheNextMountedRequest() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var a: NativeReaderEditRoute.ManagedLeave
                lateinit var b: NativeReaderEditRoute.ManagedLeave
                var proofA = true
                val answeredA = CountDownLatch(1)
                val answeredB = CountDownLatch(1)
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        a = requireNotNull(route.holdManagedLeave({ route.view.isAttachedToWindow }, { proofA }) {
                            assertTrue(it); answeredA.countDown()
                        })
                        assertFalse(a.reportAdmissionFailure("unconsumed") { true })
                        a.start()
                    }
                    assertTrue(answeredA.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertFalse(a.reportAdmissionFailure("not taken") { true })
                        assertTrue(a.consume())
                        val text = fixture.model.state.value.text
                        val admission = fixture.model.state.value.editorAdmission
                        proofA = false // finish refused capacity after consuming; never revive approval
                        assertFalse(a.getAsBoolean())
                        assertTrue(a.reportAdmissionFailure("capacity unavailable") { true })
                        assertFalse(a.reportAdmissionFailure("duplicate") { true })
                        assertEquals("capacity unavailable", fixture.model.state.value.notice)
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                        assertEquals(admission, fixture.model.state.value.editorAdmission)
                        assertEquals(text, fixture.model.state.value.text)
                        assertSame(field, editor(route.view))
                        a.release()
                        b = requireNotNull(route.holdManagedLeave({ route.view.isAttachedToWindow }, { true }) {
                            assertTrue(it); answeredB.countDown()
                        })
                        b.start()
                    }
                    assertTrue(answeredB.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertTrue(b.consume())
                        val oldNotice = fixture.model.state.value.notice
                        assertFalse(a.reportAdmissionFailure("late A") { true })
                        assertSame(b, route.publicationFence())
                        assertFalse(b.reportAdmissionFailure("wrong resumed epoch") { false })
                        assertFalse(b.reportAdmissionFailure("withdrawn during callback") { b.release(); true })
                        assertEquals(oldNotice, fixture.model.state.value.notice)
                        assertSame(field, editor(route.view))
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun currentManagedHoldCannotAdoptAnEditOrStealBackBeforeStart() {
        Fixture().use { fixture ->
            val bytes = "held text\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "held.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                val replies = mutableListOf<Boolean>()
                var backs = 0
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val a = requireNotNull(route.holdManagedLeave({ true }, { true }, { replies += it }))
                        val original = fixture.model.state.value.text
                        fixture.model.updateText(original + "changed")
                        fixture.model.updateText(original) // equal text does not revive the original edit version
                        a.start(); assertEquals(listOf(false), replies); assertFalse(a.consume()); a.release()
                        val b = requireNotNull(route.holdManagedLeave({ true }, { true }, { replies += it }))
                        assertTrue(route.handleBack()); assertEquals(0, backs)
                        b.start(); assertFalse(b.consume()); b.release()
                        assertEquals(listOf(false, false), replies)
                        assertTrue(requireNotNull(editor(route.view)).isEnabled)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun currentManagedRetirementRefusesAConnectionInsideItsOriginalBatchDrain() {
        Fixture().use { fixture ->
            val bytes = "owned batch\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "batch.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                val answered = CountDownLatch(1)
                var drainReentries = 0
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            as android.view.inputmethod.InputConnectionWrapper
                        val connectionClass = generateSequence(ime.javaClass as Class<*>?) { it.superclass }
                            .first { type -> type.declaredFields.any { it.name == "retiring" } }
                        val retiring = connectionClass.getDeclaredField("retiring").apply { isAccessible = true }
                        val retired = connectionClass.getDeclaredField("retired").apply { isAccessible = true }
                        val previous = field.onAvailabilityChanged
                        field.onAvailabilityChanged = {
                            previous?.invoke()
                            if (retiring.getBoolean(ime) && !retired.getBoolean(ime)) {
                                drainReentries++
                                assertNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            }
                        }
                        assertTrue(ime.beginBatchEdit())
                        var nested: NativeReaderEditRoute.ManagedLeave? = null
                        val hold = requireNotNull(route.holdManagedLeave({
                            nested = route.holdManagedLeave({ true }, { true }) { error("nested request answered") }
                            true
                        }, { true }) { assertTrue(it); answered.countDown() })
                        assertNull(nested)
                        hold.start()
                    }
                    assertTrue(answered.await(20, TimeUnit.SECONDS))
                    assertTrue(drainReentries > 0)
                    scenario.onActivity {
                        val field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                        val depth = MarkdownHistoryTextField::class.java.getDeclaredField("batchDepth").apply { isAccessible = true }
                        assertEquals(0, depth.getInt(field)) // no double end or underflow
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun currentManagedWithdrawnWaiterDoesNotCancelAcceptedWriterOrApproveItsSuccessor() {
        Fixture().use { fixture ->
            val bytes = "before blocked checkpoint\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "blocked.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val answeredB = CountDownLatch(1)
            val writes = java.util.concurrent.atomic.AtomicInteger()
            val replies = mutableListOf<Pair<String, Boolean>>()
            val directory = File(fixture.root, "markdown-drafts")
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (writes.incrementAndGet() == 1) {
                    entered.countDown(); check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var a: NativeReaderEditRoute.ManagedLeave
                lateinit var b: NativeReaderEditRoute.ManagedLeave
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
                            .set(fixture.model, injected)
                        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        assertTrue(ime.commitText("accepted edit ", 1))
                        fixture.model.requestCheckpoint()
                    }
                    assertTrue(entered.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        a = requireNotNull(route.holdManagedLeave({ route.view.isAttachedToWindow }, { true }) {
                            replies += "A" to it
                        }); a.start()
                        a.release() // writer remains blocked and owned; only A's waiter is cancelled
                        assertEquals(listOf("A" to false), replies)
                        assertTrue(field.isEnabled)
                        b = requireNotNull(route.holdManagedLeave({ route.view.isAttachedToWindow }, { true }) {
                            replies += "B" to it; answeredB.countDown()
                        }); b.start()
                        assertSame(field, editor(route.view)); assertFalse(field.isEnabled)
                    }
                    release.countDown()
                    assertTrue(answeredB.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertEquals(listOf("A" to false, "B" to true), replies)
                        assertTrue(b.consume()); assertTrue(b.getAsBoolean())
                        a.start(); a.release(); assertFalse(a.consume())
                        assertSame(b, route.publicationFence()); assertFalse(field.isEnabled)
                        assertEquals(field.text.toString(), fixture.model.state.value.text)
                        assertFalse(fixture.model.state.value.dirty)
                    }
                    val state = fixture.model.state.value
                    assertEquals(state.text, MarkdownDraftStore(directory).load(requireNotNull(state.draft).id).text)
                    assertEquals(1, writes.get())
                } finally {
                    release.countDown()
                    scenario.onActivity { route.dispose() }
                }
            }
        }
    }

    @Test fun currentManagedFinalProofExceptionReleasesOnlyItsWaiter() {
        Fixture().use { fixture ->
            val bytes = "before proof failure\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "proof.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val answered = CountDownLatch(1)
            val failProof = java.util.concurrent.atomic.AtomicBoolean()
            val writes = java.util.concurrent.atomic.AtomicInteger()
            val replies = mutableListOf<Boolean>()
            val directory = File(fixture.root, "markdown-drafts")
            val injected = MarkdownDraftStore(directory, replace = { from, to ->
                if (writes.incrementAndGet() == 1) {
                    entered.countDown(); check(release.await(20, TimeUnit.SECONDS))
                }
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var pending: NativeReaderEditRoute.ManagedLeave
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        MarkdownEditModel::class.java.getDeclaredField("store").apply { isAccessible = true }
                            .set(fixture.model, injected)
                        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        assertTrue(ime.commitText("saved despite failed proof", 1))
                        fixture.model.requestCheckpoint()
                    }
                    assertTrue(entered.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        pending = requireNotNull(route.holdManagedLeave({ route.view.isAttachedToWindow }, {
                            check(!failProof.get()) { "injected final proof failure" }; true
                        }) { replies += it; answered.countDown() })
                        pending.start(); assertFalse(field.isEnabled)
                        failProof.set(true)
                    }
                    release.countDown()
                    assertTrue(answered.await(20, TimeUnit.SECONDS))
                    scenario.onActivity {
                        assertEquals(listOf(false), replies)
                        assertTrue(field.isEnabled); assertFalse(pending.consume())
                        pending.release(); assertEquals(listOf(false), replies)
                        assertNull(route.publicationFence())
                        assertFalse(fixture.model.state.value.dirty)
                    }
                    val state = fixture.model.state.value
                    assertEquals(state.text, MarkdownDraftStore(directory).load(requireNotNull(state.draft).id).text)
                    assertEquals(1, writes.get())
                } finally {
                    release.countDown()
                    scenario.onActivity { route.dispose() }
                }
            }
        }
    }
    /** Uses the real AndroidX registry and original editor/store; only the system launch
     * boundary is captured. These cases do not open or write a provider destination.
     */
    private class CopyRegistry : androidx.activity.result.ActivityResultRegistry() {
        val codes = mutableListOf<Int>()
        var launchFailure: Exception? = null
        override fun <I, O> onLaunch(requestCode: Int,
            contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I,
            options: androidx.core.app.ActivityOptionsCompat?) {
            assertTrue(contract is androidx.activity.result.contract.ActivityResultContracts.CreateDocument)
            codes += requestCode
            launchFailure?.let { throw it }
        }
    }

    private fun Fixture.copyDraft(): String {
        val bytes = "# Registry-owned copy\n".toByteArray()
        main { model.begin { MarkdownEditSource(bytes, "copy.md", MarkdownSourceCodec.hash(bytes)) } }
        await { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
        return requireNotNull(model.state.value.draft).id
    }

    @Test fun copyRegistryLateRetiredAResultCannotConsumeCurrentB() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            lateinit var registry: CopyRegistry
            lateinit var copies: MarkdownCopyPicker
            main { registry = CopyRegistry(); copies = MarkdownCopyPicker(registry, fixture.model) { true } }
            try {
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                val a = requireNotNull(fixture.model.state.value.pendingCopy).requestId
                val codeA = registry.codes.single()
                main { fixture.model.cancelPendingPicker(a, "Explicitly cancel A") }
                fixture.await { it.pendingCopy == null }
                main { copies.observe(fixture.model.state.value) }
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                val b = requireNotNull(fixture.model.state.value.pendingCopy).requestId
                val codeB = registry.codes.last()
                assertTrue(a != b); assertTrue(codeA != codeB)
                val before = recordHashes(File(fixture.root, "markdown-drafts"))
                main {
                    registry.dispatchResult(codeA, android.app.Activity.RESULT_OK,
                        android.content.Intent().setData(Uri.parse("content://fixture.invalid/late-A-never-open")))
                    registry.dispatchResult(codeA, android.app.Activity.RESULT_CANCELED, null)
                    assertEquals(b, fixture.model.state.value.pendingCopy?.requestId)
                    assertNull(fixture.model.state.value.returnedPicker)
                    assertFalse(fixture.model.state.value.writingCopy)
                }
                assertEquals(before, recordHashes(File(fixture.root, "markdown-drafts")))
                main { registry.dispatchResult(codeB, android.app.Activity.RESULT_CANCELED, null) }
                fixture.await { it.pendingCopy == null && !it.writingCopy }
                assertEquals(draft, fixture.model.state.value.draft?.id)
                assertEquals(2, registry.codes.size)
            } finally { main { copies.close() } }
        }
    }

    @Test fun copyRegistryRestoresResultBeforeRegistrationWithoutRelaunch() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            lateinit var registry: CopyRegistry
            lateinit var copies: MarkdownCopyPicker
            main { registry = CopyRegistry(); copies = MarkdownCopyPicker(registry, fixture.model) { true } }
            try {
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                val request = requireNotNull(fixture.model.state.value.pendingCopy).requestId
                val code = registry.codes.single()
                main {
                    val state = Bundle().also(registry::onSaveInstanceState)
                    copies.close()
                    registry = CopyRegistry().also { it.onRestoreInstanceState(state) }
                    // Exactly the original raw result can arrive before hydration/observation.
                    assertTrue(registry.dispatchResult(code, android.app.Activity.RESULT_CANCELED, null))
                    copies = MarkdownCopyPicker(registry, fixture.model) { true }
                    copies.observe(MarkdownEditState())
                    assertEquals(request, fixture.model.state.value.pendingCopy?.requestId)
                    copies.observe(fixture.model.state.value)
                }
                fixture.await { it.pendingCopy == null && !it.writingCopy }
                main { copies.observe(fixture.model.state.value) }
                assertTrue(registry.codes.isEmpty())
                assertEquals(draft, fixture.model.state.value.draft?.id)
            } finally { main { copies.close() } }
        }
    }

    @Test fun copyPickerWithdrawnMountAfterPreparationDoesNotLaunch() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            lateinit var registry: CopyRegistry
            lateinit var copies: MarkdownCopyPicker
            main { registry = CopyRegistry(); copies = MarkdownCopyPicker(registry, fixture.model) { true } }
            try {
                var checks = 0
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) { ++checks == 1 } } }
                fixture.await { it.pendingCopy == null && !it.preparingCopy }
                assertTrue(checks >= 2)
                assertTrue(registry.codes.isEmpty())
                assertEquals(draft, fixture.model.state.value.draft?.id)
            } finally { main { copies.close() } }
        }
    }

    @Test fun copyPickerNotResumedSettlesRequestWithoutLaunching() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            lateinit var registry: CopyRegistry
            lateinit var copies: MarkdownCopyPicker
            main { registry = CopyRegistry(); copies = MarkdownCopyPicker(registry, fixture.model) { false } }
            try {
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                fixture.await { it.pendingCopy == null && !it.preparingCopy }
                assertTrue(registry.codes.isEmpty())
                assertEquals(draft, fixture.model.state.value.draft?.id)
            } finally { main { copies.close() } }
        }
    }

    @Test fun copyPickerFailureAndUncertainLaunchKeepOriginalDistinctOutcomes() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            lateinit var registry: CopyRegistry
            lateinit var copies: MarkdownCopyPicker
            main {
                registry = CopyRegistry().apply { launchFailure = android.content.ActivityNotFoundException() }
                copies = MarkdownCopyPicker(registry, fixture.model) { true }
            }
            try {
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                fixture.await { it.pendingCopy == null && !it.preparingCopy }
                main {
                    copies.observe(fixture.model.state.value)
                    registry.launchFailure = java.io.IOException("injected uncertain framework return")
                }
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                fixture.await { it.pendingCopy?.state == MarkdownCopyState.UNKNOWN }
                val request = requireNotNull(fixture.model.state.value.pendingCopy).requestId
                main { copies.observe(fixture.model.state.value) }
                runBlocking { withContext(Dispatchers.Main) { copies.save(draft) } }
                assertEquals(2, registry.codes.size) // no automatic or repeated save retry
                assertEquals(request, fixture.model.state.value.pendingCopy?.requestId)
                assertEquals(draft, fixture.model.state.value.draft?.id)
            } finally { main { copies.close() } }
        }
    }

    @Test fun ordinaryBackSettlesCompositionAndRetiresItsOriginalBatchBeforeCheckpoint() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var ime: android.view.inputmethod.InputConnection
                val completed = CountDownLatch(1)
                val lock = storeMutex(fixture.model)
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { completed.countDown() }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    runBlocking { lock.lock() }
                    try {
                        scenario.onActivity {
                            ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            assertTrue(ime.beginBatchEdit())
                            assertTrue(ime.setComposingText("settled before Back ", 1))
                            assertTrue(route.handleBack())
                            assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text))
                            val depth = MarkdownHistoryTextField::class.java.getDeclaredField("batchDepth").apply { isAccessible = true }
                            assertEquals(0, depth.getInt(field))
                            assertFalse(ime.finishComposingText()) // retired, not merely disabled
                            assertFalse(ime.commitText("late old input", 1))
                            assertEquals(1L, completed.count)
                            assertSame(field, editor(route.view))
                        }
                        fixture.await { it.checkpointing }
                    } finally { lock.unlock() }
                    assertTrue(completed.await(20, TimeUnit.SECONDS))
                    val saved = MarkdownDraftStore(File(fixture.root, "markdown-drafts")).load(draft)
                    assertEquals(fixture.model.state.value.text, saved.text)
                    assertTrue(saved.text.contains("settled before Back "))
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun ordinaryBackFailedCompositionRetirementPreservesTheMountedEditor() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                var backs = 0
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                        val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            as android.view.inputmethod.InputConnectionWrapper
                        assertTrue(ime.setComposingText("still composing ", 1))
                        ime.setTarget(object : android.view.inputmethod.BaseInputConnection(field, true) {
                            override fun finishComposingText(): Boolean = false
                        })
                        assertTrue(route.handleBack())
                        assertEquals(0, backs)
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                        assertSame(field, editor(route.view)); assertTrue(field.isEnabled)
                        assertTrue(android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text) >= 0)
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals(0, backs)
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun ordinaryBackOwnerWithdrawalDuringCheckpointCannotPopASuccessor() {
        Fixture().use { fixture ->
            fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                var current = true
                var backs = 0
                val lock = storeMutex(fixture.model)
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM },
                            captureBackOwner = { { current } })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    runBlocking { lock.lock() }
                    try {
                        scenario.onActivity {
                            val field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                            val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            assertTrue(ime.commitText("accepted before withdrawal ", 1))
                            assertTrue(route.handleBack()); current = false
                        }
                        fixture.await { it.checkpointing }
                    } finally { lock.unlock() }
                    fixture.await { !it.checkpointing && !it.dirty }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(0, backs)
                        assertTrue(requireNotNull(editor(route.view)).isEnabled)
                        assertTrue(fixture.model.state.value.text.contains("accepted before withdrawal "))
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun standaloneDraftPreparationUsesStoredAppearanceAndOriginalModelWithoutClaimingFonts() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            val base = instrumentation.targetContext
            val name = "draft-presentation-${UUID.randomUUID()}"
            val context = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(ignored: String, mode: Int) = base.getSharedPreferences(name, mode)
            }
            val store = app.smallthingz.alldoc.state.AppAppearanceStore(context)
            val appearance = app.smallthingz.alldoc.state.AppAppearance(AppTheme.DARK, paper = false, tint = true)
            store.writeAppearance(appearance) // test thread, never main
            val completed = CountDownLatch(1)
            lateinit var preparation: DocumentDraftPreparation
            try {
                main {
                    preparation = DocumentDraftPreparation(fixture.model.viewModelScope, fixture.model, store,
                        { true }, { ready -> assertTrue(ready); completed.countDown(); true })
                    assertNull(preparation.appearance)
                    preparation.start()
                }
                assertTrue(completed.await(20, java.util.concurrent.TimeUnit.SECONDS))
                main {
                    assertEquals(appearance, preparation.appearance)
                    assertEquals(draft, fixture.model.state.value.draft?.id)
                    assertFalse(fixture.model.hasDocumentFontInteraction)
                    preparation.close()
                    assertNull(preparation.appearance)
                }
            } finally { main { preparation.close() }; base.deleteSharedPreferences(name) }
        }
    }

    @Test fun canceledPreparationAStoredValueOrErrorCannotReplaceCurrentBOrRetryItsWake() {
        for (lateFailure in listOf(false, true)) Fixture().use { fixture ->
            fixture.copyDraft()
            val base = instrumentation.targetContext
            val name = "draft-preparation-${UUID.randomUUID()}"
            val entered = CountDownLatch(1); val release = CountDownLatch(1); val bReady = CountDownLatch(1)
            val context = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(ignored: String, mode: Int): android.content.SharedPreferences {
                    check(android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
                    entered.countDown()
                    check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    if (lateFailure) throw java.io.IOException("controlled late appearance failure")
                    return base.getSharedPreferences(name, mode)
                }
            }
            val bContext = object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(ignored: String, mode: Int) = base.getSharedPreferences(name, mode)
            }
            val bStore = app.smallthingz.alldoc.state.AppAppearanceStore(bContext)
            val actual = app.smallthingz.alldoc.state.AppAppearance(AppTheme.LIGHT, paper = true, tint = false)
            bStore.writeAppearance(actual)
            lateinit var a: DocumentDraftPreparation; var b: DocumentDraftPreparation? = null
            var aPublications = 0
            try {
                main {
                    a = DocumentDraftPreparation(fixture.model.viewModelScope, fixture.model,
                        app.smallthingz.alldoc.state.AppAppearanceStore(context), { true }, { aPublications++; true })
                    a.start()
                }
                assertTrue(entered.await(20, java.util.concurrent.TimeUnit.SECONDS))
                main {
                    a.close()
                    b = DocumentDraftPreparation(fixture.model.viewModelScope, fixture.model, bStore,
                        { true }, { ready -> assertTrue(ready); bReady.countDown(); true }).also { it.start() }
                }
                assertTrue(bReady.await(20, java.util.concurrent.TimeUnit.SECONDS)) // B while A still blocked
                release.countDown()
                val field = DocumentDraftPreparation::class.java.getDeclaredField("job").apply { isAccessible = true }
                val old = field.get(a) as Job
                runBlocking { withTimeout(20_000) { old.join() } }
                main {
                    assertEquals(0, aPublications)
                    assertNull(a.appearance)
                    assertEquals(actual, b?.appearance)
                    a.start() // closed original is never automatically replayed
                    assertEquals(0, aPublications)
                }
            } finally {
                release.countDown()
                main { a.close(); b?.close() }
                val field = DocumentDraftPreparation::class.java.getDeclaredField("job").apply { isAccessible = true }
                runBlocking { withTimeout(20_000) { (field.get(a) as? Job)?.join(); b?.let { (field.get(it) as? Job)?.join() } } }
                base.deleteSharedPreferences(name)
            }
        }
    }

    @Test fun ordinaryBackNewerAcceptedTextDuringCheckpointCannotPopTheSameEditor() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                var backs = 0
                val lock = storeMutex(fixture.model)
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                    }
                    instrumentation.waitForIdleSync()
                    runBlocking { lock.lock() }
                    try {
                        scenario.onActivity {
                            val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            assertTrue(ime.commitText("first settled Back ", 1))
                            assertTrue(route.handleBack())
                        }
                        fixture.await { it.checkpointing }
                        scenario.onActivity {
                            val before = fixture.model.backIdentity()
                            val state = fixture.model.state.value
                            fixture.model.retainEditorCommit(draft, state.editorAdmission, state.text + "later accepted text")
                            assertTrue(fixture.model.backDestinationCurrent(before))
                            assertFalse(fixture.model.backContentCurrent(before))
                        }
                    } finally { lock.unlock() }
                    fixture.await { !it.checkpointing && !it.dirty }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(0, backs)
                        assertSame(field, editor(route.view))
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                        assertTrue(fixture.model.state.value.text.endsWith("later accepted text"))
                        assertTrue(field.isEnabled)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun incomingManagedLeaveRefusesTheOriginalBackCheckpointWithoutCancelingIt() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                var backs = 0
                var attemptCalls = 0
                val lock = storeMutex(fixture.model)
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {
                            assertTrue(route.hasLeaveCommitment)
                            backs++
                            route.deferBackPop() // the actual queued-Back callback never lends allowPop
                        }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                        field = requireNotNull(editor(route.view)) as MarkdownHistoryTextField
                        assertFalse(route.hasLeaveCommitment)
                    }
                    instrumentation.waitForIdleSync()
                    runBlocking { lock.lock() }
                    try {
                        scenario.onActivity {
                            val ime = requireNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                            assertTrue(ime.commitText("accepted original Back ", 1))
                            assertTrue(route.handleBack())
                        }
                        fixture.await { it.checkpointing }
                        scenario.onActivity {
                            assertTrue(route.hasLeaveCommitment)
                            assertNull(route.holdManagedLeave(
                                { attemptCalls++; true }, { attemptCalls++; true }, { attemptCalls++ }))
                            assertEquals(0, attemptCalls)
                            assertEquals(0, backs)
                            assertTrue(route.hasLeaveCommitment)
                            assertSame(field, editor(route.view))
                            assertNull(route.publicationFence())
                        }
                    } finally { lock.unlock() }
                    fixture.await { !it.checkpointing && !it.dirty }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(1, backs)
                        assertEquals(0, attemptCalls)
                        assertFalse(route.hasLeaveCommitment)
                        assertSame(field, editor(route.view))
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                    }
                    assertTrue(MarkdownDraftStore(File(fixture.root, "markdown-drafts"))
                        .load(draft).text.contains("accepted original Back "))
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun mountedPresentationRestoresSelectionWithoutReplacingTheRetainedAdmission() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            val admission = fixture.model.state.value.editorAdmission
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                val saved = Bundle()
                var backs = 0
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        val original = requireNotNull(editor(route.view))
                        assertTrue(original.requestFocus())
                        original.setSelection(3, 8)
                        route.saveState(saved)
                        assertTrue(saved.containsKey("markdownSourceFocusAdmission"))
                        route.dispose()
                        route = NativeReaderEditRoute(activity, fixture.model, { backs++ }, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view)
                        route.restoreMountedState(saved); route.bind(true)
                        val restored = requireNotNull(editor(route.view))
                        assertFalse(original === restored)
                        assertEquals(3, restored.selectionStart); assertEquals(8, restored.selectionEnd)
                        assertTrue(restored.hasFocus())
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                        assertEquals(admission, fixture.model.state.value.editorAdmission)
                        assertNull(route.publicationFence()) // selection is not leave approval
                        assertEquals(0, backs)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun mountedPresentationForOldDraftCannotReopenItOverCurrentDraft() {
        Fixture().use { fixture ->
            val old = fixture.copyDraft()
            val saved = Bundle().apply {
                putString("markdownDraft", old); putInt("markdownSelectionStart", 2); putInt("markdownSelectionEnd", 7)
                putLong("markdownSourceFocusAdmission", fixture.model.state.value.editorAdmission)
            }
            val bytes = "# Different currently admitted draft\n".toByteArray()
            main { fixture.model.begin { MarkdownEditSource(bytes, "current.md", MarkdownSourceCodec.hash(bytes)) } }
            fixture.await { it.draft != null && it.draft.id != old && !it.loading && it.writesReady }
            val before = fixture.model.state.value
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        requireNotNull(editor(route.view)).setSelection(1)
                        route.restoreMountedState(saved); route.bind(true)
                        assertEquals(1, requireNotNull(editor(route.view)).selectionStart)
                        assertSame(before.draft, fixture.model.state.value.draft)
                        assertEquals(before.editorAdmission, fixture.model.state.value.editorAdmission)
                        assertFalse(fixture.model.state.value.loading)
                        assertNull(route.publicationFence())
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals(before.draft?.id, fixture.model.state.value.draft?.id)
                    assertEquals(before.editorAdmission, fixture.model.state.value.editorAdmission)
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun mountedPresentationWaitsForActualHydrationAndSurvivesAnInterveningSave() {
        Fixture().use { fixture ->
            val draft = fixture.copyDraft()
            fixture.flush()
            val saved = Bundle().apply {
                putString("markdownDraft", draft); putInt("markdownSelectionStart", 4); putInt("markdownSelectionEnd", 9)
            }
            val lock = storeMutex(fixture.model)
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                lateinit var route: NativeReaderEditRoute
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model, {}, {}, { AppTheme.SYSTEM })
                        activity.setContentView(route.view); route.bind(true)
                    }
                    instrumentation.waitForIdleSync()
                    runBlocking { lock.lock() }
                    try {
                        main { fixture.model.openDraft(draft) }
                        fixture.await { it.loading && it.draft == null }
                        scenario.onActivity {
                            route.restoreMountedState(saved); route.bind(true)
                            val roundTrip = Bundle().also(route::saveState)
                            assertEquals(draft, roundTrip.getString("markdownDraft"))
                            assertEquals(4, roundTrip.getInt("markdownSelectionStart"))
                            assertEquals(9, roundTrip.getInt("markdownSelectionEnd"))
                            route.restoreMountedState(roundTrip)
                            assertNull(route.publicationFence())
                        }
                    } finally { lock.unlock() }
                    fixture.await { !it.loading && it.draft?.id == draft }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        route.bind(true)
                        val restored = requireNotNull(editor(route.view))
                        assertEquals(4, restored.selectionStart); assertEquals(9, restored.selectionEnd)
                        assertEquals(draft, fixture.model.state.value.draft?.id)
                        assertNull(route.publicationFence())
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }


    @Test fun replacedPrivateDraftLoadCannotRestoreItsStaleTarget() {
        Fixture().use { fixture ->
            val original = fixture.copyDraft()
            val lock = storeMutex(fixture.model)
            runBlocking { lock.lock() }
            try {
                main { fixture.model.openDraft(original) }
                fixture.await { it.loading && it.draft == null }
                main {
                    assertEquals(original, fixture.model.restorableDraftId())
                    fixture.model.showDrafts()
                    assertNull(fixture.model.restorableDraftId())
                }
            } finally { lock.unlock() }
            fixture.await { !it.loading && it.draft == null }
            main { assertNull(fixture.model.restorableDraftId()) }
        }
    }

    @Test fun failedPrivateDraftLoadIsNotSavedAsAnAutomaticRetry() {
        Fixture().use { fixture ->
            fixture.copyDraft()
            val failureSnapshots = mutableListOf<String?>()
            lateinit var observer: Job
            main {
                observer = fixture.model.viewModelScope.launch(Dispatchers.Unconfined,
                    start = CoroutineStart.UNDISPATCHED) {
                    fixture.model.state.collect {
                        if (it.error?.startsWith("Couldn’t open this draft") == true)
                            failureSnapshots += fixture.model.restorableDraftId()
                    }
                }
                fixture.model.openDraft("missing-registered-draft")
            }
            try {
                fixture.await { !it.loading && it.error != null }
                main {
                    assertTrue(failureSnapshots.isNotEmpty())
                    assertTrue(failureSnapshots.all { it == null })
                    assertNull(fixture.model.restorableDraftId())
                }
            } finally { main { observer.cancel() } }
        }
    }


    @Test fun draftObservationUsesHydratedModelAndOnlyChangedAvailability() {
        Fixture().use { fixture ->
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            val values = mutableListOf<Boolean>()
            lateinit var observation: MarkdownDraftObservation
            main {
                observation = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                    { true }, { values += it; true }, {})
                observation.start()
            }
            try {
                instrumentation.waitForIdleSync()
                main { assertEquals(listOf(false), values) }
                fixture.copyDraft()
                instrumentation.waitForIdleSync()
                main {
                    assertEquals(listOf(false, true), values)
                    fixture.model.reportInputFailure("Unrelated error must not republish Home availability")
                }
                instrumentation.waitForIdleSync()
                main { assertEquals(listOf(false, true), values) }
            } finally { main { observation.close() } }
        }
    }

    @Test fun draftObservationFailedPublicationRetiresWithoutReplay() {
        Fixture().use { fixture ->
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            var calls = 0
            var retired = 0
            lateinit var observation: MarkdownDraftObservation
            main {
                observation = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                    { true }, { calls++; false }, { retired++ })
                observation.start()
            }
            fixture.copyDraft()
            instrumentation.waitForIdleSync()
            main {
                assertEquals(1, calls); assertEquals(1, retired)
                assertFalse(observation.isOpen); assertNull(observation.failure)
                observation.close(); assertEquals(1, retired)
            }
        }
    }

    @Test fun draftObservationThrowingPublisherIsNotRetried() {
        Fixture().use { fixture ->
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            val failure = IllegalStateException("publication outcome unavailable")
            var calls = 0
            lateinit var observation: MarkdownDraftObservation
            main {
                observation = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                    { true }, { calls++; throw failure }, {})
                observation.start()
            }
            fixture.copyDraft()
            instrumentation.waitForIdleSync()
            main {
                assertEquals(1, calls); assertSame(failure, observation.failure)
                assertFalse(observation.isOpen)
            }
        }
    }

    @Test fun canceledDraftObserverCannotRetireItsReentrantReplacement() {
        Fixture().use { fixture ->
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            val values = mutableListOf<String>()
            var owner = 1
            lateinit var first: MarkdownDraftObservation
            lateinit var second: MarkdownDraftObservation
            main {
                first = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                    { owner == 1 }, { value ->
                        values += "A:$value"
                        owner = 2; first.close()
                        second = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                            { owner == 2 }, { values += "B:$it"; true }, {})
                        second.start()
                        true
                    }, {})
                first.start()
            }
            try {
                fixture.copyDraft()
                instrumentation.waitForIdleSync()
                main {
                    assertEquals(listOf("A:false", "B:false", "B:true"), values)
                    assertFalse(first.isOpen); assertTrue(second.isOpen)
                    first.close(); assertTrue(second.isOpen)
                }
            } finally { main { first.close(); second.close() } }
        }
    }

    @Test fun closingDraftObservationDoesNotCancelAnAcceptedCheckpoint() {
        Fixture().use { fixture ->
            val id = fixture.copyDraft()
            val lock = storeMutex(fixture.model)
            lateinit var observation: MarkdownDraftObservation
            main {
                observation = MarkdownDraftObservation(fixture.model.viewModelScope, fixture.model,
                    { true }, { true }, {})
                observation.start()
            }
            runBlocking { lock.lock() }
            val text = "# Accepted checkpoint remains owned by the model\n"
            try {
                main { fixture.model.updateText(text); fixture.model.requestCheckpoint() }
                fixture.await { it.checkpointing }
                main { observation.close(); assertFalse(observation.isOpen) }
            } finally { lock.unlock() }
            fixture.await { !it.checkpointing && !it.dirty }
            fixture.restart()
            fixture.await { it.hydrated && it.writesReady && !it.recoveryChecking }
            main { fixture.model.openDraft(id) }
            fixture.await { it.draft?.id == id && !it.loading }
            main { assertEquals(text, fixture.model.state.value.text) }
        }
    }

}
