package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/** Regressions moved from the retired Compose geometry helpers to the actual native renderer.
 * Additional live-device coverage remains in NativeViewportProbe/Presentation/DoubleTap,
 * NativePageAnchorGesture/Clamp, NativePageGeometry and NativePageRenderGeometryTest.
 * Reflection here enters the same native transform used by ScaleGestureDetector; it does not
 * implement an alternate geometry model. Pointer ownership is exercised with MotionEvents. */
class NativePageGeometryLegacyParityTest {
    @Test fun nativeExtentsRetainZoomBoundsRotationAndCenteredPresentationSlots() {
        val pose = ViewportState(zoom = .75f).normalized()
        assertEquals(.75f, ViewportState(zoom = .1f).normalized().zoom, 0f)
        assertEquals(1f, ViewportState(zoom = Float.NaN).normalized().zoom, 0f)
        assertEquals(32f, ViewportState(zoom = 40f).normalized().zoom, 0f)
        assertEquals(225f, nativePageImageExtent(600f, 400f, .5f, pose, false, 0f), 0f)
        assertEquals(450f, nativePageImageExtent(600f, 400f, .5f, pose, true, 0f), 0f)
        assertEquals(150f, nativePageImageExtent(600f, 400f, 2f, pose, true, 0f), 0f)
        assertEquals(450f, nativePageImageExtent(600f, 400f, 2f, pose.copy(rotation = 1), true, 0f), 0f)
        assertEquals(1800f, nativePageImageExtent(300f, 600f, 2f, ViewportState(zoom = 3f), false, 0f), 0f)
        assertEquals(450f, nativePageImageExtent(300f, 600f, 2f, ViewportState(zoom = 3f, rotation = 1), false, 0f), 0f)
        assertTrue(nativePageImageExtent(400f, 800f, Float.MAX_VALUE, ViewportState(zoom = 8f), false, 0f) <= 131000f)
        for (aspect in listOf(.25f, .5f, 1f, 2f, 4f)) for (zoom in listOf(.75f, 1f, 2f, 4f)) {
            val image = nativePageImageExtent(600f, 400f, aspect, ViewportState(zoom = zoom), true, 0f)
            val slot = max(600f, image)
            val geometry = requireNotNull(nativeCanonicalPageGeometry(RectF(0f, 0f, 1f, 1f), aspect,
                slot, 400f, ViewportState(zoom = zoom), true, 0f))
            val center = geometry.itemAt(.5f, geometry.fullHeight / 2f)
            assertEquals(slot / 2f, center.x, .001f)
            assertEquals(200f, center.y, .001f)
            val start = geometry.itemAt(0f, geometry.fullHeight / 2f)
            val end = geometry.itemAt(1f, geometry.fullHeight / 2f)
            assertEquals("Letterbox width must retain the complete source image", image, end.x - start.x, .01f)
            assertEquals((slot - image) / 2f, start.x, .01f)
        }
    }

    @Test fun nativeTransformsInvertCroppedCoordinatesAtEveryRotationAndZoom() {
        for (horizontal in listOf(false, true)) for (rotation in 0..3)
            for (zoom in listOf(.75f, 1f, 2f, 8f)) for (aspect in listOf(.5f, 2f)) {
                val pose = ViewportState(zoom = zoom, centerX = .63f, centerY = .37f, rotation = rotation)
                val extent = nativePageImageExtent(320f, 240f, aspect, pose, horizontal, 16f)
                val geometry = requireNotNull(nativeCanonicalPageGeometry(RectF(.1f, .2f, .9f, .8f), aspect,
                    if (horizontal) max(320f, extent) else 320f,
                    if (horizontal) 240f else extent, pose, horizontal, 16f))
                for (x in listOf(-.25f, 0f, .25f, .5f, .75f, 1f, 1.25f)) {
                    val sourceX = geometry.source.left + x * geometry.source.width()
                    val sourceY = geometry.source.top + (1f - x) * geometry.source.height()
                    val item = geometry.itemAt(sourceX, sourceY)
                    val restored = geometry.sourceAt(item.x, item.y)
                    assertEquals("source x: horizontal=$horizontal rotation=$rotation zoom=$zoom", sourceX, restored.x, .0001f)
                    assertEquals(sourceY, restored.y, .0001f)
                }
            }
    }

