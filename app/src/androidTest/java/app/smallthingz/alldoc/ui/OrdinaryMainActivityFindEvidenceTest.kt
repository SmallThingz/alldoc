package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.FilterOutputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import smallthingz.ui.text.view.ParagraphView

/** Actual ordinary Activity/served IME. App-window pixels do not include the IME surface. */
@RunWith(AndroidJUnit4::class)
class OrdinaryMainActivityFindEvidenceTest {
    private val persistence = ReaderActivityPersistenceRule()
    private var evidence: Pair<File, JSONObject>? = null
    private val publishAfterClosure = TestRule { base, _ -> object : Statement() {
        override fun evaluate() {
            var failure: Throwable? = null
            try { base.evaluate() }
            catch (caught: Throwable) { failure = caught; throw caught }
            finally {
                evidence?.let { (directory, receipt) ->
                    receipt.put("persistenceClosureComplete", failure == null)
                    receipt.put("captureStatus", if (failure == null) "captured_and_closed" else "failed_or_incomplete")
                    failure?.let { receipt.put("failure", readerQualificationFailure(it)) }
                    try {
                        val text = receipt.toString(2)
                        check(text.toByteArray().size < 1_048_576)
                        File(directory, "receipt.json").also { check(it.createNewFile()); it.writeText(text) }
                    } catch (caught: Throwable) { failure?.addSuppressed(caught) ?: throw caught }
                }
            }
        }
    } }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(publishAfterClosure).around(persistence)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @android.annotation.TargetApi(34)
    @Test fun lightFindKeepsServedEditorOptionsAndFocusWithRealIme() {
        check(Build.VERSION.SDK_INT >= 35) { "Native PDF page search requires API35; popup PixelCopy requires API34" }
        OrdinaryMainActivityScope.checkAdmission()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ordinary-find-$nonce").also { check(it.mkdir()) }
        val receipt = JSONObject().put("selector", "app.smallthingz.alldoc.ui.OrdinaryMainActivityFindEvidenceTest#lightFindKeepsServedEditorOptionsAndFocusWithRealIme")
            .put("nonce", nonce).put("captureStatus", "incomplete_or_failed")
            .put("parentRenderedReview", "PENDING").put("captures", JSONArray())
            .put("inputScope", "served editor InputConnection; not keyboard-app key taps")
            .put("imageScope", "owned app/popup surfaces; IME witnessed by actual insets and serving state")
        evidence = directory to receipt
        persistence.runOrdinaryFullscreen { scenario -> Session(scenario, directory, receipt).run() }
        receipt.put("ordinaryTaskReturned", true) // Outer rule publishes only after persistence.close().

    }

