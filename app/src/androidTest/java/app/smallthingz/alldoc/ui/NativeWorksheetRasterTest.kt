package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetRaster
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