    @Test fun nativeCrossAxisPanUsesTheDrawnCenterAndReversesAtEveryRotation() {
        for (horizontal in listOf(false, true)) for (rotation in 0..3)
            for (previousZoom in listOf(1f, 2f)) for (storedCenter in listOf(0f, 1f)) {
                val before = poseAt(storedCenter, previousZoom, rotation, horizontal)
                val next = nativePagePan(before.copy(zoom = previousZoom + 1f), 600f, 400f, 30f,
                    previousZoom, horizontal, 600f)
                val oldGeometry = crossGeometry(before, horizontal)
                val newGeometry = crossGeometry(next, horizontal)
                val oldPoint = if (horizontal) oldGeometry.sourceAt(1200f, 400f) else oldGeometry.sourceAt(400f, 1200f)
                val newPoint = if (horizontal) newGeometry.sourceAt(1200f, 430f) else newGeometry.sourceAt(430f, 1200f)
                assertEquals(oldPoint.x, newPoint.x, .0001f)
                assertEquals(oldPoint.y, newPoint.y, .0001f)
                val atStart = nativePagePan(next, 600f, 300f, 100000f, next.zoom, horizontal, 600f)
                val reversed = nativePagePan(atStart, 600f, 300f, -1f, atStart.zoom, horizontal, 600f)
                val startCross = cross(atStart, horizontal)
                assertEquals(1f / (2f * atStart.zoom), startCross, .0001f)
                assertEquals("Reverse pan must leave the drawn edge immediately", startCross + 1f / (600f * atStart.zoom), cross(reversed, horizontal), .0001f)
                val short = nativePagePan(poseAt(storedCenter, 2f, rotation, horizontal), 800f, 400f, 100f,
                    2f, horizontal, 200f)
                assertEquals("A letterboxed short page cannot expose more blank margin", .5f, cross(short, horizontal), 0f)
            }
    }

    @Test fun fractionalPansAccumulateWithoutIntegerPlacementFeedback() = withPages { fixture ->
        fixture.reset(count = 1, aspects = mapOf(0 to 3f), zoom = 2f, fraction = .2f)
        fixture.awaitPage(0)
        val before = fixture.onMainValue { fixture.page(0).top }
        fixture.onMain {
            repeat(1000) { fixture.transform(120f, 160f, 0f, .1f, 1f) }
        }
        val forward = fixture.onMainValue { fixture.page(0).top }
        assertEquals("One thousand subpixel pans must move one hundred pixels", before + 100, forward)
        fixture.onMain { repeat(1000) { fixture.transform(120f, 160f, 0f, -.1f, 1f) } }
        assertEquals("The round trip must not accumulate rounded placement drift", before, fixture.onMainValue { fixture.page(0).top })
    }

