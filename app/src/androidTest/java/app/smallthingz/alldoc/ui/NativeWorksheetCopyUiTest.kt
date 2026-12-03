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
    private enum class BundledGrid(val mime: String, val sourceSha256: String) {
        ODS("application/vnd.oasis.opendocument.spreadsheet",
            "0b34b703b092b2aae9c279b2e28eb1fa7445656e920c96a7838b87630f651167"),
        FODS("application/vnd.oasis.opendocument.spreadsheet-flat-xml",
            "c938508cbbd605aa70c66ecb0022f83984b4ebf1d0953f68b552510e217fb7a7"),
        XLS("application/vnd.ms-excel",
            "c47164617908004c00372232c70d22681b182a2be5fb9dd6bdb0dc6144662aa0"),
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 55_000)
    fun bundledOdsNormalRangeCopiesExactTsv() {
        copyBundledGrid(BundledGrid.ODS)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 55_000)
    fun bundledFodsNormalRangeCopiesExactTsv() {
        copyBundledGrid(BundledGrid.FODS)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 55_000)
    fun bundledXlsNormalRangeCopiesExactTsv() {
        copyBundledGrid(BundledGrid.XLS)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 55_000)
    fun bundledOdsAdaptiveDarkKeepsPopulatedInkAndCopiesExactTsv() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        val nonce = args.getString("alldocEvidenceNonce") ?: UUID.randomUUID().toString().replace("-", "")
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        val directory = File(instrumentation.targetContext.cacheDir, "ods-populated-dark-$nonce")
        check(directory.mkdir()) { "ODS evidence nonce was already used" }
        val evidence = OdsWindowEvidence(directory, nonce)
        evidence.run {
            val grid = BundledGrid.ODS
            copyBundledGrid("ods", grid.mime, grid.sourceSha256, "ODS", evidence)
        }
    }

    private fun copyBundledGrid(grid: BundledGrid) = copyBundledGrid(
        grid.name.lowercase(), grid.mime, grid.sourceSha256, if (grid == BundledGrid.FODS) "ODS" else grid.name)

    internal fun verifyBundledWorksheetRange(extension: String, mime: String, sha256: String) {
        assumeTrue("Mounted worksheet Copy requires API 29+", android.os.Build.VERSION.SDK_INT >= 29)
        require(extension in setOf("xlsm", "xltx", "xltm"))
        assertEquals(app.smallthingz.alldoc.core.DocumentFormats.mimeType("office-guide.$extension"), mime.lowercase())
        copyBundledGrid(extension, mime, sha256, "XLSX")
    }

    internal fun verifyBundledOtsRange(extension: String, mime: String, sha256: String) {
        assumeTrue("Mounted worksheet Copy requires API 29+", android.os.Build.VERSION.SDK_INT >= 29)
        require(extension == "ots")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val example = app.smallthingz.alldoc.sources.ExampleDocuments.list(context).single { it.id == "office-ots" }
        assertEquals(extension, example.extension)
        assertEquals("examples/office/office-guide.ots", example.asset)
        assertEquals("application/vnd.oasis.opendocument.spreadsheet-template", mime)
        assertEquals(mime, example.mime)
        assertEquals(sha256, example.sha256)
        copyBundledGrid(extension, mime, sha256, "ODS")
    }

    private fun copyBundledGrid(extension: String, mime: String, sha256: String, expectedFormat: String,
        evidence: OdsWindowEvidence? = null) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val verifyFrame = expectedFormat == "XLSX" || extension == "ots" || evidence != null
        val fileName = "office-guide.$extension"
        val bytes = instrumentation.targetContext.assets.open("examples/office/$fileName").use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        assertEquals(sha256, hash)
        var appearance = evidence?.light ?: ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
        evidence?.recordSourceBefore(hash, bytes.size)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val source = File(fixture.context.filesDir, fileName).apply { writeBytes(bytes) }
            val uri = Uri.fromFile(source)
            // The saved fixture tables contain these exact four cells. Each row ends in LF.
            val expected = "AllDoc reading plan\tMinutes\nField guide\t15\n"
            var failure: Throwable? = null
            try {
                if (evidence != null) AppAppearanceStore(fixture.context).writeAppearance(evidence.appAppearance)
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(appearance) }
                fixture.stateBarrier()
                var epoch = -1L
                fixture.act { reader ->
                    reader.open(uri, mimeHint = mime)
                    epoch = reader.documentId
                }
                awaitNativeCopy(deadline, "admit the authored $extension workbook") {
                    var ready = false
                    fixture.act { reader ->
                        assertNull(reader.error)
                        ready = !reader.loading && reader.sheetMode && reader.sheetGeometry != null
                    }
                    ready
                }
                checkBundledGridWindowAdmission()
                launchReaderTestActivity().use { scenario ->
                    var host: NativeWorksheetHost? = null
                    var binding: Job? = null
                    var mountedFailure: Throwable? = null
                    var fonts: String? = null
                    lateinit var geometry: SheetGeometry
                    val reader = fixture.reader
                    try {
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            geometry = requireNotNull(reader.sheetGeometry)
                            fonts = reader.documentFontGeneration
                            val mounted = NativeWorksheetHost(activity)
                            host = mounted
                            activity.setContentView(mounted, ViewGroup.LayoutParams(-1, -1))
                            mounted.bind(reader, true)
                            if (evidence != null) binding = activity.lifecycleScope.launch {
                                reader.changes.collect { mounted.bind(reader, true) }
                            }
                        }
                        val mounted = requireNotNull(host)
                        val view = mounted.worksheet
                        var rangePose: SheetPosition? = null
                        fun owner(activity: ReaderTestActivity) {
                            activity.verifyTestDisplay()
                            assertTrue(view.isAttachedToWindow && view.isShown && view.hasWindowFocus())
                            assertSame(activity.window.decorView, view.rootView)
                            assertEquals(epoch, reader.documentId)
                            assertEquals(uri, reader.source)
                            assertEquals(hash, reader.documentHash)
                            assertTrue(!reader.loading && reader.sheetMode && !reader.textMode)
                            assertEquals(appearance, reader.effectiveSettings)
                            assertEquals(expectedFormat, reader.info?.format)
                            if (expectedFormat == "XLSX") {
                                assertEquals("VISUAL_BEST_EFFORT", reader.info?.fidelity)
                                assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", reader.info?.mimeType)
                                assertNotNull(fonts)
                            } else if (extension == "ots") {
                                // The ZIP probe retains the template MIME; the spreadsheet body supplies ODS.
                                assertEquals(mime, reader.info?.mimeType)
                                assertEquals("TEXT_STRUCTURE", reader.info?.fidelity)
                            }
                            if (verifyFrame) {
                                assertTrue(reader.info?.supportsSheets == true)
                                rangePose?.let { assertEquals(it, view.currentPosition) }
                                assertEquals(fonts, reader.documentFontGeneration)
                                val frame = requireNotNull(reader.sheetFrame)
                                assertEquals(geometry.sheet.index, frame.viewport.sheet)
                                assertFalse(frame.bitmap.isRecycled)
                            }
                            assertSame(geometry, reader.sheetGeometry)
                            assertEquals(geometry.sheet.index, reader.sheetPosition.sheet)
                        }
                        awaitNativeCopy(deadline, "bind the authored $extension worksheet to the visible grid") {
                            onMain(scenario) {
                                mounted.bind(reader, true)
                                assertNull(reader.sheetsError)
                                reader.sheetFrame?.bitmap?.isRecycled == false && view.isEnabled && view.isShown &&
                                    view.hasWindowFocus() && view.bodySize.width > 0 && view.bodySize.height > 0
                            }
                        }
                        fun bounds(row: Int, column: Int): WorksheetRect = worksheetSelectionBounds(
                            geometry, view.currentPosition, view.headerSize, SheetCellRange(geometry.sheet.index, row, column),
                            view.resources.displayMetrics.density.toDouble())
                        fun checkVisible(point: WorksheetPoint) {
                            val header = view.headerSize
                            val body = view.bodySize
                            assertTrue("Measured worksheet endpoint must be exposed in the worksheet body",
                                point.x > header.x && point.x < header.x + body.width &&
                                    point.y > header.y && point.y < header.y + body.height)
                        }
                        fun drag(start: WorksheetPoint, end: WorksheetPoint, duration: Long) {
                            check(deadline - SystemClock.elapsedRealtime() > duration)
                            val density = view.resources.displayMetrics.density
                            pointer(scenario, view, start.x / density, start.y / density,
                                end.x / density, end.y / density, duration)
                        }
                        val darkCapture = evidence?.let { window ->
                            val pose = SheetPosition(geometry.sheet.index)
                            val range = SheetCellRange(pose.sheet, 0, 0, 1, 1)
                            var revision = -1L
                            scenario.onActivity { activity ->
                                owner(activity)
                                revision = reader.sheetSelectionRevision
                                assertEquals("Reading plan", geometry.sheet.name)
                                assertEquals("TEXT_STRUCTURE", reader.info?.fidelity)
                                assertEquals(mime, reader.info?.mimeType)
                                assertTrue(geometry.merges.isEmpty() && geometry.sheet.freezeRows == 0 && geometry.sheet.freezeColumns == 0)
                                assertEquals(pose, reader.sheetPosition)
                                assertEquals(pose, view.currentPosition)
                            }
                            val authored = runBlocking {
                                withTimeout(5_000) {
                                    withContext(Dispatchers.Main) { reader.sheetSelectionText(range, epoch, revision) }
                                }
                            }
                            assertEquals("The populated cells must come from the admitted ODS", expected, authored)
                            window.recordAuthoredCells(expected)
                            val light = window.capture(scenario, mounted, reader, geometry, pose, revision, appearance,
                                selected = null, phase = "light", deadline = deadline, owner = ::owner)
                            appearance = window.dark
                            fixture.act { it.setAppearance(appearance, epoch) }
                            val dark = window.capture(scenario, mounted, reader, geometry, pose, revision, appearance,
                                selected = null, phase = "dark", deadline = deadline, owner = ::owner)
                            window.assertSamePopulatedInk(light, dark)
                            dark
                        }
                        lateinit var first: WorksheetPoint
                        scenario.onActivity { activity ->
                            if (verifyFrame) rangePose = darkCapture?.pose ?: view.currentPosition
                            owner(activity)
                            if (extension == "xls") assertEquals("application/vnd.ms-excel", reader.info?.mimeType)
                            assertEquals(0, reader.info?.pageCount)
                            assertEquals("Reading plan", geometry.sheet.name)
                            assertEquals(4, geometry.sheet.usedRows)
                            assertEquals(3, geometry.sheet.usedColumns)
                            assertTrue(geometry.merges.isEmpty())
                            assertFalse(state(mounted).contains("selected "))
                            first = bounds(0, 0).center
                            checkVisible(first)
                        }
                        drag(first, first, ViewConfiguration.getLongPressTimeout().toLong() + 150)
                        awaitNativeCopy(deadline, "select measured $extension cell A1") {
                            onMain(scenario) { state(mounted).endsWith(", selected A1") }
                        }
                        val settled = evidence?.awaitSelectionLayout(scenario, mounted,
                            SheetCellRange(geometry.sheet.index, 0, 0), deadline)
                        lateinit var handle: WorksheetPoint
                        lateinit var last: WorksheetPoint
                        scenario.onActivity { activity ->
                            if (evidence != null) {
                                val pose = requireNotNull(rangePose)
                                val range = SheetCellRange(pose.sheet, 0, 0, 1, 1)
                                val area = worksheetSelectionBounds(geometry, pose, view.headerSize, range,
                                    view.resources.displayMetrics.density.toDouble())
                                evidence.exposedRange(view, area, "A1 handle drag after the measured selection toolbar")
                                assertEquals(pose, reader.sheetPosition)
                            }
                            owner(activity)
                            handle = bounds(0, 0).bottomRight
                            last = bounds(1, 1).center
                            if (evidence != null) {
                                val firstCell = SheetCellRange(geometry.sheet.index, 0, 0)
                                evidence.verifyDragEndpoints(mounted, firstCell, requireNotNull(settled), handle, last)
                            } else {
                                checkVisible(handle)
                                checkVisible(last)
                            }
                        }
                        drag(handle, last, 180)
                        awaitNativeCopy(deadline, "drag the real handle across A1:B2") {
                            onMain(scenario) {
                                "selected A1:B2" in state(mounted).split(", ") &&
                                    actionOrNull(mounted, "Copy selected cells") != null
                            }
                        }
                        if (evidence != null) {
                            val dark = requireNotNull(darkCapture)
                            val selected = SheetCellRange(geometry.sheet.index, 0, 0, 1, 1)
                            val capture = evidence.capture(scenario, mounted, reader, geometry, requireNotNull(rangePose),
                                dark.revision, appearance, selected, "dark-selected", deadline, ::owner)
                            evidence.assertSelectedInk(dark, capture)
                        }
                        copyBundledGridRange(scenario, mounted, deadline, expected, ::owner) {
                            reader.documentId == epoch && reader.source == uri && reader.documentHash == hash &&
                                (!verifyFrame || reader.documentFontGeneration == fonts &&
                                    reader.sheetGeometry === geometry && reader.effectiveSettings == appearance)
                        }
                        evidence?.recordCopy()
                    } catch (error: Throwable) {
                        mountedFailure = error
                        throw error
                    } finally {
                        try { scenario.onActivity { binding?.cancel(); host?.dispose() } }
                        catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                    }
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    val after = source.readBytes()
                    evidence?.recordSourceAfter(after)
                    assertArrayEquals("Worksheet gestures and Copy changed the owned source", bytes, after)
                    assertFalse(fixture.store.copySettings().enabled)
                } catch (verification: Throwable) { failure?.addSuppressed(verification) ?: throw verification }
            }
            if (extension == "xls") instrumentation.sendStatus(2, Bundle().apply {
                val report = org.json.JSONObject().put("format", expectedFormat).put("sha256", hash)
                    .put("range", "A1:B2").put("copiedText", expected).put("clipboardRestored", true)
                    .put("sourceBytesVerified", true)
                putString("stream", "ALLDOC_XLS_NORMAL_COPY $report\n")
            })
        }
    }

    private class OdsWindowEvidence(private val directory: File, nonce: String) {
        val appAppearance = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
        val light = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = false, tint = false)
        val dark = light.copy(mode = ReadingMode.ADAPTIVE)
        private val phases = JSONArray()
        private val report = JSONObject().put("schema", 1).put("nonce", nonce).put("status", "failed").put("phases", phases)
        private val boundFrame = NativeWorksheetView::class.java.getDeclaredField("frame").apply { isAccessible = true }
        private val boundSelection = NativeWorksheetView::class.java.getDeclaredField("selection").apply { isAccessible = true }
        private val publishedAppearance = ReaderModel::class.java.getDeclaredField("sheetFrameAppearance").apply { isAccessible = true }

        data class SelectionLayout(val toolbar: Rect, val worksheet: Rect, val header: WorksheetPoint,
            val body: WorksheetSize)
        data class CellMapping(val localRoi: Rect, val localEdges: WorksheetRect)
        data class CellProbe(val bitmapRoi: Rect, val mapping: CellMapping)
        // The strict committed-window helper compares this stamp at pre-draw and both PixelCopy boundaries.
        private data class Stamp(val window: Rect, val cells: List<CellProbe>, val scale: Double, val frame: SheetFrame,
            val tileGenerations: List<Int>, val revision: Long, val appearance: ThemeSettings,
            val selection: SheetCellRange?, val selectionLayout: SelectionLayout?)
        data class Capture(val window: Rect, val cells: List<CellProbe>, val scale: Double, val pose: SheetPosition,
            val revision: Long, val pixels: List<IntArray>, val phase: JSONObject)
        private data class Ink(val ink: BooleanArray, val inkCount: Int)

        fun run(block: () -> Unit) {
            var failure: Throwable? = null
            try {
                block()
                report.put("status", "passed")
            } catch (error: Throwable) {
                failure = error
                report.put("error", error.toString())
                throw error
            } finally {
                try {
                    val partial = File(directory, "report.json.part")
                    check(partial.createNewFile())
                    partial.writeText(report.toString(2))
                    check(partial.renameTo(File(directory, "report.json")))
                } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }

        fun recordSourceBefore(sha: String, size: Int) {
            report.put("sourceSha256Before", sha).put("sourceBytesBefore", size)
        }
        fun recordSourceAfter(bytes: ByteArray) {
            report.put("sourceSha256After", MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
                .put("sourceBytesAfter", bytes.size)
            report.put("sourceUnchanged", report.getString("sourceSha256Before") == report.getString("sourceSha256After") &&
                report.getInt("sourceBytesBefore") == bytes.size)
        }
        fun recordAuthoredCells(expected: String) { report.put("authoredA1B2", expected) }
        fun recordCopy() { report.put("exactTsvCopied", true).put("clipboardRestored", true) }

        private fun windowRect(view: View): Rect {
            val offset = IntArray(2).also(view::getLocationInWindow)
            return Rect(offset[0], offset[1], offset[0] + view.width, offset[1] + view.height)
        }

        private fun selectionLayout(host: NativeWorksheetHost, expected: SheetCellRange): SelectionLayout? {
            val view = host.worksheet
            if (boundSelection.get(view) != expected) return null
            val column = view.parent as ViewGroup
            // The mounted host puts the measured selection row immediately before its weighted worksheet.
            val toolbar = requireNotNull(column.getChildAt(column.indexOfChild(view) - 1))
            if (listOf(host, column, toolbar, view).any { !it.isLaidOut || it.isLayoutRequested } ||
                !toolbar.isShown || toolbar.height <= 0 || view.height <= 0 ||
                toolbar.height != toolbar.measuredHeight || view.height != view.measuredHeight ||
                toolbar.bottom != view.top) return null
            return SelectionLayout(windowRect(toolbar), windowRect(view), view.headerSize, view.bodySize)
        }

        fun awaitSelectionLayout(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost,
            selection: SheetCellRange, deadline: Long): SelectionLayout {
            val view = host.worksheet
            val result = CompletableFuture<SelectionLayout>()
            lateinit var observer: ViewTreeObserver
            lateinit var listener: ViewTreeObserver.OnPreDrawListener
            scenario.onActivity { activity ->
                observer = view.viewTreeObserver
                var previous: SelectionLayout? = null
                listener = ViewTreeObserver.OnPreDrawListener {
                    if (!result.isDone) {
                        try {
                            activity.verifyTestDisplay()
                            assertSame(activity.window.decorView, view.rootView)
                            assertTrue(view.isAttachedToWindow && view.isShown && view.hasWindowFocus())
                            val current = selectionLayout(host, selection)
                            if (current != null && current == previous) result.complete(current)
                            previous = current
                            if (!result.isDone) view.postInvalidateOnAnimation()
                        } catch (failure: Throwable) { result.completeExceptionally(failure) }
                    }
                    true
                }
                observer.addOnPreDrawListener(listener)
                view.postInvalidateOnAnimation()
            }
            try {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1)
                return result.get(minOf(3_000L, remaining), TimeUnit.MILLISECONDS)
            } catch (failure: java.util.concurrent.TimeoutException) {
                throw AssertionError("A1 selection toolbar and worksheet did not settle across two pre-draws", failure)
            } finally {
                scenario.onActivity { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
            }
        }

        fun exposedRange(view: NativeWorksheetView, area: WorksheetRect, phase: String): Rect {
            val header = view.headerSize
            val body = view.bodySize
            val crop = Rect(floor(area.left).toInt(), floor(area.top).toInt(),
                ceil(area.right).toInt(), ceil(area.bottom).toInt())
            val exposed = Rect()
            val visible = view.getLocalVisibleRect(exposed)
            assertTrue("$phase requires all of A1:B2 at the ordinary 1× pose. " +
                "Cell bounds=$area, header=$header, body=$body, visible worksheet=$exposed",
                area.left >= header.x && area.top >= header.y && area.right <= header.x + body.width &&
                    area.bottom <= header.y + body.height && visible && exposed.contains(crop))
            return crop
        }

        fun verifyDragEndpoints(host: NativeWorksheetHost, selection: SheetCellRange, settled: SelectionLayout,
            handle: WorksheetPoint, target: WorksheetPoint) {
            val view = host.worksheet
            assertEquals("A1 toolbar layout changed before the handle drag", settled, selectionLayout(host, selection))
            val exposed = Rect()
            val header = settled.header
            val body = settled.body
            val pane = WorksheetRect(header.x, header.y, header.x + body.width, header.y + body.height)
            assertTrue("A1 END handle $handle and B2 target $target must be exposed at 1× in $pane",
                view.getLocalVisibleRect(exposed) &&
                    worksheetSelectionCornerVisible(handle, pane, WorksheetSelectionHandle.END) &&
                    exposed.contains(floor(handle.x).toInt(), floor(handle.y).toInt()) &&
                    exposed.contains(floor(target.x).toInt(), floor(target.y).toInt()) &&
                    target.x > pane.left && target.x < pane.right && target.y > pane.top && target.y < pane.bottom)
            report.put("a1DragLayout", JSONObject().put("toolbarWindow", settled.toolbar.flattenToString())
                .put("worksheetWindow", settled.worksheet.flattenToString())
                .put("handle", handle.toString()).put("target", target.toString()))
        }

        fun capture(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost, reader: ReaderModel,
            geometry: SheetGeometry, pose: SheetPosition, revision: Long, settings: ThemeSettings,
            selected: SheetCellRange?, phase: String, deadline: Long, owner: (ReaderTestActivity) -> Unit): Capture {
            val view = host.worksheet
            val evidence = JSONObject().put("phase", phase).put("mode", settings.mode.name).put("pose", pose.toString())
                .put("paper", settings.paper).put("tint", settings.tint)
                .put("selection", selected?.let(::worksheetSelectionLabel) ?: JSONObject.NULL)
            phases.put(evidence)
            lateinit var observed: Stamp
            val remaining = deadline - SystemClock.elapsedRealtime()
            check(remaining > 0) { "$phase window deadline" }
            val image = copyOwnedCommittedReaderWindow(scenario, view, phase, { it.window },
                deadline = SystemClock.uptimeMillis() + minOf(9_000L, remaining)) { activity ->
                assertNull(reader.error)
                assertNull(reader.sheetsError)
                if (view.rootView !== activity.window.decorView || !view.isAttachedToWindow || !view.isShown ||
                    !view.hasWindowFocus() || !view.isHardwareAccelerated || host.isLayoutRequested ||
                    view.isLayoutRequested || reader.sheetsLoading ||
                    reader.effectiveSettings != settings || publishedAppearance.get(reader) != settings ||
                    boundSelection.get(view) != selected) return@copyOwnedCommittedReaderWindow null
                val toolbar = selected?.let {
                    selectionLayout(host, it) ?: return@copyOwnedCommittedReaderWindow null
                }
                owner(activity)
                assertEquals(appAppearance, reader.appAppearance)
                assertSame(geometry, reader.sheetGeometry)
                assertEquals(revision, reader.sheetSelectionRevision)
                assertEquals(pose, reader.sheetPosition)
                assertEquals(pose, view.currentPosition)
                val frame = reader.sheetFrame ?: return@copyOwnedCommittedReaderWindow null
                if (boundFrame.get(view) !== frame) return@copyOwnedCommittedReaderWindow null
                val density = view.resources.displayMetrics.density.toDouble()
                val scale = worksheetScale(pose.zoom, density)
                val range = SheetCellRange(geometry.sheet.index, 0, 0, 1, 1)
                fun bounds(cells: SheetCellRange) = worksheetSelectionBounds(geometry, pose, view.headerSize, cells, density)
                val window = exposedRange(view, bounds(range), phase)
                val raster = SheetViewport(geometry.sheet.index, 0.0, 0.0, scale,
                    ceil(geometry.columnEdge(2) * scale).toInt(), ceil(geometry.rowEdge(2) * scale).toInt()).checked()
                val tiles = frame.regions
                if (tiles.any { it.bitmap.isRecycled || it.bitmap.width != it.viewport.width || it.bitmap.height != it.viewport.height } ||
                    !worksheetRegionsCover(raster, tiles.size) { tiles[it].viewport }) return@copyOwnedCommittedReaderWindow null
                val cells = (0..1).flatMap { row -> (0..1).map { column ->
                    val cell = bounds(SheetCellRange(geometry.sheet.index, row, column))
                    // Remove grid lines on all sides. The glyph baseline is 19 sheet units down.
                    val roi = Rect(ceil(cell.left + 2 * scale).toInt(), ceil(cell.top + 3 * scale).toInt(),
                        floor(cell.right - 3 * scale).toInt(), floor(cell.bottom - 3 * scale).toInt())
                    // The integer cell origin identifies the same samples after window translation.
                    // Keep fractional edges so a changed raster phase or cell size cannot pass as a translation.
                    val x = floor(cell.left).toInt()
                    val y = floor(cell.top).toInt()
                    val localRoi = Rect(roi).apply { offset(-x, -y) }
                    val localEdges = WorksheetRect(cell.left - x, cell.top - y, cell.right - x, cell.bottom - y)
                    roi.offset(-window.left, -window.top)
                    CellProbe(roi, CellMapping(localRoi, localEdges))
                } }
                val offset = IntArray(2).also(view::getLocationInWindow)
                window.offset(offset[0], offset[1])
                Stamp(window, cells, scale, frame, tiles.map { it.bitmap.generationId }, revision, settings, selected, toolbar)
                    .also { observed = it }
            }
            try {
                val png = File(directory, "$phase.png")
                check(png.createNewFile())
                png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val hash = png.inputStream().use { MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toHexString() }
                evidence.put("png", png.name).put("sha256", hash).put("bytes", png.length())
                    .put("window", observed.window.flattenToString()).put("rasterScale", observed.scale)
                    .put("cellRois", JSONArray(observed.cells.map { it.bitmapRoi.flattenToString() }))
                    .put("cellLocalMapping", JSONArray(observed.cells.map {
                        JSONObject().put("roi", it.mapping.localRoi.flattenToString())
                            .put("edges", it.mapping.localEdges.toString())
                    }))
                observed.selectionLayout?.let { evidence.put("selectionToolbarWindow", it.toolbar.flattenToString()) }
                val pixels = observed.cells.map { probe ->
                    val cell = probe.bitmapRoi
                    check(!cell.isEmpty && Rect(0, 0, image.width, image.height).contains(cell))
                    IntArray(cell.width() * cell.height()).also {
                        image.getPixels(it, 0, cell.width(), cell.left, cell.top, cell.width(), cell.height())
                    }
                }
                return Capture(observed.window, observed.cells, observed.scale, pose, observed.revision, pixels, evidence)
            } finally { image.recycle() }
        }

        private fun assertSameCellMapping(before: Capture, after: Capture) {
            assertEquals("A1:B2 must keep the ordinary camera pose", before.pose, after.pose)
            assertEquals("A1:B2 must keep the same source revision", before.revision, after.revision)
            assertEquals(before.scale, after.scale, 0.0)
            for (i in CELL_NAMES.indices) assertEquals(
                "${CELL_NAMES[i]} cell-local sample bounds or fractional raster mapping changed",
                before.cells[i].mapping, after.cells[i].mapping)
        }

        private fun score(capture: Capture, settings: ThemeSettings): List<Ink> {
            // Independent expected semantic palette for Paper/tint off. Score cell interiors only.
            val paper = if (settings.mode == ReadingMode.ADAPTIVE_LIGHT) Color.WHITE else Color.BLACK
            val ink = if (settings.mode == ReadingMode.ADAPTIVE_LIGHT) 0xff202020.toInt() else 0xffeeeeee.toInt()
            val metrics = JSONArray().also { capture.phase.put("cellPixels", it) }
            val minimumInk = maxOf(8, ceil(3 * capture.scale * capture.scale).toInt())
            return capture.pixels.mapIndexed { i, pixels ->
                val coverages = IntArray(pixels.size) { index ->
                    val pixel = pixels[index]
                    if (Color.alpha(pixel) == 255) DocumentColors.inkCoverage(pixel, paper, ink) else -1
                }
                val paperMask = BooleanArray(pixels.size) { coverages[it] in 0..2 }
                val inkMask = BooleanArray(pixels.size) { coverages[it] >= 160 }
                val paperCount = paperMask.count { it }
                val inkCount = inkMask.count { it }
                metrics.put(JSONObject().put("cell", CELL_NAMES[i]).put("paper", paperCount)
                    .put("highCoverageInk", inkCount).put("minimumInk", minimumInk).put("samples", pixels.size))
                assertTrue("${CELL_NAMES[i]} lacks expected flat cell paper", paperCount >= pixels.size * .55)
                assertTrue("${CELL_NAMES[i]} lacks visible authored ink", inkCount >= minimumInk)
                Ink(inkMask, inkCount)
            }
        }

        fun assertSamePopulatedInk(light: Capture, dark: Capture) {
            assertEquals("Unselected A1:B2 must stay in the same window rectangle", light.window, dark.window)
            assertEquals(light.cells.map(CellProbe::bitmapRoi), dark.cells.map(CellProbe::bitmapRoi))
            assertSameCellMapping(light, dark)
            val first = score(light, this.light)
            val second = score(dark, this.dark)
            val overlap = JSONArray().also { dark.phase.put("lightDarkInkOverlap", it) }
            for (i in CELL_NAMES.indices) {
                val same = first[i].ink.indices.count { first[i].ink[it] && second[i].ink[it] }
                overlap.put(same)
                assertTrue("${CELL_NAMES[i]} glyphs moved or were replaced in Adaptive Dark",
                    same >= .65 * maxOf(first[i].inkCount, second[i].inkCount))
            }
        }

        fun assertSelectedInk(dark: Capture, selected: Capture) {
            selected.phase.put("windowTranslationFromDark", JSONObject()
                .put("dx", selected.window.left - dark.window.left).put("dy", selected.window.top - dark.window.top))
            assertSameCellMapping(dark, selected)
            val link = DocumentColors.palette(this.dark).link
            val fill = ColorUtils.compositeColors((link and 0x00ffffff) or 0x29000000, Color.BLACK)
            val counts = JSONArray().also { selected.phase.put("selectedCellPixels", it) }
            for (i in CELL_NAMES.indices) {
                val before = dark.pixels[i]
                val after = selected.pixels[i]
                var paper = 0; var highlighted = 0; var ink = 0; var legible = 0
                for (index in before.indices) {
                    val amount = DocumentColors.inkCoverage(before[index], Color.BLACK, 0xffeeeeee.toInt())
                    val pixel = after[index]
                    if (amount in 0..2) {
                        paper++
                        if (Color.alpha(pixel) == 255 && abs(Color.red(pixel) - Color.red(fill)) <= 12 &&
                            abs(Color.green(pixel) - Color.green(fill)) <= 12 &&
                            abs(Color.blue(pixel) - Color.blue(fill)) <= 12) highlighted++
                    }
                    if (amount >= 160) {
                        ink++
                        if (Color.alpha(pixel) == 255 && Color.red(pixel) > Color.red(fill) &&
                            DocumentColors.contrast(pixel, fill) >= 4.5) legible++
                    }
                }
                counts.put(JSONObject().put("cell", CELL_NAMES[i]).put("highlightedPaper", highlighted)
                    .put("beforePaper", paper).put("legibleInk", legible).put("beforeInk", ink))
                assertTrue("${CELL_NAMES[i]} has no selection fill over its dark paper", paper > 0 && highlighted >= paper * .5)
                assertTrue("${CELL_NAMES[i]} lost its glyphs under the selection", ink > 0 && legible >= ink * .6)
            }
        }

        private companion object { val CELL_NAMES = listOf("A1", "B1", "A2", "B2") }
    }

    private enum class SeamCopyTurn { RETRY, BEFORE_DRAW, AFTER_DRAW, RELOCATED }

    @Test(timeout = 65_000)
    fun heldFrozenSeamPressAcrossStationaryRetryCopiesTheSameAuthoredCell() =
        copyAtArmedSeam(SeamCopyTurn.RETRY)

    @Test(timeout = 65_000)
    fun coveredPanBeforeDrawStillSelectsAndCopiesTheActuallyDrawnColumn() =
        copyAtArmedSeam(SeamCopyTurn.BEFORE_DRAW)

    @Test(timeout = 65_000)
    fun coveredPanAfterDrawSelectsAndCopiesTheNewDrawnColumnAtTheSamePoint() =
        copyAtArmedSeam(SeamCopyTurn.AFTER_DRAW)

    @Test(timeout = 65_000)
    fun heldPressDoesNotSelectAfterSameSizeRelocationAndFreshPressCopiesThePaintedCell() =
        copyAtArmedSeam(SeamCopyTurn.RELOCATED)

    private fun copyAtArmedSeam(turn: SeamCopyTurn) {
        val sheet = SheetInfo(0, "Frozen Copy seam", 1000, 1000, 1000, 1000,
            120000.0, 28000.0, showHeadings = false, freezeRows = 5)
        val geometry = SheetGeometry(sheet)
        val reads = CopyOnWriteArrayList<SheetCellRange>()
        val allowCopy = AtomicBoolean()
        val blockRetry = AtomicBoolean()
        val retryEntered = CountDownLatch(1)
        val retryRelease = CountDownLatch(1)
        val contentToken = UUID.randomUUID().toString()
        fun tsv(range: SheetCellRange): String = "$contentToken ${worksheetSelectionLabel(range)}\n"
        val session = object : DocumentSession by NativeWorksheetRouteTest.Workbook() {
            override fun workbook(signal: CancellationSignal) = WorkbookInfo(listOf(sheet), 0)
            override fun sheetGeometry(index: Int, signal: CancellationSignal) = geometry.also { assertEquals(0, index) }
            override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
                signal.throwIfCanceled()
                reads += range
                check(allowCopy.get()) { "Copy entered the session without a painted selection" }
                return tsv(range)
            }
            override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
                if (blockRetry.getAndSet(false)) {
                    retryEntered.countDown()
                    while (!retryRelease.await(10, TimeUnit.MILLISECONDS)) signal.throwIfCanceled()
                }
                val row = IntArray(viewport.width)
                val pixels = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                try {
                    for (y in 0 until viewport.height) {
                        signal.throwIfCanceled()
                        val gridY = ((viewport.y * viewport.scale + y + .5) / WORKSHEET_TILE_EDGE).toInt()
                        row.fill(when (gridY) { 0 -> Color.CYAN; 1 -> Color.MAGENTA; else -> Color.GREEN })
                        if (gridY == 1 && turn != SeamCopyTurn.RETRY) {
                            for (x in row.indices) {
                                val worldX = viewport.x + (x + .5) / viewport.scale
                                if (geometry.columnAt(worldX) > 0) row[x] = Color.BLUE
                            }
                        }
                        pixels.setPixels(row, 0, viewport.width, 0, y, viewport.width, 1)
                    }
                    return pixels
                } catch (failure: Throwable) {
                    pixels.recycle()
                    throw failure
                }
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 40_000
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            fixture.launch(width = 0)
            NativeWorksheetRouteTest().open(fixture, session)
            fixture.await { it.sheetGeometry === geometry && it.readerVisible && it.sheetMode }
            val reader = fixture.reader
            val source = requireNotNull(reader.source)
            val epoch = reader.documentId
            val revision = reader.sheetSelectionRevision
            val hash = requireNotNull(reader.documentHash)
            fun sameSource() = reader.source == source && reader.documentId == epoch &&
                reader.documentHash == hash && reader.sheetSelectionRevision == revision && reader.sheetGeometry === geometry
            val file = File(requireNotNull(source.path))
            val sourceBytes = file.readBytes()
            checkBundledGridWindowAdmission()
            launchReaderTestActivity().use { scenario ->
                val width = 480
                val runway = 100
                val probe = WorksheetPoint(60.5f, 152.5f)
                lateinit var root: FrameLayout
                lateinit var host: NativeWorksheetHost
                lateinit var camera: SheetPosition
                lateinit var expected: SheetCellRange
                lateinit var rootProbe: WorksheetPoint
                val beforeDraw = ViewTreeObserver.OnPreDrawListener { false }
                var preDrawObserver: ViewTreeObserver? = null
                var failure: Throwable? = null
                var mounted = false
                fun owner(activity: ReaderTestActivity) {
                    activity.verifyTestDisplay()
                    assertTrue(sameSource())
                    assertSame(activity.window.decorView, root.rootView)
                    assertSame(root.rootView, host.worksheet.rootView)
                    assertTrue(host.worksheet.isAttachedToWindow && host.worksheet.isShown && host.worksheet.hasWindowFocus())
                }
                fun pixel(point: WorksheetPoint = probe): Int {
                    val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    return try {
                        host.worksheet.draw(Canvas(sample).apply {
                            translate(-point.x.toInt().toFloat(), -point.y.toInt().toFloat())
                        })
                        sample.getPixel(0, 0)
                    } finally { sample.recycle() }
                }
                fun rootPoint(): WorksheetPoint {
                    val origin = IntArray(2).also(host.worksheet::getLocationInWindow)
                    val offset = IntArray(2).also(root::getLocationInWindow)
                    return WorksheetPoint(probe.x + origin[0] - offset[0], probe.y + origin[1] - offset[1])
                }
                fun longPress(point: WorksheetPoint = probe, afterDown: () -> Unit = {}, whileHeld: () -> Unit) {
                    var down = 0L
                    var dispatched = false
                    fun event(action: Int, activity: ReaderTestActivity) {
                        owner(activity)
                        if (action == MotionEvent.ACTION_DOWN) {
                            val offset = point - probe
                            assertEquals(offset, rootProbe - rootPoint())
                            assertEquals(camera, host.worksheet.currentPosition)
                        }
                        val touch = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, rootProbe.x, rootProbe.y, 0)
                        try {
                            val handled = root.dispatchTouchEvent(touch)
                            if (action == MotionEvent.ACTION_DOWN) assertTrue("The mounted grid owns the pointer", handled)
                        } finally { touch.recycle() }
                    }
                    try {
                        scenario.onActivity {
                            down = SystemClock.uptimeMillis()
                            event(MotionEvent.ACTION_DOWN, it)
                            dispatched = true
                            afterDown()
                        }
                        whileHeld()
                        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                    }
                    finally { if (dispatched) scenario.onActivity { event(MotionEvent.ACTION_UP, it) } }
                }
                try {
                    scenario.onActivity { activity ->
                        host = NativeWorksheetHost(activity).apply {
                            acceptsUpperRunway = { true }
                            setContentRunway(0, 0, 0, 0, controlsTop = runway)
                        }
                        root = FrameLayout(activity).apply { addView(host, FrameLayout.LayoutParams(width, 650)) }
                        activity.setContentView(root)
                        mounted = true
                        val density = host.resources.displayMetrics.density.toDouble()
                        camera = SheetPosition(0, 0.0, 884.001, (1.00001 / density).toFloat())
                        reader.updateSheetPosition(camera)
                        host.bind(reader, true)
                    }
                    awaitNativeCopy(deadline, "measure the mounted frozen worksheet") {
                        onMain(scenario) { host.worksheet.height > 0 && !host.isLayoutRequested }
                    }
                    scenario.onActivity {
                        val targetHeight = host.height + 520 - host.worksheet.height
                        host.layoutParams = host.layoutParams.apply { height = targetHeight }
                    }
                    awaitNativeCopy(deadline, "publish ordinary rows and their optional seam") {
                        onMain(scenario) {
                            host.bind(reader, true)
                            val view = host.worksheet
                            view.height == 520 && !view.isLayoutRequested && view.currentPosition == camera &&
                                view.fullUpperProjectionCovered() && reader.worksheetUpperRegions().size == 1
                        }
                    }
                    scenario.onActivity { activity ->
                        owner(activity)
                        val view = host.worksheet
                        val density = view.resources.displayMetrics.density.toDouble()
                        val scale = worksheetScale(camera.zoom, density)
                        assertEquals(WorksheetPoint(0f, runway.toFloat()), view.headerSize)
                        assertEquals(WorksheetSize(width.toFloat(), 420f), view.bodySize)
                        val projection = worksheetPaintProjection(camera, view.headerSize, view.bodySize,
                            runway.toDouble(), 1f, scale)
                        rootProbe = rootPoint()
                        val projectedRow = geometry.rowAt(projection.pose.y + (probe.y - projection.origin.y) / scale)
                        val ordinaryRow = geometry.rowAt((probe.y - runway) / scale)
                        assertNotEquals("The probe must distinguish a lifted scroll cell from the old frozen row", ordinaryRow, projectedRow)
                        expected = geometry.cellRange(projectedRow, geometry.columnAt(probe.x / scale))
                        assertEquals("A34", worksheetSelectionLabel(expected))
                        assertEquals("The ordinary frozen band covers the probe before exposure", Color.CYAN, pixel())
                        host.applyUpperChromeFrame(root, .01f, true, 0, 0)
                        host.applyUpperChromeFrame(root, 1f, false, 0, 0)
                        assertEquals("The lifted scroll cell is painted at the exact same probe", Color.MAGENTA, pixel())
                        val time = SystemClock.uptimeMillis()
                        assertTrue(view.requestFocus())
                        assertSame(view, root.findFocus())
                        assertNull(actionOrNull(host, "Copy selected cells"))
                        fun copyKey(action: Int) = KeyEvent(time, time, action, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON)
                        assertFalse(root.dispatchKeyEvent(copyKey(KeyEvent.ACTION_DOWN)))
                        root.dispatchKeyEvent(copyKey(KeyEvent.ACTION_UP))
                    }
                    if (turn == SeamCopyTurn.RETRY) {
                        longPress {
                            scenario.onActivity {
                                val ordinary = reader.sheetFrame
                                blockRetry.set(true)
                                reader.retrySheet()
                                host.bind(reader, true)
                                assertSame(ordinary, reader.sheetFrame)
                                assertTrue(reader.worksheetUpperRegions(allowOutgoing = false).isEmpty())
                                assertEquals("A held DOWN still sees the exact authored seam during Retry", Color.MAGENTA, pixel())
                            }
                            assertTrue("Retry must start without moving the camera", retryEntered.await(5, TimeUnit.SECONDS))
                        }
                        retryRelease.countDown()
                    } else if (turn == SeamCopyTurn.RELOCATED) {
                        val shift = geometry.columnEdge(1).toInt()
                        val relocatedPoint = WorksheetPoint(probe.x + shift, probe.y)
                        longPress(afterDown = {
                            val view = host.worksheet
                            val size = view.width to view.height
                            val viewport = view.bodySize
                            val ordinary = reader.sheetFrame
                            val position = rootPoint()
                            preDrawObserver = root.viewTreeObserver.also { it.addOnPreDrawListener(beforeDraw) }
                            // Move the parent under the held finger without changing
                            // the viewport or delivering another MOVE or DOWN.
                            host.translationX = -shift.toFloat()
                            assertEquals(WorksheetPoint(position.x - shift, position.y), rootPoint())
                            assertEquals(size, view.width to view.height)
                            assertEquals(viewport, view.bodySize)
                            assertEquals(camera, view.currentPosition)
                            assertSame(ordinary, reader.sheetFrame)
                            assertEquals("The old local point still paints A34", Color.MAGENTA, pixel())
                            assertEquals("After the replacement draw the held window point paints B34",
                                Color.BLUE, pixel(relocatedPoint))
                        }) {}
                        scenario.onActivity { activity ->
                            owner(activity)
                            assertFalse("The original stationary sequence must leave selection empty",
                                state(host).split(", ").any { it.startsWith("selected ") })
                            assertNull(actionOrNull(host, "Copy selected cells"))
                            assertTrue(reads.isEmpty())
                            expected = geometry.cellRange(expected.firstRow, 1)
                            assertEquals("B34", worksheetSelectionLabel(expected))
                        }
                        // A new sequence at the same window point, outside double-tap recognition.
                        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 1L)
                        longPress(point = relocatedPoint) {}
                    } else {
                        scenario.onActivity { activity ->
                            owner(activity)
                            // Freeze automatic traversal after the explicit old draw above.
                            // Bind and accessibility can complete before the next Canvas frame.
                            preDrawObserver = root.viewTreeObserver.also { it.addOnPreDrawListener(beforeDraw) }
                            assertTrue(state(host).split(", ").contains("column A"))
                            camera = camera.copy(x = geometry.columnEdge(1))
                            reader.updateSheetPosition(camera)
                            host.bind(reader, true)
                        }
                        awaitNativeCopy(deadline, "prepare complete upper coverage for the panned column before drawing") {
                            onMain(scenario) {
                                host.bind(reader, true)
                                host.worksheet.currentPosition == camera &&
                                    reader.worksheetUpperRegions(allowOutgoing = false).size == 2 &&
                                    host.worksheet.fullUpperProjectionCovered()
                            }
                        }
                        scenario.onActivity { activity ->
                            owner(activity)
                            assertTrue("Accessibility must still identify the last drawn column",
                                state(host).split(", ").contains("column A"))
                            assertEquals(rootProbe, rootPoint())
                            if (turn == SeamCopyTurn.AFTER_DRAW) {
                                assertEquals("Actual replacement Canvas frame paints a distinct cell color",
                                    Color.BLUE, pixel())
                                assertTrue(state(host).split(", ").contains("column B"))
                                expected = geometry.cellRange(expected.firstRow, 1)
                            }
                        }
                        longPress {}
                    }
                    val label = worksheetSelectionLabel(expected)
                    scenario.onActivity { activity ->
                        owner(activity)
                        // Join selection while the traversal fence is still in place.
                        assertTrue("selected $label" in state(host).split(", "))
                        assertTrue(reads.isEmpty())
                        preDrawObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(beforeDraw)
                        preDrawObserver = null
                        host.worksheet.invalidate()
                    }
                    awaitNativeCopy(deadline, "lay out the action row for the same logical range") {
                        onMain(scenario) {
                            assertTrue("selected $label" in state(host).split(", "))
                            actionOrNull(host, "Copy selected cells") != null
                        }
                    }
                    allowCopy.set(true)
                    copyBundledGridRange(scenario, host, deadline, tsv(expected), ::owner,
                        expectedSelection = label, sameSource = ::sameSource)
                    assertEquals("The exact authored range must reach the real worksheet session once", listOf(expected), reads.toList())
                } catch (error: Throwable) {
                    failure = error
                    throw error
                } finally {
                    retryRelease.countDown()
                    try {
                        scenario.onActivity {
                            preDrawObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(beforeDraw)
                            if (mounted) host.dispose()
                        }
                        assertArrayEquals(sourceBytes, file.readBytes())
                        assertFalse(fixture.store.copySettings().enabled)
                    } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
        }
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

    private fun checkBundledGridWindowAdmission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
            "Existing target app task: worksheet fixture launch refused"
        }
        var idle = false
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
        }
        check(idle) { "Existing target or test Activity: worksheet fixture launch refused" }
    }

    @SdkSuppress(minSdkVersion = 29)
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

    @Test(timeout = 60_000) fun nativeWorkbookRangeGestureCopiesExactTsv() {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "worksheet-copy-open-deadline").apply { isDaemon = true }
        }
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val file = File(fixture.context.root, "sample.xlsx")
                instrumentation.context.assets.open("office/sample.xlsx").use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                val originalBytes = file.readBytes()
                val hash = MessageDigest.getInstance("SHA-256").digest(originalBytes).toHexString()
                assertEquals("e4d1703b14ecd48d62adb68981bd2c447424be34f8efc18b3a4fba9ecf0bf0fc", hash)
                fixture.launch(width = 0)
                val uri = Uri.fromFile(file)
                var documentId = 0L
                fixture.act { reader ->
                    reader.openPreparedDocument(uri) { _, signal ->
                        var pending: DocumentSession? = null
                        val timeout = timer.schedule({ signal.cancel() },
                            (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                        try {
                            withContext(Dispatchers.IO) {
                                pending = DocumentEngine.open(fixture.context,
                                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), file.name,
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal)
                            }
                            signal.throwIfCanceled()
                            val session = checkNotNull(pending)
                            check(session.info.supportsSheets && session.info.pageCount == 0 &&
                                session.nativeSheetRaster != null && session.info.fidelity == "VISUAL_BEST_EFFORT")
                            PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
                                .also { pending = null }
                        } finally {
                            timeout.cancel(false)
                            pending?.let { orphan ->
                                withContext(NonCancellable + Dispatchers.IO) { orphan.close() }
                            }
                        }
                    }
                    documentId = reader.documentId
                }
                awaitNativeCopy(deadline, "admit the Costs workbook") {
                    var ready = false
                    fixture.act { reader ->
                        assertNull(reader.error)
                        ready = !reader.loading && reader.sheetMode && reader.sheetGeometry != null
                    }
                    ready
                }
                fixture.act { reader ->
                    reader.setAppearance(ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false))
                }
                launchReaderTestActivity().use { scenario ->
                    var host: NativeWorksheetHost? = null
                    try {
                        scenario.onActivity { activity ->
                            val mounted = NativeWorksheetHost(activity)
                            host = mounted
                            activity.setContentView(mounted, ViewGroup.LayoutParams(-1, -1))
                            mounted.bind(fixture.reader, true)
                        }
                        exerciseNativeWorkbookRange(scenario, checkNotNull(host), fixture.reader, documentId, hash, deadline)
                    } finally {
                        scenario.onActivity { host?.dispose() }
                    }
                }
                assertArrayEquals("The private workbook input must retain its exact asset bytes", originalBytes, file.readBytes())
            }
        } finally {
            timer.shutdownNow()
        }
    }

    private fun exerciseNativeWorkbookRange(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost,
        reader: ReaderModel, documentId: Long, hash: String, deadline: Long) {
        val view = host.worksheet
        awaitNativeCopy(deadline, "publish the native Normal worksheet raster") {
            onMain(scenario) {
                host.bind(reader, true)
                assertNull(reader.sheetsError)
                reader.sheetFrame?.bitmap?.isRecycled == false && view.isEnabled &&
                    view.isShown && view.hasWindowFocus() && view.width > 0 && view.height > 0
            }
        }
        fun bounds(geometry: SheetGeometry, row: Int, column: Int): WorksheetRect =
            worksheetSelectionBounds(geometry, view.currentPosition, view.headerSize,
                SheetCellRange(geometry.sheet.index, row, column), view.resources.displayMetrics.density.toDouble())
        fun assertVisible(point: WorksheetPoint) {
            val origin = view.headerSize
            val size = view.bodySize
            assertTrue("Selection gesture must stay in the visible worksheet body",
                point.x > origin.x && point.x < origin.x + size.width &&
                    point.y > origin.y && point.y < origin.y + size.height)
        }
        fun drag(start: WorksheetPoint, end: WorksheetPoint, duration: Long) {
            check(deadline - SystemClock.elapsedRealtime() > duration) { "Worksheet gesture exceeded its case budget" }
            val density = view.resources.displayMetrics.density
            pointer(scenario, view, start.x / density, start.y / density, end.x / density, end.y / density, duration)
        }
        lateinit var geometry: SheetGeometry
        fun assertWorksheetOwner() {
            assertEquals(documentId, reader.documentId)
            assertEquals(hash, reader.documentHash)
            assertTrue("The admitted source must stay in the Normal worksheet", !reader.loading && reader.sheetMode)
            assertEquals(ReadingMode.ORIGINAL, reader.effectiveSettings.mode)
            assertEquals(0, requireNotNull(reader.info).pageCount)
            assertSame(geometry, reader.sheetGeometry)
            assertEquals(geometry.sheet.index, reader.sheetPosition.sheet)
        }
        lateinit var firstCell: WorksheetPoint
        scenario.onActivity {
            geometry = requireNotNull(reader.sheetGeometry)
            assertEquals("Costs", geometry.sheet.name)
            assertEquals(3, geometry.sheet.usedRows)
            assertEquals(2, geometry.sheet.usedColumns)
            assertTrue(geometry.merges.isEmpty())
            assertWorksheetOwner()
            firstCell = bounds(geometry, 0, 0).center
            assertVisible(firstCell)
            assertFalse(state(host).contains("selected "))
        }
        drag(firstCell, firstCell, ViewConfiguration.getLongPressTimeout().toLong() + 150)
        awaitNativeCopy(deadline, "select A1 by long press") {
            onMain(scenario) { state(host).endsWith(", selected A1") }
        }
        lateinit var handle: WorksheetPoint
        lateinit var target: WorksheetPoint
        scenario.onActivity {
            assertWorksheetOwner()
            handle = bounds(geometry, 0, 0).bottomRight
            target = bounds(geometry, 2, 1).center
            assertVisible(handle)
            assertVisible(target)
        }
        drag(handle, target, 180)
        awaitNativeCopy(deadline, "expand to A1:B3 by dragging the end handle") {
            onMain(scenario) {
                assertWorksheetOwner()
                "selected A1:B3" in state(host).split(", ") && actionOrNull(host, "Copy selected cells") != null
            }
        }

        val expected = "Item\tAmount\nReader\t42\nRenderer\t7\n"
        val marker = "worksheet-copy-${UUID.randomUUID()}"
        lateinit var clipboard: ClipboardManager
        var previous: ClipData? = null
        var wroteMarker = false
        var sentinelTime: Long? = null
        var copyRequested = false
        var ownedResult: Pair<Long, String>? = null
        var primaryFailure: Throwable? = null
        // A generic AllDoc label alone cannot establish clipboard ownership.
        fun sampleResult(clip: ClipData?): String? {
            if (!copyRequested || clip == null || clip.itemCount != 1) return null
            val item = clip.getItemAt(0)
            val description = clip.description
            if (description.label?.toString() != "AllDoc" || description.timestamp < requireNotNull(sentinelTime) ||
                item.uri != null || item.intent != null) return null
            val text = item.text?.toString() ?: return null
            if (text == expected && ownedResult == null) ownedResult = description.timestamp to text
            return text
        }
        try {
            scenario.onActivity { activity ->
                check(view.isAttachedToWindow && view.isShown && view.hasWindowFocus())
                assertWorksheetOwner()
                clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                previous = clipboard.primaryClip
                check(previous?.let { clip ->
                    (0 until clip.itemCount).all { index ->
                        val item = clip.getItemAt(index)
                        item.uri == null && item.intent == null && item.text != null
                    }
                } != false) { "A restorable text clipboard is required" }
                clipboard.setPrimaryClip(ClipData.newPlainText(marker, marker))
                wroteMarker = true
                val sentinel = requireNotNull(clipboard.primaryClip)
                check(sentinel.itemCount == 1 && sentinel.description.label?.toString() == marker &&
                    sentinel.getItemAt(0).text?.toString() == marker) { "Clipboard changed before Copy" }
                sentinelTime = sentinel.description.timestamp
                copyRequested = actionOnMain(host, "Copy selected cells")()
                assertTrue("The real worksheet must admit the copy", copyRequested)
            }
            awaitNativeCopy(deadline, "publish the workbook's exact TSV to the clipboard") {
                onMain(scenario) {
                    val copied = sampleResult(clipboard.primaryClip) ?: return@onMain false
                    assertWorksheetOwner()
                    assertTrue("Worksheet Copy must match the exact authored TSV", expected == copied)
                    true
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                scenario.onActivity { activity ->
                    host.dispose() // Retire the asynchronous writer before examining the clipboard.
                    if (!wroteMarker) return@onActivity
                    check(view.isAttachedToWindow && view.isShown && view.hasWindowFocus() &&
                        view.rootView === activity.window.decorView) { "Restore within the attached fixture window" }
                    val current = clipboard.primaryClip
                    sampleResult(current)
                    val item = current?.takeIf { it.itemCount == 1 }?.getItemAt(0)
                    val label = current?.description?.label?.toString()
                    val timestamp = current?.description?.timestamp
                    val text = item?.text?.toString()
                    val ownMarker = sentinelTime != null && timestamp == sentinelTime && label == marker && text == marker
                    val ownResult = label == "AllDoc" && ownedResult?.let { it.first == timestamp && it.second == text } == true
                    check(item != null && item.uri == null && item.intent == null && (ownMarker || ownResult)) {
                        "Clipboard ownership changed; foreign contents preserved"
                    }
                    previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                }
            } catch (cleanup: Throwable) {
                val original = primaryFailure ?: throw cleanup
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
    }

    private fun awaitNativeCopy(deadline: Long, phase: String, ready: () -> Boolean) {
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready() && SystemClock.elapsedRealtime() < deadline) return
            SystemClock.sleep(25)
        }
        fail("Timed out waiting to $phase")
    }

    @Test fun copyActionsRespectCurrentSelectionSheetAndLifecycle() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook()
            val file = File(fixture.context.root, "selection-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled(); PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { reader ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(reader, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                val clipboard = instrumentation.targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val marker = "worksheet-test-${UUID.randomUUID()}"
                var previous: ClipData? = null
                try {
                    scenario.onActivity { activity ->
                        previous = clipboard.primaryClip
                        assumeTrue("Cannot restore clipboard URI or intent grants", previous?.let { clip ->
                            (0 until clip.itemCount).all { clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null }
                        } != false)
                        clipboard.setPrimaryClip(ClipData.newPlainText("Worksheet test", marker))
                        host = NativeWorksheetHost(activity)
                        activity.setContentView(host, ViewGroup.LayoutParams(-1, -1))
                        host.bind(fixture.reader, true)
                    }
                    await { onMain(scenario) { host.bind(fixture.reader, true); host.worksheet.isShown && host.worksheet.width > 0 } }
                    pointer(scenario, host.worksheet, 104f, 182f, 104f, 182f,
                        ViewConfiguration.getLongPressTimeout().toLong() + 150)
                    await { onMain(scenario) { state(host).contains("selected A6") } }
                    pointer(scenario, host.worksheet, 164f, 196f, 224f, 238f, 180)
                    await { onMain(scenario) { state(host).contains("selected A6:C8") } }
                    scenario.onActivity { assertTrue(actionOnMain(host, "Copy selected cells")()) }
                    await { session.calls.get() == 1 && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == Workbook.rangeText }
                    assertEquals(SheetCellRange(0, 5, 0, 7, 2), session.range.get())
                    scenario.onActivity { assertTrue(requireNotNull(button(host, "Clear")).performClick()) }
                    val select = action(scenario, host, "Select first visible cell")
                    scenario.onActivity { assertTrue(select()) }
                    await { onMain(scenario) { button(host, "Copy") != null } }
                    val copy = action(scenario, host, "Copy selected cells")
                    scenario.onActivity { assertTrue(copy()) }
                    await { session.calls.get() == 2 && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Cell\n" }
                    assertEquals(SheetCellRange(0, 0, 0), session.range.get())
                    scenario.onActivity {
                        assertTrue(requireNotNull(button(host, "Clear")).performClick())
                        assertFalse("Clearing revokes the captured copy action immediately", copy())
                    }
                    assertEquals(2, session.calls.get())
                    scenario.onActivity { assertTrue(actionOnMain(host, "Select first visible cell")()) }
                    val oldCopy = action(scenario, host, "Copy selected cells")
                    fixture.act { it.selectSheet(1) }
                    scenario.onActivity {
                        assertFalse("Displaced sheet input is rejected even before host rebind", oldCopy())
                        host.bind(fixture.reader, true)
                        assertFalse("A changed sheet rejects a captured copy action", oldCopy())
                    }
                    fixture.await { it.sheetGeometry?.sheet?.index == 1 }
                    scenario.onActivity { host.bind(fixture.reader, true) }
                    await { onMain(scenario) { actionOrNull(host, "Select first visible cell") != null } }
                    scenario.onActivity { assertTrue(actionOnMain(host, "Select first visible cell")()) }
                    val pendingCopy = action(scenario, host, "Copy selected cells")
                    session.hold = CountDownLatch(1)
                    scenario.onActivity {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Worksheet test", marker))
                        assertTrue(pendingCopy())
                    }
                    assertTrue(session.entered.await(5, TimeUnit.SECONDS))
                    scenario.moveToState(Lifecycle.State.CREATED)
                    session.hold?.countDown()
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    instrumentation.waitForIdleSync()
                    assertEquals("Stopped work cannot replace the clipboard", marker, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    scenario.onActivity { host.dispose() }
                } finally {
                    session.hold?.countDown()
                    scenario.onActivity {
                        val current = clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                        if (current == marker || current == "Cell\n" || current == Workbook.rangeText)
                            previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    }
                }
            }
        }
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
    private class Workbook : DocumentSession {
        companion object { const val rangeText = "First\tSecond\tThird\nMerged\t\t\nFourth\tFifth\tSixth\n" }
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xlsx", 0, true, "STRUCTURED", supportsSheets = true)
        private val sheets = (0..1).map { SheetInfo(it, "Sheet ${it + 1}", 20, 10, 20, 10, 1200.0, 560.0) }
        val calls = AtomicInteger()
        val range = AtomicReference<SheetCellRange?>()
        val entered = CountDownLatch(1)
        @Volatile var hold: CountDownLatch? = null
        override fun workbook(signal: CancellationSignal) = WorkbookInfo(sheets, 0)
        override fun sheetGeometry(index: Int, signal: CancellationSignal) = SheetGeometry(sheets[index],
            merges = if (index == 0) listOf(SheetCellRange(0, 6, 0, 6, 2)) else emptyList())
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal) =
            Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
            this.range.set(range); calls.incrementAndGet()
            hold?.let { latch -> entered.countDown(); while (!latch.await(10, TimeUnit.MILLISECONDS)) signal.throwIfCanceled() }
            signal.throwIfCanceled(); return if (range.cellCount > 1) rangeText else "Cell\n"
        }
        override fun text(signal: CancellationSignal) = "Cell"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Worksheets do not require pages")
        override fun close() = Unit
    }
}
