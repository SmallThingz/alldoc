package app.smallthingz.alldoc.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.sources.DocumentSources
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentStore
import app.smallthingz.alldoc.state.LibraryCatalog
import java.io.Closeable
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ReaderLibraryRealImeTest {
    @Test fun dockedImeKeepsNarrowLibraryQueryCaretFocusAndNoMatchesAction() {
        val args = InstrumentationRegistry.getArguments()
        check(listOf("listener", "alldocDisplayId", "alldocHeadless", "alldocNonce").none(args::containsKey)) {
            "The Library keyboard requires the ordinary fixture window on the default display"
        }
        withPrivateLibrary { model ->
            checkOwnedPdfWindowFixtureAdmission()
            launchReaderTestActivity(doubleFont = true).use { scenario ->
                LibraryWindow(scenario, model).use { it.exercise() }
            }
        }
    }

    private fun withPrivateLibrary(run: (ReaderModel) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val scoped = ReaderPersistenceTest.ScopedContext(instrumentation.targetContext)
        val storageScope = object : ContextWrapper(scoped) {
            override fun getApplicationContext(): Context = this
            // The real catalog and Paging are active. The fixture cannot enumerate shared volumes.
            override fun getSystemService(name: String): Any? =
                if (name == Context.STORAGE_SERVICE) null else super.getSystemService(name)
        }
        val application = object : Application() { init { attachBaseContext(storageScope) } }
        try {
            val seed = File(scoped.filesDir, SEED).apply {
                writeText("# Annual report\n\nThis **fixture report** belongs to the Library keyboard test.\n")
            }
            val seedUri = Uri.fromFile(seed)
            DocumentStore(storageScope).use { documents ->
                documents.saveCopySettings(CopySettings(enabled = false))
                DocumentSources(storageScope).use { sources ->
                    val owner = ViewModelStore()
                    var model: ReaderModel? = null
                    var job: Job? = null
                    try {
                        instrumentation.runOnMainSync {
                            val reader = ReaderModel(application, documents, sources)
                            owner.put("library-ime", reader)
                            model = reader
                            job = reader.viewModelScope.coroutineContext[Job]
                        }
                        val reader = checkNotNull(model)
                        val hash = admitMarkdown(reader, seedUri)
                        // Verify the normal Library record before the Home route or its scanner starts.
                        LibraryCatalog(storageScope).use { catalog ->
                            val row = checkNotNull(catalog.location(seedUri.toString())) {
                                "Opening the Markdown fixture did not register its source in Library"
                            }
                            assertEquals(SEED, row.title)
                            assertEquals(MARKDOWN_MIME, row.mimeType)
                            assertEquals(hash, row.hash)
                        }
                        run(reader)
                    } finally {
                        instrumentation.runOnMainSync { owner.clear() }
                        runBlocking {
                            withTimeout(15_000) {
                                job?.join()
                                ReaderModel.orderedStateRead { Unit }
                            }
                        }
                        // A reader lease closes on the worker even after its UI job has retired.
                        val closeWorker = ReaderModel::class.java.getDeclaredField("CloseWorker").apply { isAccessible = true }
                        (closeWorker.get(null) as ExecutorService).submit {}.get(15, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            scoped.clear()
        }
    }

    private fun admitMarkdown(reader: ReaderModel, seed: Uri): String = runBlocking {
        withTimeout(20_000) {
            withContext(Dispatchers.Main) {
                reader.setRenderWidth(0)
                reader.open(seed, mimeHint = MARKDOWN_MIME)
                reader.changes.first { !reader.loading }
                check(reader.error == null && reader.source == seed && reader.info?.mimeType == MARKDOWN_MIME) {
                    "Ordinary Markdown admission failed: ${reader.error ?: reader.info}"
                }
                val hash = checkNotNull(reader.documentHash)
                assertTrue(reader.showReader(false))
                hash
            }
        }
    }

    private class LibraryWindow(
        private val scenario: ActivityScenario<ReaderTestActivity>,
        private val model: ReaderModel,
    ) : Closeable {
        private lateinit var activity: ReaderTestActivity
        private lateinit var container: FrameLayout
        private lateinit var home: NativeReaderHome
        private lateinit var library: NativeHomeCollectionView
        private lateinit var editor: EditText
        private var app: NativeReaderApp? = null
        private var originalSoftInput: Int? = null

        private val imeType = WindowInsetsCompat.Type.ime()
        private val imm get() = activity.getSystemService(InputMethodManager::class.java)

        fun exercise() {
            scenario.onActivity { current ->
                current.verifyTestDisplay()
                check(current.isTaskRoot && current.window.decorView.display?.displayId == Display.DEFAULT_DISPLAY)
                activity = current
                val window = current.window
                originalSoftInput = window.attributes.softInputMode
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                val readerApp = NativeReaderApp(current, model, access = null,
                    onOpen = { error("The Library fixture must stay in Home") },
                    onExport = { _, _ -> }, onShare = {}, onChooseStorage = {}, onPrint = {},
                    onLibraryAccess = {}, onInternalOpen = { error("No fixture document should open") },
                    onFullscreen = {}, externalDocument = { false }, savedState = null)
                app = readerApp
                container = FrameLayout(current).apply {
                    addView(readerApp.view, FrameLayout.LayoutParams(current.readerDp(WIDTH_DP),
                        ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                }
                current.setContentView(container)
                readerApp.start()
                home = nativeTestViews(container).filterIsInstance<NativeReaderHome>().single()
                library = home.nativeHomeSection(1)
                val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                editor = nativeTestViews(controls).filterIsInstance<EditText>().single()
                ViewCompat.requestApplyInsets(container)
            }

            val libraryTab = await("visible Library tab and hidden keyboard") {
                nativeTestViews(home).singleOrNull { tab ->
                    tab.isClickable && tab.isEnabled && fullyVisible(tab) &&
                        (tab.contentDescription?.toString() == "Library" ||
                            tab is NativeMaterialButtonView && tab.label.getText() == "Library")
                }?.takeIf { home.hasWindowFocus() && !home.isLayoutRequested && imeHidden() }
            }
            main {
                assertEquals(2f, editor.resources.configuration.fontScale, 0f)
                assertEquals(activity.readerDp(WIDTH_DP), home.width)
                assertTrue(libraryTab.performClick())
            }
            await("seeded Library row") {
                Unit.takeIf { settledLibrary() && activity.nativeHomeRow(SEED, library = true) != null &&
                    editor.isShown && editor.isEnabled && imeHidden() }
            }
            main {
                assertTrue(editor.requestFocus())
                editor.setText(QUERY)
                editor.setSelection(CARET)
            }
            val before = awaitFrame("current No matches row before opening IME", visible = false)
            main {
                assertRetained()
                WindowCompat.getInsetsController(activity.window, editor).show(imeType)
            }

            val shown = awaitFrame("real docked IME serving Library search", visible = true)
            main {
                assertRetained()
                assertTrue("The keyboard must shrink the actual Library runway", shown.viewport.bottom < before.viewport.bottom)
            }

            main {
                assertTrue("The Search action belongs to the served Library editor", imm.isActive(editor))
                editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val hidden = awaitFrame("real IME dismissed and Library settled", visible = false)
            main {
                assertRetained()
                assertEquals("Dismissal restores the Library runway", before.viewport.bottom, hidden.viewport.bottom, 1f)
                val action = checkNotNull(noMatchesAction(hidden.viewport))
                assertTrue(action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            await("Clear search restores the seeded browse result") {
                Unit.takeIf { settledLibrary() && imeHidden() && model.libraryRequestedQuery.text.isEmpty() &&
                    editor.text.isEmpty() && activity.nativeHomeRow(SEED, library = true) != null }
            }
        }

        private fun main(block: () -> Unit) = scenario.onActivity { current ->
            check(current === activity)
            current.verifyTestDisplay()
            block()
        }

        private fun <T : Any> await(label: String, read: () -> T?): T {
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                var result: T? = null
                main { result = read() }
                result?.let { return it }
                SystemClock.sleep(30)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError("Timed out waiting for $label")
        }

        private fun imeHidden(): Boolean {
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView) ?: return false
            return !insets.isVisible(imeType) && insets.getInsets(imeType).bottom == 0
        }

        private fun settledLibrary() = home.hasWindowFocus() && library.isPointerInputAdmitted &&
            !home.isLayoutRequested && !library.isLayoutRequested && !library.hasPendingAdapterUpdates() &&
            !library.isComputingLayout

        private fun assertRetained() {
            assertSame(editor, activity.window.decorView.findFocus())
            assertSame(editor.windowToken, home.windowToken)
            assertTrue("The same visible editor keeps input focus", editor.hasFocus() && editor.hasWindowFocus())
            assertEquals(QUERY, editor.text.toString())
            assertEquals(QUERY, model.libraryRequestedQuery.text)
            assertEquals(CARET, editor.selectionStart)
            assertEquals(CARET, editor.selectionEnd)
        }

        private data class Frame(val imeBottom: Int, val viewport: RectF, val action: RectF)

        private fun awaitFrame(label: String, visible: Boolean): Frame {
            var previous: Frame? = null
            return await(label) {
                val current = frame(visible)
                val settled = current?.takeIf { it == previous }
                previous = current
                settled
            }
        }

        private fun frame(visible: Boolean): Frame? {
            if (!settledLibrary() || model.libraryRequestedQuery.text != QUERY) return null
            val decor = activity.window.decorView
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return null
            val bottom = insets.getInsets(imeType).bottom
            val systemBottom = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()).bottom
            if (insets.isVisible(imeType) != visible ||
                (visible && (bottom <= systemBottom || !imm.isActive(editor))) || (!visible && bottom != 0)) return null
            val viewport = nativeHomeBounds(library) ?: return null
            val window = nativeHomeBounds(decor, clipped = false) ?: return null
            val visibleBottom = window.bottom - bottom
            val editorBounds = nativeHomeBounds(editor, clipped = false) ?: return null
            if (viewport.bottom > visibleBottom + 1f || editorBounds.bottom > visibleBottom + 1f ||
                !fullyVisible(editor)) return null
            val action = noMatchesAction(viewport) ?: return null
            return Frame(bottom, viewport, nativeHomeBounds(action, clipped = false) ?: return null)
        }

        private fun noMatchesAction(viewport: RectF): View? {
            val item = library.committedItems.singleOrNull {
                it.kind == NativeHomeKind.MESSAGE && it.title == "No matches" && it.actionLabel == "Clear search"
            } ?: return null
            if (library.committedItems.any { it.title == SEED }) return null
            val row = nativeTestViews(library).singleOrNull { it.tag == item.key && it.isShown } ?: return null
            val title = nativeTestViews(row).filterIsInstance<TextView>()
                .singleOrNull { it.text.toString() == "No matches" && fullyVisible(it) } ?: return null
            val layout = title.layout ?: return null
            if (layout.lineCount == 0 || (0 until layout.lineCount).any { layout.getEllipsisCount(it) != 0 } ||
                layout.getLineVisibleEnd(layout.lineCount - 1) != title.text.length) return null
            val action = row.findViewWithTag<NativeMaterialButtonView>("document-primary-action")
                ?.takeIf { it.label.getText() == "Clear search" && fullyVisible(it) } ?: return null
            val bounds = nativeHomeBounds(action, clipped = false) ?: return null
            if (!viewport.contains(bounds) || !action.isEnabled || !action.isClickable) return null
            val node = requireNotNull(action.createAccessibilityNodeInfo()) {
                "The visible Clear search action in the No matches row has no accessibility node"
            }
            return try {
                action.takeIf { node.isVisibleToUser && node.isEnabled &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } }
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }

        private fun fullyVisible(view: View): Boolean {
            val bounds = nativeHomeBounds(view, clipped = false) ?: return false
            return !view.isLayoutRequested && nativeHomeBounds(view) == bounds
        }

        override fun close() {
            if (!::activity.isInitialized) return
            main {
                val window = activity.window
                try {
                    if (::container.isInitialized) container.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
                } finally {
                    try { app?.dispose() }
                    finally {
                        if (::container.isInitialized) (container.parent as? ViewGroup)?.removeView(container)
                        originalSoftInput?.let(window::setSoftInputMode)
                    }
                }
                // The scenario invoker retires this exact task and its edge-to-edge window.
            }
        }
    }

    private companion object {
        const val WIDTH_DP = 300
        const val SEED = "Annual report.md"
        const val MARKDOWN_MIME = "text/markdown"
        const val QUERY = "qxzvgn 914760"
        const val CARET = 4
    }
}
