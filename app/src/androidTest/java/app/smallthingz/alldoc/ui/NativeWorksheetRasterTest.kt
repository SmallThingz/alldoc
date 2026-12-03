package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorksheetRasterTest {
    @Test fun leadingRunwayRequestsAndPaintsTheEntireWorksheetBody() {
        val sheet = SheetGeometry(SheetInfo(0, "Runway", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            val width = 240
            val tall = 480
            val leading = 224 // Greater than the allocator's entire 192 px padding allowance.
            val delta = 56
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity).apply { isFocusable = false }
                activity.setContentView(view, ViewGroup.LayoutParams(width, tall))
            }
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                assertTrue("The request must originate in an attached worksheet", view.isAttachedToWindow)
                data class Demand(val padded: SheetViewport, val visible: SheetViewport, val ink: Int)
                val demands = mutableListOf<Demand>()
                val rasters = mutableListOf<Bitmap>()
                val actions = NativeWorksheetView.Actions(
                    allowed = { true }, position = {}, request = { padded, visible, _, _ ->
                        val ink = if (demands.size % 2 == 0) Color.CYAN else Color.MAGENTA
                        val raster = Bitmap.createBitmap(visible.width, visible.height, Bitmap.Config.ARGB_8888).apply {
                            eraseColor(ink)
                        }
                        demands += Demand(padded, visible, ink)
                        rasters += raster
                        SheetFrame(raster, visible)
                    }, viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                    select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                    textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                fun size(viewHeight: Int, runway: Int) {
                    view.setLeadingRunway(runway)
                    view.layoutParams = view.layoutParams.apply { height = viewHeight }
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(viewHeight, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, viewHeight)
                }
                fun bind(pose: SheetPosition) {
                    view.bind(1L, sheet, pose, null, null, null, null, true, false, null, false, style, actions,
                        showFrozenPanes = false)
                    assertEquals(pose, view.currentPosition)
                }
                fun assertCoverage(label: String, runway: Int) {
                    assertEquals("$label reserves the upper strip only once", runway.toFloat(), view.headerSize.y, 0f)
                    assertEquals("$label measured body", (view.height - runway).toFloat(), view.bodySize.height, 0f)
                    val pose = view.currentPosition
                    val scale = worksheetScale(pose.zoom, view.resources.displayMetrics.density.toDouble())
                    val required = SheetViewport(pose.sheet, pose.x, pose.y, scale, width, view.height - runway).checked()
                    val demand = demands.last()
                    assertEquals("$label must advertise the entire drawable body", required, demand.visible)
                    assertTrue("$label padded raster must cover the entire drawable body",
                        worksheetRetainedRegionsCover(required, 1) { demand.padded })
                    val image = Bitmap.createBitmap(width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(image))
                        assertEquals("$label keeps sheet paper in the upper strip", Color.WHITE,
                            image.getPixel(width / 2, runway - 1))
                        assertEquals("$label paints the first body pixel", demand.ink, image.getPixel(width / 2, runway))
                        assertEquals("$label paints the last visible row from that request", demand.ink,
                            image.getPixel(width / 2, view.height - 1))
                    } finally { image.recycle() }
                }
                try {
                    size(tall, leading)
                    bind(SheetPosition(0))
                    assertEquals(1, demands.size)
                    assertCoverage("Origin", leading)

                    val density = view.resources.displayMetrics.density.toDouble()
                    bind(SheetPosition(0, x = 144.0 / density, y = 208.0 / density))
                    assertEquals(2, demands.size)
                    assertCoverage("Scrolled", leading)

                    size(tall, leading + delta)
                    assertEquals("Changing the body height must issue a new request", 3, demands.size)
                    assertNotEquals(demands[1].visible, demands[2].visible)
                    assertCoverage("Same view size with a larger inset", leading + delta)

                    size(tall + delta, leading + 2 * delta)
                    assertEquals("A compensated resize must reuse identical body demand", 3, demands.size)
                    assertCoverage("Compensated resize", leading + 2 * delta)

                    size(leading + 2 * delta + 28, leading + 2 * delta)
                    assertEquals("The shorter view must request its new drawable height", 4, demands.size)
                    assertCoverage("Short viewport", leading + 2 * delta)
                } finally {
                    view.release()
                    rasters.forEach { it.recycle() }
                }
            }
        }
    }

    @Test fun upperProjectionRequestsAuthoredPixelsWithoutMovingTheScrollingCamera() {
        val sheet = SheetGeometry(SheetInfo(0, "Authored rows", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false))
        fun rowInk(row: Int): Int = Color.rgb((row * 29 + 77) % 256, (row * 67 + 25) % 256, (row * 97 + 15) % 256)
        val paper = Color.WHITE
        val style = NativeWorksheetView.Style(paper, paper, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            val width = 300
            val height = 410
            val leading = 112
            val upper = 84
            val fixed = 252
            lateinit var view: NativeWorksheetView
            lateinit var camera: SheetPosition
            var scale = 0.0
            var selected: SheetCellRange? = null
            data class Demand(val visible: SheetViewport, val motionY: Double, val upper: NativeWorksheetView.UpperDemand?)
            val demands = ArrayList<Demand>()
            val bitmaps = ArrayList<Bitmap>()
            var extra = emptyList<SheetRaster>()
            fun raster(visible: SheetViewport): SheetRaster {
                val bitmap = Bitmap.createBitmap(visible.width, visible.height, Bitmap.Config.ARGB_8888)
                bitmaps += bitmap
                val line = IntArray(visible.width)
                for (y in 0 until visible.height) {
                    line.fill(rowInk(sheet.rowAt(visible.y + (y + .5) / visible.scale)))
                    bitmap.setPixels(line, 0, line.size, 0, y, line.size, 1)
                }
                return SheetRaster(bitmap, visible)
            }
            val actions = NativeWorksheetView.Actions(allowed = { true },
                position = { error("Chrome exposure must not publish a camera pose") },
                request = { _, _, _, _ -> error("Fixture must use separated demand") }, viewport = { _, _ -> },
                settled = {}, direction = {}, tap = {}, reveal = { false }, select = { range, _, _ -> selected = range },
                selection = { selected }, selectionAnchor = { selected }, selectionFocus = { selected },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                requestWithUpper = { _, visible, _, dy, _, upper ->
                    demands += Demand(visible, dy, upper)
                    val normal = raster(visible)
                    SheetFrame(normal.bitmap, normal.viewport)
                }, upperRegions = { extra })
            fun inkAt(y: Int): Int = rowInk(sheet.rowAt(camera.y + (y + .5 - leading) / scale))
            fun capture(label: String): Pair<Int, Int> {
                if (Build.VERSION.SDK_INT >= 29) {
                    val shot = copyOwnedSettledReaderWindow(scenario, view, label, { crop: Rect -> crop }) {
                        if (view.isLayoutRequested || view.currentPosition != camera) null else {
                            val at = IntArray(2).also(view::getLocationInWindow)
                            Rect(at[0] + width / 2, at[1] + upper, at[0] + width / 2 + 1, at[1] + fixed + 1)
                        }
                    }
                    return try { shot.bitmap.getPixel(0, 0) to shot.bitmap.getPixel(0, fixed - upper) }
                    finally { shot.bitmap.recycle() }
                }
                var result: Pair<Int, Int>? = null
                scenario.onActivity {
                    val shot = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(shot))
                        result = shot.getPixel(width / 2, upper) to shot.getPixel(width / 2, fixed)
                    } finally { shot.recycle() }
                }
                return requireNotNull(result)
            }
            fun frame(progress: Float, running: Boolean, occlusion: Int) = scenario.onActivity {
                view.applyUpperChromeFrame(progress, running, occlusion)
                assertEquals(camera, view.currentPosition)
                assertEquals((height - leading).toFloat(), view.bodySize.height, 0f)
            }
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity).apply {
                    isFocusable = false
                    acceptsUpperRunway = { true }
                }
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
            }
            try {
                scenario.onActivity {
                    val density = view.resources.displayMetrics.density.toDouble()
                    val zoom = (2.0 / density).toFloat()
                    scale = worksheetScale(zoom, density)
                    camera = SheetPosition(0, 0.0, 714.0 + (leading - upper) / scale, zoom)
                    view.setLeadingRunway(leading)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    view.bind(7L, sheet, camera, null, null, null, null, true, false, null, false,
                        style, actions, showFrozenPanes = false)
                    assertEquals(1, demands.size)
                }
                val fixedInk = inkAt(fixed)
                val upperInk = inkAt(upper)
                assertNotEquals(upperInk, fixedInk)
                assertEquals(paper to fixedInk, capture("Shown worksheet"))
                scenario.onActivity {
                    view.applyUpperChromeFrame(.5f, true, 96)
                    // The posted demand has not published. The first geometrically
                    // unobscured point has no authored raster in the old window yet.
                    fun action(label: String): Int {
                        val node = view.createAccessibilityNodeInfo()
                        return try { node.actionList.single { it.label == label }.id }
                        finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                    val retained = sheet.cellRange(sheet.rowAt(camera.y), 0)
                    assertTrue(view.performAccessibilityAction(action("Select first visible cell"), null))
                    assertEquals("Cold paint keeps accessibility entry in the retained body", retained, selected)
                    assertTrue(view.performAccessibilityAction(action("Clear cell selection"), null))
                    assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                    assertEquals("Cold paint keeps keyboard entry in the retained body", retained, selected)
                    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    assertTrue(view.performAccessibilityAction(action("Clear cell selection"), null))
                    extra = listOf(raster(requireNotNull(demands.single().upper).visible))
                    view.invalidate()
                }
                // The real viewport must request the source interval, not merely expose
                // paper or keep relying on the previous frame's optional overscan.
                assertEquals(upperInk to fixedInk, capture("Half-exposed worksheet"))
                scenario.onActivity {
                    val demand = demands.single()
                    val expanded = requireNotNull(demand.upper)
                    assertEquals(camera.y, demand.visible.y, .0001)
                    assertEquals(height - leading, demand.visible.height)
                    assertEquals(camera.y - leading / scale, expanded.visible.y, .0001)
                    assertEquals(height, expanded.visible.height)
                    assertEquals((height - leading) / scale, expanded.safeHeight, .0001)
                    assertEquals(0.0, demand.motionY, 0.0)
                    val down = MotionEvent.obtain(1L, 1L, MotionEvent.ACTION_DOWN, width / 2f, upper.toFloat(), 0)
                    try { assertFalse("Outgoing header still obstructs exposed paint", view.dispatchTouchEvent(down)) }
                    finally { down.recycle() }
                    assertNull(selected)
                }
                frame(1f, false, 0)
                assertEquals(upperInk to fixedInk, capture("Hidden worksheet"))
                frame(.125f, true, 96)
                assertEquals(paper to fixedInk, capture("Reversed worksheet"))
                frame(0f, false, 96)
                assertEquals(paper to fixedInk, capture("Revealed worksheet"))
                scenario.onActivity {
                    assertEquals(1, demands.size)
                    assertEquals(0.0, demands.single().motionY, 0.0)
                    assertEquals(camera, view.currentPosition)
                }
                frame(1f, false, 0)
                assertEquals(upperInk to fixedInk, capture("Authored hit-test frame"))
                scenario.onActivity {
                    val node = view.createAccessibilityNodeInfo()
                    try {
                        val action = node.actionList.single { it.label == "Select first visible cell" }
                        assertTrue(view.performAccessibilityAction(action.id, null))
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    val firstRow = sheet.rowAt(camera.y - leading / scale)
                    val first = sheet.cellRange(firstRow, 0)
                    assertEquals("Accessibility selects the first cell drawn by the upper projection", first, selected)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    val endX = (sheet.columnEdge(1) * scale).toFloat()
                    val endY = (leading + (sheet.rowEdge(firstRow + 1) - camera.y) * scale).toFloat()
                    assertTrue(endX < view.bodySize.width && endY >= 0f && endY < leading)
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int, y: Float) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, endX, y, 0)
                        try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, endY)
                    try {
                        send(MotionEvent.ACTION_MOVE, fixed.toFloat())
                        val target = sheet.rowAt(camera.y + (fixed - leading) / scale)
                        assertEquals("Dragging across the upper seam extends to the source row at the pointer",
                            first.bounds(sheet.cellRange(target, 0)), selected)
                    } finally { send(MotionEvent.ACTION_UP, fixed.toFloat()) }
                }
            } finally {
                scenario.onActivity { view.release() }
                bitmaps.forEach { it.recycle() }
            }
        }
    }

    @Test fun entryContinuesInsideTheSameTileBeyondTheBlockedUpperRunway() {
        val sheet = SheetGeometry(SheetInfo(0, "Clipped tile", 1000, 1000, 1000, 1000,
            120000.0, 8000.0, showHeadings = false), rowHeight = 8.0)
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            val width = 240
            val height = 430
            val leading = 160
            val covered = 152
            lateinit var view: NativeWorksheetView
            lateinit var root: FrameLayout
            lateinit var otherFocus: View
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity).apply { acceptsUpperRunway = { false } }
                otherFocus = View(activity).apply { isFocusableInTouchMode = true }
                root = FrameLayout(activity).apply {
                    addView(view, FrameLayout.LayoutParams(width, height))
                    addView(otherFocus, FrameLayout.LayoutParams(1, 1).apply { leftMargin = width })
                }
                activity.setContentView(root)
            }
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                var selected: SheetCellRange? = null
                val bitmaps = ArrayList<Bitmap>()
                val actions = NativeWorksheetView.Actions(allowed = { true }, position = {},
                    request = { _, _, _, _ -> null }, viewport = { _, _ -> }, settled = {}, direction = {},
                    tap = {}, reveal = { false }, select = { range, _, _ -> selected = range },
                    selection = { selected }, selectionAnchor = { selected }, selectionFocus = { selected },
                    textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                val density = view.resources.displayMetrics.density.toDouble()
                val pose = SheetPosition(0, 0.0, 1024.0, (1.0 / density).toFloat())
                val scale = worksheetScale(pose.zoom, density)
                // The reveal has a 40 px lift. Its sole raster starts at local y=120,
                // crosses the blocked probe at 152.5 and keeps painting below y=160.
                val tileTop = pose.y - 40.0 / scale
                fun bindTile(rows: Int) {
                    val tile = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
                    bitmaps += tile
                    view.bind(1L, sheet, pose, SheetFrame(tile, SheetViewport(0, 0.0, tileTop, scale, width, rows)),
                        null, null, null, true, false, null, false, style, actions, showFrozenPanes = false)
                }
                fun action(label: String): Int? {
                    val node = view.createAccessibilityNodeInfo()
                    return try { node.actionList.singleOrNull { it.label == label }?.id }
                    finally { @Suppress("DEPRECATION") node.recycle() }
                }
                fun enter(owner: View, keyCode: Int): Boolean {
                    assertTrue("The expected mounted child can take focus", owner.requestFocus())
                    assertSame(owner, root.findFocus())
                    assertSame(activity.window.decorView, root.rootView)
                    assertTrue(owner.isAttachedToWindow && owner.hasWindowFocus() && owner.isFocused)
                    val consumed = root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                    assertSame(owner, root.findFocus())
                    return consumed
                }
                fun pixel(y: Int): Int {
                    val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    return try {
                        view.draw(Canvas(sample).apply { translate(-10f, -y.toFloat()) })
                        sample.getPixel(0, 0)
                    } finally { sample.recycle() }
                }
                try {
                    view.setLeadingRunway(leading)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    bindTile(120)
                    view.applyUpperChromeFrame(.25f, true, covered)
                    assertEquals(Color.CYAN, pixel(covered))
                    assertEquals(Color.CYAN, pixel(leading))
                    val nextRow = sheet.rowAt(pose.y + .5 / scale)
                    assertNotEquals("The blocked probe must map to a different row", nextRow,
                        sheet.rowAt(pose.y + (covered + .5 - leading) / scale))
                    val firstBodyCell = sheet.cellRange(nextRow, 0)
                    val down = MotionEvent.obtain(1L, 1L, MotionEvent.ACTION_DOWN, 10f, covered + .5f, 0)
                    try { assertFalse("Paint in the blocked runway still rejects touch", view.dispatchTouchEvent(down)) }
                    finally { down.recycle() }
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Select first visible cell")), null))
                    assertEquals("A11y starts in the same tile after the runway", firstBodyCell, selected)
                    assertTrue(view.performAccessibilityAction(requireNotNull(action("Clear cell selection")), null))
                    for (keyCode in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                        assertFalse("Enter key=$keyCode goes to the competing focused child", enter(otherFocus, keyCode))
                        assertNull(selected)
                        assertTrue("Enter key=$keyCode selects from the focused worksheet", enter(view, keyCode))
                        assertEquals("Enter key=$keyCode starts in the same tile after the runway", firstBodyCell, selected)
                        assertTrue(view.performAccessibilityAction(requireNotNull(action("Clear cell selection")), null))
                    }

                    bindTile(36)
                    assertEquals("The shorter fixture tile still paints the clipped probe", Color.CYAN, pixel(covered))
                    assertEquals("The shorter tile has no pixels beyond the runway", Color.WHITE, pixel(leading))
                    assertNull("Fully blocked paint must not expose an accessibility selection", action("Select first visible cell"))
                    for (keyCode in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                        assertFalse("Enter key=$keyCode must not select a cell in fully blocked paint", enter(view, keyCode))
                        assertNull(selected)
                    }
                } finally {
                    view.release()
                    bitmaps.forEach { it.recycle() }
                }
            }
        }
    }

    @Test fun coldFrozenSeamKeepsItsBodyAndRefinementCannotMoveAnArmedBand() {
        val geometry = SheetGeometry(SheetInfo(0, "Cold frozen seam", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false, freezeRows = 5))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            val width = 280
            val height = 520
            val leading = 100
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity).apply { acceptsUpperRunway = { true }; isFocusable = false }
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
            }
            scenario.onActivity {
                val bitmaps = ArrayList<Bitmap>()
                var extra = emptyList<SheetRaster>()
                var upper: NativeWorksheetView.UpperDemand? = null
                var normal: SheetViewport? = null
                val actions = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
                    viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                    select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null },
                    selectionFocus = { null }, textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                    requestWithUpper = { _, visible, _, _, _, next -> normal = visible; upper = next; null },
                    upperRegions = { extra })
                fun raster(tile: WorksheetTile, ink: Int): SheetRaster {
                    val port = tile.viewport
                    val bitmap = Bitmap.createBitmap(port.width, port.height, Bitmap.Config.ARGB_8888).apply { eraseColor(ink) }
                    bitmaps += bitmap
                    return SheetRaster(bitmap, port)
                }
                fun bind(pose: SheetPosition, frame: SheetFrame?) = view.bind(1L, geometry, pose, frame, null, null, null,
                    true, false, null, false, style, actions, showFrozenPanes = true)
                fun pixel(y: Int): Int {
                    val image = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    return try { view.draw(Canvas(image).apply { translate(-60f, -y.toFloat()) }); image.getPixel(0, 0) }
                    finally { image.recycle() }
                }
                try {
                    val density = view.resources.displayMetrics.density.toDouble()
                    val pose = SheetPosition(0, 0.0, 884.001, (1.00001 / density).toFloat())
                    view.setLeadingRunway(leading)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    bind(pose, null)
                    val body = requireNotNull(normal)
                    val optional = requireNotNull(upper)
                    val ordinary = planFrozenWorksheetTiles(geometry, body, null).visible
                    val added = planFrozenWorksheetTiles(geometry, optional.visible, optional.safeHeight).visible - ordinary.toSet()
                    assertEquals(setOf(0L, 2L), ordinary.map { it.key.gridY }.toSet())
                    assertEquals(setOf(1L), added.map { it.key.gridY }.toSet())
                    val ordinaryRasters = ordinary.map { raster(it, if (it.key.gridY == 0L) Color.CYAN else Color.GREEN) }
                    val fallback = SheetFrame(ordinaryRasters.first().bitmap, body, ordinaryRasters)
                    bind(pose, fallback)
                    assertEquals(Color.CYAN, pixel(152))
                    view.applyUpperChromeFrame(.01f, true, 0)
                    view.applyUpperChromeFrame(1f, false, 0)
                    assertEquals("The cold optional row must not turn a covered frozen band into paper", Color.CYAN, pixel(152))
                    extra = added.map { raster(it, Color.MAGENTA) }
                    assertEquals("A publication with chrome already hidden cannot move the pinned band", Color.CYAN, pixel(152))
                    view.applyUpperChromeFrame(0f, false, 0)
                    view.applyUpperChromeFrame(.01f, true, 0)
                    view.applyUpperChromeFrame(1f, false, 0)
                    assertEquals("The next fade exposes its now-ready authored row", Color.MAGENTA, pixel(152))
                    assertEquals(Color.CYAN, pixel(24))
                    extra = emptyList()
                    bind(pose.copy(zoom = pose.zoom * 1.05f), fallback)
                    view.applyUpperChromeFrame(1f, false, 0)
                    assertEquals("A real zoom refinement cannot reset the hidden frozen origin", Color.CYAN, pixel(24))
                } finally { view.release(); bitmaps.forEach { it.recycle() } }
            }
        }
    }

    @Test fun adjacentFractionalTilesArmTheFrozenLiftAndARealCanvasGapDoesNot() {
        val geometry = SheetGeometry(SheetInfo(0, "Fractional edge", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false, freezeRows = 5))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            val width = 640
            val height = 520
            val runway = 100
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
            }
            scenario.onActivity {
                val bitmaps = ArrayList<Bitmap>()
                val rasterScale = 1.5
                val density = view.resources.displayMetrics.density.toDouble()
                val pose = SheetPosition(0, 1600.0, 884.0, (rasterScale / density).toFloat())
                val upper = SheetViewport(0, pose.x, pose.y - runway / rasterScale, rasterScale, width, height + 1)
                val tiles = planFrozenWorksheetTiles(geometry, upper, (height - runway) / rasterScale).visible
                val left = tiles.single { it.key.gridX == 4L && it.key.gridY == 0L }.viewport
                val right = tiles.single { it.key.gridX == 5L && it.key.gridY == 0L }.viewport
                assertTrue("The raw double-space oracle sees a gap at this exact grid edge",
                    left.x + left.width / rasterScale < right.x)
                val actions = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
                    viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                    select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                    textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                fun bind(gap: Boolean) {
                    val regions = tiles.map { tile ->
                        val port = tile.viewport
                        val rightColumn = tile.key.gridX == 5L
                        val bitmap = Bitmap.createBitmap(port.width, port.height, Bitmap.Config.ARGB_8888).apply {
                            eraseColor(if (rightColumn) Color.MAGENTA else Color.CYAN)
                        }
                        bitmaps += bitmap
                        SheetRaster(bitmap, if (gap && rightColumn) port.copy(x = port.x + 1.0 / rasterScale) else port)
                    }
                    view.bind(1L, geometry, pose, SheetFrame(regions[0].bitmap, upper, regions), null, null, null,
                        true, false, null, false, style, actions, showFrozenPanes = true)
                }
                fun pixel(x: Int, y: Int): Int {
                    val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    return try {
                        view.draw(Canvas(sample).apply { translate(-x.toFloat(), -y.toFloat()) })
                        sample.getPixel(0, 0)
                    } finally { sample.recycle() }
                }
                try {
                    view.setLeadingRunway(runway)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    bind(gap = false)
                    assertTrue(view.fullUpperProjectionCovered())
                    view.applyUpperChromeFrame(.01f, true, 0)
                    view.applyUpperChromeFrame(1f, false, 0)
                    assertEquals(Color.CYAN, pixel(159, 24))
                    assertEquals(Color.MAGENTA, pixel(160, 24))
                    view.applyUpperChromeFrame(0f, false, 0)
                    bind(gap = true)
                    assertEquals("The control introduces a real one-pixel hole", Color.WHITE, pixel(160, 124))
                    assertFalse(view.fullUpperProjectionCovered())
                    view.applyUpperChromeFrame(.01f, true, 0)
                    view.applyUpperChromeFrame(1f, false, 0)
                    assertEquals("An incomplete frozen projection stays unarmed", Color.WHITE, pixel(159, 24))
                    assertEquals("The ordinary frozen band remains in place", Color.CYAN, pixel(159, 124))
                } finally { view.release(); bitmaps.forEach { it.recycle() } }
            }
        }
    }

    @Test fun onePixelOfUpperLiftKeepsTheOrdinaryFrozenColumnPinchAnchor() {
        val sheet = SheetGeometry(SheetInfo(0, "Pinch anchor", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false, freezeColumns = 1))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view, ViewGroup.LayoutParams(280, 520))
            }
            scenario.onActivity {
                val density = view.resources.displayMetrics.density.toDouble()
                val initial = SheetPosition(0, 300.0, 1024.0, (1.0 / density).toFloat())
                val oldScale = worksheetScale(initial.zoom, density)
                val callbacks = NativeWorksheetView.Actions(allowed = { true }, position = {}, request = { _, _, _, _ -> null },
                    viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                    select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                    textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
                val properties = Array(2) { index -> MotionEvent.PointerProperties().apply {
                    id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                fun pinch(exposure: Float): SheetPosition {
                    view.bind(1L, sheet, initial, null, null, null, null, true, false, null, false, style, callbacks)
                    view.applyUpperChromeFrame(exposure, exposure > 0f, 0)
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int, count: Int, left: Float, right: Float) {
                        val points = Array(2) { index -> MotionEvent.PointerCoords().apply {
                            x = if (index == 0) left else right
                            y = 250f; pressure = 1f; size = 1f
                        } }
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties,
                            points, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                    send(MotionEvent.ACTION_DOWN, 1, 20f, 100f)
                    send(MotionEvent.ACTION_POINTER_DOWN or second, 2, 20f, 100f)
                    send(MotionEvent.ACTION_MOVE, 2, 0f, 120f)
                    val moved = view.currentPosition
                    send(MotionEvent.ACTION_POINTER_UP or second, 2, 0f, 120f)
                    send(MotionEvent.ACTION_UP, 1, 0f, 120f)
                    return moved
                }
                try {
                    view.setLeadingRunway(100)
                    view.measure(View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(520, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, 280, 520)
                    val ordinary = pinch(0f)
                    val lifted = pinch(.01f)
                    val scale = worksheetScale(ordinary.zoom, density)
                    assertEquals(1.5, scale / oldScale, .001)
                    assertEquals(300.0 + 60.0 / oldScale - 60.0 / scale, ordinary.x, .001)
                    assertEquals("Vertical exposure must not change the frozen-column camera anchor", ordinary.x, lifted.x, .001)
                    assertEquals(ordinary.zoom, lifted.zoom, 0f)
                } finally { view.release() }
            }
        }
    }

    @Test fun nearCapUpperDemandRetainsOrdinaryRasterScaleThroughReversal() {
        val sheet = SheetGeometry(SheetInfo(0, "Raster cap", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        launchReaderTestActivity().use { scenario ->
            data class Demand(val ordinary: SheetViewport, val visible: SheetViewport, val motion: Double,
                val upper: NativeWorksheetView.UpperDemand?)
            val demands = ArrayList<Demand>()
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            lateinit var view: NativeWorksheetView
            val width = 3840
            val height = 2160
            val leading = 160
            val actions = NativeWorksheetView.Actions(allowed = { true }, position = { error("Chrome moved the camera") },
                request = { _, _, _, _ -> error("Fixture must use separated demand") },
                viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { false },
                select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
                textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> },
                requestWithUpper = { ordinary, visible, _, dy, _, upper -> demands += Demand(ordinary, visible, dy, upper); null })
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
            }
            try {
                scenario.onActivity {
                    val density = view.resources.displayMetrics.density.toDouble()
                    // Use the closest supported display scale to 1. The exact 1x cap
                    // case also has a pure regression independent of device density.
                    val zoom = (1.0 / density).toFloat()
                    val scale = worksheetScale(zoom, density)
                    val pose = SheetPosition(0, 0.0, 1024.0, zoom)
                    view.setLeadingRunway(leading)
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                    val port = SheetViewport(0, 0.0, 1024.0, scale, 32, 32)
                    view.bind(1L, sheet, pose, SheetFrame(bitmap, port), null, null, null,
                        true, false, null, false, style, actions)
                    assertEquals(1, demands.size)
                    view.applyUpperChromeFrame(.5f, true, 0)
                }
                scenario.onActivity {
                    val ordinary = demands.single()
                    val upper = requireNotNull(ordinary.upper).visible
                    assertEquals(ordinary.ordinary.scale, upper.scale, 0.0)
                    assertEquals(ordinary.visible.scale, upper.scale, 0.0)
                    assertTrue(upper.y < ordinary.visible.y)
                    assertTrue(upper.height > ordinary.visible.height)
                    assertTrue(upper.width.toLong() * upper.height <= SheetViewport.MAX_PIXELS)
                    assertEquals(0.0, ordinary.motion, 0.0)
                    view.applyUpperChromeFrame(.25f, true, 0)
                }
                scenario.onActivity {
                    assertEquals("A partial reversal keeps the same admitted raster interval", 1, demands.size)
                    view.applyUpperChromeFrame(0f, false, 0)
                }
                scenario.onActivity {
                    assertEquals(1, demands.size)
                }
            } finally { scenario.onActivity { view.release() }; bitmap.recycle() }
        }
    }

    @Test fun frozenCornerUsesOriginalPixelsAndToggleRestoresScrolledPixels() {
        val info = SheetInfo(0, "Frozen", 1000, 1000, 1000, 1000, 100000.0, 100000.0,
            showHeadings = false, freezeRows = 1, freezeColumns = 1)
        val bitmap = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
            Canvas(this).drawRect(0f, 0f, 120f, 28f, android.graphics.Paint().apply { color = Color.MAGENTA })
        }
        val raster = SheetViewport(0, 0.0, 0.0, 1.0, 1000, 1000)
        val frame = SheetFrame(bitmap, raster)
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = {}, request = { _, _, _, _ -> null }, viewport = { _, _ -> },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> },
            selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
        try {
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val view = NativeWorksheetView(activity)
                    activity.setContentView(view, ViewGroup.LayoutParams(100, 100))
                    view.measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, 100, 100)
                    fun render(frozen: Boolean): Pair<Int, Int> {
                        view.bind(2L, SheetGeometry(info), SheetPosition(0, 500.0, 500.0), frame,
                            null, null, null, true, false, null, false, style, actions, frozen)
                        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                        return try {
                            view.draw(Canvas(image))
                            image.getPixel(5, 5) to image.getPixel(90, 90)
                        } finally { image.recycle() }
                    }
                    assertEquals(Color.MAGENTA to Color.CYAN, render(true))
                    assertEquals(Color.CYAN to Color.CYAN, render(false))
                    view.release()
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun cachedRegionsArePaintedAndCannotLeakAcrossSheetOwnership() {
        val sheets = (0..1).map { SheetInfo(it, "Sheet $it", 1000, 1000, 1000, 1000,
            100000.0, 100000.0, showHeadings = false) }
        val oldBitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val newBitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val oldViewport = SheetViewport(0, 0.0, 0.0, 1.0, 600, 600)
        val newViewport = SheetViewport(0, 600.0, 0.0, 1.0, 600, 600)
        val frame = SheetFrame(newBitmap, newViewport,
            listOf(SheetRaster(oldBitmap, oldViewport), SheetRaster(newBitmap, newViewport)))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = {}, request = { _, _, _, _ -> null }, viewport = { _, _ -> },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> },
            selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
        try {
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val view = NativeWorksheetView(activity)
                    activity.setContentView(view, ViewGroup.LayoutParams(100, 100))
                    view.measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, 100, 100)
                    fun render(sheet: Int): Int {
                        view.bind(1L, SheetGeometry(sheets[sheet]), SheetPosition(sheet), frame,
                            null, null, null, true, false, null, false, style, actions)
                        val image = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                        return try { view.draw(Canvas(image)); image.getPixel(50, 50) } finally { image.recycle() }
                    }
                    assertEquals("A cached older region remains visible", Color.MAGENTA, render(0))
                    assertEquals("A frame from another sheet is never drawn", Color.WHITE, render(1))
                    assertFalse(oldBitmap.isRecycled)
                    assertFalse(newBitmap.isRecycled)
                    view.release()
                }
            }
        } finally {
            oldBitmap.recycle()
            newBitmap.recycle()
        }
    }

    @Test fun frozenHeadersDrawOnceInOrderAndFollowPanZoomAndPaneToggles() {
        val info = SheetInfo(0, "Headers", 1000, 1000, 1000, 1000, 120000.0, 28000.0,
            freezeRows = 1, freezeColumns = 1)
        val both = SheetGeometry(info)
        val columnsOnly = SheetGeometry(info.copy(freezeRows = 0))
        val rowsOnly = SheetGeometry(info.copy(freezeColumns = 0))
        val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        val actions = NativeWorksheetView.Actions(
            allowed = { true }, position = {}, request = { _, _, _, _ -> null }, viewport = { _, _ -> },
            settled = {}, direction = {}, tap = {}, reveal = { true }, select = { _, _, _ -> },
            selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val view = NativeWorksheetView(activity)
                val density = activity.resources.displayMetrics.density
                val width = (480 * density).toInt()
                val height = (320 * density).toInt()
                activity.setContentView(view, ViewGroup.LayoutParams(width, height))
                view.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
                val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                data class HeaderDraw(val text: String, val x: Float, val y: Float)
                val drawn = ArrayList<HeaderDraw>()
                val canvas = object : Canvas(image) {
                    override fun drawText(text: String, x: Float, y: Float, paint: android.graphics.Paint) {
                        drawn.add(HeaderDraw(text, x, y))
                        super.drawText(text, x, y, paint)
                    }
                }
                fun render(sheet: SheetGeometry, pose: SheetPosition, frozen: Boolean = true): List<HeaderDraw> {
                    view.bind(3L, sheet, pose, null, null, null, null, true, false, null, false, style, actions, frozen)
                    drawn.clear()
                    view.draw(canvas)
                    if (sheet.sheet.showHeadings) assertFalse("The real draw must paint headers", drawn.isEmpty())
                    assertEquals("Each projected header is drawn once", drawn.size, drawn.distinct().size)
                    return drawn.toList()
                }
                try {
                    // Keep scrolling labels separate from the frozen A/1 labels, even before canvas clipping.
                    val pose = SheetPosition(0, 1200.0, 560.0, zoom = 1.375f)
                    val initial = render(both, pose)
                    val columns = initial.filter { it.text.first().isLetter() }
                    val rows = initial.filter { it.text.first().isDigit() }
                    assertEquals("Scrollable columns precede the frozen column", "A", columns.last().text)
                    assertEquals("Scrollable rows precede the frozen row", "1", rows.last().text)
                    assertEquals(columns, render(columnsOnly, pose).filter { it.text.first().isLetter() })
                    assertEquals(rows, render(rowsOnly, pose).filter { it.text.first().isDigit() })
                    val unfrozen = render(both, pose, false)
                    assertFalse(unfrozen.any { it.text == "A" || it.text == "1" })
                    assertEquals("Restoring panes preserves header order and placement", initial, render(both, pose))
                    val panned = render(both, pose.copy(x = 1440.0, y = 644.0))
                    assertNotEquals("Scrolling headers must follow the new pose", initial, panned)
                    for (label in listOf("A", "1"))
                        assertEquals(initial.single { it.text == label }, panned.single { it.text == label })
                    assertSame("The frozen row reuses its label through pan", rows.last().text,
                        panned.single { it.text == "1" }.text)
                    assertNotEquals(initial, render(both, pose.copy(zoom = 1.625f)))
                    assertEquals("Returning from zoom must not retain stale panes", initial, render(both, pose))
                    assertEquals("No headings, frame or selection leave no header draw work", emptyList<HeaderDraw>(),
                        render(SheetGeometry(info.copy(showHeadings = false)), pose))
                    assertEquals(Color.WHITE, image.getPixel(width / 2, height / 2))
                    assertEquals("Restoring headings recovers the current panes", initial, render(both, pose))
                    // Row 257 occupies the same cache slot as row 1.
                    val distant = render(both, pose.copy(y = 256 * both.rowHeight), frozen = false)
                    assertEquals("257", distant.first { it.text.first().isDigit() }.text)
                    assertEquals("Returning after a cache slot collision restores the row labels",
                        initial, render(both, pose))
                } finally { view.release(); image.recycle() }
            }
        }
    }
}
