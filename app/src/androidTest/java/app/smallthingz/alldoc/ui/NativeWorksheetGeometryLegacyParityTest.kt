package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Native request/paint parity for the retired single-raster overscan helper.
 * Renderer cache reuse is exercised by ReaderWorksheetModelTest against the live tiled scheduler. */
@RunWith(AndroidJUnit4::class)
class NativeWorksheetGeometryLegacyParityTest {
    @Test fun publishedCoverageRemainsPaintedAndIdenticalDemandDoesNotRepeat() = fixture { fixture ->
        fixture.bind(SheetPosition(0, 200.0, 200.0))
        val demand = fixture.last()
        val pixels = fixture.publish(demand.padded)
        val before = fixture.requests.size
        repeat(12) { fixture.bind(fixture.position) }
        assertEquals("A published frame must not cause a request loop", before, fixture.requests.size)
        assertFalse(pixels.isRecycled)
        fixture.assertPainted(Color.MAGENTA)

        // A visible request may change while all its pixels remain in the resident raster.
        // The actual ReaderModel reuses those tiles instead of rerasterizing the same overlap.
        val step = movementInside(demand.padded, demand.visible)
        fixture.bind(SheetPosition(0, 200.0 - step, 200.0 - step))
        assertCoverage(demand.padded, fixture.last().visible)
        fixture.assertPainted(Color.MAGENTA)
        assertFalse("The View does not own or recycle published pixels", pixels.isRecycled)
    }

    @Test fun everyPanDirectionReportsDemandBeforeRetainedPixelsRunOut() = fixture { fixture ->
        val initial = SheetPosition(0, 200.0, 200.0)
        fixture.bind(initial)
        val original = fixture.last()
        val retained = original.padded
        val step = movementInside(retained, original.visible)
        fixture.publish(retained)
        for (next in listOf(initial.copy(x = initial.x - step), initial.copy(x = initial.x + step),
            initial.copy(y = initial.y - step), initial.copy(y = initial.y + step))) {
            fixture.bind(initial)
            val before = fixture.requests.size
            fixture.bind(next)
            assertEquals("Visible movement must reach render admission in every direction", before + 1, fixture.requests.size)
            val demand = fixture.last()
            assertCoverage(retained, demand.visible)
            assertCoverage(demand.padded, demand.visible)
            assertEquals(next.x - initial.x, demand.dx, 0.000001)
            assertEquals(next.y - initial.y, demand.dy, 0.000001)
            fixture.assertPainted(Color.MAGENTA)
        }
    }

    @Test fun originAndFullPixelBudgetDoNotContinuouslyRequestUnneededPadding() = fixture { fixture ->
        for ((width, height) in listOf(400 to 300, 4000 to 2400)) {
            fixture.resize(width, height)
            fixture.bind(SheetPosition(0))
            val demand = fixture.last()
            assertEquals(0.0, demand.visible.x, 0.0)
            assertEquals(0.0, demand.visible.y, 0.0)
            assertBounded(demand.padded)
            assertCoverage(demand.padded, demand.visible)
            val before = fixture.requests.size
            repeat(20) { fixture.bind(SheetPosition(0)) }
            assertEquals("An unchanged origin/size must not produce repeated render demand", before, fixture.requests.size)
        }
    }