    @Test fun negativeFocalPlacementAndMixedRowsSurviveCoverAndRecreation() = withPages { fixture ->
        fixture.reset(count = 8, aspects = mapOf(0 to .503f, 1 to .707f, 2 to .601f, 3 to 1.337f), zoom = 1f,
            page = 0, fraction = 0f, width = 240, height = 500, leading = 44, trailing = 22)
        fixture.awaitPage(2)
        val focus = fixture.onMainValue { fixture.page(2).top + fixture.page(2).height * .5f }
        val original = fixture.sourcePoint(2, 120f, focus)
        fixture.onMain { fixture.startGesture(); fixture.transform(120f, focus, 0f, 0f, 2f) }
        fixture.awaitLayout()
        val zoomed = fixture.sourcePoint(2, 120f, focus)
        assertEquals(original.x, zoomed.x, .01f)
        assertEquals(original.y, zoomed.y, .01f)
        fixture.onMain { fixture.finishGesture() }
        val beforeCover = fixture.onMainValue { fixture.page(2).top }
        fixture.onMain { fixture.bind(fixture.state.copy(active = false)); fixture.bind(fixture.state.copy(active = true)) }
        fixture.awaitPage(2)
        assertEquals(beforeCover, fixture.onMainValue { fixture.page(2).top })
        fixture.onMain { fixture.recreate() }
        fixture.awaitPage(2)
        assertEquals("Saving a negative focal-row request must restore its measured preceding-row anchor", beforeCover,
            fixture.onMainValue { fixture.page(2).top })
        fixture.onMain { fixture.startGesture(); fixture.transform(120f, focus, 0f, 0f, .5f) }
        fixture.awaitLayout()
        val restored = fixture.sourcePoint(2, 120f, focus)
        assertEquals(original.x, restored.x, .01f)
        assertEquals(original.y, restored.y, .01f)
        fixture.onMain { fixture.finishGesture() }
        fixture.onMain { fixture.startGesture(); fixture.transform(120f, 250f, 0f, -600f, 1f); fixture.finishGesture() }
        fixture.awaitLayout()
        val forwardAnchor = fixture.onMainValue { fixture.state.page }
        val forwardTop = fixture.onMainValue { fixture.page(forwardAnchor).top }
        assertTrue("Forward pan must advance across the mixed-height rows", forwardAnchor > 2)
        fixture.onMain { fixture.recreate() }
        fixture.awaitPage(forwardAnchor)
        assertEquals("Forward pan must save the measured row offset", forwardTop,
            fixture.onMainValue { fixture.page(forwardAnchor).top })
        fixture.onMain { fixture.startGesture(); fixture.transform(120f, 250f, 0f, -100000f, 1f); fixture.finishGesture() }
        fixture.awaitPage(7)
        assertEquals("A forward pan stops at the final source row above its dock", 478,
            fixture.onMainValue { fixture.page(7).bottom })
    }

    @Test fun liveTailClampReversesImmediatelyFromTheDrawnPage() = withPages { fixture ->
        fixture.reset(count = 1, aspects = mapOf(0 to 3f), zoom = 3f, fraction = 1f, width = 240, height = 400,
            leading = 204, trailing = 100)
        fixture.awaitPage(0)
        fixture.onMain { fixture.startGesture(); fixture.transform(120f, 250f, 0f, 0f, .9f) }
        fixture.awaitLayout()
        val bottom = fixture.onMainValue { fixture.page(0).bottom }
        assertEquals("The last source row must finish above the actual dock", 300, bottom)
        val edge = fixture.onMainValue { fixture.page(0).top }
        fixture.onMain { fixture.transform(120f, 250f, 0f, 1f, 1f) }
        fixture.awaitLayout()
        assertEquals("Reverse input starts at the visible end clamp, not an undrawn requested origin", edge + 1,
            fixture.onMainValue { fixture.page(0).top })
        fixture.onMain { fixture.finishGesture() }
    }

