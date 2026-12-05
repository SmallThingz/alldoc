package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.OverScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.state.ViewportState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import smallthingz.ui.components.NativeMaterialButtonView

class NativePageAnchorGestureTest {
    private enum class SecondFlick { SAME_DIRECTION, REVERSE_DIRECTION, AFTER_SETTLEMENT }
    private data class CoastRebindSample(val rowWasInvalid: Boolean, val splineDelta: Int, val rowDelta: Int?)

    private companion object {
        const val SAMPLE_INTERVAL_MS = 12L
        const val MOVE_COUNT = 6
        const val STROKE_DURATION_MS = (MOVE_COUNT + 1) * SAMPLE_INTERVAL_MS
    }

    private fun dispatchPageFlick(pages: NativeReaderPages, direction: Int, upTime: Long, label: String,
        horizontal: Boolean = false) {
        // Dispatch on the UI thread with identical timestamped velocity samples.
        val downTime = upTime - STROKE_DURATION_MS
        fun send(action: Int, sample: Int, traveledSteps: Int) {
            val distance = direction * traveledSteps * 18f
            val event = MotionEvent.obtain(downTime, downTime + sample * SAMPLE_INTERVAL_MS,
                action, if (horizontal) 120f + distance else 120f, if (horizontal) 160f else 160f + distance, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try {
                assertTrue("$label rejected ${MotionEvent.actionToString(action)}", pages.dispatchTouchEvent(event))
            } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0, 0)
        for (step in 1..MOVE_COUNT) send(MotionEvent.ACTION_MOVE, step, step)
        send(MotionEvent.ACTION_UP, MOVE_COUNT + 1, MOVE_COUNT)
    }

    @Test fun repeatedFitFlickCarriesOnlyLiveSameDirectionMomentum() {
        val bitmap = Bitmap.createBitmap(24, 768, Bitmap.Config.ARGB_8888)
        try {
            val scrollerField = NativeReaderPages::class.java.getDeclaredField("scroller").apply { isAccessible = true }
            val coastingField = NativeReaderPages::class.java.getDeclaredField("coasting").apply { isAccessible = true }
            for (control in SecondFlick.values()) {
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    lateinit var scroller: OverScroller
                    lateinit var initial: NativeReaderPagesState
                    fun coasting() = coastingField.getBoolean(pages)
                    fun pageTop() = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView.top

                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(
                            Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        scroller = scrollerField.get(pages) as OverScroller
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        val count = if (control == SecondFlick.SAME_DIRECTION) 2 else 1
                        initial = NativeReaderPagesState(1, count, 0, .5f, ViewportState(), 0,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 32f), emptyMap(), emptyMap(),
                            emptySet(), null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                        pages.bind(initial)
                    }
                    try {
                        await {
                            var ready = false
                            scenario.onActivity { ready = !pages.isLayoutRequested && pages.pageGeometry(0) != null }
                            ready
                        }
                        var firstUp = 0L
                        var firstReleaseTop = 0
                        var standaloneSpeed = 0f
                        scenario.onActivity {
                            assertTrue("The fixture needs runway in both directions",
                                pages.canScrollVertically(-1) && pages.canScrollVertically(1))
                            firstUp = SystemClock.uptimeMillis()
                            dispatchPageFlick(pages, -1, firstUp, control.name)
                            assertTrue("The reference stroke must start a coast", coasting() && scroller.finalY < 0)
                            standaloneSpeed = scroller.currVelocity
                            firstReleaseTop = pageTop()
                        }

                        var secondReleaseTop = 0
                        var secondCoastDistance = 0
                        val reboundSample = AtomicReference<CoastRebindSample?>()
                        await {
                            var released = false
                            scenario.onActivity {
                                val now = SystemClock.uptimeMillis()
                                if (now - firstUp <= STROKE_DURATION_MS || pageTop() >= firstReleaseTop) return@onActivity
                                val live = coasting() && !scroller.isFinished
                                val afterSettlement = control == SecondFlick.AFTER_SETTLEMENT
                                if (afterSettlement && coasting()) return@onActivity
                                val residualSpeed = scroller.currVelocity
                                if (!afterSettlement) {
                                    assertTrue("$control must interrupt an advancing coast with measurable velocity",
                                        live && scroller.currY > scroller.finalY && residualSpeed > 120f)
                                }
                                val direction = if (control == SecondFlick.REVERSE_DIRECTION) 1 else -1
                                dispatchPageFlick(pages, direction, now, control.name)
                                assertTrue("$control must start its own coast", coasting())
                                secondReleaseTop = pageTop()
                                secondCoastDistance = scroller.finalY
                                assertTrue("$control coast must follow the second stroke", secondCoastDistance * direction > 20)
                                val expectedSpeed = standaloneSpeed +
                                    if (control == SecondFlick.SAME_DIRECTION) residualSpeed else 0f
                                if (control == SecondFlick.SAME_DIRECTION) {
                                    assertTrue("The reference and carry must fit below the velocity cap",
                                        expectedSpeed < ViewConfiguration.get(pages.context).scaledMaximumFlingVelocity)
                                    observeCoastThroughGeometryBind(pages, scroller, initial, reboundSample)
                                }
                                assertEquals("$control second-release speed", expectedSpeed, scroller.currVelocity, 8f)
                                released = true
                            }
                            released
                        }
                        await {
                            var finished = false
                            scenario.onActivity { finished = !coasting() }
                            finished
                        }
                        scenario.onActivity {
                            if (control == SecondFlick.SAME_DIRECTION) {
                                val sample = requireNotNull(reboundSample.get()) { "No coast sample across the geometry bind" }
                                assertTrue("The aspect bind must invalidate the placed row before the coast", sample.rowWasInvalid)
                                assertTrue("The spline must advance across the aspect bind", sample.splineDelta < 0)
                                assertEquals("The visual row must consume the entire invalidated sample",
                                    sample.splineDelta, sample.rowDelta)
                            }
                            val traveled = pageTop() - secondReleaseTop
                            assertTrue("$control coast should move the actual page after release: $traveled vs $secondCoastDistance",
                                abs(traveled - secondCoastDistance) <= 2)
                        }
                    } finally {
                        scenario.onActivity { pages.dispose() }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun fitVerticalCoastMovesARecordedPageWithoutRedrawingEveryFrame() {
        val bitmap = Bitmap.createBitmap(24, 768, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff2458c8.toInt()) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var row: View
                lateinit var retry: NativeMaterialButtonView
                var pagesCreated = false
                var retryFound = false
                val coastField = NativeReaderPages::class.java.getDeclaredField("coasting").apply { isAccessible = true }
                fun coasting() = coastField.getBoolean(pages)
                fun drawnRow(): JSONObject? {
                    val output = StringWriter()
                    pages.dumpPageFrame("", PrintWriter(output))
                    val rows = JSONObject(output.toString().substringAfter('=')).getJSONArray("pages")
                    return (0 until rows.length()).map(rows::getJSONObject)
                        .singleOrNull { it.getInt("page") == 0 }?.getJSONObject("draw")
                }
                var movementSamples = 0
                var awaitingCommits = 0
                var committedMoves = 0
                var reusedMoves = 0
                var sampledPixels = 0
                var live = true
                val samples = JSONArray()
                val discards = linkedMapOf<String, Int>()
                var omitted = 0
                var retryBeforeStroke: Float? = null
                var retryAtRelease: Float? = null
                var stage = "initializing"
                fun append(sample: JSONObject) {
                    if (samples.length() < 16) samples.put(sample) else omitted++
                }
                val listener = object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        if (!live || !coasting() || dx != 0 || dy == 0 ||
                            pages.layoutManager?.findViewByPosition(0) !== row) return
                        val top = row.top
                        val sample = ++movementSamples
                        val evidence = JSONObject().put("sample", sample).put("top", top).put("dy", dy)
                            .put("listenerRetryVisibility", retry.visibility)
                            .put("listenerRetryY", retry.translationY.toDouble())
                        fun discard(reason: String) {
                            discards[reason] = (discards[reason] ?: 0) + 1
                            append(evidence.put("status", "discarded").put("reason", reason))
                        }
                        val beforeRow = drawnRow()
                        if (beforeRow == null) {
                            discard("missing_draw_counter_at_scroll")
                            return
                        }
                        val before = beforeRow.getLong("attempt")
                        val priorSequence = beforeRow.optJSONObject("lastMotionReuseDecision")?.getLong("sequence") ?: 0L
                        evidence.put("beforeAttempt", before).put("beforeDecisionSequence", priorSequence)
                        val observer = pages.viewTreeObserver
                        var drewWindow = false
                        var committed = false
                        var after: Long? = null
                        var decision: JSONObject? = null
                        var countedAsAwaiting = false
                        fun join() {
                            val drawn = after ?: return
                            if (!live || !committed) return
                            if (countedAsAwaiting) awaitingCommits--
                            committedMoves++
                            sampledPixels += abs(dy)
                            // The first advancing frame can still include the drag's queued draw.
                            val reuse = sample > 1 && drawn == before && decision?.optBoolean("skippedRefresh") == true
                            if (reuse) reusedMoves++
                            append(evidence.put("status", "joined").put("observedReuse", reuse))
                        }
                        val draw = ViewTreeObserver.OnDrawListener {
                            if (row.top == top) drewWindow = true
                        }
                        val commit = Runnable {
                            pages.post {
                                committed = true
                                join()
                            }
                        }
                        observer.addOnDrawListener(draw)
                        observer.registerFrameCommitCallback(commit)
                        // Read the CPU count after traversal and before the next coast tick.
                        // The render thread can acknowledge this submitted frame later.
                        pages.postOnAnimation {
                            if (observer.isAlive) observer.removeOnDrawListener(draw)
                            evidence.put("postRetryVisibility", retry.visibility).put("postRetryY", retry.translationY.toDouble())
                            val discarded = when {
                                !live -> "fixture_retired"
                                !coasting() -> "coast_ended_before_readback"
                                pages.layoutManager?.findViewByPosition(0) !== row -> "row_replaced"
                                row.top != top -> "row_moved_before_readback"
                                !drewWindow -> "no_window_draw_at_sampled_top"
                                else -> null
                            }
                            if (discarded != null) {
                                if (observer.isAlive) observer.unregisterFrameCommitCallback(commit)
                                discard(discarded)
                            } else {
                                val afterRow = drawnRow()
                                if (afterRow == null) {
                                    if (observer.isAlive) observer.unregisterFrameCommitCallback(commit)
                                    discard("missing_draw_counter_at_readback")
                                    return@postOnAnimation
                                }
                                after = afterRow.getLong("attempt")
                                val latestDecision = afterRow.optJSONObject("lastMotionReuseDecision")
                                decision = latestDecision?.takeIf {
                                    it.getLong("sequence") == priorSequence + 1 && it.getLong("attemptAtDecision") == before
                                }
                                evidence.put("afterAttempt", after).put("latestDecision", latestDecision ?: JSONObject.NULL)
                                    .put("decisionMatched", decision != null)
                                if (!committed) {
                                    countedAsAwaiting = true
                                    awaitingCommits++
                                }
                                join()
                            }
                        }
                    }
                }
                try {
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(
                            Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        pagesCreated = true
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        pages.bind(NativeReaderPagesState(1, 1, 0, .5f, ViewportState(), 0,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 32f), emptyMap(), emptyMap(),
                            emptySet(), null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets()))
                    }
                    await {
                        var ready = false
                        scenario.onActivity {
                            ready = pages.isHardwareAccelerated && pages.hasWindowFocus() && !pages.isLayoutRequested &&
                                pages.displayedPageBitmap(0) === bitmap && (drawnRow()?.optLong("completedAttempt", 0L) ?: 0L) > 0L
                        }
                        ready
                    }
                    var releaseTop = 0
                    scenario.onActivity {
                        row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        retry = nativeTestViews(row).filterIsInstance<NativeMaterialButtonView>().single()
                        retryFound = true
                        retryBeforeStroke = retry.translationY
                        assertEquals(View.GONE, retry.visibility)
                        pages.addOnScrollListener(listener)
                        dispatchPageFlick(pages, -1, SystemClock.uptimeMillis(), "recorded fit page")
                        assertTrue("The touch stroke must start the real coast", coasting())
                        releaseTop = row.top
                        retryAtRelease = retry.translationY
                    }
                    stage = "awaiting_coast_commits"
                    await {
                        var settled = false
                        scenario.onActivity { settled = !coasting() && awaitingCommits == 0 }
                        settled
                    }
                    stage = "checking_coast_reuse"
                    scenario.onActivity {
                        assertSame(row, pages.layoutManager?.findViewByPosition(0))
                        assertTrue("The same page must visibly advance after release", row.top < releaseTop)
                        assertTrue("Need at least two committed interior coast moves", committedMoves >= 2 && sampledPixels > 0)
                        assertTrue("No committed advancing frame reused an already recorded page draw", reusedMoves > 0)
                        assertEquals(View.GONE, retry.visibility)
                        val releaseY = requireNotNull(retryAtRelease)
                        assertEquals("A hidden Retry must not move during the stroke", requireNotNull(retryBeforeStroke), releaseY, 0f)
                        assertEquals("A hidden Retry must not move during the coast", releaseY, retry.translationY, 0f)
                    }
                    stage = "checking_settled_pixels"
                    val frame = copyOwnedCommittedReaderWindow(scenario, pages, "settled fit page", { it }) {
                        val top = drawnRow()?.optJSONObject("lastCompletedImageDraw")?.optJSONObject("bounds")?.optInt("top")
                        if (coasting() || top != row.top || !pages.hasWindowFocus() ||
                            pages.layoutManager?.findViewByPosition(0) !== row) null else {
                            val at = IntArray(2).also(pages::getLocationInWindow)
                            Rect(at[0], at[1], at[0] + pages.width, at[1] + pages.height)
                        }
                    }
                    try {
                        val pixel = frame.getPixel(frame.width / 2, frame.height / 2)
                        assertTrue("The settled hardware window must show the actual blue raster", Color.blue(pixel) > Color.red(pixel) + 80)
                    } finally { frame.recycle() }
                    stage = "complete"
                } finally {
                    scenario.onActivity {
                        live = false
                        try {
                            val evidence = JSONObject().put("stage", stage)
                                .put("samples", samples).put("omitted", omitted)
                                .put("discards", JSONObject(discards)).put("joined", committedMoves)
                                .put("pendingCommits", awaitingCommits).put("reuse", reusedMoves).put("coastPixels", sampledPixels)
                                .put("retryBeforeStroke", retryBeforeStroke?.toDouble() ?: JSONObject.NULL)
                                .put("retryAtRelease", retryAtRelease?.toDouble() ?: JSONObject.NULL)
                                .put("retryAtReadback", if (retryFound) retry.translationY.toDouble() else JSONObject.NULL)
                            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                                putString("stream", "ALLDOC_FIT_COAST_REUSE $evidence\n")
                            })
                        } finally {
                            if (pagesCreated) {
                                pages.removeOnScrollListener(listener)
                                pages.dispose()
                            }
                        }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test(timeout = 25_000)
    @SdkSuppress(minSdkVersion = 29)
    fun fitVerticalHeldMovesReuseAnUnchangedPageAndRedrawADetailedPage() {
        val upper = Color.rgb(36, 88, 200)
        val lower = Color.rgb(207, 67, 42)
        val detailColor = Color.rgb(98, 45, 154)
        val bitmap = Bitmap.createBitmap(24, 768, Bitmap.Config.ARGB_8888).apply {
            setPixels(IntArray(width * height) { if (it / width < height / 2) upper else lower },
                0, width, 0, 0, width, height)
        }
        val detail = Bitmap.createBitmap(24, 768, Bitmap.Config.ARGB_8888).apply { eraseColor(detailColor) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var initial: NativeReaderPagesState
                lateinit var originalRow: View
                var created = false
                val motion = mutableListOf<Boolean>()
                var visiblePublications = 0
                var downTime: Long? = null
                var pointerY = 245f
                fun send(action: Int, y: Float = pointerY) {
                    val now = SystemClock.uptimeMillis()
                    val began = if (action == MotionEvent.ACTION_DOWN) now.also { downTime = it } else requireNotNull(downTime)
                    val event = MotionEvent.obtain(began, now, action, 120f, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try {
                        assertTrue("Reader rejected ${MotionEvent.actionToString(action)}", pages.dispatchTouchEvent(event))
                        pointerY = y
                    } finally {
                        if (action == MotionEvent.ACTION_CANCEL) downTime = null
                        event.recycle()
                    }
                }
                fun draw(): JSONObject {
                    val output = StringWriter()
                    pages.dumpPageFrame("", PrintWriter(output))
                    return JSONObject(output.toString().substringAfter('=')).getJSONArray("pages").getJSONObject(0).getJSONObject("draw")
                }
                data class Stamp(val bounds: Rect, val rowTop: Int, val boundaryY: Int)
                data class Sample(val stamp: Stamp, val attempt: Long, val publications: Int, val pixel: Int)
                fun capture(label: String, probeY: Int? = null): Sample {
                    lateinit var stamp: Stamp
                    val frame = copyOwnedCommittedReaderWindow(scenario, pages, label, Stamp::bounds) {
                        if (!pages.hasWindowFocus() || pages.isLayoutRequested || pages.hasPendingAdapterUpdates()) null
                        else {
                            assertSame(originalRow, pages.layoutManager?.findViewByPosition(0))
                            assertSame(bitmap, pages.displayedPageBitmap(0))
                            assertEquals(ViewportState(), pages.displayedPagePose(0))
                            val geometry = requireNotNull(pages.pageGeometry(0))
                            val at = IntArray(2).also(pages::getLocationInWindow)
                            val marker = originalRow.top + geometry.itemAt(.5f, geometry.fullHeight / 2f).y.toInt()
                            Stamp(Rect(at[0], at[1], at[0] + pages.width, at[1] + pages.height), originalRow.top, marker)
                                .also { stamp = it }
                        }
                    }
                    return try {
                        val y = probeY ?: (stamp.boundaryY - 12)
                        assertTrue("The color witness must remain in the viewport", y in 1 until frame.height - 1)
                        var sample: Sample? = null
                        scenario.onActivity {
                            assertSame(originalRow, pages.layoutManager?.findViewByPosition(0))
                            assertEquals(stamp.rowTop, originalRow.top)
                            sample = Sample(stamp, draw().getLong("attempt"), visiblePublications, frame.getPixel(frame.width / 2, y))
                        }
                        requireNotNull(sample)
                    } finally { frame.recycle() }
                }
                fun assertColor(expected: Int, actual: Int) {
                    val difference = maxOf(abs(Color.red(expected) - Color.red(actual)),
                        abs(Color.green(expected) - Color.green(actual)), abs(Color.blue(expected) - Color.blue(actual)))
                    assertTrue("Expected authored color ${expected.toUInt().toString(16)}, saw ${actual.toUInt().toString(16)}",
                        difference <= 3)
                }
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val pixelContext = activity.createConfigurationContext(
                            Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { it == 84L }, visiblePages = { id, range ->
                                if (id == 84L && range == 0..0) visiblePublications++
                            }, position = { _, _, _ -> }, viewport = { _, _ -> }, gestureEnd = {},
                            zoomAnimation = { _, active -> motion.add(active) },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        created = true
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        initial = NativeReaderPagesState(84L, 1, 0, .47f, ViewportState(), 0,
                            mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 32f), emptyMap(), emptyMap(), emptySet(),
                            null, false, true, true, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                        pages.bind(initial)
                    }
                    await {
                        var ready = false
                        scenario.onActivity {
                            ready = pages.isHardwareAccelerated && pages.hasWindowFocus() && !pages.isLayoutRequested &&
                                pages.displayedPageBitmap(0) === bitmap && draw().getLong("completedAttempt") > 0
                        }
                        ready
                    }
                    scenario.onActivity {
                        originalRow = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        val top = originalRow.top
                        send(MotionEvent.ACTION_DOWN)
                        send(MotionEvent.ACTION_MOVE, 209f)
                        assertTrue(originalRow.top < top)
                        assertEquals(listOf(true), motion)
                    }
                    val first = capture("first committed held MOVE")
                    assertColor(upper, first.pixel)
                    val fixedProbe = first.stamp.boundaryY - 12
                    var previous = first
                    for (y in listOf(179f, 149f)) {
                        scenario.onActivity { send(MotionEvent.ACTION_MOVE, y); assertEquals(listOf(true), motion) }
                        val moved = capture("advancing held MOVE", fixedProbe)
                        assertEquals(previous.stamp.rowTop - 30, moved.stamp.rowTop)
                        assertEquals("The same ready row must move without another CPU draw", first.attempt, moved.attempt)
                        assertTrue("Visible demand still publishes during held movement", moved.publications > previous.publications)
                        assertColor(lower, moved.pixel)
                        previous = moved
                    }
                    scenario.onActivity {
                        send(MotionEvent.ACTION_CANCEL)
                        assertEquals(listOf(true, false), motion)
                    }
                    val settled = capture("settled after held MOVE cancellation", fixedProbe)
                    assertEquals(previous.stamp.rowTop, settled.stamp.rowTop)
                    assertTrue("The settled diagnostic must record a later CPU draw", settled.attempt > previous.attempt)
                    scenario.onActivity {
                        val bounds = draw().getJSONObject("lastCompletedImageDraw").getJSONObject("bounds")
                        assertEquals(settled.stamp.rowTop, bounds.getInt("top"))
                        pages.bind(initial.copy(details = mapOf(0 to ReaderPageDetail(detail, PageRegion(0f, 0f, 1f, 1f, 24, 768)))))
                        motion.clear()
                    }
                    val detailed = capture("detail published before held MOVE", fixedProbe)
                    assertColor(detailColor, detailed.pixel)
                    scenario.onActivity {
                        send(MotionEvent.ACTION_DOWN, 245f)
                        send(MotionEvent.ACTION_MOVE, 209f)
                        assertEquals(listOf(true), motion)
                    }
                    val detailedMove = capture("detailed held MOVE", fixedProbe)
                    assertTrue(detailedMove.stamp.rowTop < detailed.stamp.rowTop)
                    assertTrue("A detailed row must use the normal redraw path", detailedMove.attempt > detailed.attempt)
                    assertColor(detailColor, detailedMove.pixel)
                } finally {
                    scenario.onActivity {
                        if (created) {
                            try { if (downTime != null) send(MotionEvent.ACTION_CANCEL) } finally { pages.dispose() }
                        }
                    }
                }
            }
        } finally { bitmap.recycle(); detail.recycle() }
    }

    private fun observeCoastThroughGeometryBind(pages: NativeReaderPages, scroller: OverScroller,
        initial: NativeReaderPagesState, result: AtomicReference<CoastRebindSample?>) {
        pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var queued = false

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (queued || dy <= 0 || scroller.isFinished || scroller.currY >= 0) return
                queued = true
                // Enqueue before this advancing coast frame posts the next sample.
                pages.postOnAnimation {
                    pages.removeOnScrollListener(this)
                    val row = pages.findViewHolderForAdapterPosition(0)?.itemView ?: return@postOnAnimation
                    val beforeTop = row.top
                    val beforeY = scroller.currY
                    // Publish an aspect for a distant row, leaving the visible row's extent unchanged.
                    pages.bind(initial.copy(aspects = initial.aspects + (1 to 2f)))
                    val invalid = pages.hasPendingAdapterUpdates() &&
                        pages.getChildAdapterPosition(row) == RecyclerView.NO_POSITION
                    // Traversal has completed by the next callback, which is queued before
                    // the following coast sample. Read the actual row, even if it was rebound.
                    pages.postOnAnimation {
                        val afterTop = pages.findViewHolderForAdapterPosition(0)?.itemView?.top
                        result.set(CoastRebindSample(invalid, scroller.currY - beforeY, afterTop?.minus(beforeTop)))
                    }
                }
            }
        })
    }

    @Test fun zoomedAndHorizontalCoastsDeferTheirFinalStepAcrossAnAspectBind() {
        coastAcrossPendingAspectBind(horizontal = false, detach = false)
        coastAcrossPendingAspectBind(horizontal = true, detach = false)
    }

    @Test fun fitWidthCoastDefersItsFinalStepAcrossAVisibleAspectBind() {
        coastAcrossPendingAspectBind(horizontal = false, detach = false, fitWidthVisibleAspect = true)
    }

    @Test fun detachingRetiresACoastWaitingForItsRow() {
        coastAcrossPendingAspectBind(horizontal = false, detach = true)
    }

    private fun coastAcrossPendingAspectBind(horizontal: Boolean, detach: Boolean,
        fitWidthVisibleAspect: Boolean = false) {
        val bitmap = Bitmap.createBitmap(24, if (horizontal) 24 else 768, Bitmap.Config.ARGB_8888)
        try {
            val pagesClass = NativeReaderPages::class.java
            val scrollerField = pagesClass.getDeclaredField("scroller").apply { isAccessible = true }
            val coastField = pagesClass.getDeclaredField("coast").apply { isAccessible = true }
            val coastingField = pagesClass.getDeclaredField("coasting").apply { isAccessible = true }
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var host: FrameLayout
                lateinit var initial: NativeReaderPagesState
                lateinit var coast: Runnable
                lateinit var scroller: OverScroller
                val motion = mutableListOf<Boolean>()
                var settlements = 0
                fun row() = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                fun origin(row: View) = if (horizontal) row.left else row.top
                var releaseTop = 0
                var sourceYFraction = 0f
                val aspectUpdate = if (fitWidthVisibleAspect) 0 to 40f else 1 to 2f
                val stepX = if (horizontal) -48 else 0
                val stepY = if (horizontal) 0 else -48

                scenario.onActivity { activity ->
                    val context = activity.createConfigurationContext(
                        Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                    pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> }, gestureEnd = { settlements++ },
                        zoomAnimation = { _, active -> motion.add(active) },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    pages.layoutDirection = View.LAYOUT_DIRECTION_LTR
                    host = FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) }
                    activity.setContentView(host)
                    val zoom = if (horizontal || fitWidthVisibleAspect) 1f else 2f
                    initial = NativeReaderPagesState(1, 2, 0, 0f, ViewportState(zoom = zoom), 0,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to if (horizontal) 1f else 32f),
                        emptyMap(), emptyMap(), emptySet(), null, horizontal, true, false, false,
                        Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    pages.bind(initial)
                    scroller = scrollerField.get(pages) as OverScroller
                    coast = coastField.get(pages) as Runnable
                }
                try {
                    await {
                        var ready = false
                        scenario.onActivity {
                            ready = !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && pages.pageGeometry(0) != null
                        }
                        ready
                    }
                    scenario.onActivity {
                        motion.clear()
                        settlements = 0
                        val start = origin(row())
                        dispatchPageFlick(pages, -1, SystemClock.uptimeMillis(), "aspect bind", horizontal)
                        assertTrue("The gesture must start a real coast", coastingField.getBoolean(pages))
                        assertTrue("The gesture must move its placed row", origin(row()) < start)
                        assertEquals(listOf(true), motion)
                        pages.removeCallbacks(coast)

                        // Give the real coast a deterministic terminal sample before traversal can run.
                        scroller.startScroll(0, 0, stepX, stepY, 0)
                        val oldRow = row()
                        val before = origin(oldRow)
                        if (fitWidthVisibleAspect) {
                            val focusY = pages.height / 2f
                            assertTrue("Page 0 must contain the viewport center at release",
                                oldRow.top < focusY && focusY < oldRow.bottom)
                            val geometry = requireNotNull(pages.pageGeometry(0))
                            releaseTop = oldRow.top
                            sourceYFraction = geometry.sourceAt(pages.width / 2f - oldRow.left,
                                focusY - releaseTop).y / geometry.fullHeight
                        }
                        pages.bind(initial.copy(aspects = initial.aspects + aspectUpdate))
                        assertTrue(pages.hasPendingAdapterUpdates())
                        assertEquals(RecyclerView.NO_POSITION, pages.getChildAdapterPosition(oldRow))
                        coast.run()
                        assertEquals(0, scroller.currX)
                        assertEquals(0, scroller.currY)
                        assertFalse("Layout must not consume the terminal sample", scroller.isFinished)
                        assertTrue(coastingField.getBoolean(pages))
                        assertEquals(before, origin(oldRow))
                        assertEquals(listOf(true), motion)
                        assertEquals(0, settlements)

                        if (detach) {
                            host.removeView(pages)
                            assertFalse(pages.isAttachedToWindow)
                            assertFalse(coastingField.getBoolean(pages))
                            assertEquals(listOf(true, false), motion)
                            val afterDetach = settlements
                            coast.run()
                            assertEquals("A stale coast callback must not settle again", afterDetach, settlements)
                            assertEquals(listOf(true, false), motion)
                        } else pages.removeCallbacks(coast)
                    }
                    if (!detach) {
                        await {
                            var ready = false
                            scenario.onActivity {
                                ready = !pages.hasPendingAdapterUpdates() && pages.findViewHolderForAdapterPosition(0) != null
                            }
                            ready
                        }
                        scenario.onActivity {
                            val before = origin(row())
                            if (fitWidthVisibleAspect) {
                                val geometry = requireNotNull(pages.pageGeometry(0))
                                assertEquals(aspectUpdate.second, geometry.fullHeight, 0f)
                                assertTrue("The visible aspect bind must reposition page 0", before < releaseTop)
                                val anchoredY = before + geometry.itemAt(.5f, sourceYFraction * geometry.fullHeight).y
                                assertEquals("The rebound row must preserve the source point before the coast step",
                                    pages.height / 2f, anchoredY, 1f)
                            }
                            coast.run()
                            assertEquals("The valid row must receive the entire deferred step",
                                before + stepX + stepY, origin(row()))
                            assertTrue(scroller.isFinished)
                            assertFalse(coastingField.getBoolean(pages))
                            assertEquals(listOf(true, false), motion)
                        }
                        // Fit presentation may finish with its existing asynchronous slot snap.
                        await {
                            var settled = false
                            scenario.onActivity { settled = settlements == 1 }
                            settled
                        }
                    }
                } finally { scenario.onActivity { pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun fitVerticalDragConsumesMovementAcrossAnAspectBind() {
        val bitmap = Bitmap.createBitmap(24, 768, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var initial: NativeReaderPagesState
                val motion = mutableListOf<Boolean>()
                fun row() = requireNotNull(pages.layoutManager?.findViewByPosition(0))

                scenario.onActivity { activity ->
                    val pixelContext = activity.createConfigurationContext(
                        Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                    pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, active -> motion.add(active) },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                    initial = NativeReaderPagesState(1, 2, 0, .5f, ViewportState(), 0,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 32f), emptyMap(), emptyMap(),
                        emptySet(), null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    pages.bind(initial)
                }
                try {
                    await {
                        var ready = false
                        scenario.onActivity { ready = !pages.hasPendingAdapterUpdates() && pages.pageGeometry(0) != null }
                        ready
                    }
                    scenario.onActivity {
                        val start = row().top
                        val downTime = SystemClock.uptimeMillis() - 4 * SAMPLE_INTERVAL_MS
                        fun send(action: Int, sample: Int, y: Float) {
                            val event = MotionEvent.obtain(downTime, downTime + sample * SAMPLE_INTERVAL_MS,
                                action, 120f, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                            try {
                                assertTrue("Reader rejected ${MotionEvent.actionToString(action)}", pages.dispatchTouchEvent(event))
                            } finally { event.recycle() }
                        }

                        send(MotionEvent.ACTION_DOWN, 0, 240f)
                        try {
                            val slop = android.view.ViewConfiguration.get(pages.context).scaledTouchSlop
                            assertTrue(slop in 2 until 52)
                            send(MotionEvent.ACTION_MOVE, 1, 240f - slop / 2)
                            assertEquals("Below-threshold motion must leave the page still", start, row().top)
                            send(MotionEvent.ACTION_MOVE, 2, 188f)
                            val placed = row()
                            val beforeBindTop = placed.top
                            assertEquals("The admitted row must follow the full 52 px stroke", start - 52, beforeBindTop)
                            assertEquals(listOf(true), motion)

                            // The offscreen aspect changes adapter geometry but gives the visible row no reason to move.
                            pages.bind(initial.copy(aspects = initial.aspects + (1 to 2f)))
                            assertTrue(pages.hasPendingAdapterUpdates())
                            assertEquals(RecyclerView.NO_POSITION, pages.getChildAdapterPosition(placed))

                            // No traversal can intervene between this bind and the next touch sample.
                            send(MotionEvent.ACTION_MOVE, 3, 144f)
                            assertEquals("The finger-down sample must move the row by all 44 px",
                                beforeBindTop - 44, row().top)
                        } finally {
                            send(MotionEvent.ACTION_CANCEL, 4, 144f)
                        }
                        assertEquals("Cancelling the drag must settle the original motion once", listOf(true, false), motion)
                    }
                    // Keep the existing non-fit-vertical threshold across a stationary second contact.
                    scenario.onActivity {
                        pages.bind(initial.copy(identity = 2, horizontal = true, fraction = 0f,
                            aspects = mapOf(0 to 1f, 1 to 1f)))
                    }
                    await {
                        var ready = false
                        scenario.onActivity {
                            ready = !pages.hasPendingAdapterUpdates() && !pages.isLayoutRequested &&
                                pages.pageGeometry(0) != null && pages.canScrollHorizontally(1)
                        }
                        ready
                    }
                    scenario.onActivity {
                        motion.clear()
                        val start = row().left
                        val slop = ViewConfiguration.get(pages.context).scaledTouchSlop
                        val lastStep = slop / 2
                        val firstStep = slop + 1 - lastStep
                        assertTrue(firstStep in 1 until slop && lastStep in 1 until slop)
                        val down = SystemClock.uptimeMillis() - 5 * SAMPLE_INTERVAL_MS
                        fun contact(action: Int, sample: Int, travel: Int, count: Int = 1) {
                            val ids = Array(count) { i -> MotionEvent.PointerProperties().apply {
                                id = i; toolType = MotionEvent.TOOL_TYPE_FINGER
                            } }
                            val points = Array(count) { i -> MotionEvent.PointerCoords().apply {
                                x = 120f - travel; y = 160f + i; pressure = 1f; size = 1f
                            } }
                            val event = MotionEvent.obtain(down, down + sample * SAMPLE_INTERVAL_MS,
                                action, count, ids, points, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                            try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        contact(MotionEvent.ACTION_DOWN, 0, 0)
                        try {
                            contact(MotionEvent.ACTION_MOVE, 1, firstStep)
                            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                            contact(MotionEvent.ACTION_POINTER_DOWN or second, 2, firstStep, 2)
                            contact(MotionEvent.ACTION_POINTER_UP or second, 3, firstStep, 2)
                            assertTrue("Stationary second contact must not start scaling or dragging", motion.isEmpty())
                            assertEquals(start, row().left)
                            contact(MotionEvent.ACTION_MOVE, 4, firstStep + lastStep)
                            assertEquals(listOf(true), motion)
                            assertEquals("Horizontal admission consumes only the last MOVE", start - lastStep, row().left)
                        } finally { contact(MotionEvent.ACTION_CANCEL, 5, firstStep + lastStep) }
                    }
                } finally {
                    scenario.onActivity { pages.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun fitVerticalFlickSettlesAtBothDocumentEdgesWithSplineDistanceRemaining() {
        val bitmap = Bitmap.createBitmap(24, 72, Bitmap.Config.ARGB_8888)
        try {
            val scrollerField = NativeReaderPages::class.java.getDeclaredField("scroller").apply { isAccessible = true }
            val coastingField = NativeReaderPages::class.java.getDeclaredField("coasting").apply { isAccessible = true }
            for (direction in listOf(-1, 1)) launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                lateinit var scroller: OverScroller
                val motionEnds = AtomicInteger()
                val settledOnNextFrame = AtomicReference<Boolean?>()
                var observedEdge = false
                fun coasting() = coastingField.getBoolean(pages)
                fun remainingRunway(): Int {
                    val row = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                    return if (direction > 0) pages.paddingTop - row.top
                    else row.bottom - (pages.height - pages.paddingBottom)
                }

                scenario.onActivity { activity ->
                    val pixelContext = activity.createConfigurationContext(
                        Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                    pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> }, gestureEnd = {},
                        zoomAnimation = { _, active -> if (!active) motionEnds.incrementAndGet() },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    scroller = scrollerField.get(pages) as OverScroller
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                    pages.bind(NativeReaderPagesState(1, 1, 0, 0f, ViewportState(), 0,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 3f), emptyMap(), emptyMap(),
                        emptySet(), null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets()))
                    pages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                            if (observedEdge || dy == 0 || !coasting() || pages.isLayoutRequested ||
                                pages.hasPendingAdapterUpdates() || remainingRunway() != 0) return
                            if (scroller.currY == scroller.finalY) return
                            observedEdge = true
                            // The listener runs inside consumption, before the next coast frame is posted.
                            pages.postOnAnimation {
                                settledOnNextFrame.set(!coasting() && motionEnds.get() == 1)
                            }
                        }
                    })
                }
                try {
                    await {
                        var ready = false
                        scenario.onActivity { ready = !pages.isLayoutRequested && pages.pageGeometry(0) != null }
                        ready
                    }
                    scenario.onActivity {
                        if (direction < 0) pages.scrollBy(0, 720)
                        pages.scrollBy(0, direction * 160)
                        assertEquals("The placed row must start 160 px from the intended boundary", 160, remainingRunway())
                        dispatchPageFlick(pages, direction, SystemClock.uptimeMillis(), "edge $direction")
                        assertTrue("The stroke must start a coast", coasting())
                        val runway = remainingRunway()
                        assertTrue("The finger left runway for the coast", runway > 0)
                        assertTrue("The configured spline must extend beyond the document", scroller.finalY * direction > runway)
                    }
                    await { settledOnNextFrame.get() != null }
                    assertEquals("A reached boundary must release motion before the next frame", true, settledOnNextFrame.get())
                    scenario.onActivity {
                        assertEquals(0, remainingRunway())
                        assertEquals(1, motionEnds.get())
                    }
                } finally {
                    scenario.onActivity { pages.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun diagonalNavigationSettlesNotesOnceAfterPointerRelease() {
        val bitmap = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var pose = ViewportState(zoom = 2f)
                val current = AtomicInteger(-1)
                val settledPage = AtomicInteger(-1)
                val settlements = AtomicInteger()
                fun state() = NativeReaderPagesState(3, 3, 0, .5f, pose, 0,
                    (0..2).associateWith { ReaderPageImage(bitmap) }, (0..2).associateWith { .5f },
                    emptyMap(), emptyMap(), emptySet(), null, false, true, false, false,
                    Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, value -> pose = value; pages.bind(state()) }, gestureEnd = {},
                        zoomAnimation = { _, _ -> }, currentPage = { _, page -> current.set(page) },
                        navigationSettled = { settledPage.set(current.get()); settlements.incrementAndGet() },
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(220, 240)) })
                    pages.bind(state())
                }
                await {
                    var ready = false
                    scenario.onActivity { ready = current.get() == 0 && pages.pageGeometry(0) != null }
                    ready
                }
                assertEquals("Initial placement is not user navigation", 0, settlements.get())
                val down = SystemClock.uptimeMillis()
                var x = 110f
                var y = 120f
                fun send(action: Int) = scenario.onActivity {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                var pressed = false
                try {
                    send(MotionEvent.ACTION_DOWN); pressed = true
                    repeat(10) { x -= 5.6f; y -= 8f; SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE) }
                    assertEquals("Notes must not settle while a pointer is held", 0, settlements.get())
                    SystemClock.sleep(160)
                    send(MotionEvent.ACTION_MOVE); send(MotionEvent.ACTION_UP); pressed = false
                    await { settlements.get() == 1 }
                    assertEquals(1, settledPage.get())
                    SystemClock.sleep(100)
                    assertEquals("One pan must settle exactly once", 1, settlements.get())
                } finally {
                    if (pressed) send(MotionEvent.ACTION_CANCEL)
                    scenario.onActivity { pages.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun zoomedDiagonalDragMovesBothAxesInNormalAndPresentation() {
        for (horizontal in listOf(false, true)) for (xDominant in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888)
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    var pose = ViewportState(zoom = if (horizontal) 3f else 2f)
                    var position = .2f
                    fun state() = NativeReaderPagesState(2, 1, 0, position, pose, 0,
                        mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 1.5f), emptyMap(), emptyMap(), emptySet(),
                        null, horizontal, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    scenario.onActivity { activity ->
                        pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> },
                            position = { _, _, value -> position = value },
                            viewport = { _, value -> pose = value; pages.bind(state()) },
                            gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                            selectPageText = null, visibleRegions = { _, _ -> }))
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        pages.bind(state())
                    }
                    val coastField = NativeReaderPages::class.java.getDeclaredField("coasting").apply { isAccessible = true }
                    data class Observation(val child: String, val viewport: String, val density: Float, val touchSlop: Int,
                        val geometry: String, val pose: ViewportState, val fraction: Float, val coasting: Boolean,
                        val alongRunway: Int?, val crossRunway: Float?)
                    fun observe(): Observation {
                        val child = pages.findViewHolderForAdapterPosition(0)?.itemView
                        val geometry = pages.pageGeometry(0)
                        val corners = geometry?.let { g -> listOf(
                            g.itemAt(g.source.left, g.source.top), g.itemAt(g.source.right, g.source.top),
                            g.itemAt(g.source.left, g.source.bottom), g.itemAt(g.source.right, g.source.bottom)) }
                        val crossRunway = if (child != null && corners != null) {
                            if (horizontal) corners.maxOf { it.y } + child.top - pages.height
                            else corners.maxOf { it.x } + child.left - pages.width
                        } else null
                        return Observation(child?.let { "${it.left},${it.top}..${it.right},${it.bottom}(${it.width}x${it.height})" } ?: "missing",
                            "${pages.width}x${pages.height}; padding=${pages.paddingTop},${pages.paddingBottom}",
                            pages.resources.displayMetrics.density, android.view.ViewConfiguration.get(pages.context).scaledTouchSlop,
                            geometry.toString(), pose, position, coastField.getBoolean(pages),
                            child?.let { if (horizontal) it.right - pages.width else it.bottom - pages.height + pages.paddingBottom },
                            crossRunway)
                    }
                    var phase = "initial layout"
                    var before: Observation? = null
                    var released: Observation? = null
                    var current: Observation? = null
                    var beforeAlong = 0
                    var beforeCross = 0f
                    var releasedAlong = 0
                    var releasedCross = 0f
                    var down = 0L
                    var lastEventTime = 0L
                    var releaseGap = 0L
                    var inputVx = 0f
                    var inputVy = 0f
                    var coastingAfterUp = false
                    val events = mutableListOf<String>()
                    val inputVelocity = VelocityTracker.obtain()
                    val dx = if (xDominant) -80f else -40f
                    val dy = if (xDominant) -40f else -80f
                    fun send(action: Int, fraction: Float) = scenario.onActivity {
                        // Sample the release on this same main-thread dispatch, without another instrumentation round trip.
                        if (action == MotionEvent.ACTION_UP) {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            releasedAlong = if (horizontal) child.left else child.top
                            releasedCross = if (horizontal) pose.centerY else pose.centerX
                            released = observe()
                        }
                        val now = SystemClock.uptimeMillis()
                        if (action == MotionEvent.ACTION_DOWN) down = now
                        if (action == MotionEvent.ACTION_UP) releaseGap = now - lastEventTime
                        val event = MotionEvent.obtain(down, now, action,
                            160f + dx * fraction, 220f + dy * fraction, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                        try {
                            events += "${MotionEvent.actionToString(action)}@$now(dt=${if (lastEventTime == 0L) 0 else now - lastEventTime},x=${event.x},y=${event.y})"
                            lastEventTime = now
                            inputVelocity.addMovement(event)
                            assertTrue("The owned page rejected the gesture", pages.dispatchTouchEvent(event))
                            if (action == MotionEvent.ACTION_UP) {
                                inputVelocity.computeCurrentVelocity(1000, 12000f)
                                inputVx = inputVelocity.xVelocity; inputVy = inputVelocity.yVelocity
                                coastingAfterUp = coastField.getBoolean(pages)
                            }
                        } finally { event.recycle() }
                    }
                    var pressed = false
                    var lastFraction = 0f
                    try {
                        await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(0) != null }; ready }
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            beforeAlong = if (horizontal) child.left else child.top
                            beforeCross = if (horizontal) pose.centerY else pose.centerX
                            before = observe()
                        }
                        phase = "gesture input"
                        pressed = true; send(MotionEvent.ACTION_DOWN, 0f)
                        // Keep the same endpoints while giving both axes a deliberate fling velocity.
                        repeat(8) {
                            SystemClock.sleep(16)
                            lastFraction = (it + 1) / 8f
                            send(MotionEvent.ACTION_MOVE, lastFraction)
                        }
                        send(MotionEvent.ACTION_UP, 1f); pressed = false
                        phase = "input velocity qualification"
                        assertTrue("The emitted gesture must exceed the 180px/s coast gate on both axes",
                            kotlin.math.abs(inputVx) > 180f && kotlin.math.abs(inputVy) > 180f)
                        phase = "two-axis movement"
                        await {
                            var moved = false
                            scenario.onActivity {
                                val child = pages.findViewHolderForAdapterPosition(0)?.itemView
                                val along = child?.let { if (horizontal) it.left else it.top }
                                val cross = if (horizontal) pose.centerY else pose.centerX
                                current = observe()
                                moved = along != null && along < beforeAlong - 5 && cross > beforeCross + .01f
                            }
                            moved
                        }
                        phase = "two-axis coast"
                        await {
                            var coasted = false
                            scenario.onActivity {
                                val child = pages.findViewHolderForAdapterPosition(0)?.itemView
                                val along = child?.let { if (horizontal) it.left else it.top }
                                val cross = if (horizontal) pose.centerY else pose.centerX
                                current = observe()
                                coasted = along != null && along < releasedAlong - 1 && cross > releasedCross + .001f
                            }
                            coasted
                        }
                    } catch (failure: AssertionError) {
                        try { scenario.onActivity { current = observe() } }
                        catch (observationFailure: Throwable) { failure.addSuppressed(observationFailure) }
                        throw AssertionError("$phase; horizontal=$horizontal xDominant=$xDominant; input=($inputVx,$inputVy)px/s " +
                            "moveToUp=${releaseGap}ms coastingAfterUp=$coastingAfterUp; before=$before; released=$released; " +
                            "current=$current; events=$events", failure)
                    } finally {
                        try { if (pressed) send(MotionEvent.ACTION_CANCEL, lastFraction) }
                        finally {
                            try { scenario.onActivity { pages.dispose() } }
                            finally { inputVelocity.recycle() }
                        }
                    }
                }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun zoomedPresentationDragAndCoastStayInsideThePageInLtrAndRtl() {
        for (layoutDirection in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) for (direction in listOf(-1, 1)) {
            val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    var pose = ViewportState(zoom = 3f)
                    var fraction = .5f
                    val moving = AtomicBoolean()
                    val boundaryFailure = AtomicReference<String?>()
                    var observing = false
                    fun state() = NativeReaderPagesState(4, 3, 1, fraction, pose, 0,
                        (0..2).associateWith { ReaderPageImage(bitmap) }, (0..2).associateWith { 1f },
                        emptyMap(), emptyMap(), emptySet(), null, true, true, false, false,
                        Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, value -> fraction = value },
                            viewport = { _, value -> pose = value; pages.bind(state()) }, gestureEnd = {},
                            zoomAnimation = { _, value -> moving.set(value) }, currentPage = { _, _ -> }, navigationSettled = {},
                            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                            readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        pages.layoutDirection = layoutDirection
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        pages.bind(state())
                    }
                    data class Position(val left: Int, val right: Int, val cross: Float)
                    fun position(): Position {
                        var result: Position? = null
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(1)) { "The gesture lost its middle page" }.itemView
                            result = Position(child.left, child.right, pose.centerY)
                        }
                        return requireNotNull(result)
                    }
                    fun assertInside(value: Position) {
                        assertTrue("The leading adjacent slot must stay outside the viewport: $value", value.left <= 1)
                        assertTrue("The trailing adjacent slot must stay outside the viewport: $value", value.right >= 239)
                    }
                    val observer = object : Runnable {
                        override fun run() {
                            if (!observing) return
                            val child = pages.findViewHolderForAdapterPosition(1)?.itemView
                            if (child == null || child.left > 1 || child.right < pages.width - 1) {
                                boundaryFailure.compareAndSet(null, "Middle-page bounds during motion: ${child?.left}..${child?.right}")
                            }
                            pages.postOnAnimation(this)
                        }
                    }
                    var down = SystemClock.uptimeMillis()
                    var x = if (direction < 0) 200f else 40f
                    var y = if (direction < 0) 200f else 120f
                    fun send(action: Int) = scenario.onActivity {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    var pressed = false
                    try {
                        await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(1) != null && !pages.isLayoutRequested }; ready }
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                            val range = child.width - pages.width
                            assertTrue("The fixture must have room for a real two-axis pan", range > 256)
                            val targetLeft = if (direction < 0) -(range - 128) else -128
                            pages.scrollBy(child.left - targetLeft, 0)
                            observing = true
                            pages.postOnAnimation(observer)
                        }
                        val before = position()
                        assertInside(before)
                        down = SystemClock.uptimeMillis()
                        pressed = true; send(MotionEvent.ACTION_DOWN)
                        repeat(12) {
                            x += direction * 10f; y += direction * 5f
                            SystemClock.sleep(16)
                            send(MotionEvent.ACTION_MOVE)
                            assertInside(position())
                        }
                        val released = position()
                        assertTrue("The held drag must move along the page", direction * (released.left - before.left) > 80)
                        assertTrue("The held drag must also move across the page", direction * (before.cross - released.cross) > .04f)
                        send(MotionEvent.ACTION_UP); pressed = false
                        await {
                            val value = position()
                            assertInside(value)
                            direction * (value.left - released.left) > 1 && direction * (released.cross - value.cross) > .001f
                        }
                        await { !moving.get() }
                        val settled = position()
                        assertInside(settled)
                        assertEquals("The coast must reach its page edge", if (direction < 0) 240 else 0,
                            if (direction < 0) settled.right else settled.left)
                        assertNull(boundaryFailure.get(), boundaryFailure.get())

                        // A fresh pointer must immediately reverse at the edge, and cancellation must stop its motion.
                        down = SystemClock.uptimeMillis()
                        pressed = true; send(MotionEvent.ACTION_DOWN)
                        repeat(4) {
                            x -= direction * 8f; y -= direction * 4f
                            SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE)
                        }
                        val reversed = position()
                        assertTrue("An edge cannot retain stale along-axis ownership", direction * (settled.left - reversed.left) > 8)
                        assertTrue("An edge cannot retain stale cross-axis ownership", direction * (reversed.cross - settled.cross) > .005f)
                        send(MotionEvent.ACTION_CANCEL); pressed = false
                        await { !moving.get() }
                        assertInside(position())
                        assertNull(boundaryFailure.get(), boundaryFailure.get())
                    } finally {
                        try { if (pressed) send(MotionEvent.ACTION_CANCEL) }
                        finally { scenario.onActivity { observing = false; pages.removeCallbacks(observer); pages.dispose() } }
                    }
                }
            } finally { bitmap.recycle() }
        }
    }

    private enum class PendingPinchChange { NONE, REVISION, CROP, CROP_RETURN, BEGIN_REVISION, BEGIN_ZOOM, BEGIN_DENIED, BEGIN_DISPOSE, BEGIN_VIEWPORT, SAMPLE_REVISION, SAMPLE_DENIED }

    @Test fun pinchKeepsEveryScaleAndFocusDeltaBeforeLayoutAndRelease() = pendingPinch(PendingPinchChange.NONE)

    @Test fun pendingPinchDoesNotUseAnEarlierPageRevisionOrCrop() {
        pendingPinch(PendingPinchChange.REVISION)
        pendingPinch(PendingPinchChange.CROP)
        pendingPinch(PendingPinchChange.CROP_RETURN)
    }

    @Test fun pinchAdmissionDoesNotSurviveAReentrantRevisionOrZoomCommand() {
        pendingPinch(PendingPinchChange.BEGIN_REVISION)
        pendingPinch(PendingPinchChange.BEGIN_ZOOM)
    }

    @Test fun pinchDoesNotReplayAReboundSampleAfterLayout() = pendingPinch(PendingPinchChange.SAMPLE_REVISION)

    @Test fun pinchDoesNotApplyOrReplayASameOwnerDeniedSample() = pendingPinch(PendingPinchChange.SAMPLE_DENIED)

    @Test fun rejectedPinchBeginBalancesImmediateCancel() =
        pendingPinch(PendingPinchChange.BEGIN_REVISION, MotionEvent.ACTION_CANCEL)

    @Test fun rejectedPinchBeginBalancesImmediateRelease() =
        pendingPinch(PendingPinchChange.BEGIN_REVISION, MotionEvent.ACTION_UP)

    @Test fun rejectedPinchBeginCannotEndItsReplacementZoom() {
        pendingPinch(PendingPinchChange.BEGIN_ZOOM, MotionEvent.ACTION_CANCEL)
        pendingPinch(PendingPinchChange.BEGIN_ZOOM, MotionEvent.ACTION_UP)
    }

    @Test fun deniedPinchBeginBalancesImmediateCancel() =
        pendingPinch(PendingPinchChange.BEGIN_DENIED, MotionEvent.ACTION_CANCEL)

    @Test fun deniedPinchBeginBalancesImmediateRelease() =
        pendingPinch(PendingPinchChange.BEGIN_DENIED, MotionEvent.ACTION_UP)

    @Test fun disposedPinchBeginBalancesBeforeDetach() =
        pendingPinch(PendingPinchChange.BEGIN_DISPOSE, MotionEvent.ACTION_CANCEL)

    @Test fun rejectedPinchBeginPreservesReplacementViewportAndPosition() {
        pendingPinch(PendingPinchChange.BEGIN_VIEWPORT, MotionEvent.ACTION_CANCEL)
        pendingPinch(PendingPinchChange.BEGIN_VIEWPORT, MotionEvent.ACTION_UP)
    }

    private fun pendingPinch(change: PendingPinchChange, immediateEnd: Int? = null) {
        val bitmap = Bitmap.createBitmap(100, 400, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var pose = ViewportState()
                var fraction = 0f
                var revision = 0L
                val crop = RectF(0f, 0f, 1f, 1f)
                var reenteredBegin = false
                val motionNotifications = mutableListOf<Pair<Long, Boolean>>()
                val touchNotifications = mutableListOf<Pair<Long, Boolean>>()
                var disposedInCallback = false
                val replacementViewport = ViewportState(zoom = 2f, centerX = .65f, centerY = .6f)
                val replacementFraction = .25f
                var initialPageHeight = 0
                var armSampleRebind = false
                var sampleRebound = false
                var allowInput = true
                var armSampleDeny = false
                var sampleDenied = false
                val reentrantCase = change in listOf(PendingPinchChange.BEGIN_REVISION, PendingPinchChange.BEGIN_ZOOM,
                    PendingPinchChange.BEGIN_DENIED, PendingPinchChange.BEGIN_DISPOSE, PendingPinchChange.BEGIN_VIEWPORT)
                var pressed = false
                var down = 0L
                var eventTime = 0L
                var radius = 0f
                var focusX = 0f
                var focusY = 0f
                var expectedZoom = 1f
                var anchor: Pair<Float, Float>? = null
                fun state() = NativeReaderPagesState(1, 1, 0, fraction, pose, revision,
                    mapOf(0 to ReaderPageImage(bitmap, crop)), mapOf(0 to 4f), emptyMap(), emptyMap(), emptySet(),
                    null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                fun sourcePoint(): Pair<Float, Float> {
                    val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val point = geometry.sourceAt(focusX - row.left, focusY - row.top)
                    return point.x to point.y / geometry.fullHeight
                }
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == 1L && allowInput }, visiblePages = { _, _ -> },
                        position = { _, _, value -> fraction = value },
                        viewport = { owner, value -> assertEquals(1L, owner); pose = value; pages.bind(state()) },
                        gestureEnd = {}, zoomAnimation = { owner, moving ->
                            motionNotifications += owner to moving
                            if (moving && reentrantCase && !reenteredBegin) {
                                reenteredBegin = true
                                when (change) {
                                    PendingPinchChange.BEGIN_REVISION, PendingPinchChange.BEGIN_VIEWPORT -> {
                                        revision++
                                        if (change == PendingPinchChange.BEGIN_VIEWPORT) {
                                            pose = replacementViewport
                                            fraction = replacementFraction
                                        }
                                        pages.bind(state())
                                    }
                                    PendingPinchChange.BEGIN_DENIED -> allowInput = false
                                    PendingPinchChange.BEGIN_DISPOSE -> { disposedInCallback = true; pages.dispose() }
                                    else -> assertTrue(pages.zoomByStep(1L, inward = true))
                                }
                            }
                        }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> },
                        selectionInteraction = { _, active, owner -> touchNotifications += owner to active },
                        slideGeometryRevision = {
                            if (armSampleDeny) {
                                sampleDenied = true
                                allowInput = false
                            }
                            if (armSampleRebind && !sampleRebound) {
                                sampleRebound = true
                                revision++
                                pages.bind(state())
                            }
                            0L
                        }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                    })
                    pages.bind(state())
                }
                await {
                    var ready = false
                    scenario.onActivity {
                        ready = pages.pageGeometry(0) != null && !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates()
                    }
                    ready
                }
                fun send(action: Int, count: Int, oracle: ScaleGestureDetector? = null, requireHandled: Boolean = true) {
                    val properties = Array(count) { index -> MotionEvent.PointerProperties().apply {
                        id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                        x = focusX + if (index == 0) -radius else radius
                        y = focusY; pressure = 1f; size = 1f
                    } }
                    val event = MotionEvent.obtain(down, eventTime, action, count, properties, coordinates,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try {
                        oracle?.onTouchEvent(event)
                        val handled = pages.dispatchTouchEvent(event)
                        if (requireHandled) assertTrue("The owned page rejected ${MotionEvent.actionToString(action)}", handled)
                    } finally { event.recycle() }
                    eventTime += 16L
                }
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        assertTrue(pages.hasWindowFocus())
                        if (immediateEnd != null && change == PendingPinchChange.BEGIN_ZOOM)
                            assertTrue("Replacement ownership requires enabled real animations",
                                android.animation.ValueAnimator.areAnimatorsEnabled())
                        val config = ViewConfiguration.get(pages.context)
                        val minimum = if (android.os.Build.VERSION.SDK_INT >= 29) config.scaledMinimumScalingSpan.toFloat()
                        else {
                            val id = pages.resources.getIdentifier("config_minScalingSpan", "dimen", "android")
                            check(id != 0)
                            pages.resources.getDimensionPixelSize(id).toFloat()
                        }
                        val initialSpan = maxOf(minimum + 2f, 16f * config.scaledTouchSlop)
                        val finalSpan = initialSpan * 1.8f
                        assertTrue("The configured pinch and centroid drift must fit the real viewport", finalSpan + 48f < pages.width)
                        focusX = pages.width / 2f
                        focusY = pages.height / 2f
                        initialPageHeight = requireNotNull(pages.layoutManager?.findViewByPosition(0)).height
                        radius = initialSpan / 2f
                        down = SystemClock.uptimeMillis()
                        eventTime = down
                        // The independent public detector supplies admission and ratios. It never
                        // writes the application's pose or calls its transform method.
                        val oracle = ScaleGestureDetector(pages.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                                anchor = sourcePoint()
                                return true
                            }
                            override fun onScale(detector: ScaleGestureDetector): Boolean {
                                expectedZoom *= detector.scaleFactor
                                return true
                            }
                        })
                        send(MotionEvent.ACTION_DOWN, 1, oracle)
                        pressed = true
                        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, oracle)
                        var sawInvalidatedMove = false
                        var changedPose: ViewportState? = null
                        var observedReentrantAdmission = false
                        // No await/forced layout between MOVEs: model updates must survive a
                        // traversal taking longer than the16ms event spacing. This is not a benchmark.
                        for (step in 1..10) {
                            val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                            if (pages.hasPendingAdapterUpdates() && pages.getChildAdapterPosition(row) == RecyclerView.NO_POSITION)
                                sawInvalidatedMove = true
                            if (expectedZoom > 1f) { focusX += 1f; focusY += 1f }
                            radius = (initialSpan + (finalSpan - initialSpan) * step / 10f) / 2f
                            send(MotionEvent.ACTION_MOVE, 2, oracle)
                            if (change == PendingPinchChange.SAMPLE_DENIED && pose.zoom > 1f) break
                            if (change == PendingPinchChange.SAMPLE_REVISION && sampleRebound) {
                                assertEquals("Callback-retired input must not change its replacement frame", changedPose, pose)
                                // Keep both fingers down across a normal traversal, then send only
                                // one further10% expansion to expose any rejected-delta replay.
                                break
                            }
                            if (reentrantCase && reenteredBegin) {
                                if (immediateEnd != null) {
                                    val expectedPose = if (change == PendingPinchChange.BEGIN_VIEWPORT) replacementViewport else ViewportState()
                                    assertEquals("Rejected admission must preserve the authoritative viewport", expectedPose, pose)
                                    val expectedNotifications = if (change == PendingPinchChange.BEGIN_ZOOM)
                                        listOf(1L to true, 1L to true) else listOf(1L to true, 1L to false)
                                    assertEquals("Rejection must balance before a possibly denied terminal", expectedNotifications, motionNotifications)
                                    val deniedTerminal = !allowInput || disposedInCallback
                                    if (deniedTerminal) assertEquals("Rejected input must retire the captured touch without another event",
                                        listOf(1L to true, 1L to false), touchNotifications)
                                    // No additional MOVE or restored admission may mask imbalance.
                                    if (immediateEnd == MotionEvent.ACTION_CANCEL)
                                        send(MotionEvent.ACTION_CANCEL, 2, oracle, requireHandled = !deniedTerminal)
                                    else {
                                        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, oracle,
                                            requireHandled = !deniedTerminal)
                                        send(MotionEvent.ACTION_UP, 1, oracle, requireHandled = !deniedTerminal)
                                    }
                                    pressed = false
                                    assertEquals("Release/cancel cannot move a rejected pinch", expectedPose, pose)
                                    assertEquals("Old input must not end a successor or duplicate its own end", expectedNotifications, motionNotifications)
                                    assertEquals("The original touch must retire exactly once", listOf(1L to true, 1L to false), touchNotifications)
                                    if (disposedInCallback) {
                                        (pages.parent as FrameLayout).removeView(pages)
                                        assertFalse(pages.isAttachedToWindow)
                                        assertEquals("Detach after callback disposal cannot send a duplicate end", expectedNotifications, motionNotifications)
                                        assertEquals(listOf(1L to true, 1L to false), touchNotifications)
                                    }
                                    break
                                }
                                if (!observedReentrantAdmission) {
                                    observedReentrantAdmission = true
                                    continue
                                }
                                assertEquals("An invalidated admission cannot start scaling", ViewportState(), pose)
                                // The next MOVE must be a fresh admission (ratio1), not a scale
                                // ratio carried through the callback-retired original admission.
                                send(MotionEvent.ACTION_CANCEL, 2, oracle)
                                pressed = false
                                break
                            }
                            if (change == PendingPinchChange.SAMPLE_DENIED) {
                                assertEquals(expectedZoom, pose.zoom, .0005f)
                            } else if (change == PendingPinchChange.SAMPLE_REVISION) {
                                if (pose.zoom > 1f) {
                                    assertTrue(pages.hasPendingAdapterUpdates())
                                    changedPose = pose
                                    armSampleRebind = true
                                }
                            } else if (change == PendingPinchChange.NONE) {
                                assertEquals("Every admitted ratio must reach the model before layout", expectedZoom, pose.zoom, .0005f)
                            } else if (changedPose != null) {
                                assertEquals("Pending input must not use the earlier page frame", changedPose, pose)
                                if (change == PendingPinchChange.CROP_RETURN) {
                                    // Return to the original values only after one rejected MOVE;
                                    // an observed frame retirement must not become eligible again.
                                    crop.set(0f, 0f, 1f, 1f)
                                    pages.bind(state())
                                }
                            } else if (pose.zoom > 1f) {
                                assertTrue(pages.hasPendingAdapterUpdates())
                                if (change == PendingPinchChange.REVISION) revision++
                                else crop.set(.1f, 0f, .9f, 1f)
                                pages.bind(state())
                                changedPose = pose
                            }
                        }
                        if (change == PendingPinchChange.SAMPLE_DENIED) {
                            assertTrue("First admit a real scaling gesture", pose.zoom > 1f)
                            return@onActivity
                        }
                        if (change == PendingPinchChange.SAMPLE_REVISION) {
                            assertTrue("The established pinch must actually rebind inside a callback", sampleRebound)
                            assertTrue("The rebind must occur before pending layout", pages.hasPendingAdapterUpdates())
                            return@onActivity
                        }
                        if (reentrantCase) {
                            assertTrue("The admission callback must actually rebind the page", reenteredBegin)
                            return@onActivity
                        }
                        assertTrue("The test must actually exercise an invalidated adapter position", sawInvalidatedMove)
                        if (change == PendingPinchChange.NONE) assertTrue(expectedZoom >= 1.5f)
                        else assertNotNull(changedPose)
                        assertTrue("Release must precede the pending layout", pages.hasPendingAdapterUpdates())
                        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, oracle)
                        send(MotionEvent.ACTION_UP, 1, oracle)
                        pressed = false
                        if (change == PendingPinchChange.NONE) assertEquals(expectedZoom, pose.zoom, .0005f)
                        else assertEquals(changedPose, pose)
                    }
                    if (immediateEnd != null && change == PendingPinchChange.BEGIN_VIEWPORT) {
                        await {
                            var ready = false
                            scenario.onActivity {
                                ready = !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                                    pages.displayedPagePose(0) == replacementViewport
                            }
                            ready
                        }
                        scenario.onActivity {
                            val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                            assertEquals("The replacement revision must change actual page geometry",
                                initialPageHeight * 2f, row.height.toFloat(), 2f)
                            assertEquals("The replacement revision must place its requested reading position",
                                replacementFraction, -(row.top - pages.paddingTop).toFloat() / row.height, 2f / row.height)
                            assertEquals(listOf(1L to true, 1L to false), motionNotifications)
                        }
                    }
                    if (immediateEnd != null && change == PendingPinchChange.BEGIN_ZOOM) {
                        // Observe the successor's real endpoint and notification, not a timed sleep
                        // or a test-assigned model pose. Both terminals precede its next frame.
                        await {
                            var settled = false
                            scenario.onActivity {
                                settled = motionNotifications.lastOrNull() == (1L to false) &&
                                    pose.zoom == 1.5f && pages.displayedPagePose(0) == pose &&
                                    !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates()
                            }
                            settled
                        }
                        scenario.onActivity {
                            assertEquals("Only the replacement animation may release refinement suppression",
                                listOf(1L to true, 1L to true, 1L to false), motionNotifications)
                        }
                    }
                    if (change == PendingPinchChange.SAMPLE_REVISION || change == PendingPinchChange.SAMPLE_DENIED) {
                        await {
                            var ready = false
                            scenario.onActivity {
                                ready = !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && pages.displayedPagePose(0) == pose
                            }
                            ready
                        }
                        scenario.onActivity {
                            if (change == PendingPinchChange.SAMPLE_DENIED) {
                                val beforeDenied = pose
                                armSampleDeny = true
                                radius *= 1.1f
                                focusX += 5f
                                focusY += 5f
                                // onTouchEvent admits this MOVE; its live geometry callback
                                // then revokes input without replacing the state/identity.
                                send(MotionEvent.ACTION_MOVE, 2)
                                assertTrue("The live callback must actually revoke admission", sampleDenied)
                                assertEquals("A same-owner denied sample cannot reach normal transform", beforeDenied, pose)
                                armSampleDeny = false
                                allowInput = true
                            }
                            anchor = sourcePoint()
                            expectedZoom = pose.zoom * 1.1f
                            radius *= 1.1f
                            focusX += 5f
                            focusY += 5f
                            send(MotionEvent.ACTION_MOVE, 2)
                            assertEquals("Only the new10% ratio may reach the revised frame", expectedZoom, pose.zoom, .0005f)
                            send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
                            send(MotionEvent.ACTION_UP, 1)
                            pressed = false
                        }
                    }
                    if (change == PendingPinchChange.NONE || change == PendingPinchChange.SAMPLE_REVISION || change == PendingPinchChange.SAMPLE_DENIED) {
                        await {
                            var ready = false
                            scenario.onActivity {
                                ready = !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && pages.displayedPagePose(0) == pose
                            }
                            ready
                        }
                        scenario.onActivity {
                            val expected = requireNotNull(anchor)
                            val actual = sourcePoint()
                            assertEquals("Pending-layout pinch must retain its source x under the moving centroid", expected.first, actual.first, .002f)
                            assertEquals("Pending-layout pinch must retain its source y under the moving centroid", expected.second, actual.second, .002f)
                            assertEquals("Release/layout cannot discard the final scale delta", expectedZoom, pose.zoom, .0005f)
                        }
                    }
                } finally {
                    scenario.onActivity {
                        allowInput = true
                        armSampleDeny = false
                        try { if (pressed) send(MotionEvent.ACTION_CANCEL, 2, requireHandled = !disposedInCallback) }
                        finally { if (!disposedInCallback) pages.dispose() }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun pinchTracksSourcePointDuringPanAndRasterReplacementThenAllowsRestore() {
        val original = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        val refined = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var bitmap = original
                var pose = ViewportState(zoom = 2f)
                var fraction = .2f
                var revision = 0L
                fun state() = NativeReaderPagesState(1, 1, 0, fraction, pose, revision,
                    mapOf(0 to ReaderPageImage(bitmap)), mapOf(0 to 2f), emptyMap(), emptyMap(), emptySet(),
                    null, false, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, _, value -> fraction = value },
                        viewport = { _, value -> pose = value; pages.bind(state()) },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(220, 240)) })
                    pages.bind(state())
                }
                await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(0) != null }; ready }
                val down = SystemClock.uptimeMillis()
                var radius = 35f
                var drift = 0f
                fun send(action: Int, count: Int) = scenario.onActivity {
                    val properties = Array(count) { index -> MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                    val coordinates = Array(count) { index -> MotionEvent.PointerCoords().apply {
                        x = 110f + if (index == 0) -radius else radius
                        y = 120f + drift
                        pressure = 1f; size = 1f
                    } }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties, coordinates,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                fun sourcePoint(): Pair<Float, Float> {
                    val result = AtomicReference<Pair<Float, Float>>()
                    scenario.onActivity {
                        val child = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val point = geometry.sourceAt(110f - child.left, 120f + drift - child.top)
                        result.set(point.x to point.y / geometry.fullHeight)
                    }
                    return result.get()
                }
                var pressed = false
                try {
                    send(MotionEvent.ACTION_DOWN, 1)
                    send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
                    pressed = true
                    repeat(12) { radius = 35f + (it + 1) * 3f; SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2) }
                    val expected = sourcePoint()
                    repeat(20) { index ->
                        if (index == 10) scenario.onActivity { bitmap = refined; pages.bind(state()) }
                        drift += .25f
                        SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, 2)
                        val actual = sourcePoint()
                        assertEquals("Source x follows pinch centroid", expected.first, actual.first, .02f)
                        assertEquals("Source y follows pinch centroid", expected.second, actual.second, .02f)
                    }
                    var zoomedScale = 0f
                    scenario.onActivity { zoomedScale = requireNotNull(pages.pageGeometry(0)).scale }
                    send(MotionEvent.ACTION_CANCEL, 2); pressed = false
                    scenario.onActivity { pose = ViewportState(); fraction = .25f; revision++; pages.bind(state()) }
                    await {
                        var restored = false
                        scenario.onActivity { restored = pages.pageGeometry(0)?.let { it.scale < zoomedScale } == true }
                        restored
                    }
                } finally {
                    if (pressed) send(MotionEvent.ACTION_CANCEL, 2)
                    scenario.onActivity { pages.dispose() }
                }
            }
        } finally { original.recycle(); refined.recycle() }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            assertTrue("Timed out waiting for native page geometry", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(16)
        }
    }
}
