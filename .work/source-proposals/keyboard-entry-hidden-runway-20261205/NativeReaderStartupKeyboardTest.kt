package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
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
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.pdf.PageSize
import app.smallthingz.alldoc.state.ViewportState
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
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
            val file = File(fixture.context.root, "keyboard-entry.pdf").also(::writeKeyboardEntryPdf)
            assertAuthoredKeyboardEntryPage(file)
            val fileHash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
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
                        chrome.occupiedHeaderHeight + pages.context.readerDp(8)) else insets.getInsets(WindowInsetsCompat.Type.captionBar()).top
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
                fun assertMountedKeyboardEntryPage(controlsShown: Boolean) {
                    val row = pageRow()
                    val density = pages.resources.displayMetrics.densityDpi
                    val state = "chromeShown=$controlsShown viewport=${pages.width}x${pages.height} densityDpi=$density" +
                        " row=${row.width}x${row.height} padding=${pages.paddingTop}/${pages.paddingBottom}"
                    assertEquals(state, controlsShown, requireNotNull(find(route.view, "Home")).isShown)
                    assertEquals(state, fileHash, fixture.reader.documentHash)
                    assertEquals(state, 0.1f, requireNotNull(fixture.reader.pageAspects[0]), 0f)
                    assertEquals(state, pages.width, row.width)
                    assertEquals(state, (pages.width / 10f).roundToInt(), row.height)
                    val image = requireNotNull(fixture.reader.pageImages[0]).bitmap
                    assertSame(state, image, pages.displayedPageBitmap(0))
                    assertTrue("Published PDF raster ${image.width}x${image.height}: $state",
                        image.height in (image.width / 10)..((image.width + 9) / 10))
                    assertKeyboardEntryLandmark("reader bitmap: $state", image.width, image.height, image::getPixel)
                    val pixels = pagePixels()
                    assertKeyboardEntryLandmark("mounted page: $state", row.width, row.height) { x, y ->
                        pixels[y * row.width + x]
                    }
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
                    var lastShownClearance = "phase=initial-shown/first-sample"
                    await(scenario, "Reader pages and controls did not become ready", timeoutDetail = { lastShownClearance }) {
                        assertNull(fixture.reader.error)
                        val actualTop = pages.paddingTop
                        val actualBottom = pages.paddingBottom
                        val insets = ViewCompat.getRootWindowInsets(route.view)
                        if (insets == null) {
                            lastShownClearance = "phase=initial-shown/insets expectedPadding=unavailable actualPadding=$actualTop/$actualBottom"
                            return@await false
                        }
                        val safe = readerSafeInsets(insets)
                        val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                        val expectedTop = safe.top + maxOf(pages.context.readerDp(64),
                            chrome.occupiedHeaderHeight + pages.context.readerDp(8))
                        val expectedBottom = maxOf(safe.bottom, ime) + maxOf(pages.context.readerDp(72),
                            chrome.occupiedDockHeight + pages.context.readerDp(8))
                        val row = pages.layoutManager?.findViewByPosition(0)
                        val image = fixture.reader.pageImages[0]?.bitmap
                        val layoutReady = row != null && !fixture.reader.loading && fixture.reader.bitmap != null &&
                            pages.pageGeometry(0) != null && image != null && pages.displayedPageBitmap(0) === image &&
                            pages.isLaidOut && !pages.isLayoutRequested && !pages.isComputingLayout &&
                            !pages.hasPendingAdapterUpdates() && !row.isLayoutRequested &&
                            !route.view.isLayoutRequested && !chrome.isLayoutRequested && find(route.view, "Home")?.isShown == true
                        if (!layoutReady || actualTop != expectedTop || actualBottom != expectedBottom) {
                            val phase = if (layoutReady) "padding" else "layout-bitmap-home"
                            lastShownClearance = "phase=initial-shown/$phase expectedPadding=$expectedTop/$expectedBottom" +
                                " actualPadding=$actualTop/$actualBottom"
                            return@await false
                        }
                        readingPlacement()
                        assertMountedKeyboardEntryPage(controlsShown = true)
                        true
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
                        assertMountedKeyboardEntryPage(controlsShown = false)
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
                        assertMountedKeyboardEntryPage(controlsShown = true)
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

    private fun writeKeyboardEntryPdf(file: File) {
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(640, 64, 0).create())
            try {
                val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 18f }
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawText("Keyboard entry page 1", 12f, 26f, ink)
                ink.textSize = 14f
                page.canvas.drawText(UUID.randomUUID().toString(), 12f, 51f, ink)
                page.canvas.drawRect(496f, 12f, 560f, 52f, ink)
                page.canvas.drawRect(560f, 12f, 592f, 28f, ink)
            } finally { document.finishPage(page) }
            file.outputStream().use(document::writeTo)
        } finally { document.close() }
    }

    private fun assertAuthoredKeyboardEntryPage(file: File) {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(fd) // The renderer owns the descriptor after successful construction.
        } catch (failure: Throwable) {
            fd.close()
            throw failure
        }
        renderer.use { pdf ->
            assertEquals(1, pdf.pageCount)
            pdf.openPage(0).use { page ->
                assertEquals(640, page.width)
                assertEquals(64, page.height)
                fun verifyAt(width: Int, height: Int, expectedRow: Int, expectedRaster: Int,
                    inspect: (Bitmap) -> Unit = {}) {
                    val aspect = page.height.toFloat() / page.width
                    val extent = nativePageImageExtent(width.toFloat(), height.toFloat(), aspect, ViewportState(),
                        horizontal = false, inset = 0f)
                    assertEquals("Normal row height at ${width}x$height", expectedRow, extent.roundToInt())
                    val size = PageSize.fit(page.width, page.height, width)
                    assertEquals(width, size.width)
                    assertEquals(expectedRaster, size.height)
                    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        assertKeyboardEntryLandmark("decoded PDF at ${size.width}x${size.height}",
                            bitmap.width, bitmap.height, bitmap::getPixel)
                        inspect(bitmap)
                    } finally { bitmap.recycle() }
                }
                verifyAt(640, 1280, expectedRow = 64, expectedRaster = 64) { bitmap ->
                    val strip = IntArray(160)
                    for (y in 0 until 64) {
                        bitmap.getPixels(strip, 0, strip.size, 480, y, strip.size, 1)
                        for (i in strip.indices) {
                            val x = 480 + i
                            val marked = (x in 496 until 560 && y in 12 until 52) ||
                                (x in 560 until 592 && y in 12 until 28)
                            val expected = if (marked) Color.BLACK else Color.WHITE
                            if (strip[i] != expected) fail("Incorrect authored PDF landmark at ($x, $y)")
                        }
                    }
                }
                verifyAt(1536, 800, expectedRow = 154, expectedRaster = 153)
            }
        }
    }

    private fun assertKeyboardEntryLandmark(label: String, width: Int, height: Int, pixel: (Int, Int) -> Int) {
        // Sample interiors in authored coordinates. The reader can map ink and paper to its active palette.
        fun tone(x: Int, y: Int): Int {
            val color = pixel(x, y)
            return (299 * Color.red(color) + 587 * Color.green(color) + 114 * Color.blue(color)) / 1000
        }
        val paper = tone(616 * width / 640, 36 * height / 64)
        val ink = tone(528 * width / 640, 36 * height / 64)
        val contrast = abs(paper - ink)
        assertTrue("Missing ink/paper contrast in $label", contrast >= 64)
        fun expect(x: Int, y: Int, reference: Int) {
            val cx = x * width / 640
            val cy = y * height / 64
            assertTrue("Landmark patch clipped at ($x, $y) in $label",
                cx in 1 until width - 1 && cy in 1 until height - 1)
            for (py in cy - 1..cy + 1) for (px in cx - 1..cx + 1) {
                if (abs(tone(px, py) - reference) > contrast / 3)
                    fail("Wrong landmark patch at ($px, $py) for ($x, $y) in $label")
            }
        }
        expect(504, 18, ink)
        expect(552, 46, ink)
        expect(584, 20, ink)
        expect(488, 36, paper)
        expect(528, 6, paper)
        expect(528, 58, paper)
        expect(576, 36, paper)
        expect(600, 20, paper)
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
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String,
        timeoutDetail: (() -> String)? = null, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            if (SystemClock.uptimeMillis() >= deadline) {
                fail(timeoutDetail?.let { "$message: ${it()}" } ?: message)
            }
            SystemClock.sleep(16)
        }
    }
}