    @Test fun uncoveredPixelsSheetChangesAndZoomProduceFreshBoundedDemand() = fixture { fixture ->
        fixture.bind(SheetPosition(0, 200.0, 200.0))
        val retained = fixture.last().padded
        fixture.publish(retained)
        for (next in listOf(SheetPosition(0, 4000.0, 4000.0), SheetPosition(1, 200.0, 200.0),
            SheetPosition(1, 200.0, 200.0, zoom = 2f))) {
            val before = fixture.requests.size
            val previousPosition = fixture.position
            val previousDemand = fixture.last()
            fixture.bind(next)
            assertEquals(before + 1, fixture.requests.size)
            val demand = fixture.last()
            assertEquals(next.sheet, demand.padded.sheet)
            assertEquals(next.sheet, demand.visible.sheet)
            assertNotEquals(retained, demand.padded)
            assertBounded(demand.padded)
            assertBounded(demand.visible)
            assertCoverage(demand.padded, demand.visible)
            if (next.sheet == previousPosition.sheet && next.zoom > previousPosition.zoom) {
                assertTrue("Ordinary zoom must request a higher raster scale", demand.padded.scale > previousDemand.padded.scale)
            }
            if (next.sheet != retained.sheet) fixture.assertPainted(Color.WHITE)
        }
        fixture.resize(4000, 2400)
        fixture.bind(SheetPosition(1, zoom = 32f))
        val huge = fixture.last()
        assertBounded(huge.padded)
        assertBounded(huge.visible)
        assertCoverage(huge.padded, huge.visible)
        assertTrue("Raster scale must not exceed the requested display scale",
            huge.padded.scale <= worksheetScale(32f, fixture.view.resources.displayMetrics.density.toDouble()))
    }

    @Test fun identicalPlanningInputsDoNotHideFractionalPanOrReplacementPixels() = fixture { fixture ->
        fixture.bind(SheetPosition(0))
        val first = fixture.last()
        val before = fixture.requests.size
        repeat(12) { fixture.bind(fixture.position.copy()) }
        assertEquals(before, fixture.requests.size)

        // Stay inside the same padded neighborhood while changing the exact visible origin.
        val step = .25 / first.visible.scale
        fixture.bind(fixture.position.copy(x = step, y = step))
        assertEquals(before + 1, fixture.requests.size)
        val panned = fixture.last()
        assertEquals(first.padded, panned.padded)
        assertEquals(step, panned.visible.x, 0.0)
        assertEquals(step, panned.visible.y, 0.0)
        assertEquals(step, panned.dx, 0.0); assertEquals(step, panned.dy, 0.0)
        assertCoverage(panned.padded, panned.visible)

        // The planning shortcut must not skip binding new pixels or a null publication.
        val publications = fixture.requests.size
        fixture.publish(panned.padded)
        fixture.assertPainted(Color.MAGENTA)
        fixture.publish(panned.padded, Color.CYAN)
        fixture.assertPainted(Color.CYAN)
        fixture.clearPublication()
        fixture.assertPainted(Color.WHITE)
        assertEquals(publications, fixture.requests.size)
    }

    @Test fun repeatedPoseStillReplansForEachBodyAxisZoomAndReplacementOwner() = fixture { fixture ->
        fixture.bind(SheetPosition(0, 200.0, 200.0))
        val initial = fixture.last()
        var count = fixture.requests.size
        fixture.resize(401, 300)
        assertEquals(++count, fixture.requests.size)
        assertNotEquals(initial.visible.width, fixture.last().visible.width)
        val resized = fixture.last()
        fixture.resize(401, 301)
        assertEquals(++count, fixture.requests.size)
        assertNotEquals(resized.visible.height, fixture.last().visible.height)
        val oldScale = fixture.last().padded.scale
        fixture.bind(fixture.position.copy(zoom = 2f))
        assertEquals(++count, fixture.requests.size)
        assertTrue(fixture.last().padded.scale > oldScale)
        val unchanged = fixture.last()
        fixture.bind(fixture.position.copy(), owner = 2L)
        assertEquals(++count, fixture.requests.size)
        assertEquals(unchanged.padded, fixture.last().padded)
        assertEquals(unchanged.visible, fixture.last().visible)
        assertEquals(0.0, fixture.last().dx, 0.0); assertEquals(0.0, fixture.last().dy, 0.0)
    }

