package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageRegion
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class NativePageDetailCompositionTest {
    @Test fun measuredSearchRunsFollowCropAndRotationAndClear() {
        for (horizontal in listOf(false, true)) checkSearchHighlight(horizontal)
    }

    private fun checkSearchHighlight(horizontal: Boolean) {
        val base = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val crop = RectF(.1f, .2f, .9f, .85f)
        val highlight = ReaderPageSearchHighlight(0, listOf(
            TextBox(0, 3, .05f, .3f, .35f, .4f), TextBox(4, 7, .65f, .65f, .95f, .75f)).map { it.searchBounds() })
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var turn = 0
                var shown = false
                fun state() = NativeReaderPagesState(910, 1, 0, 0f, ViewportState(rotation = turn), 0,
                    mapOf(0 to ReaderPageImage(base, crop)), mapOf(0 to .8125f), emptyMap(), emptyMap(), emptySet(),
                    if (shown) highlight else null, horizontal, true, false, false, Color.WHITE, 0, 0,
                    ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> }, viewport = { _, _ -> },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        setBackgroundColor(Color.MAGENTA)
                        addView(pages, FrameLayout.LayoutParams(280, 400))
                    })
                    pages.bind(state())
                }
                for (rotation in 0..3) {
                    scenario.onActivity { turn = rotation; shown = true; pages.bind(state()) }
                    await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(0) != null }; ready }
                    frames(scenario)
                    fun point(x: Float, y: Float): PointF {
                        var result = PointF()
                        scenario.onActivity {
                            val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            val location = IntArray(2); item.getLocationInWindow(location)
                            val geometry = requireNotNull(pages.pageGeometry(0))
                            val local = geometry.itemAt(x, y * geometry.fullHeight)
                            result = PointF(location[0] + local.x, location[1] + local.y)
                        }
                        return result
                    }
                    val measured = listOf(point(.2f, .35f), point(.8f, .7f))
                    val gap = point(.5f, .525f)
                    val clipped = point(.075f, .35f)
                    var beforeGeometry: NativePageGeometry? = null
                    scenario.onActivity {
                        beforeGeometry = pages.pageGeometry(0)
                        val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        assertEquals("Ready, match highlighted", nativeTestStateDescription(item))
                    }
                    val painted = capture(scenario)
                    try {
                        measured.forEach { assertColor(painted, it, Color.rgb(255, 230, 156)) }
                        assertColor(painted, gap, Color.WHITE)
                        val outside = pixel(painted, clipped)
                        scenario.onActivity { shown = false; pages.bind(state()) }
                        frames(scenario)
                        scenario.onActivity {
                            assertEquals("Clearing Find must not move the page", beforeGeometry, pages.pageGeometry(0))
                            val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            assertEquals("Ready", nativeTestStateDescription(item))
                        }
                        val cleared = capture(scenario)
                        try {
                            measured.forEach { assertColor(cleared, it, Color.WHITE) }
                            assertColor(cleared, gap, Color.WHITE)
                            assertColor(cleared, clipped, outside)
                        } finally { cleared.recycle() }
                    } finally { painted.recycle() }
                }
                scenario.onActivity { pages.dispose() }
            }
        } finally { base.recycle() }
    }

    @Test fun pendingSearchRevealSurvivesGeometryUpdateBeforeLayout() {
        checkPendingSearchReveal(replaceWithPageJump = false)
    }

    @Test fun newerPageRequestCancelsPendingSearchReveal() {
        checkPendingSearchReveal(replaceWithPageJump = true)
    }

    @Test fun restoredOffscreenHighlightKeepsReadingAnchorAndPositionPublication() {
        checkPendingSearchReveal(replaceWithPageJump = false, restoreWithoutReveal = true)
    }

    @Test fun manualInputDuringRevealCallbackCancelsRemainingPublication() {
        checkPendingSearchReveal(replaceWithPageJump = false, cancelFromViewport = true)
    }

    @Test fun revealCallbacksCanRequestLayoutWithoutRepeatingTheReveal() {
        checkPendingSearchReveal(replaceWithPageJump = false, requestLayoutFromCallbacks = true)
    }

    @Test fun offCenterFitSearchPublishesCanonicalPoseBeforeInsetRestoration() {
        checkPendingSearchReveal(replaceWithPageJump = false, canonicalFitPose = true)
    }

    private fun checkPendingSearchReveal(replaceWithPageJump: Boolean, restoreWithoutReveal: Boolean = false,
        cancelFromViewport: Boolean = false, requestLayoutFromCallbacks: Boolean = false,
        canonicalFitPose: Boolean = false) {
        val base = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val match = ReaderPageSearchHighlight(2,
            listOf(TextBox(0, 4, if (canonicalFitPose) .52f else .2f, .8f,
                if (canonicalFitPose) .60333334f else .8f, .9f).searchBounds()), 1, reveal = !restoreWithoutReveal)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var page = 0
                var fraction = 0f
                var pose = ViewportState()
                var revision = 0L
                var highlight: ReaderPageSearchHighlight? = null
                var aspects = mapOf(0 to 3f, 1 to 3f, 2 to .5f)
                val images = (0..2).associateWith { ReaderPageImage(base) }
                var geometryReboundBeforeLayout = false
                val geometryPublished = CountDownLatch(1)
                var targetWrites = 0
                var manualAccepted = false
                var staleTargetWrites = 0
                var fineViewportWrites = 0
                var firstFineViewport: ViewportState? = null
                var viewportWrites = 0
                var bottomInset = 100
                var layoutFromViewport = false
                var layoutFromPosition = false
                var positionWrites = 0
                var positionWritesBeforeGeometry = 0
                var positionWritesBeforeManual = 0
                var sourceYBeforeGeometry = 0f
                var sourceYBeforeManual = 0f
                fun state() = NativeReaderPagesState(911, 3, page, fraction, pose, revision,
                    images, aspects, emptyMap(), emptyMap(), emptySet(), highlight,
                    false, true, false, false, Color.WHITE, 40, bottomInset, ReaderSelectionToolbarInsets())
                fun readingSourceY(): Float {
                    val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                    val geometry = requireNotNull(pages.pageGeometry(0))
                    val centerY = pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 2f
                    return geometry.sourceAt(pages.width / 2f - item.left, centerY - item.top).y / geometry.fullHeight
                }
                fun matchInReadingInterval(): Boolean {
                    val item = pages.findViewHolderForAdapterPosition(2)?.itemView ?: return false
                    val geometry = pages.pageGeometry(2) ?: return false
                    val top = geometry.itemAt(.2f, .8f * geometry.fullHeight).y + item.top
                    val bottom = geometry.itemAt(.8f, .9f * geometry.fullHeight).y + item.top
                    return top >= pages.paddingTop && bottom <= pages.height - pages.paddingBottom
                }
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, selected, offset ->
                            page = selected; fraction = offset
                            positionWrites++
                            if (selected == 2) {
                                targetWrites++
                                if (manualAccepted) staleTargetWrites++
                                if (requestLayoutFromCallbacks && !layoutFromPosition) {
                                    layoutFromPosition = true
                                    pages.requestLayout()
                                }
                            }
                        },
                        viewport = { _, value ->
                            viewportWrites++
                            pose = value
                            if (highlight != null && !pages.isLayoutSuppressed && matchInReadingInterval()) {
                                fineViewportWrites++
                                if (firstFineViewport == null) firstFineViewport = value
                                if (requestLayoutFromCallbacks && !layoutFromViewport) {
                                    layoutFromViewport = true
                                    pages.requestLayout()
                                }
                            }
                            if (cancelFromViewport && highlight != null && !manualAccepted &&
                                !pages.isLayoutSuppressed && matchInReadingInterval()) {
                                manualAccepted = true
                                assertTrue(pages.onKeyDown(KeyEvent.KEYCODE_PAGE_UP,
                                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP)))
                            }
                        }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                        currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                        tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                        requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams(280, 400))
                    })
                    pages.bind(state())
                }
                try {
                    await {
                        var ready = false
                        scenario.onActivity { ready = pages.pageGeometry(0) != null && !pages.isLayoutRequested }
                        ready
                    }
                    frames(scenario)
                    scenario.onActivity {
                        if (restoreWithoutReveal) {
                            sourceYBeforeGeometry = readingSourceY()
                            positionWritesBeforeGeometry = positionWrites
                        }
                        pages.suppressLayout(true)
                        if (!restoreWithoutReveal) { page = 2; fraction = 0f; revision++ }
                        highlight = match
                        pages.bind(state())
                        if (replaceWithPageJump) {
                            page = 0; fraction = 0f; revision++
                            pages.bind(state())
                        }
                        // This barrier follows any old posted reveal while layout still has page 0.
                        pages.post {
                            try {
                                if (!replaceWithPageJump) {
                                    geometryReboundBeforeLayout = pages.findViewHolderForAdapterPosition(0) != null &&
                                        pages.findViewHolderForAdapterPosition(2) == null
                                    aspects = aspects + (0 to 4f)
                                    // The callbacks above retain any position already published by the reveal.
                                    pages.bind(state())
                                }
                            } finally {
                                pages.suppressLayout(false)
                                geometryPublished.countDown()
                            }
                        }
                    }
                    assertTrue("The pre-layout geometry barrier did not finish", geometryPublished.await(5, TimeUnit.SECONDS))
                    frames(scenario)
                    await {
                        var settled = false
                        scenario.onActivity {
                            settled = !pages.isLayoutRequested &&
                                !pages.isComputingLayout && pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                        }
                        settled
                    }
                    if (canonicalFitPose) {
                        var published = ViewportState()
                        scenario.onActivity {
                            published = requireNotNull(firstFineViewport)
                            assertEquals("Find must publish its effective fit centre on its first reveal", .5f, published.centerX, 0f)
                            assertEquals("Along-page hit intent is retained", .85f, published.centerY, 0f)
                            assertEquals(published, pose)
                            assertTrue(matchInReadingInterval())
                            // Match the production model rebind before testing the next inset change.
                            pages.bind(state())
                        }
                        frames(scenario)
                        var writesBeforeInset = 0
                        scenario.onActivity {
                            assertEquals(published, pose)
                            assertEquals("A settled source anchor must exist before resize", published,
                                requireNotNull(pages.saveCheckpoint()).viewport)
                            writesBeforeInset = viewportWrites
                            bottomInset = 40
                            pages.bind(state())
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertTrue("Inset change must actually restore and publish the source anchor",
                                viewportWrites > writesBeforeInset)
                            assertEquals("Inset restoration cannot repair a stale stored fit centre", published, pose)
                            assertTrue("The selected hit remains in the reading interval", matchInReadingInterval())
                        }
                    }
                    if (requestLayoutFromCallbacks) {
                        scenario.onActivity {
                            assertTrue(layoutFromViewport && layoutFromPosition)
                            assertEquals("A persistence layout request cannot repeat fine viewport publication", 1, fineViewportWrites)
                            assertEquals("A persistence layout request cannot repeat fine position publication", 1, targetWrites)
                            pages.requestLayout()
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertEquals("A completed reveal must retire before another layout", 1, fineViewportWrites)
                            assertEquals(1, targetWrites)
                        }
                    }
                    scenario.onActivity {
                        if (replaceWithPageJump) {
                            assertEquals("A newer page request cancels the queued search", 0, targetWrites)
                            assertEquals(pages.paddingTop,
                                requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView.top)
                            assertFalse(matchInReadingInterval())
                        } else if (cancelFromViewport) {
                            assertTrue("The fine reveal callback accepted manual navigation", manualAccepted)
                            assertEquals("Cancelled search cannot overwrite the newer manual position", 0, staleTargetWrites)
                            assertTrue("Manual navigation must still publish its own position", positionWrites > 0)
                            assertFalse("The accepted manual input must move away from the match", matchInReadingInterval())
                        } else if (restoreWithoutReveal) {
                            assertTrue(geometryReboundBeforeLayout)
                            assertEquals("Restoring an offscreen match cannot navigate to it", 0, targetWrites)
                            assertFalse(matchInReadingInterval())
                            assertEquals("Restoration must preserve the visible source point through geometry changes",
                                sourceYBeforeGeometry, readingSourceY(), .01f)
                            assertTrue("Ordinary geometry settlement must still publish its reading position",
                                positionWrites > positionWritesBeforeGeometry)
                            positionWritesBeforeManual = positionWrites
                            sourceYBeforeManual = readingSourceY()
                            assertTrue(pages.onKeyDown(KeyEvent.KEYCODE_PAGE_DOWN,
                                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)))
                        } else {
                            assertTrue("The old page geometry changed before target layout", geometryReboundBeforeLayout)
                            assertTrue("The tail match clears the header and reserved bottom area without Next",
                                matchInReadingInterval())
                            assertTrue(pages.onKeyDown(KeyEvent.KEYCODE_PAGE_UP,
                                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP)))
                        }
                    }
                    if (!replaceWithPageJump) {
                        frames(scenario)
                        await {
                            var idle = false
                            scenario.onActivity { idle = pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE }
                            idle
                        }
                        scenario.onActivity {
                            assertFalse("Manual navigation can leave the selected match", matchInReadingInterval())
                            if (restoreWithoutReveal) {
                                assertTrue("Manual navigation must move the visible source", readingSourceY() > sourceYBeforeManual + .1f)
                                assertTrue("Manual navigation must publish its new reading position", positionWrites > positionWritesBeforeManual)
                                assertEquals(0, targetWrites)
                            }
                            pages.bind(state())
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertFalse("Rebinding the same highlight cannot undo manual navigation", matchInReadingInterval())
                        }
                    }
                } finally {
                    scenario.onActivity { pages.suppressLayout(false); pages.dispose() }
                }
            }
        } finally { base.recycle() }
    }

    @Test fun horizontalFindRetainsResolvedOffsetPlacementInLtrAndRtl() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            val base = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    var pose = ViewportState(zoom = 3f)
                    var revision = 0L
                    var highlight: ReaderPageSearchHighlight? = null
                    val images = (0..2).associateWith { ReaderPageImage(base) }
                    fun state() = NativeReaderPagesState(912, 3, 1, 0f, pose, revision,
                        images, (0..2).associateWith { 1f }, emptyMap(), emptyMap(), emptySet(), highlight,
                        true, true, false, false, Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                            densityDpi = 160
                        })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                            viewport = { _, value -> pose = value }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                        pages.layoutDirection = direction
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 320)) })
                        pages.bind(state())
                    }
                    try {
                        await {
                            var ready = false
                            scenario.onActivity { ready = pages.pageGeometry(1) != null && !pages.isLayoutRequested }
                            ready
                        }
                        frames(scenario)
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                            val geometry = requireNotNull(pages.pageGeometry(1))
                            val center = geometry.itemAt(.45f, .5f * geometry.fullHeight).x
                            val offset = (center - pages.width / 2f).roundToInt()
                            assertTrue(offset > 0 && offset < child.width - pages.width)
                            // The existing LayoutManager defines the resolved start/end offset contract.
                            (pages.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                                .scrollToPositionWithOffset(1, -offset)
                        }
                        frames(scenario)
                        var expectedLeft = 0
                        var expectedRight = 0
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                            expectedLeft = child.left; expectedRight = child.right
                            revision++
                            pages.bind(state())
                        }
                        frames(scenario)
                        scenario.onActivity {
                            assertNotEquals("Find must move beyond the coarse page anchor", expectedLeft,
                                requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView.left)
                            highlight = ReaderPageSearchHighlight(1,
                                listOf(TextBox(0, 4, .43f, .46f, .47f, .54f).searchBounds()), 1)
                            pages.bind(state())
                        }
                        frames(scenario)
                        await {
                            var ready = false
                            scenario.onActivity { ready = !pages.isLayoutRequested && !pages.isComputingLayout }
                            ready
                        }
                        scenario.onActivity {
                            val child = requireNotNull(pages.findViewHolderForAdapterPosition(1)).itemView
                            assertEquals("Find must retain the resolved horizontal anchor", expectedLeft, child.left)
                            assertEquals(expectedRight, child.right)
                            val geometry = requireNotNull(pages.pageGeometry(1))
                            val start = geometry.itemAt(.43f, .46f * geometry.fullHeight)
                            val end = geometry.itemAt(.47f, .54f * geometry.fullHeight)
                            assertTrue(start.x + child.left >= 0f && end.x + child.left <= pages.width)
                            assertTrue(start.y + child.top >= 0f && end.y + child.top <= pages.height)
                        }
                    } finally { scenario.onActivity { pages.dispose() } }
                }
            } finally { base.recycle() }
        }
    }

    @Test fun transparentDetailReplacesBaseAcrossCropAndQuarterTurns() {
        for (horizontal in listOf(false, true)) checkDetail(horizontal)
    }

    private fun checkDetail(horizontal: Boolean) {
        val base = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(0x80000000.toInt()) }
        val patch = Bitmap.createBitmap(360, 520, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0x80000000.toInt())
            Canvas(this).drawRect(220f, 320f, 260f, 360f, Paint().apply { color = Color.RED })
            for (y in 420 until 460) for (x in 140 until 180) setPixel(x, y, Color.TRANSPARENT)
        }
        val crop = RectF(.1f, .2f, .9f, .85f)
        val region = PageRegion(.2f, .1f, .65f, .75f, patch.width, patch.height)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                var turn = 0
                var shown = false
                fun paper() = if (turn % 2 == 0) Color.WHITE else 0xffd0c0a0.toInt()
                fun state() = NativeReaderPagesState(906, 1, 0, 0f, ViewportState(rotation = turn), 0,
                    mapOf(0 to ReaderPageImage(base, crop)), mapOf(0 to .8125f),
                    if (shown) mapOf(0 to ReaderPageDetail(patch, region)) else emptyMap(),
                    emptyMap(), emptySet(), null, horizontal, true, false, false, paper(), 0, 0,
                    ReaderSelectionToolbarInsets())
                scenario.onActivity { activity ->
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> }, position = { _, _, _ -> }, viewport = { _, _ -> },
                        gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                        scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                        readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        setBackgroundColor(Color.MAGENTA)
                        addView(pages, FrameLayout.LayoutParams(280, 400))
                    })
                    pages.bind(state())
                }
                for (rotation in 0..3) {
                    scenario.onActivity { turn = rotation; shown = false; pages.bind(state()) }
                    await { var ready = false; scenario.onActivity { ready = pages.pageGeometry(0) != null }; ready }
                    frames(scenario)
                    fun point(x: Float, y: Float): PointF {
                        var result = PointF()
                        scenario.onActivity {
                            val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                            val location = IntArray(2); item.getLocationInWindow(location)
                            val geometry = requireNotNull(pages.pageGeometry(0))
                            val local = geometry.itemAt(x, y * geometry.fullHeight)
                            result = PointF(location[0] + local.x, location[1] + local.y)
                        }
                        return result
                    }
                    val half = point(.35f, .35f)
                    val clear = point(.4f, .65f)
                    val marker = point(.5f, .525f)
                    val outside = listOf(point(.15f, .5f), point(.8f, .5f))
                    val clipped = point(.35f, .18f)
                    val background = paper()
                    val once = Color.rgb(Color.red(background) * 127 / 255,
                        Color.green(background) * 127 / 255, Color.blue(background) * 127 / 255)
                    var beforeGeometry: NativePageGeometry? = null
                    var beforeBounds: Rect? = null
                    scenario.onActivity {
                        beforeGeometry = pages.pageGeometry(0)
                        val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val location = IntArray(2); item.getLocationInWindow(location)
                        beforeBounds = Rect(location[0], location[1], location[0] + item.width, location[1] + item.height)
                    }
                    val before = capture(scenario)
                    try {
                        (listOf(half, clear, marker) + outside).forEach { assertColor(before, it, once) }
                        val clippedBefore = pixel(before, clipped)
                        scenario.onActivity { shown = true; pages.bind(state()) }
                        await {
                            val image = capture(scenario)
                            try { pixel(image, marker) == Color.RED } finally { image.recycle() }
                        }
                        val after = capture(scenario)
                        try {
                            scenario.onActivity {
                                assertEquals("Detail replacement must not move the source transform", beforeGeometry, pages.pageGeometry(0))
                                val item = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                                val location = IntArray(2); item.getLocationInWindow(location)
                                assertEquals("Detail replacement must not move the page", beforeBounds,
                                    Rect(location[0], location[1], location[0] + item.width, location[1] + item.height))
                            }
                            assertColor(after, half, once)
                            assertColor(after, clear, background)
                            assertColor(after, marker, Color.RED)
                            outside.forEach { assertColor(after, it, once) }
                            assertColor(after, clipped, clippedBefore)
                        } finally { after.recycle() }
                    } finally { before.recycle() }
                }
                scenario.onActivity { pages.dispose() }
            }
        } finally { patch.recycle(); base.recycle() }
    }

    private fun capture(scenario: ActivityScenario<ReaderTestActivity>): Bitmap {
        var output: Bitmap? = null
        val ready = CountDownLatch(1)
        val status = AtomicInteger(-1)
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            output = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(activity.window, Rect(0, 0, decor.width, decor.height), requireNotNull(output),
                { status.set(it); ready.countDown() }, Handler(Looper.getMainLooper()))
        }
        assertTrue("PixelCopy timed out", ready.await(5, TimeUnit.SECONDS))
        assertEquals(PixelCopy.SUCCESS, status.get())
        return requireNotNull(output)
    }

    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val ready = CountDownLatch(1)
        lateinit var decor: android.view.View
        val callback = object : Runnable {
            var count = 0
            override fun run() { if (++count == 3) ready.countDown() else decor.postOnAnimation(this) }
        }
        scenario.onActivity { decor = it.window.decorView; decor.postOnAnimation(callback) }
        try { assertTrue("Reader did not deliver frames", ready.await(5, TimeUnit.SECONDS)) }
        finally { scenario.onActivity { decor.removeCallbacks(callback) } }
    }

    private fun pixel(image: Bitmap, point: PointF): Int {
        val x = point.x.roundToInt(); val y = point.y.roundToInt()
        assertTrue("Probe outside window: $point", x in 0 until image.width && y in 0 until image.height)
        return image.getPixel(x, y)
    }
    private fun assertColor(image: Bitmap, point: PointF, expected: Int) {
        val actual = pixel(image, point)
        assertTrue("Expected $expected at $point, got $actual", kotlin.math.abs(Color.red(actual) - Color.red(expected)) <= 2 &&
            kotlin.math.abs(Color.green(actual) - Color.green(expected)) <= 2 &&
            kotlin.math.abs(Color.blue(actual) - Color.blue(expected)) <= 2)
    }
    private fun await(condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!condition()) { assertTrue("Timed out waiting for native page", SystemClock.uptimeMillis() < end); SystemClock.sleep(16) }
    }
}
