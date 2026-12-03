package app.smallthingz.alldoc.ui

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.PageTextSelection
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import kotlin.math.hypot

class PdfCrossPageScanPinchTest {
    private val expected = "Alpha Omega\nאב"

    @Test(timeout = 90_000)
    fun normalCopiesAcrossScanAndRetainsHebrewEndThroughPinch() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val input = File(fixture.context.root, "cross-page-scan.pdf").also(CrossPageScanPdfFixture::write)
            fun hash() = MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString()
            val inputHash = hash()
            val uri = Uri.fromFile(input)
            fixture.launch(width = 0, onCreate = { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)) })
            val reader = fixture.reader
            launchReaderTestActivity().use { scenario ->
                lateinit var activity: ReaderTestActivity
                lateinit var route: NativeReaderDocumentRoute
                lateinit var pages: NativeReaderPages
                lateinit var window: android.view.Window
                var display = -1
                var task = -1
                lateinit var decor: View
                lateinit var token: android.os.IBinder
                lateinit var trace: Trace
                lateinit var touch: Touch
                var collector: Job? = null
                var epoch = -1L
                var qualifiedOwner = false
                fun owner() {
                    activity.verifyTestDisplay()
                    check(activity.lifecycle.currentState == Lifecycle.State.RESUMED && !activity.isDestroyed && !activity.isFinishing)
                    assertSame(window, activity.window)
                    assertEquals(display, requireNotNull(decor.display).displayId)
                    assertEquals(task, activity.taskId)
                    assertSame(decor, activity.window.decorView)
                    assertSame(token, decor.windowToken)
                    assertSame(decor, pages.rootView)
                    assertSame(activity, pages.context)
                    check(decor.hasWindowFocus() && pages.isShown && pages.isAttachedToWindow)
                    check(reader.readerVisible && !reader.textMode && !reader.sheetMode && !reader.horizontalPages)
                    assertEquals(epoch, reader.documentId)
                    assertEquals(uri, reader.source)
                    assertEquals(inputHash, reader.documentHash)
                    check(input.isFile)
                    assertEquals(inputHash, hash())
                    assertNull(reader.error)
                }
                fun ui(action: () -> Unit) {
                    scenario.onActivity { current ->
                        assertSame(activity, current)
                        if (qualifiedOwner) owner()
                        action()
                    }
                }
                val deadline = SystemClock.elapsedRealtime() + 70_000L
                fun await(label: String, ready: () -> Boolean) {
                    val end = minOf(deadline, SystemClock.elapsedRealtime() + 15_000L)
                    do {
                        var done = false
                        ui { done = ready() }
                        if (done) return
                        SystemClock.sleep(16)
                    } while (SystemClock.elapsedRealtime() < end)
                    throw AssertionError("Timed out: $label")
                }
                fun frameOnPageTwo() {
                    var traversed = false
                    ui { pages.postOnAnimation { pages.postOnAnimation { traversed = true } } }
                    await("page two traversal between pinch samples") { traversed && stableLayout(pages, 2) }
                }
                fun copy() {
                    val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                    val original = clipboard.primaryClip
                    var restored = false
                    nativeTestCopyCrossElement(pages, expected, onRestored = {
                        owner()
                        val current = clipboard.primaryClip
                        check(nativeTestSameRestorableClip(original, current) && (current != null || !clipboard.hasPrimaryClip()))
                        restored = true
                    }, assertOwner = ::owner)
                    assertTrue(restored)
                }
                scenario.onActivity {
                    activity = it
                    window = it.window
                    decor = window.decorView
                    display = requireNotNull(decor.display).displayId
                    task = it.taskId
                    token = requireNotNull(decor.windowToken)
                }
                var mounted: NativeReaderDocumentRoute? = null
                var installed: Trace? = null
                var primary: Throwable? = null
                try {
                    ui {
                        route = NativeReaderDocumentRoute(activity, reader, { error("Selection opened Home") }, {}, {})
                        mounted = route
                        // Install before this document can bind. The controller captures these functions at bind.
                        pages = field(NativeReaderDocumentRoute::class.java, "pages").get(route) as NativeReaderPages
                        touch = Touch(pages)
                        trace = Trace(pages).also { installed = it }
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        reader.open(uri)
                        epoch = reader.documentId
                    }
                    await("mounted Normal page zero") {
                        assertNull(reader.error)
                        reader.documentHash == inputHash && !reader.loading && !reader.pageLoading &&
                            pages.hasWindowFocus() && stable(pages, reader, 0)
                    }
                    ui {
                        qualifiedOwner = true
                        owner()
                        assertSame(pages, nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single { it.isShown })
                        val info = requireNotNull(reader.info)
                        assertEquals("pdf", info.format)
                        assertEquals(3, info.pageCount)
                        assertTrue("Mounted PDF requires real point selection", info.supportsPointSelection)
                        assertTrue(info.supportsPageText && info.supportsPageSearch)
                        assertNull(trace.controller.rangeOn(0))
                        assertEquals(1f, reader.viewport.zoom, 0f)
                        ink(requireNotNull(pages.displayedPageBitmap(0)), 125, 200) // SKIP
                    }
                    lateinit var controller: NativePageSelectionController
                    lateinit var seed: PageTextSelection
                    lateinit var grabDelta: PointF
                    var dragEpoch = 0
                    ui {
                        controller = trace.controller
                        assertEquals(0, trace.starts)
                        assertEquals(0, reader.page)
                        val seedPoint = point(pages, 0, CrossPageScanPdfFixture.ALPHA_X / 600, CrossPageScanPdfFixture.ALPHA_Y / 840)
                        assertRow(pages, 0, seedPoint)
                        touch.one(MotionEvent.ACTION_DOWN, seedPoint)
                    }
                    await("held point query selects Alpha") { controller.rangeOn(0)?.text == "Alpha" }
                    ui { touch.one(MotionEvent.ACTION_UP, touch.last) }
                    await("released Alpha has two live grips") { controller.canCopy && grip(pages, 0, 2) != null && grip(pages, 0, 1) != null }
                    ui {
                        val initial = requireNotNull(controller.rangeOn(0))
                        seed = requireNotNull(trace.queries.single { it.id == epoch && it.page == 0 && it.from == it.to &&
                            it.result?.boxes === initial.boxes }.result)
                        val end = requireNotNull(grip(pages, 0, 2))
                        val start = requireNotNull(grip(pages, 0, 1))
                        val grab = listOf(5, 8, 2).flatMap { x -> listOf(5, 8, 2).map { y ->
                            PointF(end.left + end.width() * x / 10f, end.top + end.height() * y / 10f)
                        } }.first { !start.contains(it.x.toInt(), it.y.toInt()) }
                        val tip = point(pages, 0, seed.end.x, seed.end.y)
                        grabDelta = PointF(grab.x - tip.x, grab.y - tip.y)
                        dragEpoch = trace.starts
                        assertRow(pages, 0, grab)
                        touch.one(MotionEvent.ACTION_DOWN, grab)
                        assertFalse("End grip owns this DOWN", controller.canCopy)
                        touch.edge()
                    }
                    // Park the same finger on the scan while its real bitmap becomes available.
                    await("held edge scroll exposes physical scan row") {
                        val center = PointF(pages.width * .5f, pages.height * .5f)
                        if (rowAt(pages, center) != 1) false else {
                            touch.one(MotionEvent.ACTION_MOVE, center)
                            true
                        }
                    }
                    await("scan raster on screen") { stable(pages, reader, 1) }
                    ui {
                        val bitmap = requireNotNull(pages.displayedPageBitmap(1))
                        val red = bitmap.getPixel(bitmap.width / 4, bitmap.height / 4)
                        val blue = bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 4)
                        assertTrue("Authored scan samples", Color.red(red) > Color.blue(red) + 80 &&
                            Color.blue(blue) > Color.red(blue) + 80)
                        assertNull(controller.rangeOn(1))
                        touch.edge()
                    }
                    // A slow visible-page render may outlast a screen of autoscroll. Keep the
                    // original grip down, pause on row two, then approach the authored stop.
                    await("held edge scroll reaches physical page two") {
                        val park = PointF(pages.width * .5f, pages.height * .55f)
                        if (rowAt(pages, park) != 2) false else {
                            touch.one(MotionEvent.ACTION_MOVE, park)
                            true
                        }
                    }
                    await("physical page two publishes its raster") { stable(pages, reader, 2) }
                    ui { touch.edge() }
                    await("edge scroll exposes the authored stop on physical page two") {
                        val row = pages.layoutManager?.findViewByPosition(2)
                        if (row == null || row.top > pages.paddingTop - pages.height * .1f || pages.pageGeometry(2) == null) false else {
                            val stop = point(pages, 2, CrossPageScanPdfFixture.STOP_X / 600, CrossPageScanPdfFixture.STOP_Y / CrossPageScanPdfFixture.LAST_HEIGHT)
                            val finger = PointF(stop.x + grabDelta.x, stop.y + grabDelta.y)
                            val safe = finger.y in pages.height * .16f..pages.height * .62f ||
                                !pages.canScrollVertically(1) && finger.y in pages.height * .12f..pages.height * .84f
                            if (!safe || rowAt(pages, finger) != 2 || rowAt(pages, stop) != 2) false else {
                                touch.one(MotionEvent.ACTION_MOVE, finger)
                                touch.one(MotionEvent.ACTION_UP, finger)
                                true
                            }
                        }
                    }
                    await("released queried end and exact copyable range") {
                        reader.page == 2 && reader.anchorPage == 2 && controller.canCopy && controller.rangeOn(2)?.text == "אב" &&
                            grip(pages, 2, 2) != null && stable(pages, reader, 2)
                    }
                    lateinit var firstRange: NativeReaderPageSelection
                    lateinit var endRange: NativeReaderPageSelection
                    lateinit var endpoint: PointF
                    lateinit var beforeTip: PointF
                    lateinit var beforeGrip: PointF
                    lateinit var pinchPages: Pair<Int, Int>
                    var beforeZoom = 0f
                    var queriesAtRelease = -1
                    var zoomMark = -1
                    fun retained() {
                        assertEquals(pinchPages, reader.page to reader.anchorPage)
                        assertSame(controller, trace.controller)
                        assertSame(firstRange, controller.rangeOn(0))
                        assertNull("The scan has no range for the highlight painter", controller.rangeOn(1))
                        assertSame(endRange, controller.rangeOn(2))
                        assertTrue(controller.multiplePages && pages.hasActiveSelection(epoch))
                        assertEquals(queriesAtRelease, trace.starts)
                    }
                    ui {
                        firstRange = requireNotNull(controller.rangeOn(0))
                        endRange = requireNotNull(controller.rangeOn(2))
                        val real = trace.accepted(epoch, dragEpoch, firstRange, endRange, seed)
                        endpoint = PointF(real.end.x, real.end.y)
                        assertTrue("Logical Hebrew stop must be RTL", real.end.isRtl && endRange.endRtl)
                        assertEquals(endpoint, endRange.end)
                        ink(requireNotNull(pages.displayedPageBitmap(2)), 280, CrossPageScanPdfFixture.STOP_BASELINE, CrossPageScanPdfFixture.LAST_HEIGHT)
                        ink(requireNotNull(pages.displayedPageBitmap(2)), 280, CrossPageScanPdfFixture.EXCLUDED_BASELINE, CrossPageScanPdfFixture.LAST_HEIGHT) // Excluded
                        pinchPages = reader.page to reader.anchorPage
                        assertEquals(2 to 2, pinchPages)
                        queriesAtRelease = trace.starts
                        retained()
                        assertEquals(expected, controller.copyText)
                        copy()
                        retained()
                        beforeZoom = requireNotNull(pages.displayedPagePose(2)).zoom
                        beforeTip = point(pages, 2, endpoint.x, endpoint.y)
                        val bounds = requireNotNull(grip(pages, 2, 2))
                        assertRow(pages, 2, beforeTip)
                        assertTrue("Visible grip must touch its measured source anchor", Rect(bounds).apply {
                            inset(-2, -2)
                        }.contains(beforeTip.x.toInt(), beforeTip.y.toInt()))
                        beforeGrip = center(bounds)
                        zoomMark = trace.zoom.size
                    }
                    lateinit var pinch: Pinch
                    ui { pinch = Pinch(pages, beforeTip) }
                    fun sample(action: Int, span: Float, count: Int) = ui {
                        retained()
                        pinch.send(touch, action, span, count)
                    }
                    sample(MotionEvent.ACTION_DOWN, pinch.initial, 1)
                    sample(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pinch.initial, 2)
                    for (step in 1..16) {
                        sample(MotionEvent.ACTION_MOVE, pinch.initial + (pinch.finalSpan - pinch.initial) * step / 16, 2)
                        frameOnPageTwo()
                    }
                    // Stationary contacts let movement velocity expire before lifting.
                    SystemClock.sleep(150)
                    sample(MotionEvent.ACTION_MOVE, pinch.finalSpan, 2)
                    frameOnPageTwo()
                    sample(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pinch.finalSpan, 2)
                    sample(MotionEvent.ACTION_UP, pinch.finalSpan, 1)
                    await("owned pinch ended at a new displayed pose") {
                        val events = trace.zoom.drop(zoomMark)
                        events.contains(epoch to true) && events.lastOrNull() == (epoch to false) &&
                            reader.viewport.zoom > beforeZoom + .15f && stable(pages, reader, 2) &&
                            pages.scrollState == RecyclerView.SCROLL_STATE_IDLE && controller.canCopy && grip(pages, 2, 2) != null
                    }
                    lateinit var settled: ViewportState
                    ui { settled = reader.viewport }
                    SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 32)
                    ui {
                        retained()
                        assertEquals(settled, reader.viewport)
                        assertTrue(stable(pages, reader, 2) && settled.zoom > beforeZoom + .15f)
                        val tip = point(pages, 2, endpoint.x, endpoint.y)
                        assertRow(pages, 2, tip)
                        val handle = center(requireNotNull(grip(pages, 2, 2)))
                        assertTrue("Pinch must move the measured endpoint", hypot(tip.x - beforeTip.x, tip.y - beforeTip.y) > 3f)
                        assertEquals(beforeGrip.x + tip.x - beforeTip.x, handle.x, 2f)
                        assertEquals(beforeGrip.y + tip.y - beforeTip.y, handle.y, 2f)
                        copy()
                        retained()
                        assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                        assertFalse(pages.hasActiveSelection(epoch))
                    }
                    assertEquals(inputHash, hash())
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    try {
                        scenario.onActivity { current ->
                            try {
                                assertSame(activity, current)
                                if (qualifiedOwner) owner()
                            } finally {
                                try { if (installed != null) touch.cancelIfHeld() } finally {
                                    collector?.cancel()
                                    try { mounted?.dispose() } finally { installed?.close() }
                                }
                            }
                        }
                    } catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
        }
    }

    private data class Query(val serial: Int, val id: Long, val job: Job, val page: Int,
        val from: PointF, val to: PointF, val published: PageText?, val result: PageTextSelection?)
    private data class Read(val id: Long, val job: Job, val page: Int, val metadata: PageText?)

    /** Main-thread tap on the actual route functions. The engine session/lease is never wrapped. */
    private class Trace(private val pages: NativeReaderPages) : AutoCloseable {
        private val callbacks = field(NativeReaderPages::class.java, "callbacks")
        private val state = field(NativeReaderPages::class.java, "state")
        private val selection = field(NativeReaderPages::class.java, "selection")
        val controller get() = selection.get(pages) as NativePageSelectionController
        val queries = mutableListOf<Query>()
        val zoom = mutableListOf<Pair<Long, Boolean>>()
        private val reads = mutableListOf<Read>()
        var starts = 0
            private set
        private val original = callbacks.get(pages) as NativeReaderPagesCallbacks
        private val select = requireNotNull(original.selectPageText)
        private val read = requireNotNull(original.readSelectionPage)
        private val observing = original.copy(
            selectPageText = { id, index, from, to ->
                val serial = ++starts // Count even an interrupted or subsequently discarded query.
                val job = requireNotNull(currentCoroutineContext()[Job])
                val a = PointF(from.x, from.y)
                val b = PointF(to.x, to.y)
                val published = (state.get(pages) as NativeReaderPagesState).selectionText(index)
                select(id, index, from, to).also {
                    queries.add(Query(serial, id, job, index, a, b, published, it))
                }
            },
            readSelectionPage = { id, index ->
                val job = requireNotNull(currentCoroutineContext()[Job])
                read(id, index).also { reads.add(Read(id, job, index, it)) }
            },
            zoomAnimation = { id, active ->
                original.zoomAnimation(id, active)
                zoom.add(id to active)
            },
        )
        init { callbacks.set(pages, observing) }

        fun accepted(id: Long, mark: Int, first: NativeReaderPageSelection, last: NativeReaderPageSelection,
            seed: PageTextSelection): PageTextSelection {
            val drag = queries.filter { it.id == id && it.serial > mark }
            val suffix = drag.single { it.page == 0 && it.result?.boxes === first.boxes }
            assertEquals(PointF(seed.start.x, seed.start.queryY), suffix.from)
            assertEquals(PointF(1f, 1f), suffix.to)
            assertEquals("Alpha Omega", requireNotNull(suffix.result).text)
            val prefix = drag.single { it.page == 2 && it.result?.boxes === last.boxes }
            assertEquals(PointF(0f, 0f), prefix.from)
            assertEquals(CrossPageScanPdfFixture.STOP_X / 600, prefix.to.x, 1f / 600)
            assertEquals(CrossPageScanPdfFixture.STOP_Y / CrossPageScanPdfFixture.LAST_HEIGHT,
                prefix.to.y, 1f / CrossPageScanPdfFixture.LAST_HEIGHT)
            // Match the actual accepted boxes by reference and the scan by this slice coroutine.
            val miss = drag.single { it.job === prefix.job && it.page == 1 &&
                it.from == PointF(0f, 0f) && it.to == PointF(1f, 1f) }
            assertTrue(suffix.serial < miss.serial && miss.serial < prefix.serial)
            assertNull(miss.result)
            val metadata = requireNotNull(miss.published ?: reads.single {
                it.job === prefix.job && it.id == id && it.page == 1
            }.metadata)
            assertTrue(metadata.complete)
            assertEquals(PageTextScope.WHOLE_PAGE, metadata.scope)
            assertEquals("", metadata.text)
            assertNull(metadata.sourceStart)
            assertTrue(metadata.boxes.isEmpty() && metadata.glyphs.isEmpty())
            val result = requireNotNull(prefix.result)
            assertEquals("אב", result.text)
            assertTrue(first.queried && last.queried && first.boxes.isNotEmpty() && last.boxes.isNotEmpty())
            return result
        }

        override fun close() {
            assertSame(observing, callbacks.get(pages))
            callbacks.set(pages, original)
            assertSame(original, callbacks.get(pages))
        }
    }

    private class Touch(private val pages: NativeReaderPages) {
        private var down = 0L
        private var contacts = emptyList<PointF>()
        val last get() = contacts.first()
        fun edge() = one(MotionEvent.ACTION_MOVE, PointF(pages.width * .5f, pages.height - 2f))
        fun one(action: Int, point: PointF) = send(action, listOf(point))
        fun send(action: Int, points: List<PointF>) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) {
                check(contacts.isEmpty())
                down = now
            } else check(contacts.isNotEmpty())
            contacts = points
            val ids = Array(points.size) { i -> MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply {
                x = points[i].x
                y = points[i].y
                pressure = 1f
                size = 1f
            } }
            val event = MotionEvent.obtain(down, now, action, ids.size, ids, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                val handled = pages.dispatchTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) contacts = listOf(points.first())
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) contacts = emptyList()
                if (action != MotionEvent.ACTION_CANCEL) assertTrue("Reader must handle action $action", handled)
            } finally { event.recycle() }
        }
        fun cancelIfHeld() { if (contacts.isNotEmpty()) send(MotionEvent.ACTION_CANCEL, contacts) }
    }

    private class Pinch(private val pages: NativeReaderPages, endpoint: PointF) {
        private val configuration = ViewConfiguration.get(pages.context)
        // A point-capable platform PDF backend is API 35+ or S with extension 13+.
        val initial = if (Build.VERSION.SDK_INT >= 29)
            maxOf(configuration.scaledMinimumScalingSpan + 2f, 12f * configuration.scaledTouchSlop)
        else error("Point-capable PDF requires a platform exposing its minimum scaling span")
        val finalSpan = initial * 1.8f
        private val pivot: PointF
        init {
            val margin = 4f * pages.resources.displayMetrics.density
            val left = pages.paddingLeft + margin + finalSpan / 2
            val right = pages.width - pages.paddingRight - margin - finalSpan / 2
            check(left < right) { "Insufficient runway for the platform pinch span $finalSpan" }
            val x = (endpoint.x + pages.width * .06f).coerceIn(left, right)
            pivot = listOf(.14f, -.14f, .21f, -.21f, .09f, -.09f).map {
                PointF(x, endpoint.y + pages.height * it)
            }.first { center ->
                (0..16).all { step ->
                    val half = (initial + (finalSpan - initial) * step / 16) / 2
                    clear(PointF(center.x - half, center.y)) && clear(PointF(center.x + half, center.y))
                }
            }
        }
        private fun clear(p: PointF): Boolean {
            if (rowAt(pages, p) != 2) return false
            val margin = (4 * pages.resources.displayMetrics.density).toInt()
            val x = p.x.toInt()
            val y = p.y.toInt()
            val visible = Rect()
            if (!pages.getLocalVisibleRect(visible)) return false
            visible.inset(margin, margin)
            if (!visible.contains(x, y)) return false
            val window = IntArray(2).also(pages::getLocationInWindow)
            if (nativeTestViews(pages.rootView).any {
                    it.accessibilityPaneTitle?.toString() == "Text selection actions" &&
                        nativeTestBounds(it)?.apply { inset(-margin.toFloat(), -margin.toFloat()) }
                            ?.contains(p.x + window[0], p.y + window[1]) == true
                }) return false
            return listOf(0 to 1, 2 to 2).none { (page, handle) ->
                grip(pages, page, handle)?.apply { inset(-margin, -margin) }?.contains(x, y) == true
            }
        }
        fun send(touch: Touch, action: Int, span: Float, count: Int) {
            val points = listOf(PointF(pivot.x - span / 2, pivot.y), PointF(pivot.x + span / 2, pivot.y)).take(count)
            check(points.all(::clear)) { "Pinch contact left clear page-two artwork: $points" }
            touch.send(action, points)
        }
    }

    private companion object {
        fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun stableLayout(pages: NativeReaderPages, page: Int): Boolean {
            val row = pages.layoutManager?.findViewByPosition(page) ?: return false
            return !pages.isLayoutRequested && !pages.isComputingLayout && !pages.hasPendingAdapterUpdates() &&
                !row.isLayoutRequested && pages.getChildAdapterPosition(row) == page
        }
        fun stable(pages: NativeReaderPages, reader: ReaderModel, page: Int) = stableLayout(pages, page) &&
            pages.pageGeometry(page) != null && pages.displayedPageBitmap(page) != null &&
            pages.displayedPageBitmap(page) === reader.pageImages[page]?.bitmap &&
            pages.displayedPagePose(page) == reader.viewport

        fun rowAt(pages: NativeReaderPages, p: PointF): Int? =
            pages.findChildViewUnder(p.x, p.y)?.let(pages::getChildAdapterPosition)

        fun assertRow(pages: NativeReaderPages, page: Int, p: PointF) {
            assertEquals("Physical row at $p", page, rowAt(pages, p) ?: RecyclerView.NO_POSITION)
            val visible = Rect()
            assertTrue(pages.getLocalVisibleRect(visible) && visible.contains(p.x.toInt(), p.y.toInt()))
        }

        fun point(pages: NativeReaderPages, index: Int, x: Float, y: Float): PointF {
            val row = requireNotNull(pages.layoutManager?.findViewByPosition(index))
            val geometry = requireNotNull(pages.pageGeometry(index))
            return geometry.itemAt(x, y * geometry.fullHeight).apply { offset(row.left.toFloat(), row.top.toFloat()) }
        }

        fun grip(pages: NativeReaderPages, index: Int, id: Int): Rect? {
            val row = pages.layoutManager?.findViewByPosition(index) ?: return null
            val node = nativeTestSelectionHandleProvider(row)?.createAccessibilityNodeInfo(id) ?: return null
            return try {
                val label = if (id == 2) "Selection end handle" else "Selection start handle"
                if (!node.isVisibleToUser || !node.isEnabled || node.contentDescription?.toString() != label) null else {
                    val location = IntArray(2).also(pages::getLocationOnScreen)
                    Rect().also { node.getBoundsInScreen(it); it.offset(-location[0], -location[1]) }.takeUnless { it.isEmpty }
                }
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
        fun center(r: Rect) = PointF(r.exactCenterX(), r.exactCenterY())

        // First glyph's authored left vertical stroke (0.96 .. 3.36 pt), away from its edges.
        fun ink(bitmap: Bitmap, x: Int, baselineFromTop: Int, height: Int = 840) {
            val color = bitmap.getPixel(((x + 2f) * bitmap.width / 600).toInt(),
                ((baselineFromTop - 8f) * bitmap.height / height).toInt())
            assertTrue("Type3 glyph ink at $x,$baselineFromTop",
                maxOf(Color.red(color), Color.green(color), Color.blue(color)) < 128)
        }
    }
}