    @android.annotation.TargetApi(34)
    private inner class Session(val scenario: ActivityScenario<MainActivity>, val directory: File, val receipt: JSONObject) {
        private val end = SystemClock.uptimeMillis() + 45_000
        private lateinit var activity: MainActivity
        private lateinit var model: ReaderModel
        private var bar: NativeReaderFindBar? = null
        private lateinit var editor: EditText
        private var encodedBytes = 0L
        private var readerEpoch: Long? = null
        private var readerHash: String? = null
        private var readerSource: Uri? = null
        private val query = "document"
        private fun verify() {
            OrdinaryMainActivityScope.verify(activity)
            check(activity.window.decorView.display?.displayId == 0)
        }
        private fun main(block: () -> Unit) = scenario.onActivity { current ->
            if (::activity.isInitialized) assertSame(activity, current) else activity = current
            verify(); block()
        }
        private fun await(label: String, ready: () -> Boolean) {
            val until = minOf(end, SystemClock.uptimeMillis() + 7_000)
            do {
                check(SystemClock.uptimeMillis() < until) { "$label body/condition deadline" }
                var done = false
                main { done = ready() }
                if (done) return
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < until)
            throw AssertionError("Timed out: $label")
        }
        private fun action(label: String): View = nativeTestViews(activity.window.decorView).single {
            it.isShown && it.isEnabled && it.contentDescription?.toString() == label
        }
        private fun imm() = activity.getSystemService(InputMethodManager::class.java)
        private fun imeVisible() = ViewCompat.getRootWindowInsets(activity.window.decorView)?.let {
            it.isVisible(WindowInsetsCompat.Type.ime()) && it.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
        } == true
        // A focusable non-editor popup owns input while the previous editor's IME retires.
        // Hidden visibility alone may precede the last inset/layout delivery.
        private fun optionsImeRetired(): Boolean {
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView) ?: return false
            return !insets.isVisible(WindowInsetsCompat.Type.ime()) &&
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom == 0
        }
        private fun served() = editor.isAttachedToWindow && editor.hasWindowFocus() && editor.hasFocus() &&
            imm().isActive(editor) && imeVisible()
        private fun screen(view: View): Rect {
            val at = IntArray(2).also(view::getLocationOnScreen)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }
        private fun visible(view: View, minimum: Boolean = false) {
            val rect = Rect()
            assertTrue(view.isAttachedToWindow && view.isShown && !view.isLayoutRequested)
            assertTrue(view.getGlobalVisibleRect(rect))
            // Visible bounds are root-relative, including ancestor clipping/transforms.
            // Popup windows have a nonzero screen origin; compare in the same space.
            val rootOnScreen = IntArray(2).also(view.rootView::getLocationOnScreen)
            rect.offset(rootOnScreen[0], rootOnScreen[1])
            assertEquals(screen(view), rect)
            if (minimum) {
                val size = (48 * view.resources.displayMetrics.density).roundToInt()
                assertTrue(view.width >= size && view.height >= size)
            }
        }
        private fun mountedPage(): JSONObject? {
            if (model.loading || model.pageLoading || !model.readerVisible || model.documentHash == null ||
                model.source != readerSource || model.textMode || model.info?.supportsPageSearch != true ||
                model.info?.nativePageSearch != true) return null
            if (readerEpoch != null && (model.documentId != readerEpoch || model.documentHash != readerHash)) return null
            val pages = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderPages>()
                .singleOrNull { it.isAttachedToWindow && it.isShown } ?: return null
            if (pages.isLayoutRequested || pages.isComputingLayout || pages.hasPendingAdapterUpdates()) return null
            val page = model.page
            val bitmap = model.pageImages[page]?.bitmap?.takeUnless { it.isRecycled } ?: return null
            val pose = pages.displayedPagePose(page) ?: return null
            if (pages.displayedPageBitmap(page) !== bitmap || pose != model.viewport) return null
            val row = pages.layoutManager?.findViewByPosition(page) ?: return null
            val exposed = Rect()
            if (row.parent !== pages || row.windowToken !== activity.window.decorView.windowToken ||
                !row.getGlobalVisibleRect(exposed) || exposed.isEmpty) return null
            return JSONObject().put("source", model.source.toString()).put("hash", model.documentHash)
                .put("epoch", model.documentId).put("page", page).put("loading", false).put("pageLoading", false)
                .put("supportsPageSearch", true).put("nativePageSearch", true).put("textMode", false)
                .put("bitmapIdentity", System.identityHashCode(bitmap)).put("bitmapGeneration", bitmap.generationId)
                .put("pose", pose.toString()).put("rowIdentity", System.identityHashCode(row))
                .put("rowBounds", screen(row).toShortString()).put("rowExposed", exposed.toShortString())
        }
        private fun actionWitness(view: View, name: String): JSONObject {
            visible(view, true)
            val node = view.createAccessibilityNodeInfo()
            try {
                check(node.isVisibleToUser && node.isEnabled == view.isEnabled && (!view.isEnabled || node.isClickable))
                check(!node.contentDescription.isNullOrBlank() || !node.text.isNullOrBlank())
                return JSONObject().put("label", name).put("bounds", screen(view).toShortString())
                    .put("enabled", node.isEnabled).put("class", node.className?.toString())
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
        private fun findWitness(): JSONObject {
            check(served())
            val decor = activity.window.decorView
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(decor))
            val bottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            visible(editor, true)
            // Insets may be applied by adjustResize; use the visible frame and current decor together.
            val visibleFrame = Rect().also(decor::getWindowVisibleDisplayFrame)
            val availableBottom = minOf(screen(decor).bottom, visibleFrame.bottom)
            check(screen(editor).bottom <= availableBottom)
            val actions = JSONArray()
            for (name in listOf("Close search", "Search options", "Previous match", "Next match")) {
                val matches = nativeTestViews(activity.window.decorView).filter {
                    it.isShown && it.contentDescription?.toString() == name
                }
                if (matches.none() && name in listOf("Previous match", "Next match")) continue
                val control = matches.single()
                actions.put(actionWitness(control, name))
                check(screen(control).bottom <= availableBottom)
            }
            /* Required controls remain distinct from optional visible disabled navigation actions. */
            for (name in listOf("Close search", "Search options")) {
                val control = action(name); visible(control, true)
                check(screen(control).bottom <= availableBottom)
                val node = control.createAccessibilityNodeInfo()
                try { check(node.isEnabled && node.isVisibleToUser && node.isClickable) }
                finally { @Suppress("DEPRECATION") node.recycle() }
            }
            assertEquals(query, editor.text.toString())
            assertTrue(editor.selectionStart in 0..editor.length() && editor.selectionEnd in 0..editor.length())
            return JSONObject().put("imeVisible", true).put("imeBottom", bottom).put("servedEditor", true)
                .put("query", query).put("selectionStart", editor.selectionStart).put("selectionEnd", editor.selectionEnd)
                .put("editorBounds", screen(editor).toShortString()).put("actions", actions)
        }
        fun run() {
            main { model = ViewModelProvider(activity)[ReaderModel::class.java] }
            await("isolated appearance hydration") { model.compoundSettingsReady }
            lateinit var oldApp: AppAppearance
            lateinit var oldPage: ThemeSettings
            var requested = 0; var orientation = 0; var fontScale = 0f
            main { oldApp = model.appAppearance; oldPage = model.settings
                requested = activity.requestedOrientation; orientation = activity.resources.configuration.orientation
                fontScale = activity.resources.configuration.fontScale }
            val example = ExampleDocuments.list(instrumentation.targetContext).single { it.name == "office-guide.pdf" }
            val expected = "931a3bf2bbae2ff72fdc96f33b37897992e4bfd4317e25d8d6861264235d7c4f"
            assertEquals(expected, example.sha256)
            val source = File(persistence.context.cacheDir, example.name).also { check(it.createNewFile()) }
            instrumentation.targetContext.assets.open(example.asset).use { input -> source.outputStream().use { output -> input.copyTo(output) } }
            check(sha(source) == expected)
            var primary: Throwable? = null
            try {
                main { model.updateAppAppearance(AppAppearance(AppTheme.LIGHT, paper = true, tint = false))
                    readerSource = Uri.fromFile(source)
                    model.open(checkNotNull(readerSource)) }
                await("authored document mounted") { model.documentHash == expected && !model.loading &&
                    !model.pageLoading && model.bitmap != null && model.readerVisible && mountedPage() != null }
                main { model.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, 100, paper = false, tint = false)) }
                await("Light document settled") { model.appTheme == AppTheme.LIGHT &&
                    model.effectiveSettings.mode == ReadingMode.ADAPTIVE_LIGHT && mountedPage() != null }
                var epoch = 0L
                main { epoch = model.documentId; readerEpoch = epoch; readerHash = expected
                    assertTrue(action("Find").performClick()) }
                await("served Find editor and actual IME") {
                    bar = nativeTestViews(activity.window.decorView).filterIsInstance<NativeReaderFindBar>().singleOrNull { it.isShown }
                    val e = bar?.let { nativeTestViews(it).filterIsInstance<EditText>().singleOrNull { v ->
                        v.contentDescription?.toString() == "Find in document" } } ?: return@await false
                    editor = e
                    served()
                }
                main {
                    val connection = checkNotNull(editor.onCreateInputConnection(EditorInfo()))
                    try { assertTrue(connection.commitText(query, 1)) } finally { connection.closeConnection() }
                }
                await("query and result status") { served() && mountedPage() != null && editor.text.toString() == query &&
                    nativeTestViews(checkNotNull(bar)).filterIsInstance<TextView>().any {
                        it.isShown && (it.text.toString() == "No page matches" || it.text.toString().matches(Regex("[0-9]+ / [0-9]+"))) } }
                var pose: app.smallthingz.alldoc.state.ViewportState? = null
                var start = 0; var finish = 0
                main { pose = model.viewport; start = editor.selectionStart; finish = editor.selectionEnd }
                capture("find-ime", activity.window.decorView, { findWitness() }, lightEditor = true)
                main { assertTrue(action("Search options").performClick()) }
                // Focus can arrive before IME retirement and the reader's posted inset render.
                // Settle this phase before capture establishes its strict, unretried frame stamp.
                var optionsLayout: String? = null
                var readerDraw = 0L; var popupDraw = 0L
                await("owned options popup with retired IME and mounted page") {
                    val p = bar?.currentOptionsMenu
                    val decor = activity.window.decorView
                    val page = mountedPage()
                    if (p == null || !p.isAttachedToWindow || !p.rootView.hasWindowFocus() ||
                        p.isLayoutRequested || p.rootView.isLayoutRequested || !optionsImeRetired() ||
                        decor.isLayoutRequested || page == null) {
                        optionsLayout = null
                        return@await false
                    }
                    val frame = Rect().also(decor::getWindowVisibleDisplayFrame)
                    val layout = JSONObject().put("page", page).put("popup", screen(p).toShortString())
                        .put("decor", screen(decor).toShortString()).put("visibleFrame", frame.toShortString())
                        .put("insets", checkNotNull(ViewCompat.getRootWindowInsets(decor))
                            .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()).toString())
                        .toString()
                    if (layout != optionsLayout) {
                        optionsLayout = layout; readerDraw = decor.drawingTime; popupDraw = p.drawingTime
                        // Drive both owned windows once; no new timeout, capture retry or fixed sleep.
                        decor.invalidate(); p.invalidate()
                        return@await false
                    }
                    // Inset listeners post reader renders. Require matching geometry after both
                    // windows draw again; the unchanged strict capture bracket still follows.
                    decor.drawingTime > readerDraw && p.drawingTime > popupDraw
                }
                lateinit var popup: smallthingz.ui.components.NativePopupMenu<Int>
                main { popup = checkNotNull(bar?.currentOptionsMenu) }
                fun popupWitness(): JSONObject {
                    check(optionsImeRetired()) { "Options capture requires retired IME visibility and zero inset" }
                    check(bar?.currentOptionsMenu === popup && popup.isAttachedToWindow && popup.rootView.hasWindowFocus())
                    check(popup.applicationWindowToken == activity.window.decorView.applicationWindowToken)
                    check(popup.rootView !== activity.window.decorView && popup.display?.displayId == 0)
                    visible(popup)
                    val option = searchTextFallbackRow(popup)
                    val label = nativeTestViews(option).filterIsInstance<ParagraphView>().single {
                        it.getText() == "Search text instead"
                    }
                    visible(label)
                    val paragraph = checkNotNull(label.currentParagraph)
                    check(!paragraph.didExceedMaxLines && paragraph.lineCount > 0)
                    check((0 until paragraph.lineCount).none { paragraph.isLineEllipsized(it) })
                    check(paragraph.getLineEnd(paragraph.lineCount - 1, visibleEnd = false) == label.getText().length)
                    check(paragraph.height <= label.height - label.paddingTop - label.paddingBottom + 1f)
                    visible(option, true)
                    val optionState = searchTextFallbackAccessibility(option, label,
                        JSONObject().also { receipt.put("lastPopupActionAccessibility", it) })
                        .put("bounds", screen(option).toShortString())
                    check(option.isEnabled && screen(popup).contains(screen(option)))
                    return JSONObject().put("option", optionState).put("optionText", label.getText())
                        .put("optionTextBounds", screen(label).toShortString()).put("optionLines", paragraph.lineCount).put("pane", ViewCompat.getAccessibilityPaneTitle(popup)?.toString())
                        .put("imeVisible", false).put("imeBottom", 0).put("queryRetained", editor.text.toString() == query)
                }
                capture("options", popup, ::popupWitness)
                main {
                    popupWitness()
                    val down = SystemClock.uptimeMillis()
                    assertTrue(popup.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0)))
                    assertTrue(popup.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0)))
                }
                await("popup retired and editor focus naturally restored") { bar?.currentOptionsMenu == null && editor.hasFocus() && editor.hasWindowFocus() }
                main { assertEquals(query, editor.text.toString()); assertEquals(start, editor.selectionStart); assertEquals(finish, editor.selectionEnd)
                    if (!served()) imm().showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
                await("restored actual IME") { served() && mountedPage() != null }
                capture("returned-find", activity.window.decorView, { findWitness() }, lightEditor = true)
                main { assertTrue(action("Close search").performClick()) }
                await("search closed and IME retired") { !imeVisible() && bar?.isShown != true &&
                    model.documentId == epoch && model.documentHash == expected && model.readerVisible && mountedPage() != null }
                main { assertEquals(pose, model.viewport); assertFalse(imm().isActive(editor)) }
                capture("reader-return", activity.window.decorView, { JSONObject().put("imeVisible", imeVisible()).put("documentEpoch", model.documentId) })
                receipt.put("fixtureSha256", expected).put("fixtureAsset", example.asset)
                    .put("source", readerSource.toString()).put("nativePageSearch", true).put("bodyPassed", true)
            } catch (caught: Throwable) { primary = caught; throw caught }
            finally {
                fun restore(block: () -> Unit) { try { block() } catch (caught: Throwable) {
                    if (primary == null) primary = caught else primary!!.addSuppressed(caught) } }
                restore { main { bar?.release() } }
                restore { main { model.updateAppAppearance(oldApp) } }
                restore { main { model.setAppearance(oldPage) } }
                restore { main { check(activity.requestedOrientation == requested && activity.resources.configuration.orientation == orientation &&
                        activity.resources.configuration.fontScale == fontScale) } }
                restore { check(sha(source) == expected); receipt.put("fixtureBytesPreserved", true) }
                // The persistence rule owns file/model disposal and checks canonical history/preferences.
                if (receipt.optBoolean("bodyPassed")) primary?.let { throw it }
            }
        }
        private fun capture(phase: String, view: View, witness: () -> JSONObject, lightEditor: Boolean = false) {
            val until = minOf(end, SystemClock.uptimeMillis() + 3_000)
            val committed = CountDownLatch(1); val callback = Runnable { committed.countDown() }
            lateinit var token: android.os.IBinder; lateinit var root: View; lateinit var crop: Rect
            lateinit var before: String; var textColor = Color.TRANSPARENT
            lateinit var capturedOwner: String
            var capturedBar: NativeReaderFindBar? = null
            lateinit var capturedEditor: EditText
            var capturedOption: View? = null
            // Geometry belongs to the copied frame. Publication separately requires the same
            // document, windows and semantic owner; PNG I/O must not supply newer pixel coordinates.
            fun publicationOwner(): JSONObject {
                verify()
                check(model.documentId == readerEpoch && model.documentHash == readerHash &&
                    model.source == readerSource && model.readerVisible && model.appTheme == AppTheme.LIGHT)
                check(view.windowToken === token && view.rootView === root &&
                    view.isAttachedToWindow && view.isShown && view.display?.displayId == 0)
                check(view.applicationWindowToken == activity.window.decorView.applicationWindowToken)
                check(bar === capturedBar && editor === capturedEditor)
                when (phase) {
                    "options" -> {
                        check(optionsImeRetired()) { "Options owner requires retired IME visibility and zero inset" }
                        check(view === capturedBar?.currentOptionsMenu && root !== activity.window.decorView && root.hasWindowFocus())
                        check(capturedBar?.isAttachedToWindow == true && capturedBar?.isShown == true &&
                            editor.isAttachedToWindow && editor.isShown && editor.text.toString() == query)
                        val option = searchTextFallbackRow(view)
                        check(option === capturedOption)
                        // Exit paint can retain the window after input admission has retired.
                        val node = option.createAccessibilityNodeInfo()
                        try { check(node.isVisibleToUser && node.isEnabled && node.isClickable &&
                            node.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK }) }
                        finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                    "find-ime", "returned-find" -> {
                        check(view === activity.window.decorView && capturedBar?.currentOptionsMenu == null)
                        check(capturedBar?.isShown == true && served() && editor.text.toString() == query)
                    }
                    "reader-return" -> check(view === activity.window.decorView && !imeVisible() &&
                        capturedBar?.isShown != true && !imm().isActive(editor) &&
                        nativeTestViews(activity.window.decorView).none { it is NativeReaderFindBar && it.isShown })
                    else -> error("Unknown Find capture phase: $phase")
                }
                return JSONObject().put("documentEpoch", model.documentId).put("documentHash", model.documentHash)
                    .put("source", model.source.toString()).put("page", model.page).put("textMode", model.textMode)
                    .put("appAppearance", model.appAppearance.toString()).put("pageAppearance", model.effectiveSettings.toString())
                    .put("task", activity.taskId).put("display", view.display.displayId)
                    .put("orientation", activity.resources.configuration.orientation)
                    .put("requestedOrientation", activity.requestedOrientation)
                    .put("fontScale", activity.resources.configuration.fontScale.toDouble())
                    .put("query", editor.text.toString()).put("selectionStart", editor.selectionStart).put("selectionEnd", editor.selectionEnd)
            }
            fun stamp(): String {
                verify()
                check(model.documentId == readerEpoch && model.documentHash == readerHash && model.appTheme == AppTheme.LIGHT)
                val at = IntArray(2).also(view::getLocationInWindow)
                val observed = Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
                check(observed == crop && view.isAttachedToWindow && view.isShown && !view.isLayoutRequested) {
                    "$phase capture geometry: expected=$crop observed=$observed attached=${view.isAttachedToWindow} " +
                        "shown=${view.isShown} layoutRequested=${view.isLayoutRequested}"
                }
                assertEquals("$phase capture owner", capturedOwner, publicationOwner().toString())
                return JSONObject().put("flow", witness()).put("mountedPage", checkNotNull(mountedPage()))
                    .put("bounds", observed.toShortString())
                    .put("focus", System.identityHashCode(view.rootView.findFocus()))
                    .put("orientation", activity.resources.configuration.orientation)
                    .put("requestedOrientation", activity.requestedOrientation)
                    .put("fontScale", activity.resources.configuration.fontScale.toDouble())
                    .put("appTheme", model.appTheme.name).put("documentEpoch", model.documentId).toString()
            }
            lateinit var observer: android.view.ViewTreeObserver
            main {
                check(view.isAttachedToWindow && view.isHardwareAccelerated && view.isShown)
                token = checkNotNull(view.windowToken); root = view.rootView
                val xy = IntArray(2).also(view::getLocationInWindow)
                crop = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
                check(crop.width() > 0 && crop.height() > 0 && crop.width().toLong() * crop.height() <= 16_777_216)
                capturedBar = bar; capturedEditor = editor
                capturedOption = if (phase == "options") searchTextFallbackRow(view) else null
                capturedOwner = publicationOwner().toString()
                before = stamp(); if (lightEditor) textColor = editor.currentTextColor
                observer = view.viewTreeObserver; observer.registerFrameCommitCallback(callback); view.invalidate()
            }
            fun remaining(): Long = (until - SystemClock.uptimeMillis()).also { check(it > 0) { "$phase capture deadline" } }
            try { check(committed.await(remaining(), TimeUnit.MILLISECONDS)) }
            finally { main { if (observer.isAlive) observer.unregisterFrameCommitCallback(callback) } }
            val copied = CompletableFuture<Bitmap>()
            try {
                main {
                    check(view.windowToken === token && view.rootView === root); assertEquals(before, stamp())
                    // PixelCopy offsets its supplied Rect by surface insets. Keep the admitted
                    // window-coordinate crop immutable for the strict before/after stamp.
                    PixelCopy.request(PixelCopy.Request.Builder.ofWindow(view).setSourceRect(Rect(crop)).build(), Executor { it.run() }) { result ->
                        if (result.status == PixelCopy.SUCCESS) { if (!copied.complete(result.bitmap)) result.bitmap.recycle() }
                        else copied.completeExceptionally(AssertionError("$phase PixelCopy=${result.status}"))
                    }
                }
                val bitmap = copied.get(remaining(), TimeUnit.MILLISECONDS)
                var pendingFile: File? = null
                var pendingRow: JSONObject? = null
                var stabilityValidated = false
                try {
                    assertEquals(crop.width(), bitmap.width); assertEquals(crop.height(), bitmap.height)
                    val file = File(directory, "$phase.png"); check(file.createNewFile())
                    val row = JSONObject().put("phase", phase).put("png", file.name).put("status", "copied_pending_stability")
                        .put("method", "frame-commit/PixelCopy.ofWindow; excludes IME surface").put("witness", JSONObject(before))
                    receipt.getJSONArray("captures").put(row)
                    pendingFile = file; pendingRow = row
                    // Validate the returned pixels and all original stamp predicates before
                    // serialization. This bitmap is exclusively borrowed here until finally recycles it.
                    main {
                        check(view.windowToken === token && view.rootView === root); assertEquals(before, stamp())
                        row.put("task", activity.taskId).put("display", view.display.displayId)
                            .put("orientation", activity.resources.configuration.orientation).put("fontScale", activity.resources.configuration.fontScale.toDouble())
                        if (lightEditor) {
                            assertEquals("Captured query ink stayed current", textColor, editor.currentTextColor)
                            val at = IntArray(2).also(editor::getLocationInWindow)
                            val x = at[0] - crop.left + editor.width / 2
                            val y = at[1] - crop.top + (3 * editor.resources.displayMetrics.density).roundToInt()
                            check(x in 0 until bitmap.width && y in 0 until bitmap.height)
                            val backing = bitmap.getPixel(x, y)
                            assertTrue("Actual LIGHT editor backing", ColorUtils.calculateLuminance(backing) > .5)
                            assertTrue("Query ink contrast on captured backing", ColorUtils.calculateContrast(textColor, backing) >= 4.5)
                            row.put("editorBackingArgb", backing).put("queryInkArgb", textColor)
                        }
                    }
                    stabilityValidated = true
                    row.put("captureStability", "full_stamp_bracketed_PixelCopy_before_encoding")
                        .put("captureValidatedUptimeMs", SystemClock.uptimeMillis())
                    encodeCapture(bitmap, file)
                    row.put("bytes", file.length()).put("sha256", sha(file)).put("status", "encoded_pending_owner")
                    main {
                        val published = publicationOwner()
                        assertEquals("$phase publication owner", capturedOwner, published.toString())
                        row.put("publicationOwner", published).put("publicationOwnerVerified", true)
                    }
                    // Stable describes the bracketed capture, not geometry throughout PNG encoding.
                    row.put("status", "captured_and_stable")
                } catch (caught: Throwable) {
                    // Keep only the pixels already returned by this owned-window request.
                    // A failed stamp is never retried, replaced, or promoted to accepted evidence.
                    val file = pendingFile; val row = pendingRow
                    if (!stabilityValidated && file != null && row != null) {
                        try {
                            row.put("status", "failed_capture_diagnostic_only")
                                .put("captureFailure", readerQualificationFailure(caught))
                                .put("captureStabilityVerified", false).put("publicationOwnerVerified", false)
                                .put("failurePixelsRetained", false)
                            if (SystemClock.uptimeMillis() < until && file.length() == 0L) {
                                encodeCapture(bitmap, file, until)
                                row.put("bytes", file.length()).put("sha256", sha(file))
                                    .put("failurePixelsRetained", true)
                            } else row.put("failurePixelsRetained", false)
                                .put("failurePixelsOmitted", "original capture deadline or nonempty output")
                        } catch (diagnosticFailure: Throwable) {
                            caught.addSuppressed(diagnosticFailure)
                        }
                    }
                    throw caught
                } finally { bitmap.recycle() }
            } catch (caught: Throwable) {
                copied.whenComplete { bitmap, _ -> bitmap?.takeUnless { it.isRecycled }?.recycle() }
                copied.cancel(false); throw caught
            }
        }
        private fun encodeCapture(bitmap: Bitmap, file: File, deadline: Long? = null) {
            file.outputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, object : FilterOutputStream(output) {
                private fun checkDeadline() {
                    check(deadline == null || SystemClock.uptimeMillis() < deadline) { "Failure PNG original capture deadline" }
                }
                override fun write(b: Int) {
                    checkDeadline(); check(encodedBytes < 24L * 1024 * 1024)
                    out.write(b); encodedBytes++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkDeadline(); check(encodedBytes + len <= 24L * 1024 * 1024)
                    out.write(b, off, len); encodedBytes += len
                }
            }).also { check(it) } }
        }
    }
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
}

/** Bounded original cause/suppressed tree for test receipts; never replaces the thrown failure. */
internal fun readerQualificationFailure(failure: Throwable): JSONObject {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var remaining = 24
    fun encode(value: Throwable, depth: Int): JSONObject {
        val result = JSONObject().put("type", value.javaClass.name).put("message", value.message?.take(1024))
        if (depth >= 5 || remaining-- <= 0 || !seen.add(value)) return result.put("truncatedOrRepeated", true)
        result.put("at", JSONArray(value.stackTrace.take(3).map { it.toString() }))
        value.cause?.let { result.put("cause", encode(it, depth + 1)) }
        result.put("suppressed", JSONArray(value.suppressed.take(8).map { encode(it, depth + 1) }))
        return result
    }
    return encode(failure, 0)
}
