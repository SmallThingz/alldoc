package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PointF
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.engine.TextBoundary
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NativePageSelectionInteractionTest {
    @Test fun measuredHandleActionsRetireSameBoundsIdsAndRejectUnavailableOwners() {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val source = PageText("ABCD", listOf(TextBox(0, 4, .1f, .2f, .9f, .4f)), glyphs =
            (0..3).map { TextBox(it, it + 1, .1f + it * .2f, .2f, .3f + it * .2f, .4f) })
        try {
            launchReaderTestActivity().use { scenario ->
                fun onMain(block: (ReaderTestActivity) -> Unit) {
                    var result: Result<Unit>? = null
                    scenario.onActivity { activity -> result = runCatching { block(activity) } }
                    checkNotNull(result).getOrThrow()
                }
                lateinit var pages: NativeReaderPages
                lateinit var state: NativeReaderPagesState
                lateinit var controller: NativePageSelectionController
                var created = false
                fun commands(provider: AccessibilityNodeProvider, id: Int): Map<String, Int> {
                    val node = provider.createAccessibilityNodeInfo(id) ?: return emptyMap()
                    return try { node.actionList.filter { it.label?.toString()?.startsWith("Move selection ") == true }
                        .associate { it.label.toString() to it.id } }
                    finally { @Suppress("DEPRECATION") node.recycle() }
                }
                fun provider() = requireNotNull(nativeTestSelectionHandleProvider(
                    requireNotNull(pages.layoutManager?.findViewByPosition(0))))
                fun select() {
                    assertTrue(controller.beginWord(0, PointF(.5f, .3f), PointF(), PointF(1f, 1f)))
                    controller.endStationaryWord()
                }
                try {
                    onMain { activity ->
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == 91L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> fail("Measured node must not query") }, selectPageText = null,
                            visibleRegions = { _, _ -> }))
                        created = true
                        activity.setContentView(pages)
                        state = NativeReaderPagesState(91L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                        pages.bind(state)
                        // Establish selection through its real owner, without synthetic touch or a production test seam.
                        val field = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
                        controller = field.get(pages) as NativePageSelectionController
                    }
                    await(scenario) { pages.pageGeometry(0) != null && pages.hasWindowFocus() }
                    onMain { select() }
                    await(scenario) { nativeTestSelectionHandleProvider(requireNotNull(pages.layoutManager?.findViewByPosition(0))) != null }
                    onMain { activity ->
                        val first = provider()
                        val firstCommands = commands(first, 1)
                        assertEquals(setOf("Move selection start later"), firstCommands.keys)
                        val oldId = firstCommands.getValue("Move selection start later")
                        assertEquals("Custom ID cannot alias helper focus/click actions", 0x02000000, oldId and 0xff000000.toInt())
                        val oldEnd = commands(first, 2).getValue("Move selection end earlier")
                        // selectAll republishes the same full range without clearing the live host.
                        assertTrue(controller.selectAll())
                        val current = provider()
                        assertSame("Same virtual host and handle bounds; only the range owner changed", first, current)
                        val replacementId = commands(current, 1).getValue("Move selection start later")
                        assertNotEquals(oldId, replacementId)
                        assertFalse(first.performAction(1, oldId, null))
                        assertFalse(current.performAction(2, replacementId, null))
                        assertTrue(current.performAction(1, replacementId, null))
                        assertEquals("BCD", controller.copyText)
                        assertFalse(current.performAction(2, oldEnd, null))
                        val disabledId = commands(current, 2).getValue("Move selection end earlier")
                        pages.isEnabled = false
                        assertFalse(current.performAction(2, disabledId, null))
                        assertTrue(commands(current, 2).isEmpty())
                        pages.isEnabled = true
                        assertFalse(current.performAction(2, disabledId, null))
                        val inactiveId = commands(current, 2).getValue("Move selection end earlier")
                        pages.bind(state.copy(active = false))
                        assertFalse(current.performAction(2, inactiveId, null))
                        pages.bind(state)
                        assertFalse(current.performAction(2, inactiveId, null))
                        val attached = provider()
                        val detachId = commands(attached, 2).getValue("Move selection end earlier")
                        activity.setContentView(FrameLayout(activity))
                        assertNull(attached.createAccessibilityNodeInfo(2))
                        assertFalse(attached.performAction(2, detachId, null))
                        activity.setContentView(pages)
                    }
                } finally { if (created) onMain { pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun queriedStartHandleAtCropEdgeKeepsLogicalEndpointAndGrabOffset() {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val lastRequest = AtomicReference<Pair<PointF, PointF>>()
        val rangeReply = kotlinx.coroutines.CompletableDeferred<Unit>()
        var holdRangeReply = false
        val retries = AtomicInteger()
        val dock = Rect()
        var rowTopBeforeRelease = 0
        var expectedTravel = 0
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                try {
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == 91L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { owner, page ->
                                assertEquals(91L, owner)
                                assertEquals(0, page)
                                retries.incrementAndGet()
                            }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = { _, _, start, end ->
                                lastRequest.set(PointF(start.x, start.y) to PointF(end.x, end.y))
                                if (holdRangeReply) rangeReply.await()
                                PageTextSelection("word", listOf(TextBox(0, 4, .1f, .2f, .75f, .4f)),
                                    TextBoundary(0, .1f, .4f), TextBoundary(4, .75f, .4f))
                            }, visibleRegions = { _, _ -> }, visibleDockBounds = { out -> out.set(dock); !dock.isEmpty }))
                        activity.setContentView(pages)
                        pages.bind(NativeReaderPagesState(91L, 4, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap, RectF(.2f, .1f, .8f, .9f))), mapOf(0 to 1f),
                            emptyMap(), emptyMap(), setOf(0), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets(), supportsPointSelection = true))
                    }
                    await(scenario) { pages.pageGeometry(0) != null }
                    var down = 0L; var x = 0f; var y = 0f
                    scenario.onActivity {
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val point = geometry.itemAt(.4f, .3f * geometry.fullHeight)
                        x = page.left + point.x; y = page.top + point.y
                        down = SystemClock.uptimeMillis()
                        dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                    }
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                    await(scenario) { handleBounds(pages, "Selection start handle") != null }
                    scenario.onActivity {
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val handle = requireNotNull(handleBounds(pages, "Selection start handle"))
                        val location = IntArray(2); pages.getLocationOnScreen(location)
                        val grabX = handle.exactCenterX() - location[0] + 3f
                        val grabY = handle.exactCenterY() - location[1] + 3f
                        fun toolbarPresent() = nativeTestViews(pages.rootView).any { it.accessibilityPaneTitle == "Text selection actions" }
                        assertTrue(toolbarPresent())
                        val oldCopy = requireNotNull(nativeTestTextAction(pages.rootView, "Copy"))
                        val originalEnd = requireNotNull(handleBounds(pages, "Selection end handle"))
                        // Place a dock across only the end grip, with the logical endpoint still above it.
                        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val rowGlobal = android.graphics.Point()
                        assertTrue(row.getGlobalVisibleRect(Rect(), rowGlobal))
                        val anchor = geometry.itemAt(.75f, .4f * geometry.fullHeight)
                        val dockTop = rowGlobal.y + anchor.y.toInt() + 2
                        dock.set(rowGlobal.x + anchor.x.toInt() - 2, dockTop, rowGlobal.x + row.width, dockTop + row.height)
                        pages.updateSelectionInsets(91L, ReaderSelectionToolbarInsets(bottom = row.height / 2))
                        val fitted = requireNotNull(handleBounds(pages, "Selection end handle"))
                        val rowScreen = IntArray(2).also(row::getLocationOnScreen)
                        assertTrue(fitted.bottom <= dockTop + rowScreen[1] - rowGlobal.y)
                        assertTrue(fitted.bottom < originalEnd.bottom)
                        assertEquals(handle, handleBounds(pages, "Selection start handle"))
                        // A lower band narrower than the artwork still cannot expose a touch over the dock.
                        val probe = ReaderSelectionGrips(pages.context)
                        val viewport = RectF(0f, 0f, row.width.toFloat(), row.height.toFloat())
                        val obstruction = Rect(0, 0, row.width, row.height - 2)
                        probe.setViewport(viewport, obstruction)
                        val tipX = row.width / 2f
                        probe.place(NativeReaderSelectionHandle.End, tipX, row.height - 1f, false, true)
                        val painted = RectF()
                        val touch = RectF()
                        assertTrue(probe.copyPaintedBounds(NativeReaderSelectionHandle.End, painted))
                        assertTrue(probe.copyTouchBounds(NativeReaderSelectionHandle.End, touch))
                        assertTrue(painted.top >= obstruction.bottom && touch.top >= obstruction.bottom)
                        assertEquals(NativeReaderSelectionHandle.End, probe.pick(touch.centerX(), touch.centerY()))
                        assertNull(probe.pick(touch.centerX(), obstruction.bottom - 1f))
                        obstruction.bottom = row.height
                        probe.setViewport(viewport, obstruction)
                        probe.place(NativeReaderSelectionHandle.End, tipX, row.height - 1f, false, true)
                        assertFalse(probe.copyPaintedBounds(NativeReaderSelectionHandle.End, painted))
                        assertFalse(probe.copyTouchBounds(NativeReaderSelectionHandle.End, touch))
                        // Artwork fits entirely beside the dock, while the platform minimum hit target can be wider.
                        probe.setViewport(viewport)
                        val sideY = viewport.centerY()
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        assertTrue(probe.copyPaintedBounds(NativeReaderSelectionHandle.End, painted))
                        assertTrue(probe.copyTouchBounds(NativeReaderSelectionHandle.End, touch))
                        val originalPaint = RectF(painted)
                        val fullHeight = probe.artworkHeight(NativeReaderSelectionHandle.End, false)
                        val dockTopLocal = sideY.toInt() + fullHeight / 2
                        obstruction.set(0, dockTopLocal, row.width, row.height)
                        probe.setViewport(viewport, obstruction)
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        val adjacentDock = Rect(row.width + 1000, dockTopLocal, row.width + 1100, row.height)
                        probe.setViewport(RectF(0f, 0f, row.width.toFloat(), dockTopLocal.toFloat()), adjacentDock)
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        assertEquals(0, probe.dockRevealDistance(NativeReaderSelectionHandle.End, row.height))
                        probe.setViewport(viewport, obstruction)
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        val distance = probe.dockRevealDistance(NativeReaderSelectionHandle.End, row.height)
                        assertEquals(kotlin.math.ceil(sideY + fullHeight - dockTopLocal).toInt(), distance)
                        assertEquals(0, probe.dockRevealDistance(NativeReaderSelectionHandle.End, dockTopLocal))
                        obstruction.offset(0, distance)
                        probe.setViewport(viewport, obstruction)
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        assertEquals(0, probe.dockRevealDistance(NativeReaderSelectionHandle.End, row.height))
                        // Put the dock boundary through the hit span. On themes where the artwork fills
                        // the touch target this also exercises fitting the artwork to the exposed side.
                        val sideEdge = maxOf(painted.left.toInt(), touch.left.toInt() + 1).coerceAtMost(tipX.toInt())
                        obstruction.set(0, 0, sideEdge, row.height)
                        probe.setViewport(viewport, obstruction)
                        probe.place(NativeReaderSelectionHandle.End, tipX, sideY, false, true)
                        assertTrue(probe.copyPaintedBounds(NativeReaderSelectionHandle.End, painted))
                        assertTrue(probe.copyTouchBounds(NativeReaderSelectionHandle.End, touch))
                        assertTrue(painted.left >= sideEdge && touch.left >= sideEdge)
                        if (originalPaint.left >= sideEdge) assertEquals(originalPaint, painted)
                        assertEquals(NativeReaderSelectionHandle.End, probe.pick(touch.centerX(), touch.centerY()))
                        assertNull(probe.pick(sideEdge - 1f, touch.centerY()))
                        dock.setEmpty()
                        pages.updateSelectionInsets(91L, ReaderSelectionToolbarInsets())
                        assertEquals(originalEnd, handleBounds(pages, "Selection end handle"))
                        val cancelled = SystemClock.uptimeMillis()
                        dispatch(pages, cancelled, cancelled, MotionEvent.ACTION_DOWN, grabX, grabY)
                        assertFalse(toolbarPresent())
                        dispatch(pages, cancelled, cancelled, MotionEvent.ACTION_CANCEL, grabX, grabY)
                        assertTrue(toolbarPresent())
                        assertEquals(handle, handleBounds(pages, "Selection start handle"))
                        assertEquals(originalEnd, handleBounds(pages, "Selection end handle"))
                        assertFalse(oldCopy.performClick())
                        val beforeSecondFinger = lastRequest.get()
                        val multi = SystemClock.uptimeMillis()
                        fun contact(action: Int, elapsed: Long, vararg ids: Int) {
                            val properties = Array(ids.size) { i -> MotionEvent.PointerProperties().apply {
                                id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER
                            } }
                            val coords = Array(ids.size) { i -> MotionEvent.PointerCoords().apply {
                                this.x = if (ids[i] == 4) grabX else grabX + geometry.scale * .15f
                                this.y = grabY; pressure = 1f; size = 1f
                            } }
                            val event = MotionEvent.obtain(multi, multi + elapsed, action, ids.size, properties, coords,
                                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                            try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        contact(MotionEvent.ACTION_DOWN, 0, 4)
                        assertFalse(toolbarPresent())
                        contact(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 30, 4, 9)
                        contact(MotionEvent.ACTION_POINTER_UP, 60, 4, 9)
                        contact(MotionEvent.ACTION_UP, 90, 9)
                        assertTrue(toolbarPresent())
                        assertSame(beforeSecondFinger, lastRequest.get())
                        assertEquals(handle, handleBounds(pages, "Selection start handle"))
                        assertEquals(originalEnd, handleBounds(pages, "Selection end handle"))
                        val info = pages.createAccessibilityNodeInfo()
                        val copyAction = try { info.actionList.single { it.label == "Copy selected text" }.id }
                            finally { @Suppress("DEPRECATION") info.recycle() }
                        holdRangeReply = true
                        val gesture = SystemClock.uptimeMillis()
                        dispatch(pages, gesture, gesture, MotionEvent.ACTION_DOWN, grabX, grabY)
                        assertFalse(toolbarPresent())
                        dispatch(pages, gesture, gesture + 80, MotionEvent.ACTION_MOVE, grabX + geometry.scale * .1f, grabY)
                        assertFalse(toolbarPresent())
                        dispatch(pages, gesture, gesture + 160, MotionEvent.ACTION_UP, grabX + geometry.scale * .1f, grabY)
                        assertFalse(toolbarPresent())
                        assertFalse(pages.performAccessibilityAction(copyAction, null))
                        // Only this accepted final response may move the row. The static dock stays in root space.
                        val startAnchor = geometry.itemAt(.2f, .4f * geometry.fullHeight)
                        val startHeight = probe.artworkHeight(NativeReaderSelectionHandle.Start, false)
                        val dockLocalY = startAnchor.y.toInt() + startHeight / 2
                        dock.set(rowGlobal.x, rowGlobal.y + dockLocalY, rowGlobal.x + row.width, rowGlobal.y + row.height)
                        rowTopBeforeRelease = row.top
                        expectedTravel = kotlin.math.ceil(minOf(startAnchor.y + startHeight, row.height.toFloat()) - dockLocalY).toInt()
                        assertTrue(expectedTravel > 0 && pages.canScrollVertically(1))
                        rangeReply.complete(Unit)
                    }
                    await(scenario) { nativeTestViews(pages.rootView).any { it.accessibilityPaneTitle == "Text selection actions" } }
                    await(scenario) { lastRequest.get()?.let { it.first.x > .19f && it.second.x > .7f } == true }
                    await(scenario) { pages.layoutManager?.findViewByPosition(0)?.top == rowTopBeforeRelease - expectedTravel }
                    lateinit var detachedProvider: AccessibilityNodeProvider
                    scenario.onActivity { activity ->
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val provider = requireNotNull(nativeTestSelectionHandleProvider(page))
                        detachedProvider = provider
                        assertNull("The page delegates real children to Android", page.accessibilityNodeProvider)
                        val pageNode = page.createAccessibilityNodeInfo()
                        try { assertEquals("Retry and the selection host are real siblings", 2, pageNode.childCount) }
                        finally { @Suppress("DEPRECATION") pageNode.recycle() }
                        val retry = requireNotNull(nativeTestTextAction(page, "Retry page 1"))
                        assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertEquals(1, retries.get())
                        val grip = requireNotNull(provider.createAccessibilityNodeInfo(1))
                        try {
                            assertTrue(grip.isVisibleToUser)
                            assertFalse(grip.isClickable)
                            assertTrue("Point-query selection has no complete measured boundary inventory",
                                grip.actionList.none { it.label?.toString()?.startsWith("Move selection ") == true })
                            assertTrue(grip.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS))
                        } finally { @Suppress("DEPRECATION") grip.recycle() }

                        activity.setContentView(FrameLayout(activity))
                        assertNull(provider.createAccessibilityNodeInfo(1))
                        assertFalse(provider.performAction(1, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                        activity.setContentView(pages)
                    }
                    await(scenario) { handleBounds(pages, "Selection start handle") != null }
                    scenario.onActivity {
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val provider = requireNotNull(nativeTestSelectionHandleProvider(page))
                        assertNotSame(detachedProvider, provider)
                        assertNull(detachedProvider.createAccessibilityNodeInfo(1))
                        assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                        assertNull(nativeTestSelectionHandleProvider(page))
                        assertNull(provider.createAccessibilityNodeInfo(1))
                        assertFalse(provider.performAction(1, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                        assertNotNull(nativeTestTextAction(page, "Retry page 1"))
                    }
                    val (moved, fixed) = requireNotNull(lastRequest.get())
                    assertEquals(.2f, moved.x, .01f)
                    assertEquals(.75f, fixed.x, .01f)
                    assertEquals(.4f, moved.y, .01f)
                    assertEquals(.4f, fixed.y, .01f)
                } finally { scenario.onActivity { pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun longPressSelectsTheSmallOverlappingWordAndExposesCopyAndClear() {
        val source = PageText("large small tail", listOf(
            TextBox(0, 5, .1f, .1f, .8f, .5f), TextBox(6, 11, .3f, .2f, .4f, .3f),
            TextBox(12, 16, .82f, .2f, .9f, .3f)))
        val bitmap = Bitmap.createBitmap(400, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val taps = AtomicInteger()
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var clipboard: ClipboardManager
                var original: ClipData? = null
                try {
                    scenario.onActivity { activity ->
                        clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        original = clipboard.primaryClip
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == 754L || it == 755L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = { taps.incrementAndGet() }, revealControls = { false }, retryPage = { _, _ -> },
                            readText = null, requestPageText = { _, _ -> }, selectPageText = null,
                            visibleRegions = { _, _ -> }))
                        activity.setContentView(pages)
                        pages.bind(NativeReaderPagesState(754L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                        pages.bind(NativeReaderPagesState(754L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, false, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                        assertNull("Inactive pages must not expose selection actions", nativeTestAction(pages, "Copy selected text"))
                        pages.bind(NativeReaderPagesState(754L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                        assertNotNull("Resuming must retain the accepted selection", nativeTestAction(pages, "Copy selected text"))
                    }
                    await(scenario) { pages.pageGeometry(0) != null && pages.layoutManager?.findViewByPosition(0) != null }
                    var down = 0L
                    var x = 0f
                    var y = 0f
                    scenario.onActivity {
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val point = geometry.itemAt(.35f, .25f * geometry.fullHeight)
                        x = page.left + point.x
                        y = page.top + point.y
                        down = SystemClock.uptimeMillis()
                        dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                    }
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                    await(scenario) { nativeTestAction(pages, "Copy selected text") != null }
                    scenario.onActivity {
                        pages.bind(NativeReaderPagesState(754L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), emptyMap(),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                        assertNotNull("Evicting text metadata must retain the accepted selection",
                            nativeTestAction(pages, "Copy selected text"))
                        pages.bind(NativeReaderPagesState(754L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                    }
                    lateinit var staleCopy: () -> Boolean
                    scenario.onActivity {
                        assertEquals("Selection must not toggle the reader controls", 0, taps.get())
                        staleCopy = requireNotNull(nativeTestAction(pages, "Copy selected text"))
                        assertTrue(staleCopy())
                        assertEquals("small", clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                    }
                    await(scenario) { handleBounds(pages, "Selection end handle") != null }
                    scenario.onActivity {
                        assertNotNull(handleBounds(pages, "Selection start handle"))
                        assertHandleExplorationIfEnabled(requireNotNull(pages.layoutManager?.findViewByPosition(0)))
                        val handle = requireNotNull(handleBounds(pages, "Selection end handle"))
                        val location = IntArray(2)
                        pages.getLocationOnScreen(location)
                        val startX = handle.exactCenterX() - location[0]
                        val startY = handle.exactCenterY() - location[1]
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val target = geometry.itemAt(.9f, .3f * geometry.fullHeight)
                        val endX = page.left + target.x
                        val endY = page.top + target.y
                        val gesture = SystemClock.uptimeMillis()
                        dispatch(pages, gesture, gesture, MotionEvent.ACTION_DOWN, startX, startY)
                        dispatch(pages, gesture, gesture + 80, MotionEvent.ACTION_MOVE, endX, endY)
                        dispatch(pages, gesture, gesture + 160, MotionEvent.ACTION_UP, endX, endY)
                    }
                    await(scenario) { nativeTestAction(pages, "Copy selected text") != null }
                    scenario.onActivity {
                        assertTrue(requireNotNull(nativeTestAction(pages, "Copy selected text"))())
                        assertEquals("small tail", clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                        assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                    }
                    await(scenario) { nativeTestAction(pages, "Copy selected text") == null }
                    scenario.onActivity {
                        pages.bind(NativeReaderPagesState(755L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                    }
                    await(scenario) { pages.pageGeometry(0) != null && pages.layoutManager?.findViewByPosition(0) != null }
                    scenario.onActivity {
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val point = geometry.itemAt(.35f, .25f * geometry.fullHeight)
                        x = page.left + point.x
                        y = page.top + point.y
                        down = SystemClock.uptimeMillis()
                        dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                    }
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                    await(scenario) { nativeTestAction(pages, "Copy selected text") != null }
                    scenario.onActivity {
                        assertFalse("Old document actions must not operate on the replacement selection", staleCopy())
                        assertTrue(requireNotNull(nativeTestAction(pages, "Copy selected text"))())
                        assertEquals("small", clipboard.primaryClip?.getItemAt(0)?.coerceToText(pages.context)?.toString())
                    }
                } finally {
                    scenario.onActivity {
                        pages.dispose()
                        if (original != null) clipboard.setPrimaryClip(original!!) else if (android.os.Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun rangeCopyRestoresOwnedWritesAndLeavesForeignWritesAlone() {
        val authored = "Small"
        val source = PageText(authored, listOf(TextBox(0, authored.length, .2f, .2f, .5f, .35f)))
        val bitmap = Bitmap.createBitmap(400, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var created = false
                try {
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == 756L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        created = true
                        activity.setContentView(pages)
                        pages.bind(NativeReaderPagesState(756L, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to .4f), emptyMap(), mapOf(0 to source),
                            emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                    }
                    await(scenario) { pages.pageGeometry(0) != null && pages.hasWindowFocus() }
                    var down = 0L
                    var x = 0f
                    var y = 0f
                    scenario.onActivity {
                        val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val point = geometry.itemAt(.35f, .275f * geometry.fullHeight)
                        x = page.left + point.x
                        y = page.top + point.y
                        down = SystemClock.uptimeMillis()
                        dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                    }
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                    await(scenario) { nativeTestAction(pages, "Copy selected text") != null }
                    scenario.onActivity { activity ->
                        fun owner() {
                            assertTrue(pages.isAttachedToWindow && activity.window.decorView.hasWindowFocus())
                            assertTrue(pages.hasActiveSelection(756L))
                        }
                        owner()
                        val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                        val original = clipboard.primaryClip
                        fun assertRestored(preimage: ClipData? = original) {
                            assertTrue("Original clipboard content must be restored",
                                nativeTestSameRestorableClip(preimage, clipboard.primaryClip) &&
                                    (preimage != null || !clipboard.hasPrimaryClip()))
                        }
                        var restored = false
                        nativeTestCopyCrossElement(pages, authored, onRestored = { restored = true }, assertOwner = ::owner)
                        assertTrue(restored)
                        assertRestored()

                        restored = false
                        val mismatch = assertThrows(AssertionError::class.java) {
                            nativeTestCopyCrossElement(pages, "Wrong expected range", onRestored = { restored = true },
                                afterCopyAction = {
                                    assertEquals(authored, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                                }, assertOwner = ::owner)
                        }
                        assertTrue(mismatch.message.orEmpty().startsWith("Copy must produce the exact authored range"))
                        assertTrue("Wrong real Copy output must still restore", restored)
                        assertRestored()

                        restored = false
                        val injected = IllegalStateException("Injected after real Copy")
                        var sentinelMarker: String? = null
                        val caught = assertThrows(IllegalStateException::class.java) {
                            nativeTestCopyCrossElement(pages, authored, onRestored = { restored = true },
                                onSentinelWritten = {
                                    sentinelMarker = clipboard.primaryClip?.description?.extras
                                        ?.getString(NATIVE_READER_COPY_TEST_MARKER)
                                    assertFalse("The sentinel must be marked", sentinelMarker.isNullOrEmpty())
                                },
                                afterCopyAction = {
                                    val copy = requireNotNull(clipboard.primaryClip)
                                    assertEquals("Document text", copy.description.label?.toString())
                                    assertEquals(1, copy.itemCount)
                                    assertEquals(authored, copy.getItemAt(0).text?.toString())
                                    val copyMarker = copy.description.extras?.getString(NATIVE_READER_COPY_TEST_MARKER)
                                    assertFalse("Real Copy must have its own marker", copyMarker.isNullOrEmpty())
                                    assertNotEquals(sentinelMarker, copyMarker)
                                    throw injected
                                }, assertOwner = ::owner)
                        }
                        assertSame(injected, caught)
                        assertTrue("The write must be retired even before its first readback", restored)
                        assertRestored()

                        restored = false
                        val sentinelFailure = IllegalStateException("Injected after marking the sentinel")
                        assertSame(sentinelFailure, assertThrows(IllegalStateException::class.java) {
                            nativeTestCopyCrossElement(pages, authored, onRestored = { restored = true },
                                onSentinelWritten = { throw sentinelFailure }, assertOwner = ::owner)
                        })
                        assertTrue(restored)
                        assertRestored()

                        val foreignKey = "app.smallthingz.alldoc.test.foreignRegressionWrite"
                        val foreignMarker = UUID.randomUUID().toString()
                        val foreign = ClipData.newPlainText("Document text", authored).apply {
                            description.extras = PersistableBundle().apply {
                                putString(foreignKey, foreignMarker)
                            }
                        }
                        fun foreignStillCurrent() =
                            clipboard.primaryClip?.description?.extras?.getString(foreignKey) == foreignMarker
                        var admittedPreimage: ClipData? = null
                        try {
                            val changed = assertThrows(IllegalStateException::class.java) {
                                nativeTestCopyCrossElement(pages, authored,
                                    onRestored = { fail("The helper must leave the foreign write in place") },
                                    onSentinelWritten = { admittedPreimage = it },
                                    onExactCopy = { clipboard.setPrimaryClip(foreign) }, assertOwner = ::owner)
                            }
                            assertEquals("Clipboard ownership changed; current contents preserved", changed.message)
                            assertTrue("Matching label and text are insufficient for ownership", foreignStillCurrent())
                        } finally {
                            // Only this outer test owns the simulated foreign write.
                            owner()
                            if (foreignStillCurrent()) {
                                admittedPreimage?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                            }
                        }
                        assertRestored(admittedPreimage)
                    }
                } finally {
                    scenario.onActivity { if (created) pages.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun releasingInTheGapAfterTheSecondPageKeepsItsSelectedWord() {
        val bitmap = Bitmap.createBitmap(240, 60, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var clipboard: ClipboardManager
                var original: ClipData? = null
                var down = 0L
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        original = clipboard.primaryClip
                        val words = listOf("First", "Second", "Third")
                        val text = words.mapIndexed { index, word -> index to PageText(word,
                            listOf(TextBox(0, word.length, .1f, .1f, .9f, .9f))) }.toMap()
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == 753L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 360)) })
                        pages.bind(NativeReaderPagesState(753L, 3, 0, 0f, ViewportState(), 0L,
                            words.indices.associateWith { ReaderPageImage(bitmap) }, words.indices.associateWith { .25f },
                            emptyMap(), text, emptySet(), null, false, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets()))
                    }
                    await(scenario) { pages.pageGeometry(2) != null && pages.hasWindowFocus() }
                    scenario.onActivity {
                        val first = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        down = SystemClock.uptimeMillis()
                        dispatch(pages, down, down, MotionEvent.ACTION_DOWN, pages.width / 2f, first.top + first.height / 2f)
                    }
                    await(scenario) { pages.hasActiveSelection(753L) }
                    scenario.onActivity {
                        val second = requireNotNull(pages.layoutManager?.findViewByPosition(1))
                        val third = requireNotNull(pages.layoutManager?.findViewByPosition(2))
                        val x = pages.width / 2f
                        val gap = (second.bottom + third.top) / 2f
                        assertTrue(gap > second.bottom && gap < third.top && gap < pages.height)
                        assertNull(pages.findChildViewUnder(x, gap))
                        dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, second.top + second.height / 2f)
                        dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, gap)
                        dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, gap)
                        assertTrue(requireNotNull(nativeTestAction(pages, "Copy selected text"))())
                        assertEquals("First\nSecond", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    }
                } finally {
                    scenario.onActivity {
                        pages.dispose()
                        if (original != null) clipboard.setPrimaryClip(original!!) else if (android.os.Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun visibleTextRequestsStayPassiveUntilAnAdmittedLongPress() {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var state: NativeReaderPagesState
                var created = false
                var owner = 93L
                val passive = mutableListOf<Pair<Long, Int>>()
                val explicit = mutableListOf<Pair<Long, Int>>()
                var down = 0L
                var x = 0f
                var y = 0f
                fun settled() {
                    val frames = AtomicInteger()
                    val probe = object : Runnable {
                        override fun run() { if (frames.incrementAndGet() < 2) pages.postOnAnimation(this) }
                    }
                    scenario.onActivity { pages.postOnAnimation(probe) }
                    try {
                        await(scenario) { frames.get() >= 2 && !pages.isLayoutRequested &&
                            !pages.isComputingLayout && !pages.hasPendingAdapterUpdates() }
                    } finally { scenario.onActivity { pages.removeCallbacks(probe) } }
                }
                fun beginPress(afterDown: () -> Unit = {}) = scenario.onActivity {
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val page = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val point = geometry.itemAt(.5f, .25f * geometry.fullHeight)
                    x = page.left + point.x; y = page.top + point.y
                    assertTrue(x >= 0f && x < pages.width && y >= 0f && y < pages.height)
                    down = SystemClock.uptimeMillis()
                    dispatch(pages, down, down, MotionEvent.ACTION_DOWN, x, y)
                    afterDown()
                }
                fun finishPress() {
                    SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    scenario.onActivity { dispatch(pages, down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y) }
                }
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { it == owner }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { id, page -> explicit.add(id to page) }, selectPageText = null,
                            visibleRegions = { _, _ -> },
                            requestVisiblePageText = { id, page -> passive.add(id to page) }))
                        created = true
                        activity.setContentView(pages)
                        state = NativeReaderPagesState(owner, 1, 0, 0f, ViewportState(), 0L,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1f), emptyMap(), emptyMap(),
                            emptySet(), null, true, true, true, false, Color.WHITE, 0, 0,
                            ReaderSelectionToolbarInsets())
                        pages.bind(state)
                    }
                    await(scenario) { pages.isAttachedToWindow && pages.hasWindowFocus() &&
                        pages.pageGeometry(0) != null && pages.layoutManager?.findViewByPosition(0) != null && passive.isNotEmpty() }
                    settled()
                    scenario.onActivity {
                        assertTrue("Idle metadata demand must retain the visible owner and page", passive.all { it == (owner to 0) })
                        assertTrue("Ordinary page publication must not request explicit selection", explicit.isEmpty())
                    }
                    beginPress(); finishPress()
                    await(scenario) { explicit.isNotEmpty() }
                    scenario.onActivity {
                        assertEquals("A genuine uncached long press must retain explicit intent", listOf(owner to 0), explicit)
                        assertTrue("The fixture leaves passive metadata pending; it must not synthesize a cached result", state.text.isEmpty())
                        state = state.copy(active = false)
                        pages.bind(state)
                    }
                    settled()
                    var inactivePassive = 0
                    scenario.onActivity { inactivePassive = passive.size }
                    beginPress(); finishPress(); settled()
                    scenario.onActivity {
                        assertEquals("Inactive publication must not request page text", inactivePassive, passive.size)
                        assertEquals("Inactive input must not request selection", listOf(owner to 0), explicit)
                        state = state.copy(active = true)
                        pages.bind(state)
                    }
                    settled()
                    var displacedPassive = 0
                    beginPress {
                        displacedPassive = passive.size
                        owner++
                        state = state.copy(identity = owner)
                        pages.bind(state)
                    }
                    finishPress(); settled()
                    await(scenario) { passive.drop(displacedPassive).any { it == (owner to 0) } }
                    scenario.onActivity {
                        assertEquals("Replacing the document retires the pending old long press", listOf(93L to 0), explicit)
                        assertTrue("Replacement metadata demand must carry only the new owner",
                            passive.drop(displacedPassive).all { it == (owner to 0) })
                    }
                } finally { scenario.onActivity { if (created) pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    private fun assertHandleExplorationIfEnabled(page: View) {
        val manager = page.context.getSystemService(AccessibilityManager::class.java) ?: return
        if (!manager.isEnabled || !manager.isTouchExplorationEnabled) return
        val provider = requireNotNull(nativeTestSelectionHandleProvider(page))
        val origin = IntArray(2).also(page::getLocationOnScreen)
        for (id in 1..2) {
            val grip = requireNotNull(provider.createAccessibilityNodeInfo(id))
            val bounds = Rect().also(grip::getBoundsInScreen)
            val description = grip.contentDescription
            @Suppress("DEPRECATION") grip.recycle()
            fun hover(action: Int): Boolean {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, action,
                    bounds.exactCenterX() - origin[0], bounds.exactCenterY() - origin[1], 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                return try { page.dispatchGenericMotionEvent(event) } finally { event.recycle() }
            }
            assertTrue(hover(MotionEvent.ACTION_HOVER_ENTER))
            try {
                assertTrue(provider.performAction(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                val focused = requireNotNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
                try { assertEquals(description, focused.contentDescription) }
                finally { @Suppress("DEPRECATION") focused.recycle() }
            } finally {
                assertTrue(provider.performAction(id, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null))
                hover(MotionEvent.ACTION_HOVER_EXIT)
            }
            assertNull(provider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
        }
    }

    private fun handleBounds(view: NativeReaderPages, label: String): Rect? {
        val page = view.layoutManager?.findViewByPosition(0) ?: return null
        val provider = nativeTestSelectionHandleProvider(page) ?: return null
        for (id in 1..2) {
            val node = provider.createAccessibilityNodeInfo(id) ?: continue
            try {
                if (node.contentDescription?.toString() == label) return Rect().also(node::getBoundsInScreen)
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
        return null
    }

    private fun dispatch(view: NativeReaderPages, down: Long, time: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var value = false
            scenario.onActivity { value = ready() }
            if (value) return
            assertTrue("Timed out waiting for page selection", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }
}
