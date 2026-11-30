package app.smallthingz.alldoc.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.state.ViewportState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Native counterparts retain the legacy source-anchor, coast and notes-resize regressions. */
class ReaderPageAnchorRestorationTest {
    @Test fun livePinchKeepsItsSourcePointAcrossTinyPanReturnAndBitmapGeometryReplacement() {
        val original = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(100, 210, Bitmap.Config.ARGB_8888)
        val refined = Bitmap.createBitmap(200, 420, Bitmap.Config.ARGB_8888)
        try { launchReaderTestActivity().use { scenario ->
            val f = Pages(scenario, original, count = 1, aspect = 2f, initial = 0 to .2f,
                width = 220, height = 240, initialPose = ViewportState(zoom = 2f))
            try {
                f.ready(0)
                val down = SystemClock.uptimeMillis()
                var radius = 40f
                var drift = 0f
                var pressed = false
                fun send(action: Int, count: Int) = f.main {
                    val properties = Array(count) { index -> MotionEvent.PointerProperties().apply {
                        id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                        x = f.pixels(110f + if (index == 0) -radius else radius)
                        y = f.pixels(120f) + drift; pressure = 1f; size = 1f
                    } }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count,
                        properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { f.pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                fun source(): Pair<Float, Float> {
                    var point = 0f to 0f
                    f.main {
                        val child = f.child(0)
                        val geometry = requireNotNull(f.pages.pageGeometry(0))
                        val value = geometry.sourceAt(f.pixels(110f) - child.left, f.pixels(120f) + drift - child.top)
                        point = value.x to value.y / geometry.fullHeight
                    }
                    return point
                }
                try {
                    send(MotionEvent.ACTION_DOWN, 1)
                    send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
                    pressed = true
                    repeat(12) { radius = 40f + (it + 1) * (40f / 12f); SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2) }
                    frames(scenario)
                    assertTrue("Two-pointer expansion must actually enter native scaling", f.pose.zoom > 2.5f)
                    val expected = source()
                    repeat(80) { index ->
                        if (index == 20) f.main { f.bitmap = replacement; f.aspect = 2.1f; f.bind() }
                        if (index == 40) f.main { f.bitmap = refined; f.bind() }
                        drift += if (index < 40) .25f else -.25f
                        SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2)
                        frames(scenario, 1)
                        val actual = source()
                        var toleranceX = 0f
                        var toleranceY = 0f
                        f.main {
                            val geometry = requireNotNull(f.pages.pageGeometry(0))
                            toleranceX = 2f / geometry.scale
                            toleranceY = 2f / (geometry.scale * geometry.fullHeight)
                        }
                        assertEquals("Source x must remain attached to the pinch centroid", expected.first, actual.first, toleranceX)
                        assertEquals("Aspect replacement and tiny outward/return pan must preserve the source point", expected.second, actual.second, toleranceY)
                    }
                    send(MotionEvent.ACTION_CANCEL, 2); pressed = false
                    f.main { f.pose = ViewportState(); f.requested = 0 to .25f; f.revision++; f.bind() }
                    f.await("Cancelled pinch must release authority to explicit restore") {
                        val child = f.pages.findViewHolderForAdapterPosition(0)?.itemView
                        child != null && abs(-child.top - .25f * (child.height + f.gap())) <= 2f
                    }
                } finally { if (pressed) send(MotionEvent.ACTION_CANCEL, 2) }
            } finally { f.close() }
        } } finally { original.recycle(); replacement.recycle(); refined.recycle() }
    }

    @Test fun normalZoomedPageDragsAndCoastsDiagonallyWithoutAxisLock() = diagonal(false)
    @Test fun presentationZoomedPageDragsAndCoastsDiagonallyWithoutAxisLock() = diagonal(true)

    private fun diagonal(horizontal: Boolean) {
        for (xDominant in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888)
            try { launchReaderTestActivity().use { scenario ->
                val f = Pages(scenario, bitmap, count = 1, aspect = 1.5f, initial = 0 to .2f,
                    width = 240, height = 320, horizontal = horizontal,
                    initialPose = ViewportState(zoom = if (horizontal) 3f else 2f))
                try {
                    f.ready(0)
                    val startAlong = f.along(0)
                    val startCross = f.cross()
                    val dx = if (xDominant) -80f else -40f
                    val dy = if (xDominant) -40f else -80f
                    var down = SystemClock.uptimeMillis()
                    var pressed = false
                    fun send(action: Int, fraction: Float) = f.main {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            f.pixels(160f + dx * fraction), f.pixels(220f + dy * fraction), 0)
                        try { f.pages.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    try {
                        send(MotionEvent.ACTION_DOWN, 0f); pressed = true
                        repeat(16) { SystemClock.sleep(20); send(MotionEvent.ACTION_MOVE, (it + 1) / 16f) }
                        assertTrue("Held drag must move along the page", f.along(0) < startAlong - 5)
                        assertTrue("Held drag must move across the page", f.cross() > startCross + .01f)
                        assertTrue("User scrolling must notify reader chrome", f.directions > 0)
                        val releaseAlong = f.along(0)
                        val releaseCross = f.cross()
                        send(MotionEvent.ACTION_UP, 1f); pressed = false
                        f.await("Both components must continue through kinetic scrolling") {
                            f.alongOnMain(0) < releaseAlong - 1 && f.crossOnMain() > releaseCross + .001f
                        }
                        // A new contact and cancellation must stop both the RecyclerView coast and cross-page pan.
                        down = SystemClock.uptimeMillis()
                        send(MotionEvent.ACTION_DOWN, 0f); pressed = true
                        send(MotionEvent.ACTION_CANCEL, 0f); pressed = false
                        frames(scenario)
                        val stoppedAlong = f.along(0)
                        val stoppedCross = f.cross()
                        frames(scenario)
                        assertEquals("Cancelled along-page coast resumed", stoppedAlong, f.along(0), 1f)
                        assertEquals("Cancelled cross-page coast resumed", stoppedCross, f.cross(), .001f)
                    } finally { if (pressed) send(MotionEvent.ACTION_CANCEL, 0f) }
                } finally { f.close() }
            } } finally { bitmap.recycle() }
        }
    }

