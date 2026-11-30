package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.KeyCharacterMap
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeViewportRestoreTest {
    @Test fun pendingLegacyRestoreYieldsToUserInputAndKeepsTrackingScroll() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            for (action in listOf("Zoom in", "Double tap", "Cross-axis drag", "Scroll", "Keyboard", "No-op zoom", "Resize only")) {
                val pose = AtomicReference(ViewportState(zoom = when (action) {
                    "No-op zoom" -> ViewportState.MAX_ZOOM
                    "Keyboard" -> 1.5f
                    else -> 3f
                }, centerY = .8f))
                val position = AtomicReference(0 to -1f)
                val positions = AtomicInteger()
                val finishes = AtomicInteger()
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    lateinit var state: NativeReaderPagesState
                    lateinit var activity: ReaderTestActivity
                    var task = 0
                    fun await(condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 5000
                        while (!condition()) {
                            check(SystemClock.uptimeMillis() < deadline) {
                                "$action: position=${position.get()}, pose=${pose.get()}, finishes=${finishes.get()}"
                            }
                            SystemClock.sleep(16)
                        }
                    }
                    scenario.onActivity { owner ->
                        activity = owner
                        owner.verifyTestDisplay()
                        task = owner.taskId
                        pages = NativeReaderPages(owner, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> },
                            position = { _, page, fraction -> position.set(page to fraction); positions.incrementAndGet() },
                            viewport = { _, value -> pose.set(value) }, gestureEnd = { finishes.incrementAndGet() },
                            zoomAnimation = { _, _ -> }, currentPage = { _, _ -> }, navigationSettled = {},
                            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                            readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                        ))
                        state = NativeReaderPagesState(identity = 1L, count = 4, page = 0, fraction = -1f,
                            viewport = pose.get(), positionRevision = 0L, images = emptyMap(),
                            aspects = (0..3).associateWith { 1f }, details = emptyMap(), text = emptyMap(),
                            failedPages = if (action == "Keyboard") setOf(0) else emptySet(), searchHighlight = null,
                            horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
                            paper = Color.WHITE, leadingInset = 0, trailingInset = 0,
                            selectionInsets = ReaderSelectionToolbarInsets())
                        val density = owner.resources.displayMetrics.density
                        owner.setContentView(FrameLayout(owner).apply {
                            addView(pages, FrameLayout.LayoutParams((240 * density + .5f).toInt(), (240 * density + .5f).toInt()))
                        })
                        pages.bind(state)
                    }
                    fun image() {
                        state = state.copy(viewport = pose.get(), images = (0..3).associateWith { ReaderPageImage(bitmap) })
                        pages.bind(state)
                    }
                    fun touch(dx: Float = 0f, dy: Float = 0f) {
                        var x = 0f
                        var y = 0f
                        scenario.onActivity {
                            val location = IntArray(2).also(pages::getLocationInWindow)
                            x = location[0] + pages.width / 2f
                            y = location[1] + pages.height / 2f
                        }
                        val down = SystemClock.uptimeMillis()
                        fun send(kind: Int, fraction: Float) {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind,
                                x + dx * fraction, y + dy * fraction, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                            try {
                                instrumentation.runOnMainSync {
                                    activity.verifyTestDisplay()
                                    check(!activity.isFinishing && !activity.isDestroyed && activity.taskId == task && activity.window.decorView.isShown)
                                    assertTrue("Owned reader rejected touch", activity.dispatchTouchEvent(event))
                                }
                            } finally { event.recycle() }
                        }
                        send(MotionEvent.ACTION_DOWN, 0f)
                        if (dx != 0f || dy != 0f) repeat(8) { step ->
                            SystemClock.sleep(16)
                            send(MotionEvent.ACTION_MOVE, (step + 1) / 8f)
                        }
                        send(MotionEvent.ACTION_UP, 1f)
                    }
                    fun key(code: Int, requireConsumed: Boolean = true) {
                        scenario.onActivity { owner ->
                            owner.verifyTestDisplay()
                            val decor = owner.window.decorView
                            assertTrue("Owned reader window must be attached and focused", decor.isAttachedToWindow && decor.hasWindowFocus())
                            val down = SystemClock.uptimeMillis()
                            for (kind in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                                val event = KeyEvent(down, SystemClock.uptimeMillis(), kind, code, 0, 0,
                                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                                val consumed = decor.dispatchKeyEvent(event)
                                if (kind == KeyEvent.ACTION_DOWN && requireConsumed) assertTrue("Owned reader rejected key $code", consumed)
                            }
                        }
                    }
                    instrumentation.waitForIdleSync()
                    await { var ready = false; scenario.onActivity { ready = pages.width > 0 && pages.height > 0 }; ready }
                    assertEquals("Missing bitmap must leave legacy restore pending", 0, positions.get())
                    when (action) {
                        "Double tap" -> { touch(); SystemClock.sleep(80); touch() }
                        "Cross-axis drag" -> touch(dx = 80f)
                        "Keyboard" -> {
                            key(KeyEvent.KEYCODE_TAB, requireConsumed = false)
                            await {
                                var focused = false
                                scenario.onActivity {
                                    val retry = nativeTestViews(pages).firstOrNull { view ->
                                        view.isShown && view.isEnabled && view.isFocusable &&
                                            (view.contentDescription?.toString()?.contains("Retry", ignoreCase = true) == true ||
                                                (view as? android.widget.TextView)?.text?.toString() == "Retry")
                                    }
                                    if (retry != null) {
                                        if (!retry.hasFocus()) retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null)
                                        focused = retry.hasFocus()
                                    }
                                }
                                focused
                            }
                            assertEquals("Focusing Retry must leave legacy restore pending", 0, positions.get())
                            key(KeyEvent.KEYCODE_PAGE_DOWN)
                        }
                        "Resize only" -> scenario.onActivity { owner ->
                            val density = owner.resources.displayMetrics.density
                            pages.layoutParams = pages.layoutParams.apply {
                                width = (260 * density + .5f).toInt()
                                height = (200 * density + .5f).toInt()
                            }
                        }
                        "Scroll" -> scenario.onActivity {
                            assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                        }
                        else -> scenario.onActivity { assertTrue(requireNotNull(nativeTestAction(pages, "Zoom in"))()) }
                    }
                    if (action == "Resize only") {
                        instrumentation.waitForIdleSync()
                        assertEquals("Resize must leave legacy restore pending", 0, positions.get())
                        scenario.onActivity { image() }
                    }
                    if (action == "No-op zoom") {
                        await { finishes.get() > 0 }
                        assertEquals("A zoom at its limit must not discard legacy restore", 0, positions.get())
                        scenario.onActivity { image() }
                    }
                    await { finishes.get() > 0 && position.get().second >= 0f }
                    if (action == "Resize only" || action == "No-op zoom") {
                        assertTrue("Untouched legacy focal position must be restored", position.get().second > .4f)
                    }
                    val before = position.get()
                    val beforeFinish = finishes.get()
                    var height = 0
                    scenario.onActivity { height = pages.height }
                    touch(dy = -height * .45f)
                    await {
                        val after = position.get()
                        finishes.get() > beforeFinish &&
                            (after.first > before.first || after.first == before.first && after.second > before.second + .01f)
                    }
                    val moved = position.get()
                    scenario.onActivity { image() }
                    instrumentation.waitForIdleSync()
                    assertEquals("A late bitmap must not restore over explicit input", moved, position.get())
                    scenario.onActivity { pages.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun positiveRestoreUsesLateAspectBeforePixelsAndYieldsToNewNavigation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = Bitmap.createBitmap(32, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            for (case in listOf("Late aspect", "RTL resize", "Known aspect", "New zero revision", "Scroll input")) {
                launchReaderTestActivity().use { scenario ->
                    lateinit var pages: NativeReaderPages
                    lateinit var state: NativeReaderPagesState
                    lateinit var manager: LinearLayoutManager
                    val positions = AtomicInteger()
                    val savedFraction = .4f
                    scenario.onActivity { owner ->
                        owner.verifyTestDisplay()
                        pages = NativeReaderPages(owner, NativeReaderPagesCallbacks(
                            allowed = { true }, visiblePages = { _, _ -> },
                            position = { _, page, fraction ->
                                state = state.copy(page = page, fraction = fraction); positions.incrementAndGet()
                            },
                            viewport = { _, value -> state = state.copy(viewport = value) },
                            gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                            navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {},
                            revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                        ))
                        if (case == "RTL resize") pages.layoutDirection = View.LAYOUT_DIRECTION_RTL
                        state = NativeReaderPagesState(identity = 17L, count = 4, page = 1, fraction = savedFraction,
                            viewport = ViewportState(), positionRevision = 0L, images = emptyMap(),
                            aspects = if (case == "Known aspect") mapOf(1 to 3f) else emptyMap(),
                            details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                            horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
                            paper = Color.WHITE, leadingInset = owner.readerDp(16), trailingInset = owner.readerDp(16),
                            selectionInsets = ReaderSelectionToolbarInsets())
                        owner.setContentView(FrameLayout(owner).apply {
                            addView(pages, FrameLayout.LayoutParams(owner.readerDp(240), owner.readerDp(240)))
                        })
                        manager = pages.layoutManager as LinearLayoutManager
                        pages.bind(state)
                    }
                    fun settle() {
                        val frames = AtomicInteger()
                        scenario.onActivity { pages.postOnAnimation { pages.postOnAnimation { frames.set(2) } } }
                        val deadline = SystemClock.uptimeMillis() + 5000
                        while (true) {
                            var settled = false
                            scenario.onActivity {
                                settled = frames.get() == 2 && pages.width > 0 && pages.height > 0 && pages.childCount > 0 &&
                                    !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                                    pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                            }
                            if (settled) return
                            check(SystemClock.uptimeMillis() < deadline) { "$case: page layout did not settle" }
                            SystemClock.sleep(16)
                        }
                    }
                    fun slot(index: Int): Rect {
                        val child = requireNotNull(manager.findViewByPosition(index)) { "$case: page $index is not laid out" }
                        return Rect().also { manager.getDecoratedBoundsWithMargins(child, it) }
                    }
                    fun assertSavedPlacement() {
                        val child = requireNotNull(manager.findViewByPosition(1))
                        assertEquals("$case: actual aspect must size the page before its bitmap", pages.width * 3f, child.height.toFloat(), 1f)
                        val bounds = slot(1)
                        assertEquals("$case: saved fraction must use the real laid-out slot", savedFraction * bounds.height(),
                            (pages.paddingTop - bounds.top).toFloat(), 1f)
                        assertEquals("$case: target must remain the leading page", 1, manager.findFirstVisibleItemPosition())
                    }
                    try {
                        settle() // Any laid-out placeholder is enough; a pending target need not be visible yet.
                        scenario.onActivity {
                            assertTrue(state.images.isEmpty())
                            assertTrue(pages.getChildAt(0).height > 0)
                            if (case == "Known aspect") assertSavedPlacement()
                            if (case == "RTL resize") pages.layoutParams = pages.layoutParams.apply {
                                width = pages.context.readerDp(260); height = pages.context.readerDp(200)
                            }
                            if (case == "New zero revision") {
                                state = state.copy(page = 2, fraction = 0f, positionRevision = 1L)
                                pages.bind(state)
                            }
                            if (case == "Scroll input") {
                                assertTrue("Owned reader rejected scroll", pages.performAccessibilityAction(
                                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                            }
                        }
                        settle()
                        var retainedIndex = 1
                        var retainedBeforeAspect: Rect? = null
                        scenario.onActivity {
                            if (case == "RTL resize") {
                                assertEquals("Requested width must be laid out before metadata", pages.context.readerDp(260), pages.width)
                                assertEquals("Requested height must be laid out before metadata", pages.context.readerDp(200), pages.height)
                                assertEquals(View.LAYOUT_DIRECTION_RTL, pages.layoutDirection)
                            }
                            if (case == "New zero revision") {
                                retainedIndex = 2
                                assertEquals("Zero fraction must navigate before aspect arrives", pages.paddingTop, slot(2).top)
                                retainedBeforeAspect = slot(2)
                            } else if (case == "Scroll input") {
                                assertTrue("Accepted scroll must publish the newer position", positions.get() > 0)
                                retainedIndex = manager.findFirstVisibleItemPosition()
                                assertEquals("Scroll starts from the displayed placeholder, not the pending target", 0, retainedIndex)
                                retainedBeforeAspect = slot(retainedIndex)
                            }
                            // Metadata arrives independently; pixels are deliberately still absent.
                            state = state.copy(aspects = mapOf(1 to 3f))
                            pages.bind(state)
                        }
                        settle()
                        lateinit var beforePixels: Rect
                        scenario.onActivity {
                            assertTrue("Aspect-only publication must not require a bitmap", state.images.isEmpty())
                            if (retainedBeforeAspect == null) assertSavedPlacement()
                            else assertEquals("Late aspect must not reinstate superseded navigation", retainedBeforeAspect, slot(retainedIndex))
                            beforePixels = slot(retainedIndex)
                            state = state.copy(images = mapOf(1 to ReaderPageImage(bitmap)))
                            pages.bind(state)
                        }
                        settle()
                        scenario.onActivity {
                            assertSame(manager, pages.layoutManager)
                            assertEquals("Pixels must not cause a second restore", beforePixels, slot(retainedIndex))
                        }
                    } finally { scenario.onActivity { pages.dispose() } }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun distantPendingRestoreKeepsCallbackDemandAndRetryRespectsNewerInput() {
        val bitmap = Bitmap.createBitmap(32, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            for (outcome in listOf("Ready", "Retry", "Navigate before retry completes")) {
                launchReaderTestActivity().use { scenario ->
                    val target = 100
                    val owner = 71L
                    val revision = 0L
                    val savedFraction = .4f
                    lateinit var pages: NativeReaderPages
                    lateinit var state: NativeReaderPagesState
                    lateinit var manager: LinearLayoutManager
                    lateinit var publish: Runnable
                    lateinit var afterLayout: Runnable
                    lateinit var publishPixels: Runnable
                    var pagesCreated = false
                    var publishersReady = false
                    var settling: Runnable? = null
                    var alive = true
                    var demanded = IntRange.EMPTY
                    var reportedCurrent = target
                    var attempts = 0
                    var firstDelivered = false
                    var firstAdmission: Pair<IntRange, Int>? = null
                    var aspectDelivered = false
                    var pixelsDelivered = false
                    var lostRasterDemand = false
                    var beforePixels: Rect? = null
                    var heldLayoutObserved = false
                    var placeholderBeforeAspect = androidx.recyclerview.widget.RecyclerView.NO_POSITION
                    val asynchronousFailure = AtomicReference<Throwable?>(null)
                    var retryRequested = false
                    var retryAdmitted = false
                    var retryCall: Pair<Long, Int>? = null
                    var completeRetry: (() -> Unit)? = null
                    fun schedule() {
                        if (!alive || !publishersReady) return
                        if (aspectDelivered && !pixelsDelivered && outcome != "Navigate before retry completes" &&
                            target !in demanded && reportedCurrent != target) lostRasterDemand = true
                        pages.removeCallbacks(publish); pages.post(publish)
                    }
                    fun completeAspect() {
                        if (!alive || state.identity != owner || state.positionRevision != revision) return
                        if (outcome == "Ready") pages.suppressLayout(true)
                        state = state.copy(aspects = mapOf(target to 3f), failedPages = emptySet())
                        aspectDelivered = true
                        pages.bind(state)
                        if (outcome != "Navigate before retry completes") pages.postOnAnimation(afterLayout)
                    }
                    fun await(condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 5000
                        while (true) {
                            var ready = false
                            scenario.onActivity { asynchronousFailure.get()?.let { throw it }; ready = condition() }
                            if (ready) return
                            check(SystemClock.uptimeMillis() < deadline) {
                                "$outcome: current=$reportedCurrent demand=$demanded attempts=$attempts delivered=$firstDelivered"
                            }
                            SystemClock.sleep(16)
                        }
                    }
                    fun settle() {
                        val frames = AtomicInteger()
                        scenario.onActivity {
                            check(settling == null)
                            settling = object : Runnable {
                                override fun run() {
                                    if (!alive) return
                                    if (frames.incrementAndGet() < 2) pages.postOnAnimation(this)
                                    else settling = null
                                }
                            }.also(pages::postOnAnimation)
                        }
                        await { frames.get() == 2 && pages.childCount > 0 && !pages.isLayoutRequested &&
                            !pages.hasPendingAdapterUpdates() && pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE }
                    }
                    fun slot(index: Int): Rect = Rect().also {
                        manager.getDecoratedBoundsWithMargins(requireNotNull(manager.findViewByPosition(index)), it)
                    }
                    fun assertRestored() {
                        val child = requireNotNull(manager.findViewByPosition(target))
                        assertEquals(pages.width * 3f * state.viewport.zoom, child.height.toFloat(), 1f)
                        val bounds = slot(target)
                        assertEquals("$outcome: callback-delivered geometry must restore the saved fraction", savedFraction * bounds.height(),
                            (pages.paddingTop - bounds.top).toFloat(), 1f)
                        assertEquals(target, reportedCurrent)
                    }
                    try {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            state = NativeReaderPagesState(identity = owner, count = 128, page = target, fraction = savedFraction,
                                viewport = ViewportState(zoom = 1.5f), positionRevision = revision, images = emptyMap(), aspects = emptyMap(),
                                details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                                horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
                                paper = Color.WHITE, leadingInset = activity.readerDp(16), trailingInset = activity.readerDp(16),
                                selectionInsets = ReaderSelectionToolbarInsets())
                            pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                                allowed = { it == owner && alive },
                                visiblePages = { id, range -> if (id == owner) { demanded = range; schedule() } },
                                currentPage = { id, page -> if (id == owner) { reportedCurrent = page; schedule() } },
                                position = { id, page, fraction -> if (id == owner) state = state.copy(page = page, fraction = fraction) },
                                viewport = { id, pose -> if (id == owner) state = state.copy(viewport = pose) },
                                gestureEnd = {}, zoomAnimation = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                                tap = {}, revealControls = { false },
                                retryPage = { id, page ->
                                    retryCall = id to page
                                    retryRequested = true
                                    state = state.copy(failedPages = emptySet())
                                    pages.bind(state)
                                },
                                readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                            ))
                            pagesCreated = true
                            manager = pages.layoutManager as LinearLayoutManager
                            // This is a callback-contract fixture, not the native renderer. At zoom > 1,
                            // its admission is the model's current-page/visible-range union, without neighbor prefetch.
                            // Defer admission until both callbacks have run so placeholder currentPage can cancel demand.
                            publish = Runnable {
                                attempts++
                                if (!alive || state.identity != owner || state.positionRevision != revision ||
                                    target !in demanded && reportedCurrent != target) return@Runnable
                                if (!firstDelivered) {
                                    if (outcome == "Ready" && (pages.childCount == 0 || pages.isLayoutRequested ||
                                        pages.hasPendingAdapterUpdates() || manager.findFirstVisibleItemPosition() == androidx.recyclerview.widget.RecyclerView.NO_POSITION)) {
                                        pages.postOnAnimation(publish)
                                        return@Runnable
                                    }
                                    if (outcome == "Ready") placeholderBeforeAspect = manager.findFirstVisibleItemPosition()
                                    firstAdmission = demanded to reportedCurrent
                                    firstDelivered = true
                                    if (outcome == "Ready") completeAspect()
                                    else {
                                        state = state.copy(failedPages = setOf(target))
                                        pages.bind(state)
                                    }
                                } else if (retryRequested && !retryAdmitted) {
                                    retryAdmitted = true
                                    completeRetry = { completeAspect() }
                                    if (outcome == "Retry") { completeRetry?.invoke(); completeRetry = null }
                                }
                            }
                            publishPixels = Runnable {
                                try {
                                    if (!alive || state.identity != owner || state.positionRevision != revision) return@Runnable
                                    if (pages.isLayoutSuppressed) {
                                        assertEquals("Pending demand must survive the metadata-to-layout handoff", target..target, demanded)
                                        assertEquals(target, reportedCurrent)
                                        assertFalse("A queued callback must not publish placeholder demand", lostRasterDemand)
                                        heldLayoutObserved = true
                                        return@Runnable
                                    }
                                    if (target !in demanded && reportedCurrent != target) return@Runnable
                                    if (pages.isLayoutRequested || pages.hasPendingAdapterUpdates()) {
                                        pages.postOnAnimation(afterLayout)
                                        return@Runnable
                                    }
                                    assertTrue("Aspect must arrive before pixels", aspectDelivered && state.images.isEmpty())
                                    assertFalse("Metadata must not drop render demand before raster completion", lostRasterDemand)
                                    assertRestored()
                                    beforePixels = slot(target)
                                    state = state.copy(images = mapOf(target to ReaderPageImage(bitmap)))
                                    pixelsDelivered = true
                                    pages.bind(state)
                                } catch (failure: Throwable) { asynchronousFailure.set(failure) }
                            }
                            // Wait through traversal and any adapter updates before the separate raster result.
                            afterLayout = Runnable { if (alive) pages.post(publishPixels) }
                            publishersReady = true
                            activity.setContentView(FrameLayout(activity).apply {
                                addView(pages, FrameLayout.LayoutParams(activity.readerDp(240), activity.readerDp(240)))
                            })
                            pages.bind(state)
                        }
                        await { attempts > 0 && (outcome == "Ready" || pages.childCount > 0) }
                        if (outcome == "Ready") {
                            // Flush ordinary bind callbacks while layout cannot commit the restored target.
                            await { heldLayoutObserved }
                            scenario.onActivity {
                                assertEquals("A real placeholder row must precede the delayed target metadata", 0, placeholderBeforeAspect)
                                assertTrue(state.images.isEmpty())
                                pages.suppressLayout(false)
                                pages.postOnAnimation(afterLayout)
                            }
                        }
                        settle()
                        scenario.onActivity {
                            assertTrue("Placeholder callbacks must not discard the pending target's render demand",
                                target in demanded || reportedCurrent == target)
                            assertTrue("Only admitted callback demand may produce the target response", firstDelivered)
                            assertEquals("Initial pending publication must keep both target demand and current page",
                                (target..target) to target, firstAdmission)
                            if (outcome != "Ready") {
                                assertEquals("Failure must retain the logical saved page", target, state.page)
                                assertEquals("Failure must retain the logical saved fraction", savedFraction, state.fraction, 0f)
                                assertFalse(state.aspects.containsKey(target))
                                assertFalse(state.images.containsKey(target))
                                val retry = requireNotNull(nativeTestViews(pages).firstOrNull {
                                    it is android.widget.TextView && it.text.toString() == "Retry page ${target + 1}" && it.isShown
                                })
                                val visible = Rect()
                                assertTrue("The failed target must expose a visible Retry control", retry.getGlobalVisibleRect(visible))
                                assertEquals(retry.height, visible.height())
                                val pageOrigin = IntArray(2).also(pages::getLocationOnScreen)
                                assertTrue("Retry must clear the leading runway", visible.top >= pageOrigin[1] + pages.paddingTop)
                                assertTrue("Retry must clear the trailing runway", visible.bottom <= pageOrigin[1] + pages.height - pages.paddingBottom)
                                assertTrue(retry.isEnabled)
                                assertTrue(retry.performClick())
                                assertEquals(owner to target, retryCall)
                            }
                        }
                        if (outcome == "Ready") {
                            await { pixelsDelivered }
                            settle()
                            scenario.onActivity { assertRestored(); assertEquals(beforePixels, slot(target)) }
                        } else {
                            await { retryAdmitted }
                            settle()
                            if (outcome == "Retry") {
                                await { pixelsDelivered }
                                settle()
                                scenario.onActivity { assertRestored(); assertEquals(beforePixels, slot(target)) }
                            } else {
                                repeat(2) {
                                    scenario.onActivity {
                                        if (target in demanded || reportedCurrent == target) assertTrue(pages.performAccessibilityAction(
                                            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                                    }
                                    settle()
                                }
                                var latestPage = 0
                                lateinit var latestSlot: Rect
                                var latestPosition = 0 to 0f
                                scenario.onActivity {
                                    latestPage = manager.findFirstVisibleItemPosition()
                                    latestSlot = slot(latestPage)
                                    latestPosition = state.page to state.fraction
                                    assertTrue("Accepted input must resume actual viewport demand", target !in demanded && reportedCurrent != target)
                                    assertNotEquals(target, latestPage)
                                    // Complete metadata already admitted before navigation; it must not reinstate the old saved request.
                                    requireNotNull(completeRetry).invoke(); completeRetry = null
                                }
                                settle()
                                scenario.onActivity {
                                    assertEquals(latestSlot, slot(latestPage))
                                    assertEquals(latestPosition, state.page to state.fraction)
                                    assertTrue(state.aspects.containsKey(target))
                                }
                            }
                        }
                    } finally {
                        scenario.onActivity {
                            alive = false; completeRetry = null
                            if (pagesCreated) {
                                if (publishersReady) {
                                    pages.removeCallbacks(publish); pages.removeCallbacks(afterLayout); pages.removeCallbacks(publishPixels)
                                }
                                settling?.let(pages::removeCallbacks); settling = null
                                publishersReady = false
                                if (pages.isLayoutSuppressed) pages.suppressLayout(false)
                                pages.dispose()
                            }
                        }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }
}
