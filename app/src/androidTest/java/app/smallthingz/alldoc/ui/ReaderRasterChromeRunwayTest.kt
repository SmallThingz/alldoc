package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import smallthingz.ui.components.NativeMaterialButtonView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Actual native route, real scroll endpoint and owned-window pixels. The raster is an owned fixture. */
class ReaderRasterChromeRunwayTest {
    @Test fun terminalRasterGlyphsRemainVisibleAtRealEndWhileDockOwnsKeyboardFocus() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val raster = Bitmap.createBitmap(320, 1000, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
                Canvas(this).drawText("FINAL EDGE", 80f, 990f, Paint().apply {
                    color = Color.MAGENTA; textSize = 20f; isAntiAlias = false
                })
            }
            fixture.act { model ->
                set(model, "info", ReaderModel::info, DocumentInfo("Raster edge fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
                set(model, "readerVisible", ReaderModel::readerVisible, true)
                set(model, "currentTitle", ReaderModel::currentTitle, "Raster edge fixture")
                set(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(raster)))
                set(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 1000f / 320f))
            }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    var collector: Job? = null
                    try {
                        scenario.onActivity { activity ->
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            activity.setContentView(FrameLayout(activity).apply {
                                addView(route.view, FrameLayout.LayoutParams(activity.readerDp(320), activity.readerDp(500)))
                            })
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                            pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                            chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        }
                        await(scenario, "Tall native page did not attach with forward travel") {
                            pages.pageGeometry(0) != null && pages.canScrollVertically(1)
                        }
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertTrue("The owned window must have focus", activity.window.decorView.hasWindowFocus())
                            assertTrue(pages.requestFocusFromTouch())
                            pages.scrollBy(0, 100_000)
                        }
                        await(scenario, "The real native list did not reach its endpoint") { !pages.canScrollVertically(1) }
                        scenario.onActivity { assertEquals(0, scroll(pages, 1_000)) }
                        scenario.onActivity {
                            val action = nativeTestViews(route.view).firstNotNullOfOrNull { view ->
                                view.createAccessibilityNodeInfo().actionList.firstOrNull { it.label == "Hide reading controls" }
                                    ?.let { view to it.id }
                            }
                            assertNotNull("Native controls must expose the real hide action", action)
                            assertTrue(action!!.first.performAccessibilityAction(action.second, null))
                        }
                        await(scenario, "Hidden dock still exposes its action") { action(route.view, "Export") == null }
                        val baseline = capture(scenario, pages, chrome)
                        try {
                            val before = baseline.snapshot
                            assertNull("The hidden state must have no visible dock", before.dock)
                            val hiddenInk = terminalInk(baseline)
                            scenario.onActivity { activity ->
                                for (kind in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                                    activity.window.decorView.dispatchKeyEvent(KeyEvent(0L, SystemClock.uptimeMillis(), kind,
                                        KeyEvent.KEYCODE_TAB, 0, KeyEvent.META_SHIFT_ON))
                                }
                            }
                            await(scenario, "Shift+Tab did not reveal and focus the bottom Export action") {
                                action(route.view, "Export")?.hasFocus() == true
                            }
                            // Focused chrome must remain painted beyond the former auto-hide interval.
                            SystemClock.sleep(5_300)
                            scenario.onActivity {
                                val target = requireNotNull(action(route.view, "Export"))
                                assertTrue(target.hasFocus())
                                assertEquals("Further scroll must consume zero", 0, scroll(pages, 1_000))
                                assertTrue("Scroll must not steal the dock's keyboard focus", target.hasFocus())
                            }
                            val held = capture(scenario, pages, chrome)
                            try {
                                val after = held.snapshot
                                val dock = requireNotNull(after.dock) { "The focused state must have a visible dock" }
                                assertEquals("Reveal must not resize the reading area", before.viewport, after.viewport)
                                assertEquals("Reveal must preserve the painted viewport pose", before.pose, after.pose)
                                assertEquals("Reveal must preserve raster scale", before.scale, after.scale, 0f)
                                assertTrue("Revealing the dock must reserve bottom runway", after.readingBottom < before.readingBottom)
                                val shift = after.readingBottom - before.readingBottom
                                assertEquals("The terminal page must follow the changed runway",
                                    Rect(before.page).apply { offset(0, shift) }, after.page)
                                assertTrue("PixelCopy must see painted dock pixels", changedPixels(baseline.bitmap, held.bitmap, dock) > 100)

                                val heldInk = terminalInk(held)
                                assertTrue("Terminal ink must clear the top of the dock", heldInk.bounds.bottom <= dock.top)
                                assertEquals("Terminal glyph bounds must follow the page",
                                    Rect(hiddenInk.bounds).apply { offset(0, shift) }, heldInk.bounds)
                                val hiddenWidth = baseline.bitmap.width
                                val heldWidth = held.bitmap.width
                                assertEquals("The focused dock must preserve every terminal glyph pixel",
                                    hiddenInk.pixels.map { (it / hiddenWidth + shift) * heldWidth + it % hiddenWidth },
                                    heldInk.pixels)
                                scenario.onActivity {
                                    assertTrue("Export must still own focus after the held capture",
                                        action(route.view, "Export")?.hasFocus() == true)
                                }
                            } finally { held.bitmap.recycle() }
                        } finally { baseline.bitmap.recycle() }
                    } finally {
                        scenario.onActivity { collector?.cancel(); route.dispose() }
                    }
                }
            } finally { raster.recycle() }
        }
    }

    @Test fun interiorNormalArtworkKeepsItsWindowPositionAcrossHideAndReveal() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val paper = Bitmap.createBitmap(320, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val marked = requireNotNull(paper.copy(Bitmap.Config.ARGB_8888, true))
            try {
                Canvas(marked).drawRect(144f, 494f, 176f, 506f, Paint().apply { color = Color.MAGENTA })
                fixture.act { model ->
                    set(model, "info", ReaderModel::info, DocumentInfo("Interior raster", "application/pdf", "pdf", 3, true, "FIXTURE"))
                    set(model, "readerVisible", ReaderModel::readerVisible, true)
                    set(model, "pageImages", ReaderModel::pageImages, listOf(paper, marked, paper)
                        .mapIndexed { index, bitmap -> index to ReaderPageImage(bitmap) }.toMap())
                    set(model, "pageAspects", ReaderModel::pageAspects, (0..2).associateWith { 1000f / 320f })
                }
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    var collector: Job? = null
                    try {
                        scenario.onActivity { activity ->
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            activity.setContentView(FrameLayout(activity).apply {
                                addView(route.view, FrameLayout.LayoutParams(activity.readerDp(320), activity.readerDp(500)))
                            })
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                            pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                            chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        }
                        fun row(index: Int) = pages.findViewHolderForAdapterPosition(index)?.itemView
                        await(scenario, "First raster did not settle") {
                            pages.displayedPageBitmap(0) === paper && !pages.isLayoutRequested && row(0) != null
                        }
                        scenario.onActivity { activity ->
                            // Layout/source checkpoints yield to admitted input, not inherited
                            // scrollBy/smoothScrollBy calls used below to place the landmark.
                            val first = requireNotNull(row(0))
                            val originalTop = first.top
                            val x = pages.width / 2f
                            val y = pages.paddingTop + (pages.height - pages.paddingTop - pages.paddingBottom) / 2f
                            val slop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
                            val distance = slop * 4f
                            assertTrue("Owned drag must fit inside the reading viewport", y - distance > pages.paddingTop)
                            val down = SystemClock.uptimeMillis()
                            fun touch(action: Int, offset: Float, elapsed: Long): Boolean {
                                val event = MotionEvent.obtain(down, down + elapsed, action, x, y + offset, 0)
                                event.source = InputDevice.SOURCE_TOUCHSCREEN
                                return try { pages.dispatchTouchEvent(event) } finally { event.recycle() }
                            }
                            try {
                                assertTrue("Reader must own the scroll contact", touch(MotionEvent.ACTION_DOWN, 0f, 0))
                                assertTrue(touch(MotionEvent.ACTION_MOVE, -slop * 2f, 80))
                                assertTrue(touch(MotionEvent.ACTION_MOVE, -distance, 160))
                                assertTrue("Owned drag must move the first raster", first.top < originalTop)
                            } finally {
                                // End this bounded contact without adding a fling to landmark placement.
                                touch(MotionEvent.ACTION_CANCEL, -distance, 240)
                            }
                        }
                        frames(scenario)
                        scenario.onActivity { pages.scrollBy(0, requireNotNull(row(0)).height) }
                        await(scenario, "Middle raster did not attach") { pages.displayedPageBitmap(1) === marked }
                        scenario.onActivity {
                            val middle = requireNotNull(row(1))
                            pages.smoothScrollBy(0, middle.top + middle.height / 2 - pages.height / 2 - pages.height / 12)
                        }
                        await(scenario, "Normal reader did not publish the settled interior position",
                            failureSnapshot = { normalRunwayFailureSnapshot(pages, fixture.reader) }) {
                            pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE &&
                                fixture.reader.anchorPage == 1 && fixture.reader.pageFraction > 0f &&
                                fixture.reader.pageFraction < 1f
                        }
                        frames(scenario)
                        var firstFraction = 0f
                        scenario.onActivity {
                            val middle = requireNotNull(row(1))
                            assertTrue(middle.top < 0 && middle.bottom > pages.height)
                            assertEquals(1, fixture.reader.anchorPage)
                            firstFraction = fixture.reader.pageFraction
                            val distance = middle.top + middle.height / 2 - pages.height / 2
                            assertTrue("Second scroll must move the landmark", distance > 1)
                            pages.smoothScrollBy(0, distance)
                        }
                        await(scenario, "Same-page scroll did not publish a new interior fraction") {
                            pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE &&
                                fixture.reader.anchorPage == 1 && fixture.reader.pageFraction > firstFraction &&
                                fixture.reader.pageFraction < 1f
                        }
                        fun sample(shown: Boolean): Pair<Snapshot, Rect> {
                            await(scenario, "Middle raster and chrome did not settle (shown=$shown)") {
                                !pages.isLayoutRequested && !chrome.isLayoutRequested && !pages.hasPendingAdapterUpdates() &&
                                    pages.displayedPageBitmap(1) === marked && (chrome.visibleOccupiedDockHeight > 0) == shown
                            }
                            val frame = capture(scenario, pages, chrome, pageIndex = 1)
                            try {
                                val state = frame.snapshot
                                val area = Rect(state.viewport)
                                assertTrue("Page 2 artwork must span both viewport edges",
                                    state.page.top < area.top && state.page.bottom > area.bottom)
                                scenario.onActivity { assertTrue(pages.canScrollVertically(-1) && pages.canScrollVertically(1)) }
                                assertEquals(shown, state.dock != null)
                                area.inset(area.width() / 4, area.height() / 4)
                                assertTrue("Central sample must include exposed artwork",
                                    area.intersect(area.left, state.readingTop, area.right, state.readingBottom))
                                val pixels = magentaPixels(frame.bitmap, area)
                                assertTrue("Middle-page landmark missing", pixels.size > 100)
                                val mark = bounds(pixels, frame.bitmap.width)
                                assertTrue("Landmark clipped by sample", mark.top > area.top && mark.bottom < area.bottom)
                                return state to mark
                            } finally { frame.bitmap.recycle() }
                        }
                        val (before, landmark) = sample(true)
                        for (shown in listOf(false, true)) {
                            scenario.onActivity { chrome.toggleFromDocumentTap(fixture.reader.documentId) }
                            val (after, mark) = sample(shown)
                            assertEquals(before.viewport, after.viewport)
                            assertEquals(before.pose, after.pose)
                            assertEquals(before.scale, after.scale, 0f)
                            if (shown) {
                                assertEquals(before.readingTop, after.readingTop)
                                assertEquals(before.readingBottom, after.readingBottom)
                            } else {
                                assertTrue("Hide must reclaim the dock runway", after.readingBottom > before.readingBottom)
                                fun probe(state: Snapshot) = state.readingTop + (state.readingBottom - state.readingTop) / 3f
                                val shift = probe(after) - probe(before)
                                assertTrue("Runway must move the one-third probe beyond rounding tolerance: $shift px",
                                    kotlin.math.abs(shift) > 2f)
                            }
                            assertEquals(landmark.left, mark.left)
                            assertEquals(landmark.right, mark.right)
                            assertTrue("Interior ink moved from $landmark to $mark (shown=$shown)",
                                kotlin.math.abs(mark.top - landmark.top) <= 1 &&
                                    kotlin.math.abs(mark.bottom - landmark.bottom) <= 1)
                        }
                    } finally {
                        scenario.onActivity { collector?.cancel(); route.dispose() }
                    }
                }
            } finally { marked.recycle(); paper.recycle() }
        }
    }

    @Test fun hiddenPresentDockSettlesAfterExportBeforeControlsReturn() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val raster = Bitmap.createBitmap(240, 960, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            try {
                fixture.act { model ->
                    set(model, "info", ReaderModel::info, DocumentInfo("Present dock fixture", "application/pdf", "pdf", 1, true, "FIXTURE"))
                    set(model, "readerVisible", ReaderModel::readerVisible, true)
                    set(model, "horizontalPages", ReaderModel::horizontalPages, true)
                    set(model, "currentTitle", ReaderModel::currentTitle, "Present dock fixture")
                    set(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(raster)))
                    set(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 4f))
                }
                launchReaderTestActivity(doubleFont = true).use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    lateinit var dock: View
                    var collector: Job? = null
                    try {
                        scenario.onActivity { activity ->
                            assertEquals(2f, activity.resources.configuration.fontScale, 0f)
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            activity.setContentView(FrameLayout(activity).apply {
                                addView(route.view, FrameLayout.LayoutParams(activity.readerDp(240), activity.readerDp(480)))
                            })
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                            pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                            chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        }
                        await(scenario, "Idle Present fit or dock did not lay out") {
                            !pages.isLayoutRequested && !chrome.isLayoutRequested && pages.displayedPageBitmap(0) === raster &&
                                pages.pageGeometry(0) != null && chrome.visibleOccupiedDockHeight > 0
                        }
                        lateinit var idleFit: NativePageGeometry
                        lateinit var viewport: Rect
                        var idleHeight = 0
                        scenario.onActivity {
                            dock = requireNotNull(action(route.view, "Export"))
                            while (dock.parent !== chrome) dock = dock.parent as View
                            idleFit = requireNotNull(pages.pageGeometry(0))
                            viewport = windowBounds(pages)
                            idleHeight = dock.height
                            assertEquals(idleHeight, chrome.occupiedDockHeight)
                            // Publish the model status without starting fixture export IO.
                            set(fixture.reader, "exporting", ReaderModel::exporting, true)
                        }
                        await(scenario, "The export status did not expand the dock and reduce the height-limited fit") {
                            !pages.isLayoutRequested && !chrome.isLayoutRequested && chrome.visibleOccupiedDockHeight > idleHeight &&
                                pages.pageGeometry(0)?.let { it.scale < idleFit.scale } == true
                        }
                        lateinit var workingFit: NativePageGeometry
                        var workingHeight = 0
                        scenario.onActivity {
                            workingHeight = chrome.occupiedDockHeight
                            workingFit = requireNotNull(pages.pageGeometry(0))
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        }
                        await(scenario, "The hide transition and working fit did not settle") {
                            dock.visibility == View.GONE && !chrome.isLayoutRequested && !pages.isLayoutRequested &&
                                chrome.occupiedDockHeight == workingHeight && pages.pageGeometry(0) == workingFit &&
                                chrome.lastVisibilityTransition(dock)?.matchesFadeEndpoint(dock.animation) == true
                        }
                        var reportedHiddenHeight = 0
                        scenario.onActivity {
                            val publish = chrome.onOccupiedHeightChanged
                            chrome.onOccupiedHeightChanged = { headerHeight, dockHeight ->
                                if (dock.visibility == View.GONE) reportedHiddenHeight = dockHeight
                                publish(headerHeight, dockHeight)
                            }
                            set(fixture.reader, "exporting", ReaderModel::exporting, false)
                        }
                        await(scenario, "Export completion did not publish and apply the new hidden dock height") {
                            reportedHiddenHeight == idleHeight && chrome.visibleOccupiedDockHeight == 0 &&
                                chrome.occupiedDockHeight == idleHeight && !chrome.isLayoutRequested && !pages.isLayoutRequested &&
                                pages.pageGeometry(0) == idleFit
                        }
                        scenario.onActivity {
                            assertEquals(viewport, windowBounds(pages))
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        }
                        await(scenario, "The revealed dock did not settle") {
                            dock.visibility == View.VISIBLE && !chrome.isLayoutRequested && !pages.isLayoutRequested &&
                                chrome.lastVisibilityTransition(dock)?.matchesFadeEndpoint(dock.animation) == true
                        }
                        scenario.onActivity {
                            assertEquals(idleHeight, dock.height)
                            assertEquals(idleHeight, chrome.visibleOccupiedDockHeight)
                            assertEquals(viewport, windowBounds(pages))
                            assertEquals("Revealing the dock must retain the settled Present fit", idleFit, pages.pageGeometry(0))
                        }
                    } finally {
                        scenario.onActivity { collector?.cancel(); route.dispose() }
                    }
                }
            } finally { raster.recycle() }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun hiddenNormalPageUsesCaptionRunwayAndKeepsRetryOutsideTheCutout() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val raster = Bitmap.createBitmap(320, 448, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            fixture.act { model ->
                set(model, "info", ReaderModel::info, DocumentInfo("Top runway", "application/pdf", "pdf", 1, true, "FIXTURE"))
                set(model, "readerVisible", ReaderModel::readerVisible, true)
                set(model, "pageImages", ReaderModel::pageImages, mapOf(0 to ReaderPageImage(raster)))
                set(model, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 1.4f))
            }
            try {
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderDocumentRoute
                    lateinit var pages: NativeReaderPages
                    lateinit var chrome: NativeDocumentChrome
                    lateinit var host: FrameLayout
                    var collector: Job? = null
                    var routeCreated = false
                    var cutoutTop = 0
                    var captionTop = 0
                    var platformInsets: WindowInsetsCompat? = null
                    val captionBar = WindowInsetsCompat.Type.captionBar()
                    val cutout = WindowInsetsCompat.Type.displayCutout()
                    fun row() = pages.layoutManager?.findViewByPosition(0)
                    fun retry() = nativeTestViews(pages).filterIsInstance<NativeMaterialButtonView>()
                        .singleOrNull { nativeTestReaderControlLabel(it, "Retry page 1") }
                    fun settled() = pages.isShown && !pages.isLayoutRequested && !pages.isComputingLayout &&
                        !pages.hasPendingAdapterUpdates() && row()?.isLayoutRequested == false
                    fun awaitHidden(top: Int) = await(scenario, "Hidden Normal page did not honor the delivered caption ($top px)") {
                        settled() && chrome.visibleOccupiedHeaderHeight == 0 && chrome.visibleOccupiedDockHeight == 0 &&
                            pages.paddingTop == top && row()?.top == top
                    }
                    try {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            cutoutTop = activity.readerDp(42)
                            captionTop = activity.readerDp(14)
                            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            routeCreated = true
                            host = FrameLayout(activity).apply {
                                addView(route.view, FrameLayout.LayoutParams(activity.readerDp(320), activity.readerDp(520)))
                            }
                            ViewCompat.setOnApplyWindowInsetsListener(host) { _, original ->
                                platformInsets = original
                                val cutoutInsets = Insets.of(0, cutoutTop, 0, 0)
                                val captionInsets = Insets.of(0, captionTop, 0, 0)
                                WindowInsetsCompat.Builder(original)
                                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.NONE)
                                    .setVisible(WindowInsetsCompat.Type.systemBars(), false)
                                    .setInsets(cutout, cutoutInsets).setInsetsIgnoringVisibility(cutout, cutoutInsets)
                                    .setInsets(captionBar, captionInsets).setInsetsIgnoringVisibility(captionBar, captionInsets)
                                    .setVisible(captionBar, captionTop > 0).build()
                            }
                            activity.setContentView(host)
                            ViewCompat.requestApplyInsets(host)
                            collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                            route.bind(true)
                            pages = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                            chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        }
                        await(scenario, "Shown Normal page and cutout-safe header did not settle") {
                            platformInsets != null && settled() && pages.displayedPagePose(0) != null &&
                                pages.paddingTop > cutoutTop && chrome.visibleOccupiedHeaderHeight > 0
                        }
                        lateinit var shownRow: Rect
                        lateinit var geometry: NativePageGeometry
                        lateinit var pose: ViewportState
                        var shownPadding = -1
                        scenario.onActivity {
                            shownRow = windowBounds(requireNotNull(row()))
                            shownPadding = pages.paddingTop
                            geometry = requireNotNull(pages.pageGeometry(0))
                            pose = requireNotNull(pages.displayedPagePose(0))
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        }
                        awaitHidden(captionTop)
                        scenario.onActivity { activity ->
                            assertEquals(geometry, pages.pageGeometry(0))
                            assertEquals(pose, pages.displayedPagePose(0))
                            // Both caption heights are smaller than the same cutout. If only the
                            // max(caption, cutout) is tracked, this second delivery is lost.
                            captionTop = activity.readerDp(23)
                            ViewCompat.dispatchApplyWindowInsets(host, requireNotNull(platformInsets))
                        }
                        awaitHidden(captionTop)
                        scenario.onActivity {
                            assertEquals(geometry, pages.pageGeometry(0))
                            assertEquals(pose, pages.displayedPagePose(0))
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        }
                        await(scenario, "Showing controls did not restore the original Normal page bounds") {
                            settled() && chrome.visibleOccupiedHeaderHeight > 0 && pages.paddingTop == shownPadding &&
                                row()?.let(::windowBounds) == shownRow && pages.displayedPagePose(0) == pose
                        }
                        scenario.onActivity {
                            assertEquals(geometry, pages.pageGeometry(0))
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                        }
                        awaitHidden(captionTop)
                        scenario.onActivity {
                            set(fixture.reader, "pageImages", ReaderModel::pageImages, emptyMap<Int, ReaderPageImage>())
                            set(fixture.reader, "failedBasePages", ReaderModel::failedPages, setOf(0))
                        }
                        await(scenario, "Retry must fit below the cutout on the reclaimed Normal page") {
                            settled() && retry()?.let {
                                it.isShown && it.height > 0 && windowBounds(it).top >= windowBounds(pages).top + cutoutTop
                            } == true
                        }
                        scenario.onActivity { set(fixture.reader, "pageAspects", ReaderModel::pageAspects, mapOf(0 to .02f)) }
                        await(scenario, "A failed row entirely inside the cutout band must hide Retry") {
                            settled() && row()?.bottom?.let { it in (captionTop + 1)..cutoutTop } == true &&
                                retry()?.visibility == View.INVISIBLE
                        }
                        scenario.onActivity {
                            val hiddenRetry = requireNotNull(retry())
                            hiddenRetry.performClick()
                            assertTrue("A retired action must not clear the failed page", 0 in fixture.reader.failedPages)
                            set(fixture.reader, "pageAspects", ReaderModel::pageAspects, mapOf(0 to 1.4f))
                        }
                        await(scenario, "Retry must recover when the row has safe space again") {
                            settled() && retry()?.let { it.isShown && windowBounds(it).top >= windowBounds(pages).top + cutoutTop } == true
                        }
                    } finally {
                        scenario.onActivity { collector?.cancel(); if (routeCreated) route.dispose() }
                    }
                }
            } finally { raster.recycle() }
        }
    }

    private data class Snapshot(
        val viewport: Rect, val page: Rect, val readingTop: Int, val readingBottom: Int, val canScrollForward: Boolean,
        val pose: ViewportState, val scale: Float, val dock: Rect?,
    )

    private data class Capture(val snapshot: Snapshot, val bitmap: Bitmap)
    private data class Ink(val pixels: List<Int>, val bounds: Rect)

    private fun snapshot(pages: NativeReaderPages, chrome: NativeDocumentChrome, decor: View, pageIndex: Int): Snapshot {
        val viewport = windowBounds(pages)
        val dock = Rect().takeIf(chrome::visibleDockBounds)?.apply {
            val rootOffset = Point()
            check(decor.getGlobalVisibleRect(Rect(), rootOffset))
            val window = windowBounds(decor)
            offset(window.left - rootOffset.x, window.top - rootOffset.y)
        }
        return Snapshot(viewport, windowBounds(requireNotNull(pages.findViewHolderForAdapterPosition(pageIndex)).itemView),
            viewport.top + pages.paddingTop, viewport.bottom - pages.paddingBottom, pages.canScrollVertically(1),
            requireNotNull(pages.displayedPagePose(pageIndex)), requireNotNull(pages.pageGeometry(pageIndex)).scale, dock)
    }

    private fun terminalInk(capture: Capture): Ink {
        val (state, bitmap) = capture
        assertFalse("The captured list must be at its real scroll endpoint", state.canScrollForward)
        assertEquals("The terminal page must reach the padded reading edge", state.readingBottom, state.page.bottom)
        val pixels = magentaPixels(bitmap, state.viewport)
        assertTrue("The captured state must include real terminal glyph ink", pixels.size > 100)
        val bounds = bounds(pixels, bitmap.width)
        assertTrue("The marker must sit at the terminal page edge",
            bounds.bottom <= state.readingBottom && bounds.bottom > state.page.bottom - 32f * state.scale / 320f)
        return Ink(pixels, bounds)
    }

    private fun scroll(pages: NativeReaderPages, y: Int): Int {
        val before = pages.computeVerticalScrollOffset(); pages.scrollBy(0, y)
        return pages.computeVerticalScrollOffset() - before
    }
    private fun action(root: View, label: String): View? = nativeTestViews(root).firstOrNull {
        it.isShown && it.contentDescription?.toString() == label && it.isClickable
    }
    private fun windowBounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationInWindow)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }
    @Suppress("UNCHECKED_CAST")
    private fun set(model: ReaderModel, name: String, property: KProperty<*>, value: Any?) {
        val delegate = ReaderModel::class.java.getDeclaredField("${name}\$delegate").apply { isAccessible = true }
            .get(model) as ReadWriteProperty<Any?, Any?>
        delegate.setValue(model, property, value)
    }
    private fun normalRunwayFailureSnapshot(pages: NativeReaderPages, model: ReaderModel): String {
        check(Looper.myLooper() == Looper.getMainLooper())
        val values = mutableListOf<String>()
        fun record(label: String, read: () -> Any?) {
            try { values += "$label=${read()}" }
            catch (problem: Throwable) { values += "$label=<unavailable:${problem.javaClass.simpleName}>" }
        }
        fun <T> probe(label: String, read: () -> T): T? = try { read() }
        catch (problem: Throwable) {
            values += "$label=<unavailable:${problem.javaClass.simpleName}>"
            null
        }
        fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
        fun row(index: Int): String? = pages.findViewHolderForAdapterPosition(index)?.itemView?.let {
            "bounds=${Rect(it.left, it.top, it.right, it.bottom).toShortString()}," +
                "measured=${it.measuredWidth}x${it.measuredHeight},laidOut=${it.isLaidOut}," +
                "layoutRequested=${it.isLayoutRequested},attached=${it.isAttachedToWindow}"
        }
        record("scrollState") { pages.scrollState }
        record("scrollIdle") { pages.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE }
        record("modelAnchorPage") { model.anchorPage }
        record("modelPageFraction") { model.pageFraction }
        // Owner tokens are numeric lifecycle identities, never document names, URIs or text.
        record("modelDocumentId") { model.documentId }
        record("modelPageCount") { model.info?.pageCount }
        record("modelReaderVisible") { model.readerVisible }
        record("modelLoading") { model.loading }
        record("modelErrorPresent") { model.error != null }
        record("viewportWindow") { windowBounds(pages).toShortString() }
        record("listSize") { "${pages.width}x${pages.height}" }
        record("padding") { "${pages.paddingLeft},${pages.paddingTop},${pages.paddingRight},${pages.paddingBottom}" }
        record("layoutRequested") { pages.isLayoutRequested }
        record("pendingAdapterUpdates") { pages.hasPendingAdapterUpdates() }
        record("computingLayout") { pages.isComputingLayout }
        record("attached") { pages.isAttachedToWindow }
        record("shown") { pages.isShown }
        record("windowFocus") { pages.hasWindowFocus() }
        record("row0") { row(0) }
        record("row1") { row(1) }
        val state = probe("stateRead") { field(pages, "state") as NativeReaderPagesState? }
        val placement = probe("placementRead") { field(pages, "pendingPlacement") as NativeReaderPagesState? }
        val checkpoint = probe("checkpointRead") { field(pages, "sourceCheckpoint") as NativeReaderPageCheckpoint? }
        val search = probe("searchPlacementRead") { field(pages, "pendingSearchPlacement") }
        record("stateIdentity") { state?.identity }
        record("stateMatchesModel") { state?.let { it.identity == model.documentId } }
        record("stateActive") { state?.active }
        record("stateCount") { state?.count }
        record("statePage") { state?.page }
        record("stateFraction") { state?.fraction }
        record("statePositionRevision") { state?.positionRevision }
        record("stateHorizontal") { state?.horizontal }
        record("pendingPlacementPresent") { field(pages, "pendingPlacement") != null }
        record("placementIdentity") { placement?.identity }
        record("placementMatchesState") { placement?.let { it.identity == state?.identity } }
        record("placementPositionRevision") { placement?.positionRevision }
        record("placementPage") { placement?.page }
        record("placementFraction") { placement?.fraction }
        record("pendingPlacementCommitPresent") { field(pages, "pendingPlacementCommit") != null }
        record("pendingSearchPlacementPresent") { field(pages, "pendingSearchPlacement") != null }
        record("searchPlacementIdentity") { search?.let { field(it, "identity") as Long } }
        record("searchPlacementRevision") { search?.let { field(it, "positionRevision") as Long } }
        record("preservePlacedAnchor") { field(pages, "preservePlacedAnchor") as Boolean }
        record("sourceCheckpointPresent") { field(pages, "sourceCheckpoint") != null }
        record("checkpointPlacementPending") { field(pages, "checkpointPlacementPending") as Boolean }
        record("checkpointIdentity") { checkpoint?.identity }
        record("checkpointMatchesModel") { checkpoint?.let { it.identity == model.documentId } }
        record("checkpointRevision") { checkpoint?.revision }
        record("checkpointAnchorPage") { checkpoint?.anchorPage }
        record("checkpointAnchorFraction") { checkpoint?.anchorFraction }
        record("sourceCheckpointMatchesState") {
            if (checkpoint == null || state == null) null else {
                // This exact private predicate only reads immutable checkpoint/state values.
                NativeReaderPages::class.java.getDeclaredMethod("checkpointMatches",
                    NativeReaderPageCheckpoint::class.java, NativeReaderPagesState::class.java)
                    .apply { isAccessible = true }.invoke(pages, checkpoint, state) as Boolean
            }
        }
        return values.joinToString("; ")
    }
    private fun isMagenta(color: Int) = Color.red(color) > 170 && Color.blue(color) > 170 && Color.green(color) < 100
    private fun magentaPixels(bitmap: Bitmap, area: Rect): List<Int> = buildList {
        for (y in area.top.coerceAtLeast(0) until area.bottom.coerceAtMost(bitmap.height))
            for (x in area.left.coerceAtLeast(0) until area.right.coerceAtMost(bitmap.width))
                if (isMagenta(bitmap.getPixel(x, y))) add(y * bitmap.width + x)
    }
    private fun bounds(pixels: List<Int>, width: Int) = Rect(pixels.minOf { it % width }, pixels.minOf { it / width },
        pixels.maxOf { it % width } + 1, pixels.maxOf { it / width } + 1)
    private fun changedPixels(before: Bitmap, after: Bitmap, area: Rect): Int {
        var changed = 0
        for (y in area.top.coerceAtLeast(0) until area.bottom.coerceAtMost(after.height))
            for (x in area.left.coerceAtLeast(0) until area.right.coerceAtMost(after.width))
                if (before.getPixel(x, y) != after.getPixel(x, y)) changed++
        return changed
    }
    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val done = CountDownLatch(1)
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            decor.postOnAnimation(object : Runnable {
                var count = 0
                override fun run() { if (++count == 3) done.countDown() else decor.postOnAnimation(this) }
            })
        }
        assertTrue("Owned frames did not settle", done.await(2, TimeUnit.SECONDS))
    }
    private fun capture(
        scenario: ActivityScenario<ReaderTestActivity>, pages: NativeReaderPages, chrome: NativeDocumentChrome,
        pageIndex: Int = 0,
    ): Capture {
        // A logically GONE chrome child can still draw during its legacy visibility animation.
        await(scenario, "Chrome visibility animations did not finish") {
            (0 until chrome.childCount).all { chrome.getChildAt(it).animation == null }
        }
        frames(scenario)
        lateinit var capture: Capture
        val done = CountDownLatch(1)
        val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val decor = activity.window.decorView
            assertTrue("Capture only the focused owned window", decor.isAttachedToWindow && decor.hasWindowFocus())
            val state = snapshot(pages, chrome, decor, pageIndex)
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            capture = Capture(state, bitmap)
            PixelCopy.request(activity.window, bitmap, { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
        }
        try {
            assertTrue("Owned PixelCopy timed out", done.await(2, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status.get())
            scenario.onActivity { activity ->
                assertEquals("Reader geometry must match the captured frame",
                    capture.snapshot, snapshot(pages, chrome, activity.window.decorView, pageIndex))
            }
            return capture
        } catch (failure: Throwable) {
            capture.bitmap.recycle()
            throw failure
        }
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String,
        failureSnapshot: (() -> String)? = null, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            try { assertTrue(message, SystemClock.uptimeMillis() < deadline) }
            catch (failure: AssertionError) {
                if (failureSnapshot != null) {
                    try {
                        var details: String? = null
                        scenario.onActivity { details = failureSnapshot() }
                        failure.addSuppressed(AssertionError("Normal runway failure snapshot: ${checkNotNull(details)}"))
                    } catch (problem: Throwable) {
                        try {
                            failure.addSuppressed(AssertionError("Normal runway failure snapshot unavailable: ${problem.javaClass.simpleName}"))
                        } catch (_: Throwable) { /* Preserve the original timeout even if reporting fails. */ }
                    }
                }
                throw failure
            }
            SystemClock.sleep(20)
        }
    }
}
