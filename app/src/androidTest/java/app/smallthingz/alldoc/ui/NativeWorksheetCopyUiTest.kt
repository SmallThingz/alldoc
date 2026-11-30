package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Button
import androidx.lifecycle.Lifecycle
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
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

    private fun copyBundledGrid(extension: String, mime: String, sha256: String, expectedFormat: String) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val verifyFrame = expectedFormat == "XLSX" || extension == "ots"
        val fileName = "office-guide.$extension"
        val bytes = instrumentation.targetContext.assets.open("examples/office/$fileName").use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        assertEquals(sha256, hash)
        val appearance = ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val source = File(fixture.context.filesDir, fileName).apply { writeBytes(bytes) }
            val uri = Uri.fromFile(source)
            fixture.launch(width = 0)
            fixture.act { it.setAppearance(appearance) }
            fixture.stateBarrier()
            var epoch = -1L
            fixture.act { reader ->
                reader.open(uri, mimeHint = mime)
                epoch = reader.documentId
            }
            // The saved fixture tables contain these exact four cells. Each row ends in LF.
            val expected = "AllDoc reading plan\tMinutes\nField guide\t15\n"
            var failure: Throwable? = null
            try {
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
                        }
                        val mounted = requireNotNull(host)
                        val view = mounted.worksheet
                        var rangePose: app.smallthingz.alldoc.state.SheetPosition? = null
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
                        lateinit var first: WorksheetPoint
                        scenario.onActivity { activity ->
                            if (verifyFrame) rangePose = view.currentPosition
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
                        lateinit var handle: WorksheetPoint
                        lateinit var last: WorksheetPoint
                        scenario.onActivity { activity ->
                            owner(activity)
                            handle = bounds(0, 0).bottomRight
                            last = bounds(1, 1).center
                            checkVisible(handle)
                            checkVisible(last)
                        }
                        drag(handle, last, 180)
                        awaitNativeCopy(deadline, "drag the real handle across A1:B2") {
                            onMain(scenario) {
                                "selected A1:B2" in state(mounted).split(", ") &&
                                    actionOrNull(mounted, "Copy selected cells") != null
                            }
                        }
                        copyBundledGridRange(scenario, mounted, deadline, expected, ::owner) {
                            reader.documentId == epoch && reader.source == uri && reader.documentHash == hash &&
                                (!verifyFrame || reader.documentFontGeneration == fonts &&
                                    reader.sheetGeometry === geometry && reader.effectiveSettings == appearance)
                        }
                    } catch (error: Throwable) {
                        mountedFailure = error
                        throw error
                    } finally {
                        try { scenario.onActivity { host?.dispose() } }
                        catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                    }
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    assertArrayEquals("Worksheet gestures and Copy changed the owned source", bytes, source.readBytes())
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

    private fun copyBundledGridRange(scenario: ActivityScenario<ReaderTestActivity>, host: NativeWorksheetHost,
        deadline: Long, expected: String, owner: (ReaderTestActivity) -> Unit, sameSource: () -> Boolean) {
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
                assertTrue("selected A1:B2" in state(host).split(", "))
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
                    assertTrue("selected A1:B2" in state(host).split(", "))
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