    @Test fun changingRenderAspectDuringPinchKeepsTheSameSourcePointAtEveryRotation() = withPages { fixture ->
        for (rotation in 0..3) {
            val oldAspect = if (rotation % 2 == 0) .5f else 2f
            val middleAspect = if (rotation % 2 == 0) .6f else 1f / .6f
            val nextAspect = if (rotation % 2 == 0) .7f else 1f / .7f
            fixture.reset(count = 3, aspects = (0..2).associateWith { oldAspect }, zoom = 3f,
                page = 1, fraction = .3f, width = 300, horizontal = true, rotation = rotation)
            fixture.awaitPage(1)
            val original = fixture.normalizedSourcePoint(1, 170f, 185f)
            fixture.onMain { fixture.startGesture(); fixture.transform(170f, 185f, 3f, 4f, 4f / 3f) }
            fixture.awaitLayout()
            assertEquals(4f, fixture.onMainValue { fixture.state.viewport.zoom }, .0001f)
            assertPointEquals(original, fixture.normalizedSourcePoint(1, 173f, 189f))
            fixture.onMain {
                fixture.bind(fixture.state.copy(aspects = (0..2).associateWith { middleAspect }))
                fixture.bind(fixture.state.copy(aspects = (0..2).associateWith { nextAspect }))
            }
            fixture.awaitLayout()
            assertEquals("The replacement geometry must actually be accepted", nextAspect,
                fixture.onMainValue { requireNotNull(fixture.pages.pageGeometry(1)).fullHeight }, .0001f)
            assertPointEquals(original, fixture.normalizedSourcePoint(1, 173f, 189f))
            fixture.onMain { fixture.transform(173f, 189f, 2f, -3f, 1.05f) }
            fixture.awaitLayout()
            assertEquals(4.2f, fixture.onMainValue { fixture.state.viewport.zoom }, .0001f)
            assertPointEquals(original, fixture.normalizedSourcePoint(1, 175f, 186f))
            fixture.onMain { fixture.transform(175f, 186f, 0f, 0f, 1f) }
            fixture.awaitLayout()
            assertPointEquals(original, fixture.normalizedSourcePoint(1, 175f, 186f))
            fixture.onMain { fixture.finishGesture() }
            val idleCenter = fixture.normalizedSourcePoint(1, 150f, 160f)
            fixture.onMain {
                fixture.bind(fixture.state.copy(aspects = (0..2).associateWith { middleAspect }))
                fixture.bind(fixture.state.copy(aspects = (0..2).associateWith { oldAspect }))
            }
            fixture.awaitPage(1)
            assertEquals("An idle aspect change must be applied before saving its new anchor", oldAspect,
                fixture.onMainValue { requireNotNull(fixture.pages.pageGeometry(1)).fullHeight }, .0001f)
            assertPointEquals(idleCenter, fixture.normalizedSourcePoint(1, 150f, 160f))
            val persistedAspect = fixture.onMainValue { fixture.state }
            fixture.onMain { fixture.bind(fixture.state.copy(active = false)); fixture.recreate(persistedAspect) }
            fixture.awaitPage(1)
            assertPointEquals(idleCenter, fixture.normalizedSourcePoint(1, 150f, 160f))
        }
    }

    @Test fun rotationAndReadingDirectionKeepTheScrolledDocumentPoint() = withPages { fixture ->
        fixture.reset(count = 5, aspects = (0..4).associateWith { 1f }, zoom = 3f, page = 2, fraction = .3f)
        fixture.awaitPage(2)
        val original = fixture.normalizedSourcePoint(2, 120f, 160f)
        for (rotation in listOf(1, 2, 3, 0)) {
            fixture.onMain { fixture.bind(fixture.state.copy(viewport = fixture.state.viewport.copy(rotation = rotation))) }
            fixture.awaitPage(2)
            assertEquals(rotation, fixture.onMainValue { requireNotNull(fixture.pages.pageGeometry(2)).rotation })
            assertPointEquals(original, fixture.normalizedSourcePoint(2, 120f, 160f))
            // Capture the published model anchor before cover/disposal can flush anything else.
            val persistedRotation = fixture.onMainValue { fixture.state }
            fixture.onMain { fixture.bind(fixture.state.copy(active = false)) }
            fixture.onMain { fixture.bind(fixture.state.copy(active = true)) }
            fixture.awaitPage(2)
            assertPointEquals(original, fixture.normalizedSourcePoint(2, 120f, 160f))
            fixture.onMain { fixture.recreate(persistedRotation) }
            fixture.awaitPage(2)
            assertEquals(persistedRotation.identity, fixture.onMainValue { fixture.state.identity })
            assertEquals(rotation, fixture.onMainValue { requireNotNull(fixture.pages.pageGeometry(2)).rotation })
            assertPointEquals(original, fixture.normalizedSourcePoint(2, 120f, 160f))
        }
        for (horizontal in listOf(true, false)) {
            fixture.onMain { fixture.bind(fixture.state.copy(horizontal = horizontal)) }
            fixture.awaitPage(2)
            assertEquals(if (horizontal) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL,
                fixture.onMainValue { (fixture.pages.layoutManager as LinearLayoutManager).orientation })
            assertPointEquals(original, fixture.normalizedSourcePoint(2, 120f, 160f))
            assertEquals(3f, fixture.onMainValue { fixture.state.viewport.zoom }, 0f)
        }
    }