    @Test fun normalEndClampSurvivesIdleCoverAndReopenButCancelledDragStillSaves() {
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try { launchReaderTestActivity().use { scenario ->
            val f = Pages(scenario, bitmap, count = 3, aspect = 1.5f, initial = 2 to .25f, width = 180, height = 180)
            try {
                f.ready(2); f.await("Initial requested normal anchor") { f.child(2).top < -20 }
                val originalTop = f.along(2)
                f.resize(180, 360)
                f.await("End clamp must become visible") { f.hasChild(2) && f.child(2).top > 0 }
                f.unchanged(2 to .25f)
                f.main { f.active = false; f.bind() }
                f.unchanged(2 to .25f)
                f.resize(180, 180)
                f.main { f.active = true; f.bind() }
                f.await("Original normal geometry must restore") { f.hasChild(2) && abs(f.alongOnMain(2) - originalTop) <= 1 }
                f.recreate()
                f.ready(2)
                f.await("Reopened normal reader must retain its requested position") { abs(f.alongOnMain(2) - originalTop) <= 1 }
                f.unchanged(2 to .25f)
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, fraction: Float) = f.main {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        f.pixels(90f), f.pixels(36f + 45f * fraction), 0)
                    try { f.pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                try {
                    send(MotionEvent.ACTION_DOWN, 0f)
                    repeat(8) { SystemClock.sleep(20); send(MotionEvent.ACTION_MOVE, (it + 1) / 8f) }
                    f.main { f.active = false; f.bind() }
                    f.await("Interrupted real input must replace and save the requested position") {
                        f.writes > 0 && f.requested != (2 to .25f) && f.saved == f.requested
                    }
                } finally { send(MotionEvent.ACTION_CANCEL, 1f) }
            } finally { f.close() }
        } } finally { bitmap.recycle() }
    }

