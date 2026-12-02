package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.PaperTexture
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeGrainPreset

/** Production worksheet + hardware window; raster inputs and appearance belong only to this fixture. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class WorksheetSelectionForegroundWindowTest {
    @Test(timeout = 45_000)
    fun selectionTextureSurvivesPaperChangesAndTheSameWindowHandleDrag() {
        val phases = listOf(Phase(false, false), Phase(true, false), Phase(true, true),
            Phase(false, true), Phase(false, false))
        val evidence = Evidence.open(phases)
        evidence.run {
            evidence.stage("fixture-admission")
            checkOwnedPdfWindowFixtureAdmission()
            var owned: Scene? = null
            try {
                launchReaderTestActivity().use { scenario ->
                    try {
                        evidence.stage("mount")
                        scenario.onActivity { activity ->
                            val scene = Scene(activity).also { owned = it }
                            activity.setContentView(scene, ViewGroup.LayoutParams(-1, -1))
                            evidence.report.put("fixture", scene.provenance())
                        }
                        evidence.flush()
                        val scene = checkNotNull(owned)
                        val readyBy = SystemClock.uptimeMillis() + 5_000
                        while (true) {
                            var ready = false
                            scenario.onActivity { ready = scene.sample(it) != null }
                            if (ready) break
                            check(SystemClock.uptimeMillis() < readyBy) { "Owned worksheet did not mount/draw completely" }
                            SystemClock.sleep(16)
                        }
                        val shots = mutableListOf<Shot>()
                        var interaction: List<SheetCellRange?>? = null
                        for ((phaseIndex, phase) in phases.withIndex()) {
                            val phaseRecord = evidence.phase(phaseIndex)
                            evidence.stage("phase-${phaseIndex + 1}-interaction")
                            scenario.onActivity { activity ->
                                scene.publish(phase)
                                val trace = scene.exerciseHandle(activity)
                                phaseRecord.put("interactionTrace", JSONArray(trace.map { it?.toString() ?: "none" }))
                                interaction?.let { assertEquals("Appearance changed selection input", it, trace) }
                                interaction = trace
                            }
                            val deadline = SystemClock.uptimeMillis() + 5_000
                            val limit = if (phaseIndex == 1) 2 else 1
                            for (attempt in 1..limit) {
                                val observation = evidence.beginCapture(phaseIndex, attempt)
                                try {
                                    // Strict owner/stamp/PixelCopy failures are never retried.
                                    val captured = copyOwnedSettledReaderWindow(scenario, scene, "selection-${phaseIndex + 1}-$attempt",
                                        { stamp: Stamp -> stamp.placement.window }, deadline = deadline, stamp = scene::sample)
                                    try {
                                        // Retain the first strict result before ANY phase/geometry/ROI/pixel scoring.
                                        evidence.retain(observation, captured.frame, captured.bitmap) { roiRects(captured.frame.placement) }
                                        assertEquals(phase, captured.frame.phase)
                                        shots.firstOrNull()?.let {
                                            assertEquals("Appearance changed selection/window geometry", it.placement, captured.frame.placement)
                                        }
                                        val shot = Shot(captured.frame.placement, bands(captured.frame.placement).mapValues { (_, box) ->
                                            pixels(captured.bitmap, box)
                                        })
                                        if (shots.size == 1 && !textured(shots[0].bands.getValue("edge"), shot.bands.getValue("edge"))) {
                                            observation.put("status", "readiness-unaccepted")
                                                .put("readinessReason", "Edge pixels did not meet visible-grain acceptance; missing grain and shader readiness are not distinguished")
                                            phaseRecord.put("status", "readiness-unaccepted")
                                            evidence.flush()
                                            check(attempt < limit && SystemClock.uptimeMillis() < deadline) {
                                                "No observable committed edge grain: missing grain or shader not ready; no not-ready parity credit"
                                            }
                                            // One bounded opportunity for ordinary drawing to become ready; no cache controls.
                                            SystemClock.sleep(minOf(1_000L, ((deadline - SystemClock.uptimeMillis()) / 2).coerceAtLeast(1L)))
                                            continue
                                        }
                                        shots += shot
                                        evidence.select(phaseIndex, attempt, observation)
                                        break
                                    } finally { captured.bitmap.recycle() }
                                } catch (failure: Throwable) {
                                    observation.put("failureAtStatus", observation.optString("status"))
                                    observation.put("failure", failureJson(failure))
                                    if (observation.optString("status") != "readiness-unaccepted") observation.put("status", "failed")
                                    phaseRecord.put("status", "failed")
                                    evidence.recordFailure(failure)
                                    throw failure
                                }
                            }
                        }
                        evidence.stage("cross-phase-scoring")
                        val (flatOff, grainOff, grainOn, flatOn, restored) = shots
                        for (name in flatOff.bands.keys) {
                            assertArrayEquals("Restoring both settings must restore $name", flatOff.bands[name], restored.bands[name])
                        }
                        for ((flat, noisy) in listOf(flatOff to grainOff, flatOn to grainOn)) {
                            assertArrayEquals("Foreground grain escaped the selection", flat.bands["guard"], noisy.bands["guard"])
                            for (name in listOf("fill", "edge", "rim")) {
                                val a = flat.bands.getValue(name); val b = noisy.bands.getValue(name)
                                val residual = a.indices.map { Color.red(b[it]) - Color.red(a[it]) }
                                assertTrue("$name has no visible foreground grain", a.indices.count { a[it] != b[it] } >= 4)
                                assertTrue("$name changed only by a flat tint", residual.max() - residual.min() >= 2)
                            }
                        }
                        val paper = scene.paperColor
                        val fill = ColorUtils.compositeColors((scene.ink and 0x00ffffff) or 0x29000000, paper)
                        for ((name, expected) in listOf("fill" to fill, "edge" to scene.ink, "rim" to paper, "guard" to paper)) {
                            assertTrue("Flat $name lost its expected geometry/color", flatOff.bands.getValue(name).all { close(it, expected, 1) })
                        }
                        assertTrue("Document Paper must actually alter bare worksheet pixels",
                            flatOn.bands.getValue("guard").distinct().size >= 4)
                        for (name in listOf("edge", "rim")) {
                            assertArrayEquals("Opaque $name depends on document paper", grainOff.bands[name], grainOn.bands[name])
                            assertArrayEquals("Flat $name depends on document paper", flatOff.bands[name], flatOn.bands[name])
                        }
                        val a = flatOff.bands.getValue("fill"); val b = grainOff.bands.getValue("fill")
                        val c = flatOn.bands.getValue("fill"); val d = grainOn.bands.getValue("fill")
                        for (index in a.indices) for (shift in listOf(0, 8, 16)) {
                            fun channel(pixel: Int) = pixel ushr shift and 255
                            assertTrue("Fill grain changed with paper at $index",
                                abs((channel(b[index]) - channel(a[index])) - (channel(d[index]) - channel(c[index]))) <= 2)
                        }
                        evidence.assertionsPassed()
                    } catch (failure: Throwable) {
                        evidence.recordFailure(failure)
                        throw failure
                    } finally {
                        scenario.onActivity { owned?.let { it.worksheet.release(); it.removeAllViews() } }
                    }
                }
            } finally { owned?.recycleRasters() }
        }
    }

    private class Evidence(private val directory: File, nonce: String, phases: List<Phase>) {
        private val records = phases.mapIndexed { index, phase ->
            JSONObject().put("index", index + 1).put("foregroundGrain", if (phase.grain) .5 else 0.0)
                .put("documentPaper", phase.paper).put("attemptLimit", if (index == 1) 2 else 1)
                .put("status", "not-started").put("attempts", JSONArray())
        }
        val report = JSONObject().put("schema", 2).put("nonce", nonce).put("recipeRevision", "selection-window02")
            .put("status", "running").put("assertions", "pending").put("visualReview", "pending")
            .put("notReadyShaderParity", "not-qualified").put("maximumPngs", 6)
            .put("captureMethod", "strict owned committed hardware-window PixelCopy")
            .put("reportPath", "cache/${directory.name}/report.json").put("phases", JSONArray(records))
        private var primary: Throwable? = null

        fun run(block: () -> Unit) {
            try {
                stage("apk-provenance")
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                for ((label, context) in listOf("target" to instrumentation.targetContext, "test" to instrumentation.context)) {
                    val apk = File(context.applicationInfo.sourceDir)
                    report.put("${label}Package", context.packageName).put("${label}ApkSha256", fileHash(apk))
                        .put("${label}ApkBytes", apk.length())
                }
                report.put("sdkInt", android.os.Build.VERSION.SDK_INT).put("buildFingerprint", android.os.Build.FINGERPRINT)
                    .put("requestedDisplay", InstrumentationRegistry.getArguments().getString("alldocDisplayId") ?: JSONObject.NULL)
                flush()
                block()
                check(primary == null)
                report.put("status", "passed").put("stage", "complete")
            } catch (failure: Throwable) {
                recordFailure(failure)
                throw checkNotNull(primary)
            } finally {
                primary?.let { report.put("failure", failureJson(it)) }
                try { flush() } catch (writeFailure: Throwable) {
                    primary?.addSuppressed(writeFailure) ?: throw writeFailure
                }
            }
        }
        fun phase(index: Int) = records[index]
        fun stage(value: String) { report.put("stage", value); flush() }
        fun beginCapture(index: Int, attempt: Int): JSONObject {
            check(attempt in 1..records[index].getInt("attemptLimit"))
            val record = JSONObject().put("attempt", attempt).put("phaseIndex", index + 1)
                .put("status", "capture-pending").put("pngName", "phase-${index + 1}-attempt-$attempt.png")
            records[index].getJSONArray("attempts").put(record)
            records[index].put("status", "capture-pending")
            stage("phase-${index + 1}-capture-$attempt")
            return record
        }
        fun retain(record: JSONObject, stamp: Stamp, image: Bitmap, regions: () -> Map<String, Rect>) {
            val png = File(directory, record.getString("pngName"))
            check(png.createNewFile()) { "Refusing to overwrite a capture: ${png.name}" }
            record.put("status", "persisting").put("pngPath", "cache/${directory.name}/${png.name}")
            png.outputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG encoding failed" }
                output.fd.sync()
            }
            record.put("pngBytes", png.length()).put("pngSha256", fileHash(png))
                .put("width", image.width).put("height", image.height).put("encodedAtUptimeMs", SystemClock.uptimeMillis())
                .put("status", "retained-unscored")
            // Even metadata/scoring failures retain the image and a path in the report.
            flush()
            val p = stamp.placement
            record.put("revision", stamp.revision).put("actualForegroundGrain", if (stamp.phase.grain) .5 else 0.0)
                .put("actualDocumentPaper", stamp.phase.paper).put("windowBounds", rectJson(p.window))
                .put("pose", p.pose.toString()).put("header", p.header.toString()).put("body", p.body.toString())
                .put("selectionBounds", p.selection.toString()).put("range", p.range.toString())
                .put("anchor", p.anchor?.toString() ?: JSONObject.NULL).put("focus", p.focus?.toString() ?: JSONObject.NULL)
                .put("focused", p.focused).put("touchMode", p.touchMode).put("density", p.density)
                .put("rasterViewport", stamp.raster.viewport.toString()).put("bitmapGeneration", stamp.bitmapGeneration)
                .put("rasterArgbPixelsSha256", bitmapHash(stamp.raster.bitmap))
                .put("roiCoordinateSpace", "PNG pixels, origin at windowBounds.left/top")
                .put("rois", JSONObject().also { rois -> regions().forEach { (name, rect) -> rois.put(name, rectJson(rect)) } })
            flush()
        }
        fun select(index: Int, attempt: Int, observation: JSONObject) {
            observation.put("status", "selected-pending-cross-phase-checks")
            records[index].put("selectedAttempt", attempt).put("status", "selected-pending-cross-phase-checks")
            flush()
        }
        fun assertionsPassed() {
            report.put("assertions", "passed")
            records.forEach { phase ->
                phase.put("status", "assertions-passed")
                phase.getJSONArray("attempts").getJSONObject(phase.getInt("selectedAttempt") - 1)
                    .put("status", "assertions-passed")
            }
            flush()
        }
        fun recordFailure(failure: Throwable) {
            if (primary == null) primary = failure
            else if (primary !== failure && checkNotNull(primary).suppressed.none { it === failure }) primary?.addSuppressed(failure)
            report.put("status", "failed").put("failure", failureJson(checkNotNull(primary)))
        }
        fun flush() {
            val part = File(directory, "report.json.part")
            check(part.createNewFile()) { "Unfinished report publication retained: ${part.name}" }
            part.outputStream().use { it.write(report.toString(2).toByteArray(Charsets.UTF_8)); it.fd.sync() }
            check(part.renameTo(File(directory, "report.json"))) { "Could not publish report.json" }
        }
        companion object {
            fun open(phases: List<Phase>): Evidence {
                val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")) {
                    "A fresh alldocEvidenceNonce is required for retained visual evidence"
                }
                require(nonce.matches(Regex("[a-f0-9]{32}")))
                val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                    "worksheet-selection-foreground-$nonce")
                check(directory.mkdir()) { "Evidence nonce must be fresh; existing evidence is never overwritten" }
                return Evidence(directory, nonce, phases).also { it.flush() }
            }
        }
    }

    private companion object {
        fun rectJson(r: Rect) = JSONObject().put("left", r.left).put("top", r.top).put("right", r.right).put("bottom", r.bottom)
        fun failureJson(failure: Throwable) = JSONObject().put("type", failure.javaClass.name)
            .put("message", failure.message ?: "").put("stack", failure.stackTraceToString())
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun fileHash(file: File): String = file.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(8192)
            while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
            hex(digest.digest())
        }
        // Fixed ARGB byte order, independent of Bitmap storage stride or platform byte order.
        fun bitmapHash(bitmap: Bitmap): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val row = IntArray(bitmap.width)
            val bytes = ByteArray(bitmap.width * 4)
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                row.forEachIndexed { x, pixel -> for (c in 0..3) bytes[x * 4 + c] = (pixel ushr (24 - c * 8)).toByte() }
                digest.update(bytes)
            }
            return hex(digest.digest())
        }
    }

    private data class Phase(val grain: Boolean, val paper: Boolean)
    private data class Placement(val window: Rect, val pose: SheetPosition, val header: WorksheetPoint,
        val body: WorksheetSize, val selection: WorksheetRect, val range: SheetCellRange,
        val anchor: SheetCellRange?, val focus: SheetCellRange?, val focused: Boolean,
        val touchMode: Boolean, val density: Float)
    private data class Stamp(val revision: Int, val phase: Phase, val raster: SheetFrame,
        val bitmapGeneration: Int, val placement: Placement)
    private data class Shot(val placement: Placement, val bands: Map<String, IntArray>)

    private class Scene(private val owner: ReaderTestActivity) : FrameLayout(owner) {
        val worksheet = NativeWorksheetView(owner)
        private val density = resources.displayMetrics.density
        private val palette = NativeControlStyle(NativeReaderTheme.palette(owner,
            AppAppearance(AppTheme.LIGHT, paper = false, tint = false))).palette
        val ink = palette.accent
        private val settings = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = false, tint = false, paperRoughness = 100)
        val paperColor = DocumentColors.palette(settings).background
        private val geometry = SheetGeometry(SheetInfo(0, "Selection foreground", 8, 8, 8, 8,
            320.0, 320.0, showHeadings = false), rowHeight = 40.0, columnWidth = 40.0)
        private val original = SheetCellRange(0, 1, 1, 2, 2)
        private var selected: SheetCellRange? = original
        private var anchor: SheetCellRange? = geometry.cellRange(1, 1)
        private var focus: SheetCellRange? = geometry.cellRange(2, 2)
        // Align the inner rim's leading edge to a pixel, even at fractional display density.
        private val offset = ((41.0 * density) - floor(41.0 * density)) / density
        private var pose = SheetPosition(0, offset, offset)
        private var phase = Phase(false, false)
        private var revision = 0
        private var drawn: Stamp? = null
        private val changes = mutableListOf<SheetCellRange?>()
        private val rasters = listOf(false, true).associateWith { enabled ->
            val document = settings.copy(paper = enabled)
            val size = ceil(320.0 * density).toInt()
            val roughness = if (document.paper && document.allowsModifiers) document.paperRoughness else 0
            // Pure production paper texels; no shared PaperTexture.paint cache or native renderer.
            val bitmap = Bitmap.createBitmap(IntArray(size * size) { index ->
                PaperTexture.pixel(paperColor, index % size, index / size, roughness, paperColor)
            }, size, size, Bitmap.Config.ARGB_8888)
            SheetFrame(bitmap, SheetViewport(0, 0.0, 0.0, density.toDouble(), size, size))
        }
        private val raster get() = rasters.getValue(phase.paper)
        private val actions = NativeWorksheetView.Actions(
            allowed = { worksheet.isAttachedToWindow && worksheet.isShown && worksheet.hasWindowFocus() },
            position = { pose = it; revision++ }, request = { _, _, _, _ -> raster }, viewport = { _, _ -> },
            settled = {}, direction = {}, tap = {}, reveal = { true },
            select = { range, first, last ->
                selected = range; anchor = first; focus = last; changes += range; revision++; bind()
            }, selection = { selected }, selectionAnchor = { anchor }, selectionFocus = { focus },
            textOpen = { false }, copy = { false }, focus = {}, layout = { _, _ -> })

        init {
            setBackgroundColor(Color.DKGRAY)
            val side = ceil(240.0 * density).toInt()
            addView(worksheet, LayoutParams(side, side, Gravity.CENTER))
            publish(phase)
        }
        fun publish(next: Phase) {
            phase = next; revision++
            // Fixture-local palette injection through the production View's public binding seam.
            worksheet.applyControlPalette(palette.copy(surfacePreset = NativeGrainPreset(0f, if (next.grain) .5f else 0f)))
            bind()
        }
        private fun bind() {
            worksheet.bind(19L, geometry, pose, raster, selected, anchor, focus, true, false, null, false,
                NativeWorksheetView.Style(paperColor, palette.raised, palette.content, palette.outline, ink,
                    12f * density, 500), actions)
            invalidate()
        }
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            drawn = if (canvas.isHardwareAccelerated) current() else null
        }
        private fun current(): Stamp? {
            if (!worksheet.isAttachedToWindow || !worksheet.isShown || !worksheet.hasWindowFocus() ||
                !worksheet.isHardwareAccelerated || isLayoutRequested || worksheet.isLayoutRequested ||
                owner.window.decorView.isLayoutRequested || worksheet.currentPosition != pose) return null
            val visible = Rect()
            if (!worksheet.getLocalVisibleRect(visible) || !visible.contains(0, 0, worksheet.width, worksheet.height)) return null
            val range = selected ?: return null
            val at = IntArray(2).also(worksheet::getLocationInWindow)
            val place = Placement(Rect(at[0], at[1], at[0] + worksheet.width, at[1] + worksheet.height), pose,
                worksheet.headerSize, worksheet.bodySize,
                worksheetSelectionBounds(geometry, pose, worksheet.headerSize, range, density.toDouble()),
                range, anchor, focus, worksheet.isFocused, worksheet.isInTouchMode, density)
            return Stamp(revision, phase, raster, raster.bitmap.generationId, place)
        }
        fun sample(activity: ReaderTestActivity): Stamp? {
            activity.verifyTestDisplay()
            assertSame(owner, activity)
            assertSame(activity.window.decorView, rootView)
            assertSame(activity.window.decorView, worksheet.rootView)
            val candidate = current() ?: return null
            return candidate.takeIf { it == drawn }
        }
        fun exerciseHandle(activity: ReaderTestActivity): List<SheetCellRange?> {
            assertSame(owner, activity)
            activity.verifyTestDisplay()
            assertEquals(original, selected)
            val before = pose
            val bounds = worksheetSelectionBounds(geometry, pose, worksheet.headerSize, original, density.toDouble())
            val at = IntArray(2).also(worksheet::getLocationInWindow)
            // 12dp diagonal is outside the painted 7dp ring but inside its 24dp touch radius.
            val x = at[0] + bounds.right + 12f * density
            val y = at[1] + bounds.bottom + 12f * density
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, delta: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    x + delta, y + delta, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try {
                    val handled = activity.dispatchTouchEvent(event)
                    if (action != MotionEvent.ACTION_CANCEL) assertTrue("Owned Activity rejected selection input", handled)
                } finally { event.recycle() }
            }
            changes.clear()
            var released = false
            try {
                send(MotionEvent.ACTION_DOWN, 0f)
                send(MotionEvent.ACTION_MOVE, 32f * density)
                assertEquals("The same handle must extend one row and column", SheetCellRange(0, 1, 1, 3, 3), selected)
                send(MotionEvent.ACTION_MOVE, 0f)
                send(MotionEvent.ACTION_UP, 0f); released = true
                assertEquals(original, selected)
                assertEquals(geometry.cellRange(1, 1), anchor)
                assertEquals(geometry.cellRange(2, 2), focus)
                assertEquals("Handle drag must not pan or zoom", before, pose)
                return changes.toList()
            } finally { if (!released) send(MotionEvent.ACTION_CANCEL, 0f) }
        }
        fun provenance(): JSONObject = JSONObject().put("recipe", "blank-sheet-selection-window02")
            .put("displayId", owner.display?.displayId ?: JSONObject.NULL)
            .put("appAppearance", "LIGHT; paper=false; tint=false")
            .put("foregroundGrain", JSONArray(listOf(0.0, 0.5))).put("backgroundGrain", 0)
            .put("documentSettings", settings.toString()).put("paperVariants", JSONArray(listOf(false, true)))
            .put("paperGenerator", "PaperTexture.pixel; immutable fixture rasters; no native document renderer")
            .put("sheet", geometry.sheet.toString()).put("rowHeight", 40).put("columnWidth", 40)
            .put("documentKey", 19).put("worksheetSideDp", 240).put("initialSelection", original.toString())
            .put("density", density).put("pose", pose.toString()).put("paperArgb", paperColor).put("selectionArgb", ink)
            .put("rasters", JSONArray(rasters.map { (paper, frame) ->
                JSONObject().put("paper", paper).put("viewport", frame.viewport.toString())
                    .put("bitmapGeneration", frame.bitmap.generationId).put("argbPixelsSha256", bitmapHash(frame.bitmap))
            }))
        fun recycleRasters() { rasters.values.forEach { it.bitmap.recycle() } }
    }

    private fun roiRects(place: Placement): Map<String, Rect> {
        val r = place.selection; val d = place.density
        fun box(top: Float, bottom: Float) = Rect(ceil(r.left + 24f * d).toInt(),
            ceil(top - .0001f).toInt(), floor(r.right - 24f * d).toInt(), floor(bottom + .0001f).toInt())
        return linkedMapOf("fill" to box(r.top + 24f * d, r.bottom - 24f * d),
            "edge" to box(r.top - d, r.top + d), "rim" to box(r.top + d, r.top + 2f * d),
            "guard" to box(r.top - 6f * d, r.top - 3f * d))
    }
    private fun bands(place: Placement): Map<String, Rect> = roiRects(place).also { regions ->
        val viewport = Rect(0, 0, place.window.width(), place.window.height())
        regions.forEach { (name, rect) ->
            assertTrue("No fully covered $name pixels at this window/density", !rect.isEmpty && viewport.contains(rect))
        }
    }
    private fun textured(flat: IntArray, actual: IntArray): Boolean =
        flat.indices.count { flat[it] != actual[it] } >= 4 &&
            flat.indices.map { Color.red(actual[it]) - Color.red(flat[it]) }.distinct().size > 1

    private fun pixels(image: Bitmap, rect: Rect) = IntArray(rect.width() * rect.height()).also {
        image.getPixels(it, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
    }
    private fun close(a: Int, b: Int, tolerance: Int): Boolean = Color.alpha(a) == 255 &&
        abs(Color.red(a) - Color.red(b)) <= tolerance && abs(Color.green(a) - Color.green(b)) <= tolerance &&
        abs(Color.blue(a) - Color.blue(b)) <= tolerance
}
