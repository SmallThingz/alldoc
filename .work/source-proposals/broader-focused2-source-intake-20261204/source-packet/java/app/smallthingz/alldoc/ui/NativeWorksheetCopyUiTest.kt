package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorksheetCopyUiTest {
    @Test(timeout = 75_000)
    fun populatedLightLandscapePanSelectionCopiesExactTsv() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        val isolation = ReaderFixtureIsolation.admit()
        val directory = File(instrumentation.targetContext.cacheDir, "worksheet-light-landscape-$nonce")
        check(directory.mkdir())
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed")
            .put("selector", "NativeWorksheetCopyUiTest#populatedLightLandscapePanSelectionCopiesExactTsv")
            .put("appTheme", "LIGHT").put("documentMode", "ORIGINAL").put("phases", phases)
            .put("actualDisplayLandscapeQualified", false).put("localWideViewOnly", false).put("physicalSensorPostureClaim", false)
            .put("exactTsvCopied", false).put("clipboardRestored", false).put("orientationRestored", false)
            .put("performanceQualified", false)
        val deadline = SystemClock.elapsedRealtime() + 60_000
        val appearance = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
        var failure: Throwable? = null
        fun sha(file: File) = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            digest.digest().toHexString()
        }
        try {
            report.put("appSha256", sha(File(instrumentation.targetContext.applicationInfo.sourceDir)))
                .put("testsSha256", sha(File(instrumentation.context.applicationInfo.sourceDir)))
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "generated-numeric-10001x12.xlsx")
                app.smallthingz.alldoc.engine.writePopulatedWorksheet(source, landmarks = true)
                val sourceHash = sha(source)
                assertEquals("5a1c01ae817f130834ae50f26279897a3b5db001f64fd43789ff3282ac0121b3", sourceHash)
                report.put("sourceSha256Before", sourceHash).put("sourceBytes", source.length())
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(AppAppearance(AppTheme.LIGHT, paper = false, tint = false))
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(appearance) }
                fixture.stateBarrier()
                val uri = Uri.fromFile(source)
                var epoch = -1L
                fixture.act { it.open(uri, mimeHint = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"); epoch = it.documentId }
                var sourceFailure: Throwable? = null
                try {
                    fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
                    WorksheetRotationCallerWitness.guard(args, nonce, report) {
                    isolation.use({ report.put("fixtureIsolation", it) }) { scenario ->
                        worksheetLandscape(scenario, report) {
                            var host: NativeWorksheetHost? = null
                            var binding: Job? = null
                            var mountedFailure: Throwable? = null
                            try {
                                val reader = fixture.reader
                                lateinit var geometry: SheetGeometry
                                var fonts: String? = null
                                lateinit var decor: View
                                scenario.onActivity { activity ->
                                    activity.verifyTestDisplay()
                                    decor = activity.window.decorView
                                    geometry = requireNotNull(reader.sheetGeometry)
                                    fonts = reader.documentFontGeneration
                                    assertNotNull(fonts)
                                    assertEquals("Data", geometry.sheet.name)
                                    assertEquals(10001, geometry.sheet.usedRows)
                                    assertEquals(12, geometry.sheet.usedColumns)
                                    assertTrue(geometry.merges.isEmpty() && geometry.sheet.freezeRows == 0 && geometry.sheet.freezeColumns == 0)
                                    val mounted = NativeWorksheetHost(activity)
                                    host = mounted
                                    activity.setContentView(mounted, ViewGroup.LayoutParams(-1, -1))
                                    mounted.bind(reader, true)
                                    binding = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(reader, true) } }
                                }
                                val mounted = requireNotNull(host)
                                val view = mounted.worksheet
                                val frameField = NativeWorksheetView::class.java.getDeclaredField("frame").apply { isAccessible = true }
                                val selectionField = NativeWorksheetView::class.java.getDeclaredField("selection").apply { isAccessible = true }
                                val appearanceField = ReaderModel::class.java.getDeclaredField("sheetFrameAppearance").apply { isAccessible = true }
                                val range = SheetCellRange(geometry.sheet.index, 5, 1, 6, 2) // B6:C7; fixed before any capture.
                                val cells = (5..6).flatMap { row -> listOf(1, 2, 4).map { col -> SheetCellRange(range.sheet, row, col) } }
                                val expected = "61\t62\n73\t74\n" // Authored numeric generator: row*12+column, zero based.
                                fun sameSource() = reader.documentId == epoch && reader.source == uri && reader.documentHash == sourceHash
                                fun owner(activity: ReaderTestActivity) {
                                    activity.verifyTestDisplay()
                                    check(activity.window.decorView === decor && view.rootView === decor &&
                                        view.isAttachedToWindow && view.isShown && view.hasWindowFocus())
                                    assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE, activity.resources.configuration.orientation)
                                    assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, activity.requestedOrientation)
                                    assertTrue(decor.width > decor.height)
                                    check(sameSource())
                                    assertSame(geometry, reader.sheetGeometry)
                                    assertEquals(fonts, reader.documentFontGeneration)
                                    assertEquals(AppAppearance(AppTheme.LIGHT, paper = false, tint = false), reader.appAppearance)
                                    assertEquals(appearance, reader.effectiveSettings)
                                    assertEquals("XLSX", reader.info?.format)
                                    assertEquals("VISUAL_BEST_EFFORT", reader.info?.fidelity)
                                    assertTrue(!reader.loading && reader.sheetMode && !reader.textMode)
                                    assertNull(reader.error); assertNull(reader.sheetsError)
                                }
                                fun bounds(cell: SheetCellRange) = worksheetSelectionBounds(geometry, view.currentPosition,
                                    view.headerSize, cell, view.resources.displayMetrics.density.toDouble())
                                fun exposed(box: WorksheetRect, margin: Float = 0f) {
                                    val origin = view.headerSize; val body = view.bodySize
                                    val visible = Rect()
                                    val whole = Rect(floor(box.left - margin).toInt(), floor(box.top - margin).toInt(),
                                        ceil(box.right + margin).toInt(), ceil(box.bottom + margin).toInt())
                                    check(box.left - margin >= origin.x && box.top - margin >= origin.y &&
                                        box.right + margin <= origin.x + body.width && box.bottom + margin <= origin.y + body.height &&
                                        view.getLocalVisibleRect(visible) && visible.contains(whole)) { "Required authored range/handles are clipped: $whole / $visible" }
                                }
                                data class Cell(val range: SheetCellRange, val roi: Rect, val mapping: List<Float>,
                                    val fillInteriorInRoi: Rect?, val fillPaintExclusionPx: Int)
                                data class Stamp(val window: Rect, val frame: SheetFrame, val generations: List<Int>, val pose: SheetPosition,
                                    val revision: Long, val selected: SheetCellRange?, val cells: List<Cell>, val copy: Rect?)
                                data class Photo(val stamp: Stamp, val pixels: List<IntArray>)
                                fun capture(phase: String, selected: SheetCellRange?): Photo {
                                    val item = JSONObject().put("phase", phase).put("status", "pending")
                                    phases.put(item)
                                    val limit = SystemClock.uptimeMillis() + minOf(9000L, deadline - SystemClock.elapsedRealtime()).also { check(it > 0) }
                                    val shot = copyOwnedSettledReaderWindow(scenario, mounted, phase, { s: Stamp -> s.window }, limit) { activity ->
                                        activity.verifyTestDisplay()
                                        assertNull(reader.error); assertNull(reader.sheetsError)
                                        if (!view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus() ||
                                            view.width <= 0 || view.height <= 0) return@copyOwnedSettledReaderWindow null
                                        owner(activity)
                                        if (mounted.isLayoutRequested || view.isLayoutRequested || reader.sheetsLoading ||
                                            !view.isHardwareAccelerated || view.bodySize.height <= 0 ||
                                            selectionField.get(view) != selected || appearanceField.get(reader) != appearance) return@copyOwnedSettledReaderWindow null
                                        val frame = reader.sheetFrame ?: return@copyOwnedSettledReaderWindow null
                                        if (frameField.get(view) !== frame || frame.regions.any { it.bitmap.isRecycled }) return@copyOwnedSettledReaderWindow null
                                        val pose = view.currentPosition
                                        assertEquals(reader.sheetPosition, pose)
                                        val density = view.resources.displayMetrics.density.toDouble()
                                        val scale = worksheetScale(pose.zoom, density)
                                        val demand = SheetViewport(range.sheet, geometry.columnEdge(1), geometry.rowEdge(5), scale,
                                            ceil((geometry.columnEdge(5) - geometry.columnEdge(1)) * scale).toInt(),
                                            ceil((geometry.rowEdge(7) - geometry.rowEdge(5)) * scale).toInt()).checked()
                                        if (!worksheetRegionsCover(demand, frame.regions.size) { frame.regions[it].viewport }) return@copyOwnedSettledReaderWindow null
                                        val rootOffset = IntArray(2).also(mounted::getLocationInWindow)
                                        val viewOffset = IntArray(2).also(view::getLocationInWindow)
                                        val window = Rect(rootOffset[0], rootOffset[1], rootOffset[0] + mounted.width, rootOffset[1] + mounted.height)
                                        val visible = Rect()
                                        check(mounted.getLocalVisibleRect(visible) && visible == Rect(0, 0, mounted.width, mounted.height))
                                        val probes = cells.map { cell ->
                                            val b = bounds(cell); exposed(b)
                                            val x = floor(b.left).toInt(); val y = floor(b.top).toInt()
                                            val roi = Rect(ceil(b.left + 3).toInt(), ceil(b.top + 3).toInt(), floor(b.right - 3).toInt(), floor(b.bottom - 3).toInt())
                                            val mapping = listOf(b.left - x, b.top - y, b.right - x, b.bottom - y,
                                                (roi.left - x).toFloat(), (roi.top - y).toFloat(), roi.width().toFloat(), roi.height().toFloat())
                                            // Fix this region from geometry before looking at any pixels. The range's
                                            // centered 4dp outline reaches 2dp inward; its corner rings have 7dp
                                            // radius plus at most half the 3dp stroke. Exclude 9dp plus 2 physical
                                            // pixels of raster fringe at every OUTER range edge, not the cell ink ROI.
                                            val fillPaintExclusionPx = ceil(9.0 * density + 2.0).toInt()
                                            val fillInterior = if (cell.firstColumn == 4) null else {
                                                val selectionBounds = bounds(range)
                                                Rect(ceil(selectionBounds.left + fillPaintExclusionPx).toInt(),
                                                    ceil(selectionBounds.top + fillPaintExclusionPx).toInt(),
                                                    floor(selectionBounds.right - fillPaintExclusionPx).toInt(),
                                                    floor(selectionBounds.bottom - fillPaintExclusionPx).toInt()).also { interior ->
                                                    check(!interior.isEmpty && interior.intersect(roi) && interior.width() * interior.height() >= 10) {
                                                        "No nonempty outline/handle-free fill interior for $cell"
                                                    }
                                                    interior.offset(-roi.left, -roi.top)
                                                }
                                            }
                                            roi.offset(viewOffset[0] - rootOffset[0], viewOffset[1] - rootOffset[1])
                                            Cell(cell, roi, mapping, fillInterior, fillPaintExclusionPx)
                                        }
                                        val copyBounds = selected?.let {
                                            exposed(bounds(it), 8f * density.toFloat()) // Entire 7dp painted ring plus its raster fringe.
                                            check(actionOrNull(mounted, "Copy selected cells") != null)
                                            val copy = nativeTestViews(mounted).single { v -> v.isShown && v.isEnabled && v.isClickable &&
                                                v.contentDescription?.toString() == "Copy" }
                                            val info = copy.createAccessibilityNodeInfo()
                                            val box = Rect()
                                            try { check(info.isEnabled && info.isClickable); info.getBoundsInScreen(box) } finally { info.recycle() }
                                            val shown = Rect()
                                            val screen = IntArray(2).also(copy::getLocationOnScreen)
                                            check(copy.getLocalVisibleRect(shown) && shown == Rect(0, 0, copy.width, copy.height))
                                            check(box == Rect(screen[0], screen[1], screen[0] + copy.width, screen[1] + copy.height))
                                            check(box.width() >= (48 * density).toInt() && box.height() >= (48 * density).toInt())
                                            box
                                        }
                                        Stamp(window, frame, frame.regions.map { it.bitmap.generationId }, pose,
                                            reader.sheetSelectionRevision, selected, probes, copyBounds)
                                    }
                                    try {
                                        val png = File(directory, "$phase.png"); check(png.createNewFile())
                                        png.outputStream().use { check(shot.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                        item.put("png", png.name).put("sha256", sha(png)).put("pose", shot.frame.pose.toString())
                                            .put("window", shot.frame.window.flattenToString()).put("selection", selected?.let(::worksheetSelectionLabel) ?: JSONObject.NULL)
                                            .put("copyRawScreenBounds", shot.frame.copy?.flattenToString() ?: JSONObject.NULL)
                                            .put("cells", JSONArray(shot.frame.cells.map { JSONObject().put("range", it.range.toString())
                                                .put("roi", it.roi.flattenToString()).put("mapping", JSONArray(it.mapping))
                                                .put("fillInteriorInRoi", it.fillInteriorInRoi?.flattenToString() ?: JSONObject.NULL)
                                                .put("fillPaintExclusionPx", it.fillPaintExclusionPx) }))
                                        val pixels = shot.frame.cells.map { c ->
                                            check(!c.roi.isEmpty && Rect(0, 0, shot.bitmap.width, shot.bitmap.height).contains(c.roi))
                                            IntArray(c.roi.width() * c.roi.height()).also { shot.bitmap.getPixels(it, 0, c.roi.width(), c.roi.left, c.roi.top, c.roi.width(), c.roi.height()) }
                                        }
                                        item.put("status", "captured-before-scoring")
                                        return Photo(shot.frame, pixels)
                                    } finally { shot.bitmap.recycle() }
                                }
                                fun dark(pixel: Int) = Color.alpha(pixel) == 255 && Color.red(pixel) < 100 && Color.green(pixel) < 100 && Color.blue(pixel) < 100
                                fun near(a: Int, b: Int) = Color.alpha(a) == 255 && abs(Color.red(a) - Color.red(b)) <= 12 &&
                                    abs(Color.green(a) - Color.green(b)) <= 12 && abs(Color.blue(a) - Color.blue(b)) <= 12
                                // AllDoc range fill has alpha 0x29. Foreground grain preserves that alpha
                                // but may change any overlay RGB channel. For opaque destination d and any
                                // overlay s in 0..255, source-over lies in [214*d,214*d+41*255]/255.
                                // Two 8-bit levels conservatively cover premultiply/composite rounding;
                                // this is not a tolerance selected from a captured image.
                                fun selectionFillChannel(before: Int, after: Int): Boolean {
                                    val low = (214 * before / 255 - 2).coerceAtLeast(0)
                                    val high = ((214 * before + 41 * 255 + 254) / 255 + 2).coerceAtMost(255)
                                    return after in low..high
                                }
                                fun selectionFillPixel(before: Int, after: Int) =
                                    Color.alpha(before) == 255 && Color.alpha(after) == 255 &&
                                        selectionFillChannel(Color.red(before), Color.red(after)) &&
                                        selectionFillChannel(Color.green(before), Color.green(after)) &&
                                        selectionFillChannel(Color.blue(before), Color.blue(after))
                                fun authored(photo: Photo) {
                                    photo.stamp.cells.forEachIndexed { i, c ->
                                        val pixels = photo.pixels[i]
                                        val color = app.smallthingz.alldoc.engine.populatedWorksheetLandmarkColor(c.range.firstRow, c.range.firstColumn)
                                        check(pixels.count { near(it, color) } >= pixels.size / 2) { "Authored fill missing at ${c.range}" }
                                        check(pixels.count(::dark) >= 6) { "Numeric ink missing at ${c.range}" }
                                    }
                                }
                                awaitNativeCopy(deadline, "mount the populated landscape worksheet") {
                                    onMain(scenario) { mounted.isLaidOut && view.isLaidOut && view.isAttachedToWindow &&
                                        view.isShown && view.hasWindowFocus() && view.bodySize.height > 0 && reader.sheetFrame != null }
                                }
                                val ready = capture("ready", null); authored(ready)
                                assertEquals(SheetPosition(range.sheet), ready.stamp.pose)
                                // Pan by two authored rows using real pointer movement; stationary tail prevents a fling.
                                lateinit var start: WorksheetPoint
                                var distance = 0f
                                scenario.onActivity { activity ->
                                    owner(activity)
                                    val h = view.headerSize; val b = view.bodySize
                                    start = WorksheetPoint(h.x + b.width * .75f, h.y + b.height * .75f)
                                    distance = (geometry.rowEdge(2) * worksheetScale(1f, view.resources.displayMetrics.density.toDouble())).toFloat()
                                    check(start.y - distance > h.y + 10)
                                }
                                val down = SystemClock.uptimeMillis()
                                fun event(action: Int, y: Float) = scenario.onActivity { activity ->
                                    owner(activity)
                                    val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, start.x, y, 0)
                                    try { assertTrue(view.dispatchTouchEvent(e)) } finally { e.recycle() }
                                }
                                event(MotionEvent.ACTION_DOWN, start.y)
                                for (step in 1..8) { SystemClock.sleep(16); event(MotionEvent.ACTION_MOVE, start.y - distance * step / 8f) }
                                SystemClock.sleep(160); event(MotionEvent.ACTION_MOVE, start.y - distance)
                                event(MotionEvent.ACTION_UP, start.y - distance)
                                val panned = capture("panned", null); authored(panned)
                                check(panned.stamp.pose.y >= geometry.rowEdge(1) && panned.stamp.pose.y <= geometry.rowEdge(3))
                                assertEquals(ready.stamp.pose.x, panned.stamp.pose.x, .001)
                                assertEquals(1f, panned.stamp.pose.zoom, 0f)
                                check(ready.stamp.cells.first().roi.top != panned.stamp.cells.first().roi.top)
                                fun drag(from: WorksheetPoint, to: WorksheetPoint, duration: Long) {
                                    val density = view.resources.displayMetrics.density
                                    pointer(scenario, view, from.x / density, from.y / density, to.x / density, to.y / density, duration)
                                }
                                lateinit var first: WorksheetPoint
                                scenario.onActivity { exposed(bounds(SheetCellRange(range.sheet, 5, 1)), 8f * view.resources.displayMetrics.density); first = bounds(SheetCellRange(range.sheet, 5, 1)).center }
                                drag(first, first, ViewConfiguration.getLongPressTimeout().toLong() + 150)
                                awaitNativeCopy(deadline, "select B6 in the actually panned worksheet") {
                                    onMain(scenario) { selectionField.get(view) == SheetCellRange(range.sheet, 5, 1) && !mounted.isLayoutRequested && !view.isLayoutRequested }
                                }
                                lateinit var handle: WorksheetPoint
                                lateinit var end: WorksheetPoint
                                scenario.onActivity { activity ->
                                    owner(activity); assertEquals(panned.stamp.pose, view.currentPosition)
                                    exposed(bounds(range), 8f * view.resources.displayMetrics.density)
                                    handle = bounds(SheetCellRange(range.sheet, 5, 1)).bottomRight
                                    end = bounds(SheetCellRange(range.sheet, 6, 2)).center
                                }
                                drag(handle, end, 180)
                                awaitNativeCopy(deadline, "extend visible selection to B6:C7") {
                                    onMain(scenario) { selectionField.get(view) == range && "selected B6:C7" in state(mounted).split(", ") }
                                }
                                val selected = capture("selected", range)
                                assertEquals(panned.stamp.pose, selected.stamp.pose)
                                assertEquals(panned.stamp.revision, selected.stamp.revision)
                                val fillWitnesses = JSONArray(); report.put("selectedFillWitnesses", fillWitnesses)
                                val inkWitnesses = JSONArray(); report.put("selectedInkWitnesses", inkWitnesses)
                                for (i in cells.indices) {
                                    assertEquals(panned.stamp.cells[i].mapping, selected.stamp.cells[i].mapping)
                                    val before = panned.pixels[i]; val after = selected.pixels[i]
                                    if (cells[i].firstColumn == 4) assertArrayEquals("Selection must not repaint unselected E cells beyond the handle paint", before, after)
                                    else {
                                        val cell = panned.stamp.cells[i]
                                        val interior = requireNotNull(cell.fillInteriorInRoi)
                                        assertEquals(interior, selected.stamp.cells[i].fillInteriorInRoi)
                                        assertEquals(cell.fillPaintExclusionPx, selected.stamp.cells[i].fillPaintExclusionPx)
                                        val color = app.smallthingz.alldoc.engine.populatedWorksheetLandmarkColor(cell.range.firstRow, cell.range.firstColumn)
                                        // Only authored background in the predeclared geometric interior can witness
                                        // fill. Neither changed numeric ink nor border/handle pixels can earn credit.
                                        val background = before.indices.filter { index ->
                                            interior.contains(index % cell.roi.width(), index / cell.roi.width()) && near(before[index], color)
                                        }
                                        val changed = background.count { before[it] != after[it] }
                                        val area = interior.width() * interior.height()
                                        fillWitnesses.put(JSONObject().put("range", cell.range.toString())
                                            .put("interiorInRoi", interior.flattenToString()).put("interiorPixels", area)
                                            .put("paintExclusionPx", cell.fillPaintExclusionPx).put("authoredBackgroundPixels", background.size)
                                            .put("changedBackgroundPixels", changed))
                                        check(background.size >= maxOf(10, (area + 1) / 2)) { "Authored background missing in fixed fill interior" }
                                        check(changed >= 10) { "Logical selection has no visible interior selected fill" }
                                        // The same predeclared geometry excludes opaque rims/rings for ink as
                                        // well as fill. Masks are derived only from the BEFORE capture, never
                                        // moved or selected using the result. Retain the 95% coverage requirement
                                        // while comparing appearance-correct samples instead of RGB<100 twice.
                                        val ink = before.indices.filter { index ->
                                            interior.contains(index % cell.roi.width(), index / cell.roi.width()) && dark(before[index])
                                        }
                                        val core = ink.filter { before[it] == Color.BLACK }
                                        val matchingInk = ink.count { selectionFillPixel(before[it], after[it]) }
                                        val matchingCore = core.count { selectionFillPixel(before[it], after[it]) }
                                        val matchingBackground = background.count { selectionFillPixel(before[it], after[it]) }
                                        inkWitnesses.put(JSONObject().put("range", cell.range.toString())
                                            .put("interiorInRoi", interior.flattenToString()).put("paintExclusionPx", cell.fillPaintExclusionPx)
                                            .put("fillAlpha", 41).put("channelRoundingAllowance", 2)
                                            .put("baselineDarkPixels", ink.size).put("baselineBlackCorePixels", core.size)
                                            .put("compositeMatchingInkPixels", matchingInk).put("compositeMatchingCorePixels", matchingCore)
                                            .put("baselineBackgroundPixels", background.size).put("compositeMatchingBackgroundPixels", matchingBackground))
                                        check(ink.size >= 6 && core.size >= 6) { "No nonvacuous numeric ink/core in fixed interior" }
                                        check(matchingCore == core.size && matchingInk * 100 >= ink.size * 95) {
                                            "Selection erased or obscured numeric interior ink"
                                        }
                                        check(matchingBackground * 100 >= background.size * 95) {
                                            "Selection obscured the numeric interior background"
                                        }
                                    }
                                }
                                report.put("panAndVisibleSelectionPixelsPassed", true).put("selectedRange", "B6:C7").put("expectedTsv", expected)
                                copyBundledGridRange(scenario, mounted, deadline, expected, ::owner, "B6:C7", ::sameSource)
                                report.put("exactTsvCopied", true).put("clipboardRestored", true)
                            } catch (caught: Throwable) { mountedFailure = caught; throw caught }
                            finally {
                                try { scenario.onActivity { binding?.cancel(); host?.dispose() } }
                                catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                            }
                        }
                    }
                    }
                } catch (caught: Throwable) { sourceFailure = caught; throw caught }
                finally {
                    try {
                        val after = sha(source); report.put("sourceSha256After", after).put("sourceUnchanged", after == sourceHash)
                        assertEquals(sourceHash, after); assertFalse(fixture.store.copySettings().enabled)
                    } catch (cleanup: Throwable) { sourceFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            check(report.getBoolean("orientationRestored") && report.getBoolean("clipboardRestored"))
            report.put("status", "passed")
        } catch (caught: Throwable) { failure = caught; report.put("failure", caught.toString()); throw caught }
        finally {
            try { File(directory, "report.json").also { check(it.createNewFile()); it.writeText(report.toString(2)) } }
            catch (writeFailure: Throwable) { failure?.addSuppressed(writeFailure) ?: throw writeFailure }
        }
    }

    /** Maintained owned-Activity request/restore pattern; mounted content is created only after recreation settles. */
    private fun worksheetLandscape(scenario: ActivityScenario<ReaderTestActivity>, report: JSONObject, action: () -> Unit) {
        var originalRequest = 0; var originalConfiguration = 0; var originalRotation = 0
        var task = -1; var display = -1; var font = 0f; var density = 0
        val originalDisplaySize = android.graphics.Point()
        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.taskId == task && activity.isTaskRoot && activity.window.decorView.display?.displayId == display)
            assertEquals(font, activity.resources.configuration.fontScale, 0f)
            assertEquals(density, activity.resources.displayMetrics.densityDpi)
        }
        fun settle(request: Int, configuration: Int, limit: Long = SystemClock.uptimeMillis() + 5000,
            restoringPose: Boolean = false) {
            var last = "No owned Activity sample"
            do {
                var ready = false
                scenario.onActivity { activity ->
                    verify(activity)
                    val decor = activity.window.decorView
                    val screen = requireNotNull(decor.display)
                    val size = android.graphics.Point().also(screen::getRealSize)
                    ready = activity.requestedOrientation == request && activity.resources.configuration.orientation == configuration &&
                        decor.isAttachedToWindow && decor.hasWindowFocus() &&
                        (configuration != android.content.res.Configuration.ORIENTATION_LANDSCAPE || decor.width > decor.height) &&
                        (!restoringPose || (screen.rotation == originalRotation && size == originalDisplaySize && decor.height > decor.width))
                    last = "request=${activity.requestedOrientation} configuration=${activity.resources.configuration.orientation} " +
                        "rotation=${screen.rotation} display=${size.x}x${size.y} window=${decor.width}x${decor.height} " +
                        "attached=${decor.isAttachedToWindow} focused=${decor.hasWindowFocus()}"
                }
                if (ready) return
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < limit)
            error("Owned worksheet orientation did not settle: expectedRequest=$request expectedConfiguration=$configuration " +
                "restoringPose=$restoringPose expectedRotation=$originalRotation expectedSize=$originalDisplaySize; $last")
        }
        scenario.onActivity { activity ->
            activity.verifyTestDisplay(); check(activity.isTaskRoot)
            val screen = requireNotNull(activity.window.decorView.display)
            task = activity.taskId; display = screen.displayId
            check(display == android.view.Display.DEFAULT_DISPLAY)
            originalRequest = activity.requestedOrientation; originalConfiguration = activity.resources.configuration.orientation
            originalRotation = screen.rotation; font = activity.resources.configuration.fontScale; density = activity.resources.displayMetrics.densityDpi
            screen.getRealSize(originalDisplaySize)
            check(originalConfiguration == android.content.res.Configuration.ORIENTATION_PORTRAIT &&
                originalDisplaySize.y > originalDisplaySize.x && activity.window.decorView.height > activity.window.decorView.width) {
                "Admit an ordinary portrait caller/fixture before the owned landscape request"
            }
            report.put("orientationBefore", JSONObject().put("requested", originalRequest).put("configuration", originalConfiguration)
                .put("displayRotation", originalRotation).put("fontScale", font).put("densityDpi", density).put("taskId", task))
        }
        var primary: Throwable? = null
        try {
            val landscape = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            scenario.onActivity { verify(it); it.requestedOrientation = landscape }
            settle(landscape, android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            scenario.onActivity { activity ->
                val screen = requireNotNull(activity.window.decorView.display)
                val size = android.graphics.Point().also(screen::getRealSize)
                check(screen.rotation != originalRotation && size.x > size.y) { "A local wide/letterboxed view is not actual display landscape" }
                report.put("orientationDuring", JSONObject()
                    .put("requested", activity.requestedOrientation).put("configuration", activity.resources.configuration.orientation)
                    .put("displayRotation", screen.rotation).put("displayWidth", size.x).put("displayHeight", size.y)
                    .put("windowWidth", activity.window.decorView.width).put("windowHeight", activity.window.decorView.height))
            }
            report.put("actualDisplayLandscapeQualified", true)
            action()
        } catch (caught: Throwable) { primary = caught; throw caught }
        finally {
            try {
                val restoreLimit = SystemClock.uptimeMillis() + 5000
                // UNSPECIFIED restores a policy, not the display pose captured before landscape.
                // Recover that pose while this owned fixture still controls orientation, then release it.
                val portrait = if (originalRotation == android.view.Surface.ROTATION_180 ||
                    originalRotation == android.view.Surface.ROTATION_270)
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                var poseFailure: Throwable? = null
                try {
                    scenario.onActivity { verify(it); it.requestedOrientation = portrait }
                    settle(portrait, originalConfiguration, restoreLimit, restoringPose = true)
                } catch (caught: Throwable) { poseFailure = caught; throw caught }
                finally {
                    // Even a failed pose recovery must attempt to release the temporary request.
                    try {
                        scenario.onActivity { verify(it); it.requestedOrientation = originalRequest }
                        settle(originalRequest, originalConfiguration, restoreLimit, restoringPose = true)
                    } catch (release: Throwable) { poseFailure?.addSuppressed(release) ?: throw release }
                }
                scenario.onActivity { activity ->
                    verify(activity)
                    val screen = requireNotNull(activity.window.decorView.display)
                    assertEquals(originalRotation, screen.rotation)
                    assertEquals(originalDisplaySize, android.graphics.Point().also(screen::getRealSize))
                }
                report.put("orientationRestored", true)
            } catch (restore: Throwable) { primary?.addSuppressed(restore) ?: throw restore }
        }
    }

    private fun awaitNativeCopy(deadline: Long, phase: String, ready: () -> Boolean) {
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready() && SystemClock.elapsedRealtime() < deadline) return
            SystemClock.sleep(25)
        }
        fail("Timed out waiting to $phase")
    }

    private fun action(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost, label: String): () -> Boolean {
        var result: (() -> Boolean)? = null
        await { onMain(scenario) { result = actionOrNull(host, label); result != null } }
        return requireNotNull(result)
    }
    private fun actionOnMain(host: NativeWorksheetHost, label: String) = requireNotNull(actionOrNull(host, label))
    private fun state(host: NativeWorksheetHost): String {
        val info = host.worksheet.createAccessibilityNodeInfo()
        val value = if (android.os.Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text
        info.recycle()
        return value?.toString().orEmpty()
    }
    private fun actionOrNull(host: NativeWorksheetHost, label: String): (() -> Boolean)? {
        val info = host.worksheet.createAccessibilityNodeInfo()
        val id = info.actionList.firstOrNull { it.label?.toString() == label }?.id
        info.recycle()
        return id?.let { { host.worksheet.performAccessibilityAction(it, null) } }
    }
    private fun button(view: View, text: String): Button? {
        if (view is Button && view.isShown && view.text.toString() == text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) button(view.getChildAt(i), text)?.let { return it }
        return null
    }
    private fun onMain(scenario: ActivityScenario<ReaderTestActivity>, block: () -> Boolean): Boolean {
        var result = false; scenario.onActivity { result = block() }; return result
    }
    private fun pointer(scenario: ActivityScenario<ReaderTestActivity>, view: View,
        x: Float, y: Float, endX: Float, endY: Float, duration: Long) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, px: Float, py: Float) = scenario.onActivity { activity ->
            val density = activity.resources.displayMetrics.density
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, px * density, py * density, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(duration)
        if (x != endX || y != endY) send(MotionEvent.ACTION_MOVE, endX, endY)
        send(MotionEvent.ACTION_UP, endX, endY)
    }
    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) { if (condition()) return; SystemClock.sleep(25) }
        fail("Worksheet action did not settle")
    }
    private fun copyBundledGridRange(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost,
        deadline: Long, expected: String, owner: (ReaderTestActivity) -> Unit,
        expectedSelection: String = "A1:B2", sameSource: () -> Boolean) {
        val token = "worksheet-copy-${UUID.randomUUID()}"
        lateinit var clipboard: ClipboardManager
        lateinit var decor: View
        var previous: ClipData? = null
        var wroteToken = false
        var custodyLost = false
        var tokenTime: Long? = null
        var requested = false
        var resultTime: Long? = null
        var failure: Throwable? = null
        fun textOnly(clip: ClipData): Boolean = (0 until clip.itemCount).all { index ->
            val item = clip.getItemAt(index)
            item.uri == null && item.intent == null && item.htmlText == null && item.text != null
        }
        fun sameRestorableContent(original: ClipData?, current: ClipData?): Boolean {
            if (original == null) return current == null && !clipboard.hasPrimaryClip()
            if (current == null || !textOnly(current)) return false
            val before = original.description
            val after = current.description
            return original.itemCount == current.itemCount &&
                before.label?.toString() == after.label?.toString() &&
                before.mimeTypeCount == after.mimeTypeCount &&
                (0 until before.mimeTypeCount).all { before.getMimeType(it) == after.getMimeType(it) } &&
                (0 until original.itemCount).all { index ->
                    original.getItemAt(index).text?.toString() == current.getItemAt(index).text?.toString()
                }
        }
        fun matches(clip: ClipData?, label: String, text: String): Boolean = clip != null && clip.itemCount == 1 &&
            textOnly(clip) && clip.description.mimeTypeCount == 1 && clip.description.getMimeType(0) == "text/plain" &&
            clip.description.label?.toString() == label && clip.getItemAt(0).text?.toString() == text
        fun observe(copy: ClipData?) {
            val timestamp = copy?.description?.timestamp ?: return
            if (requested && timestamp >= requireNotNull(tokenTime) && matches(copy, "AllDoc", expected) && resultTime == null)
                resultTime = timestamp
        }
        fun ownsToken(clip: ClipData?) = tokenTime != null && clip?.description?.timestamp == tokenTime && matches(clip, token, token)
        fun ownsResult(clip: ClipData?) = resultTime != null && clip?.description?.timestamp == resultTime && matches(clip, "AllDoc", expected)
        try {
            scenario.onActivity { activity ->
                owner(activity)
                decor = activity.window.decorView
                assertTrue("selected $expectedSelection" in state(host).split(", "))
                val copyAction = actionOnMain(host, "Copy selected cells")
                clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                val original = clipboard.primaryClip
                previous = original
                check(original != null || !clipboard.hasPrimaryClip()) { "The original clipboard is not readable" }
                check(original == null || textOnly(original)) { "A restorable text clipboard is required" }
                val current = clipboard.primaryClip
                check(sameRestorableContent(original, current) &&
                    original?.description?.timestamp == current?.description?.timestamp) {
                    "Clipboard changed before the worksheet test's first write"
                }
                clipboard.setPrimaryClip(ClipData.newPlainText(token, token))
                wroteToken = true
                val written = requireNotNull(clipboard.primaryClip)
                check(matches(written, token, token)) { "Clipboard changed before worksheet Copy" }
                tokenTime = written.description.timestamp
                requested = copyAction()
                assertTrue("The live worksheet must admit Copy", requested)
            }
            awaitNativeCopy(deadline, "copy the exact authored worksheet TSV") {
                var copied = false
                scenario.onActivity { activity ->
                    owner(activity)
                    val current = clipboard.primaryClip
                    observe(current)
                    copied = ownsResult(current)
                    if (!copied && !ownsToken(current)) {
                        custodyLost = true
                        host.dispose()
                        throw AssertionError("Clipboard ownership changed while Copy was pending; current content preserved")
                    }
                    assertTrue("selected $expectedSelection" in state(host).split(", "))
                }
                copied
            }
        } catch (primary: Throwable) {
            failure = primary
            throw primary
        } finally {
            if (wroteToken && !custodyLost) try {
                scenario.onActivity { activity ->
                    host.dispose() // Revoke the async writer before testing restoration ownership.
                    activity.verifyTestDisplay()
                    val view = host.worksheet
                    check(activity.window.decorView === decor && view.rootView === decor &&
                        view.isAttachedToWindow && view.isShown && view.hasWindowFocus() && sameSource()) {
                        "Clipboard restore requires the same focused worksheet fixture and source"
                    }
                    val current = clipboard.primaryClip
                    observe(current)
                    check(ownsToken(current) || ownsResult(current)) { "Clipboard ownership changed; current content preserved" }
                    previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    // Android can assign a new timestamp on setPrimaryClip. Verify the
                    // original payload and metadata without retrying an ambiguous write.
                    check(sameRestorableContent(previous, clipboard.primaryClip)) {
                        "Clipboard restoration readback did not match"
                    }
                }
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

}
