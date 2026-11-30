package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.state.ViewportState
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture


@RunWith(AndroidJUnit4::class)
class NativeWorksheetSelectionUiTest {
    @Test fun accessibilityMovesAndExtendsAcrossMergedCellsAndHiddenRows() {
        val merged = SheetCellRange(0, 0, 0, 0, 1)
        val geometry = SheetGeometry(
            SheetInfo(0, "Selection actions", 3, 3, 3, 3, 120.0, 80.0, showHeadings = false),
            rowEdges = doubleArrayOf(0.0, 40.0, 40.0, 80.0),
            columnEdges = DoubleArray(4) { it * 40.0 }, merges = listOf(merged),
        )
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            scenario.onActivity { activity ->
                fixture = SelectionView(activity, geometry)
                activity.setContentView(fixture.view, ViewGroup.LayoutParams(-1, -1))
                fixture.bind()
            }
            try {
                await { onMain(scenario) { fixture.view.isAttachedToWindow && fixture.view.width > 0 } }
                scenario.onActivity {
                    val view = fixture.view
                    fun action(label: String): Int? {
                        val info = view.createAccessibilityNodeInfo()
                        try { return info.actionList.firstOrNull { it.label?.toString() == label }?.id }
                        finally { info.recycle() }
                    }
                    fun selectionState(): String {
                        val info = view.createAccessibilityNodeInfo()
                        try { return (if (Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text).toString() }
                        finally { info.recycle() }
                    }

                    assertNull(action("Move selected cell right"))
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Select first visible cell")), null))
                    assertEquals(merged, fixture.selected)
                    assertTrue(selectionState().endsWith("selected A1:B1"))
                    assertNull(action("Move selected cell left"))
                    assertNull(action("Extend selection up"))

                    val moveRight = requireNotNull(action("Move selected cell right"))
                    assertTrue(view.performAccessibilityAction(moveRight, null))
                    val c1 = geometry.cellRange(0, 2)
                    assertEquals(c1, fixture.selected)
                    assertTrue(selectionState().endsWith("selected C1"))
                    assertFalse(view.performAccessibilityAction(moveRight, null))
                    assertNull(action("Move selected cell right"))

                    val extendDown = requireNotNull(action("Extend selection down"))
                    assertTrue(view.performAccessibilityAction(extendDown, null))
                    val c3 = geometry.cellRange(2, 2)
                    assertEquals(c1.bounds(c3), fixture.selected)
                    assertEquals(c1, fixture.anchor)
                    assertEquals(c3, fixture.focus)
                    assertTrue(selectionState().endsWith("selected C1:C3, selection focus C3"))
                    assertNull(action("Extend selection down"))

                    val moveLeft = requireNotNull(action("Move selected cell left"))
                    fixture.bind(active = false)
                    assertFalse(view.performAccessibilityAction(moveLeft, null))
                    fixture.bind()
                    assertFalse(view.performAccessibilityAction(moveLeft, null))
                    assertNotNull(action("Move selected cell left"))
                    assertEquals(c1.bounds(c3), fixture.selected)

                    // Reuse this attached view; resize only its local viewport, never the display.
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Clear cell selection")), null))
                    assertFalse(selectionState().contains(", selected "))
                    val pixelsPerUnit = worksheetScale(1f, view.resources.displayMetrics.density.toDouble())
                    val width = kotlin.math.ceil(180.0 * pixelsPerUnit).toInt()
                    val height = kotlin.math.ceil(120.0 * pixelsPerUnit).toInt()
                    fun viewport(zoom: Float, viewportWidth: Int = width) {
                        fixture.position = SheetPosition(0, zoom = zoom)
                        fixture.bind()
                        view.measure(View.MeasureSpec.makeMeasureSpec(viewportWidth, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        view.layout(0, 0, viewportWidth, height)
                    }
                    fun assertScrollActions(left: Boolean, right: Boolean, up: Boolean, down: Boolean) {
                        val info = view.createAccessibilityNodeInfo()
                        try {
                            assertEquals("Scrollability follows available movement", left || right || up || down, info.isScrollable)
                            val ids = info.actionList.map { it.id }.toSet()
                            val labels = info.actionList.mapNotNull { it.label?.toString() }.toSet()
                            val vertical = up || down
                            for ((title, available) in listOf("Scroll left" to left, "Scroll right" to right,
                                    "Scroll up" to up, "Scroll down" to down)) {
                                assertEquals(title, available, title in labels)
                            }
                            for ((id, available) in listOf(
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id to left,
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id to right,
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id to up,
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id to down,
                                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD to (if (vertical) up else left),
                                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD to (if (vertical) down else right))) {
                                assertEquals("Standard scroll action $id", available, id in ids)
                            }
                            assertTrue("Zoom in remains available", "Zoom in" in labels)
                            assertTrue("Zoom out remains available", "Zoom out" in labels)
                        } finally { info.recycle() }
                    }
                    viewport(.25f)
                    assertNull(action("Zoom out"))
                    assertNotNull(action("Zoom in"))
                    viewport(ViewportState.MAX_ZOOM)
                    assertNotNull(action("Zoom out"))
                    assertNull(action("Zoom in"))
                    viewport(1f)
                    assertScrollActions(left = false, right = false, up = false, down = false)
                    // Same physical viewport, double zoom: the 120 x 80 sheet now overflows both axes.
                    viewport(2f)
                    assertScrollActions(left = false, right = true, up = false, down = true)
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Scroll right")), null))
                    assertScrollActions(left = true, right = false, up = false, down = true)
                    assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    assertScrollActions(left = true, right = false, up = true, down = false)
                    assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id, null))
                    assertScrollActions(left = false, right = true, up = true, down = false)
                    assertFalse(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Scroll up")), null))
                    assertScrollActions(left = false, right = true, up = false, down = true)
                    viewport(1f)
                    assertScrollActions(left = false, right = false, up = false, down = false)
                    viewport(1f, ceil(100.0 * pixelsPerUnit).toInt())
                    assertScrollActions(left = false, right = true, up = false, down = false)
                    assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    assertScrollActions(left = true, right = false, up = false, down = false)
                    assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                    assertScrollActions(left = false, right = true, up = false, down = false)
                }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun selectionAccessibilityEventsCoalesceAndDiscardRetiredOwners() {
        val geometry = SheetGeometry(SheetInfo(0, "Selection announcements", 6, 6, 6, 6, 240.0, 240.0,
            showHeadings = false), rowHeight = 40.0, columnWidth = 40.0)
        val original = geometry.cellRange(0, 0)
        val middle = original.bounds(geometry.cellRange(1, 1))
        val farther = original.bounds(geometry.cellRange(2, 2))
        val generic = AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED
        val selectionChange = if (Build.VERSION.SDK_INT >= 30) AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION
            else AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        val changes = mutableListOf<Int>()
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            scenario.onActivity { activity ->
                val view = NativeWorksheetView(activity, accessibilityEnabled = { true })
                view.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun sendAccessibilityEvent(host: View, eventType: Int) {
                        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) changes += generic
                        else super.sendAccessibilityEvent(host, eventType)
                    }

                    @Suppress("DEPRECATION")
                    override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) {
                        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                            changes += event.contentChangeTypes
                            event.recycle()
                        } else super.sendAccessibilityEventUnchecked(host, event)
                    }
                }
                fixture = SelectionView(activity, geometry, view)
                fixture.selected = original; fixture.anchor = original; fixture.focus = original
                activity.setContentView(view, ViewGroup.LayoutParams(-1, -1))
                fixture.bind()
            }
            try {
                await { onMain(scenario) { fixture.view.hasWindowFocus() && !fixture.view.isLayoutRequested &&
                    fixture.view.bodySize.width > 140 * fixture.view.resources.displayMetrics.density &&
                    fixture.view.bodySize.height > 140 * fixture.view.resources.displayMetrics.density } }
                scenario.onActivity { activity ->
                    val density = activity.resources.displayMetrics.density
                    var down = 0L
                    fun send(action: Int, at: Float) {
                        if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            at * density, at * density, 0)
                        try { assertTrue(fixture.view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    changes.clear()
                    send(MotionEvent.ACTION_DOWN, 47f)
                    send(MotionEvent.ACTION_MOVE, 87f)
                    assertEquals(middle, fixture.selected)
                    send(MotionEvent.ACTION_MOVE, 127f)
                    assertEquals(farther, fixture.selected)
                    assertTrue("Transient range changes stay pending", changes.isEmpty())
                    send(MotionEvent.ACTION_UP, 127f)
                    fixture.bind()
                    assertEquals("Delivery is typed and coalesced", listOf(selectionChange), changes)

                    changes.clear()
                    send(MotionEvent.ACTION_DOWN, 127f)
                    send(MotionEvent.ACTION_MOVE, 87f)
                    assertEquals(middle, fixture.selected)
                    assertTrue(changes.isEmpty())
                    send(MotionEvent.ACTION_CANCEL, 87f)
                    assertEquals("Same-owner cancellation publishes the retained range", listOf(selectionChange), changes)

                    changes.clear()
                    send(MotionEvent.ACTION_DOWN, 87f)
                    send(MotionEvent.ACTION_MOVE, 127f)
                    assertEquals(farther, fixture.selected)
                    assertTrue(changes.isEmpty())
                    fixture.documentKey++
                    fixture.selected = original; fixture.anchor = original; fixture.focus = original
                    fixture.bind()
                    send(MotionEvent.ACTION_UP, 127f)
                    assertEquals("Replacement publishes only the new owner's refresh", listOf(generic), changes)

                    changes.clear()
                    send(MotionEvent.ACTION_DOWN, 47f)
                    send(MotionEvent.ACTION_MOVE, 87f)
                    assertEquals(middle, fixture.selected)
                    send(MotionEvent.ACTION_UP, 87f)
                    assertEquals("The new owner can publish its own selection", listOf(selectionChange), changes)

                    changes.clear()
                    send(MotionEvent.ACTION_DOWN, 87f)
                    send(MotionEvent.ACTION_MOVE, 127f)
                    assertEquals(farther, fixture.selected)
                    assertTrue(changes.isEmpty())
                    fixture.view.release()
                    assertTrue("Release discards the pending range", changes.isEmpty())
                }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun handleDisplacementPreservesMergedSelectionAndPinchHandoff() {
        val info = SheetInfo(0, "Handle boundaries", 10, 6, 10, 6, 240.0, 360.0, showHeadings = false)
        val original = SheetCellRange(0, 4, 1, 4, 2)
        val geometry = SheetGeometry(info,
            rowEdges = doubleArrayOf(0.0, 40.0, 80.0, 120.0, 160.0, 200.0, 200.0, 240.0, 280.0, 320.0, 360.0),
            columnEdges = doubleArrayOf(0.0, 40.0, 80.0, 120.0, 160.0, 200.0, 240.0),
            merges = listOf(original, SheetCellRange(0, 6, 3, 6, 4)))
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            scenario.onActivity { activity ->
                fixture = SelectionView(activity, geometry)
                activity.setContentView(fixture.view, ViewGroup.LayoutParams(-1, -1))
                fixture.bind()
            }
            await { onMain(scenario) { fixture.view.isAttachedToWindow && fixture.view.width > 0 } }
            pointer(scenario, fixture, 60f, 180f, 60f, 180f, ViewConfiguration.getLongPressTimeout().toLong() + 150)
            await { onMain(scenario) { fixture.selected == original } }
            pointer(scenario, fixture, 120f, 200f, 120f, 200f, 40)
            assertEquals(original, onSelection(scenario, fixture))
            pointer(scenario, fixture, 127f, 207f, 124f, 204f, 120)
            assertEquals(original, onSelection(scenario, fixture))
            pointer(scenario, fixture, 127f, 207f, 167f, 247f, 180, returnToStart = true) {
                assertEquals(SheetCellRange(0, 4, 1, 6, 4), onSelection(scenario, fixture))
            }
            assertEquals(original, onSelection(scenario, fixture))
            pointer(scenario, fixture, 33f, 153f, 73f, 193f, 180, returnToStart = true) {
                assertEquals(SheetCellRange(0, 4, 1, 6, 2), onSelection(scenario, fixture))
            }
            assertEquals(original, onSelection(scenario, fixture))
            val before = onPosition(scenario, fixture)
            pinch(scenario, fixture, 120f, 200f)
            await { onMain(scenario) { fixture.position.zoom > before.zoom * 1.5f && fixture.selected == original } }
            scenario.onActivity { fixture.view.release() }
        }
    }

    @Test fun quickHandleRegrabsKeepSelectionWithoutZoomingTheWorksheet() {
        val geometry = SheetGeometry(SheetInfo(0, "Handle regrabs", 10, 10, 10, 10, 400.0, 400.0,
            showHeadings = false), rowHeight = 40.0, columnWidth = 40.0)
        val original = SheetCellRange(0, 2, 2, 3, 3)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            scenario.onActivity { activity ->
                fixture = SelectionView(activity, geometry)
                activity.setContentView(fixture.view, ViewGroup.LayoutParams(-1, -1))
                fixture.bind()
            }
            try {
                fun tap(x: Float, y: Float, upX: Float = x, upY: Float = y): Pair<Long, Long> {
                    var down = 0L
                    var up = 0L
                    fun send(action: Int, px: Float, py: Float) = scenario.onActivity { activity ->
                        val now = SystemClock.uptimeMillis()
                        if (action == MotionEvent.ACTION_DOWN) down = now else up = now
                        val density = activity.resources.displayMetrics.density
                        val event = MotionEvent.obtain(down, now, action,
                            px * density, py * density, 0)
                        try { assertTrue(fixture.view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, x, y)
                    SystemClock.sleep(20)
                    send(MotionEvent.ACTION_UP, upX, upY)
                    assertTrue("Delayed dispatch did not produce a short tap",
                        up - down in 1..ViewConfiguration.getTapTimeout().toLong())
                    return down to up
                }
                fun doubleTap(x: Float, y: Float, upX: Float = x, upY: Float = y) {
                    val first = tap(x, y)
                    SystemClock.sleep(80)
                    val second = tap(x, y, upX, upY)
                    val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                    assertTrue("Regrab missed the detector's double-tap interval",
                        second.first - first.second in 80..timeout)
                    assertTrue("The first tap's confirmation deadline elapsed before the regrab",
                        second.first - first.first < timeout)
                }
                for (startHandle in listOf(false, true)) for (displaceOnRelease in listOf(false, true)) {
                    scenario.onActivity {
                        fixture.selected = original
                        fixture.anchor = geometry.cellRange(2, 2)
                        fixture.focus = geometry.cellRange(3, 3)
                        fixture.bind()
                    }
                    await { onMain(scenario) { fixture.view.hasWindowFocus() && fixture.view.width > 0 &&
                        !fixture.view.isLayoutRequested } }
                    val before = onPosition(scenario, fixture)
                    val edge = if (startHandle) 80f else 160f
                    val delta = if (!displaceOnRelease) 0f else if (startHandle) -40f else 40f
                    // The second gesture deliberately has no MOVE: UP must still
                    // sample the endpoint without starting a canvas zoom animation.
                    doubleTap(edge, edge, edge + delta, edge + delta)
                    SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 300)
                    val expected = if (!displaceOnRelease) original else if (startHandle)
                        SheetCellRange(0, 1, 1, 3, 3) else SheetCellRange(0, 2, 2, 4, 4)
                    assertEquals(expected, onSelection(scenario, fixture))
                    assertEquals("Handle regrab must preserve the viewport", before, onPosition(scenario, fixture))
                }
                // A genuine canvas double tap away from the handles must still zoom.
                doubleTap(280f, 80f)
                await { onMain(scenario) { fixture.position.zoom > 1.95f } }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun handleReleaseSamplesFinalCellAndCancelRetainsLastAcceptedRange() {
        val geometry = SheetGeometry(SheetInfo(0, "Release endpoint", 6, 6, 6, 6, 240.0, 240.0,
            showHeadings = false), rowHeight = 40.0, columnWidth = 40.0)
        val original = geometry.cellRange(0, 0)
        val middle = SheetCellRange(0, 0, 0, 1, 1)
        val farther = SheetCellRange(0, 0, 0, 2, 2)
        val copySelectedRanges = mutableListOf<SheetCellRange>()
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            scenario.onActivity { activity ->
                fixture = SelectionView(activity, geometry) { copySelectedRanges += it; true }
                fixture.selected = original; fixture.anchor = original; fixture.focus = original
                activity.setContentView(fixture.view, ViewGroup.LayoutParams(-1, -1))
                fixture.bind()
            }
            try {
                await { onMain(scenario) { fixture.view.hasWindowFocus() && fixture.view.width > 0 &&
                    !fixture.view.isLayoutRequested } }
                scenario.onActivity { activity ->
                    val density = activity.resources.displayMetrics.density
                    var down = 0L
                    fun send(action: Int, at: Float) {
                        if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            at * density, at * density, 0)
                        try { assertTrue(fixture.view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    fun assertCopySelectedRange(expected: SheetCellRange) {
                        assertEquals(expected, fixture.selected)
                        assertEquals(original, fixture.anchor)
                        assertEquals(geometry.cellRange(expected.lastRow, expected.lastColumn), fixture.focus)
                        val info = requireNotNull(fixture.view.createAccessibilityNodeInfo()) {
                            "Mounted worksheet must expose accessibility actions"
                        }
                        val copy = try { info.actionList.single { it.label?.toString() == "Copy selected cells" }.id }
                            finally { info.recycle() }
                        val before = copySelectedRanges.size
                        assertTrue(fixture.view.performAccessibilityAction(copy, null))
                        assertEquals(before + 1, copySelectedRanges.size)
                        assertEquals("Copy selected range callback", expected, copySelectedRanges.last())
                    }

                    // The grab is seven dp outside the logical corner; no return MOVE.
                    send(MotionEvent.ACTION_DOWN, 47f)
                    send(MotionEvent.ACTION_MOVE, 127f)
                    assertEquals(farther, fixture.selected)
                    send(MotionEvent.ACTION_UP, 47f)
                    assertCopySelectedRange(original)

                    send(MotionEvent.ACTION_DOWN, 47f)
                    send(MotionEvent.ACTION_MOVE, 127f)
                    send(MotionEvent.ACTION_UP, 87f)
                    assertCopySelectedRange(middle)

                    // A release can be the only displaced event in the stream.
                    send(MotionEvent.ACTION_DOWN, 87f)
                    send(MotionEvent.ACTION_UP, 127f)
                    assertCopySelectedRange(farther)

                    send(MotionEvent.ACTION_DOWN, 127f)
                    send(MotionEvent.ACTION_MOVE, 87f)
                    assertEquals(middle, fixture.selected)
                    send(MotionEvent.ACTION_CANCEL, 47f)
                    assertCopySelectedRange(middle)
                }
            } finally { scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun selectedBottomHandleKeepsItsCircleAndGutterHitAreaWithoutReplayingClear() {
        val original = SheetCellRange(0, 4, 1, 4, 2)
        val geometry = SheetGeometry(SheetInfo(0, "Bottom handle", 9, 6, 9, 6, 240.0, 360.0, showHeadings = false),
            rowEdges = DoubleArray(10) { it * 40.0 }, columnEdges = DoubleArray(7) { it * 40.0 },
            merges = listOf(original))
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            var mounted = false
            try {
                scenario.onActivity { activity ->
                    fixture = SelectionView(activity, geometry)
                    val density = activity.resources.displayMetrics.density
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        addView(fixture.view, ViewGroup.LayoutParams((240 * density).toInt(), kotlin.math.ceil(200f * density).toInt()))
                    })
                    mounted = true
                    fixture.bind()
                }
                await { onMain(scenario) { fixture.view.hasWindowFocus() && fixture.visibleSize.height == fixture.view.height &&
                    fixture.view.height > 0 && !fixture.view.isLayoutRequested } }
                scenario.onActivity {
                    val view = fixture.view
                    val initial = worksheetSelectionBounds(geometry, view.currentPosition, WorksheetPoint.Zero,
                        original, view.resources.displayMetrics.density.toDouble())
                    assertTrue("The selected bottom edge is fully visible before the gutter shrinks the body", initial.bottom <= view.height)
                    fixture.requests.clear()
                }
                pointer(scenario, fixture, 60f, 180f, 60f, 180f, ViewConfiguration.getLongPressTimeout().toLong() + 150)
                await { onMain(scenario) { fixture.selected == original && !fixture.view.isLayoutRequested &&
                    fixture.visibleSize.height < fixture.view.height } }
                lateinit var end: WorksheetPoint
                var density = 0f
                scenario.onActivity {
                    val view = fixture.view
                    density = view.resources.displayMetrics.density
                    val radius = 7f * density
                    end = worksheetSelectionBounds(geometry, view.currentPosition, WorksheetPoint.Zero,
                        original, density.toDouble()).bottomRight
                    val expectedY = geometry.rowEdge(original.lastRow + 1) - view.bodySize.height /
                        worksheetScale(view.currentPosition.zoom, density.toDouble())
                    assertEquals("Only the newly unavailable bottom strip requires a reveal", expectedY, view.currentPosition.y, 1e-5)
                    assertTrue(end.x + radius <= view.width && end.y + radius <= view.height + .001f)
                    assertTrue("The full-size circle has space outside the cell body", end.y > view.height - radius - 1f)
                    assertTrue(fixture.requests.isNotEmpty())
                    assertTrue("No stale full-body raster demand is sent while the gutter awaits layout",
                        fixture.requests.all { it.width <= fixture.visibleSize.width && it.height <= fixture.visibleSize.height })
                    // Geometry pixels use deterministic app ink, independent of system theme/grain.
                    val appPalette = nativeSystemControlPalette(view.context).copy(
                        accent = Color.BLUE, content = Color.WHITE, surfacePreset = null)
                    view.applyControlPalette(appPalette)
                    val retainedSelection = Triple(fixture.selected, fixture.anchor, fixture.focus)
                    val retainedPose = view.currentPosition
                    val retainedPosition = fixture.position
                    val retainedBody = view.bodySize
                    val retainedHeader = view.headerSize
                    val retainedVisible = fixture.visibleSize
                    val retainedBounds = worksheetSelectionBounds(geometry, retainedPose, retainedHeader,
                        original, density.toDouble())
                    fun assertAppearanceKeepsInteraction() {
                        assertEquals("Appearance retains selection and both logical endpoints", retainedSelection,
                            Triple(fixture.selected, fixture.anchor, fixture.focus))
                        assertEquals("Appearance retains the displayed pose", retainedPose, view.currentPosition)
                        assertEquals("Appearance does not publish a different pose", retainedPosition, fixture.position)
                        assertEquals(retainedBody, view.bodySize)
                        assertEquals(retainedHeader, view.headerSize)
                        assertEquals(retainedVisible, fixture.visibleSize)
                        assertEquals("The same endpoint coordinates remain available to the gutter grab", retainedBounds,
                            worksheetSelectionBounds(geometry, view.currentPosition, view.headerSize,
                                original, density.toDouble()))
                    }
                    val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(android.graphics.Canvas(image))
                        val sampleX = (end.x + radius * .65f).toInt()
                        val sampleY = (end.y + radius * .65f).toInt()
                        assertTrue("This sample is above the outer keyboard focus border", sampleY < view.height - 2f * density)
                        assertEquals("The lower outer handle arc is actually drawn", Color.BLUE, image.getPixel(sampleX, sampleY))
                        val innerX = end.x.toInt()
                        val innerY = end.y.toInt()
                        assertEquals("The inner ring uses contrasting app ink", Color.WHITE, image.getPixel(innerX, innerY))
                        val paperSample = (8f * density).toInt()
                        val originalStyle = fixture.style
                        assertEquals("The unselected document sample starts on paper", originalStyle.paper,
                            image.getPixel(paperSample, paperSample))

                        fun assertPaint(outer: Int) {
                            image.eraseColor(Color.TRANSPARENT)
                            view.draw(android.graphics.Canvas(image))
                            assertEquals("Document paper is actually rebound", fixture.style.paper,
                                image.getPixel(paperSample, paperSample))
                            assertEquals("Outer ring follows only app accent", outer, image.getPixel(sampleX, sampleY))
                            assertEquals("Inner ring does not adopt document paper", Color.WHITE, image.getPixel(innerX, innerY))
                            assertAppearanceKeepsInteraction()
                        }

                        // These are opaque interior samples. Exact alpha preservation is claimed only
                        // for drawArtwork; the separate noisy ring fixture checks transparent exterior
                        // pixels, not equality of partially covered antialiased boundary pixels.
                        fixture.style = originalStyle.copy(paper = 0xff202020.toInt(), selection = Color.GREEN)
                        fixture.bind()
                        assertPaint(Color.BLUE)
                        val changedAccent = 0xff8a136e.toInt()
                        view.applyControlPalette(appPalette.copy(accent = changedAccent))
                        assertPaint(changedAccent)
                        fixture.style = originalStyle
                        fixture.bind()
                        assertPaint(changedAccent)
                        // The unchanged real pointer sequence below now exercises this rebound ring.
                    } finally { image.recycle() }
                }
                val x = end.x / density
                val y = end.y / density + 3.5f
                assertTrue("The accepted grab begins outside the raster body", y * density > end.y)
                pointer(scenario, fixture, x, y, x, y - 40f, 120, returnToStart = true) {
                    assertEquals("The gutter hit owns the real END handle", SheetCellRange(0, 3, 1, 4, 2), onSelection(scenario, fixture))
                }
                assertEquals(original, onSelection(scenario, fixture))
                val latest = onPosition(scenario, fixture)
                scenario.onActivity {
                    fixture.selected = null; fixture.anchor = null; fixture.focus = null; fixture.bind()
                }
                await { onMain(scenario) { !fixture.view.isLayoutRequested && fixture.visibleSize.height == fixture.view.height } }
                assertEquals("Clear keeps the latest admissible interior pose", latest, onPosition(scenario, fixture))
                scenario.onActivity {
                    assertEquals(latest, fixture.view.currentPosition)
                    val size = (2f * density).toInt().coerceAtLeast(2)
                    fixture.view.layoutParams = fixture.view.layoutParams.apply { width = size; height = size }
                    fixture.selected = original; fixture.anchor = original; fixture.focus = original; fixture.bind()
                }
                await { onMain(scenario) { !fixture.view.isLayoutRequested && fixture.visibleSize == WorksheetPixelSize(1, 1) } }
                scenario.onActivity {
                    assertTrue("A physically tiny view retains positive document space", fixture.view.bodySize.width > 0 && fixture.view.bodySize.height > 0)
                }
            } finally { if (mounted) scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun frozenHandleHaloKeepsItsGrabOffsetUntilTheLogicalCornerCrossesThePane() {
        val geometry = SheetGeometry(SheetInfo(0, "Frozen halo", 20, 20, 20, 20, 800.0, 800.0,
            freezeRows = 2, freezeColumns = 1, showHeadings = false), rowHeight = 40.0, columnWidth = 40.0)
        val original = geometry.cellRange(1, 0)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            var mounted = false
            try {
                scenario.onActivity { activity ->
                    fixture = SelectionView(activity, geometry)
                    fixture.position = SheetPosition(0, 80.0, 120.0)
                    fixture.selected = original; fixture.anchor = original; fixture.focus = original
                    val density = activity.resources.displayMetrics.density
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        addView(fixture.view, ViewGroup.LayoutParams((240 * density).toInt(), (200 * density).toInt()))
                    })
                    mounted = true
                    fixture.bind()
                }
                await { onMain(scenario) { fixture.view.hasWindowFocus() && fixture.view.width > 0 &&
                    !fixture.view.isLayoutRequested && fixture.visibleSize.height < fixture.view.height } }
                // The corner is(40,80), while this grab is already in the scrolling pane.
                pointer(scenario, fixture, 44f, 84f, 43f, 83f, 120, returnToStart = true) {
                    assertEquals("An inward move remains at the frozen cell", original, onSelection(scenario, fixture))
                }
                pointer(scenario, fixture, 44f, 84f, 45f, 85f, 120, returnToStart = true) {
                    assertEquals("A real corner crossing reaches the scrolling pane", SheetCellRange(0, 1, 0, 5, 3),
                        onSelection(scenario, fixture))
                }
                assertEquals(original, onSelection(scenario, fixture))
                assertEquals(SheetPosition(0, 80.0, 120.0), onPosition(scenario, fixture))
            } finally { if (mounted) scenario.onActivity { fixture.view.release() } }
        }
    }

    @Test fun keyboardFocusPreservesBothWorksheetThumbBands() {
        checkThumbBands(withSelection = false)
    }

    @Test fun selectionGutterKeepsBothWorksheetThumbBandsAtTheBodyEdge() {
        checkThumbBands(withSelection = true)
    }

    private fun checkThumbBands(withSelection: Boolean) {
        if (!withSelection) {
            NoiseTexture.prepare()
            await { NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null }
        }
        val geometry = SheetGeometry(SheetInfo(0, "Thumbs", 16, 16, 16, 16, 384.0, 320.0,
            showHeadings = false), rowHeight = 20.0, columnWidth = 24.0)
        launchReaderTestActivity().use { scenario ->
            lateinit var fixture: SelectionView
            lateinit var host: FrameLayout
            var ownedView: NativeWorksheetView? = null
            try {
                scenario.onActivity { activity ->
                    fixture = SelectionView(activity, geometry)
                    ownedView = fixture.view
                    if (withSelection) {
                        val cell = geometry.cellRange(2, 2)
                        fixture.selected = cell
                        fixture.anchor = cell
                        fixture.focus = cell
                    }
                    val density = fixture.view.resources.displayMetrics.density
                    host = FrameLayout(activity).apply {
                        isFocusableInTouchMode = true
                        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                        addView(fixture.view, FrameLayout.LayoutParams((192 * density).roundToInt(),
                            (160 * density).roundToInt()))
                    }
                    activity.setContentView(host)
                    fixture.bind()
                }
                await { onMain(scenario) { fixture.view.hasWindowFocus() && !fixture.view.isLayoutRequested &&
                    fixture.visibleSize.width > 0 && fixture.visibleSize.height > 0 } }
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val view = fixture.view
                    assertSame(activity.window.decorView, view.rootView)
                    assertTrue(view.isShown && view.hasWindowFocus())
                    if (view.isInTouchMode) {
                        val down = SystemClock.uptimeMillis()
                        fun tab(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action,
                            KeyEvent.KEYCODE_TAB, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                            InputDevice.SOURCE_KEYBOARD)
                        try { activity.window.injectInputEvent(tab(KeyEvent.ACTION_DOWN)) }
                        finally { activity.window.injectInputEvent(tab(KeyEvent.ACTION_UP)) }
                    }
                }
                await { onMain(scenario) { fixture.view.hasWindowFocus() && !fixture.view.isInTouchMode } }
                scenario.onActivity { activity ->
                    val view = fixture.view
                    val density = view.resources.displayMetrics.density
                    val body = view.bodySize
                    val gutter = if (withSelection) 7f * density else 0f
                    assertEquals(WorksheetPoint.Zero, view.headerSize)
                    assertEquals(view.width - gutter, body.width, .01f)
                    assertEquals(view.height - gutter, body.height, .01f)
                    assertEquals(WorksheetPixelSize(ceil(body.width).toInt(), ceil(body.height).toInt()), fixture.visibleSize)
                    val viewport = fixture.visibleSize
                    val pose = view.currentPosition
                    assertEquals(SheetPosition(0), pose)
                    val requests = fixture.requests.toList()
                    assertTrue("Mounted body published raster demand", requests.isNotEmpty())
                    val palette = nativeSystemControlPalette(activity)
                    for (grain in listOf(0f, .25f)) {
                        view.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(0f, grain)))
                        for (focused in listOf(false, true)) {
                            val owner: View = if (focused) view else host
                            assertTrue(owner.requestFocus())
                            assertSame(owner, activity.currentFocus)
                            assertTrue(view.hasWindowFocus() && !view.isInTouchMode)
                            assertEquals(focused, view.isFocused)
                            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                            try {
                                view.draw(Canvas(bitmap))
                                assertThumbBand(bitmap, true, body.height, density, focused, grain)
                                assertThumbBand(bitmap, false, body.width, density, focused, grain)
                            } finally { bitmap.recycle() }
                            assertEquals(body, view.bodySize)
                            assertEquals(viewport, fixture.visibleSize)
                            assertEquals(pose, view.currentPosition)
                            assertEquals(requests, fixture.requests)
                        }
                    }
                    if (!withSelection) assertFocusStroke(fixture)
                }
            } finally {
                scenario.onActivity { ownedView?.release() }
            }
        }
    }

    private fun assertFocusStroke(fixture: SelectionView) {
        val view = fixture.view
        assertTrue(view.isFocused && view.hasWindowFocus() && !view.isInTouchMode)
        val width = view.width
        val height = view.height
        val palette = nativeSystemControlPalette(view.context)
        fun capture(): IntArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            return try {
                view.onDrawForeground(Canvas(bitmap))
                IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            } finally { bitmap.recycle() }
        }
        view.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(0f, 0f)))
        val flat = capture()
        view.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(0f, .25f)))
        val textured = capture()
        assertTrue("Focus stroke alpha must match at every pixel", flat.indices.all {
            Color.alpha(flat[it]) == Color.alpha(textured[it])
        })
        assertTrue("Transparent and partially covered edges must retain their original pixels", flat.indices.all {
            Color.alpha(flat[it]) == 255 || flat[it] == textured[it]
        })
        assertEquals(Color.TRANSPARENT, textured[(height / 2) * width + width / 2])
        fun edge(indices: IntRange, at: (Int) -> Int) {
            val colors = mutableSetOf<Int>()
            for (offset in indices) {
                val i = at(offset)
                assertEquals(Color.BLUE, flat[i])
                assertBlueFocusInk(textured[i])
                colors += textured[i]
            }
            assertTrue("Each edge must show variation within the focus ink", colors.size > 1)
        }
        edge(1 until width - 1) { it }
        edge(1 until width - 1) { (height - 1) * width + it }
        edge(1 until height - 1) { it * width }
        edge(1 until height - 1) { it * width + width - 1 }
        view.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(1f, .25f)))
        fixture.style = fixture.style.copy(paper = Color.BLACK)
        fixture.bind()
        assertArrayEquals("Underlay and background grain must not change the focus stroke", textured, capture())
    }

    private fun assertBlueFocusInk(pixel: Int) {
        // With at most 25% black/white grain, the opaque blue ink remains distinguishable.
        assertTrue("Unexpected focus ink ${Integer.toHexString(pixel)}", Color.alpha(pixel) == 255 &&
            Color.red(pixel) == Color.green(pixel) && Color.red(pixel) <= 64 && Color.blue(pixel) >= 191)
    }

    private fun assertThumbBand(bitmap: Bitmap, horizontal: Boolean, bodyEnd: Float, density: Float,
        focused: Boolean, grain: Float) {
        val along = if (horizontal) bitmap.width else bitmap.height
        val end = if (horizontal) bitmap.height else bitmap.width
        // At zero scroll this half-sheet viewport puts 1/8 on the straight thumb and 3/4 on bare paper.
        fun pixel(at: Int, cross: Int) = if (horizontal) bitmap.getPixel(at, cross) else bitmap.getPixel(cross, at)
        val ringStart = end - if (focused) 2f * density else 0f
        val thumbEnd = minOf(bodyEnd, ringStart)
        val thumbStart = thumbEnd - 3f * density
        val axis = if (horizontal) "horizontal" else "vertical"
        // Only assert whole pixels. Fractional density can put an antialiased edge between two samples.
        val interior = ceil(thumbStart).toInt() until floor(thumbEnd).toInt()
        assertFalse("No whole pixel inside the $axis thumb", interior.isEmpty())
        for (cross in floor(thumbStart).toInt() - 2 until end) {
            val label = "$axis at $cross, focus=$focused, grain=$grain, bodyEnd=$bodyEnd"
            val actual = pixel(along / 8, cross)
            if (cross >= ringStart) {
                val away = pixel(3 * along / 4, cross)
                if (grain == 0f) {
                    assertEquals("Ring over the thumb track: $label", Color.BLUE, actual)
                    assertEquals("Ring away from thumb: $label", Color.BLUE, away)
                } else {
                    assertBlueFocusInk(actual)
                    assertBlueFocusInk(away)
                }
            } else if (cross + 1 <= ringStart) {
                assertEquals("Paper away from thumb: $label", Color.WHITE, pixel(3 * along / 4, cross))
                if (cross in interior) {
                    if (grain == 0f) assertEquals("Flat thumb: $label", Color.rgb(140, 140, 140), actual)
                    else assertTrue("Visible textured thumb: $label, pixel=$actual",
                        Color.red(actual) in 1..249 && Color.red(actual) == Color.green(actual) &&
                            Color.red(actual) == Color.blue(actual))
                } else if (cross + 1 <= thumbStart || cross >= thumbEnd) {
                    assertEquals("Paper beside thumb: $label", Color.WHITE, actual)
                }
            }
        }
    }

    private class SelectionView(context: android.content.Context, val geometry: SheetGeometry,
        val view: NativeWorksheetView = NativeWorksheetView(context),
        copy: (SheetCellRange) -> Boolean = { false }) {
        var documentKey = 19L
        var position = SheetPosition(0)
        var selected: SheetCellRange? = null
        var anchor: SheetCellRange? = null
        var focus: SheetCellRange? = null
        var visibleSize = WorksheetPixelSize.Zero
        val requests = mutableListOf<app.smallthingz.alldoc.engine.SheetViewport>()
        var style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        private val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = { position = it }, request = { _, visible, _, _ -> requests += visible; null }, viewport = { size, _ -> visibleSize = size.pixelSize() },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { range, first, last ->
                selected = range; anchor = first; focus = last; bind()
            }, selection = { selected }, selectionAnchor = { anchor }, selectionFocus = { focus },
            textOpen = { false }, copy = copy, focus = {}, layout = { _, _ -> })
        fun bind(active: Boolean = true): Unit = view.bind(documentKey, geometry, position, null, selected, anchor, focus,
            active, false, null, false, style, actions)
    }

    private fun pointer(scenario: ActivityScenario<ReaderTestActivity>, fixture: SelectionView,
        x: Float, y: Float, endX: Float, endY: Float, duration: Long,
        returnToStart: Boolean = false, onArrival: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, px: Float, py: Float) = scenario.onActivity {
            val density = it.resources.displayMetrics.density
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, px * density, py * density, 0)
            try { assertTrue(fixture.view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, x, y)
        if (x == endX && y == endY) SystemClock.sleep(duration) else {
            SystemClock.sleep(duration / 2)
            send(MotionEvent.ACTION_MOVE, endX, endY)
            onArrival()
            if (returnToStart) { SystemClock.sleep(duration / 2); send(MotionEvent.ACTION_MOVE, x, y) }
        }
        send(MotionEvent.ACTION_UP, if (returnToStart) x else endX, if (returnToStart) y else endY)
    }

    private fun pinch(scenario: ActivityScenario<ReaderTestActivity>, fixture: SelectionView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        val properties = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun send(action: Int, count: Int, span: Float) = scenario.onActivity { activity ->
            val density = activity.resources.displayMetrics.density
            val coords = Array(count) { index -> MotionEvent.PointerCoords().apply {
                this.x = (x + if (index == 0) 0f else span) * density
                this.y = y * density; pressure = 1f; size = 1f
            } }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { assertTrue(fixture.view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 1, 0f)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 40f)
        SystemClock.sleep(60)
        send(MotionEvent.ACTION_MOVE, 2, 90f)
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 90f)
        send(MotionEvent.ACTION_UP, 1, 0f)
    }

    private fun onSelection(scenario: ActivityScenario<ReaderTestActivity>, fixture: SelectionView): SheetCellRange? {
        var result: SheetCellRange? = null
        scenario.onActivity { result = fixture.selected }
        return result
    }
    private fun onPosition(scenario: ActivityScenario<ReaderTestActivity>, fixture: SelectionView): SheetPosition {
        lateinit var result: SheetPosition
        scenario.onActivity { result = fixture.position }
        return result
    }
    private fun onMain(scenario: ActivityScenario<ReaderTestActivity>, block: () -> Boolean): Boolean {
        var result = false
        scenario.onActivity { result = block() }
        return result
    }
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(25)
        }
        fail("Worksheet selection did not settle")
    }
}