    @Test fun densePagesAndOverlappingRunwaysKeepBoundedVisibleGeometry() = withPages { fixture ->
        fixture.reset(count = 1_000_000, aspects = emptyMap(), zoom = 1f, page = 500_000, fraction = .2f,
            width = 240, height = 400, leading = 270, trailing = 300)
        fixture.awaitPage(500_000)
        fixture.onMain {
            assertTrue("Overlapping chrome must leave a positive native reading interval",
                fixture.pages.height - fixture.pages.paddingTop - fixture.pages.paddingBottom >= 1)
            assertTrue(fixture.pages.paddingTop >= 0 && fixture.pages.paddingBottom >= 0)
            assertTrue("A million-page document must lay out only its local viewport", fixture.pages.childCount in 1..12)
            for (i in 0 until fixture.pages.childCount) {
                assertTrue(abs(fixture.pages.getChildAdapterPosition(fixture.pages.getChildAt(i)) - 500_000) <= 12)
            }
            fixture.pages.layoutParams = fixture.pages.layoutParams.apply { height = 800 }
        }
        fixture.await { fixture.pages.height == 800 && !fixture.pages.isLayoutRequested }
        fixture.onMain {
            assertEquals("A larger viewport restores the requested header runway", 270, fixture.pages.paddingTop)
            assertEquals("A larger viewport restores the requested dock runway", 300, fixture.pages.paddingBottom)
        }
    }

    @Test fun readingProbeAndGestureFocusUseCurrentlyAttachedRows() = withPages { fixture ->
        val pages = fixture.pages
        val axisPage = NativeReaderPages::class.java.getDeclaredField("gestureAxisPage").apply { isAccessible = true }
        val gestureLookup = NativeReaderPages::class.java.getDeclaredMethod("gesturePageChild",
            Float::class.javaPrimitiveType).apply { isAccessible = true }
        fixture.onMain { pages.layoutDirection = View.LAYOUT_DIRECTION_LTR }
        for (horizontal in listOf(false, true)) {
            fixture.reset(count = 9, aspects = (0..8).associateWith { 1f }, zoom = 1f,
                horizontal = horizontal, height = 300)
            fixture.awaitPage(0)
            fixture.onMain {
                fun start(row: View) = if (horizontal) row.left else row.top
                fun end(row: View) = if (horizontal) row.right else row.bottom
                fun scroll(pixels: Int) {
                    fixture.reportedPage = null
                    if (horizontal) pages.scrollBy(pixels, 0) else pages.scrollBy(0, pixels)
                }
                val probe = if (horizontal) pages.width / 3 else
                    pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 3
                val first = fixture.page(0)
                // The fixture uses mdpi. Put the 8 px inter-page gap across the reading probe.
                scroll(end(first) + 3 - probe)
                val second = fixture.page(1)
                assertEquals(8, start(second) - end(first))
                assertEquals(3, probe - end(first))
                assertEquals(0, fixture.reportedPage)
                scroll(1)
                assertEquals(probe - end(first), start(second) - probe)
                assertTrue(pages.indexOfChild(first) < pages.indexOfChild(second))
                assertEquals("First attached row wins the tie", 0, fixture.reportedPage)
                scroll(1)
                assertEquals(1, fixture.reportedPage)

                // Exercise the gesture caller separately: its focus can be inside the other row.
                val focus = end(first) - 1f
                assertSame(first, gestureLookup.invoke(pages, focus))
                axisPage.setInt(pages, 1)
                try {
                    assertSame(second, gestureLookup.invoke(pages, focus))
                    val extent = end(second) - start(second)
                    scroll(4 * (extent + 8) + extent / 2)
                    assertEquals(1, axisPage.getInt(pages))
                    assertNull(pages.layoutManager?.findViewByPosition(1))
                    val hit = (0 until pages.childCount).map { pages.getChildAt(it) }.single {
                        probe in start(it) until end(it)
                    }
                    assertTrue(pages.getChildAdapterPosition(hit) > 1)
                    assertEquals(pages.getChildAdapterPosition(hit), fixture.reportedPage)
                    assertSame("Detached anchor must fall back to the current rows", hit,
                        gestureLookup.invoke(pages, probe.toFloat()))
                } finally { axisPage.setInt(pages, -1) }
            }
        }
    }

