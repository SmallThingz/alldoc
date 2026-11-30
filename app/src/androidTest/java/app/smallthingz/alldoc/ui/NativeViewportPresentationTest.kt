package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.content.res.Configuration
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeViewportPresentationTest {
    @Test fun brieflyCoveredPresentationRestoresSemanticPageSnapping() {
        assertTrue("This cancellation regression requires existing system animations", android.animation.ValueAnimator.areAnimatorsEnabled())
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        val pose = AtomicReference(ViewportState())
        val armed = AtomicBoolean()
        val covered = AtomicBoolean()
        val reactivated = AtomicBoolean()
        val position = AtomicReference(0 to 0f)
        val saved = AtomicReference(0 to 0f)
        val current = AtomicInteger(-1)
        try {
            launchReaderTestActivity().use { scenario ->
                ViewportCleanup().use { cleanup ->
                    lateinit var pages: NativeReaderPages
                    lateinit var state: NativeReaderPagesState
                    val active = AtomicBoolean(true)
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { !cleanup.closed }, visiblePages = { _, _ -> },
                            position = { _, page, fraction -> position.set(page to fraction) },
                            viewport = { _, next ->
                                pose.set(next)
                                if (!cleanup.closed && armed.get() && next.zoom > 1.05f && next.zoom < 1.5f && covered.compareAndSet(false, true)) {
                                    cleanup.post(pages) { active.set(false); pages.bind(state.copy(active = false, viewport = pose.get())) }
                                }
                            }, gestureEnd = { saved.set(position.get()) },
                            zoomAnimation = { _, moving ->
                                if (!cleanup.closed && !moving && covered.get() && !active.get() && pose.get().zoom < 1.5f && reactivated.compareAndSet(false, true)) {
                                    cleanup.post(pages) { active.set(true); pages.bind(state.copy(active = true, viewport = pose.get())) }
                                }
                            }, currentPage = { _, page -> current.set(page) }, navigationSettled = {},
                            scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                            readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                        )).also { cleanup.pages = it }
                        state = NativeReaderPagesState(
                            identity = 116L, count = 3, page = 0, fraction = 0f, viewport = pose.get(), positionRevision = 0L,
                            images = (0..2).associateWith { ReaderPageImage(bitmap) }, aspects = (0..2).associateWith { .5f },
                            details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                            horizontal = true, active = true, accessiblePageText = false, retainInactiveRegions = false,
                            paper = Color.WHITE, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                        )
                        activity.setContentView(FrameLayout(activity).apply { addView(pages, FrameLayout.LayoutParams(240, 420)) })
                        pages.bind(state)
                    }
                    fun await(message: String, condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 5000
                        while (!condition()) {
                            check(SystemClock.uptimeMillis() < deadline) { "$message: ${position.get()} / ${pose.get()}" }
                            SystemClock.sleep(16)
                        }
                    }
                    await("Initial presentation did not settle") { current.get() == 0 }
                    scenario.onActivity {
                        armed.set(true)
                        assertTrue(checkNotNull(nativeTestAction(pages, "Zoom in"))())
                    }
                    await("The inactive effect did not return ownership") { covered.get() && reactivated.get() && active.get() }
                    val frames = CountDownLatch(1)
                    scenario.onActivity { activity ->
                        cleanup.afterFrames(activity.window.decorView, 3) { frames.countDown() }
                    }
                    assertTrue("The returned reader did not produce frames", frames.await(5, TimeUnit.SECONDS))
                    assertTrue("The covered zoom must have moved inside the page", pose.get().zoom > 1.05f && pose.get().zoom < 1.5f && position.get().second > 0f)
                    scenario.onActivity {
                        assertTrue(pages.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    }
                    await("Present semantic step left the viewport between pages") {
                        var aligned = false
                        scenario.onActivity {
                            val manager = pages.layoutManager as LinearLayoutManager
                            val page = manager.findViewByPosition(1)
                            aligned = page != null && kotlin.math.abs(page.left - pages.paddingLeft) < 1f
                        }
                        aligned && current.get() == 1 && position.get().first == 1 && position.get().second == 0f && saved.get() == position.get()
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun resizingPresentationAtZoomCompletionKeepsItsVisibleAnchor() {
        val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 0 until height) for (x in 72..73) setPixel(x, y, Color.MAGENTA)
        }
        val pose = AtomicReference(ViewportState())
        val position = AtomicReference(1 to 0f)
        val beforeResize = AtomicReference<Pair<Int, Float>>()
        val saved = AtomicReference<Pair<Int, Float>>()
        val publication = AtomicReference<PlacedPublication>()
        val armed = AtomicBoolean()
        val finishes = AtomicInteger()
        try {
            launchReaderTestActivity().use { scenario ->
                ViewportCleanup().use { cleanup ->
                    lateinit var pages: NativeReaderPages
                    scenario.onActivity { activity ->
                        val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                        pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                            allowed = { !cleanup.closed }, visiblePages = { _, _ -> },
                            position = { _, page, fraction ->
                                position.set(page to fraction)
                                val child = (pages.layoutManager as LinearLayoutManager).findViewByPosition(page)
                                publication.set(child?.let {
                                    PlacedPublication(page, it.left, it.width, if (page < 2) pages.context.readerDp(8) else 0,
                                        pages.width, pose.get(), fraction, saved.get())
                                })
                            },
                            viewport = { _, value -> pose.set(value) },
                            gestureEnd = { saved.set(position.get()); finishes.incrementAndGet() },
                            zoomAnimation = { _, moving ->
                                if (!cleanup.closed && !moving && armed.compareAndSet(true, false)) {
                                    // This callback precedes finishMotion's position publication.
                                    // Read the placed page before the callback itself narrows the viewport.
                                    val manager = pages.layoutManager as LinearLayoutManager
                                    val middle = checkNotNull(manager.findViewByPosition(1))
                                    val rowExtent = middle.width + pages.context.readerDp(8)
                                    beforeResize.set(manager.getPosition(middle) to -middle.left.toFloat() / rowExtent)
                                    pages.layoutParams = pages.layoutParams.apply { width = 160 }
                                }
                            }, currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                        )).also { cleanup.pages = it }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(pages, FrameLayout.LayoutParams(240, 420))
                        })
                        pages.bind(NativeReaderPagesState(
                            identity = 115L, count = 3, page = 1, fraction = 0f, viewport = pose.get(),
                            positionRevision = 0L, images = (0..2).associateWith { ReaderPageImage(bitmap) },
                            aspects = (0..2).associateWith { 1f }, details = emptyMap(), text = emptyMap(),
                            failedPages = emptySet(), searchHighlight = null, horizontal = true, active = true,
                            accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
                            leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                        ))
                    }
                    fun await(message: String, condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 5000
                        while (!condition()) {
                            check(SystemClock.uptimeMillis() < deadline) { "$message: ${position.get()} / ${pose.get()}" }
                            SystemClock.sleep(16)
                        }
                    }
                    await("Initial presentation did not lay out") {
                        var ready = false
                        scenario.onActivity { ready = pages.width == 240 && pages.height == 420 }
                        ready
                    }
                    var bounds = Rect()
                    val beforeFinish = finishes.get()
                    scenario.onActivity {
                        val location = IntArray(2).also(pages::getLocationInWindow)
                        bounds = Rect(location[0], location[1], location[0] + pages.width, location[1] + pages.height)
                        armed.set(true)
                    }
                    fun tap() {
                        val down = SystemClock.uptimeMillis()
                        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                                    bounds.left + 220f, bounds.top + bounds.height() / 2f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                                try { assertTrue("Owned reader rejected touch", activity.dispatchTouchEvent(event)) }
                                finally { event.recycle() }
                            }
                            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(24)
                        }
                    }
                    tap(); SystemClock.sleep(80); tap()
                    await("Resized zoom did not finish") {
                        var width = 0
                        scenario.onActivity { width = pages.width }
                        beforeResize.get() != null && width == 160 && finishes.get() > beforeFinish &&
                            kotlin.math.abs(pose.get().zoom - 2f) < .00001f
                    }
                    val retained = checkNotNull(beforeResize.get())
                    assertEquals(1, retained.first)
                    assertTrue("The zoom must reach the far side of the page before resizing", retained.second > .4f && retained.second < .5f)
                    var columns = emptyList<Int>()
                    await("The authored stripe disappeared after the viewport narrowed") {
                        val copied = CountDownLatch(1)
                        var result = PixelCopy.ERROR_UNKNOWN
                        val image = Bitmap.createBitmap(160, 420, Bitmap.Config.ARGB_8888)
                        val copyOwner = Any()
                        var submitted = false
                        var completed = false
                        var relinquished = false
                        try {
                            scenario.onActivity { activity ->
                                val location = IntArray(2).also(pages::getLocationInWindow)
                                PixelCopy.request(activity.window, Rect(location[0], location[1], location[0] + 160, location[1] + 420),
                                    image, { value ->
                                        synchronized(copyOwner) {
                                            result = value
                                            completed = true
                                            if (relinquished) image.recycle()
                                        }
                                        copied.countDown()
                                    }, Handler(Looper.getMainLooper()))
                                synchronized(copyOwner) { submitted = true }
                            }
                            if (copied.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) {
                                columns = (0 until image.width).filter { x ->
                                    val pixel = image.getPixel(x, image.height / 2)
                                    Color.red(pixel) > 220 && Color.blue(pixel) > 220 && Color.green(pixel) < 128
                                }
                            }
                        } finally {
                            synchronized(copyOwner) {
                                relinquished = true
                                // An accepted copy may still be writing after the correctness wait.
                                // Its completion callback releases the abandoned bitmap in that case.
                                if (!submitted || completed) image.recycle()
                            }
                        }
                        columns.size in 7..9
                    }
                    assertEquals("The stripe must remain a contiguous visible feature", columns.size, columns.last() - columns.first() + 1)
                    assertTrue("The authored right-side feature must remain near the right edge", columns.average() in 135.0..150.0)
                    val emitted = checkNotNull(publication.get()) { "No placed geometry was available during position publication" }
                    assertTrue("Position publication requires a placed page: $emitted", emitted.width > 0)
                    assertEquals("Published offset and extent must belong to the same placed frame: $emitted",
                        -emitted.left.toFloat() / (emitted.width + emitted.gap), emitted.fraction, 0f)
                    assertEquals("Resizing must retain the same page", retained.first, position.get().first)
                    assertEquals("Resizing must retain its source-relative anchor within one pixel", retained.second, position.get().second, 1f / 320f)
                    assertEquals("The replacement placement must flush the retained reading position", position.get(), saved.get())
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun presentationSemanticPagingUsesLogicalPagesAndPhysicalLeftInBothLayouts() {
        val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        try {
            for (direction in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                val pose = AtomicReference(ViewportState(zoom = 1.103f))
                val position = AtomicReference(1 to 0f)
                val saved = AtomicReference<Pair<Int, Float>>()
                val current = AtomicInteger(-1)
                launchReaderTestActivity().use { scenario ->
                    ViewportCleanup().use { cleanup ->
                        lateinit var pages: NativeReaderPages
                        scenario.onActivity { activity ->
                            val pixelContext = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { densityDpi = 160 })
                            pages = NativeReaderPages(pixelContext, NativeReaderPagesCallbacks(
                                allowed = { !cleanup.closed }, visiblePages = { _, _ -> },
                                position = { _, page, fraction -> position.set(page to fraction) },
                                viewport = { _, next -> pose.set(next) }, gestureEnd = { saved.set(position.get()) },
                                zoomAnimation = { _, _ -> }, currentPage = { _, page -> current.set(page) }, navigationSettled = {},
                                scrollDirection = { _, _ -> }, tap = {}, revealControls = { false }, retryPage = { _, _ -> },
                                readText = null, requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> },
                            )).apply { layoutDirection = direction }.also { cleanup.pages = it }
                            activity.setContentView(FrameLayout(activity).apply {
                                addView(pages, FrameLayout.LayoutParams(240, 420))
                            })
                            pages.bind(NativeReaderPagesState(
                                identity = 117L + direction, count = 4, page = 1, fraction = 0f,
                                viewport = pose.get(), positionRevision = 0L,
                                images = (0..3).associateWith { ReaderPageImage(bitmap) }, aspects = (0..3).associateWith { 1f },
                                details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
                                horizontal = true, active = true, accessiblePageText = false, retainInactiveRegions = false,
                                paper = Color.WHITE, leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                            ))
                        }
                        fun await(message: String, condition: () -> Boolean) {
                            val deadline = SystemClock.uptimeMillis() + 5000
                            while (!condition()) {
                                check(SystemClock.uptimeMillis() < deadline) { "$message (layout=$direction): ${position.get()} / ${pose.get()}" }
                                SystemClock.sleep(16)
                            }
                        }
                        await("Initial partial-zoom page did not settle") {
                            var ready = false
                            scenario.onActivity {
                                val child = (pages.layoutManager as LinearLayoutManager).findViewByPosition(1)
                                ready = pages.width == 240 && child != null && child.width > pages.width && current.get() == 1
                            }
                            ready
                        }
                        fun awaitPage(expected: Int) {
                            await("Semantic paging did not align logical page $expected") {
                                var aligned = false
                                scenario.onActivity {
                                    val child = (pages.layoutManager as LinearLayoutManager).findViewByPosition(expected)
                                    aligned = child != null && kotlin.math.abs(child.left - pages.paddingLeft) < 1f &&
                                        current.get() == expected && position.get() == (expected to 0f) &&
                                        saved.get() == position.get() && kotlin.math.abs(pose.get().zoom - 1.103f) < .00001f
                                }
                                aligned
                            }
                        }
                        fun accessibility(action: Int) {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                saved.set(null)
                                assertTrue("Mounted reader rejected semantic scroll", pages.performAccessibilityAction(action, null))
                            }
                        }
                        fun key(code: Int) {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                saved.set(null)
                                assertTrue("Mounted reader did not accept keyboard focus", pages.requestFocusFromTouch())
                                assertTrue("Mounted reader rejected page key", activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                            }
                        }
                        fun assertPagingActions(forward: Boolean, backward: Boolean) {
                            scenario.onActivity {
                                val info = pages.createAccessibilityNodeInfo()
                                try {
                                    val actions = info.actionList.map { it.id }
                                    assertEquals("Forward action must follow logical page order (layout=$direction)",
                                        forward, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actions)
                                    assertEquals("Backward action must follow logical page order (layout=$direction)",
                                        backward, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actions)
                                } finally { info.recycle() }
                            }
                        }
                        accessibility(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); awaitPage(2)
                        accessibility(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD); awaitPage(1)
                        key(KeyEvent.KEYCODE_PAGE_DOWN); awaitPage(2)
                        key(KeyEvent.KEYCODE_PAGE_UP); awaitPage(1)
                        accessibility(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD); awaitPage(0)
                        assertPagingActions(forward = true, backward = false)
                        for (page in 1..3) {
                            accessibility(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); awaitPage(page)
                        }
                        assertPagingActions(forward = false, backward = true)
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun pinchingInAPresentationLetterboxKeepsItsPageAndZoom() {
        val bitmap = Bitmap.createBitmap(80, 160, Bitmap.Config.ARGB_8888)
        val pose = AtomicReference(ViewportState())
        val anchor = AtomicReference(1 to 0f)
        val current = AtomicInteger(-1)
        val finished = AtomicInteger()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var pages: NativeReaderPages
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { true }, visiblePages = { _, _ -> },
                        position = { _, page, fraction -> anchor.set(page to fraction) },
                        viewport = { _, value -> pose.set(value) }, gestureEnd = { finished.incrementAndGet() },
                        zoomAnimation = { _, _ -> }, currentPage = { _, page -> current.set(page) },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> },
                    ))
                    val density = activity.resources.displayMetrics.density
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams((300 * density + .5f).toInt(), (180 * density + .5f).toInt()))
                    })
                    pages.bind(NativeReaderPagesState(
                        identity = 111L, count = 5, page = 1, fraction = 0f, viewport = pose.get(),
                        positionRevision = 0L, images = (0..4).associateWith { ReaderPageImage(bitmap) },
                        aspects = (0..4).associateWith { 2f }, details = emptyMap(), text = emptyMap(),
                        failedPages = emptySet(), searchHighlight = null, horizontal = true, active = true,
                        accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
                        leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets(),
                    ))
                }
                fun await(condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    while (!condition()) {
                        check(SystemClock.uptimeMillis() < deadline) { "Letterbox pinch did not settle: ${anchor.get()} / ${pose.get()}" }
                        SystemClock.sleep(16)
                    }
                }
                await {
                    var laidOut = false
                    scenario.onActivity { laidOut = pages.width > 0 && pages.height > 0 }
                    laidOut && current.get() == 1
                }
                var x = 0f
                var y = 0f
                var initial = 0f
                scenario.onActivity {
                    val location = IntArray(2).also(pages::getLocationInWindow)
                    x = location[0] + pages.width * .9f
                    y = location[1] + pages.height / 2f
                    initial = pages.height / 30f
                }
                val down = SystemClock.uptimeMillis()
                val properties = Array(2) { index -> MotionEvent.PointerProperties().apply {
                    id = index; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                fun send(action: Int, distance: Float, count: Int = 2) {
                    val coordinates = Array(2) { index -> MotionEvent.PointerCoords().apply {
                        this.x = x; this.y = y + if (index == 0) -distance else distance; pressure = 1f; size = 1f
                    } }
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties,
                            coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue("Owned reader rejected touch", activity.dispatchTouchEvent(event)) }
                        finally { event.recycle() }
                    }
                }
                send(MotionEvent.ACTION_DOWN, initial, 1)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), initial)
                repeat(18) { index -> SystemClock.sleep(16); send(MotionEvent.ACTION_MOVE, initial * (1f + 5f * (index + 1) / 18f)) }
                send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), initial * 6f)
                send(MotionEvent.ACTION_UP, initial * 6f, 1)
                await { finished.get() > 0 && pose.get().zoom > 3f }
                instrumentation.waitForIdleSync()
                assertEquals("Letterbox zoom must retain the same page", 1, anchor.get().first)
                assertEquals(1, current.get())
                assertTrue("Zoom must be preserved instead of resetting to fit", pose.get().zoom > 3f)
                scenario.onActivity { pages.dispose() }
            }
        } finally { bitmap.recycle() }
    }

    /** Real route geometry with an owned tall PDF; this does not qualify the Graphviz engine. */
    @Test fun presentationFitsMeasuredControlsWithoutMovingWhenTheyHideOrReturn() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = java.io.File(fixture.context.root, "tall-presentation.pdf")
            val document = android.graphics.pdf.PdfDocument()
            try {
                val page = document.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(600, 1800, 1).create())
                page.canvas.drawColor(Color.WHITE)
                val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; strokeWidth = 6f; style = android.graphics.Paint.Style.STROKE
                }
                page.canvas.drawRect(6f, 6f, 594f, 1794f, ink)
                ink.style = android.graphics.Paint.Style.FILL; ink.textSize = 24f
                page.canvas.drawText("TOP authored content", 24f, 48f, ink)
                page.canvas.drawText("BOTTOM authored content", 24f, 1770f, ink)
                document.finishPage(page)
                file.outputStream().use(document::writeTo)
            } finally { document.close() }
            fixture.launch(width = 0)
            fixture.act { it.open(android.net.Uri.fromFile(file)) }
            fixture.await { it.info != null && !it.loading }
            fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) }
            launchReaderTestActivity().use { scenario ->
                ViewportCleanup().use { cleanup ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    var collector: Job? = null
                    var created = false
                    var routeActive = true
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    var originalTouchMode: Boolean? = null
                    val panelRequests = mutableListOf<String>()
                    fun views(root: View): List<View> = buildList {
                        add(root)
                        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(views(root.getChildAt(index)))
                    }
                    fun control(label: String): View = views(chrome).first {
                        it.contentDescription?.toString() == label ||
                            it is android.widget.TextView && it.text.toString() == label
                    }
                    fun outerControl(label: String): View = generateSequence(control(label)) { it.parent as? View }
                        .first { it.parent === chrome }
                    fun bounds(view: View): Rect {
                        val origin = IntArray(2).also(route.view::getLocationInWindow)
                        val at = IntArray(2).also(view::getLocationInWindow)
                        return Rect(at[0] - origin[0], at[1] - origin[1],
                            at[0] - origin[0] + view.width, at[1] - origin[1] + view.height)
                    }
                    fun await(label: String, condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 10_000
                        var ready = false
                        do {
                            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                            scenario.onActivity { assertNull(fixture.reader.error); ready = condition() }
                            if (!ready) SystemClock.sleep(20)
                        } while (!ready && SystemClock.uptimeMillis() < deadline)
                        assertTrue("Presentation fixture did not settle: $label", ready)
                    }
                    fun frames() {
                        val ready = CountDownLatch(1)
                        scenario.onActivity { cleanup.afterFrames(route.view, 2) { ready.countDown() } }
                        assertTrue("Presentation did not reach its next two frames", ready.await(5, TimeUnit.SECONDS))
                    }
                    fun applySafeInsets(captionVisible: Boolean = true, bottom: Int = 40) = scenario.onActivity { activity ->
                        val safe = androidx.core.graphics.Insets.of(11, 20, 17, bottom)
                        val captionType = androidx.core.view.WindowInsetsCompat.Type.captionBar()
                        val caption = androidx.core.graphics.Insets.of(0, activity.readerDp(96), 0, 0)
                        val hasCaptionInsets = android.os.Build.VERSION.SDK_INT >= 30
                        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(route.view,
                            androidx.core.view.WindowInsetsCompat.Builder()
                                .setInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars(), safe)
                                .setInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars(), safe)
                                .setVisible(androidx.core.view.WindowInsetsCompat.Type.systemBars(), true)
                                .apply {
                                    if (hasCaptionInsets) {
                                        setInsets(captionType, if (captionVisible) caption else androidx.core.graphics.Insets.NONE)
                                        setInsetsIgnoringVisibility(captionType, caption)
                                        setVisible(captionType, captionVisible)
                                    }
                                }.build())
                    }
                    fun drawnPoints(): List<Pair<Float, Float>> {
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        val child = requireNotNull((pages.layoutManager as LinearLayoutManager).findViewByPosition(0))
                        val at = bounds(child)
                        val source = geometry.source
                        return listOf(source.left to source.top, source.right to source.top,
                            source.left to source.bottom, source.right to source.bottom,
                            source.centerX() to source.centerY()).map { (x, y) ->
                            geometry.itemAt(x, y).let { it.x + at.left to it.y + at.top }
                        }
                    }
                    data class Snapshot(val page: Int, val fraction: Float, val pose: ViewportState,
                        val revision: Long, val frame: Rect, val points: List<Pair<Float, Float>>,
                        val image: ReaderPageImage, val detail: Any?, val bitmap: Bitmap,
                        val manager: Any, val child: View)
                    fun snapshot(): Snapshot = Snapshot(fixture.reader.anchorPage, fixture.reader.pageFraction,
                        fixture.reader.viewport, fixture.reader.pagePositionRevision, bounds(pages), drawnPoints(),
                        requireNotNull(fixture.reader.pageImages[0]), fixture.reader.pageDetails[0],
                        requireNotNull(pages.displayedPageBitmap(0)), requireNotNull(pages.layoutManager),
                        requireNotNull((pages.layoutManager as LinearLayoutManager).findViewByPosition(0)))
                    fun unchanged(before: Snapshot) {
                        assertEquals(before.page, fixture.reader.anchorPage)
                        assertEquals(before.fraction, fixture.reader.pageFraction, 0f)
                        assertEquals(before.pose, fixture.reader.viewport)
                        assertEquals(before.revision, fixture.reader.pagePositionRevision)
                        assertEquals("Control visibility retains the outer reading viewport", before.frame, bounds(pages))
                        assertEquals("Control visibility cannot move the authored page", before.points, drawnPoints())
                        assertSame(before.manager, pages.layoutManager)
                        assertSame(before.child, (pages.layoutManager as LinearLayoutManager).findViewByPosition(0))
                        assertSame("Toggling retains the published page", before.image, fixture.reader.pageImages[0])
                        assertSame("Toggling retains the published detail", before.detail, fixture.reader.pageDetails[0])
                        assertSame("Toggling retains the displayed raster", before.bitmap, pages.displayedPageBitmap(0))
                        assertEquals(before.pose, pages.displayedPagePose(0))
                    }
                    fun settledRaster(): Boolean {
                        val image = fixture.reader.pageImages[0]?.bitmap ?: return false
                        val region = pages.pageVisibleRegion(0)
                        return !fixture.reader.loading && !pages.isLayoutRequested && !route.view.isLayoutRequested &&
                            pages.displayedPageBitmap(0) === image && pages.displayedPagePose(0) == fixture.reader.viewport &&
                            (region == null || fixture.reader.pageDetails[0]?.let { pageDetailCovers(it.region, region, 1) } == true)
                    }
                    // Root-space fit reference from the shown bars and the fixture's safe insets.
                    fun shownFit(): Rect {
                        val header = bounds(outerControl("Home"))
                        val dock = bounds(outerControl("Export"))
                        val dp = route.view.context::readerDp
                        return Rect(11, maxOf(header.top + dp(64), header.bottom + dp(8)),
                            route.view.width - 17, minOf(dock.top, route.view.height - 40 - dp(72)))
                    }
                    fun hasShownFit(pose: ViewportState = fixture.reader.viewport): Boolean {
                        val fit = shownFit()
                        val frame = bounds(pages)
                        if (!frame.contains(fit) || frame.left != fit.left || frame.right != fit.right) return false
                        val points = drawnPoints()
                        val fitHeight = minOf(fit.width() * 3f, fit.height() - 32f * pages.resources.displayMetrics.density)
                        val artHeight = fitHeight * pose.zoom
                        if (pose.rotation != 0 || artHeight <= 0f) return false
                        val half = minOf(.5f, fit.height() / (2f * artHeight))
                        val sourceCenter = pose.centerY.coerceIn(half, 1f - half)
                        val expectedY = fit.exactCenterY() + (.5f - sourceCenter) * artHeight
                        return kotlin.math.abs(points[2].second - points[0].second - artHeight) <= 1f &&
                            kotlin.math.abs(points.last().second - expectedY) <= 1f
                    }
                    lateinit var stableFit: Rect
                    lateinit var fitPoints: List<Pair<Float, Float>>
                    fun bandGesture(actions: IntArray, drag: Boolean = false, requireAdmission: Boolean = true) {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertTrue(route.view.hasWindowFocus())
                            val reading = stableFit
                            val surface = bounds(pages.parent as View)
                            val x = reading.left + 2f // Blank even at the original off-center 1.6x pose.
                            if (requireAdmission) assertTrue(x < drawnPoints().minOf { it.first })
                            val y = (surface.top + reading.top) / 2f
                            val shift = android.view.ViewConfiguration.get(activity).scaledTouchSlop * 3f
                            assertTrue(surface.contains(x.toInt(), y.toInt()))
                            assertFalse(reading.contains(x.toInt(), y.toInt()))
                            if (drag) assertTrue(surface.contains((x + shift).toInt(), y.toInt()))
                            val down = SystemClock.uptimeMillis()
                            for (action in actions) {
                                val moved = drag && action != MotionEvent.ACTION_DOWN
                                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                                    x + if (moved) shift else 0f, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                                try {
                                    val accepted = route.view.dispatchTouchEvent(event)
                                    if (requireAdmission && action == MotionEvent.ACTION_DOWN)
                                        assertTrue("The exposed presentation band must accept a normal pointer down", accepted)
                                } finally { event.recycle() }
                            }
                        }
                    }
                    // Direct dispatch below starts at the route, after the window's input-mode transition.
                    fun setFixtureTouchMode(touch: Boolean) {
                        await("fixture window owns input before changing touch mode") { pages.hasWindowFocus() }
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertTrue(pages.hasWindowFocus())
                            if (originalTouchMode == null) originalTouchMode = pages.isInTouchMode
                        }
                        instrumentation.setInTouchMode(touch)
                        await("mounted Pages reports touch mode=$touch") {
                            pages.hasWindowFocus() && pages.isInTouchMode == touch
                        }
                    }
                    data class ChromeSample(val saved: Boolean, val homeShown: Boolean, val header: Int,
                        val dock: Int, val touch: Boolean, val windowFocus: Boolean, val focus: String?, val zoom: Float)
                    fun toggle(shown: Boolean) {
                        lateinit var home: View
                        lateinit var header: View
                        lateinit var dock: View
                        fun sample(): ChromeSample {
                            val state = android.os.Bundle().also(chrome::saveState)
                            val focus = route.view.rootView.findFocus()
                            return ChromeSample(state.getBoolean("readerChromeShown"), home.isShown, header.visibility,
                                dock.visibility, pages.isInTouchMode, pages.hasWindowFocus(),
                                focus?.let { "${it.javaClass.simpleName}/${it.contentDescription}" }, fixture.reader.viewport.zoom)
                        }
                        lateinit var before: ChromeSample
                        lateinit var immediate: ChromeSample
                        fun checkState(current: ChromeSample, phase: String) {
                            val visibility = if (shown) View.VISIBLE else View.GONE
                            assertTrue("Chrome shown=$shown $phase; before=$before immediate=$immediate current=$current",
                                current.touch && current.windowFocus && current.saved == shown && current.homeShown == shown &&
                                    current.header == visibility && current.dock == visibility)
                        }
                        scenario.onActivity {
                            home = control("Home"); header = outerControl("Home"); dock = outerControl("Export")
                            before = sample()
                            assertTrue("Expected a pointer-mode toggle from the opposite state: $before",
                                before.touch && before.windowFocus && before.saved != shown)
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                            immediate = sample()
                            checkState(immediate, "immediately")
                        }
                        frames()
                        scenario.onActivity {
                            assertSame(home, control("Home"))
                            checkState(sample(), "after two frames")
                        }
                    }
                    try {
                        scenario.onActivity { activity ->
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, { panelRequests.add(it) }, {})
                            created = true
                            route.view.layoutDirection = View.LAYOUT_DIRECTION_LTR
                            activity.setContentView(route.view)
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(routeActive) } }
                            route.bind(routeActive)
                        }
                        await("initial ordinary page") {
                            pages = views(route.view).filterIsInstance<NativeReaderPages>().singleOrNull() ?: return@await false
                            chrome = views(route.view).filterIsInstance<NativeDocumentChrome>().single()
                            settledRaster() && control("Home").isShown
                        }
                        setFixtureTouchMode(true)
                        // Inject only after attachment/layout has consumed the framework's first insets.
                        applySafeInsets()
                        frames()
                        await("ordinary page after authored insets") { settledRaster() && bounds(outerControl("Home")).top >= 20 }
                        // Bound only fixture height so the existing 6/600 side rule is on-screen at
                        // centered 2x, including on tall phones. Preserve the real width and insets.
                        var fixtureHeight = 0
                        scenario.onActivity {
                            val fit = shownFit()
                            fixtureHeight = route.view.height - (fit.height() - fit.width()).coerceAtLeast(0)
                            route.view.layoutParams = route.view.layoutParams.apply { height = fixtureHeight }
                        }
                        await("sized ordinary PDF") { route.view.height == fixtureHeight && settledRaster() }
                        lateinit var ordinaryFrame: Rect
                        scenario.onActivity {
                            assertFalse(fixture.reader.horizontalPages)
                            ordinaryFrame = bounds(pages)
                            assertEquals("Normal mode uses the full existing surface", bounds(pages.parent as View), ordinaryFrame)
                            fixture.reader.choosePageView(true)
                        }
                        await("Present with measured control clearance") {
                            fixture.reader.horizontalPages && settledRaster() && control("Home").isShown &&
                                hasShownFit()
                        }
                        frames()
                        scenario.onActivity {
                            assertEquals("The containment assertion exercises fit, not a zoomed crop", 1f, fixture.reader.viewport.zoom, 0f)
                            assertEquals(0, fixture.reader.viewport.rotation)
                            val points = drawnPoints().take(4)
                            val top = points.minOf { it.second }
                            val bottom = points.maxOf { it.second }
                            val left = points.minOf { it.first }
                            val right = points.maxOf { it.first }
                            val viewport = bounds(pages)
                            assertTrue("Fit keeps every authored top edge below the measured header", top >= bounds(outerControl("Home")).bottom)
                            assertTrue("Fit keeps every authored bottom edge above the measured dock", bottom <= bounds(outerControl("Export")).top)
                            assertTrue(left >= viewport.left && right <= viewport.right)
                            assertTrue(right > left && bottom > top)
                            val source = requireNotNull(pages.pageGeometry(0)).source
                            val sourceAspect = source.height() / source.width()
                            assertTrue("The owned fixture must exercise a tall page", sourceAspect > 2f)
                            assertEquals("Fit preserves the authored crop's aspect", sourceAspect, (bottom - top) / (right - left), .001f)
                            stableFit = shownFit()
                            fitPoints = drawnPoints()
                            val center = fitPoints.last()
                            assertEquals("Fit X follows the measured reference", stableFit.exactCenterX(), center.first, 1f)
                            assertEquals("Fit Y follows the measured reference", stableFit.exactCenterY(), center.second, 1f)
                            assertEquals((left + right) / 2f, center.first, .001f)
                            assertEquals((top + bottom) / 2f, center.second, .001f)
                        }
                        for (zoom in listOf(1f, 1.6f)) {
                            if (zoom != 1f) {
                                lateinit var priorImage: ReaderPageImage
                                scenario.onActivity {
                                    priorImage = requireNotNull(fixture.reader.pageImages[0])
                                    fixture.reader.updateViewport(ViewportState(zoom = zoom, centerX = .63f, centerY = .44f))
                                }
                                // The owned tall, single page crosses a render tier: settle that
                                // actual replacement before testing visibility-only identity retention.
                                await("the explicit user zoom's legitimate raster refinement") {
                                    val current = fixture.reader.pageImages[0]
                                    current != null && current !== priorImage && current.renderWidth > priorImage.renderWidth &&
                                        settledRaster() && fixture.reader.viewport.zoom == zoom
                                }
                                frames()
                            }
                            lateinit var before: Snapshot
                            scenario.onActivity { before = snapshot() }
                            if (android.os.Build.VERSION.SDK_INT >= 30) {
                                applySafeInsets(captionVisible = false)
                                frames()
                                scenario.onActivity { unchanged(before) }
                                applySafeInsets()
                                frames()
                                scenario.onActivity { unchanged(before) }
                            }
                            toggle(false)
                            scenario.onActivity { assertFalse(control("Home").isShown); unchanged(before) }
                            bandGesture(intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL))
                            frames()
                            scenario.onActivity { assertFalse(control("Home").isShown); unchanged(before) }
                            bandGesture(intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), drag = true)
                            frames()
                            scenario.onActivity { assertFalse(control("Home").isShown); unchanged(before) }
                            // Only a completed ordinary tap in the band reveals the controls.
                            bandGesture(intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP))
                            await("band tap reveals the existing controls") { control("Home").isShown }
                            frames()
                            scenario.onActivity { unchanged(before) }
                            toggle(false)
                            toggle(true)
                            scenario.onActivity { unchanged(before) }
                        }
                        // An inactive route must not accept a new band gesture. Its normal
                        // detail retirement/reactivation is separate from visibility-only snapshots.
                        lateinit var coveredPose: ViewportState
                        var coveredRevision = 0L
                        toggle(false)
                        scenario.onActivity {
                            coveredPose = fixture.reader.viewport; coveredRevision = fixture.reader.pagePositionRevision
                            routeActive = false; route.bind(false)
                        }
                        frames()
                        bandGesture(intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), requireAdmission = false)
                        frames()
                        scenario.onActivity {
                            assertFalse(control("Home").isShown)
                            assertEquals(coveredPose, fixture.reader.viewport)
                            assertEquals(coveredRevision, fixture.reader.pagePositionRevision)
                            routeActive = true; route.bind(true)
                        }
                        await("reactivated reading viewport") { settledRaster() && !control("Home").isShown }
                        toggle(true)

                        // Resize the mounted route itself, not a synthetic Configuration. Keep
                        // the user's pose while allowing legitimate resize-driven detail work.
                        var originalWidth = 0; var originalHeight = 0
                        var originalParamWidth = 0; var originalParamHeight = 0
                        var targetWidth = 0; var targetHeight = 0
                        lateinit var resizePose: ViewportState
                        fun assertResizedPose() {
                            val actual = fixture.reader.viewport
                            assertEquals("Resize retains user zoom", resizePose.zoom, actual.zoom, 0f)
                            assertEquals("Resize retains rotation", resizePose.rotation, actual.rotation)
                            assertEquals("Resize retains the horizontal center", resizePose.centerX, actual.centerX, 0f)
                            // The vertical center is reprojected through the new fit in Float page coordinates.
                            val corners = drawnPoints()
                            val heightPx = corners[2].second.toDouble() - corners[0].second
                            assertTrue("Expected a positive mounted page height: $heightPx", heightPx > 0.0)
                            val driftPx = kotlin.math.abs(actual.centerY.toDouble() - resizePose.centerY) * heightPx
                            assertTrue("Resize moved centerY from ${resizePose.centerY} to ${actual.centerY} by $driftPx px",
                                driftPx < 0.5)
                            assertTrue("Mounted page must fit the shown controls at the pre-resize pose", hasShownFit(resizePose))
                        }
                        var resizePage = 0; var resizeFraction = 0f; var resizeRevision = 0L
                        scenario.onActivity {
                            originalWidth = route.view.width; originalHeight = route.view.height
                            originalParamWidth = route.view.layoutParams.width; originalParamHeight = route.view.layoutParams.height
                            targetWidth = (originalWidth * .8f).toInt().coerceAtLeast(1)
                            targetHeight = (originalHeight * .85f).toInt().coerceAtLeast(1)
                            resizePose = fixture.reader.viewport; resizePage = fixture.reader.anchorPage
                            resizeFraction = fixture.reader.pageFraction; resizeRevision = fixture.reader.pagePositionRevision
                            route.view.layoutDirection = View.LAYOUT_DIRECTION_RTL
                            route.view.layoutParams = route.view.layoutParams.apply { width = targetWidth; height = targetHeight }
                        }
                        applySafeInsets()
                        await("mounted smaller RTL reading viewport") {
                            route.view.width == targetWidth && route.view.height == targetHeight && settledRaster() &&
                                hasShownFit()
                        }
                        frames()
                        lateinit var resized: Snapshot
                        scenario.onActivity {
                            assertEquals(View.LAYOUT_DIRECTION_RTL, route.view.layoutDirection)
                            assertResizedPose()
                            assertEquals(resizePage, fixture.reader.anchorPage)
                            assertEquals(resizeFraction, fixture.reader.pageFraction, 0f)
                            assertEquals(resizeRevision, fixture.reader.pagePositionRevision)
                            resized = snapshot()
                        }
                        toggle(false)
                        scenario.onActivity { unchanged(resized) }
                        toggle(true)
                        scenario.onActivity {
                            unchanged(resized)
                            route.view.layoutDirection = View.LAYOUT_DIRECTION_LTR
                            route.view.layoutParams = route.view.layoutParams.apply {
                                width = originalParamWidth; height = originalParamHeight
                            }
                        }
                        applySafeInsets()
                        await("restored mounted LTR reading viewport") {
                            route.view.width == originalWidth && route.view.height == originalHeight && settledRaster()
                        }
                        scenario.onActivity {
                            assertEquals(View.LAYOUT_DIRECTION_LTR, route.view.layoutDirection)
                            assertResizedPose()
                            assertEquals(resizePage, fixture.reader.anchorPage)
                            assertEquals(resizeFraction, fixture.reader.pageFraction, 0f)
                            assertEquals(resizeRevision, fixture.reader.pagePositionRevision)
                            fixture.reader.updateViewport(ViewportState(zoom = 2f))
                        }
                        await("centered 2x displayed PDF") {
                            fixture.reader.viewport == ViewportState(zoom = 2f) && settledRaster() &&
                                pages.pageVisibleRegion(0) == null && fixture.reader.pageDetails[0] == null
                        }
                        frames()
                        lateinit var zoomed: Snapshot
                        lateinit var copyArea: Rect
                        lateinit var rows: List<Int>
                        fun pair(ink: Int, paper: Int) = (0..16 step 8).all { shift ->
                            (ink ushr shift and 255) < 112 && (paper ushr shift and 255) > 216
                        }
                        scenario.onActivity {
                            zoomed = snapshot()
                            assertSame(zoomed.image.bitmap, zoomed.bitmap)
                            assertNull("The side rule uses full PDF coordinates", zoomed.image.crop)
                            // This fixture qualifies base pixels; it does not need a new detail tile.
                            assertNull(pages.pageVisibleRegion(0))
                            assertNull("The source witness must come from the base without a detail overlay", zoomed.detail)
                            val center = fitPoints.last()
                            val doubled = fitPoints.map { (x, y) ->
                                (center.first + 2f * (x - center.first)) to (center.second + 2f * (y - center.second))
                            }
                            for ((actual, expected) in zoomed.points.zip(doubled)) {
                                assertEquals("2x keeps the fit anchor X", expected.first, actual.first, 1f)
                                assertEquals("2x keeps the fit anchor Y", expected.second, actual.second, 1f)
                            }
                            val (left, top) = doubled.first()
                            val (right, bottom) = doubled[3]
                            fun column(pdfX: Int) = (left + (right - left) * pdfX / 600f).toInt()
                            val x = column(6)
                            val neighbor = column(18)
                            assertTrue("Rule and adjacent paper must resolve separately", neighbor > x)
                            val bars = listOf(bounds(outerControl("Home")), bounds(outerControl("Export")))
                            val safe = Rect().also(route.view::getWindowVisibleDisplayFrame)
                            val origin = IntArray(2).also(route.view::getLocationOnScreen)
                            safe.offset(-origin[0], -origin[1])
                            assertTrue(safe.intersect(bounds(pages.parent as View)))
                            fun exposed(y: Int): Boolean {
                                val strip = Rect(x, y - 1, neighbor + 1, y + 2)
                                return safe.contains(strip) && y - 1 > top && y + 2 < bottom &&
                                    bars.none { Rect.intersects(it, strip) }
                            }
                            // Stay below the safe-area backing above the header. The dock may leave
                            // its clear strip above or below it, depending on its measured height.
                            val upper = (stableFit.top - 2 downTo bars.first().bottom + 2).firstOrNull(::exposed)
                            val lower = (stableFit.bottom + 1 until safe.bottom - 1).firstOrNull(::exposed)
                            rows = listOf(requireNotNull(upper) { "No unobstructed authored upper band" },
                                center.second.toInt(), requireNotNull(lower) { "No unobstructed authored lower band" })
                            assertTrue(stableFit.contains(x, rows[1]) && exposed(rows[1]))
                            copyArea = Rect(x, rows.first() - 1, neighbor + 1, rows.last() + 2)
                            val raster = zoomed.bitmap
                            for (row in rows) for (y in row - 1..row + 1) {
                                val sourceY = ((y + .5f - top) / (bottom - top) * raster.height).toInt()
                                assertTrue("PDF base must contain the rule and neighboring paper at row $y",
                                    pair(raster.getPixel(raster.width * 6 / 600, sourceY),
                                        raster.getPixel(raster.width * 18 / 600, sourceY)))
                            }
                        }
                        fun checkBands(shown: Boolean) {
                            lateinit var window: Rect
                            fun windowRect() = Rect(copyArea).apply {
                                val at = IntArray(2).also(route.view::getLocationInWindow)
                                offset(at[0], at[1])
                            }
                            fun fence() {
                                assertTrue(route.view.hasWindowFocus())
                                assertEquals(shown, control("Home").isShown)
                                assertEquals(shown, control("Export").isShown)
                                unchanged(zoomed)
                                assertEquals(window, windowRect())
                                if (shown) for (label in listOf("Home", "Export")) {
                                    val bar = bounds(outerControl(label))
                                    for (y in rows) assertFalse("Shown chrome obstructs the rule probe",
                                        Rect.intersects(bar, Rect(copyArea.left, y - 1, copyArea.right, y + 2)))
                                }
                            }
                            val result = java.util.concurrent.CompletableFuture<List<List<Boolean>>>()
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                window = windowRect()
                                fence()
                                val image = Bitmap.createBitmap(window.width(), window.height(), Bitmap.Config.ARGB_8888)
                                try {
                                    PixelCopy.request(activity.window, window, image, { status ->
                                        try {
                                            check(status == PixelCopy.SUCCESS) { "Window PixelCopy status $status" }
                                            result.complete(rows.map { row -> (-1..1).map { dy ->
                                                val y = row + dy - copyArea.top
                                                pair(image.getPixel(0, y), image.getPixel(image.width - 1, y))
                                            } })
                                        } catch (failure: Throwable) { result.completeExceptionally(failure) }
                                        finally { image.recycle() }
                                    }, Handler(Looper.getMainLooper()))
                                } catch (failure: Throwable) { image.recycle(); throw failure }
                            }
                            val samples = result.get(5, TimeUnit.SECONDS)
                            scenario.onActivity { fence() }
                            assertTrue("The interior rule must stay anchored", samples[1].all { it })
                            assertTrue("The upper band follows controls visibility: ${samples[0]}",
                                samples[0].all { it == !shown })
                            assertTrue("Unobstructed lower artwork stays visible with controls shown=$shown: ${samples[2]}",
                                samples[2].all { it })
                        }
                        checkBands(true)
                        toggle(false)
                        checkBands(false)
                        toggle(true)
                        checkBands(true)
                        // Use the already verified PDF band, with events routed through the mounted root.
                        fun pointer(action: Int, x: Float, y: Float, down: Long): Long {
                            var time = 0L
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                assertTrue(route.view.hasWindowFocus())
                                time = SystemClock.uptimeMillis()
                                val event = MotionEvent.obtain(down, time, action, x, y, 0).apply {
                                    source = InputDevice.SOURCE_TOUCHSCREEN
                                }
                                try { assertTrue("Reader rejected pointer action $action", route.view.dispatchTouchEvent(event)) }
                                finally { event.recycle() }
                            }
                            return time
                        }
                        fun tap(x: Float, y: Float): Long {
                            val down = SystemClock.uptimeMillis()
                            pointer(MotionEvent.ACTION_DOWN, x, y, down)
                            return pointer(MotionEvent.ACTION_UP, x, y, down)
                        }
                        fun twoTaps(x: Float, y: Float, afterReveal: () -> Unit) {
                            scenario.onActivity {
                                assertFalse(control("Home").isShown)
                                val corners = drawnPoints()
                                assertTrue(x > corners[0].first && x < corners[3].first &&
                                    y > corners[0].second && y < corners[3].second && !stableFit.contains(x.toInt(), y.toInt()))
                            }
                            val up = tap(x, y)
                            SystemClock.sleep(80)
                            val down = SystemClock.uptimeMillis()
                            scenario.onActivity {
                                assertTrue("First release must reveal chrome before the next DOWN", control("Home").isShown)
                                afterReveal()
                            }
                            val second = pointer(MotionEvent.ACTION_DOWN, x, y, down)
                            pointer(MotionEvent.ACTION_UP, x, y, down)
                            assertTrue("Second DOWN missed the double-tap window",
                                second - up < ViewConfiguration.getDoubleTapTimeout())
                        }

                        // The same coordinate is first authored page, then the real File info action.
                        lateinit var title: View
                        lateinit var titleHit: Rect
                        scenario.onActivity {
                            title = control("${fixture.reader.currentTitle}, File info")
                            val corners = drawnPoints()
                            titleHit = bounds(title)
                            assertTrue(title.isEnabled && titleHit.intersect(corners[0].first.toInt() + 1,
                                corners[0].second.toInt() + 1, corners[3].first.toInt(), stableFit.top))
                        }
                        toggle(false)
                        twoTaps(titleHit.exactCenterX(), titleHit.exactCenterY()) {
                            assertTrue(title.isShown && bounds(title).contains(titleHit))
                            assertTrue(panelRequests.isEmpty())
                        }
                        await("second DOWN invokes File info exactly once") { panelRequests == listOf("details") }
                        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong())
                        scenario.onActivity {
                            assertTrue(control("Home").isShown)
                            unchanged(zoomed)
                        }
                        toggle(false)

                        val x = stableFit.exactCenterX()
                        val bandY = rows.last() + .5f
                        val travel = stableFit.height() / 8f
                        val fingerY = bandY - travel
                        val down = SystemClock.uptimeMillis()
                        scenario.onActivity { activity ->
                            assertTrue(travel > ViewConfiguration.get(activity).scaledTouchSlop)
                        }
                        pointer(MotionEvent.ACTION_DOWN, x, bandY, down)
                        pointer(MotionEvent.ACTION_MOVE, x, fingerY, down)
                        fun sourceYAt(y: Float): Float {
                            val points = drawnPoints()
                            return (y - points[0].second) / (points[2].second - points[0].second)
                        }
                        val oldHeight = zoomed.points[2].second - zoomed.points[0].second
                        val underFinger = (bandY - zoomed.points[0].second) / oldHeight
                        await("lower band drag pans the same PDF beneath the finger") {
                            val pose = fixture.reader.viewport
                            !control("Home").isShown && fixture.reader.anchorPage == zoomed.page &&
                                pose.zoom == 2f && pose.centerY > zoomed.pose.centerY && pages.displayedPagePose(0) == pose &&
                                kotlin.math.abs(sourceYAt(fingerY) - underFinger) * oldHeight <= 1.5f
                        }
                        // Change only F while the actual root-space finger is held over this source point.
                        val extraBottom = (stableFit.height() / 12).coerceAtLeast(1)
                        applySafeInsets(bottom = 40 + extraBottom)
                        await("fit-only shrink preserves the held source anchor in the same pane") {
                            val points = drawnPoints()
                            val height = points[2].second - points[0].second
                            bounds(pages) == zoomed.frame && fixture.reader.anchorPage == zoomed.page &&
                                fixture.reader.viewport.zoom == 2f && pages.displayedPagePose(0) == fixture.reader.viewport &&
                                kotlin.math.abs(height - (oldHeight - 2f * extraBottom)) <= 1.5f &&
                                kotlin.math.abs(sourceYAt(fingerY) - underFinger) * height <= 1.5f
                        }
                        lateinit var shrunk: Snapshot
                        scenario.onActivity { shrunk = snapshot() }
                        applySafeInsets(bottom = 40 + extraBottom)
                        frames()
                        scenario.onActivity { unchanged(shrunk) } // Repeated delivery must not move or recommit the page.
                        SystemClock.sleep(120) // Stationary release keeps fling velocity out of the keyboard anchor check.
                        pointer(MotionEvent.ACTION_MOVE, x, fingerY, down)
                        pointer(MotionEvent.ACTION_UP, x, fingerY, down)
                        applySafeInsets()
                        await("original fit restored after authored band drag") {
                            settledRaster() && !control("Home").isShown &&
                                kotlin.math.abs(drawnPoints()[2].second - drawnPoints()[0].second - oldHeight) <= 1.5f
                        }

                        val clearY = rows.first() + .5f
                        tap(x, clearY)
                        await("authored upper band reveals controls") { control("Home").isShown }
                        var keyboardAnchor = 0f
                        setFixtureTouchMode(false)
                        scenario.onActivity { activity ->
                            assertTrue(pages.requestFocusFromTouch())
                            assertTrue(pages.hasFocus())
                            assertFalse("Ctrl+= must exercise keyboard mode", pages.isInTouchMode)
                            assertTrue("The asymmetric fit must distinguish the keyboard pivot from the pane midpoint",
                                kotlin.math.abs(stableFit.exactCenterY() - bounds(pages).exactCenterY()) * .25f > 1.5f)
                            keyboardAnchor = sourceYAt(stableFit.exactCenterY())
                            val time = SystemClock.uptimeMillis()
                            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                                val accepted = activity.dispatchKeyEvent(KeyEvent(time, SystemClock.uptimeMillis(), action,
                                    KeyEvent.KEYCODE_EQUALS, 0, KeyEvent.META_CTRL_ON))
                                if (action == KeyEvent.ACTION_DOWN) assertTrue("Reader must own Ctrl+=", accepted)
                            }
                        }
                        await("keyboard zoom keeps the fit-center source point on the same page") {
                            val pose = fixture.reader.viewport
                            fixture.reader.anchorPage == zoomed.page && pose.zoom == 2.5f && pages.displayedPagePose(0) == pose &&
                                settledRaster() && kotlin.math.abs(sourceYAt(stableFit.exactCenterY()) - keyboardAnchor) *
                                (drawnPoints()[2].second - drawnPoints()[0].second) <= 1.5f
                        }
                        setFixtureTouchMode(true)
                        toggle(false)
                        twoTaps(x, clearY) {
                            assertFalse(bounds(outerControl("Home")).contains(x.toInt(), clearY.toInt()))
                            assertFalse(bounds(outerControl("Export")).contains(x.toInt(), clearY.toInt()))
                        }
                        await("unobstructed second DOWN restores hidden chrome and completes the page double tap") {
                            fixture.reader.viewport.zoom == 1f && pages.displayedPagePose(0) == fixture.reader.viewport &&
                                fixture.reader.anchorPage == zoomed.page && !control("Home").isShown && settledRaster()
                        }
                        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong())
                        scenario.onActivity {
                            assertFalse("No delayed single tap may reveal chrome", control("Home").isShown)
                            assertEquals(1f, fixture.reader.viewport.zoom, 0f)
                            assertEquals(listOf("details"), panelRequests)
                        }
                        toggle(true)
                        scenario.onActivity { fixture.reader.choosePageView(false) }
                        await("Normal mode restores its full surface") {
                            !fixture.reader.horizontalPages && settledRaster() && bounds(pages) == ordinaryFrame
                        }
                        scenario.onActivity { assertEquals(bounds(pages.parent as View), bounds(pages)) }
                    } finally {
                        try { scenario.onActivity { collector?.cancel(); if (created) route.dispose() } }
                        finally { originalTouchMode?.let { instrumentation.setInTouchMode(it) } }
                    }
                }
            }
        }
    }

    private data class PlacedPublication(val page: Int, val left: Int, val width: Int, val gap: Int,
        val viewportWidth: Int, val pose: ViewportState, val fraction: Float, val saved: Pair<Int, Float>?)

    /** Retires only this fixture's queued callbacks and page owner, including assertion failures. */
    private class ViewportCleanup : AutoCloseable {
        @Volatile var closed = false
            private set
        var pages: NativeReaderPages? = null
        private val callbacks = ArrayList<Pair<View, Runnable>>()

        fun post(view: View, action: () -> Unit) {
            if (closed) return
            val callback = Runnable { if (!closed) action() }
            callbacks += view to callback
            view.post(callback)
        }

        fun afterFrames(view: View, count: Int, action: () -> Unit) {
            if (closed) return
            val callback = object : Runnable {
                var remaining = count
                override fun run() {
                    if (closed) return
                    if (--remaining == 0) action() else view.postOnAnimation(this)
                }
            }
            callbacks += view to callback
            view.postOnAnimation(callback)
        }

        override fun close() {
            closed = true
            val failure = AtomicReference<Throwable>()
            val release = Runnable {
                fun attempt(action: () -> Unit) {
                    try { action() } catch (problem: Throwable) {
                        val first = failure.get()
                        if (first == null) failure.set(problem) else first.addSuppressed(problem)
                    }
                }
                callbacks.forEach { (view, callback) -> attempt { view.removeCallbacks(callback) } }
                callbacks.clear()
                val owned = pages
                pages = null
                if (owned != null) {
                    attempt { owned.dispose() }
                    attempt { (owned.parent as? ViewGroup)?.removeView(owned) }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) release.run()
            else InstrumentationRegistry.getInstrumentation().runOnMainSync(release)
            failure.get()?.let { throw it }
        }
    }
}
