package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.state.SheetPosition
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeForegroundGrain
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture

@RunWith(AndroidJUnit4::class)
class NativeWorksheetChromeUiTest {
    @Test fun canvasMotionPreservesChromeVisibilityAndTapTogglesIt() {
        val info = SheetInfo(0, "Canvas", 1000, 1000, 1000, 1000, 100000.0, 100000.0, showHeadings = false)
        val motions = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            lateinit var controls: NativeReaderControls
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                controls = NativeReaderControls(view) { }
                activity.setContentView(view, ViewGroup.LayoutParams(-1, -1))
                view.bind(1L, SheetGeometry(info), SheetPosition(0), null, null, null, null,
                    true, false, null, false, style(), actions(
                    tap = { controls.toggle() }, motion = { motions.incrementAndGet() }))
            }
            waitShown(scenario, view)
            drag(scenario, view, 80f, 90f, 160f, 90f) {
                assertTrue("Clamped horizontal intent reaches chrome", motions.get() > 0)
                assertTrue("Motion keeps visible controls visible", controls.shown)
                assertEquals(0.0, view.currentPosition.x, 0.0)
            }
            val beforeTap = motions.get()
            tap(scenario, view, 100f, 90f)
            await { var shown = true; scenario.onActivity { shown = controls.shown }; !shown }
            assertEquals("A tap does not count as motion", beforeTap, motions.get())
            drag(scenario, view, 160f, 90f, 80f, 90f) { assertFalse("Horizontal pan keeps hidden chrome hidden", controls.shown) }
            scenario.onActivity { controls.setPinned(true); controls.reveal() }
            drag(scenario, view, 160f, 90f, 80f, 90f) { assertTrue("Pinned controls remain available", controls.shown) }
            scenario.onActivity { view.release(); controls.dispose() }
        }
    }

    @Test fun zoomedOutHeadersKeepReadableRowsAfterVariableAndHiddenBands() {
        val edges = DoubleArray(501)
        for (row in 0 until 500) edges[row + 1] = edges[row] + when (row) {
            9 -> 75.0
            in 19..39 -> 0.0
            else -> 15.0
        }
        val info = SheetInfo(0, "Compact rows", 500, 8, 500, 8, 960.0, edges.last())
        val geometry = SheetGeometry(info, rowEdges = edges)
        launchReaderTestActivity().use { scenario ->
            lateinit var view: NativeWorksheetView
            scenario.onActivity { activity ->
                view = NativeWorksheetView(activity)
                activity.setContentView(view, ViewGroup.LayoutParams(-1, -1))
            }
            waitShown(scenario, view)
            for (zoom in listOf(.4f, .65f)) scenario.onActivity {
                val density = view.resources.displayMetrics.density
                view.bind(2L, geometry, SheetPosition(0, y = edges[40], zoom = zoom), null,
                    null, null, null, true, false, null, false,
                    NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.RED, Color.GRAY, Color.BLUE,
                        12f * view.resources.displayMetrics.scaledDensity, 500), actions())
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(bitmap))
                    val header = view.headerSize
                    val start = (header.y + 24 * density).toInt().coerceAtLeast(0)
                    val end = (view.height - 8 * density).toInt().coerceAtMost(bitmap.height)
                    assertTrue("Fixture exposes regular rows after the hidden run", end - start > 60 * density)
                    var bands = 0
                    var previous = false
                    for (y in start until end) {
                        var ink = false
                        for (x in (4 * density).toInt() until (header.x - 4 * density).toInt()) {
                            val pixel = bitmap.getPixel(x, y)
                            if (Color.red(pixel) > 180 && Color.green(pixel) < 100 && Color.blue(pixel) < 100) {
                                ink = true; break
                            }
                        }
                        if (ink && !previous) bands++
                        previous = ink
                    }
                    val required = ((end - start) / (32 * density)).toInt().coerceIn(2, 4)
                    assertTrue("Visible labels must remain readable at zoom $zoom: $bands < $required", bands >= required)
                } finally { bitmap.recycle() }
            }
            scenario.onActivity { view.release() }
        }
    }

    @Test fun headerGrainCoversLabelsAndDividersOnceOnBothAxes() {
        NoiseTexture.prepare()
        await { NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null }
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val view = NativeWorksheetView(activity).apply { isFocusable = false }
                val density = view.resources.displayMetrics.density
                val w = (256 * density).roundToInt()
                val h = (192 * density).roundToInt()
                val geometry = SheetGeometry(SheetInfo(0, "Headers", 4, 3, 4, 3, 156.0, 96.0),
                    rowHeight = 24.0, columnWidth = 52.0)
                activity.setContentView(view, ViewGroup.LayoutParams(w, h))
                view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, w, h)
                val ink = Color.rgb(32, 33, 36)
                val header = ColorUtils.blendARGB(Color.WHITE, ink, .08f)
                val style = NativeWorksheetView.Style(Color.WHITE, header, ink,
                    ColorUtils.blendARGB(Color.WHITE, ink, .3f), Color.BLUE, 16f * density, 500)
                val palette = nativeSystemControlPalette(activity)
                val grained = palette.copy(surfacePreset = NativeGrainPreset(0f, .5f))
                val reference = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val rendered = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                fun pixels(bitmap: Bitmap) = IntArray(w * h).also {
                    bitmap.getPixels(it, 0, w, 0, 0, w, h)
                }
                try {
                    view.bind(1L, geometry, SheetPosition(0), null, null, null, null,
                        true, false, null, false, style, actions())
                    view.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(0f, 0f)))
                    view.draw(Canvas(reference))
                    val flat = pixels(reference)
                    // Independent reference: one pass over the entire finished flat frame.
                    NativeForegroundGrain().apply { bind(grained) }.draw(Canvas(reference), view,
                        RectF(0f, 0f, w.toFloat(), h.toFloat()), 0f, header)
                    val once = pixels(reference)
                    view.applyControlPalette(grained)
                    view.draw(Canvas(rendered))
                    val actual = pixels(rendered)
                    val origin = view.headerSize
                    val columnRule = origin.x + geometry.columnEdge(1) * density
                    val rowRule = origin.y + geometry.rowEdge(1) * density
                    var columnInk = false
                    var rowInk = false
                    var columnDivider = false
                    var rowDivider = false
                    for (y in 1 until h - 1) for (x in 1 until w - 1) {
                        val i = y * w + x
                        // Exclude the fractional boundary texels of the strip rectangles.
                        if ((y < origin.y && y + 1 > origin.y) || (x < origin.x && x + 1 > origin.x)) continue
                        val inHeader = x < origin.x || y < origin.y
                        val expected = if (inHeader) once[i] else flat[i]
                        if (actual[i] != expected) fail("Header coverage or paint order differs at ($x,$y)")
                        if (!inHeader || actual[i] == flat[i]) continue
                        if (flat[i] == ink && x > origin.x) columnInk = true
                        if (flat[i] == ink && y > origin.y) rowInk = true
                        if (flat[i] != header && y < origin.y && abs(x + .5 - columnRule) <= 1) columnDivider = true
                        if (flat[i] != header && x < origin.x && abs(y + .5 - rowRule) <= 1) rowDivider = true
                    }
                    assertTrue("Grain must reach solid glyphs on both axes", columnInk && rowInk)
                    assertTrue("Grain must reach interior divider pixels on both axes", columnDivider && rowDivider)
                } finally {
                    reference.recycle()
                    rendered.recycle()
                    view.release()
                }
            }
        }
    }

    private fun style() = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
    private fun actions(tap: () -> Unit = {}, motion: () -> Unit = {}) = NativeWorksheetView.Actions(
        allowed = { true }, position = {}, request = { _, _, _, _ -> null }, viewport = { _, _ -> },
        settled = {}, direction = {}, tap = tap, reveal = { false }, select = { _, _, _ -> }, selection = { null },
        selectionAnchor = { null }, selectionFocus = { null }, textOpen = { false }, copy = { false }, focus = {},
        layout = { _, _ -> }, canvasMotion = motion)
    private fun waitShown(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>, view: View) =
        await { var shown = false; scenario.onActivity { shown = view.isShown && view.width > 0 && view.height > 0 }; shown }
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!ready()) { assertTrue("Timed out waiting for worksheet", SystemClock.uptimeMillis() < deadline); SystemClock.sleep(20) }
    }
    private fun drag(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        view: View, fromX: Float, fromY: Float, toX: Float, toY: Float, onMove: () -> Unit) {
        val down = SystemClock.uptimeMillis()
        scenario.onActivity {
            dispatch(view, down, down, MotionEvent.ACTION_DOWN, fromX, fromY)
            dispatch(view, down, down + 150, MotionEvent.ACTION_MOVE, toX, toY)
            onMove()
            dispatch(view, down, down + 180, MotionEvent.ACTION_UP, toX, toY)
        }
        SystemClock.sleep(200)
    }
    private fun tap(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        view: View, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        scenario.onActivity {
            dispatch(view, down, down, MotionEvent.ACTION_DOWN, x, y)
            dispatch(view, down, down + 50, MotionEvent.ACTION_UP, x, y)
        }
    }
    private fun dispatch(view: View, down: Long, time: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, time, action, x, y, 0)
        try { assertTrue("Worksheet should own the pointer sequence", view.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
}
