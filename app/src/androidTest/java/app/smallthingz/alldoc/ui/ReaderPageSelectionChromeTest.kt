package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import smallthingz.ui.components.NativeMaterialButtonView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.IdentityHashMap
import kotlin.math.min
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Native route/chrome integration with isolated models and synthetic document content.
 * These cases preserve page and worksheet overlay geometry, keyboard and error-space contracts,
 * without changing device font settings. Text-size fixtures are explicitly local to this route.
 */
@RunWith(AndroidJUnit4::class)
class ReaderPageSelectionChromeTest {
    private data class Viewport(val width: Int, val height: Int, val textScale: Float)
    private val viewports = listOf(Viewport(320, 500, 1f), Viewport(240, 400, 2f), Viewport(500, 320, 1f))

    @Test fun focusedPageSelectionReturnPreservesRealChromeAndViewport() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        for (horizontal in listOf(false, true)) ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                android.graphics.Canvas(this).drawText("FIRST SECOND", 40f, 210f,
                    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK; textSize = 24f
                    })
            }
            fixture.act { model ->
                setModel(model, "info", ReaderModel::info,
                    DocumentInfo("Selection focus fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
                setModel(model, "readerVisible", ReaderModel::readerVisible, true)
                setModel(model, "currentTitle", ReaderModel::currentTitle, "Selection focus fixture")
                setModel(model, "horizontalPages", ReaderModel::horizontalPages, horizontal)
                setModel(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(bitmap)))
                setModel(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 1f))
                setModel(model, "pageText", ReaderModel::pageText, mapOf(0 to PageText("FIRST SECOND",
                    listOf(TextBox(0, 5, .1f, .4f, .48f, .6f), TextBox(6, 12, .55f, .4f, .95f, .6f)))))
            }
            var fixtureFailure: Throwable? = null
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    var collector: Job? = null
                    var mounted = false
                    var homeCalls = 0
                    var originalTouchMode: Boolean? = null
                    var primaryFailure: Throwable? = null
                    fun main(block: (app.smallthingz.alldoc.ReaderTestActivity) -> Unit) = scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        assertTrue(activity.window.decorView.hasWindowFocus())
                        block(activity)
                    }
                    fun await(label: String, condition: () -> Boolean) {
                        val deadline = SystemClock.uptimeMillis() + 15_000
                        while (true) {
                            var ready = false
                            main { ready = condition() }
                            if (ready) return
                            assertTrue("Selection focus route did not settle: $label", SystemClock.uptimeMillis() < deadline)
                            SystemClock.sleep(25)
                        }
                    }
                    fun frames() {
                        instrumentation.waitForIdleSync()
                        val ready = java.util.concurrent.CountDownLatch(1)
                        main { route.view.postOnAnimation { route.view.postOnAnimation { ready.countDown() } } }
                        assertTrue("Selection focus return did not reach two frames",
                            ready.await(2, java.util.concurrent.TimeUnit.SECONDS))
                        instrumentation.waitForIdleSync()
                    }
                    fun control(name: String) = requireNotNull(views(chrome).firstOrNull {
                        it.contentDescription?.toString() == name
                    })
                    fun copyTarget(activity: ReaderTestActivity): View? {
                        val label = activity.testViewWindows().firstNotNullOfOrNull { nativeTestTextAction(it, "Copy") }
                        return generateSequence(label) { it.parent as? View }.firstOrNull { it.isFocusable }
                    }
                    fun key(code: Int) = main { activity ->
                        val now = SystemClock.uptimeMillis()
                        assertTrue(activity.window.callback.dispatchKeyEvent(KeyEvent(now, now,
                            KeyEvent.ACTION_DOWN, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)))
                        activity.window.callback.dispatchKeyEvent(KeyEvent(now, SystemClock.uptimeMillis(),
                            KeyEvent.ACTION_UP, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                    }
                    data class Placement(val page: Int, val fraction: Float,
                        val viewport: app.smallthingz.alldoc.state.ViewportState,
                        val pages: Rect, val row: Rect, val geometry: NativePageGeometry,
                        val pose: app.smallthingz.alldoc.state.ViewportState, val bitmap: Bitmap)
                    fun placement(): Placement {
                        val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        assertFalse(pages.isLayoutRequested || row.isLayoutRequested || pages.isComputingLayout ||
                            pages.hasPendingAdapterUpdates())
                        val geometry = requireNotNull(pages.pageGeometry(0))
                        return Placement(fixture.reader.anchorPage, fixture.reader.pageFraction, fixture.reader.viewport,
                            bounds(pages), bounds(row), geometry.copy(source = android.graphics.RectF(geometry.source)),
                            requireNotNull(pages.displayedPagePose(0)), requireNotNull(pages.displayedPageBitmap(0)))
                    }
                    try {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            route = NativeReaderDocumentRoute(activity, fixture.reader, { homeCalls++ }, {}, {})
                            mounted = true
                            activity.setContentView(route.view)
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                            pages = views(route.view).filterIsInstance<NativeReaderPages>().single()
                            chrome = views(route.view).filterIsInstance<NativeDocumentChrome>().single()
                            originalTouchMode = pages.isInTouchMode
                        }
                        await("real page and header/dock") {
                            pages.pageGeometry(0) != null && pages.displayedPageBitmap(0) != null &&
                                control("Home").isShown && control("Reading appearance").isShown
                        }
                        for (shown in listOf(false, true)) for (back in listOf(false, true)) {
                            instrumentation.setInTouchMode(true)
                            await("pointer selection mode") { pages.isInTouchMode }
                            var downTime = 0L
                            var x = 0f; var y = 0f
                            main {
                                val geometry = requireNotNull(pages.pageGeometry(0))
                                val row = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                                val point = geometry.itemAt(.25f, .5f * geometry.fullHeight)
                                x = row.left + point.x; y = row.top + point.y
                                assertTrue(x in 0f..pages.width.toFloat() && y in 0f..pages.height.toFloat())
                                downTime = SystemClock.uptimeMillis()
                                val event = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
                                try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
                            }
                            try {
                                SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
                                main {
                                    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
                                    try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                                }
                            } catch (failure: Throwable) {
                                runCatching {
                                    main {
                                        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0)
                                        try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                                    }
                                }.exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
                                throw failure
                            }
                            await("live Copy action") { pages.hasActiveSelection(fixture.reader.documentId) &&
                                copyTarget(pages.context as ReaderTestActivity) != null }
                            instrumentation.setInTouchMode(false)
                            await("keyboard selection mode") { !pages.isInTouchMode }
                            main { assertTrue(pages.requestFocusFromTouch()) }
                            key(KeyEvent.KEYCODE_TAB) // Live selection handler routes this Tab to Copy.
                            await("Copy keyboard focus") { copyTarget(pages.context as ReaderTestActivity)?.hasFocus() == true }
                            main {
                                if (control("Home").isShown != shown) chrome.toggleFromDocumentTap(fixture.reader.documentId)
                            }
                            frames()
                            await("stable selection visibility") {
                                control("Home").isShown == shown && control("Reading appearance").isShown == shown &&
                                    copyTarget(pages.context as ReaderTestActivity)?.hasFocus() == true && !pages.isLayoutRequested
                            }
                            lateinit var before: Placement
                            main {
                                assertFalse(chrome.hasOpenDialog())
                                assertFalse(views(route.view).any { it.isShown && it.contentDescription == "Find in document" })
                                val insets = requireNotNull(androidx.core.view.ViewCompat.getRootWindowInsets(route.view))
                                assertFalse(insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()))
                                assertTrue(pages.hasActiveSelection(fixture.reader.documentId))
                                assertFalse(pages.hasFocus())
                                before = placement()
                            }
                            if (back) main { assertTrue("Commit the production reader Back path", route.handleBack()) }
                            else key(KeyEvent.KEYCODE_ESCAPE)
                            frames()
                            main {
                                assertFalse(pages.hasActiveSelection(fixture.reader.documentId))
                                assertTrue("Selection cancellation restores Pages keyboard focus", pages.isFocused)
                                assertNull(copyTarget(it))
                                assertEquals("Header visibility survives selection cancellation", shown, control("Home").isShown)
                                assertEquals("Dock visibility survives selection cancellation", shown, control("Reading appearance").isShown)
                                assertEquals("Cancellation preserves page geometry and viewport", before, placement())
                                assertEquals(0, homeCalls)
                            }
                            if (!shown) {
                                key(KeyEvent.KEYCODE_TAB)
                                frames()
                                await("deliberate Tab reveals and focuses Home") {
                                    control("Home").isShown && control("Home").isFocused && control("Reading appearance").isShown
                                }
                                main {
                                    assertEquals(before.page, fixture.reader.anchorPage)
                                    assertEquals(before.fraction, fixture.reader.pageFraction, 0f)
                                    assertEquals(before.viewport, fixture.reader.viewport)
                                    assertEquals(before.pages, bounds(pages))
                                    assertEquals(0, homeCalls)
                                }
                            }
                        }
                    } catch (failure: Throwable) {
                        primaryFailure = failure
                        throw failure
                    } finally {
                        val cleanupFailures = mutableListOf<Throwable>()
                        runCatching { scenario.onActivity { collector?.cancel() } }
                            .exceptionOrNull()?.let(cleanupFailures::add)
                        runCatching { scenario.onActivity { if (mounted) route.dispose() } }
                            .exceptionOrNull()?.let(cleanupFailures::add)
                        runCatching { originalTouchMode?.let(instrumentation::setInTouchMode) }
                            .exceptionOrNull()?.let(cleanupFailures::add)
                        if (cleanupFailures.isNotEmpty()) {
                            val primary = primaryFailure ?: cleanupFailures.removeAt(0)
                            cleanupFailures.filter { it !== primary }.forEach(primary::addSuppressed)
                            if (primaryFailure == null) throw primary
                        }
                    }
                }
            } catch (failure: Throwable) {
                fixtureFailure = failure
                throw failure
            } finally {
                try { if (!bitmap.isRecycled) bitmap.recycle() }
                catch (cleanup: Throwable) {
                    val primary = fixtureFailure
                    if (primary == null) throw cleanup
                    if (cleanup !== primary) primary.addSuppressed(cleanup)
                }
            }
        }
    }

    @Test fun pageSelectionStaysOutsideRealHeaderAndDockAcrossLiveResize() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        val bitmap = Bitmap.createBitmap(400, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        fixture.act { model ->
            setModel(model, "info", ReaderModel::info, DocumentInfo("Selection chrome fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
            setModel(model, "readerVisible", ReaderModel::readerVisible, true)
            setModel(model, "currentTitle", ReaderModel::currentTitle, "Selection chrome fixture")
            setModel(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(bitmap)))
            setModel(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 4f))
            ReaderModel::class.java.getDeclaredField("pageFraction").apply { isAccessible = true }.setFloat(model, .1f)
        }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var activity: ReaderTestActivity
                lateinit var host: FrameLayout
                lateinit var pages: NativeReaderPages
                var collector: Job? = null
                var mounted = false
                val originalTextPixels = IdentityHashMap<TextView, Float>()
                fun main(block: () -> Unit) = scenario.onActivity { owner ->
                    owner.verifyTestDisplay()
                    check(owner === activity && !owner.isDestroyed && !owner.isFinishing)
                    check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    block()
                }
                fun await(label: String, predicate: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 15_000
                    while (true) {
                        var ready = false
                        main { ready = predicate() }
                        if (ready) return
                        assertTrue("Native page chrome did not settle: $label", SystemClock.uptimeMillis() < deadline)
                        SystemClock.sleep(25)
                    }
                }
                fun chrome(description: String) = views(route.view).firstOrNull { it.isShown &&
                    (it.contentDescription?.toString() == description || (description == "File info" && it is TextView &&
                        it.contentDescription?.toString() == "${it.text}, File info")) }
                fun action(label: String): View? = activity.testViewWindows().firstNotNullOfOrNull { root ->
                    nativeTestTextAction(root, label)
                }
                try {
                    scenario.onActivity { owner ->
                        activity = owner; owner.verifyTestDisplay()
                        route = NativeReaderDocumentRoute(owner, fixture.reader, {}, {}, {})
                        mounted = true
                        host = FrameLayout(owner)
                        val density = owner.resources.displayMetrics.density
                        host.addView(route.view, FrameLayout.LayoutParams((320 * density).toInt(), (500 * density).toInt()))
                        owner.setContentView(host)
                        collector = owner.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await("page and real chrome") {
                        pages = views(route.view).filterIsInstance<NativeReaderPages>().single()
                        pages.pageGeometry(0) != null && chrome("File info") != null && chrome("Reading appearance") != null
                    }
                    var firstY = 0f
                    var text: PageText? = null
                    main {
                        val page = requireNotNull(pages.findViewHolderForAdapterPosition(0)).itemView
                        val pageBounds = bounds(page)
                        val density = pages.resources.displayMetrics.density
                        firstY = bounds(requireNotNull(chrome("File info"))).bottom + 12 * density
                        val lastY = bounds(requireNotNull(chrome("Reading appearance"))).top - 16 * density
                        assertTrue("Fixture page must span both chrome boundaries", firstY > pageBounds.top && lastY < pageBounds.bottom)
                        fun box(start: Int, end: Int, y: Float) = TextBox(start, end, .2f,
                            (y - 4 * density - pageBounds.top) / pageBounds.height(), .8f,
                            (y + 4 * density - pageBounds.top) / pageBounds.height())
                        text = PageText("Upper\nLower", listOf(box(0, 5, firstY), box(6, 11, lastY)))
                    }
                    fixture.act { setModel(it, "pageText", ReaderModel::pageText, mapOf(0 to requireNotNull(text))) }
                    main { route.bind(true) }
                    val downTime = SystemClock.uptimeMillis()
                    fun pointer(action: Int) = main {
                        check(pages.isAttachedToWindow && pages.hasWindowFocus())
                        val origin = IntArray(2).also(pages::getLocationOnScreen)
                        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                            pages.width / 2f, firstY - origin[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                        try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    try {
                        pointer(MotionEvent.ACTION_DOWN)
                        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
                        pointer(MotionEvent.ACTION_UP)
                    } catch (failure: Throwable) {
                        runCatching { pointer(MotionEvent.ACTION_CANCEL) }
                        throw failure
                    }
                    await("page selection actions") { action("Copy") != null && action("Select all") != null }
                    main { assertTrue(requireNotNull(action("Select all")).performClick()) }
                    for (viewport in viewports) {
                        var width = 0; var height = 0
                        main {
                            val density = activity.resources.displayMetrics.density
                            width = min((viewport.width * density).toInt(), host.width)
                            height = min((viewport.height * density).toInt(), host.height)
                            if (viewport.width > viewport.height) assertTrue("Landscape fixture must remain wider than tall", width > height)
                            route.view.layoutParams = FrameLayout.LayoutParams(width, height)
                            // This scales the real header and dock locally. The independent native
                            // toolbar test covers Android configuration fontScale for action menus.
                            views(route.view).filterIsInstance<TextView>().forEach { view ->
                                val original = originalTextPixels.getOrPut(view) { view.textSize }
                                view.setTextSize(TypedValue.COMPLEX_UNIT_PX, original * viewport.textScale)
                            }
                            route.bind(true)
                        }
                        await("complete selection targets outside enlarged chrome at $viewport") {
                            if (route.view.width != width || route.view.height != height || route.view.isLayoutRequested) false
                            else {
                                val header = bounds(requireNotNull(chrome("File info")))
                                val dock = bounds(requireNotNull(chrome("Reading appearance")))
                                val viewportBounds = bounds(route.view)
                                val minimum = 48 * pages.resources.displayMetrics.density - 1
                                listOf("Copy", "Select all", "Clear").all { label ->
                                    val target = action(label)
                                    if (target == null) false else {
                                        val full = bounds(target); val visible = Rect()
                                        val hasVisibleBounds = target.getLocalVisibleRect(visible)
                                        visible.offset(full.left, full.top)
                                        target.isEnabled && hasVisibleBounds && full == visible &&
                                            full.width() >= minimum && full.height() >= minimum && full.top >= header.bottom && full.bottom <= dock.top &&
                                            full.left >= viewportBounds.left && full.right <= viewportBounds.right && textFits(target)
                                    }
                                }
                            }
                        }
                    }
                    main { assertTrue(requireNotNull(action("Clear")).performClick()) }
                    await("page selection cleared") { action("Copy") == null }
                } finally {
                    scenario.onActivity { collector?.cancel(); if (mounted) route.dispose() }
                }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun worksheetSelectionAvoidsTheSharedHeaderAndSheetDockWithoutResizingItsViewport() = withWorksheet { h ->
        h.selectFirstCell()
        for (viewport in viewports) {
            h.resize(viewport)
            h.showControls()
            h.await("selection controls outside shared chrome at $viewport") { h.selectionFitsChrome() }
            h.onMain { h.assertSelectionGeometry() }
        }
        var needsKeyboardEntry = false
        h.onMain { needsKeyboardEntry = it.window.decorView.isInTouchMode }
        if (needsKeyboardEntry) h.key(KeyEvent.KEYCODE_TAB)
        h.await("owned Window keyboard entry") { !h.activity.window.decorView.isInTouchMode }
        h.focusWorksheet()
        val before = h.onMainValue { h.selectedCell() }
        assertTrue("The fixture must have a selected cell", before.isNotEmpty())
        val viewport = h.onMainValue { bounds(h.worksheet) }
        h.hideControls()
        h.onMain {
            assertEquals("Hiding chrome must not resize the worksheet", viewport, bounds(h.worksheet))
            assertTrue("Worksheet retains keyboard ownership", h.worksheet.isFocused)
        }
        h.key(KeyEvent.KEYCODE_DPAD_RIGHT)
        h.await("Right advances selection while chrome stays hidden") {
            h.selectedCell().let { it.isNotEmpty() && it != before } && h.worksheet.isFocused && !h.controlsShown()
        }
        h.key(KeyEvent.KEYCODE_TAB)
        h.await("Tab reveals chrome and reaches Home") { h.chrome("Home")?.isFocused == true }
        h.onMain { assertEquals("Revealing chrome must not resize the worksheet", viewport, bounds(h.worksheet)) }
        h.focusWorksheet(); h.hideControls()
        h.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
        // Export is the final enabled action in the native dock.
        h.await("Shift+Tab reaches the final dock action") { h.chrome("Export")?.isFocused == true }
        h.focusWorksheet()
        h.await("selection actions remain outside chrome after keyboard return") { h.selectionFitsChrome() }
        h.onMain { h.assertSelectionGeometry() }
        h.tap(h.onMainValue { h.button("Clear") })
        h.await("Clear removes selection") { h.selectedCell().isEmpty() }
        h.selectFirstCell(); h.focusWorksheet(); h.key(KeyEvent.KEYCODE_ESCAPE)
        h.await("Escape clears the renewed selection") { h.selectedCell().isEmpty() }
    }

    @Test fun worksheetRetryAvoidsTheSharedDockAndReclaimsItsSpaceWhenHidden() = withWorksheet { h ->
        val reason = "Worksheet formatting exceeds the visible-cell limit; zoom in or reduce the print range"
        for (viewport in viewports) {
            h.resize(viewport); h.showControls(); h.publishFailure(reason)
            h.await("unclipped retry outside shared chrome at $viewport") { h.retryFitsChrome(true) }
            val originalViewport = h.onMainValue { bounds(h.worksheet) }
            val dockTop = h.onMainValue { bounds(requireNotNull(h.chrome("Sheet 1"))).top }
            h.onMain { h.assertRetryGeometry(true) }
            h.tap(h.onMainValue { h.retry() })
            h.await("shown retry clears failure") { h.model.sheetsError == null }
            h.publishFailure(reason)
            h.await("retry restored before hiding chrome") { h.retryFitsChrome(true) }
            h.hideControls()
            h.await("retry reclaims hidden dock space") {
                h.retryFitsChrome(false) && bounds(h.retry()).bottom > dockTop + h.dp(48)
            }
            h.onMain {
                h.assertRetryGeometry(false)
                assertEquals("Overlay insets cannot resize the worksheet", originalViewport, bounds(h.worksheet))
                val retained = h.retry()
                h.route.bind(false); retained.performClick()
                assertEquals("A covered route cannot execute retained retry", reason, h.model.sheetsError)
                h.route.bind(true)
            }
            h.await("retry enabled after route resumption") { h.retryFitsChrome(false) }
            h.tap(h.onMainValue { h.retry() })
            h.await("hidden retry clears failure") { h.model.sheetsError == null }
        }
    }

    private fun withWorksheet(block: (Harness) -> Unit) {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            NativeWorksheetRouteTest().open(fixture, NativeWorksheetRouteTest.Workbook())
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                val h = Harness(scenario, fixture)
                try {
                    h.mount()
                    h.await("native worksheet and shared chrome") {
                        h.host.width > 0 && h.host.height > 0 && h.worksheet.isShown &&
                            h.worksheet.width > 0 && h.worksheet.height > 0 && h.chrome("Sheet 1") != null
                    }
                    fixture.await { it.sheetFrame != null && !it.sheetsLoading }
                    block(h)
                } finally { h.dispose() }
            }
        }
    }

    private class Harness(val scenario: ActivityScenario<ReaderTestActivity>, val fixture: ReaderPersistenceTest.Fixture) {
        val model get() = fixture.reader
        lateinit var activity: ReaderTestActivity
        lateinit var route: NativeReaderDocumentRoute
        lateinit var host: FrameLayout
        private var collector: Job? = null
        private val originalTextPixels = IdentityHashMap<TextView, Float>()
        val worksheet: NativeWorksheetView get() = views(route.view).filterIsInstance<NativeWorksheetView>().single()
        fun mount() = scenario.onActivity { owner ->
            activity = owner; owner.verifyTestDisplay()
            route = NativeReaderDocumentRoute(owner, model, {}, {}, {})
            host = FrameLayout(owner)
            host.addView(route.view, FrameLayout.LayoutParams(dp(320), dp(500)))
            owner.setContentView(host)
            collector = owner.lifecycleScope.launch { model.changes.collect { route.bind(true) } }
            route.bind(true)
        }
        fun onMain(block: (ReaderTestActivity) -> Unit) = scenario.onActivity { owner ->
            check(owner === activity && !owner.isDestroyed && !owner.isFinishing)
            owner.verifyTestDisplay()
            check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            block(owner)
        }
        fun <T> onMainValue(block: () -> T): T {
            var value: T? = null; onMain { value = block() }
            @Suppress("UNCHECKED_CAST") return value as T
        }
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
        fun resize(viewport: Viewport) {
            var width = 0; var height = 0
            onMain {
                width = min(dp(viewport.width), host.width); height = min(dp(viewport.height), host.height)
                if (viewport.width > viewport.height) assertTrue("Admitted landscape fixture must remain wider than tall", width > height)
                route.view.layoutParams = FrameLayout.LayoutParams(width, height)
                route.bind(true)
                // This explicitly tests doubled text sizes in the owned route, not a system
                // configuration change. Shared Activity Resources and device settings stay untouched.
                views(route.view).filterIsInstance<TextView>().forEach { text ->
                    val original = originalTextPixels.getOrPut(text) { text.textSize }
                    text.setTextSize(TypedValue.COMPLEX_UNIT_PX, original * viewport.textScale)
                }
            }
            await("resized text-scaled native route") {
                route.view.width == width && route.view.height == height && !route.view.isLayoutRequested &&
                    views(route.view).filterIsInstance<TextView>().all { text ->
                        originalTextPixels[text]?.let { kotlin.math.abs(text.textSize - it * viewport.textScale) < .5f } != false
                    }
            }
            fixture.await { !it.sheetsLoading && it.sheetFrame != null }
        }
        fun chrome(description: String): View? = views(route.view).firstOrNull { it.isShown &&
            (it.contentDescription?.toString() == description || (description == "File info" && it is TextView &&
                it.contentDescription?.toString() == "${it.text}, File info")) }
        fun controlsShown() = chrome("Home") != null
        private fun worksheetButton(label: String): NativeMaterialButtonView? =
            views(route.view).filterIsInstance<NativeMaterialButtonView>().firstOrNull { it.isShown && it.label.getText() == label }
        fun button(label: String): NativeMaterialButtonView = requireNotNull(worksheetButton(label))
        fun retry(): NativeMaterialButtonView = requireNotNull(chrome("Retry worksheet") as? NativeMaterialButtonView)
        fun selectedCell(): String {
            val info = worksheet.createAccessibilityNodeInfo()
            return (if (Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text)?.toString().orEmpty().substringAfter(", selected ", "")
        }
        private fun action(label: String): Boolean {
            for (view in views(route.view).filter { it.isShown }) {
                val action = view.createAccessibilityNodeInfo().actionList.firstOrNull { it.label?.toString() == label } ?: continue
                return view.performAccessibilityAction(action.id, null)
            }
            return false
        }
        fun selectFirstCell() {
            await("first visible cell selection") { action("Select first visible cell") || selectedCell().isNotEmpty() }
            await("selected cell controls") { selectedCell().isNotEmpty() && worksheetButton("Clear") != null }
        }
        fun showControls() {
            onMain { if (!controlsShown()) assertTrue(action("Show reading controls")) }
            await("shared controls shown") { controlsShown() && chrome("Sheet 1") != null }
        }
        fun hideControls() {
            onMain { assertTrue(action("Hide reading controls")) }
            await("shared controls hidden") { !controlsShown() && chrome("Sheet 1") == null }
        }
        fun focusWorksheet() {
            onMain { assertTrue(worksheet.requestFocus()) }
            await("worksheet keyboard focus") { worksheet.isFocused }
        }
        fun key(code: Int, modifiers: Int = 0) = onMain { owner ->
            val decor = owner.window.decorView
            check(decor.isAttachedToWindow && decor.hasWindowFocus())
            val now = SystemClock.uptimeMillis()
            fun event(action: Int) = KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, modifiers,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            try { owner.window.injectInputEvent(event(KeyEvent.ACTION_DOWN)) }
            finally { owner.window.injectInputEvent(event(KeyEvent.ACTION_UP)) }
        }
        fun tap(target: View) = onMain { owner ->
            check(target.isAttachedToWindow && target.isShown && owner.window.decorView.hasWindowFocus())
            val rect = bounds(target); val origin = IntArray(2).also(owner.window.decorView::getLocationOnScreen)
            val now = SystemClock.uptimeMillis()
            fun event(action: Int) = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                rect.exactCenterX() - origin[0], rect.exactCenterY() - origin[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            val down = event(MotionEvent.ACTION_DOWN); val up = event(MotionEvent.ACTION_UP)
            try { assertTrue(owner.window.decorView.dispatchTouchEvent(down)); assertTrue(owner.window.decorView.dispatchTouchEvent(up)) }
            catch (failure: Throwable) {
                val cancel = event(MotionEvent.ACTION_CANCEL)
                try { owner.window.decorView.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                throw failure
            }
            finally { down.recycle(); up.recycle() }
        }
        fun selectionFitsChrome(): Boolean = try {
            val top = bounds(requireNotNull(chrome("File info"))).bottom; val bottom = bounds(requireNotNull(chrome("Sheet 1"))).top
            listOf("Copy", "Select text", "Clear").all { targetFits(button(it), top, bottom, requireEnabled = it != "Select text") }
        } catch (_: IllegalArgumentException) { false }
        fun retryFitsChrome(shown: Boolean): Boolean = try {
            val viewport = bounds(worksheet)
            val top = if (shown) bounds(requireNotNull(chrome("File info"))).bottom else viewport.top
            val bottom = if (shown) bounds(requireNotNull(chrome("Sheet 1"))).top else viewport.bottom
            targetFits(retry(), top, bottom)
        } catch (_: IllegalArgumentException) { false }
        private fun targetFits(target: NativeMaterialButtonView, top: Int, bottom: Int, requireEnabled: Boolean = true): Boolean {
            val raw = bounds(target); val visible = Rect(); val viewport = bounds(worksheet)
            val hasVisibleBounds = target.getLocalVisibleRect(visible)
            visible.offset(raw.left, raw.top)
            return (!requireEnabled || target.isEnabled) && hasVisibleBounds && raw == visible && raw.width() >= dp(48) - 1 &&
                raw.height() >= dp(48) - 1 && raw.left >= viewport.left && raw.right <= viewport.right && raw.top >= top && raw.bottom <= bottom && textFits(target)
        }
        fun assertSelectionGeometry() {
            assertTrue("All selection actions must remain full targets outside shared header and dock", selectionFitsChrome())
            val labels = listOf("Copy", "Select text", "Clear")
            for (label in labels) assertTrue("$label must remain unellipsized", textFits(button(label)))
            labels.forEachIndexed { index, label -> labels.drop(index + 1).forEach { other ->
                assertFalse("$label and $other must not overlap", Rect.intersects(bounds(button(label)), bounds(button(other))))
            } }
        }
        fun assertRetryGeometry(shown: Boolean) = assertTrue("Retry must remain a full enabled 48dp target outside visible chrome", retryFitsChrome(shown))
        fun publishFailure(reason: String) {
            fixture.act { model ->
                @Suppress("UNCHECKED_CAST")
                val delegate = ReaderModel::class.java.getDeclaredField("sheetsError\$delegate").apply { isAccessible = true }.get(model) as ReadWriteProperty<Any?, Any?>
                delegate.setValue(model, ReaderModel::sheetsError, reason)
            }
            await("fixture error publication") { model.sheetsError == reason && chrome("Retry worksheet") != null }
        }
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (true) {
                if (onMainValue(condition)) return
                assertTrue("Native worksheet chrome did not settle: $label", SystemClock.uptimeMillis() < deadline)
                SystemClock.sleep(25)
            }
        }
        fun dispose() = scenario.onActivity { collector?.cancel(); if (::route.isInitialized) route.dispose() }
    }

    companion object {
        private fun setModel(model: ReaderModel, name: String, property: KProperty<*>, value: Any?) {
            @Suppress("UNCHECKED_CAST")
            val delegate = ReaderModel::class.java.getDeclaredField("${name}\$delegate").apply { isAccessible = true }
                .get(model) as ReadWriteProperty<Any?, Any?>
            delegate.setValue(model, property, value)
        }
        private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
        private fun bounds(view: View): Rect {
            val location = IntArray(2).also(view::getLocationOnScreen)
            return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }
        private fun textFits(view: View): Boolean = when (view) {
            is NativeMaterialButtonView -> textFits(view)
            is TextView -> textFits(view)
            else -> false
        }

        private fun textFits(view: TextView): Boolean {
            val layout = view.layout ?: return false
            if (layout.lineCount == 0 || layout.getLineEnd(layout.lineCount - 1) != view.text.length) return false
            return (0 until layout.lineCount).all { line -> layout.getEllipsisCount(line) == 0 && layout.getLineLeft(line) >= -1 &&
                layout.getLineRight(line) <= view.width - view.totalPaddingLeft - view.totalPaddingRight + 1 }
        }
        private fun textFits(button: NativeMaterialButtonView): Boolean {
            val label = button.label
            val paragraph = label.currentParagraph ?: return false
            val lineCount = paragraph.lineCount
            if (lineCount == 0 || paragraph.didExceedMaxLines || paragraph.getLineEnd(lineCount - 1) != label.getText().length) return false
            val width = label.width - label.paddingLeft - label.paddingRight
            val height = label.height - label.paddingTop - label.paddingBottom
            return paragraph.height <= height + 1 && (0 until lineCount).all { line ->
                !paragraph.isLineEllipsized(line) && paragraph.getLineLeft(line) >= -1 && paragraph.getLineRight(line) <= width + 1
            }
        }
    }
}