    private fun fixture(block: (Fixture) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val fixture = Fixture(activity)
                try { block(fixture) } finally { fixture.close() }
            }
        }
    }

    private data class Demand(val padded: SheetViewport, val visible: SheetViewport, val dx: Double, val dy: Double)

    private class Fixture(activity: ReaderTestActivity) {
        val view = NativeWorksheetView(activity)
        val requests = ArrayList<Demand>()
        var position = SheetPosition(0)
            private set
        private val sheets = (0..1).map {
            SheetGeometry(SheetInfo(it, "Owned worksheet $it", 1000, 1000, 1000, 1000,
                100000.0, 100000.0, showHeadings = false))
        }
        private val bitmaps = ArrayList<Bitmap>()
        private var frame: SheetFrame? = null
        private val style = NativeWorksheetView.Style(Color.WHITE, Color.WHITE, Color.BLACK, Color.GRAY, Color.BLUE, 12f, 500)
        private val callbacks = NativeWorksheetView.Actions(
            allowed = { true }, position = { position = it },
            request = { padded, visible, dx, dy -> requests += Demand(padded, visible, dx, dy); null },
            viewport = { _, _ -> }, settled = {}, direction = {}, tap = {}, reveal = { true },
            select = { _, _, _ -> }, selection = { null }, selectionAnchor = { null }, selectionFocus = { null },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })

        init {
            activity.setContentView(view, ViewGroup.LayoutParams(400, 300))
            resize(400, 300)
            assertTrue("The fixture must use an attached native View", view.isAttachedToWindow && view.isShown)
        }
        fun resize(width: Int, height: Int) {
            view.layoutParams = view.layoutParams.apply { this.width = width; this.height = height }
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
        }
        fun bind(value: SheetPosition, owner: Long = 1L) {
            position = value
            view.bind(owner, sheets[value.sheet], value, frame, null, null, null,
                true, false, null, false, style, callbacks)
        }
        fun last(): Demand = requests.lastOrNull() ?: error("The native worksheet did not publish a render request")
        fun publish(request: SheetViewport, color: Int = Color.MAGENTA): Bitmap {
            assertBounded(request)
            val bitmap = Bitmap.createBitmap(request.width, request.height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            bitmaps += bitmap
            frame = SheetFrame(bitmap, request)
            bind(position)
            return bitmap
        }
        fun clearPublication() { frame = null; bind(position) }
        fun assertPainted(color: Int) {
            // Sample the actual native draw path without allocating a full large-view screenshot.
            val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            try {
                for ((x, y) in listOf(.25f to .25f, .5f to .5f, .75f to .75f)) {
                    sample.eraseColor(Color.TRANSPARENT)
                    val canvas = Canvas(sample)
                    canvas.translate(-view.width * x, -view.height * y)
                    view.draw(canvas)
                    assertEquals("Expected the retained/native-owner raster at ($x,$y)", color, sample.getPixel(0, 0))
                }
            } finally { sample.recycle() }
        }
        fun close() {
            view.release()
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    companion object {
        private fun movementInside(outer: SheetViewport, inner: SheetViewport): Double {
            val margin = minOf(inner.x - outer.x, inner.y - outer.y,
                outer.x + outer.width / outer.scale - inner.x - inner.width / inner.scale,
                outer.y + outer.height / outer.scale - inner.y - inner.height / inner.scale)
            assertTrue("The published neighborhood must include spare coverage in every direction", margin > 0.0)
            return minOf(10.0, margin / 4.0)
        }
        private fun assertBounded(request: SheetViewport) {
            request.checked()
            assertTrue(request.width.toLong() * request.height <= 8_000_000L)
        }
        private fun assertCoverage(outer: SheetViewport, inner: SheetViewport) {
            assertEquals(outer.sheet, inner.sheet)
            assertEquals(outer.scale, inner.scale, 0.000001)
            val pixelSlack = 1.000001 / outer.scale
            assertTrue(outer.x <= inner.x + pixelSlack && outer.y <= inner.y + pixelSlack)
            assertTrue(outer.x + outer.width / outer.scale + pixelSlack >= inner.x + inner.width / inner.scale)
            assertTrue(outer.y + outer.height / outer.scale + pixelSlack >= inner.y + inner.height / inner.scale)
        }
    }
}
