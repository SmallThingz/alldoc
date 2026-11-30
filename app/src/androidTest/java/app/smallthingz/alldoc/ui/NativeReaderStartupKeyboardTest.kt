package app.smallthingz.alldoc.ui

import android.content.Intent
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderStartupKeyboardTest {
    @Test fun keyboardFocusEntryRevealsHiddenControlsWithoutMovingDocumentFocus() =
        checkKeyboardModeEntry(retainTouchFocus = false)

    @Test fun leavingTouchModeRevealsControlsWhenPagesAlreadyOwnFocus() =
        checkKeyboardModeEntry(retainTouchFocus = true)

    private data class ReadingPlacement(
        val pagesInWindow: Rect,
        val rowRelativeToRunway: Rect,
        val geometry: NativePageGeometry,
        val displayedPose: ViewportState,
    )

    private fun checkKeyboardModeEntry(retainTouchFocus: Boolean) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "keyboard-entry.pdf").also { writeReaderPdf(it, pages = 1) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                lateinit var chrome: NativeDocumentChrome
                lateinit var origin: Button
                var routeActive = true
                var homeCalls = 0
                var escapeDown = 0L
                var collector: Job? = null
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                var originalTouchMode: Boolean? = null
                var pointerDown = 0L
                var beforePage = 0
                var beforeFraction = 0f
                var beforePose = ViewportState()
                lateinit var beforePlacement: ReadingPlacement
                lateinit var pixelsBeforeEscape: IntArray
                lateinit var bitmapBeforeEscape: android.graphics.Bitmap
                fun pageRow(): View = requireNotNull(pages.layoutManager?.findViewByPosition(0))

                fun pagePixels(): IntArray {
                    val row = pageRow()
                    val capture = android.graphics.Bitmap.createBitmap(row.width, row.height,
                        android.graphics.Bitmap.Config.ARGB_8888)
                    return try {
                        // Keep Pages' foreground/focus drawing, but compare the same page-local pixels
                        // when showing or hiding Chrome translates the whole row.
                        pages.draw(android.graphics.Canvas(capture).apply {
                            translate(-row.left.toFloat(), -row.top.toFloat())
                        })
                        IntArray(capture.width * capture.height).also {
                            capture.getPixels(it, 0, capture.width, 0, 0, capture.width, capture.height)
                        }
                    } finally {
                        capture.recycle()
                    }
                }
                fun frames() {
                    val ready = CountDownLatch(1)
                    scenario.onActivity { route.view.postOnAnimation { route.view.postOnAnimation { ready.countDown() } } }
                    assertTrue("Focus did not reach the next two frames", ready.await(2, TimeUnit.SECONDS))
                }
                fun assertDocumentStateUnchanged() {
                    assertEquals("Keyboard focus must not activate Home", 0, homeCalls)
                    assertEquals(beforePage, fixture.reader.anchorPage)
                    assertEquals(beforeFraction, fixture.reader.pageFraction, 0f)
                    assertEquals(beforePose, fixture.reader.viewport)
                }
                fun readingPlacement(): ReadingPlacement {
                    assertFalse("This single-page fixture exercises Normal", fixture.reader.horizontalPages)
                    assertEquals(1, requireNotNull(fixture.reader.info).pageCount)
                    val row = pageRow()
                    assertTrue("The page and reading runway must be laid out before sampling",
                        pages.isLaidOut && !pages.isLayoutRequested && !pages.isComputingLayout &&
                            !pages.hasPendingAdapterUpdates() && !row.isLayoutRequested)
                    val insets = requireNotNull(ViewCompat.getRootWindowInsets(route.view))
                    val cutout = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
                    val safe = readerSafeInsets(insets)
                    val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val shown = requireNotNull(find(route.view, "Home")).isShown
                    val leading = if (shown) safe.top + maxOf(pages.context.readerDp(64),
                        chrome.occupiedHeaderHeight + pages.context.readerDp(8)) else cutout.top
                    val trailing = if (shown) maxOf(safe.bottom, ime) + maxOf(pages.context.readerDp(72),
                        chrome.occupiedDockHeight + pages.context.readerDp(8)) else maxOf(cutout.bottom, ime)
                    val state = "chromeShown=$shown row=${row.top}..${row.bottom} pageHeight=${pages.height}" +
                        " actualPadding=${pages.paddingTop}/${pages.paddingBottom} expectedPadding=$leading/$trailing"
                    assertEquals("Normal leading runway: $state", leading, pages.paddingTop)
                    assertEquals("Normal trailing runway: $state", trailing, pages.paddingBottom)
                    assertEquals("First page stays exactly at the reading start: $state", leading, row.top)
                    assertTrue("This short fixture's entire page must fit in the reading runway: $state",
                        row.width > 0 && row.height > 0 && row.left >= 0 && row.right <= pages.width &&
                            row.bottom <= pages.height - trailing)
                    val at = IntArray(2).also(pages::getLocationInWindow)
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    return ReadingPlacement(
                        Rect(at[0], at[1], at[0] + pages.width, at[1] + pages.height),
                        Rect(row.left, row.top - leading, row.right, row.bottom - leading),
                        geometry.copy(source = RectF(geometry.source)),
                        requireNotNull(pages.displayedPagePose(0)).copy(),
                    )
                }
                fun assertDocumentUnchanged() {
                    assertDocumentStateUnchanged()
                    assertEquals("Keyboard controls must retain page size, crop and position in the Normal runway",
                        beforePlacement, readingPlacement())
                }
                fun pointer(action: Int) {
                    val now = SystemClock.uptimeMillis()
                    if (action == MotionEvent.ACTION_DOWN) pointerDown = now
                    val event = MotionEvent.obtain(pointerDown, now, action, pages.width / 2f, pages.height / 2f, 0).apply {
                        source = InputDevice.SOURCE_MOUSE
                    }
                    try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                fun escape(action: Int, repeat: Int = 0, modifiers: Int = 0): Boolean {
                    val now = SystemClock.uptimeMillis()
                    if (action == KeyEvent.ACTION_DOWN && repeat == 0) escapeDown = now
                    return route.view.dispatchKeyEvent(KeyEvent(escapeDown, now, action,
                        KeyEvent.KEYCODE_ESCAPE, repeat, modifiers))
                }
                fun deliveredTab(reverse: Boolean) {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        assertTrue(activity.window.decorView.hasWindowFocus())
                        val now = SystemClock.uptimeMillis()
                        val modifiers = if (reverse) KeyEvent.META_SHIFT_ON else 0
                        assertTrue(activity.window.callback.dispatchKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, modifiers)))
                        activity.window.callback.dispatchKeyEvent(
                            KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, 0, modifiers))
                    }
                    frames() // Chrome reports its new runway asynchronously; retain the same two-frame fence.
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, { homeCalls++ }, {}, {})
                        origin = Button(activity).apply {
                            text = "Keyboard entry origin"; contentDescription = text
                            visibility = View.INVISIBLE // Keep its space stable without offering an initial focus target.
                        }
                        activity.setContentView(LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(origin, LinearLayout.LayoutParams(-1, -2))
                            addView(route.view, LinearLayout.LayoutParams(-1, 0, 1f))
                        })
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(routeActive) } }
                        route.bind(true)
                        pages = requireNotNull(findPages(route.view)) as NativeReaderPages
                        chrome = generateSequence(requireNotNull(find(route.view, "Home"))) { it.parent as? View }
                            .filterIsInstance<NativeDocumentChrome>().single()
                    }
                    await(scenario, "Reader pages and controls did not become ready") {
                        assertNull(fixture.reader.error)
                        !fixture.reader.loading && fixture.reader.bitmap != null &&
                            pages.pageGeometry(0) != null && pages.displayedPageBitmap(0) != null &&
                            !pages.isLayoutRequested && find(route.view, "Home")?.isShown == true
                    }
                    scenario.onActivity { originalTouchMode = pages.isInTouchMode }
                    instrumentation.setInTouchMode(true)
                    await(scenario, "Fixture did not enter real window touch mode") { pages.isInTouchMode }
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        assertTrue(activity.window.decorView.hasWindowFocus())
                        assertTrue(action(pages, "Hide reading controls"))
                        if (retainTouchFocus) {
                            assertTrue("RecyclerView retains its ordinary touch-focus capability", pages.isFocusableInTouchMode)
                            assertTrue(pages.requestFocus())
                        } else {
                            // Force the separate unfocused origin without another visible keyboard target.
                            pages.isFocusableInTouchMode = false
                            pages.clearFocus()
                        }
                    }
                    await(scenario, "Hidden touch-mode origin did not settle") {
                        find(route.view, "Home")?.isShown != true && pages.isInTouchMode &&
                            pages.hasFocus() == retainTouchFocus
                    }
                    frames()
                    scenario.onActivity {
                        assertTrue(pages.isInTouchMode)
                        assertEquals(retainTouchFocus, pages.hasFocus())
                        assertFalse("Touch focus must not reveal chrome", requireNotNull(find(route.view, "Home")).isShown)
                        beforePage = fixture.reader.anchorPage
                        beforeFraction = fixture.reader.pageFraction
                        beforePose = fixture.reader.viewport
                        beforePlacement = readingPlacement()
                    }
                    // Drive the framework touch-mode/focus lifecycle, not Window.callback's later key stage.
                    instrumentation.setInTouchMode(false)
                    await(scenario, "Keyboard-mode entry did not reveal controls while retaining Pages focus") {
                        !pages.isInTouchMode && pages.hasFocus() && find(route.view, "Home")?.isShown == true
                    }
                    frames()
                    scenario.onActivity {
                        assertTrue("Revealing controls cannot transfer the platform-selected focus", pages.hasFocus())
                        assertDocumentUnchanged()
                        pages.isFocusableInTouchMode = true
                        origin.visibility = View.VISIBLE
                        assertTrue(origin.requestFocus())
                        assertTrue(action(pages, "Hide reading controls"))
                        assertFalse(pages.isInTouchMode)
                        assertFalse(pages.hasFocus())
                        // Direct view dispatch preserves keyboard mode and exercises pointer-origin focus.
                        pointer(MotionEvent.ACTION_DOWN)
                        assertTrue(pages.hasFocus())
                    }
                    frames()
                    scenario.onActivity {
                        assertFalse("The pointer fixture must remain in keyboard mode", pages.isInTouchMode)
                        assertTrue(pages.hasFocus())
                        assertFalse("Pointer-origin focus must cancel the queued keyboard reveal",
                            requireNotNull(find(route.view, "Home")).isShown)
                        assertDocumentUnchanged()
                        pointer(MotionEvent.ACTION_CANCEL)
                        assertTrue(origin.requestFocus())
                        assertTrue(pages.requestFocus()) // Queues a reveal in keyboard mode.
                        routeActive = false
                        route.bind(false) // Retire ownership before the posted callback can run.
                    }
                    frames()
                    scenario.onActivity {
                        assertFalse("An inactive route must cancel the queued keyboard reveal",
                            requireNotNull(find(route.view, "Home")).isShown)
                        assertDocumentUnchanged()
                        routeActive = true
                        route.bind(true)
                        origin.visibility = View.INVISIBLE
                    }
                    deliveredTab(reverse = false)
                    await(scenario, "A delivered Tab did not reveal and focus Home") {
                        find(route.view, "Home")?.let { it.isShown && it.isFocused } == true
                    }
                    scenario.onActivity {
                        val home = requireNotNull(find(route.view, "Home"))
                        assertDocumentUnchanged()
                        assertFalse("Modified Escape is not a reading command",
                            escape(KeyEvent.ACTION_DOWN, modifiers = KeyEvent.META_CTRL_ON))
                        assertFalse(escape(KeyEvent.ACTION_UP, modifiers = KeyEvent.META_CTRL_ON))
                        assertFalse("An unowned repeat cannot hide controls", escape(KeyEvent.ACTION_DOWN, repeat = 1))
                        assertFalse(escape(KeyEvent.ACTION_UP))
                        assertTrue(home.isShown && home.isFocused)
                        routeActive = false
                        route.bind(false)
                        assertFalse("An inactive route cannot take Escape", escape(KeyEvent.ACTION_DOWN))
                        assertFalse(escape(KeyEvent.ACTION_UP))
                        assertTrue(home.isShown)
                        routeActive = true
                        route.bind(true)
                        assertTrue(home.requestFocus())
                    }
                    frames()
                    await(scenario, "Reactivated page rendering did not settle before the focus comparison") {
                        assertNull(fixture.reader.error)
                        val image = fixture.reader.pageImages[0]?.bitmap
                        val region = pages.pageVisibleRegion(0)
                        !fixture.reader.loading && !pages.isLayoutRequested && image != null &&
                            pages.displayedPageBitmap(0) === image &&
                            (region == null || fixture.reader.pageDetails[0]?.let { pageDetailCovers(it.region, region, 1) } == true) &&
                            find(route.view, "Home")?.let { it.isShown && it.isFocused } == true
                    }
                    frames() // Apply any published detail to the native View before taking the baseline.
                    scenario.onActivity {
                        val home = requireNotNull(find(route.view, "Home"))
                        assertTrue(home.isFocused)
                        assertFalse(pages.isFocused)
                        assertDocumentUnchanged()
                        pixelsBeforeEscape = pagePixels()
                        bitmapBeforeEscape = requireNotNull(pages.displayedPageBitmap(0))
                        val rowPixels = IntArray(bitmapBeforeEscape.width)
                        val corner = bitmapBeforeEscape.getPixel(0, 0)
                        assertTrue("The rendered fixture must contain authored content, not a uniform blank page",
                            (0 until bitmapBeforeEscape.height).any { y ->
                                bitmapBeforeEscape.getPixels(rowPixels, 0, rowPixels.size, 0, y, rowPixels.size, 1)
                                rowPixels.any { it != corner }
                            })
                        assertTrue("Plain Escape from Home returns to reading", escape(KeyEvent.ACTION_DOWN))
                        assertTrue("The owning route consumes its repeat", escape(KeyEvent.ACTION_DOWN, repeat = 1))
                        assertTrue("The owning route consumes its release", escape(KeyEvent.ACTION_UP))
                        assertTrue(pages.isFocused)
                        assertFalse(home.isShown)
                        assertDocumentStateUnchanged()
                    }
                    frames()
                    scenario.onActivity {
                        assertTrue(pages.isFocused)
                        assertFalse("Returning focus to Pages must not post a new reveal",
                            requireNotNull(find(route.view, "Home")).isShown)
                        assertDocumentUnchanged()
                        val focusedPixels = pagePixels()
                        assertSame("Keyboard focus must retain the displayed document bitmap",
                            bitmapBeforeEscape, pages.displayedPageBitmap(0))
                        assertArrayEquals("Keyboard focus must not recolor the rendered document",
                            pixelsBeforeEscape, focusedPixels)
                        assertFalse("Escape while already reading is not owned", escape(KeyEvent.ACTION_DOWN))
                        assertFalse(escape(KeyEvent.ACTION_UP))
                    }
                    deliveredTab(reverse = false)
                    await(scenario, "Tab after Escape did not reveal and focus Home again") {
                        find(route.view, "Home")?.let { it.isShown && it.isFocused } == true
                    }
                    if (!retainTouchFocus) {
                        scenario.onActivity {
                            val home = requireNotNull(find(route.view, "Home"))
                            assertTrue(home.isFocused && !home.isInTouchMode)
                            assertTrue(action(pages, "Hide reading controls"))
                            assertTrue("Semantic Hide sends focus back to Pages", pages.isFocused)
                            assertFalse(home.isShown)
                        }
                        frames()
                        scenario.onActivity {
                            assertTrue(pages.isFocused)
                            assertFalse("Focus returned by semantic Hide must not reveal chrome on the next frames",
                                requireNotNull(find(route.view, "Home")).isShown)
                            assertDocumentUnchanged()
                        }
                        deliveredTab(reverse = false)
                        await(scenario, "A deliberate Tab after semantic Hide must still reveal controls") {
                            find(route.view, "Home")?.let { it.isShown && it.isFocused } == true
                        }
                    }
                    scenario.onActivity {
                        assertDocumentUnchanged()
                        assertTrue(escape(KeyEvent.ACTION_DOWN))
                        routeActive = false
                        route.bind(false)
                        assertFalse("Deactivation retires the pending Escape release", escape(KeyEvent.ACTION_UP))
                    }
                    frames()
                    scenario.onActivity {
                        assertFalse(requireNotNull(find(route.view, "Home")).isShown)
                        assertDocumentUnchanged()
                        routeActive = true
                        route.bind(true)
                    }
                    deliveredTab(reverse = true)
                    await(scenario, "A delivered Shift+Tab did not focus the final dock action") {
                        find(route.view, "Export")?.let { it.isShown && it.isFocused } == true
                    }
                    scenario.onActivity {
                        assertDocumentUnchanged()
                        val viewAndZoom = requireNotNull(find(chrome, "View and zoom")) {
                            "The loaded Normal PDF must expose its View and zoom action"
                        }
                        assertTrue(viewAndZoom.isAttachedToWindow && viewAndZoom.isShown && viewAndZoom.isEnabled)
                        assertTrue(viewAndZoom.performClick())
                    }
                    await(scenario, "The View and zoom dialog did not take its window focus") {
                        chrome.currentDialog?.let { it.isShowing && it.window?.decorView?.hasWindowFocus() == true } == true
                    }
                    scenario.onActivity {
                        val dialog = requireNotNull(chrome.currentDialog)
                        assertEquals("View and zoom",
                            ViewCompat.getAccessibilityPaneTitle(requireNotNull(chrome.currentDialogContent))?.toString())
                        assertFalse("A dialog keeps Escape out of the page route", escape(KeyEvent.ACTION_DOWN))
                        assertFalse(escape(KeyEvent.ACTION_UP))
                        assertTrue(dialog.isShowing)
                        val now = SystemClock.uptimeMillis()
                        val callback = requireNotNull(dialog.window).callback
                        assertTrue(callback.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0)))
                        assertTrue(callback.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0)))
                    }
                    await(scenario, "Escape did not dismiss the dialog and return its window") {
                        chrome.currentDialog == null && route.view.hasWindowFocus()
                    }
                    frames()
                    scenario.onActivity {
                        assertTrue("Dialog Escape must not hide ordinary controls", requireNotNull(find(route.view, "Home")).isShown)
                        assertDocumentUnchanged()
                    }
                    scenario.onActivity { activity -> assertTrue("Ctrl+F must open or focus Find", dispatch(activity.window.callback, KeyEvent.META_CTRL_ON)) }
                    await(scenario, "Ctrl+F did not focus the search field") { findEdit(route.view)?.hasFocus() == true }
                    scenario.onActivity { requireNotNull(findEdit(route.view)).setText("page") }
                    scenario.onActivity { activity -> assertTrue(dispatch(activity.window.callback, KeyEvent.META_CTRL_ON)) }
                    await(scenario, "Ctrl+F inside Find must retain the existing query and focus") {
                        findEdit(route.view)?.let { it.hasFocus() && it.text.toString() == "page" } == true
                    }
                    lateinit var field: EditText
                    var editorHandledDown = false
                    var editorFocusAfterDown: View? = null
                    var editorSettledFocus: View? = null
                    fun assertFindRetained() {
                        assertSame("Escape must leave the same Find editor visible", field, findEdit(route.view))
                        assertTrue(field.isEnabled)
                        assertEquals("page", field.text.toString())
                        assertFalse("Escape in Find must not move focus into Pages", pages.hasFocus())
                        assertEquals("Escape in Find must not activate Home", 0, homeCalls)
                    }
                    scenario.onActivity {
                        field = requireNotNull(findEdit(route.view))
                        assertSame(field, route.view.rootView.findFocus())
                        val now = SystemClock.uptimeMillis()
                        // Native TextView may consume Escape to relinquish editor focus and hide the IME.
                        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0)
                        editorHandledDown = field.dispatchKeyEvent(down)
                        editorFocusAfterDown = route.view.rootView.findFocus()
                        if (field.hasFocus()) {
                            field.dispatchKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(),
                                KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0))
                        }
                    }
                    frames()
                    scenario.onActivity { activity ->
                        assertFindRetained()
                        editorSettledFocus = route.view.rootView.findFocus()
                        assertTrue("Ctrl+F must refocus the existing Find editor",
                            dispatch(activity.window.callback, KeyEvent.META_CTRL_ON))
                    }
                    await(scenario, "The retained Find editor did not regain focus after native Escape") {
                        field.hasFocus() && field.text.toString() == "page"
                    }
                    scenario.onActivity {
                        assertFindRetained()
                        assertSame(field, route.view.rootView.findFocus())
                        assertEquals("Reading Escape must leave DOWN handling to the native editor",
                            editorHandledDown, escape(KeyEvent.ACTION_DOWN))
                        assertSame("The route must not change the editor's immediate Escape focus outcome",
                            editorFocusAfterDown, route.view.rootView.findFocus())
                        escape(KeyEvent.ACTION_UP)
                    }
                    frames()
                    scenario.onActivity { activity ->
                        assertFindRetained()
                        assertSame("The route must not change the editor's settled Escape focus outcome",
                            editorSettledFocus, route.view.rootView.findFocus())
                        assertTrue("Ctrl+F must keep the query and restore focus after routed Escape",
                            dispatch(activity.window.callback, KeyEvent.META_CTRL_ON))
                    }
                    await(scenario, "The same Find editor did not retain the query and regain focus after routed Escape") {
                        findEdit(route.view) === field && field.hasFocus() && field.text.toString() == "page"
                    }
                } finally {
                    try { scenario.onActivity { collector?.cancel(); route.dispose() } }
                    finally { originalTouchMode?.let { instrumentation.setInTouchMode(it) } }
                }
            }
        }
    }

    @Test fun windowFindWorksBeforeTabAndAfterCloseWithoutReaderFocus() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "window-find.pdf").also { writeReaderPdf(it, pages = 1) }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(file)) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var callback: android.view.Window.Callback
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        callback = activity.window.callback
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario, "Reader did not become ready for its first keyboard command") {
                        assertNull(fixture.reader.error)
                        !fixture.reader.loading && fixture.reader.bitmap != null && fixture.reader.info?.textAvailable == true
                    }
                    fun clearFocus() {
                        await(scenario, "Reader window did not regain keyboard focus") { route.view.rootView.hasWindowFocus() }
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertTrue(activity.window.decorView.hasWindowFocus())
                            route.view.findFocus()?.clearFocus()
                        }
                        await(scenario, "The command must not depend on a focused reader descendant") { route.view.findFocus() == null }
                    }
                    fun closeFind() {
                        scenario.onActivity { assertTrue(requireNotNull(find(route.view, "Close search")).performClick()) }
                        await(scenario, "Close Find did not remove the editable search surface") { findEdit(route.view)?.isShown != true }
                        scenario.onActivity { assertFalse(fixture.reader.textMode) }
                    }
                    scenario.onActivity { assertTrue(findEdit(route.view)?.isShown != true) }
                    clearFocus()
                    scenario.onActivity { assertTrue("First Ctrl+F must work before any Tab", dispatch(callback, KeyEvent.META_CTRL_ON)) }
                    await(scenario, "Initial Ctrl+F did not create and focus the editable Find field") { findEdit(route.view)?.hasFocus() == true }
                    closeFind()
                    clearFocus()
                    scenario.onActivity {
                        dispatch(callback, 0)
                        dispatch(callback, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON)
                        assertFalse("Plain F and Ctrl+Alt+F must not enter Search", fixture.reader.textMode)
                        assertTrue(findEdit(route.view)?.isShown != true)
                        assertTrue("Shortcut dispatch must reopen Find after Close without Tab", dispatch(callback, KeyEvent.META_CTRL_ON, true))
                    }
                    await(scenario, "Reopened Ctrl+F did not focus the editable field") { findEdit(route.view)?.hasFocus() == true }
                    closeFind()
                    whileFixtureStopped(scenario) {
                        assertFalse("The stopped reader must decline Ctrl+F", dispatch(callback, KeyEvent.META_CTRL_ON))
                        assertFalse("A background reader must not enter Find", fixture.reader.textMode)
                    }
                    clearFocus()
                    scenario.onActivity { activity ->
                        assertSame("The original Find window callback must resume", callback, activity.window.callback)
                        assertTrue("Find must recover when its window resumes", dispatch(callback, KeyEvent.META_CTRL_ON))
                    }
                    await(scenario, "Resumed Find did not focus its editable field") { findEdit(route.view)?.hasFocus() == true }
                    closeFind()
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
        }

    private fun whileFixtureStopped(scenario: ActivityScenario<ReaderTestActivity>, block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        // ActivityScenario matches launch actions. The cover belongs to this task but must never
        // be mistaken for the scenario Activity. No NEW_TASK means no separate recent entry.
        val action = "app.smallthingz.alldoc.TEST_FIND_COVER.${UUID.randomUUID()}"
        lateinit var owner: ReaderTestActivity
        var taskId = -1
        var displayId = -1
        var cover: ReaderTestActivity? = null
        var ambiguousCover = false
        var listening = false
        var launchAccepted = false
        val observeCover = ActivityLifecycleCallback { activity, _ ->
            if (activity is ReaderTestActivity && activity.intent.action == action) {
                if (cover == null) cover = activity else if (cover !== activity) ambiguousCover = true
            }
        }
        fun verifyCover(parked: ReaderTestActivity) {
            check(!ambiguousCover && parked !== owner && parked.componentName == owner.componentName &&
                parked.intent.action == action && !parked.isTaskRoot && parked.taskId == taskId)
        }
        var primaryFailure: Throwable? = null
        try {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                check(activity.isTaskRoot && activity.taskId >= 0 && activity.window.decorView.hasWindowFocus() &&
                    monitor.getLifecycleStageOf(activity) == Stage.RESUMED)
                owner = activity
                taskId = activity.taskId
                displayId = requireNotNull(activity.window.decorView.display).displayId
                monitor.addLifecycleCallback(observeCover)
                listening = true
                activity.startActivity(Intent(activity, ReaderTestActivity::class.java).setAction(action))
                launchAccepted = true
            }
            await(scenario, "The same-task cover did not stop the owned reader fixture") {
                val parked = cover ?: return@await false
                verifyCover(parked)
                monitor.getLifecycleStageOf(owner) == Stage.STOPPED &&
                    monitor.getLifecycleStageOf(parked) == Stage.RESUMED &&
                    parked.window.decorView.display?.displayId == displayId &&
                    !owner.window.decorView.hasWindowFocus() && parked.window.decorView.hasWindowFocus()
            }
            scenario.onActivity { activity ->
                assertSame(owner, activity)
                assertEquals(Stage.STOPPED, monitor.getLifecycleStageOf(owner))
                block()
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (listening) try {
                try {
                    if (launchAccepted) {
                        var finishRequested = false
                        // Drain an accepted launch even if the first wait failed before the cover arrived.
                        await(scenario, "The accepted cover did not close and return to the original fixture") {
                            val parked = cover ?: return@await false
                            check(!ambiguousCover)
                            if (!parked.isDestroyed && !parked.isFinishing && !finishRequested) {
                                verifyCover(parked)
                                finishRequested = true
                                parked.finish() // Leave the scenario root in its own task.
                            }
                            parked.isDestroyed && owner.taskId == taskId && owner.isTaskRoot &&
                                monitor.getLifecycleStageOf(owner) == Stage.RESUMED &&
                                owner.window.decorView.display?.displayId == displayId && owner.window.decorView.hasWindowFocus()
                        }
                    }
                } finally {
                    instrumentation.runOnMainSync { monitor.removeLifecycleCallback(observeCover) }
                }
            } catch (cleanupFailure: Throwable) {
                primaryFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
            }
        }
    }

    private fun action(view: View, label: String): Boolean {
        val node = view.createAccessibilityNodeInfo()
        val id = node.actionList.firstOrNull { it.label?.toString() == label }?.id ?: return false
        return view.performAccessibilityAction(id, null)
    }
    private fun find(view: View, label: String): View? {
        if (view.contentDescription?.toString() == label) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), label)?.let { return it }
        return null
    }
    private fun findPages(view: View): View? {
        if (view is NativeReaderPages) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findPages(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun findEdit(view: View): EditText? {
        if (view is EditText && view.isShown) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findEdit(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun dispatch(callback: android.view.Window.Callback, meta: Int, shortcut: Boolean = false): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0, meta)
        val result = if (shortcut) callback.dispatchKeyShortcutEvent(down) else callback.dispatchKeyEvent(down)
        callback.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F, 0, meta))
        return result
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(16)
        }
    }
}