    @Test fun crossAxisPanBetweenPresentationSlotsDoesNotInventAlongMotion() = withPages { fixture ->
        fixture.reset(count = 3, aspects = mapOf(0 to .5f, 1 to .5f, 2 to .5f), zoom = 4f,
            page = 0, fraction = .8f, horizontal = true)
        fixture.awaitPage(1)
        val before = fixture.onMainValue { fixture.page(1).left }
        val crossBefore = fixture.onMainValue { fixture.state.viewport.centerY }
        assertTrue("The fixture must start between adjacent presentation slots", before > 0 && before < 240)
        fixture.onMain { fixture.bind(fixture.state.copy(aspects = fixture.state.aspects + (2 to .7f))) }
        fixture.awaitLayout()
        assertEquals("An unrelated page's metadata must not snap the current presentation slot", before,
            fixture.onMainValue { fixture.page(1).left })
        fixture.onMain {
            repeat(12) { fixture.transform(120f, 160f, 0f, 3f, 1f) }
        }
        assertTrue("The cross axis must actually move", fixture.onMainValue { fixture.state.viewport.centerY } < crossBefore)
        assertEquals("Cross-axis movement between slots must not snap or scroll the reading axis", before,
            fixture.onMainValue { fixture.page(1).left })
    }

    @Test fun pointerReplacementDropsOldVelocityAndOneFingerPanAfterPinchCanCoast() = withPages { fixture ->
        fixture.reset(count = 1, aspects = mapOf(0 to 6f), zoom = 2f, fraction = .3f)
        fixture.awaitPage(0)
        fixture.onMain {
            val start = SystemClock.uptimeMillis() - 5000L
            var time = start
            var downTime = start
            fun send(action: Int, ids: IntArray, ys: FloatArray) {
                time += 16
                if (action == MotionEvent.ACTION_DOWN) { time += 500; downTime = time }
                val props = Array(ids.size) { i -> MotionEvent.PointerProperties().apply { id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                val coords = Array(ids.size) { i -> MotionEvent.PointerCoords().apply {
                    x = 80f + ids[i] * 80f; y = ys[i]; pressure = 1f; size = 1f
                } }
                val event = MotionEvent.obtain(downTime, time, action, ids.size, props, coords, 0, 0, 1f, 1f,
                    0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { assertTrue(fixture.pages.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(210f))
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), intArrayOf(0, 1), floatArrayOf(210f, 210f))
            send(MotionEvent.ACTION_POINTER_UP, intArrayOf(0, 1), floatArrayOf(210f, 210f))
            val stationaryTop = fixture.page(0).top
            val stationaryPose = fixture.state.viewport
            repeat(6) { send(MotionEvent.ACTION_MOVE, intArrayOf(1), floatArrayOf(210f)) }
            send(MotionEvent.ACTION_UP, intArrayOf(1), floatArrayOf(210f))
            assertEquals("Stationary pointer replacement cannot move the drawn page", stationaryTop, fixture.page(0).top)
            assertEquals("Stationary pointer replacement cannot move the source center", stationaryPose, fixture.state.viewport)
            assertFalse("Replacing a pinch pointer cannot invent fling velocity", fixture.coasting())
            send(MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(260f))
            repeat(6) { send(MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(244f - it * 16f)) }
            send(MotionEvent.ACTION_CANCEL, intArrayOf(0), floatArrayOf(148f))
            assertFalse("Cancelling an active moving pointer must discard its fling velocity", fixture.coasting())
            send(MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(260f))
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), intArrayOf(0, 1), floatArrayOf(260f, 260f))
            send(MotionEvent.ACTION_POINTER_UP, intArrayOf(0, 1), floatArrayOf(260f, 260f))
            repeat(6) { send(MotionEvent.ACTION_MOVE, intArrayOf(1), floatArrayOf(244f - it * 16f)) }
            send(MotionEvent.ACTION_UP, intArrayOf(1), floatArrayOf(148f))
            assertTrue("Fresh deliberate one-finger movement after a pinch may coast", fixture.coasting())
            fixture.bind(fixture.state.copy(active = false))
            assertFalse("Covering the reader must revoke its coasting owner", fixture.coasting())
        }
    }

    private fun cross(pose: ViewportState, horizontal: Boolean): Float = when ((pose.rotation + if (horizontal) 3 else 0) % 4) {
        1 -> 1f - pose.centerY
        2 -> 1f - pose.centerX
        3 -> pose.centerY
        else -> pose.centerX
    }
    private fun poseAt(center: Float, zoom: Float, rotation: Int, horizontal: Boolean): ViewportState =
        when ((rotation + if (horizontal) 3 else 0) % 4) {
            1 -> ViewportState(zoom, .5f, 1f - center, rotation)
            2 -> ViewportState(zoom, 1f - center, .5f, rotation)
            3 -> ViewportState(zoom, .5f, center, rotation)
            else -> ViewportState(zoom, center, .5f, rotation)
        }
    private fun crossGeometry(pose: ViewportState, horizontal: Boolean) = requireNotNull(nativeCanonicalPageGeometry(
        RectF(0f, 0f, 1f, 1f), 1f, if (horizontal) 2400f else 600f,
        if (horizontal) 600f else 2400f, pose, horizontal, 0f))

    private fun assertPointEquals(expected: PointF, actual: PointF) {
        assertEquals("The source x coordinate must stay beneath the same focus", expected.x, actual.x, .004f)
        assertEquals("The source y coordinate must stay beneath the same focus", expected.y, actual.y, .004f)
    }

    private fun withPages(test: (Fixture) -> Unit) {
        val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.toLongOrNull()
        val deadline = supplied ?: Long.MAX_VALUE
        val image = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                scenario.onActivity { activity -> fixture = Fixture(activity, scenario, image, deadline) }
                try { test(fixture) } finally { scenario.onActivity { fixture.pages.dispose() } }
            }
        } finally { image.recycle() }
    }

    private class Fixture(activity: ReaderTestActivity, val scenario: ActivityScenario<ReaderTestActivity>,
        private val image: Bitmap, private val deadline: Long) {
        private val nativeContext: Context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
        private val host = FrameLayout(activity)
        var state = NativeReaderPagesState(1, 1, 0, 0f, ViewportState(), 0, mapOf(0 to ReaderPageImage(image)),
            mapOf(0 to 1.5f), emptyMap(), emptyMap(), emptySet(), null, false, true, false, false,
            Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
        var reportedPage: Int? = null
        var pages = createPages()
        init { activity.setContentView(host); host.addView(pages, FrameLayout.LayoutParams(240, 320)) }
        private fun createPages() = NativeReaderPages(nativeContext, NativeReaderPagesCallbacks(
            allowed = { it == state.identity && state.active }, visiblePages = { _, _ -> },
            position = { id, page, fraction -> if (id == state.identity) state = state.copy(page = page, fraction = fraction) },
            viewport = { id, pose -> if (id == state.identity) state = state.copy(viewport = pose) }, gestureEnd = {}, zoomAnimation = { _, _ -> },
            currentPage = { _, index -> reportedPage = index }, pendingCurrentPage = { _, _ -> },
            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
            revealControls = { false }, retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
            selectPageText = null, visibleRegions = { _, _ -> }))
        fun bind(next: NativeReaderPagesState) { state = next; pages.bind(next) }
        fun reset(count: Int, aspects: Map<Int, Float>, zoom: Float, page: Int = 0, fraction: Float = 0f,
            width: Int = 240, height: Int = 320, leading: Int = 0, trailing: Int = 0,
            horizontal: Boolean = false, rotation: Int = 0) = onMain {
            val images = ((page - 4).coerceAtLeast(0)..(page + 8).coerceAtMost(count - 1)).associateWith { ReaderPageImage(image) }
            pages.layoutParams = FrameLayout.LayoutParams(width, height)
            bind(state.copy(identity = state.identity + 1, count = count, page = page, fraction = fraction,
                viewport = ViewportState(zoom = zoom, rotation = rotation), positionRevision = state.positionRevision + 1,
                images = images, aspects = aspects, leadingInset = leading, trailingInset = trailing,
                horizontal = horizontal, active = true))
        }
        fun page(index: Int): View = requireNotNull(pages.findViewHolderForAdapterPosition(index)).itemView
        fun onMain(action: () -> Unit) { checkDeadline(); scenario.onActivity { action() }; checkDeadline() }
        @Suppress("UNCHECKED_CAST")
        fun <T> onMainValue(action: () -> T): T { var value: T? = null; onMain { value = action() }; return value as T }
        fun await(predicate: () -> Boolean) {
            val conditionDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (!onMainValue(predicate)) {
                check(SystemClock.elapsedRealtime() < conditionDeadline) { "Native page layout did not reach its expected state" }
                SystemClock.sleep(16)
            }
        }
        fun awaitLayout() = await { !pages.isLayoutRequested && (0 until pages.childCount).none { pages.getChildAt(it).isLayoutRequested } }
        fun awaitPage(index: Int) = await { pages.pageGeometry(index) != null && !pages.isLayoutRequested && !page(index).isLayoutRequested }
        fun sourcePoint(index: Int, x: Float, y: Float): PointF = onMainValue {
            val child = page(index)
            requireNotNull(pages.pageGeometry(index)).sourceAt(x - child.left, y - child.top)
        }
        fun normalizedSourcePoint(index: Int, x: Float, y: Float): PointF = onMainValue {
            val child = page(index)
            val geometry = requireNotNull(pages.pageGeometry(index))
            val point = geometry.sourceAt(x - child.left, y - child.top)
            PointF(point.x, point.y / geometry.fullHeight)
        }
        fun startGesture() { field("gesture").setBoolean(pages, true) }
        fun finishGesture() { field("gesture").setBoolean(pages, false); NativeReaderPages::class.java.getDeclaredMethod("finishMotion").apply { isAccessible = true }.invoke(pages) }
        fun transform(x: Float, y: Float, dx: Float, dy: Float, scale: Float) {
            NativeReaderPages::class.java.getDeclaredMethod("transform", Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType).apply { isAccessible = true }.invoke(pages, x, y, dx, dy, scale)
        }
        fun coasting(): Boolean = field("coasting").getBoolean(pages)
        fun recreate(retainedState: NativeReaderPagesState? = null) {
            val width = pages.width; val height = pages.height
            pages.dispose(); host.removeView(pages)
            state = retainedState ?: state.copy(identity = state.identity + 1, positionRevision = state.positionRevision + 1)
            pages = createPages(); host.addView(pages, FrameLayout.LayoutParams(width, height)); pages.bind(state)
        }
        private fun field(name: String) = NativeReaderPages::class.java.getDeclaredField(name).apply { isAccessible = true }
        private fun checkDeadline() = check(SystemClock.elapsedRealtime() < deadline) { "Native geometry test exceeded its shared deadline" }
    }
}
