package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private val worksheetGapInk = Color.rgb(33, 142, 96)

@RunWith(AndroidJUnit4::class)
class NativeWorksheetRouteTest {
    @Test fun worksheetSelectionSurvivesRouteSuspensionAndRejectsRetiredActions() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook()
            open(fixture, session)
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                }
                val worksheet = awaitWorksheet(scenario, route)
                scenario.onActivity {
                    val action = worksheet.createAccessibilityNodeInfo().actionList
                        .single { it.label == "Select first visible cell" }
                    assertTrue(worksheet.performAccessibilityAction(action.id, null))
                    assertTrue("The native selection toolbar must be visible", hasVisibleButton(route.view, "Clear"))
                    route.bind(false)
                    assertFalse("Suspended input cannot execute a retained action", worksheet.performAccessibilityAction(action.id, null))
                    route.bind(true)
                    assertTrue("Selection survives temporary route suspension", hasVisibleButton(route.view, "Clear"))
                    assertTrue("The retained selection can be cleared after resuming", clickVisibleButton(route.view, "Clear"))
                    assertFalse(hasVisibleButton(route.view, "Clear"))
                    route.dispose()
                }
            }
        }
    }

    @Test fun zoomAndPanBindsReuseTabNamesUntilTheWorkbookChanges() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val lastSheetReads = java.util.concurrent.atomic.AtomicInteger()
            fun book(lastName: String): DocumentSession {
                val delegate = Workbook()
                return object : DocumentSession by delegate {
                    override fun workbook(signal: CancellationSignal): WorkbookInfo {
                        val book = delegate.workbook(signal)
                        val sheets = listOf(book.sheets.first(), book.sheets.last().copy(name = lastName))
                        return book.copy(sheets = object : AbstractList<SheetInfo>() {
                            override val size get() = sheets.size
                            override fun get(index: Int): SheetInfo {
                                if (index == sheets.lastIndex) lastSheetReads.incrementAndGet()
                                return sheets[index]
                            }
                        })
                    }
                }
            }
            open(fixture, book("Quarterly totals"))
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                }
                try {
                    awaitWorksheet(scenario, route)
                    scenario.onActivity {
                        val reader = fixture.reader
                        val tab = nativeTestViews(route.view).single { it.contentDescription == "Quarterly totals" }
                        assertTrue(tab.isShown)
                        for (pose in listOf(SheetPosition(0, 0.0, 0.0, 2f), SheetPosition(0, 360.0, 180.0, 2f))) {
                            reader.updateSheetPosition(pose)
                            assertEquals(pose, reader.sheetPosition)
                            val before = lastSheetReads.get()
                            route.bind(true)
                            assertEquals("A pose-only bind must not reread the other sheet", before, lastSheetReads.get())
                            assertSame(tab, nativeTestViews(route.view).single { it.contentDescription == "Quarterly totals" })
                        }
                    }
                    val owner = fixture.reader.documentId
                    open(fixture, book("Annual totals"))
                    fixture.await { it.documentId != owner && !it.loading && it.sheetMode && it.sheetGeometry != null }
                    scenario.onActivity {
                        route.bind(true)
                        assertFalse(nativeTestViews(route.view).any { it.contentDescription == "Quarterly totals" })
                        val tab = nativeTestViews(route.view).single { it.contentDescription == "Annual totals" }
                        assertTrue(tab.isShown)
                        assertTrue(tab.performClick())
                        assertEquals(1, fixture.reader.sheetPosition.sheet)
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun worksheetRenderFailureOffersRetryAndRecovers() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook().apply { failRender.set(true) }
            open(fixture, session)
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                }
                awaitWorksheet(scenario, route)
                fixture.await { it.sheetsError != null }
                scenario.onActivity {
                    route.bind(true)
                    assertTrue("Worksheet error exposes retry", clickVisibleButton(route.view, "Retry"))
                }
                fixture.await { it.sheetsError == null && it.sheetFrame != null }
                scenario.onActivity {
                    route.bind(true)
                    assertFalse("Recovered worksheet removes retry", hasVisibleButton(route.view, "Retry"))
                    route.dispose()
                }
            }
        }
    }

    @Test fun worksheetPoseSurvivesActivityRecreation() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            open(fixture, Workbook())
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                fun attach() = scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                }
                attach()
                awaitWorksheet(scenario, route)
                val pose = SheetPosition(0, 300.0, 400.0, 1.5f)
                fixture.act { it.updateSheetPosition(pose); it.flushDocumentState() }
                scenario.onActivity { route.dispose() }
                scenario.recreate()
                attach()
                val restored = awaitWorksheet(scenario, route)
                scenario.onActivity {
                    assertEquals("The retained model restores the worksheet pose", pose, restored.currentPosition)
                    route.dispose()
                }
            }
        }
    }

    @Test fun worksheetRunwayTracksChromeWhileRetainingModelPoseAndSelection() {
        assertEquals("An exclusive END still occupies the final covered pixel with a window offset",
            549, worksheetWindowPixel(Math.nextDown(400f), 150))
        assertEquals("The exact dock boundary occupies the first exposed pixel",
            550, worksheetWindowPixel(400f, 150))
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            open(fixture, Workbook(frozen = true, ink = worksheetGapInk))
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var chrome: NativeDocumentChrome
                lateinit var sheet: SheetInfo
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                }
                try {
                    val worksheet = awaitWorksheet(scenario, route)
                    val safe = Insets.of(11, 20, 17, 40)
                    fun frozenControl() = requireNotNull(button(route.view, "Hide frozen panes"))
                    fun headerBottom(): Int = (0 until chrome.childCount).map(chrome::getChildAt).filter {
                        it.isShown && it.height > 0 &&
                            (it.layoutParams as FrameLayout.LayoutParams).gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP
                    }.maxOf { bounds(it).bottom }
                    fun frozenCellBounds(): RectF {
                        val grid = bounds(worksheet)
                        val geometry = requireNotNull(fixture.reader.sheetGeometry)
                        val scale = worksheetScale(worksheet.currentPosition.zoom, worksheet.resources.displayMetrics.density.toDouble())
                        val width = minOf((geometry.columnEdge(1) * scale).toFloat(), worksheet.bodySize.width / 2)
                        val height = (geometry.rowEdge(1) * scale).toFloat()
                        assertTrue("Fixture must fit the full frozen row", height <= worksheet.bodySize.height / 2)
                        assertTrue(width > 3f && height > 3f)
                        val left = grid.left + worksheet.headerSize.x
                        val top = grid.top + worksheet.headerSize.y
                        return RectF(left, top, left + width, top + height)
                    }
                    var down = 0L
                    fun touch(target: View, screen: Point, action: Int): Boolean {
                        val location = bounds(target)
                        val now = SystemClock.uptimeMillis()
                        if (action == MotionEvent.ACTION_DOWN) down = now
                        val event = MotionEvent.obtain(down, now, action,
                            (screen.x - location.left).toFloat(), (screen.y - location.top).toFloat(), 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        return try { target.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    fun dockBounds() = Rect().also { dock ->
                        check(chrome.visibleDockBounds(dock))
                        val origin = IntArray(2).also(route.view.rootView::getLocationOnScreen)
                        dock.offset(origin[0], origin[1])
                    }
                    fun gapPoint(): Point {
                        val grid = bounds(worksheet)
                        val dock = dockBounds()
                        assertTrue("Measured artwork must reach past the actual dock", grid.bottom - dock.bottom >= 5)
                        val point = Point(grid.right - grid.width() / 8, (dock.bottom + grid.bottom) / 2)
                        assertTrue(grid.contains(point.x - 1, point.y - 1) && grid.contains(point.x + 1, point.y + 1))
                        assertTrue(point.y - 1 >= dock.bottom && point.y - 1 >= bounds(frozenControl()).bottom)
                        return point
                    }
                    fun authoredInkAt(point: Point): Boolean {
                        val grid = bounds(worksheet)
                        val sample = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
                        return try {
                            worksheet.draw(Canvas(sample).apply {
                                translate((grid.left - point.x + 1).toFloat(), (grid.top - point.y + 1).toFloat())
                            })
                            (0..2).all { y -> (0..2).all { x -> sample.getPixel(x, y) == worksheetGapInk } }
                        } finally { sample.recycle() }
                    }
                    fun paintedGap(): Boolean {
                        route.bind(true)
                        return authoredInkAt(gapPoint())
                    }
                    fun frozenCellCenter(): Point = frozenCellBounds().let { Point(it.centerX().toInt(), it.centerY().toInt()) }
                    scenario.onActivity {
                        chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                        sheet = requireNotNull(fixture.reader.sheetGeometry).sheet
                        val status = Insets.of(0, safe.top, 0, 0)
                        val navigation = Insets.of(safe.left, 0, safe.right, safe.bottom)
                        ViewCompat.dispatchApplyWindowInsets(route.view, WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.statusBars(), status)
                            .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars(), status)
                            .setVisible(WindowInsetsCompat.Type.statusBars(), true)
                            .setInsets(WindowInsetsCompat.Type.navigationBars(), navigation)
                            .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars(), navigation)
                            .setVisible(WindowInsetsCompat.Type.navigationBars(), true).build())
                    }
                    awaitUi(scenario, "worksheet paint beyond the dock with frozen controls still in the safe runway") {
                        route.bind(true)
                        val outer = bounds(route.view)
                        val grid = bounds(worksheet)
                        grid.top == outer.top &&
                            grid.bottom == outer.bottom &&
                            bounds(frozenControl()).bottom == outer.bottom - safe.bottom -
                                maxOf(worksheet.context.readerDp(72), chrome.occupiedDockHeight + worksheet.context.readerDp(8)) &&
                            grid.left == outer.left + safe.left && grid.right == outer.right - safe.right &&
                            worksheet.height > worksheet.headerSize.y && hasVisibleButton(route.view, "Hide frozen panes")
                    }
                    val start = SheetPosition(0, 0.0, 0.0, 1f)
                    fixture.act { it.updateSheetPosition(start) }
                    awaitUi(scenario, "the first frozen cells at the origin with shown chrome") {
                        route.bind(true)
                        worksheet.currentPosition == start && !worksheet.isLayoutRequested &&
                            chrome.visibleOccupiedHeaderHeight > 0 && chrome.visibleOccupiedDockHeight > 0 &&
                            authoredInkAt(frozenCellCenter())
                    }
                    lateinit var frozenAtStart: RectF
                    lateinit var frozenTouch: Point
                    lateinit var upperTouch: Point
                    scenario.onActivity {
                        frozenAtStart = frozenCellBounds()
                        assertTrue(RectF(bounds(worksheet)).contains(frozenAtStart))
                        assertTrue("The first frozen cell must clear the shown header", frozenAtStart.top >= headerBottom())
                        frozenTouch = frozenCellCenter()
                        val grid = bounds(worksheet)
                        upperTouch = Point(grid.centerX(), (grid.top + headerBottom()) / 2)
                        assertTrue("Fixture needs a real upper strip", upperTouch.y > grid.top)
                        assertFalse("A shown header must prevent direct grid input in the upper strip",
                            touch(worksheet, upperTouch, MotionEvent.ACTION_DOWN))
                    }
                    scenario.onActivity { assertTrue(touch(route.view, frozenTouch, MotionEvent.ACTION_DOWN)) }
                    try {
                        awaitUi(scenario, "shown chrome leaves A1 reachable by an ordinary long press") {
                            nativeTestViews(route.view).any { it.isShown && it.contentDescription?.toString() == "Selected cells A1" }
                        }
                    } finally { scenario.onActivity { touch(route.view, frozenTouch, MotionEvent.ACTION_UP) } }
                    scenario.onActivity { assertTrue(clickVisibleButton(route.view, "Clear")) }
                    awaitUi(scenario, "clearing the selection restores the frozen cell's exact projection") {
                        !worksheet.isLayoutRequested && frozenCellBounds() == frozenAtStart
                    }
                    scenario.onActivity { chrome.toggleFromDocumentTap(fixture.reader.documentId) }
                    awaitUi(scenario, "the first frozen cells with the upper strip exposed") {
                        route.bind(true)
                        !worksheet.isLayoutRequested && chrome.visibleOccupiedHeaderHeight == 0 &&
                            chrome.visibleOccupiedDockHeight == 0 && authoredInkAt(frozenCellCenter())
                    }
                    scenario.onActivity {
                        assertEquals("The first cell is at the same window position in fullscreen", frozenAtStart, frozenCellBounds())
                        assertEquals(start, worksheet.currentPosition)
                        assertTrue("The freed upper strip must reach the live worksheet through the route",
                            touch(route.view, upperTouch, MotionEvent.ACTION_DOWN))
                        touch(route.view, upperTouch, MotionEvent.ACTION_UP)
                    }
                    awaitUi(scenario, "a real tap in the upper strip reveals the chrome") {
                        chrome.visibleOccupiedHeaderHeight > 0 && chrome.visibleOccupiedDockHeight > 0
                    }
                    val poses = listOf(SheetPosition(0, 300.0, 400.0, 1.5f),
                        SheetPosition(0, 300.0, sheet.height, 1.5f))
                    for ((index, pose) in poses.withIndex()) {
                        val atEnd = index == 1
                        scenario.onActivity {
                            if (hasVisibleButton(route.view, "Clear")) assertTrue(clickVisibleButton(route.view, "Clear"))
                        }
                        fixture.act { it.updateSheetPosition(pose) }
                        awaitUi(scenario, "worksheet pose atEnd=$atEnd") {
                            route.bind(true)
                            fixture.reader.sheetPosition == pose &&
                                (if (atEnd) worksheet.currentPosition.y < pose.y else worksheet.currentPosition == pose)
                        }
                        if (!atEnd) awaitUi(scenario, "authored cells below the shown dock", ::paintedGap)
                        awaitUi(scenario, "unselected canvas layout before chrome transition") {
                            !worksheet.isLayoutRequested && !(worksheet.parent as View).isLayoutRequested
                        }
                        lateinit var canvasBounds: Rect
                        lateinit var canvasPose: SheetPosition
                        var canvasHeight = 0f
                        scenario.onActivity {
                            canvasBounds = bounds(worksheet)
                            canvasPose = worksheet.currentPosition
                            canvasHeight = worksheet.bodySize.height
                        }
                        for (shown in listOf(false, true)) {
                            scenario.onActivity { chrome.toggleFromDocumentTap(fixture.reader.documentId) }
                            awaitUi(scenario, "unselected stable canvas chrome=$shown") {
                                route.bind(true)
                                !worksheet.isLayoutRequested &&
                                    (chrome.visibleOccupiedHeaderHeight > 0) == shown &&
                                    (chrome.visibleOccupiedDockHeight > 0) == shown
                            }
                            scenario.onActivity {
                                assertEquals("Chrome must not resize or translate the canvas", canvasBounds, bounds(worksheet))
                                assertEquals("Chrome must not move terminal/interior rows", canvasPose, worksheet.currentPosition)
                                assertEquals("Chrome must not change the logical viewport", canvasHeight, worksheet.bodySize.height, 0f)
                                assertEquals(pose, fixture.reader.sheetPosition)
                            }
                        }
                        lateinit var shownGrid: Rect
                        lateinit var shownColumn: Rect
                        lateinit var shownSelection: Rect
                        lateinit var shownClear: Rect
                        lateinit var shownPose: SheetPosition
                        var shownSafeBodyHeight = 0f
                        lateinit var selected: View
                        lateinit var selectionLabel: String
                        scenario.onActivity {
                            val select = worksheet.createAccessibilityNodeInfo().actionList.single { it.label == "Select first visible cell" }
                            assertTrue(worksheet.performAccessibilityAction(select.id, null))
                            selected = nativeTestViews(route.view).single { it.contentDescription?.startsWith("Selected cells ") == true }
                            selectionLabel = selected.contentDescription.toString()
                            assertEquals("The painted frozen corner owns the first visible cell", "Selected cells A1", selectionLabel)
                            assertTrue(selected.isShown)
                        }
                        var previousSelectedBounds: Pair<Rect, Rect>? = null
                        awaitUi(scenario, "selected worksheet row layout") {
                            if (route.view.isLayoutRequested || worksheet.isLayoutRequested ||
                                (worksheet.parent as View).isLayoutRequested) {
                                previousSelectedBounds = null
                                false
                            } else {
                                val current = bounds(worksheet) to bounds(worksheet.parent as View)
                                val settled = current == previousSelectedBounds
                                previousSelectedBounds = current
                                settled
                            }
                        }
                        scenario.onActivity {
                            shownGrid = bounds(worksheet)
                            shownColumn = bounds(worksheet.parent as View)
                            shownSelection = bounds(selected)
                            shownClear = bounds(requireNotNull(button(route.view, "Clear")))
                            assertTrue("The selected row and its Clear control must clear the actual header",
                                shownSelection.top >= headerBottom() && shownClear.top >= headerBottom())
                            shownPose = worksheet.currentPosition
                            shownSafeBodyHeight = worksheet.bodySize.height
                        }
                        for (shown in listOf(false, true)) {
                            scenario.onActivity { chrome.toggleFromDocumentTap(fixture.reader.documentId) }
                            awaitUi(scenario, "chrome visibility $shown and corresponding worksheet bounds") {
                                route.bind(true)
                                val column = bounds(worksheet.parent as View)
                                val expected = column == shownColumn && bounds(worksheet) == shownGrid
                                (chrome.visibleOccupiedHeaderHeight > 0) == shown &&
                                    (chrome.visibleOccupiedDockHeight > 0) == shown && expected
                            }
                            scenario.onActivity {
                                assertSame(worksheet, findWorksheet(route.view))
                                assertEquals("Chrome must retain the authoritative worksheet position", pose, fixture.reader.sheetPosition)
                                val drawn = worksheet.currentPosition
                                assertEquals("Chrome must preserve zoom", pose.zoom, drawn.zoom, 0f)
                                if (!atEnd) assertEquals("An interior pose fits both viewports", pose, drawn)
                                else assertEquals("Chrome must not reclamp terminal rows", shownPose, drawn)
                                val scale = worksheetScale(drawn.zoom, worksheet.resources.displayMetrics.density.toDouble())
                                assertTrue("The drawn viewport must stay within the sheet horizontally", drawn.x >= 0.0 &&
                                    drawn.x + worksheet.bodySize.width / scale <= sheet.width + 1e-6)
                                assertTrue("The drawn viewport must stay within the sheet vertically", drawn.y >= 0.0 &&
                                    drawn.y + worksheet.bodySize.height / scale <= sheet.height + 1e-6)
                                assertEquals("Chrome must retain the safe camera height", shownSafeBodyHeight, worksheet.bodySize.height, 0f)
                                if (shown && atEnd) {
                                    val lastRowBottom = bounds(worksheet).top + worksheet.headerSize.y +
                                        (sheet.height - drawn.y) * scale
                                    assertTrue("Last row must remain fully reachable above the frozen control and dock",
                                        lastRowBottom <= bounds(frozenControl()).top + 1.0)
                                }
                                assertTrue("The selected cell owner must stay visible", selected.isShown)
                                val clear = requireNotNull(button(route.view, "Clear"))
                                val local = Rect()
                                assertTrue(clear.getLocalVisibleRect(local))
                                assertEquals("The Clear hit target must stay fully visible", Rect(0, 0, clear.width, clear.height), local)
                                assertEquals("Chrome must not move the selection row", shownSelection, bounds(selected))
                                assertEquals("Chrome must not move the Clear hit target", shownClear, bounds(clear))
                                if (shown) assertTrue(bounds(clear).top >= headerBottom())
                                assertEquals(selectionLabel, selected.contentDescription.toString())
                                assertTrue(hasVisibleButton(route.view, "Clear"))
                                assertTrue("The frozen-pane preference must survive chrome changes", fixture.reader.showFrozenPanes)
                            }
                            if (shown && !atEnd) awaitUi(scenario, "authored cells below the restored dock", ::paintedGap)
                        }
                    }
                    scenario.onActivity { assertTrue(clickVisibleButton(route.view, "Clear")) }
                    fixture.act { it.updateSheetPosition(poses.first()) }
                    awaitUi(scenario, "the interior gap is ready for input") {
                        route.bind(true)
                        worksheet.currentPosition == poses.first() && paintedGap()
                    }
                    lateinit var point: Point
                    lateinit var expectedLabel: String
                    scenario.onActivity {
                        val dock = dockBounds()
                        val freeze = bounds(frozenControl())
                        assertFalse("Even direct grid dispatch must respect the actual dock",
                            touch(worksheet, Point(dock.centerX(), dock.centerY()), MotionEvent.ACTION_DOWN))
                        assertFalse("The overlapping frozen-pane control keeps its hit area",
                            touch(worksheet, Point(freeze.centerX(), freeze.centerY()), MotionEvent.ACTION_DOWN))
                        point = gapPoint()
                        val grid = bounds(worksheet)
                        val scale = worksheetScale(poses.first().zoom, worksheet.resources.displayMetrics.density.toDouble())
                        val y = (point.y - grid.top - worksheet.headerSize.y) / scale
                        val x = (point.x - grid.left - worksheet.headerSize.x) / scale
                        val geometry = requireNotNull(fixture.reader.sheetGeometry)
                        val safeWidth = worksheet.bodySize.width / scale
                        val safeHeight = worksheet.bodySize.height / scale
                        assertTrue(x > minOf(geometry.columnEdge(sheet.freezeColumns), safeWidth / 2) &&
                            y > minOf(geometry.rowEdge(sheet.freezeRows), safeHeight / 2))
                        val expected = geometry.cellRange(geometry.rowAt(poses.first().y + y), geometry.columnAt(poses.first().x + x))
                        expectedLabel = "Selected cells ${worksheetSelectionLabel(expected)}"
                        assertTrue(touch(route.view, point, MotionEvent.ACTION_DOWN))
                    }
                    try {
                        awaitUi(scenario, "a real press selects the cell under the free gap") {
                            nativeTestViews(route.view).any { it.isShown && it.contentDescription?.toString() == expectedLabel }
                        }
                    } finally { scenario.onActivity { touch(route.view, point, MotionEvent.ACTION_UP) } }
                    scenario.onActivity {
                        assertEquals(poses.first().zoom, worksheet.currentPosition.zoom, 0f)
                        assertTrue(clickVisibleButton(route.view, "Clear"))
                        assertTrue(frozenControl().performClick())
                        assertFalse(fixture.reader.showFrozenPanes)
                    }
                    fixture.act { it.updateSheetPosition(poses.first()) }
                    awaitUi(scenario, "an unfrozen grid at the same interior pose") {
                        route.bind(true)
                        worksheet.currentPosition == poses.first() && hasVisibleButton(route.view, "Show frozen panes")
                    }
                    scenario.onActivity {
                        val select = worksheet.createAccessibilityNodeInfo().actionList.single { it.label == "Select first visible cell" }
                        assertTrue(worksheet.performAccessibilityAction(select.id, null))
                    }
                    fun selectionLabel(): String = nativeTestViews(route.view).mapNotNull { it.contentDescription?.toString() }
                        .single { it.startsWith("Selected cells ") }
                    lateinit var covered: Point
                    var acceptedLabel = ""
                    awaitUi(scenario, "settled selection on the unfrozen worksheet") {
                        !route.view.isLayoutRequested && !worksheet.isLayoutRequested && hasVisibleButton(route.view, "Clear")
                    }
                    scenario.onActivity {
                        val grid = bounds(worksheet)
                        val geometry = requireNotNull(fixture.reader.sheetGeometry)
                        val pose = worksheet.currentPosition
                        val selectedCell = requireNotNull(worksheetFirstVisibleCell(geometry, pose, worksheet.bodySize))
                        val projected = worksheetSelectionBounds(geometry, pose, worksheet.headerSize, selectedCell,
                            worksheet.resources.displayMetrics.density.toDouble())
                        assertEquals("Selected cells ${worksheetSelectionLabel(selectedCell)}", selectionLabel())
                        val end = Point(grid.left + projected.right.toInt(), grid.top + projected.bottom.toInt())
                        val dock = dockBounds()
                        covered = Point(dock.centerX(), dock.centerY())
                        val safe = Point(grid.centerX(), (grid.top + dock.top) / 2)
                        assertTrue(touch(worksheet, end, MotionEvent.ACTION_DOWN))
                        try {
                            val initial = selectionLabel()
                            assertTrue(touch(worksheet, safe, MotionEvent.ACTION_MOVE))
                            acceptedLabel = selectionLabel()
                            assertNotEquals("A safe MOVE must prove that the single-pane handle owns the stream", initial, acceptedLabel)
                            assertTrue(touch(worksheet, covered, MotionEvent.ACTION_MOVE))
                            assertEquals(acceptedLabel, selectionLabel())
                        } finally { touch(worksheet, covered, MotionEvent.ACTION_UP) }
                        assertEquals("An UP behind the dock must leave the last exposed endpoint", acceptedLabel, selectionLabel())
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    @Test fun shortWorksheetRunwayKeepsBodyAndFrozenControlThenRestoresRequestedMargins() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            open(fixture, Workbook(frozen = true))
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                scenario.onActivity { activity ->
                    host = NativeWorksheetHost(activity).apply { layoutDirection = View.LAYOUT_DIRECTION_RTL }
                    activity.setContentView(host)
                    host.bind(fixture.reader, true)
                }
                try {
                    awaitUi(scenario, "worksheet with frozen controls") {
                        host.width > 0 && host.height > 0 && host.worksheet.headerSize.y > 0 && hasVisibleButton(host, "Hide frozen panes")
                    }
                    val worksheet = host.worksheet
                    var originalHeight = 0
                    var requestedTop = 0
                    var requestedBottom = 0
                    var shortHeight = 0
                    scenario.onActivity {
                        originalHeight = host.height
                        val minimum = kotlin.math.ceil(worksheet.headerSize.y.toDouble()).toInt() + host.context.readerDp(48) + 1
                        val budget = originalHeight - minimum
                        assertTrue("The fixture needs room for the headers, frozen control and two runways", budget >= 6)
                        requestedTop = budget / 3
                        requestedBottom = budget / 3
                        shortHeight = minimum + budget / 6
                        host.setContentRunway(11, requestedTop, 17, requestedBottom)
                    }
                    fun fullMargins(): Boolean {
                        val column = worksheet.parent as View
                        return column.left == 11 && host.width - column.right == 17 &&
                            column.top == requestedTop && host.height - column.bottom == requestedBottom
                    }
                    awaitUi(scenario, "full requested worksheet runways") { fullMargins() }
                    scenario.onActivity { host.layoutParams = host.layoutParams.apply { height = shortHeight } }
                    awaitUi(scenario, "short worksheet with a positive grid body") {
                        host.height == shortHeight && worksheet.width > worksheet.headerSize.x && worksheet.height > worksheet.headerSize.y
                    }
                    scenario.onActivity {
                        val column = worksheet.parent as View
                        assertTrue("The short viewport must clamp rather than discard the requested runways", column.top < requestedTop || host.height - column.bottom < requestedBottom)
                        val frozen = requireNotNull(button(host, "Hide frozen panes"))
                        val outer = bounds(host)
                        val control = bounds(frozen)
                        assertTrue("The frozen-pane control stays inside the host", outer.contains(control))
                        assertTrue("The retained worksheet keeps a positive body", worksheet.height - worksheet.headerSize.y >= 1f)
                        assertSame(worksheet, host.worksheet)
                        host.layoutParams = host.layoutParams.apply { height = originalHeight }
                    }
                    awaitUi(scenario, "restored original worksheet runways") { host.height == originalHeight && fullMargins() }
                    scenario.onActivity { assertSame(worksheet, host.worksheet); assertTrue(fixture.reader.showFrozenPanes) }
                } finally { scenario.onActivity { host.dispose() } }
            }
        }
    }

    @Test fun worksheetSelectionRowRevealsOnlyNewlyClippedFocusAndClearKeepsLatestPose() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val workbook = Workbook()
            open(fixture, workbook)
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var routeReady = false
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        routeReady = true
                        activity.setContentView(route.view)
                        route.bind(true)
                    }
                    val worksheet = awaitWorksheet(scenario, route)
                    lateinit var geometry: SheetGeometry
                    scenario.onActivity { geometry = requireNotNull(fixture.reader.sheetGeometry) }
                    fun settle(label: String, condition: () -> Boolean = { true }) {
                        var previous: Triple<Rect, Rect, SheetPosition>? = null
                        awaitUi(scenario, label) {
                            if (route.view.isLayoutRequested || worksheet.isLayoutRequested ||
                                (worksheet.parent as View).isLayoutRequested) {
                                previous = null
                                false
                            } else {
                                val snapshot = Triple(bounds(worksheet), bounds(worksheet.parent as View), worksheet.currentPosition)
                                val stable = previous == snapshot
                                previous = snapshot
                                stable && condition()
                            }
                        }
                    }
                    fun key(code: Int) = scenario.onActivity {
                        assertTrue("The current worksheet retains keyboard focus", worksheet.hasFocus() && worksheet.hasWindowFocus())
                        assertTrue(worksheet.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code)))
                        worksheet.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
                    }
                    fun selected(range: SheetCellRange): View? = nativeTestViews(route.view).singleOrNull {
                        it.isShown && it.contentDescription == "Selected cells ${worksheetSelectionLabel(range)}"
                    }
                    fun selectionRow(range: SheetCellRange): View {
                        val content = requireNotNull(selected(range))
                        return (content.parent as View).parent as View
                    }
                    fun cellBounds(range: SheetCellRange, pose: SheetPosition = worksheet.currentPosition) =
                        worksheetSelectionBounds(geometry, pose, worksheet.headerSize, range,
                            worksheet.resources.displayMetrics.density.toDouble())
                    fun assertCellVisible(range: SheetCellRange) {
                        val cell = cellBounds(range)
                        val header = worksheet.headerSize
                        assertTrue("The complete selected focus must remain inside the actual grid body: $cell",
                            cell.left >= header.x - 1f && cell.top >= header.y - 1f &&
                                cell.right <= header.x + worksheet.bodySize.width + 1f &&
                                cell.bottom <= header.y + worksheet.bodySize.height + 1f)
                        val row = selectionRow(range)
                        assertSame("The selection toolbar is a retained row of the worksheet column", worksheet.parent, row.parent)
                        assertTrue("The toolbar must leave the headers and body unobscured", bounds(row).bottom <= bounds(worksheet).top)
                        assertTrue("The selected row must fit its mounted route", bounds(route.view).contains(bounds(row)))
                    }
                    lateinit var baselineGrid: Rect
                    lateinit var origin: SheetPosition
                    settle("initial worksheet and input owner") { worksheet.isEnabled && worksheet.hasWindowFocus() }
                    scenario.onActivity {
                        baselineGrid = bounds(worksheet)
                        origin = worksheet.currentPosition
                        assertEquals(SheetPosition(0), origin)
                        assertTrue(worksheet.requestFocus())
                    }
                    val a1 = geometry.cellRange(0, 0)
                    key(android.view.KeyEvent.KEYCODE_ENTER)
                    settle("A1 selection row") { selected(a1) != null }
                    lateinit var selectedGrid: Rect
                    scenario.onActivity {
                        assertCellVisible(a1)
                        selectedGrid = bounds(worksheet)
                        assertTrue("Selection allocates a real row", selectedGrid.height() < baselineGrid.height())
                        assertEquals("An already visible focus must not move", origin, worksheet.currentPosition)
                        assertEquals(origin, fixture.reader.sheetPosition)
                        assertSame(worksheet, route.view.findFocus())
                    }
                    for ((code, range) in listOf(android.view.KeyEvent.KEYCODE_DPAD_RIGHT to geometry.cellRange(0, 1),
                        android.view.KeyEvent.KEYCODE_DPAD_DOWN to geometry.cellRange(1, 1))) {
                        key(code)
                        settle("${worksheetSelectionLabel(range)} retains the selection row") { selected(range) != null }
                        scenario.onActivity {
                            assertCellVisible(range)
                            assertEquals("Equal-height selection changes retain viewport geometry", selectedGrid, bounds(worksheet))
                            assertEquals(origin, worksheet.currentPosition)
                            assertEquals(origin, fixture.reader.sheetPosition)
                            assertSame(worksheet, route.view.findFocus())
                        }
                    }
                    scenario.onActivity { assertTrue(clickVisibleButton(route.view, "Clear")) }
                    settle("unselected baseline restored") { !hasVisibleButton(route.view, "Clear") && bounds(worksheet) == baselineGrid }
                    val interior = SheetPosition(0, 0.0, geometry.rowEdge(20), 1f)
                    fixture.act { it.updateSheetPosition(interior) }
                    scenario.onActivity { route.bind(true) }
                    settle("interior worksheet before bottom selection") { worksheet.currentPosition == interior }
                    lateinit var bottomCell: SheetCellRange
                    var pointerX = 0f
                    var pointerY = 0f
                    scenario.onActivity {
                        val scale = worksheetScale(interior.zoom, worksheet.resources.displayMetrics.density.toDouble())
                        // The painted view continues under the controls. Long-press within the
                        // safe cell body so the dock does not correctly reject this touch.
                        val end = interior.y + worksheet.bodySize.height / scale
                        var row = geometry.rowAt(end - 1e-6)
                        while (row > 0 && geometry.rowEdge(row + 1) > end) row--
                        bottomCell = geometry.cellRange(row, 1)
                        val cell = cellBounds(bottomCell)
                        assertTrue("The long-press target starts fully inside the safe cell body", cell.top >= worksheet.headerSize.y &&
                            cell.bottom <= worksheet.headerSize.y + worksheet.bodySize.height &&
                            cell.right <= worksheet.headerSize.x + worksheet.bodySize.width)
                        pointerX = (cell.left + cell.right) / 2f
                        pointerY = (cell.top + cell.bottom) / 2f
                    }
                    val downTime = SystemClock.uptimeMillis()
                    fun pointer(action: Int) = scenario.onActivity {
                        val event = android.view.MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, pointerX, pointerY, 0).apply {
                            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try {
                            val accepted = worksheet.dispatchTouchEvent(event)
                            if (action == android.view.MotionEvent.ACTION_DOWN) assertTrue(accepted)
                        } finally { event.recycle() }
                    }
                    pointer(android.view.MotionEvent.ACTION_DOWN)
                    try {
                        awaitUi(scenario, "ordinary long press selects the bottom cell") { selected(bottomCell) != null }
                        // Observe layout and reveal while the pointer is still held. Releasing it
                        // must not be what makes the toolbar-induced viewport change recover.
                        settle("held pointer after selection-row shrink") {
                            selected(bottomCell) != null && worksheet.height < baselineGrid.height()
                        }
                        scenario.onActivity {
                            assertCellVisible(bottomCell)
                            assertTrue("The clipped focus is revealed before pointer UP", worksheet.currentPosition.y > interior.y)
                        }
                    } finally { pointer(android.view.MotionEvent.ACTION_UP) }
                    settle("bottom selection after measured toolbar growth") { selected(bottomCell) != null }
                    fun assertNecessaryReveal(beforePose: SheetPosition, beforeHeight: Int) {
                        assertTrue("The actual selection row must shrink the grid", worksheet.height < beforeHeight)
                        val oldCell = cellBounds(bottomCell, beforePose)
                        assertTrue("The pre-growth pose would clip this focus in the new viewport", oldCell.bottom > worksheet.headerSize.y + worksheet.bodySize.height + 1f)
                        val scale = worksheetScale(beforePose.zoom, worksheet.resources.displayMetrics.density.toDouble())
                        val expectedY = geometry.rowEdge(bottomCell.lastRow + 1) - worksheet.bodySize.height / scale
                        assertTrue("This interior oracle must not depend on sheet-end clamping", expectedY > beforePose.y &&
                            expectedY + baselineGrid.height() / scale < geometry.sheet.height)
                        assertEquals("Reveal only the newly clipped bottom edge", expectedY, worksheet.currentPosition.y, 1.0 / scale)
                        assertEquals(beforePose.x, worksheet.currentPosition.x, 0.0)
                        assertEquals(beforePose.zoom, worksheet.currentPosition.zoom, 0f)
                        assertEquals(worksheet.currentPosition, fixture.reader.sheetPosition)
                        assertCellVisible(bottomCell)
                    }
                    fun selectedText() = requireNotNull(
                        route.view.findViewById<android.widget.TextView>(R.id.worksheet_selected_text)
                    ) { "The selected cell text view must be mounted" }.also {
                        assertTrue("The selected cell text view must be visible", it.isShown)
                    }
                    fun assertTextActionsReachable() {
                        val minimum = worksheet.context.readerDp(48)
                        for (title in listOf("Copy", "Close text", "Clear")) {
                            val action = requireNotNull(button(route.view, title))
                            action.requestRectangleOnScreen(Rect(0, 0, action.width, action.height), true)
                            val visible = Rect()
                            assertTrue("$title keeps a full touch target", action.width >= minimum && action.height >= minimum)
                            assertTrue("$title is fully reachable", action.getGlobalVisibleRect(visible) &&
                                visible.width() >= action.width - 1 && visible.height() >= action.height - 1)
                            val label = requireNotNull(action as? smallthingz.ui.components.NativeMaterialButtonView).label
                            val layout = requireNotNull(label.currentParagraph)
                            assertTrue("$title has rendered lines", layout.lineCount > 0)
                            assertEquals("$title keeps its complete label", label.getText().length,
                                layout.getLineEnd(layout.lineCount - 1))
                            assertFalse("$title keeps all wrapped lines", layout.didExceedMaxLines)
                            assertTrue("$title has room for all wrapped lines",
                                layout.height <= label.height - label.paddingTop - label.paddingBottom)
                            val visibleLabel = Rect()
                            assertTrue("$title label is fully reachable", label.getGlobalVisibleRect(visibleLabel) &&
                                visibleLabel.width() >= label.width - 1 && visibleLabel.height() >= label.height - 1)
                            for (line in 0 until layout.lineCount) {
                                assertFalse("$title is not ellipsized", layout.isLineEllipsized(line))
                                assertTrue("$title fits horizontally", layout.getLineLeft(line) >= -1f &&
                                    layout.getLineRight(line) <= layout.width + 1f)
                            }
                        }
                    }
                    lateinit var beforeText: SheetPosition
                    var beforeTextHeight = 0
                    var beforeTextRowHeight = 0
                    scenario.onActivity {
                        assertNecessaryReveal(interior, baselineGrid.height())
                        beforeText = worksheet.currentPosition
                        beforeTextHeight = worksheet.height
                        beforeTextRowHeight = selectionRow(bottomCell).height
                        assertTrue(clickVisibleButton(route.view, "Select text"))
                    }
                    lateinit var afterShortText: SheetPosition
                    var shortPaneHeight = 0
                    settle("selected cell text wraps naturally") { hasVisibleButton(route.view, "Close text") }
                    scenario.onActivity {
                        assertNecessaryReveal(beforeText, beforeTextHeight)
                        afterShortText = worksheet.currentPosition
                        val field = selectedText()
                        val pane = field.parent as android.widget.ScrollView
                        assertEquals("Cell", field.text.toString())
                        assertEquals("The short fixture is a single visible line", 1, field.lineCount)
                        shortPaneHeight = pane.height
                        assertEquals("Short text reserves only its measured content", field.height + pane.paddingTop + pane.paddingBottom, pane.height)
                        assertTrue("One line does not reserve the long-text ceiling", pane.height < worksheet.context.readerDp(144))
                        assertFalse(pane.canScrollVertically(1) || pane.canScrollVertically(-1))
                        assertEquals("Only the actual selection-row growth displaces the grid",
                            selectionRow(bottomCell).height - beforeTextRowHeight, beforeTextHeight - worksheet.height)
                        assertTextActionsReachable()
                        assertTrue(clickVisibleButton(route.view, "Close text"))
                    }
                    settle("closing short text restores the grid extent") {
                        hasVisibleButton(route.view, "Select text") && worksheet.height == beforeTextHeight
                    }
                    val longText = (1..40).joinToString("\n") { "Cell line $it" }
                    scenario.onActivity {
                        assertCellVisible(bottomCell)
                        assertEquals("Closing text retains the current selection pose", afterShortText, worksheet.currentPosition)
                        workbook.selectedCellTsv = "\"$longText\"\n"
                        assertTrue(clickVisibleButton(route.view, "Select text"))
                    }
                    lateinit var afterText: SheetPosition
                    settle("long selected text keeps a bounded scroll pane") { hasVisibleButton(route.view, "Close text") }
                    scenario.onActivity {
                        assertNecessaryReveal(afterShortText, beforeTextHeight)
                        afterText = worksheet.currentPosition
                        val field = selectedText()
                        val pane = field.parent as android.widget.ScrollView
                        assertEquals("The complete multiline cell remains selectable", longText, field.text.toString())
                        assertTrue(field.isTextSelectable)
                        assertTrue("Long text grows beyond a single line but stays bounded",
                            pane.height > shortPaneHeight && pane.height <= worksheet.context.readerDp(144))
                        assertTrue("The bounded body actually scrolls", pane.canScrollVertically(1))
                        val layout = requireNotNull(field.layout)
                        val last = layout.lineCount - 1
                        assertEquals("The final line is not omitted", longText.length, layout.getLineEnd(last))
                        assertEquals(0, layout.getEllipsisCount(last))
                        val tail = Rect(field.totalPaddingLeft, field.totalPaddingTop + layout.getLineTop(last),
                            field.width - field.totalPaddingRight, field.totalPaddingTop + layout.getLineBottom(last))
                        // The framework rewrites the request rectangle into each ancestor's coordinates.
                        field.requestRectangleOnScreen(Rect(tail), true)
                        assertTrue("Reaching the last line scrolls the inner body", pane.scrollY > 0)
                        val visible = Rect()
                        val hasVisibleText = field.getLocalVisibleRect(visible)
                        assertTrue("The complete final line is reachable: tail=$tail visible=$visible scrollY=${pane.scrollY}",
                            hasVisibleText && visible.contains(tail))
                        assertTextActionsReachable()
                        assertTrue(worksheet.requestFocus())
                    }
                    key(android.view.KeyEvent.KEYCODE_PAGE_DOWN)
                    lateinit var latest: SheetPosition
                    settle("new input owns the position before Clear") { worksheet.currentPosition.y > afterText.y }
                    scenario.onActivity {
                        latest = worksheet.currentPosition
                        assertTrue(clickVisibleButton(route.view, "Clear"))
                    }
                    settle("Clear restores extent without replaying the pre-selection position") {
                        !hasVisibleButton(route.view, "Clear") && bounds(worksheet) == baselineGrid
                    }
                    scenario.onActivity {
                        assertSame(worksheet, findWorksheet(route.view))
                        assertEquals("Clear retains the latest input-owned pose", latest, fixture.reader.sheetPosition)
                        assertEquals("The interior display needs no clamp after Clear", latest, worksheet.currentPosition)
                        assertEquals(origin.zoom, worksheet.currentPosition.zoom, 0f)
                    }
                } finally { if (routeReady) scenario.onActivity { route.dispose() } }
            }
        }
    }

    internal fun open(fixture: ReaderPersistenceTest.Fixture, session: DocumentSession) {
        val file = File(fixture.context.root, "worksheet-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
        val uri = Uri.fromFile(file)
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
        val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
            signal.throwIfCanceled()
            PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
        }
        fixture.act { reader ->
            ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                .invoke(reader, uri, null, opener)
        }
    }

    private fun awaitWorksheet(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        route: NativeReaderDocumentRoute): NativeWorksheetView {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            var result: NativeWorksheetView? = null
            scenario.onActivity {
                route.bind(true)
                result = findWorksheet(route.view)?.takeIf { view -> view.isShown && view.width > 0 && view.height > 0 }
            }
            if (result != null) return result!!
            SystemClock.sleep(25)
        }
        fail("Native worksheet did not become visible")
        throw AssertionError()
    }

    private fun findWorksheet(view: View): NativeWorksheetView? {
        if (view is NativeWorksheetView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) findWorksheet(view.getChildAt(index))?.let { return it }
        return null
    }

    private fun bounds(view: View): Rect {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun awaitUi(scenario: androidx.test.core.app.ActivityScenario<app.smallthingz.alldoc.ReaderTestActivity>,
        label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            SystemClock.sleep(20)
        }
        fail("Timed out waiting for $label")
    }

    private fun hasVisibleButton(view: View, text: String): Boolean = button(view, text) != null
    private fun clickVisibleButton(view: View, text: String): Boolean = button(view, text)?.performClick() == true
    private fun button(view: View, text: String): View? =
        nativeTestTextAction(view, text)?.takeIf { it.isClickable }

    @Test fun fullscreenUpperRowsAreAuthoredAndSelectableThroughTheReaderRoute() {
        fun ink(row: Int): Int = Color.rgb((row * 17 + 113) % 256, (row * 73 + 31) % 256, (row * 103 + 59) % 256)
        val source = Workbook(frozen = true)
        val session = object : DocumentSession by source {
            override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                signal.throwIfCanceled()
                val geometry = source.sheetGeometry(viewport.sheet, signal)
                val image = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                try {
                    val line = IntArray(viewport.width)
                    for (y in 0 until viewport.height) {
                        line.fill(ink(geometry.rowAt(viewport.y + (y + .5) / viewport.scale)))
                        image.setPixels(line, 0, line.size, 0, y, line.size, 1)
                    }
                    return image
                } catch (failure: Throwable) { image.recycle(); throw failure }
            }
        }
        ReaderPersistenceTest().Fixture().use { fixture ->
            open(fixture, session)
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var chrome: NativeDocumentChrome
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    route.bind(true)
                    chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                }
                try {
                    val worksheet = awaitWorksheet(scenario, route)
                    fun insets(shown: Boolean) {
                        val top = Insets.of(0, worksheet.context.readerDp(80), 0, 0)
                        val status = WindowInsetsCompat.Type.statusBars()
                        ViewCompat.dispatchApplyWindowInsets(route.view, WindowInsetsCompat.Builder()
                            .setInsets(status, if (shown) top else Insets.NONE)
                            .setInsetsIgnoringVisibility(status, top).setVisible(status, shown).build())
                    }
                    scenario.onActivity { insets(true) }
                    awaitUi(scenario, "the measured worksheet heading and simulated status bar") {
                        route.bind(true)
                        !worksheet.isLayoutRequested && worksheet.headingHeight > 0f &&
                            worksheet.headerSize.y - worksheet.headingHeight >= worksheet.context.readerDp(132)
                    }
                    lateinit var camera: SheetPosition
                    var upperY = 0
                    var fixedY = 0
                    var localX = 0
                    var upperRow = 0
                    var fixedRow = 0
                    var worldX = 0.0
                    var upperWorldY = 0.0
                    var fixedWorldY = 0.0
                    lateinit var cellLabel: String
                    lateinit var stableBounds: Rect
                    var stableHeight = 0f
                    scenario.onActivity {
                        val geometry = requireNotNull(fixture.reader.sheetGeometry)
                        val scale = worksheetScale(1f, worksheet.resources.displayMetrics.density.toDouble())
                        val origin = worksheet.headerSize
                        val leading = origin.y - worksheet.headingHeight
                        val frozenHeight = geometry.rowEdge(1) * scale
                        val firstScrollableY = worksheet.headingHeight + frozenHeight
                        assertTrue("Fixture must have an authored scrolling interval in the top strip",
                            leading - firstScrollableY > worksheet.context.readerDp(16))
                        upperY = ((firstScrollableY + leading) / 2).toInt()
                        localX = (origin.x + minOf(worksheet.bodySize.width / 4f, 20f * scale.toFloat())).toInt()
                        worldX = (localX + .5 - origin.x) / scale
                        upperRow = 31
                        upperWorldY = (geometry.rowEdge(upperRow) + geometry.rowEdge(upperRow + 1)) / 2
                        camera = SheetPosition(0, 0.0, upperWorldY + (origin.y - upperY - .5) / scale, 1f)
                        val belowFrozen = origin.y + frozenHeight + 12.0
                        val nextRow = geometry.rowAt(camera.y + (belowFrozen - origin.y) / scale) + 1
                        fixedWorldY = (geometry.rowEdge(nextRow) + geometry.rowEdge(nextRow + 1)) / 2
                        fixedRow = nextRow
                        fixedY = (origin.y + (fixedWorldY - camera.y) * scale).toInt()
                        assertTrue(fixedY < origin.y + worksheet.bodySize.height)
                        cellLabel = "Selected cells " + worksheetSelectionLabel(geometry.cellRange(upperRow, geometry.columnAt(worldX)))
                        stableBounds = bounds(worksheet)
                        stableHeight = worksheet.bodySize.height
                    }
                    fixture.act { it.updateSheetPosition(camera) }
                    fun hasPixel(x: Double, y: Double): Boolean = (fixture.reader.sheetFrame?.regions.orEmpty() +
                        fixture.reader.worksheetUpperRegions()).any { region ->
                        val port = region.viewport
                        !region.bitmap.isRecycled && port.sheet == camera.sheet && x >= port.x &&
                            x < port.x + region.bitmap.width / port.scale && y >= port.y &&
                            y < port.y + region.bitmap.height / port.scale
                    }
                    fun capture(label: String, hidden: Boolean): Pair<Int, Int> {
                        awaitUi(scenario, "$label source pixels and exact mounted viewport") {
                            worksheet.currentPosition == camera && !worksheet.isLayoutRequested &&
                                hasPixel(worldX, fixedWorldY) && (!hidden || hasPixel(worldX, upperWorldY))
                        }
                        if (Build.VERSION.SDK_INT >= 29) {
                            val shot = copyOwnedSettledReaderWindow(scenario, route.view, label, { rect: Rect -> rect }) {
                                if (worksheet.isLayoutRequested || worksheet.currentPosition != camera) null else {
                                    val at = IntArray(2).also(worksheet::getLocationInWindow)
                                    Rect(at[0] + localX, at[1] + upperY, at[0] + localX + 1, at[1] + fixedY + 1)
                                }
                            }
                            return try { shot.bitmap.getPixel(0, 0) to shot.bitmap.getPixel(0, fixedY - upperY) }
                            finally { shot.bitmap.recycle() }
                        }
                        var result: Pair<Int, Int>? = null
                        scenario.onActivity {
                            val pixels = Bitmap.createBitmap(route.view.width, route.view.height, Bitmap.Config.ARGB_8888)
                            try {
                                route.view.draw(Canvas(pixels))
                                val root = bounds(route.view)
                                val grid = bounds(worksheet)
                                val x = localX + grid.left - root.left
                                result = pixels.getPixel(x, upperY + grid.top - root.top) to
                                    pixels.getPixel(x, fixedY + grid.top - root.top)
                            } finally { pixels.recycle() }
                        }
                        return requireNotNull(result)
                    }
                    fun toggle(shown: Boolean) {
                        if (!shown) awaitUi(scenario, "optional upper paint is warm before the frozen fade") {
                            hasPixel(worldX, upperWorldY) && worksheet.fullUpperProjectionCovered()
                        }
                        scenario.onActivity {
                            chrome.toggleFromDocumentTap(fixture.reader.documentId)
                            insets(shown)
                        }
                        awaitUi(scenario, "header fade endpoint shown=$shown") {
                            val top = (0 until chrome.childCount).map(chrome::getChildAt).filter {
                                val gravity = (it.layoutParams as FrameLayout.LayoutParams).gravity
                                gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP &&
                                    chrome.lastVisibilityTransition(it)?.shown == shown
                            }
                            top.isNotEmpty() && (chrome.visibleOccupiedHeaderHeight > 0) == shown &&
                                top.all { it.animation == null }
                        }
                    }
                    val (covered, body) = capture("Worksheet upper strip with shown chrome", false)
                    assertEquals(ink(fixedRow), body)
                    assertNotEquals("The shown chrome covers the probe", ink(upperRow), covered)
                    toggle(false)
                    assertEquals(ink(upperRow) to body, capture("Worksheet authored upper strip", true))
                    toggle(true)
                    val (coveredAgain, bodyAgain) = capture("Worksheet revealed chrome", false)
                    assertNotEquals(ink(upperRow), coveredAgain)
                    assertEquals(body, bodyAgain)
                    toggle(false)
                    assertEquals(ink(upperRow) to body, capture("Worksheet authored upper strip before touch", true))
                    var down = 0L
                    fun touch(action: Int): Boolean {
                        val root = bounds(route.view)
                        val grid = bounds(worksheet)
                        if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            (grid.left - root.left + localX).toFloat(), (grid.top - root.top + upperY).toFloat(), 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        return try { route.view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    scenario.onActivity {
                        assertEquals(stableBounds, bounds(worksheet))
                        assertEquals(stableHeight, worksheet.bodySize.height, 0f)
                        assertEquals(camera, fixture.reader.sheetPosition)
                        assertTrue(touch(MotionEvent.ACTION_DOWN))
                    }
                    try {
                        awaitUi(scenario, "the row painted in the upper strip is selected by long press") {
                            nativeTestViews(route.view).any { it.isShown && it.contentDescription == cellLabel }
                        }
                    } finally { scenario.onActivity { touch(MotionEvent.ACTION_UP) } }
                    fun assertPaintedSelection(row: Int, label: String, frozen: Boolean) {
                        awaitUi(scenario, "$label settles with the selected row actually drawn") {
                            val clear = button(route.view, "Clear") ?: return@awaitUi false
                            if (worksheet.isLayoutRequested || clear.isLayoutRequested ||
                                nativeTestViews(route.view).none { it.isShown && it.contentDescription == label })
                                return@awaitUi false
                            val sheet = requireNotNull(fixture.reader.sheetGeometry)
                            val pose = worksheet.currentPosition
                            val scale = worksheetScale(pose.zoom, worksheet.resources.displayMetrics.density.toDouble())
                            val origin = worksheet.headerSize
                            val body = worksheet.bodySize
                            val seam = if (frozen) minOf(sheet.rowEdge(1) * scale, body.height / 2.0) else 0.0
                            val top = origin.y + (sheet.rowEdge(row) - pose.y) * scale
                            val bottom = origin.y + (sheet.rowEdge(row + 1) - pose.y) * scale
                            if (top + .001 < origin.y + seam || bottom > origin.y + body.height + .001)
                                return@awaitUi false
                            // Read the selected world row in the adjacent column, away
                            // from the selected cell's outline and handle color.
                            val x = (origin.x + body.width * .86f).toInt()
                            val y = ((top + bottom) / 2).toInt()
                            val adjacentWorld = pose.x + (x - origin.x) / scale
                            if (sheet.columnAt(adjacentWorld) == 0) return@awaitUi false
                            val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                            try {
                                worksheet.draw(Canvas(sample).apply { translate(-x.toFloat(), -y.toFloat()) })
                                sample.getPixel(0, 0) == ink(row) && worksheet.isSelectionFocusVisible()
                            } finally { sample.recycle() }
                        }
                    }
                    assertPaintedSelection(upperRow, cellLabel, frozen = true)
                    scenario.onActivity {
                        assertTrue(clickVisibleButton(route.view, "Clear"))
                        assertTrue(clickVisibleButton(route.view, "Hide frozen panes"))
                    }
                    // Both a11y and physical-key handlers go through the mounted host.
                    // Choose a deeper camera and an upper-only row before each activation.
                    for (key in listOf(null, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE)) {
                        fixture.act { it.updateSheetPosition(camera) }
                        var firstRow = -1
                        lateinit var firstLabel: String
                        awaitUi(scenario, "painted upper-only entry for key=$key") {
                            if (worksheet.isLayoutRequested || worksheet.currentPosition != camera ||
                                fixture.reader.showFrozenPanes || hasVisibleButton(route.view, "Clear"))
                                return@awaitUi false
                            val sheet = requireNotNull(fixture.reader.sheetGeometry)
                            val scale = worksheetScale(camera.zoom, worksheet.resources.displayMetrics.density.toDouble())
                            val lift = worksheet.headerSize.y - worksheet.headingHeight
                            val sourceY = camera.y - lift / scale
                            firstRow = sheet.rowAt(sourceY)
                            if (sheet.rowEdge(firstRow + 1) >= camera.y) return@awaitUi false
                            firstLabel = "Selected cells " + worksheetSelectionLabel(sheet.cellRange(firstRow, 0))
                            hasPixel(.5, sourceY + .001)
                        }
                        scenario.onActivity {
                            if (key == null) {
                                val node = worksheet.createAccessibilityNodeInfo()
                                try {
                                    val select = node.actionList.single { it.label == "Select first visible cell" }
                                    assertTrue(worksheet.performAccessibilityAction(select.id, null))
                                } finally { @Suppress("DEPRECATION") node.recycle() }
                            } else {
                                assertTrue(worksheet.requestFocus())
                                assertTrue(route.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                                route.view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                            }
                        }
                        assertPaintedSelection(firstRow, firstLabel, frozen = false)
                        scenario.onActivity { assertTrue(clickVisibleButton(route.view, "Clear")) }
                    }
                } finally { scenario.onActivity { route.dispose() } }
            }
        }
    }

    internal class Workbook(frozen: Boolean = false, private val ink: Int = Color.WHITE) : DocumentSession {
        val failRender = AtomicBoolean()
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xlsx", 0, true, "STRUCTURED", supportsSheets = true)
        private val sheet = SheetInfo(0, "Sheet 1", 100, 100, 100, 100, 12000.0, 2800.0,
            freezeRows = if (frozen) 1 else 0, freezeColumns = if (frozen) 1 else 0)
        override fun workbook(signal: CancellationSignal): WorkbookInfo =
            WorkbookInfo(listOf(sheet, sheet.copy(index = 1, name = "Sheet 2")), 0)
        override fun sheetGeometry(index: Int, signal: CancellationSignal): SheetGeometry =
            SheetGeometry(if (index == 0) sheet else sheet.copy(index = 1, name = "Sheet 2"))
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            if (settings.mode != ReadingMode.ORIGINAL && failRender.getAndSet(false))
                throw java.io.IOException("Fixture render failure")
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888).apply { eraseColor(ink) }
        }
        @Volatile var selectedCellTsv = "Cell\n"
        override fun sheetText(range: SheetCellRange, signal: CancellationSignal) = selectedCellTsv
        override fun text(signal: CancellationSignal) = "Cell"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Worksheets do not require pages")
        override fun close() = Unit
    }
}