    @Test fun presentLayoutClampsKeepRequestedAnchorUntilRealInputReplacesIt() {
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try { launchReaderTestActivity().use { scenario ->
            val f = Pages(scenario, bitmap, count = 3, aspect = 1.5f, initial = 1 to .45f,
                width = 180, height = 360, horizontal = true, initialPose = ViewportState(zoom = 2f))
            try {
                f.ready(1); f.await("Requested partial presentation page") { f.child(1).left < -20 }
                val originalLeft = f.along(1)
                f.resize(225, 270)
                f.await("Resize must exercise a nonzero clamp") {
                    f.pages.findViewHolderForAdapterPosition(1)?.itemView?.let { child ->
                        child.left < -1 && abs(-child.left - (child.width - f.pages.width)) <= 2 && child.left > originalLeft + 2
                    } == true
                }
                f.unchanged(1 to .45f)
                f.resize(180, 360)
                f.await("Return from nonzero clamp") { f.hasChild(1) && abs(f.alongOnMain(1) - originalLeft) <= 1 }
                f.unchanged(1 to .45f)
                f.resize(360, 180)
                f.await("Resize must also exercise zero clamp") { f.hasChild(1) && abs(f.child(1).left) <= 1 }
                f.main { f.active = false; f.bind() }
                f.recreate()
                f.ready(1)
                f.unchanged(1 to .45f)
                f.resize(180, 360)
                f.main { f.active = true; f.bind() }
                f.await("Covered reconstruction must recover the requested offset") { f.hasChild(1) && abs(f.alongOnMain(1) - originalLeft) <= 1 }
                f.unchanged(1 to .45f)
                val down = SystemClock.uptimeMillis()
                fun drag(action: Int, fraction: Float) = f.main {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        f.pixels(80f + 45f * fraction), f.pixels(160f), 0)
                    try { f.pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                drag(MotionEvent.ACTION_DOWN, 0f)
                try {
                    repeat(8) { SystemClock.sleep(20); drag(MotionEvent.ACTION_MOVE, (it + 1) / 8f) }
                    drag(MotionEvent.ACTION_CANCEL, 1f)
                } finally { drag(MotionEvent.ACTION_CANCEL, 1f) }
                f.await("Real user input must replace and save the protected request") {
                    f.requested.first == 1 && f.requested.second < .4f && f.saved == f.requested
                }
                val userAnchor = f.saved
                f.resize(360, 180)
                f.await("User anchor must survive its next display clamp") { f.hasChild(1) && abs(f.child(1).left) <= 1 }
                assertEquals(userAnchor, f.requested); assertEquals(userAnchor, f.saved)
                f.main { assertTrue(f.pages.requestFocus()); key(f.pages, KeyEvent.KEYCODE_PAGE_DOWN) }
                f.await("PageDown must replace the old request with its snapped destination") {
                    f.requested.first == 2 && abs(f.requested.second) < .0001f && f.saved == f.requested
                }
                f.recreate(); f.resize(180, 360)
                f.ready(2)
                f.await("Reopened presentation must retain PageDown destination") { abs(f.child(2).left) <= 1 }
                assertEquals(2, f.saved.first); assertEquals(0f, f.saved.second, .0001f)
            } finally { f.close() }
        } } finally { bitmap.recycle() }
    }

    @Test fun containedOverviewReturnsToReadingInkUnlessNewOwnershipWins() {
        val bitmap = Bitmap.createBitmap(200, 600, Bitmap.Config.ARGB_8888)
        val ink = Rect()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 20f; typeface = Typeface.DEFAULT_BOLD
        }
        paint.getTextBounds("READ HERE", 0, "READ HERE".length, ink)
        ink.offset(24, 120)
        bitmap.eraseColor(Color.WHITE)
        Canvas(bitmap).drawText("READ HERE", 24f, 120f, paint)
        try {
            for (ending in listOf("Return", "PageDown", "Revision", "Inactive", "InactiveRevision", "InactiveMode", "Unsettled", "Checkpoint")) {
                // Return/checkpoint cover the real outer-frame change. Other cases isolate
                // ownership from the separate numeric fallback policy of an ordinary resize.
                val presentHeight = if (ending == "Return" || ending == "Checkpoint") 200 else 280
                launchReaderTestActivity().use { scenario ->
                    val f = Pages(scenario, bitmap, count = 3, aspect = 3f, initial = 1 to .05f,
                        width = 180, height = 280)
                    try {
                        fun mapped(page: Int, x: Float, y: Float): Pair<Float, Float> {
                            val geometry = requireNotNull(f.pages.pageGeometry(page))
                            val child = f.child(page)
                            val point = geometry.itemAt(x, y * geometry.fullHeight)
                            return point.x + child.left to point.y + child.top
                        }
                        fun landmark(page: Int): RectF {
                            val first = mapped(page, ink.left.toFloat() / bitmap.width, ink.top.toFloat() / bitmap.height)
                            val last = mapped(page, ink.right.toFloat() / bitmap.width, ink.bottom.toFloat() / bitmap.height)
                            return RectF(minOf(first.first, last.first), minOf(first.second, last.second),
                                maxOf(first.first, last.first), maxOf(first.second, last.second))
                        }
                        fun settled(page: Int) = f.hasChild(page) && f.pages.pageGeometry(page) != null &&
                            f.pages.height == f.pages.context.readerDp(if (f.horizontal) presentHeight else 280) &&
                            !f.pages.isLayoutRequested && !f.pages.isComputingLayout &&
                            !f.pages.hasPendingAdapterUpdates() && f.pages.scrollState == RecyclerView.SCROLL_STATE_IDLE
                        fun visible(bounds: RectF): Boolean {
                            val clip = Rect()
                            return f.pages.getLocalVisibleRect(clip) &&
                                bounds.left >= maxOf(clip.left, f.pages.paddingLeft) &&
                                bounds.top >= maxOf(clip.top, f.pages.paddingTop) &&
                                bounds.right <= minOf(clip.right, f.pages.width - f.pages.paddingRight) &&
                                bounds.bottom <= minOf(clip.bottom, f.pages.height - f.pages.paddingBottom)
                        }
                        fun contained(page: Int): Boolean {
                            if (!settled(page)) return false
                            val first = mapped(page, 0f, 0f)
                            val last = mapped(page, 1f, 1f)
                            return visible(RectF(first.first, first.second, last.first, last.second))
                        }
                        fun assertInkAt(expected: RectF) {
                            val actual = landmark(1)
                            assertTrue("$ending must retain fully visible authored ink", visible(actual))
                            // Same two-screen-pixel rounding contract as the existing checkpoint oracle.
                            assertEquals("$ending ink left", expected.left, actual.left, 2f)
                            assertEquals("$ending ink top", expected.top, actual.top, 2f)
                            assertEquals("$ending ink right", expected.right, actual.right, 2f)
                            assertEquals("$ending ink bottom", expected.bottom, actual.bottom, 2f)
                        }
                        f.ready(1)
                        f.main {
                            f.leadingInset = f.pages.context.readerDp(18)
                            f.trailingInset = f.pages.context.readerDp(30)
                            f.bind()
                        }
                        frames(scenario)
                        f.await("$ending initial Normal ink") { settled(1) && visible(landmark(1)) }
                        var explicit: NativeReaderPageCheckpoint? = null
                        var explicitInk: RectF? = null
                        if (ending == "Checkpoint") {
                            // Replace the inset checkpoint before capturing different actual ink.
                            f.main { f.revision++; f.bind() }
                            frames(scenario)
                            f.await("New Normal revision before explicit checkpoint") { settled(1) && visible(landmark(1)) }
                            f.main { f.pages.scrollBy(0, f.pages.context.readerDp(40)) }
                            frames(scenario)
                            f.await("Explicit Normal checkpoint geometry") { settled(1) && visible(landmark(1)) }
                            f.main {
                                explicit = requireNotNull(f.pages.saveCheckpoint())
                                explicitInk = landmark(1)
                                f.pages.scrollBy(0, -f.pages.context.readerDp(40))
                            }
                            frames(scenario)
                        }
                        lateinit var normalInk: RectF
                        f.main {
                            normalInk = landmark(1)
                            assertTrue(visible(normalInk))
                            explicitInk?.let { assertTrue(abs(it.top - normalInk.top) > f.pixels(20f)) }
                            f.changeModeOnMain(true, presentHeight)
                        }
                        f.await("$ending Present must contain the whole authored page", { contained(1) })
                        // Ordinary state publications and native layouts are not user navigation.
                        repeat(2) { f.main { f.bind(); f.pages.requestLayout() }; frames(scenario) }
                        f.await("$ending passive Present remains contained", { contained(1) })
                        when (ending) {
                            "PageDown" -> {
                                f.main { assertTrue(f.pages.requestFocus()); key(f.pages, KeyEvent.KEYCODE_PAGE_DOWN) }
                                f.await("Actual Present PageDown must reach page three") { f.requested.first == 2 && contained(2) }
                            }
                            "Inactive", "InactiveRevision", "InactiveMode" -> {
                                // Temporary inactivity alone must not discard the settled Normal bookmark.
                                f.main { f.active = false; f.bind() }
                                frames(scenario)
                                if (ending == "InactiveRevision") {
                                    f.main { f.requested = 2 to .25f; f.revision++; f.bind() }
                                    frames(scenario)
                                } else if (ending == "InactiveMode") {
                                    // Inactive mode changes do not consume or recapture a Normal return.
                                    f.main {
                                        f.changeModeOnMain(false, 280)
                                        f.changeModeOnMain(true, presentHeight)
                                    }
                                    frames(scenario)
                                }
                                f.main { f.active = true; f.bind() }
                                val resumedPage = if (ending == "InactiveRevision") 2 else 1
                                f.await("$ending retains its current Present page", { contained(resumedPage) })
                            }
                            "Unsettled" -> {
                                f.main {
                                    f.changeModeOnMain(false, 280)
                                    assertTrue("The rapid Normal entry must still await native layout", f.pages.isLayoutRequested)
                                    f.changeModeOnMain(true, presentHeight)
                                }
                                f.await("Rapid re-entry must settle its contained overview", { contained(1) })
                            }
                        }
                        val target = if (ending == "PageDown" || ending == "Revision" || ending == "InactiveRevision") 2 else 1
                        f.main {
                            explicit?.let { checkpoint ->
                                f.requested = checkpoint.anchorPage to checkpoint.anchorFraction
                                f.pose = checkpoint.viewport
                                f.pages.restoreCheckpoint(checkpoint)
                            }
                            f.changeModeOnMain(false, 280)
                            if (ending == "Revision") {
                                assertTrue("The Normal return must still await its first native layout", f.pages.isLayoutRequested)
                                f.requested = 2 to .25f; f.revision++; f.bind()
                            }
                        }
                        f.await("$ending Normal return must finish layout") { settled(target) }
                        frames(scenario)
                        fun assertReturn() = f.main {
                            when (ending) {
                                "Return", "Inactive" -> assertInkAt(normalInk)
                                "Checkpoint" -> assertInkAt(requireNotNull(explicitInk))
                                else -> {
                                    val center = mapped(target, .5f, .5f)
                                    assertTrue("$ending must keep the new/current page source visible",
                                        visible(RectF(center.first, center.second, center.first + 1f, center.second + 1f)))
                                    if (target == 1) assertTrue("$ending must not resurrect the old Normal ink position",
                                        abs(landmark(1).top - normalInk.top) > f.pixels(20f))
                                    else assertEquals("$ending must not return to the former page", target, f.requested.first)
                                    if (ending == "Revision") assertEquals("The later explicit anchor must win before return layout",
                                        2 to .25f, f.requested)
                                }
                            }
                        }
                        assertReturn()
                        f.main { f.bind(); f.pages.requestLayout() }
                        frames(scenario)
                        assertReturn() // A consumed overview cannot reappear after the next publication.
                    } finally { f.close() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun normalReturnRetainsItsReadingCheckpointAcrossASecondChromeMeasure() {
        val bitmap = Bitmap.createBitmap(180, 252, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try { launchReaderTestActivity().use { scenario ->
            val initial = 0 to 0f
            val height = 400
            val f = Pages(scenario, bitmap, count = 1, aspect = 1.4f, initial = initial, width = 180, height = height)
            try {
                val leading = 44
                val temporaryLeading = leading + 7
                val trailing = 32
                fun settled() = f.hasChild(0) && f.pages.pageGeometry(0) != null &&
                    !f.pages.isLayoutRequested && !f.pages.isComputingLayout &&
                    !f.pages.hasPendingAdapterUpdates() && f.pages.scrollState == RecyclerView.SCROLL_STATE_IDLE
                fun atLeading(inset: Int) = settled() && f.pages.paddingTop == inset &&
                    f.pages.paddingBottom == trailing && f.child(0).top == inset &&
                    f.child(0).bottom < f.pages.height - trailing
                fun placedSourceY(): Float {
                    val geometry = requireNotNull(f.pages.pageGeometry(0))
                    val probe = f.pages.paddingTop + (f.pages.height - f.pages.paddingTop - trailing) / 3f
                    return geometry.sourceAt(f.pages.width / 2f, probe - f.child(0).top).y / geometry.fullHeight
                }

                f.ready(0)
                f.main {
                    f.leadingInset = leading
                    f.trailingInset = trailing
                    f.revision++
                    f.bind()
                }
                f.await("Initial Normal page must be fully fit at the document head") { atLeading(leading) }
                lateinit var before: NativeReaderPageCheckpoint
                lateinit var geometry: NativePageGeometry
                var pageHeight = 0
                f.main {
                    before = requireNotNull(f.pages.saveCheckpoint())
                    geometry = requireNotNull(f.pages.pageGeometry(0))
                    pageHeight = f.child(0).height
                    assertEquals(placedSourceY(), before.sourceY, 0f)
                    f.changeModeOnMain(true, height)
                }
                f.await("Present must settle its current raster") { settled() && f.pages.paddingTop == 0 }
                frames(scenario)

                f.main {
                    f.leadingInset = temporaryLeading
                    f.changeModeOnMain(false, height)
                }
                f.await("First Normal return uses its temporary measured chrome") { atLeading(temporaryLeading) }
                frames(scenario)
                f.main {
                    assertNotEquals("The temporary fit clamp produces a different placed probe", before.sourceY, placedSourceY())
                    f.leadingInset = leading
                    f.bind()
                }
                f.await("Second Normal layout restores the original chrome runway") { atLeading(leading) }
                frames(scenario)
                f.main {
                    assertEquals(geometry, f.pages.pageGeometry(0))
                    assertEquals(pageHeight, f.child(0).height)
                    assertEquals(ViewportState(), f.pose)
                    assertEquals(initial, f.requested)
                    assertEquals(initial, f.saved)
                    assertEquals(before.sourceY, placedSourceY(), 0f)
                    assertEquals("The same settled page must retain its original Normal checkpoint",
                        before, f.pages.saveCheckpoint())
                }
            } finally { f.close() }
        } } finally { bitmap.recycle() }
    }

    @Test fun visibleBitmapLandmarkSurvivesIdleResizeAndCheckpointRecreationUntilNewNavigationWins() {
        val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        val ink = Rect()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 20f; typeface = Typeface.DEFAULT_BOLD
        }
        paint.getTextBounds("READ HERE", 0, "READ HERE".length, ink)
        ink.offset(24, 64)
        bitmap.eraseColor(Color.WHITE)
        Canvas(bitmap).drawText("READ HERE", 24f, 64f, paint)
        try { launchReaderTestActivity().use { scenario ->
            var initial = 1 to .65f
            val f = Pages(scenario, bitmap, count = 3, aspect = 1.5f, initial = initial,
                width = 180, height = 300)
            try {
                // Each page has readable ink near its top and a genuinely blank lower tail.
                fun landmark(page: Int): RectF? {
                    if (!f.hasChild(page)) return null
                    val geometry = f.pages.pageGeometry(page) ?: return null
                    val child = f.child(page)
                    val start = geometry.itemAt(ink.left.toFloat() / bitmap.width,
                        ink.top.toFloat() / bitmap.height * geometry.fullHeight)
                    val end = geometry.itemAt(ink.right.toFloat() / bitmap.width,
                        ink.bottom.toFloat() / bitmap.height * geometry.fullHeight)
                    return RectF(minOf(start.x, end.x) + child.left, minOf(start.y, end.y) + child.top,
                        maxOf(start.x, end.x) + child.left, maxOf(start.y, end.y) + child.top)
                }
                fun landmarkVisible(): Boolean {
                    val bounds = landmark(2) ?: return false
                    val visible = Rect()
                    return f.pages.getLocalVisibleRect(visible) &&
                        bounds.left >= maxOf(visible.left, f.pages.paddingLeft) &&
                        bounds.top >= maxOf(visible.top, f.pages.paddingTop) &&
                        bounds.right <= minOf(visible.right, f.pages.width - f.pages.paddingRight) &&
                        bounds.bottom <= minOf(visible.bottom, f.pages.height - f.pages.paddingBottom)
                }
                fun sourceAtProbe(): Pair<Float, Float> {
                    val child = f.child(2)
                    val geometry = requireNotNull(f.pages.pageGeometry(2))
                    val x = f.pages.paddingLeft + (f.pages.width - f.pages.paddingLeft - f.pages.paddingRight) / 2f
                    val y = f.pages.paddingTop + (f.pages.height - f.pages.paddingTop - f.pages.paddingBottom) / 3f
                    val point = geometry.sourceAt(x - child.left, y - child.top)
                    return point.x to point.y / geometry.fullHeight
                }
                lateinit var checkpoint: NativeReaderPageCheckpoint
                var source = 0f to 0f
                f.ready(2)
                f.await("Portrait must show actual following-page ink beneath the preceding blank tail", ::landmarkVisible)
                f.main {
                    assertSame(bitmap, f.pages.displayedPageBitmap(2))
                    assertTrue("The preceding page's ink must already be above the viewport",
                        requireNotNull(landmark(1)).bottom < f.pages.paddingTop)
                    assertTrue("The portrait center must be inside the readable landmark",
                        requireNotNull(landmark(2)).contains(f.pages.width / 2f, f.pages.height / 2f))
                    source = sourceAtProbe()
                    checkpoint = requireNotNull(f.pages.saveCheckpoint())
                }
                f.unchanged(initial)
                // Before any resize or restored checkpoint, the preceding row is the native
                // layout anchor while the unchanged following page owns the reading point.
                val followingTop = f.along(2)
                f.main {
                    assertNull("No focused child may replace the first-visible native anchor", f.pages.focusedChild)
                    assertTrue(f.child(1).top < f.pages.paddingTop && f.child(1).bottom > f.pages.paddingTop)
                    assertTrue("The following page must extend beyond the viewport, without end clamping",
                        f.child(2).bottom > f.pages.height - f.pages.paddingBottom)
                    assertEquals(2, checkpoint.page)
                }
                for (precedingAspect in listOf(2f, 1.5f)) {
                    val previousWrites = f.writes
                    f.main { f.aspectOverrides = mapOf(1 to precedingAspect); f.bind() }
                    f.await("Only the preceding visible page must finish growing or shrinking") {
                        f.hasChild(1) && f.hasChild(2) && !f.pages.isLayoutRequested && !f.pages.isComputingLayout &&
                            abs(f.child(1).height - f.pages.width * precedingAspect) <= 1f
                    }
                    frames(scenario)
                    f.main {
                        assertEquals(1, f.requested.first)
                        val actualFraction = ((f.pages.paddingTop - f.child(1).top) /
                            (f.child(1).height.toFloat() + f.gap())).coerceIn(0f, 1f)
                        assertEquals(actualFraction, f.requested.second, 0f)
                        assertEquals(f.requested, f.saved)
                        assertTrue("Source restoration must publish its settled numeric bookmark", f.writes > previousWrites)
                        assertSame(bitmap, f.pages.displayedPageBitmap(2))
                        assertEquals("Preceding-page geometry must not move following-page ink",
                            followingTop, f.child(2).top.toFloat(), 2f)
                        assertTrue(landmarkVisible())
                        val geometry = requireNotNull(f.pages.pageGeometry(2))
                        val actual = sourceAtProbe()
                        assertEquals(source.first, actual.first, 2f / geometry.scale)
                        assertEquals(source.second, actual.second, 2f / (geometry.scale * geometry.fullHeight))
                        assertEquals(ViewportState(), f.pose)
                    }
                }
                // Keep the actual rounded bookmark after shrink as the baseline for the
                // existing resize/recreation cases; do not force it back to literal .65.
                f.main {
                    initial = f.requested
                    f.bind()
                    source = sourceAtProbe()
                    checkpoint = requireNotNull(f.pages.saveCheckpoint())
                    f.writes = 0
                }
                f.unchanged(initial)
                f.resize(360, 180)
                f.await("Idle landscape resize must keep the complete readable landmark") {
                    f.pages.width == f.pages.context.readerDp(360) && f.pages.height == f.pages.context.readerDp(180) &&
                        !f.pages.isLayoutRequested && !f.pages.isComputingLayout && landmarkVisible()
                }
                f.main {
                    val legacyFollowingTop = (f.child(2).height + f.gap()) * (1f - initial.second)
                    assertTrue("Reusing only the preceding page/fraction would hide the entire following page",
                        legacyFollowingTop > f.pages.height)
                }
                fun assertRetainedSource() {
                    f.await("The saved reading-probe source point must finish restoring") {
                        val geometry = f.pages.pageGeometry(2)
                        if (geometry == null || !landmarkVisible() || f.pages.isLayoutRequested || f.pages.isComputingLayout) false
                        else {
                            val actual = sourceAtProbe()
                            abs(source.first - actual.first) <= 2f / geometry.scale &&
                                abs(source.second - actual.second) <= 2f / (geometry.scale * geometry.fullHeight)
                        }
                    }
                    f.unchanged(initial)
                    f.main {
                        assertSame(bitmap, f.pages.displayedPageBitmap(2))
                        assertTrue(landmarkVisible())
                        val geometry = requireNotNull(f.pages.pageGeometry(2))
                        val actual = sourceAtProbe()
                        assertEquals(source.first, actual.first, 2f / geometry.scale)
                        assertEquals(source.second, actual.second, 2f / (geometry.scale * geometry.fullHeight))
                        assertEquals(ViewportState(), f.pose)
                    }
                }
                assertRetainedSource()
                f.recreate(checkpoint)
                f.ready(2)
                f.await("A new view must restore the saved portrait source point in landscape", ::landmarkVisible)
                assertRetainedSource()

                // A failed source image cannot keep numeric fallback pending indefinitely.
                f.main { f.missingImages = setOf(2); f.failedPages = setOf(2) }
                f.recreate(checkpoint)
                f.ready(1)
                f.await("A missing failed checkpoint page must complete the original numeric placement") {
                    !f.pages.isLayoutRequested && !f.pages.isComputingLayout &&
                        abs(-f.child(1).top - initial.second * (f.child(1).height + f.gap())) <= 2f
                }
                f.unchanged(initial)
                f.main { f.missingImages = emptySet(); f.failedPages = emptySet(); f.bind() }
                f.await("Image recovery must leave the completed numeric fallback in place") {
                    !f.pages.isLayoutRequested && !f.pages.isComputingLayout && f.hasChild(1) &&
                        abs(-f.child(1).top - initial.second * (f.child(1).height + f.gap())) <= 2f
                }
                f.unchanged(initial)
                f.main {
                    assertEquals(initial.second * (f.child(1).height + f.gap()), -f.child(1).top.toFloat(), 2f)
                    assertFalse("Recovered ink must not resurrect the discarded visual checkpoint", landmarkVisible())
                }

                // A different explicit target wins even when its revision is unchanged.
                val explicit = 0 to .2f
                f.main { f.requested = explicit; f.saved = explicit }
                f.recreate(checkpoint)
                f.ready(0)
                f.await("An explicit numeric target must reject the stale visual checkpoint") {
                    abs(-f.child(0).top - explicit.second * (f.child(0).height + f.gap())) <= 2f
                }
                f.unchanged(explicit)

                // A newer revision also wins when the numeric pair happens to match the old one.
                f.main { f.requested = initial; f.saved = initial; f.revision++ }
                f.recreate(checkpoint)
                f.ready(1)
                f.await("A newer revision must place its numeric target, not the stale visible source") {
                    abs(-f.child(1).top - initial.second * (f.child(1).height + f.gap())) <= 2f
                }
                f.main { assertFalse("Old following-page ink must not override newer navigation", landmarkVisible()) }
                f.unchanged(initial)
            } finally { f.close() }
        } } finally { bitmap.recycle() }
    }

    @Test fun currentNotesShrinkOnceAfterOwnedPageNavigationWithoutMovingTheAnchor() {
        OwnedReaderObserver.requireOwnedLaunch()
        NotesRoute(longCurrent = true).use { f ->
            f.await("Long current notes must mount at their bounded maximum") {
                f.page() == 1 && f.pane.height > f.route.view.height * .3f
            }
            frames(f.scenario)
            val pageOwner = f.pages
            val noteOwner = f.pane
            val expanded = f.height()
            val initial = f.anchor()
            assertTrue(expanded <= f.rootHeight() * .35f + 1)
            assertEquals(0, f.writes)
            f.main { assertTrue(f.pages.requestFocus()); key(f.pages, KeyEvent.KEYCODE_PAGE_DOWN) }
            f.await("One navigation must shrink current notes after settling") {
                f.page() == 2 && f.navigation() == 1 && f.pane.height < f.route.view.height * .3f
            }
            frames(f.scenario)
            val settled = f.anchor()
            val writes = f.writes
            val compact = f.height()
            assertNotEquals("User navigation must replace the old logical anchor", initial, settled)
            assertEquals("Notes height changes only once for one settled navigation", 1, f.shrinks)
            assertEquals("The expanded floor must remain until actual navigation settles", expanded, f.heightBeforeShrink)
            repeat(3) {
                frames(f.scenario)
                assertEquals(settled, f.anchor()); assertEquals(writes, f.writes)
                assertEquals(compact, f.height()); assertEquals(1, f.navigation()); assertEquals(1, f.shrinks)
                assertSame(pageOwner, f.pages); assertSame(noteOwner, f.pane)
            }
            f.assertFilterClearance()
        }
    }

    @Test fun currentNotesFilterSettlesBeforeReopenWithoutReplacingTheNearEndAnchor() {
        OwnedReaderObserver.requireOwnedLaunch()
        NotesRoute(longCurrent = false).use { f ->
            f.await("Near-end notes and page must mount") { f.pages.pageGeometry(3) != null && f.pane.height > 0 }
            frames(f.scenario)
            val initial = f.anchor()
            val pageOwner = f.pages
            val notesOwner = f.pane
            f.clickFilter("Show all notes")
            f.await("All notes must expand the bounded portrait pane") { f.pane.height > f.route.view.height * .3f }
            assertTrue(f.height() <= f.rootHeight() * .35f + 1)
            var filterTop = 0
            f.main {
                filterTop = f.filter("Show current page notes").top
                nativeTestViews(f.pane).filterIsInstance<RecyclerView>().single().scrollToPosition(4)
            }
            f.await("Last note must actually scroll into view") {
                nativeTestViews(f.pane).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == f.noteTexts.last() }
            }
            f.main { assertEquals("Notes scroll must not move the fixed filter", filterTop, f.filter("Show current page notes").top) }
            f.clickFilter("Show current page notes")
            f.await("Current mode must release All mode's expanded floor") { f.pane.height < f.route.view.height * .3f }
            frames(f.scenario)
            val compact = f.height()
            val probe = f.page()
            val top = f.pageTop(3)
            repeat(3) {
                frames(f.scenario)
                assertEquals(initial, f.anchor()); assertEquals(0, f.writes)
                assertEquals(compact, f.height()); assertEquals(probe, f.page()); assertEquals(top, f.pageTop(3), 1f)
                assertSame(pageOwner, f.pages); assertSame(notesOwner, f.pane)
            }
            f.assertFilterClearance()
            f.recreate()
            f.await("Reopened current notes must restore their compact viewport") {
                f.pane.height == compact && f.pages.pageGeometry(3) != null
            }
            frames(f.scenario)
            assertNotSame(pageOwner, f.pages); assertNotSame(notesOwner, f.pane)
            assertEquals(initial, f.anchor()); assertEquals(0, f.writes)
            assertEquals(top, f.pageTop(3), 1f); assertEquals(probe, f.page()); assertEquals(0, f.navigation())
        }
    }

    private class Pages(val scenario: ActivityScenario<ReaderTestActivity>, var bitmap: Bitmap, val count: Int,
        var aspect: Float, initial: Pair<Int, Float>, private var width: Int, private var height: Int,
        var horizontal: Boolean = false, initialPose: ViewportState = ViewportState()) : AutoCloseable {
        lateinit var pages: NativeReaderPages
        private lateinit var host: FrameLayout
        private var identity = 1L
        var requested = initial
        var saved = initial
        var pose = initialPose
        var revision = 0L
        var active = true
        var writes = 0
        var directions = 0
        var missingImages = emptySet<Int>()
        var failedPages = emptySet<Int>()
        var aspectOverrides = emptyMap<Int, Float>()
        var leadingInset = 0
        var trailingInset = 0
        init { main { activity -> host = FrameLayout(activity); activity.setContentView(host); install() } }
        fun main(block: (ReaderTestActivity) -> Unit) { scenario.onActivity { block(it) } }
        fun bind() = pages.bind(NativeReaderPagesState(identity, count, requested.first, requested.second, pose, revision,
            (0 until count).filterNot { it in missingImages }.associateWith { ReaderPageImage(bitmap) },
            (0 until count).associateWith { aspectOverrides[it] ?: aspect },
            emptyMap(), emptyMap(), failedPages, null, horizontal, active, false, false,
            Color.WHITE, leadingInset, trailingInset, ReaderSelectionToolbarInsets()))
        private fun install(checkpoint: NativeReaderPageCheckpoint? = null) {
            pages = NativeReaderPages(host.context, NativeReaderPagesCallbacks(
                allowed = { active }, visiblePages = { _, _ -> },
                position = { _, page, fraction -> requested = page to fraction; writes++ },
                viewport = { _, value -> pose = value; bind() }, gestureEnd = { saved = requested },
                zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                scrollDirection = { _, _ -> directions++ }, tap = {}, revealControls = { false },
                retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                selectPageText = null, visibleRegions = { _, _ -> }))
            checkpoint?.let(pages::restoreCheckpoint)
            host.addView(pages, FrameLayout.LayoutParams(host.context.readerDp(width), host.context.readerDp(height))); bind()
        }
        fun child(index: Int): View = requireNotNull(pages.findViewHolderForAdapterPosition(index)).itemView
        fun hasChild(index: Int) = pages.findViewHolderForAdapterPosition(index) != null
        fun gap() = pages.context.readerDp(8)
        fun pixels(value: Float) = value * pages.resources.displayMetrics.density
        fun alongOnMain(index: Int): Float = (if (horizontal) child(index).left else child(index).top).toFloat()
        fun crossOnMain() = if (horizontal) pose.centerY else pose.centerX
        fun along(index: Int): Float { var value = 0f; main { value = alongOnMain(index) }; return value }
        fun cross(): Float { var value = 0f; main { value = crossOnMain() }; return value }
        fun ready(index: Int) = await("Native page $index did not mount") { pages.pageGeometry(index) != null && pages.findViewHolderForAdapterPosition(index) != null }
        fun await(message: String, ready: () -> Boolean) = await(scenario, message, ready)
        fun changeModeOnMain(value: Boolean, heightDp: Int) {
            horizontal = value; height = heightDp
            // Route requests its surface layout before bind; the child acquires its new size later.
            pages.layoutParams.height = pages.context.readerDp(heightDp)
            host.requestLayout()
            bind()
        }
        fun resize(w: Int, h: Int) {
            width = w; height = h
            main { pages.layoutParams = FrameLayout.LayoutParams(pages.context.readerDp(w), pages.context.readerDp(h)) }
        }
        fun recreate() = main { pages.dispose(); host.removeView(pages); identity++; requested = saved; install() }
        fun recreate(checkpoint: NativeReaderPageCheckpoint) = main {
            pages.dispose(); host.removeView(pages); requested = saved; install(checkpoint)
        }
        fun unchanged(expected: Pair<Int, Float>) {
            frames(scenario)
            assertEquals(expected, requested); assertEquals(expected, saved); assertEquals(0, writes)
        }
        override fun close() { main { pages.dispose(); host.removeAllViews() } }
    }

    @Test fun openingNotesKeepsTheExplicitlyReachedTerminalSlide() = NotesRoute(
        longCurrent = false, initialNotesVisible = false).use { f ->
        f.main { f.pages.scrollBy(0, f.pages.height * 2) }
        f.await("Final slide is anchored at the actual end of the document") {
            f.page() == 4 && f.pages.canScrollVertically(-1) && !f.pages.canScrollVertically(1) &&
                !f.pages.isLayoutRequested && !f.pages.hasPendingAdapterUpdates()
        }
        var oldInterval = 0
        var terminalHeight = 0
        f.main {
            oldInterval = f.pages.height - f.pages.paddingTop - f.pages.paddingBottom
            terminalHeight = requireNotNull(f.pages.findViewHolderForAdapterPosition(4)).itemView.height
            assertTrue("Old automatic reading probe must precede the terminal slide", oldInterval > terminalHeight * 1.5f)
            val toggle = nativeTestViews(f.route.view).single { it.isShown && it.contentDescription == "Notes" }
            assertTrue(toggle.performClick())
        }
        fun settledAtEnd() = f.pane.isShown && f.page() == 4 && !f.pages.canScrollVertically(1) &&
                !f.pages.isLayoutRequested && !f.pages.hasPendingAdapterUpdates() &&
                f.pages.height - f.pages.paddingTop - f.pages.paddingBottom < oldInterval &&
                nativeTestViews(f.pane).filterIsInstance<TextView>().any { it.isShown && it.text == f.noteTexts[4] }
        f.await("Opening Notes must keep the final slide and its authored note", ::settledAtEnd)
        frames(f.scenario)
        f.main { assertTrue("The final page report must remain settled", settledAtEnd()) }
    }

    /** The real retained document route owns the size policy; this fixture only supplies isolated model data. */
    private class NotesRoute(longCurrent: Boolean, initialNotesVisible: Boolean = true) : AutoCloseable {
        val fixture = ReaderPersistenceTest().Fixture()
        lateinit var scenario: ActivityScenario<ReaderTestActivity>
            private set
        private val bitmap = Bitmap.createBitmap(160, if (longCurrent) 120 else 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        private val count = if (longCurrent) 8 else 5
        private val aspect = if (longCurrent) .75f else 90f / 160f
        private val start = if (longCurrent) 1 else 3
        val noteTexts = (0 until count).map { page ->
            if (longCurrent && page == 1) "Long page 2 note. ".repeat(80) else "Speaker note ${page + 1}: Keep the useful details."
        }
        lateinit var route: NativeReaderDocumentRoute
        private var collector: Job? = null
        private var orientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        private lateinit var anchorField: java.lang.reflect.Field
        private lateinit var originalAnchor: ReadWriteProperty<Any?, Any?>
        var writes = 0
        var shrinks = 0
        var heightBeforeShrink = 0
        val pages get() = read { nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single() }
        val pane get() = read { nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single() }
        init {
          try {
            scenario = launchReaderTestActivity()
            fixture.launch(width = 0)
            fixture.act { model ->
                set(model, "info", ReaderModel::info, DocumentInfo("Notes anchor fixture", "application/test", "PPTX", count, true, "FIXTURE", supportsNotes = true))
                set(model, "readerVisible", ReaderModel::readerVisible, true)
                set(model, "currentTitle", ReaderModel::currentTitle, "Notes anchor fixture")
                set(model, "pageImages", ReaderModel::pageImages, (0 until count).associateWith { ReaderPageImage(bitmap) })
                set(model, "pageAspects", ReaderModel::pageAspects, (0 until count).associateWith { aspect })
                set(model, "notes", ReaderModel::notes, DocumentNotes(noteTexts.mapIndexed { page, text -> DocumentNote(text, "speaker-note", page = page) }))
                set(model, "notesVisible", ReaderModel::notesVisible, initialNotesVisible)
                set(model, "page", ReaderModel::page, start)
                set(model, "anchorPage", ReaderModel::anchorPage, start)
                anchorField = ReaderModel::class.java.getDeclaredField("anchorPage\$delegate").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val original = anchorField.get(model) as ReadWriteProperty<Any?, Any?>
                originalAnchor = original
                anchorField.set(model, object : ReadWriteProperty<Any?, Any?> {
                    override fun getValue(thisRef: Any?, property: KProperty<*>) = original.getValue(thisRef, property)
                    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Any?) {
                        writes++; original.setValue(thisRef, property, value)
                    }
                })
            }
            main { activity -> orientation = activity.requestedOrientation; activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            awaitActivity(scenario, "Portrait fixture orientation") {
                it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            }
            main { install(it) }
            await("Native notes route mount") { pages.pageGeometry(start) != null && pane.isShown == initialNotesVisible }
            frames(scenario)
            main {
                pane.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    if (bottom - top < oldBottom - oldTop) { shrinks++; heightBeforeShrink = oldBottom - oldTop }
                }
            }
          } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
          }
        }
        fun main(block: (ReaderTestActivity) -> Unit) { scenario.onActivity { block(it) } }
        private fun <T> read(block: () -> T): T {
            if (Looper.myLooper() == Looper.getMainLooper()) return block()
            var result: T? = null
            main { result = block() }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
        private fun install(activity: ReaderTestActivity, saved: Bundle? = null) {
            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
            if (saved != null) route.restoreState(saved)
            val d = activity.resources.displayMetrics.density
            activity.setContentView(FrameLayout(activity).apply { addView(route.view, FrameLayout.LayoutParams((320 * d).toInt(), (480 * d).toInt())) })
            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
            route.bind(true)
        }
        fun await(message: String, ready: () -> Boolean) = await(scenario, message, ready)
        fun anchor(): Pair<Int, Float> { var result = 0 to 0f; main { result = fixture.reader.anchorPage to fixture.reader.pageFraction }; return result }
        fun page() = read { fixture.reader.page }
        fun rootHeight() = read { route.view.height }
        fun height(): Int { var height = 0; main { height = pane.height }; return height }
        fun navigation(): Int = read { NativeReaderDocumentRoute::class.java.getDeclaredField("notesNavigation").apply { isAccessible = true }.getInt(route) }
        fun pageTop(index: Int): Float { var top = 0f; main { top = requireNotNull(pages.findViewHolderForAdapterPosition(index)).itemView.top.toFloat() }; return top }
        fun filter(label: String) = nativeTestViews(pane).single { it.contentDescription == label && it.isShown }
        fun clickFilter(label: String) = main { assertTrue(filter(label).performClick()) }
        fun assertFilterClearance() = main {
            val filter = filter("Show all notes")
            val target = filter.context.readerDp(48)
            assertTrue(filter.width >= target && filter.height >= target)
            val filterBounds = requireNotNull(nativeTestBounds(filter))
            val text = nativeTestViews(pane).filterIsInstance<TextView>().first { it.isShown && it.text.toString().startsWith("Speaker note") }
            val textBounds = requireNotNull(nativeTestBounds(text))
            assertTrue("Fixed filter must not cover selectable note text", textBounds.right <= filterBounds.left + 1)
            val paneBounds = requireNotNull(nativeTestBounds(pane))
            assertTrue(textBounds.bottom <= paneBounds.bottom + 1 && textBounds.top >= paneBounds.top - 1)
        }
        fun recreate() = main { activity ->
            val saved = Bundle(); route.saveState(saved)
            collector?.cancel(); route.bind(false); route.dispose(); install(activity, saved)
        }
        override fun close() {
            var failure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
            }
            if (::scenario.isInitialized) attempt { main {
                collector?.cancel(); if (::route.isInitialized) route.dispose(); it.requestedOrientation = orientation
            } }
            if (::anchorField.isInitialized) attempt { fixture.act { anchorField.set(it, originalAnchor) } }
            if (::scenario.isInitialized) attempt { scenario.close() }
            attempt { fixture.close() }
            bitmap.recycle()
            failure?.let { throw it }
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        private fun set(model: ReaderModel, name: String, property: KProperty<*>, value: Any?) {
            val delegate = ReaderModel::class.java.getDeclaredField("${name}\$delegate").apply { isAccessible = true }.get(model) as ReadWriteProperty<Any?, Any?>
            delegate.setValue(model, property, value)
        }
        private fun key(view: View, code: Int) {
            val now = SystemClock.uptimeMillis()
            val window = view.rootView
            assertTrue("Native reader must own actual keyboard focus", view.hasFocus() && window.hasWindowFocus())
            fun event(action: Int) = KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            try { assertTrue("Native reader must handle key $code", window.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN))) }
            finally { window.dispatchKeyEvent(event(KeyEvent.ACTION_UP)) }
        }
        private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String, ready: () -> Boolean) {
            awaitActivity(scenario, message) { ready() }
        }
        private fun awaitActivity(scenario: ActivityScenario<ReaderTestActivity>, message: String, ready: (ReaderTestActivity) -> Boolean) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (true) {
                var done = false
                scenario.onActivity { done = ready(it) }
                if (done) return
                assertTrue(message, SystemClock.uptimeMillis() < end)
                SystemClock.sleep(16)
            }
        }
        private fun frames(scenario: ActivityScenario<ReaderTestActivity>, count: Int = 4) {
            val latch = CountDownLatch(1)
            lateinit var view: View
            lateinit var frame: Runnable
            scenario.onActivity { activity ->
                view = activity.window.decorView
                frame = object : Runnable {
                    var remaining = count
                    override fun run() { if (--remaining == 0) latch.countDown() else view.postOnAnimation(this) }
                }
                view.postOnAnimation(frame)
            }
            try { assertTrue("Owned native reader did not deliver frames", latch.await(5, TimeUnit.SECONDS)) }
            finally { scenario.onActivity { view.removeCallbacks(frame) } }
        }
    }
}
