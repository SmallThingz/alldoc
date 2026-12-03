package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.editing.MarkdownDraftStore
import app.smallthingz.alldoc.editing.MarkdownEditSource
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.state.AppTheme
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView

/** Route recovery through controlled callbacks, with real field history and private draft storage. */
@RunWith(AndroidJUnit4::class)
class MarkdownReturnEditsRecoveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun falsePublicationRestoresReturnAndHistoryBeforeRetry() = recoverReturn(throwOnFirst = false)

    @Test fun throwingPublicationRestoresReturnAndHistoryBeforeRetry() = recoverReturn(throwOnFirst = true)

    private fun recoverReturn(throwOnFirst: Boolean) {
        val original = "alpha beta\n"
        val edited = "alpha amber\n"
        Fixture().use { fixture ->
            fixture.open(original)
            val admitted = fixture.model.state.value
            val draftId = requireNotNull(admitted.draft).id
            val entered = List(2) { CompletableDeferred<MarkdownEditResultSnapshot>() }
            val release = List(2) { CompletableDeferred<Unit>() }
            val snapshots = mutableListOf<MarkdownEditResultSnapshot>()
            var deliveries = 0
            ActivityScenario.launch(ReaderTestActivity::class.java).use { scenario ->
                var mounted: NativeReaderEditRoute? = null
                lateinit var route: NativeReaderEditRoute
                lateinit var field: MarkdownHistoryTextField
                lateinit var returnButton: NativeMaterialButtonView
                lateinit var undo: NativeMaterialButtonView
                lateinit var redo: NativeMaterialButtonView
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderEditRoute(activity, fixture.model,
                            onBack = { fail("Return must not use Back") },
                            onSaveCopy = { fail("Return must not request Save copy") },
                            appTheme = { AppTheme.SYSTEM },
                            externalResult = MarkdownExternalResultActions(publish = { snapshot ->
                                val index = snapshots.size
                                assertTrue("Only two explicit Return attempts", index < 2)
                                snapshots += snapshot
                                assertSame(fixture.model, snapshot.owner)
                                assertTrue(fixture.model.ownsResultSnapshot(snapshot))
                                assertEquals(draftId, snapshot.draftId)
                                assertEquals(admitted.editorAdmission, snapshot.editorAdmission)
                                assertEquals(edited, snapshot.text)
                                assertFalse(fixture.model.state.value.dirty)
                                assertEquals(snapshot.text, fixture.model.state.value.draft?.text)
                                assertEquals(snapshot.revision, fixture.model.state.value.draft?.revision)
                                entered[index].complete(snapshot)
                                release[index].await()
                                if (index == 0 && throwOnFirst) throw IOException("Controlled Return failure")
                                index == 1
                            }, onPublished = {
                                assertEquals(2, snapshots.size)
                                assertTrue(fixture.model.ownsResultSnapshot(snapshots.last()))
                                deliveries++
                            }))
                        mounted = route
                        activity.setContentView(route.view)
                        route.bind(true)
                        field = views(route.view).filterIsInstance<MarkdownHistoryTextField>().single()
                        returnButton = button(route.view, activity.getString(R.string.markdown_edit_result_return_edits))
                        undo = button(route.view, "Undo")
                        redo = button(route.view, "Redo")
                        assertTrue(field.nativeHistoryDisabled)
                        assertTrue(field.requestFocus())
                    }
                    awaitMain("Initial Return admission") { field.historySettled && returnButton.isShown && returnButton.isEnabled }
                    val rootView = route.view
                    main {
                        assertEquals(original, field.text.toString())
                        assertFalse(undo.isEnabled)
                        assertFalse(redo.isEnabled)
                        field.setSelection(10, 6)
                        assertEquals("Ordered selection before opening the input connection",
                            10 to 6, field.selectionStart to field.selectionEnd)
                        val input = requireNotNull(field.onCreateInputConnection(EditorInfo()))
                        assertEquals("Ordered selection immediately before the IME commit",
                            10 to 6, field.selectionStart to field.selectionEnd)
                        assertTrue(input.commitText("amber", 1))
                        field.setSelection(11, 6)
                        assertEquals(edited, field.text.toString())
                        assertEquals(edited, fixture.model.state.value.text)
                        assertTrue(fixture.model.state.value.dirty)
                        assertTrue(field.historySettled)
                        assertTrue(undo.isEnabled)
                        assertTrue(returnButton.isEnabled)
                        // The owned connection settles synchronously. Return must flush this dirty edit.
                        assertTrue(returnButton.performClick())
                    }
                    val first = runBlocking { withTimeout(20_000) { entered[0].await() } }
                    assertPending(first, fixture, field, returnButton) {
                        assertEquals(1, snapshots.size)
                        assertEquals(0, deliveries)
                    }
                    release[0].complete(Unit)
                    awaitMain("Failed Return restores the same live field") {
                        val state = fixture.model.state.value
                        val reported = if (throwOnFirst) state.error?.contains("Controlled Return failure") == true
                            else state.notice == instrumentation.targetContext.getString(R.string.markdown_edit_result_return_incomplete)
                        reported && field.historySettled && returnButton.isEnabled && undo.isEnabled
                    }
                    main {
                        assertSame(rootView, route.view)
                        assertSame(field, views(route.view).filterIsInstance<MarkdownHistoryTextField>().single())
                        assertEquals(draftId, fixture.model.state.value.draft?.id)
                        assertEquals(admitted.editorAdmission, fixture.model.state.value.editorAdmission)
                        assertEquals(edited, fixture.model.state.value.text)
                        assertEquals(edited, field.text.toString())
                        assertEquals(11, field.selectionStart)
                        assertEquals(6, field.selectionEnd)
                        assertTrue(field.historySettled)
                        assertTrue(fixture.model.canUndoEditorHistory)
                        assertFalse(fixture.model.canRedoEditorHistory)
                        assertEquals(1, snapshots.size)
                        assertEquals(0, deliveries)
                        // No render, rebind or reopen precedes these real journal commands.
                        assertTrue(undo.performClick())
                        assertEquals(original, field.text.toString())
                        assertEquals(original, fixture.model.state.value.text)
                        assertEquals("Ordered selection after Undo (model can Redo: ${fixture.model.canRedoEditorHistory})",
                            10 to 6, field.selectionStart to field.selectionEnd)
                        assertFalse(undo.isEnabled)
                        assertTrue(redo.isEnabled)
                        assertTrue(redo.performClick())
                        assertEquals(edited, field.text.toString())
                        assertEquals(edited, fixture.model.state.value.text)
                        assertEquals(11, field.selectionStart)
                        assertEquals(11, field.selectionEnd)
                        assertTrue(undo.isEnabled)
                        assertFalse(redo.isEnabled)
                        field.setSelection(11, 6)
                        assertTrue(field.historySettled)
                        assertTrue(returnButton.isEnabled)
                        assertTrue(returnButton.performClick())
                    }
                    val second = runBlocking { withTimeout(20_000) { entered[1].await() } }
                    assertEquals(first.draftId, second.draftId)
                    assertEquals(first.editorAdmission, second.editorAdmission)
                    assertEquals(first.text, second.text)
                    assertEquals(first.source, second.source)
                    assertEquals(first.codec, second.codec)
                    assertPending(second, fixture, field, returnButton) {
                        assertEquals(2, snapshots.size)
                        assertEquals(0, deliveries)
                    }
                    release[1].complete(Unit)
                    awaitMain("Successful retry delivers once") { deliveries == 1 && !returnButton.isEnabled }
                    main {
                        assertSame(rootView, route.view)
                        assertEquals(edited, fixture.model.state.value.text)
                        assertFalse(returnButton.performClick())
                        assertEquals(2, snapshots.size)
                        assertEquals(1, deliveries)
                    }
                } finally {
                    main { mounted?.dispose() }
                    release.forEach { it.complete(Unit) }
                }
            }
        }
    }

    private fun assertPending(snapshot: MarkdownEditResultSnapshot, fixture: Fixture,
        field: MarkdownHistoryTextField, control: NativeMaterialButtonView, counts: () -> Unit) {
        main {
            assertTrue(fixture.model.ownsResultSnapshot(snapshot))
            assertFalse(field.isEnabled)
            assertFalse(field.historySettled)
            assertFalse(control.isEnabled)
            assertFalse(control.performClick())
            counts()
        }
        val saved = fixture.store.load(snapshot.draftId)
        assertEquals(snapshot.text, saved.text)
        assertEquals(snapshot.revision, saved.revision)
    }

    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun awaitMain(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            main { ready = condition() }
            if (ready) return
            SystemClock.sleep(25)
        }
        fail(message)
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
    }

    private fun button(root: View, label: String): NativeMaterialButtonView =
        views(root).filterIsInstance<NativeMaterialButtonView>().single {
            it.contentDescription?.toString() == label || it.label.getText() == label
        }

    private inner class Fixture : Closeable {
        private val base = instrumentation.targetContext
        private val root = File(base.cacheDir, "markdown-return-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
        private val context = object : ContextWrapper(base) { override fun getFilesDir(): File = root }
        private val application = object : Application() { init { attachBaseContext(context) } }
        val store = MarkdownDraftStore(File(root, "return-draft"))
        private val owner = ViewModelStore()
        lateinit var model: MarkdownEditModel
        init { main { model = MarkdownEditModel(application, store); owner.put("return-editor", model) } }

        fun open(text: String) {
            awaitMain("Private model hydration") {
                model.state.value.let { it.hydrated && it.writesReady && !it.recoveryChecking }
            }
            val bytes = text.toByteArray(Charsets.UTF_8)
            main { model.begin { MarkdownEditSource(bytes, "return.md", MarkdownSourceCodec.hash(bytes)) } }
            awaitMain("Private source admission") {
                model.state.value.let { it.draft != null && !it.loading && it.writesReady && !it.recoveryChecking }
            }
        }

        override fun close() {
            main { owner.clear() }
            runBlocking { withTimeout(20_000) { model.awaitExternalResultWorkers() } }
            check(root.deleteRecursively())
        }
    }
}
