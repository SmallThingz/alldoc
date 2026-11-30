package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Authored fixture oracles against committed app pixels, never another themed raster. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class WorksheetDarkFidelityWindowTest {
    @Test(timeout = 75_000)
    fun stagedWorkbookDarkCellsRemainLegibleAcrossZoomAndReturn() = runTarget("cells")

    @Test(timeout = 75_000)
    fun stagedWorkbookChartRetainsAuthoredColorsAcrossZoomAndReturn() = runTarget("chart")

    @Test(timeout = 75_000)
    fun stagedWorkbookPictureRemainsUninvertedAcrossZoomAndReturn() = runTarget("picture")

    private fun runTarget(target: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val token = args.getString("sheetRenderToken")
        assumeTrue("Supply the staged dark-fidelity workbook token", token != null)
        require(requireNotNull(token).matches(Regex("[a-f0-9]{32}")))
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        val isolation = ReaderFixtureIsolation.admit()
        val directory = File(instrumentation.targetContext.cacheDir.canonicalFile, "sheet-render/$token")
        val input = File(directory, "input.bin")
        val requestFile = File(directory, "request.json")
        require(directory.canonicalFile == directory && input.canonicalFile == input && requestFile.canonicalFile == requestFile)
        require(input.isFile && input.length() == 7496L && requestFile.isFile && requestFile.length() in 1..8192)
        val requestHash = requireNotNull(args.getString("sheetRenderRequestSha256"))
        require(requestHash.matches(Regex("[a-f0-9]{64}")) && hash(requestFile) == requestHash)
        val request = JSONObject(requestFile.readText())
        require(request.getInt("schema") == 1 && request.getString("profile") == "dark-fidelity-v1")
        require(request.getString("inputSha256") == INPUT_SHA && hash(input) == INPUT_SHA)
        val appHash = hash(File(instrumentation.targetContext.applicationInfo.sourceDir))
        require(request.getString("appSha256") == appHash)
        val output = File(directory, "dark-window-$target")
        check(output.mkdir()) { "Dark evidence directory already exists" }
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("status", "failed").put("token", token)
            .put("target", target).put("inputSha256", INPUT_SHA).put("requestSha256", requestHash).put("appSha256", appHash)
            .put("testApkSha256", hash(File(instrumentation.context.applicationInfo.sourceDir)))
            .put("phases", phases).put("observer", "owned hardware window commit plus PixelCopy")
            .put("scope", "Authored color/contrast and displayed zoom endpoints; no gesture latency or OCR claim. Exact label legibility and clipping require retained-image review.")
        var failure: Throwable? = null
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "dark-fidelity.xlsx")
                input.copyTo(source)
                check(hash(source) == INPUT_SHA)
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(AppAppearance(AppTheme.DARK, paper = false, tint = false))
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)) }
                fixture.stateBarrier()
                fixture.act { it.open(Uri.fromFile(source), mimeHint = MIME) }
                fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null && it.documentHash == INPUT_SHA &&
                    !it.documentFontsRefreshing && !it.documentFontsPending }
                val reader = fixture.reader
                // Existing PhysicalWorksheetGestureTest binding read: model publication can
                // precede the route collector's bind. Never label that outgoing view as ready.
                val boundFrame = NativeWorksheetView::class.java.getDeclaredField("frame").apply { isAccessible = true }
                val publishedAppearance = ReaderModel::class.java.getDeclaredField("sheetFrameAppearance").apply { isAccessible = true }
                val viewVisibleRequest = NativeWorksheetView::class.java.getDeclaredField("lastVisibleRequest").apply { isAccessible = true }
                val modelVisibleRequest = ReaderModel::class.java.getDeclaredField("sheetVisibleRequest").apply { isAccessible = true }
                val modelSafePaneHeight = ReaderModel::class.java.getDeclaredField("sheetSafePaneHeight").apply { isAccessible = true }
                val paintedBodyHeight = NativeWorksheetView::class.java.getDeclaredMethod("getPaintBodyHeight").apply { isAccessible = true }
                // Reuse ReaderWorksheetModelTest's task accessor. Idle includes optional work;
                // it is not a shutdown/drain proof, so current demand and pixels are checked too.
                val sheetTask = ReaderModel::class.java.getDeclaredField("sheetRendering").apply { isAccessible = true }.get(reader)
                val sheetTaskRunning = sheetTask.javaClass.getDeclaredMethod("getRunning").apply { isAccessible = true }
                var epoch = 0L
                lateinit var geometry: SheetGeometry
                fixture.act {
                    epoch = it.documentId
                    geometry = checkNotNull(it.sheetGeometry)
                    check(it.info?.format == "XLSX" && it.info?.fidelity == "VISUAL_BEST_EFFORT")
                    check(it.info?.warnings?.none { warning -> warning.startsWith("Original-layout view unavailable:") } == true)
                }
                isolation.use({ report.put("fixtureIsolation", it) }) { scenario ->
                    var route: NativeReaderDocumentRoute? = null
                    var binder: Job? = null
                    lateinit var worksheet: NativeWorksheetView
                    lateinit var dock: NativeDocumentChrome
                    try {
                        scenario.onActivity { activity ->
                            val mounted = NativeReaderDocumentRoute(activity, reader, {}, {}, {})
                            route = mounted
                            activity.setContentView(mounted.view)
                            mounted.bind(true)
                            worksheet = nativeTestViews(mounted.view).filterIsInstance<NativeWorksheetView>().single()
                            dock = nativeTestViews(mounted.view).filterIsInstance<NativeDocumentChrome>().single()
                            binder = activity.lifecycleScope.launch { reader.changes.collect { mounted.bind(true) } }
                        }
                        run {
                            fixture.await { !it.documentFontsRefreshing && !it.documentFontsPending && it.sheetGeometry != null &&
                                worksheet.isShown && worksheet.isLaidOut && !worksheet.isLayoutRequested &&
                                worksheet.bodySize.width > 0 && worksheet.bodySize.height > 0 }
                            var selectionRevision = 0L
                            fixture.act {
                                check(it.documentId == epoch && it.documentHash == INPUT_SHA)
                                geometry = checkNotNull(it.sheetGeometry)
                                selectionRevision = it.sheetSelectionRevision
                            }
                            val column = if (target == "cells") 1 else 13
                            val row = when (target) { "cells" -> 1; "chart" -> 3; else -> 21 }
                            val anchorX = geometry.columnEdge(column)
                            val anchorY = geometry.rowEdge(row)
                            val targetWidth = if (target == "cells") geometry.columnEdge(2) - anchorX else 160.0
                            val targetHeight = if (target == "cells") geometry.rowEdge(7) - anchorY else 120.0
                            // Include blank sheet outside the authored picture, not its white quadrant.
                            val captureWidth = targetWidth + if (target == "picture") 8.0 else 0.0
                            val captureHeight = targetHeight + if (target == "picture") 8.0 else 0.0
                            scenario.onActivity {
                                val maximumScale = worksheetScale(2f, worksheet.resources.displayMetrics.density.toDouble())
                                check(worksheet.bodySize.width >= (8 + captureWidth) * maximumScale &&
                                    worksheet.bodySize.height >= (8 + captureHeight) * maximumScale) {
                                    "Fixture admission: current worksheet aperture cannot show the full $target at zoom2"
                                }
                            }
                            var firstDark: Bitmap? = null
                            try {
                                for ((name, mode, zoom) in listOf(
                                    Triple("original", ReadingMode.ORIGINAL, 1f),
                                    Triple("dark", ReadingMode.ADAPTIVE, 1f),
                                    Triple("dark-zoom", ReadingMode.ADAPTIVE, 2f),
                                    Triple("dark-return", ReadingMode.ADAPTIVE, 1f))) {
                                    val settings = ThemeSettings(mode, ImageTreatment.AUTO, paper = false, tint = false)
                                    val pose = SheetPosition(geometry.sheet.index, anchorX - 8.0, anchorY - 8.0, zoom)
                                    fixture.act {
                                        check(it.sheetGeometry === geometry && it.sheetSelectionRevision == selectionRevision &&
                                            !it.documentFontsRefreshing && !it.documentFontsPending) { "Fixture geometry invalidated before pose publication" }
                                        it.setAppearance(settings, epoch)
                                        it.updateSheetPosition(pose, epoch, selectionRevision)
                                        it.flushDocumentState()
                                    }
                                    val phase = JSONObject().put("target", target).put("phase", name)
                                        .put("mode", mode.name).put("zoom", zoom).put("pose", pose.toString())
                                    phases.put(phase)
                                    // Bounded diagnosis only: a null boundary stamp remains terminal.
                                    // Do not retry unknown readiness loss or accept old-appearance pixels.
                                    val capture = JSONObject().put("attemptLimit", 1).put("deadlineBudgetMs", 9_000)
                                        .put("samples", 0).put("firstReady", JSONObject.NULL).put("last", JSONObject.NULL)
                                    phase.put("capture", capture)
                                    lateinit var stamp: Stamp
                                    val image = copyOwnedCommittedReaderWindow(scenario, worksheet, "$target-$name", { it.window },
                                        deadline = SystemClock.uptimeMillis() + 9_000) { activity ->
                                        check(reader.error == null && reader.sheetsError == null && reader.documentId == epoch && reader.documentHash == INPUT_SHA)
                                        check(reader.sheetGeometry === geometry && reader.sheetSelectionRevision == selectionRevision &&
                                            !reader.documentFontsRefreshing && !reader.documentFontsPending) {
                                            "Fixture geometry invalidated by a font/revision change before capture"
                                        }
                                        val modelFrame = reader.sheetFrame
                                        val frame = boundFrame.get(worksheet) as? SheetFrame
                                        val frameAppearance = publishedAppearance.get(reader) as? ThemeSettings
                                        val scale = worksheetScale(zoom, worksheet.resources.displayMetrics.density.toDouble())
                                        val local = Rect()
                                        val localVisible = worksheet.getLocalVisibleRect(local)
                                        val visible = viewVisibleRequest.get(worksheet) as? SheetViewport
                                        val admittedVisible = modelVisibleRequest.get(reader) as? SheetViewport
                                        val safePaneHeight = modelSafePaneHeight.get(reader) as? Double
                                        val paintHeight = paintedBodyHeight.invoke(worksheet) as Float
                                        val expectedSafeHeight = if (paintHeight > worksheet.bodySize.height)
                                            worksheet.bodySize.height / scale else null
                                        val workerActive = sheetTaskRunning.invoke(sheetTask) as Boolean
                                        val frozen = reader.showFrozenPanes
                                        val gates = linkedMapOf(
                                            "appearance" to (reader.effectiveSettings != settings),
                                            "sheetsLoading" to reader.sheetsLoading,
                                            "sheetWorkerActive" to workerActive,
                                            "visibleRequestJoin" to (visible == null || visible != admittedVisible),
                                            "visibleRequestPose" to (visible == null || visible.sheet != pose.sheet ||
                                                visible.x != pose.x || visible.y != pose.y),
                                            "visibleRequestScale" to (visible?.scale != scale),
                                            "visibleRequestAperture" to (visible == null ||
                                                visible.width != ceil(worksheet.bodySize.width.toDouble()).toInt() ||
                                                visible.height != ceil(paintHeight.toDouble()).toInt()),
                                            "safePaneHeight" to (safePaneHeight != expectedSafeHeight),
                                            "modelPose" to (reader.sheetPosition != pose),
                                            "viewPose" to (worksheet.currentPosition != pose),
                                            "layoutRequested" to worksheet.isLayoutRequested,
                                            "windowRoot" to (worksheet.rootView !== activity.window.decorView),
                                            "windowFocus" to !worksheet.hasWindowFocus(),
                                            "hardwareAcceleration" to !worksheet.isHardwareAccelerated,
                                            "localVisible" to !localVisible,
                                            "fullViewVisible" to !local.contains(0, 0, worksheet.width, worksheet.height),
                                            "modelViewFrameJoin" to (modelFrame !== frame),
                                            "publishedFrameAppearance" to (frameAppearance != settings),
                                            "frameMissing" to (frame == null),
                                            "frameScale" to (frame != null && frame.viewport.scale != scale),
                                            "frameSheet" to (frame != null && frame.viewport.sheet != pose.sheet))
                                        val sample = JSONObject().put("ordinal", capture.getInt("samples") + 1)
                                            .put("rejectedGates", JSONArray(gates.filterValues { it }.keys.toList()))
                                            .put("sheetsLoading", reader.sheetsLoading)
                                            .put("sheetWorkerActive", workerActive)
                                            .put("viewVisibleRequest", visible?.toString() ?: JSONObject.NULL)
                                            .put("modelVisibleRequest", admittedVisible?.toString() ?: JSONObject.NULL)
                                            .put("paintedBodyHeight", paintHeight)
                                            .put("safePaneHeight", safePaneHeight ?: JSONObject.NULL)
                                            .put("frozenPanes", frozen)
                                            .put("requiredViewportCovered", JSONObject.NULL)
                                            .put("requestedAppearance", settings.toString())
                                            .put("effectiveAppearance", reader.effectiveSettings.toString())
                                            .put("modelPose", reader.sheetPosition.toString())
                                            .put("viewPose", worksheet.currentPosition.toString())
                                            .put("modelFrameTag", modelFrame?.let(System::identityHashCode) ?: JSONObject.NULL)
                                            .put("frameTag", frame?.let(System::identityHashCode) ?: JSONObject.NULL)
                                            .put("publishedFrameAppearance", frameAppearance?.toString() ?: JSONObject.NULL)
                                            .put("frameViewport", frame?.viewport?.toString() ?: JSONObject.NULL)
                                            .put("localVisibleRect", local.flattenToString())
                                            .put("targetCovered", JSONObject.NULL)
                                        capture.put("samples", sample.getInt("ordinal")).put("last", sample)
                                        if (gates.values.any { it }) null
                                        else {
                                            val origin = IntArray(2).also(worksheet::getLocationInWindow)
                                            val window = Rect(origin[0], origin[1], origin[0] + worksheet.width, origin[1] + worksheet.height)
                                            val blocked = Rect()
                                            if (!dock.visibleDockBounds(blocked)) blocked.setEmpty()
                                            else {
                                                val decor = IntArray(2).also(activity.window.decorView::getLocationInWindow)
                                                blocked.offset(decor[0], decor[1])
                                            }
                                            val candidate = Stamp(window, worksheet.headerSize, worksheet.bodySize, pose, scale,
                                                checkNotNull(frame), blocked, geometry, selectionRevision, checkNotNull(frameAppearance),
                                                checkNotNull(visible), safePaneHeight, frozen)
                                            val targetRect = candidate.roi(anchorX, anchorY, captureWidth, captureHeight)
                                            val covered = candidate.covered(targetRect)
                                            // The small authored ROI can be ready before the rest of the current
                                            // aperture. Use the maintained planner with no optional fringe.
                                            val required = if (frozen) planFrozenWorksheetTiles(geometry, candidate.visibleRequest, safePaneHeight).visible
                                                else planWorksheetTiles(candidate.visibleRequest, geometry.sheet.width, geometry.sheet.height).visible
                                            val live = candidate.frame.regions.filter { !it.bitmap.isRecycled &&
                                                it.bitmap.width == it.viewport.width && it.bitmap.height == it.viewport.height }
                                            val requiredCovered = required.isNotEmpty() && required.all { tile ->
                                                worksheetRegionsCover(tile.viewport, live.size) { live[it].viewport }
                                            }
                                            sample.put("requiredViewportCovered", requiredCovered).put("requiredTileCount", required.size)
                                            sample.put("targetCovered", covered).put("targetRect", targetRect.flattenToString())
                                                .put("window", window.flattenToString()).put("dock", blocked.flattenToString())
                                            if (!covered || !requiredCovered) {
                                                if (!covered) sample.getJSONArray("rejectedGates").put("targetCoverage")
                                                if (!requiredCovered) sample.getJSONArray("rejectedGates").put("requiredViewportCoverage")
                                                null
                                            } else candidate.also {
                                                stamp = it
                                                if (capture.isNull("firstReady")) capture.put("firstReady", JSONObject(sample.toString()))
                                            }
                                        }
                                    }
                                    try {
                                        // Save even an oracle failure, before asserting fidelity.
                                        val file = File(output, "$target-$name.png")
                                        check(file.createNewFile())
                                        file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                        phase.put("png", file.name).put("sha256", hash(file)).put("window", stamp.window.flattenToString())
                                            .put("displayScale", stamp.scale).put("anchor", JSONArray(listOf(anchorX, anchorY)))
                                            .put("selectionRevision", stamp.selectionRevision).put("fullTargetCurrentScaleCovered", true)
                                            .put("modelViewFrameJoined", true).put("publishedFrameAppearance", stamp.appearance.toString())
                                        val probes = JSONArray().also { phase.put("probes", it) }
                                        fun pixels(label: String, x: Double, y: Double, width: Double, height: Double): IntArray {
                                            val rect = stamp.roi(x, y, width, height)
                                            probes.put(JSONObject().put("label", label).put("roi", rect.flattenToString()))
                                            return IntArray(rect.width() * rect.height()).also {
                                                image.getPixels(it, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
                                            }
                                        }
                                        when (target) {
                                            "picture" -> {
                                                for ((index, offset) in listOf(24 to 24, 104 to 24, 24 to 84, 104 to 84).withIndex())
                                                    color(pixels("image-$index", anchorX + offset.first, anchorY + offset.second, 8.0, 8.0), IMAGE_COLORS[index])
                                                color(pixels("image-black-L", anchorX + 131, anchorY + 87, 2.0, 12.0), Color.BLACK)
                                                // This fixture disables grid lines and has no authored marks here.
                                                // Require actual current-scale coverage for these strips too.
                                                val paper = if (mode == ReadingMode.ORIGINAL) Color.WHITE else Color.BLACK
                                                color(pixels("sheet-paper-right-of-image", anchorX + 162, anchorY + 24, 4.0, 8.0), paper)
                                                color(pixels("sheet-paper-below-image", anchorX + 24, anchorY + 122, 8.0, 4.0), paper)
                                            }
                                            "chart" -> {
                                                val values = pixels("chart-interior", anchorX + 4, anchorY + 4, 152.0, 112.0)
                                                val authored = values.count { near(it, IMAGE_COLORS[0]) }
                                                phase.put("authoredSeriesPixels", authored)
                                                check(authored >= ceil(8 * stamp.scale * stamp.scale).toInt()) { "Authored red series missing or recolored" }
                                            }
                                            else -> {
                                                val cellWidth = geometry.columnEdge(2) - anchorX
                                                val cellHeight = geometry.rowEdge(2) - anchorY
                                                val ink = pixels("default-text", anchorX + 3, anchorY + 2, cellWidth - 6, cellHeight - 4)
                                                val paper = pixels("default-blank", anchorX + 6, geometry.rowEdge(2) + 6, cellWidth - 12, 8.0)
                                                val aboveInk = pixels("default-text-top-margin", anchorX + 3, anchorY + .5, cellWidth - 6, 1.5)
                                                check(paper.all { c -> if (mode == ReadingMode.ORIGINAL) near(c, Color.WHITE)
                                                    else Color.alpha(c) == 255 && maxOf(Color.red(c), Color.green(c), Color.blue(c)) <= 80 }) {
                                                    "Document background is not readable dark paper"
                                                }
                                                val background = paper[paper.size / 2]
                                                check(aboveInk.all { near(it, background) }) { "Text cell has a contrasting rectangular background" }
                                                val count = ink.count { ColorUtils.calculateContrast(it, background) >= 4.5 }
                                                phase.put("defaultHighContrastPixels", count)
                                                check(count >= ceil(8 * stamp.scale * stamp.scale).toInt() && count < ink.size * .35) {
                                                    "Missing readable text or a large contrasting rectangular background"
                                                }
                                                for (fillRow in listOf(4, 6)) color(pixels("authored-fill-$fillRow", anchorX + 8,
                                                    geometry.rowEdge(fillRow) + 6, cellWidth - 16, 8.0), FILL)
                                                val label = pixels("authored-fill-text", anchorX + 3, geometry.rowEdge(5) + 2,
                                                    cellWidth - 6, geometry.rowEdge(6) - geometry.rowEdge(5) - 4)
                                                check(label.count { near(it, Color.WHITE) } >= ceil(8 * stamp.scale * stamp.scale).toInt()) {
                                                    "Authored white Fill 42 text is absent or recolored"
                                                }
                                            }
                                        }
                                        if (name == "dark") firstDark = image.copy(Bitmap.Config.ARGB_8888, false)
                                        if (name == "dark-return") {
                                            // Compare only the document target: chrome grain/scrollbars are separate owners.
                                            val rect = stamp.roi(anchorX + 2, anchorY + 2, targetWidth - 4, targetHeight - 4)
                                            val previous = checkNotNull(firstDark)
                                            check(previous.width == image.width && previous.height == image.height)
                                            for (y in rect.top until rect.bottom) for (x in rect.left until rect.right)
                                                check(previous.getPixel(x, y) == image.getPixel(x, y)) { "Dark pixels changed after zoom return at $x,$y" }
                                        }
                                        phase.put("pixelChecks", "passed")
                                    } finally { image.recycle() }
                                }
                            } finally { firstDark?.recycle() }
                        }
                    } finally { scenario.onActivity { binder?.cancel(); route?.dispose() } }
                }
                check(hash(source) == INPUT_SHA)
            }
            check(hash(input) == INPUT_SHA && hash(requestFile) == requestHash)
            report.put("sourceUnchanged", true).put("status", "pixel-checks-passed-visual-review-pending")
        } catch (error: Throwable) {
            failure = error
            report.put("error", error.toString())
            throw error
        } finally {
            try {
                val finalInput = hash(input)
                val finalRequest = hash(requestFile)
                report.put("finalInputSha256", finalInput).put("finalRequestSha256", finalRequest)
                check(finalInput == INPUT_SHA && finalRequest == requestHash) { "Staged fixture or request changed" }
            } catch (preservation: Throwable) {
                if (failure == null) failure = preservation else failure?.addSuppressed(preservation)
                report.put("preservationError", preservation.toString())
            }
            try {
                val temporary = File(output, "report.json.part")
                temporary.writeText(report.toString(2))
                check(temporary.renameTo(File(output, "report.json")))
            } catch (write: Throwable) { failure?.addSuppressed(write) ?: throw write }
            failure?.let { throw it }
        }
    }

    private data class Stamp(val window: Rect, val header: WorksheetPoint, val body: WorksheetSize,
        val pose: SheetPosition, val scale: Double, val frame: SheetFrame, val dock: Rect,
        val geometry: SheetGeometry, val selectionRevision: Long, val appearance: ThemeSettings,
        val visibleRequest: SheetViewport, val safePaneHeight: Double?, val frozenPanes: Boolean) {
        fun roi(x: Double, y: Double, width: Double, height: Double): Rect {
            val rect = Rect(ceil(header.x + (x - pose.x) * scale).toInt(), ceil(header.y + (y - pose.y) * scale).toInt(),
                floor(header.x + (x + width - pose.x) * scale).toInt(), floor(header.y + (y + height - pose.y) * scale).toInt())
            check(rect.width() > 0 && rect.height() > 0 && rect.left >= header.x && rect.top >= header.y &&
                rect.right <= header.x + body.width && rect.bottom <= header.y + body.height) { "Fixture aperture: required authored ROI is clipped" }
            check(!Rect.intersects(Rect(rect).apply { offset(window.left, window.top) }, dock)) { "Fixture aperture: authored ROI is obscured by chrome" }
            return rect
        }
        fun covered(rect: Rect): Boolean {
            // Convert the actual half-open integer PixelCopy ROI back into document coordinates.
            val requested = SheetViewport(pose.sheet, pose.x + (rect.left - header.x) / scale,
                pose.y + (rect.top - header.y) / scale, scale, rect.width(), rect.height())
            val live = frame.regions.filter { !it.bitmap.isRecycled }
            return worksheetRegionsCover(requested, live.size) { live[it].viewport }
        }
    }
    private fun color(values: IntArray, expected: Int) = check(values.all { near(it, expected) }) {
        "Authored RGB ${Integer.toHexString(expected)} changed in committed window"
    }
    private fun near(actual: Int, expected: Int) = Color.alpha(actual) == 255 &&
        abs(Color.red(actual) - Color.red(expected)) <= 6 && abs(Color.green(actual) - Color.green(expected)) <= 6 &&
        abs(Color.blue(actual) - Color.blue(expected)) <= 6
    private fun hash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32768)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private companion object {
        const val INPUT_SHA = "1c1510c3b806f5995f57e0f65b40ce4a68f721ca12bd08657aa0789719bc9d2d"
        const val MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        val FILL = Color.rgb(0x26, 0x46, 0x53)
        val IMAGE_COLORS = listOf(Color.rgb(216,60,60), Color.rgb(34,142,78), Color.rgb(45,95,199), Color.WHITE)
    }
}
