package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.lifecycleScope
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderSpatialTapTest {
    @Test fun firstReleaseRevealsStationaryToolbarBeforeNextButtonDown() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "spatial-tap.pdf")
            writeReaderPdf(source, pages = 1)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = "application/pdf") }
            fixture.await { !it.loading && it.info != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                    }
                    fun find(label: String): android.view.View? = nativeTestViews(route.view).firstOrNull {
                        it.contentDescription?.toString() == label && nativeTestBounds(it) != null && it.isEnabled
                    }
                    await { var ready = false; scenario.onActivity { ready = find("Find") != null && pages.isShown }; ready }
                    val initial = AtomicReference<android.graphics.RectF>()
                    val area = AtomicReference<android.graphics.RectF>()
                    val offset = PointF()
                    var timeout = 0L
                    var slop = 0f
                    scenario.onActivity { activity ->
                        initial.set(requireNotNull(nativeTestBounds(requireNotNull(find("Find")))))
                        area.set(requireNotNull(nativeTestBounds(pages)))
                        val location = IntArray(2); route.view.getLocationInWindow(location)
                        offset.set(location[0].toFloat(), location[1].toFloat())
                        timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                        slop = ViewConfiguration.get(activity).scaledDoubleTapSlop.toFloat()
                        assertTrue(requireNotNull(nativeTestAction(pages, "Hide reading controls"))())
                    }
                    await { var hidden = false; scenario.onActivity { hidden = find("Find") == null }; hidden }
                    val bounds = area.get()
                    val first = PointF(bounds.left + bounds.width() * .93f - offset.x,
                        bounds.top + bounds.height() * .925f - offset.y)
                    val final = initial.get()
                    assertTrue(kotlin.math.hypot(first.x + offset.x - final.centerX(), first.y + offset.y - final.centerY()) > slop)
                    val cancelled = SystemClock.uptimeMillis()
                    event(scenario, route.view, MotionEvent.ACTION_DOWN, first, cancelled, cancelled)
                    event(scenario, route.view, MotionEvent.ACTION_CANCEL, first, cancelled, cancelled + 24)
                    val held = SystemClock.uptimeMillis()
                    event(scenario, route.view, MotionEvent.ACTION_DOWN, first, held, held)
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    event(scenario, route.view, MotionEvent.ACTION_UP, first, held, SystemClock.uptimeMillis())
                    scenario.onActivity { assertNull("Cancelled and long presses must not reveal chrome", find("Find")) }
                    val down = SystemClock.uptimeMillis()
                    event(scenario, route.view, MotionEvent.ACTION_DOWN, first, down, down)
                    SystemClock.sleep(24)
                    val firstUp = SystemClock.uptimeMillis()
                    event(scenario, route.view, MotionEvent.ACTION_UP, first, down, firstUp)
                    val drawn = CountDownLatch(1)
                    scenario.onActivity { route.view.postOnAnimation { route.view.postOnAnimation { drawn.countDown() } } }
                    assertTrue("Toolbar frame was not scheduled", drawn.await(5, TimeUnit.SECONDS))
                    val actual = AtomicReference<android.graphics.RectF>()
                    scenario.onActivity { actual.set(requireNotNull(nativeTestBounds(requireNotNull(find("Find"))))) }
                    assertEquals("Enter animation must not translate the live target", final, actual.get())
                    val secondDown = SystemClock.uptimeMillis()
                    assertTrue("Visible action must be usable before double-tap confirmation", secondDown - firstUp < timeout)
                    val button = PointF(actual.get().centerX() - offset.x, actual.get().centerY() - offset.y)
                    event(scenario, route.view, MotionEvent.ACTION_DOWN, button, secondDown, secondDown)
                    SystemClock.sleep(24)
                    event(scenario, route.view, MotionEvent.ACTION_UP, button, secondDown, SystemClock.uptimeMillis())
                    await { var opened = false; scenario.onActivity { opened = find("Close search") != null }; opened }
                    fixture.act { assertEquals("The visible button owns the second DOWN", 1f, it.viewport.zoom, .001f) }
                    scenario.onActivity { assertTrue(requireNotNull(find("Close search")).performClick()) }
                    await { var closed = false; scenario.onActivity { closed = find("Close search") == null && find("Find") != null }; closed }
                    SystemClock.sleep(timeout + 30)
                    scenario.onActivity {
                        assertNotNull("No delayed callback may hide revealed toolbar", find("Find"))
                        assertTrue(requireNotNull(nativeTestAction(pages, "Hide reading controls"))())
                    }
                    await { var hidden = false; scenario.onActivity { hidden = find("Find") == null }; hidden }
                    val document = PointF(bounds.centerX() - offset.x, bounds.top + bounds.height() * .4f - offset.y)
                    tap(scenario, route.view, document); SystemClock.sleep(80)
                    tap(scenario, route.view, PointF(document.x + 1f, document.y + 1f))
                    await { var zoomed = false; fixture.act { zoomed = it.viewport.zoom > 1.95f }; zoomed }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }

    @Test fun distantChildTapDoesNotDiscardPendingReadingAreaTap() {
        val clicks = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var root: FrameLayout
            lateinit var button: Button
            lateinit var controls: NativeReaderControls
            scenario.onActivity { activity ->
                var childGesture = false
                root = object : FrameLayout(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            childGesture = event.x >= button.left && event.x < button.right &&
                                event.y >= button.top && event.y < button.bottom
                        }
                        if (!childGesture) controls.observeTouch(event)
                        return super.dispatchTouchEvent(event)
                    }
                }.apply { isClickable = true }
                controls = NativeReaderControls(root, initialVisible = false) { }
                button = Button(activity).apply { text = "Action"; setOnClickListener { clicks.incrementAndGet() } }
                val density = activity.resources.displayMetrics.density
                root.addView(button, FrameLayout.LayoutParams((88 * density).toInt(), (88 * density).toInt(),
                    android.view.Gravity.BOTTOM or android.view.Gravity.END))
                activity.setContentView(root, android.view.ViewGroup.LayoutParams((300 * density).toInt(), (400 * density).toInt()))
            }
            await { var ready = false; scenario.onActivity { ready = root.width > 0 && button.width > 0 }; ready }
            val blank = PointF(); val action = PointF()
            var timeout = 0L
            scenario.onActivity { activity ->
                blank.set(root.width * .1f, root.height * .1f)
                action.set((button.left + button.right) / 2f, (button.top + button.bottom) / 2f)
                assertTrue(kotlin.math.hypot(action.x - blank.x, action.y - blank.y) >
                    ViewConfiguration.get(activity).scaledDoubleTapSlop)
                timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
            }
            tap(scenario, root, blank); SystemClock.sleep(80); tap(scenario, root, action)
            await { clicks.get() == 1 }
            SystemClock.sleep(timeout + 50)
            scenario.onActivity { assertTrue("Child action must not suppress reading-area tap", controls.shown); assertFalse(controls.held) }
            tap(scenario, root, blank); SystemClock.sleep(80); tap(scenario, root, PointF(blank.x + 1f, blank.y + 1f))
            SystemClock.sleep(timeout + 50)
            scenario.onActivity { assertTrue("Nearby pair stays reserved for zoom", controls.shown); assertFalse(controls.held); controls.dispose() }
            assertEquals("Background taps must not activate the child", 1, clicks.get())
        }
    }

    @Test fun worksheetDistantTapsDoNotSuppressDoubleTapOrLongPressSelection() {
        val info = SheetInfo(0, "Tap sheet", 1000, 128, 20, 10, 15360.0, 28000.0, showHeadings = false)
        val taps = AtomicInteger()
        val pose = AtomicReference(SheetPosition(0))
        val selection = AtomicReference<SheetCellRange?>()
        val geometry = SheetGeometry(info)
        launchReaderTestActivity().use { scenario ->
            lateinit var sheet: NativeWorksheetView
            lateinit var actions: NativeWorksheetView.Actions
            val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
            scenario.onActivity { activity ->
                sheet = NativeWorksheetView(activity)
                activity.setContentView(sheet)
                actions = NativeWorksheetView.Actions(
                    allowed = { true }, position = { pose.set(it) }, request = { _, _, _, _ -> null },
                    viewport = { _, _ -> }, settled = {}, direction = {}, tap = { taps.incrementAndGet() },
                    reveal = { false }, select = { range, _, _ -> selection.set(range) }, selection = { selection.get() },
                    selectionAnchor = { selection.get() }, selectionFocus = { selection.get() }, textOpen = { false },
                    copy = { false }, focus = {}, layout = { _, _ -> })
                sheet.bind(613L, geometry, SheetPosition(0), null, null, null, null, true, false, null, false, style, actions)
            }
            await { var ready = false; scenario.onActivity { ready = sheet.isShown && sheet.width > 0 && sheet.height > 0 }; ready }
            val first = PointF(); val second = PointF(); val center = PointF()
            var slop = 0f
            var timeout = 0L
            scenario.onActivity { activity ->
                slop = ViewConfiguration.get(activity).scaledDoubleTapSlop.toFloat()
                timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                first.set(sheet.width * .1f, sheet.height * .5f)
                second.set(sheet.width * .9f, first.y)
                center.set(sheet.width * .5f, sheet.height * .5f)
            }
            assertTrue(second.x - first.x > slop)
            tap(scenario, sheet, first); SystemClock.sleep(80); tap(scenario, sheet, second)
            await { taps.get() == 2 }
            assertEquals(1f, pose.get().zoom, .001f)
            SystemClock.sleep(timeout + 30)
            tap(scenario, sheet, center); SystemClock.sleep(80); tap(scenario, sheet, PointF(center.x + 1f, center.y + 1f))
            await { pose.get().zoom > 1.95f }
            assertEquals(2, taps.get())
            val held = SystemClock.uptimeMillis()
            event(scenario, sheet, MotionEvent.ACTION_DOWN, center, held, held)
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
            event(scenario, sheet, MotionEvent.ACTION_UP, center, held, SystemClock.uptimeMillis())
            await { selection.get() != null }
            scenario.onActivity {
                sheet.bind(613L, geometry, pose.get(), null, selection.get(), selection.get(), selection.get(),
                    true, false, null, false, style, actions)
                assertTrue(nativeTestStateDescription(sheet)?.contains(", selected ") == true)
            }
            assertEquals("Worksheet long press selects rather than dispatching a tap", 2, taps.get())
            scenario.onActivity { sheet.release() }
        }
    }

    @Test fun distantTapsCancellationAndEventTimeDoubleTapKeepTheirOwnership() {
        val bitmap = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                val taps = AtomicInteger()
                val pose = AtomicReference(ViewportState())
                lateinit var pages: NativeReaderPages
                scenario.onActivity { activity ->
                    val density = activity.resources.displayMetrics.density
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == 611L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, value -> pose.set(value) }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = { taps.incrementAndGet() }, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    val root = FrameLayout(activity)
                    root.addView(pages, FrameLayout.LayoutParams((300 * density).toInt(), (440 * density).toInt()))
                    activity.setContentView(root)
                    pages.bind(NativeReaderPagesState(611L, 1, 0, 0f, ViewportState(), 0L,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 4f / 3f), emptyMap(),
                        mapOf(0 to PageText("Selected", listOf(TextBox(0, 8, .35f, .35f, .65f, .45f)))),
                        emptySet(), null, false, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets()))
                }
                await { var ready = false; scenario.onActivity { ready = pages.isShown && pages.width > 0 && pages.height > 0 }; ready }
                var slop = 0f
                var timeout = 0L
                val first = PointF(); val second = PointF()
                scenario.onActivity { activity ->
                    slop = ViewConfiguration.get(activity).scaledDoubleTapSlop.toFloat()
                    timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                    first.set(pages.width * .1f, pages.height * .65f)
                    second.set(pages.width * .9f, first.y)
                }
                assertTrue("Fixture points must exceed double-tap slop", second.x - first.x > slop)
                tap(scenario, pages, first); SystemClock.sleep(80); tap(scenario, pages, second)
                await { taps.get() == 2 }
                assertEquals("Distant rapid taps are not zoom", 1f, pose.get().zoom, .001f)
                SystemClock.sleep(timeout + 30)
                val cancelled = SystemClock.uptimeMillis()
                event(scenario, pages, MotionEvent.ACTION_DOWN, first, cancelled, cancelled)
                event(scenario, pages, MotionEvent.ACTION_CANCEL, first, cancelled, cancelled + 24)
                SystemClock.sleep(80)
                tap(scenario, pages, second)
                await { taps.get() == 3 }
                assertEquals(1f, pose.get().zoom, .001f)
                SystemClock.sleep(timeout + 30)
                val word = PointF()
                scenario.onActivity {
                    val page = nativeTestViews(pages).first { nativeTestDescription(it)?.startsWith("Page 1,") == true }
                    val rootPosition = IntArray(2); val pagePosition = IntArray(2)
                    pages.getLocationInWindow(rootPosition); page.getLocationInWindow(pagePosition)
                    word.set(pagePosition[0] - rootPosition[0] + page.width * .5f,
                        pagePosition[1] - rootPosition[1] + page.height * .4f)
                }
                fun longPress() {
                    val held = SystemClock.uptimeMillis()
                    event(scenario, pages, MotionEvent.ACTION_DOWN, word, held, held)
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    event(scenario, pages, MotionEvent.ACTION_UP, word, held, SystemClock.uptimeMillis())
                    await {
                        var selected = false
                        scenario.onActivity { selected = nativeTestAction(pages, "Clear text selection") != null }
                        selected
                    }
                    assertEquals("Selection long press is not a tap", 3, taps.get())
                    scenario.onActivity { assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))()) }
                }
                longPress()
                SystemClock.sleep(timeout + 30)
                val nearby = PointF(word.x + 1f, word.y + 1f)
                tap(scenario, pages, word); SystemClock.sleep(80); tap(scenario, pages, nearby)
                await { pose.get().zoom > 1.95f }
                assertEquals("Spatial double tap must not dispatch single taps", 3, taps.get())
                SystemClock.sleep(timeout + 30)
                longPress()
                SystemClock.sleep(timeout + 30)
                val base = SystemClock.uptimeMillis() - 200
                scenario.onActivity {
                    for ((action, down, at) in listOf(
                        Triple(MotionEvent.ACTION_DOWN, base, base), Triple(MotionEvent.ACTION_UP, base, base + 24),
                        Triple(MotionEvent.ACTION_DOWN, base + 104, base + 104), Triple(MotionEvent.ACTION_UP, base + 104, base + 128))) {
                        dispatch(pages, action, word, down, at)
                    }
                }
                await { pose.get().zoom < 1.01f }
                assertEquals("Queued event times retain double-tap grouping", 3, taps.get())
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    private fun tap(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        pages: android.view.View, point: PointF) {
        val down = SystemClock.uptimeMillis()
        event(scenario, pages, MotionEvent.ACTION_DOWN, point, down, down)
        SystemClock.sleep(24)
        event(scenario, pages, MotionEvent.ACTION_UP, point, down, SystemClock.uptimeMillis())
    }
    private fun event(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        pages: android.view.View, action: Int, point: PointF, down: Long, time: Long) {
        scenario.onActivity { dispatch(pages, action, point, down, time) }
    }
    private fun dispatch(pages: android.view.View, action: Int, point: PointF, down: Long, time: Long) {
        val event = MotionEvent.obtain(down, time, action, point.x, point.y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try {
            val consumed = pages.dispatchTouchEvent(event)
            if (action != MotionEvent.ACTION_CANCEL) assertTrue("Page rejected pointer ${MotionEvent.actionToString(action)}", consumed)
        } finally { event.recycle() }
    }
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!condition()) {
            assertTrue("Timed out waiting for native page gesture", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
