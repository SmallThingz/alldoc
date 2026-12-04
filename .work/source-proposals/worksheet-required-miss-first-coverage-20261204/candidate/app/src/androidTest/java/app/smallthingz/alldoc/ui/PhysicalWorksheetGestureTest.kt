package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.CancellationSignal
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.Window
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.engine.DocumentFontRefreshableSession
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.NativeSheetRaster
import app.smallthingz.alldoc.engine.NativeSheetRasterSource
import app.smallthingz.alldoc.engine.SheetFrame
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetRenderAdmission
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorksheetRequestTiming
import app.smallthingz.alldoc.engine.nativeSheetRaster
import app.smallthingz.alldoc.engine.populatedWorksheetLandmarkColor
import app.smallthingz.alldoc.engine.writePopulatedWorksheet
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.SheetPosition
import app.smallthingz.alldoc.theme.RasterRegion
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.animation.SplineBasedFloatDecayAnimationSpec
import smallthingz.ui.unit.Density

/** Opt-in ordinary instrumentation on the parent's unobscured physical test display. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PhysicalWorksheetGestureTest {
    @Test(timeout = 55_000)
    fun populatedWorksheetRetainsVisiblePixelsDuringPinchAndPan() = runCase(retention = true)

    @Test(timeout = 55_000)
    fun populatedWorksheetReportsObservedPinchAndPanLatency() = runCase(retention = false)

    @Test(timeout = 55_000)
    fun populatedWorksheetCoastsAfterMovingReleaseAndRepeatedFlick() = runCase(retention = false, flick = true)

    @Test(timeout = 55_000)
    fun populatedWorksheetRetainsVisiblePixelsDuringUngatedPinchAndReversePan() =
        runCase(retention = false, ungatedReversePan = true)

    @Test(timeout = 55_000)
    fun populatedWorksheetReportsRequiredMissAndFirstCommittedCoverage() {
        // Late recorder attachment cannot enable compiled-out timing hooks.
        require(app.smallthingz.alldoc.BuildConfig.DEBUG && app.smallthingz.alldoc.BuildConfig.READER_TIMING) {
            "UNOBSERVED: requires a separately qualified DEBUG + READER_TIMING APP; current 9aac is ineligible"
        }
        runCase(retention = false, requiredMissFirstCoverage = true)
    }

    private fun runCase(retention: Boolean, flick: Boolean = false, ungatedReversePan: Boolean = false,
        requiredMissFirstCoverage: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        if (ungatedReversePan || requiredMissFirstCoverage) requireNotNull(nonce) { "Supply a fresh worksheet evidence nonce" }
        else assumeTrue("Supply a fresh worksheet evidence nonce", nonce != null)
        require(requireNotNull(nonce).matches(Regex("[a-f0-9]{32}")))
        require(!args.containsKey("listener") && !args.containsKey("alldocDisplayId") &&
            !args.containsKey("alldocHeadless"))
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "worksheet-physical-$nonce")
        check(directory.mkdir()) { "Evidence nonce was already used" }
        val phases = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("workload", "generated-numeric-10001x12-landmarks")
            .put("case", when {
                requiredMissFirstCoverage -> "required-miss-first-coverage"
                ungatedReversePan -> "ungated-pinch-reverse-pan"
                flick -> "repeated-flick"
                retention -> "retention-control"
                else -> "ungated-timing"
            })
            .put("mode", "ORIGINAL").put("phases", phases).put("status", "failed")
            .put("observer", "owned hardware window frame commit and PixelCopy")
            .put("clock", "elapsedRealtimeNanos").put("presentationTimestampKnown", false)
        if (!retention && !flick) report.put("frameMetrics", OwnedWindowFrameMetrics.unavailableWorksheetReport("observer-not-started"))
        val deadline = SystemClock.uptimeMillis() + 42_000
        val gate = if (retention) RasterGate(deadline) else null
        val childTiming = args.getString("alldocWorksheetChildTiming") == "true"
        if (childTiming) require(!retention && !flick && app.smallthingz.alldoc.BuildConfig.DEBUG &&
            app.smallthingz.alldoc.BuildConfig.READER_TIMING) { "Child timing requires opted-in debug timing case" }
        val requestTimingEnabled = args.getString("alldocWorksheetRequestTiming") == "true"
        if (requiredMissFirstCoverage) require(requestTimingEnabled && !childTiming) { "Diagnostic requires request timing, without child spans" }
        if (ungatedReversePan) require(requestTimingEnabled) { "Ungated retention requires request timing" }
        if (requestTimingEnabled) require(!retention && !flick && app.smallthingz.alldoc.BuildConfig.DEBUG &&
            app.smallthingz.alldoc.BuildConfig.READER_TIMING) { "Request timing requires opted-in debug timing case" }
        val requestTiming = if (requestTimingEnabled) WorksheetRequestTiming(true) else null
        var timingReader: ReaderModel? = null
        val bindTiming = if (retention || flick) null else BindTiming(childTiming)
        if (bindTiming != null) report.put("routeBindTiming", JSONObject().put("status", "unobserved"))
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "generated-numeric-10001x12.xlsx")
                writePopulatedWorksheet(source, landmarks = true)
                val inputHash = sha(source)
                report.put("inputSha256", inputHash).put("inputBytes", source.length())
                    .put("appSha256", sha(File(context.applicationInfo.sourceDir)))
                    .put("testsSha256", sha(File(instrumentation.context.applicationInfo.sourceDir)))
                    .put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("fingerprint", android.os.Build.FINGERPRINT)
                if (flick || ungatedReversePan) {
                    check(inputHash == "5a1c01ae817f130834ae50f26279897a3b5db001f64fd43789ff3282ac0121b3")
                }
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(AppAppearance(AppTheme.LIGHT, paper = false, tint = false))
                fixture.launch(width = 0)
                if (requestTiming != null) fixture.act {
                    check(it.worksheetRequestTiming == null)
                    it.worksheetRequestTiming = requestTiming
                    timingReader = it
                }
                fixture.act { it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL, paper = false, tint = false)) }
                fixture.stateBarrier()
                open(fixture, source, inputHash, gate)
                launchReaderTestActivity().use { scenario ->
                    var route: NativeReaderDocumentRoute? = null
                    var gestureActivity: ReaderTestActivity? = null
                    var gestureWindow: Window? = null
                    var binding: Job? = null
                    var bindChoreographer: Choreographer? = null
                    var bindFrame: Choreographer.FrameCallback? = null
                    try {
                        scenario.onActivity { activity ->
                            gestureActivity = activity
                            gestureWindow = activity.window
                            val mounted = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                            route = mounted
                            activity.setContentView(mounted.view)
                            var scheduled = false
                            val choreographer = Choreographer.getInstance()
                            bindChoreographer = choreographer
                            val bind = Choreographer.FrameCallback { frameTimeNanos ->
                                scheduled = false
                                if (bindTiming == null) mounted.bind(true)
                                else if (bindTiming.capturesChildren) bindTiming.measureObserved(frameTimeNanos) { mounted.bind(true) }
                                else bindTiming.measure(frameTimeNanos) { mounted.bind(true) }
                            }
                            bindFrame = bind
                            binding = activity.lifecycleScope.launch {
                                fixture.reader.changes.collect {
                                    if (!scheduled) {
                                        scheduled = true
                                        choreographer.postFrameCallback(bind)
                                    }
                                }
                            }
                            mounted.bind(true)
                        }
                        val window = WorksheetWindow(scenario, fixture.reader, checkNotNull(route).view, deadline, phases, bindTiming, requestTiming)
                        try {
                            window.exercise(directory, gate, report, checkNotNull(gestureActivity), checkNotNull(gestureWindow),
                                flick, ungatedReversePan, requiredMissFirstCoverage)
                        }
                        finally { window.finishFrameMetrics(report) }
                        if (ungatedReversePan) {
                            val movement = report.getJSONObject("frameMetrics").getJSONArray("phases")
                            check(movement.length() == 2 && (0 until movement.length()).all {
                                val phase = movement.getJSONObject(it)
                                val hasDuration = (phase.optJSONObject("total")?.optInt("available", 0) ?: 0) > 0
                                hasDuration && (android.os.Build.VERSION.SDK_INT < 31 ||
                                    phase.optInt("deadlineAvailableFrames", 0) > 0)
                            }) { "Missing owned-window frame timing for pinch or pan" }
                            check(phases.length() == 4 && (0 until phases.length()).all {
                                phases.getJSONObject(it).optJSONObject("requestTimingEndpoint")?.optString("status") == "joined"
                            }) { "Missing raster publication-to-commit/copy join" }
                        }
                    } finally {
                        gate?.release?.countDown()
                        scenario.onActivity {
                            binding?.cancel()
                            bindFrame?.let { bindChoreographer?.removeFrameCallback(it) }
                            // Main-thread snapshot after cancelling this exact binding callback.
                            bindTiming?.let { report.put("routeBindTiming", it.report()) }
                            route?.dispose()
                        }
                    }
                }
                check(sha(source) == inputHash)
                report.put("sourceUnchanged", true).put("status", "passed")
            }
        } catch (failure: Throwable) {
            report.put("status", "failed").put("error", failure.toString().take(1024))
            throw failure
        } finally {
            requestTiming?.close()
            timingReader?.let { reader -> instrumentation.runOnMainSync {
                if (reader.worksheetRequestTiming === requestTiming) reader.worksheetRequestTiming = null
            } }
            requestTiming?.let {
                val timingReport = requestTimingReport(it)
                val allJoined = phases.length() > 0 && (0 until phases.length()).all { index ->
                    phases.getJSONObject(index).optJSONObject("requestTimingEndpoint")?.optString("status") == "joined"
                }
                timingReport.put("endpointsJoined", allJoined)
                if (!allJoined) timingReport.put("status", "partial")
                report.put("requestTiming", timingReport)
            }
            val temporary = File(directory, "report.json.part")
            temporary.writeText(report.toString(2))
            check(temporary.renameTo(File(directory, "report.json")))
        }
    }

    private fun open(fixture: ReaderPersistenceTest.Fixture, input: File, sha: String, gate: RasterGate?) {
        val uri = Uri.fromFile(input)
        fixture.act { reader ->
            reader.openPreparedDocument(uri) { _, signal ->
                var pending: DocumentSession? = null
                try {
                    withContext(Dispatchers.IO) {
                        val native = DocumentEngine.open(fixture.context,
                            ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY), input.name,
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", signal)
                        pending = native
                        check(native.info.supportsSheets && native.info.pageCount == 0 && native.nativeSheetRaster != null)
                        check(native.info.fidelity == "VISUAL_BEST_EFFORT")
                        if (gate != null) pending = GatedSession(native, gate)
                    }
                    val session = checkNotNull(pending)
                    PreparedDocument(sha, input.length(), input.name, session.info.mimeType, session, uri, null)
                        .also { pending = null }
                } finally {
                    pending?.let { session -> withContext(NonCancellable + Dispatchers.IO) { session.close() } }
                }
            }
        }
    }

    /** Fixed main-thread buffer; serialize only after the owned callback is removed. */
    private enum class TimingAttemptReason {
        NO_READY_FRAME, COMMIT_NOT_ARMED, COMMIT_TIMEOUT, POSE_CHANGED_BEFORE_COPY, COPY_TIMEOUT,
        COPY_EXCEPTION, COPY_REJECTED_OR_UNSTABLE, COPY_RETURNED_STABLE, PIXELS_REJECTED, PIXELS_ACCEPTED,
    }
    private class TimingAttempts(private val capacity: Int = 65535) {
        private val counts = IntArray(TimingAttemptReason.entries.size)
        private var overflow = 0
        fun record(reason: TimingAttemptReason) {
            val i = reason.ordinal
            if (counts[i] < capacity) counts[i]++ else overflow++
        }
        fun report() = JSONObject().put("counterCapacity", capacity).put("overflow", overflow)
            .put("meaning", "bounded event counts; a stable copy can subsequently fail the pixel oracle; timeouts retain possible late callback uncertainty")
            .put("events", JSONObject().apply { TimingAttemptReason.entries.forEach { put(it.name, counts[it.ordinal]) } })
    }

    @Test fun requestTimingRetainsRejectedAttemptsWhenALaterCaptureSucceeds() {
        val attempts = TimingAttempts(capacity = 2)
        attempts.record(TimingAttemptReason.COMMIT_TIMEOUT)
        attempts.record(TimingAttemptReason.COPY_TIMEOUT)
        attempts.record(TimingAttemptReason.COPY_RETURNED_STABLE)
        attempts.record(TimingAttemptReason.PIXELS_REJECTED)
        attempts.record(TimingAttemptReason.PIXELS_ACCEPTED)
        val report = attempts.report()
        check(report.getJSONObject("events").getInt("COMMIT_TIMEOUT") == 1)
        check(report.getJSONObject("events").getInt("COPY_TIMEOUT") == 1)
        check(report.getJSONObject("events").getInt("PIXELS_REJECTED") == 1)
        check(report.getJSONObject("events").getInt("PIXELS_ACCEPTED") == 1)
        repeat(3) { attempts.record(TimingAttemptReason.NO_READY_FRAME) }
        check(attempts.report().getJSONObject("events").getInt("NO_READY_FRAME") == 2)
        check(attempts.report().getInt("overflow") == 1)
    }

    private fun requestTimingReport(timing: WorksheetRequestTiming): JSONObject {
        val snapshot = timing.snapshot()
        return JSONObject().put("schema", 2).put("clock", "System.nanoTime")
            .put("scope", "app-side request only; render/encoding/transport combined in exchange; DECODE is PNG decode or raw validation/copy")
            .put("capacity", 128).put("contributorCapacity", 1024)
            .put("droppedRequests", snapshot.droppedRequests).put("droppedContributors", snapshot.droppedContributors)
            .put("incompleteStages", snapshot.incompleteStages).put("observerCostCalibrated", false)
            .put("permitIncludes", "competing renderer retirement and shared permit acquisition")
            .put("commitMeaning", "frame commit callback, not hardware presentation; intervals include observation scheduling/invalidation")
            .put("terminalMeaning", "COMPLETE means successful tile publication; later optional cover cleanup cannot rewrite it")
            .put("status", when {
                snapshot.failed || snapshot.dropped != 0 || snapshot.incompleteStages != 0 -> "partial"
                snapshot.records.isEmpty() -> "unobserved"
                else -> "recorded"
            })
            .put("stages", JSONArray(WorksheetRequestTiming.Stage.entries.map { it.name }))
            .put("requests", JSONArray().apply {
                snapshot.records.forEach { row -> put(JSONObject().put("id", row.id).put("optional", row.optional)
                    .put("outcome", row.outcome?.name ?: JSONObject.NULL)
                    .put("rasterEncoding", row.rasterEncoding?.name ?: JSONObject.NULL)
                    .put("ticks", JSONArray().apply { row.times.forEach { put(if (it == WorksheetRequestTiming.UNSET) JSONObject.NULL else it) } })) }
            })
    }

    private class BindTiming(captureChildren: Boolean) {
        val children = if (captureChildren) ChildTiming() else null
        val capturesChildren: Boolean get() = children != null

        private val rows = LongArray(256 * 5)
        private var count = 0
        private var dropped = 0

        inline fun measure(frameTimeNanos: Long, block: () -> Unit) {
            val start = System.nanoTime()
            val cpuStart = Debug.threadCpuTimeNanos()
            try { block() }
            finally {
                val cpuEnd = Debug.threadCpuTimeNanos()
                val end = System.nanoTime()
                if (count == 256) dropped++ else {
                    val offset = count++ * 5
                    rows[offset] = frameTimeNanos; rows[offset + 1] = start; rows[offset + 2] = end
                    rows[offset + 3] = cpuStart; rows[offset + 4] = cpuEnd
                }
            }
        }

        // Enabled only. Reserve the outer owner before any child can be appended.
        fun measureObserved(frameTimeNanos: Long, block: () -> Unit) {
            val capture = checkNotNull(children)
            if (count == 256) {
                dropped++
                capture.skipBindOwner()
                // Suppress even a surrounding reentrant lease for an unrecordable owner.
                withReaderUiObservation(null) { block() }
                return
            }
            val offset = count++ * 5
            rows[offset] = frameTimeNanos
            val start = System.nanoTime()
            val cpuStart = Debug.threadCpuTimeNanos()
            rows[offset + 1] = start; rows[offset + 3] = cpuStart
            try { capture.measure(1, frameTimeNanos, block) }
            finally {
                val cpuEnd = Debug.threadCpuTimeNanos()
                val end = System.nanoTime()
                rows[offset + 2] = end; rows[offset + 4] = cpuEnd
            }
        }

        fun report(): JSONObject = JSONObject().put("status", when {
            dropped != 0 -> "partial"; count == 0 -> "unobserved"; else -> "observed"
        })
            .put("clock", "System.nanoTime").put("cpuClock", "Debug.threadCpuTimeNanos")
            .put("capacity", 256).put("dropped", dropped)
            .put("children", children?.report() ?: JSONObject().put("status", "disabled"))
            .put("columns", JSONArray(listOf("frameTimeNs", "startNs", "endNs", "cpuStartNs", "cpuEndNs")))
            .put("rows", JSONArray().apply {
                repeat(count) { index -> put(JSONArray().apply { repeat(5) { put(rows[index * 5 + it]) } }) }
            })
    }

    /** Same nonce/report, finite numeric buffer, no JSON or per-span objects in the measured body. */
    private class ChildTiming : ReaderUiSpanObserver {
        private val rows = LongArray(4096 * 7)
        private val sections = arrayOfNulls<String>(4096)
        private var count = 0
        private var dropped = 0
        private var skippedBindOwners = 0
        private var failed = false
        private var parent = -1
        private var ownerKind = 0
        private var ownerKey = 0L

        fun skipBindOwner() { skippedBindOwners++ }

        fun <T> measure(kind: Int, key: Long, block: () -> T): T {
            val oldKind = ownerKind; val oldKey = ownerKey; val oldParent = parent
            ownerKind = kind; ownerKey = key; parent = -1
            try { return withReaderUiObservation(this, block) }
            finally { ownerKind = oldKind; ownerKey = oldKey; parent = oldParent }
        }

        override fun begin(section: String): Int {
            if (failed) return -1
            if (count == 4096) { dropped++; return -1 }
            return try {
                val slot = count++
                val offset = slot * 7
                sections[slot] = section
                rows[offset] = ownerKind.toLong(); rows[offset + 1] = ownerKey
                rows[offset + 2] = parent.toLong()
                rows[offset + 3] = System.nanoTime()
                rows[offset + 5] = Debug.threadCpuTimeNanos()
                parent = slot
                slot
            } catch (_: Exception) { failed = true; -1 }
              catch (_: OutOfMemoryError) { failed = true; -1 }
        }

        override fun end(token: Int) {
            try {
                val offset = token * 7
                rows[offset + 6] = Debug.threadCpuTimeNanos()
                rows[offset + 4] = System.nanoTime()
                if (parent != token) failed = true
                parent = rows[offset + 2].toInt()
            } catch (_: Exception) { failed = true }
              catch (_: OutOfMemoryError) { failed = true }
        }

        fun report(): JSONObject = JSONObject().put("status", when {
            failed -> "failed"; dropped != 0 || skippedBindOwners != 0 -> "partial"
            count == 0 -> "unobserved"; else -> "observed"
        }).put("capacity", 4096).put("dropped", dropped)
            .put("skippedBindOwners", skippedBindOwners)
            .put("ownershipComplete", !failed && skippedBindOwners == 0)
            .put("observerEnabled", true).put("observerCostCalibrated", false)
            .put("costIncludes", "Enabled outer and inclusive parent times include observer/clock cost; compare equal observer modes")
            .put("clock", "System.nanoTime").put("cpuClock", "Debug.threadCpuTimeNanos")
            .put("inclusive", true).put("scope", "synchronous owned bind and MOVE dispatch only")
            .put("ownerKinds", JSONObject().put("1", "routeBindTiming.rows.frameTimeNs")
                .put("2", "phases.events.dispatchStartNs for ACTION_MOVE"))
            .put("columns", JSONArray(listOf("ownerKind", "ownerKey", "parentRow", "startNs", "endNs",
                "cpuStartNs", "cpuEndNs")))
            .put("sections", JSONArray().apply { repeat(count) { put(sections[it]) } })
            .put("rows", JSONArray().apply {
                repeat(count) { index -> put(JSONArray().apply { repeat(7) { put(rows[index * 7 + it]) } }) }
            })
    }

    private class RasterGate(val deadline: Long) {
        @Volatile var oldScale = Double.POSITIVE_INFINITY
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class GatedSession(delegate: DocumentSession, private val gate: RasterGate) :
        DocumentSession by delegate, DocumentFontRefreshableSession by (delegate as DocumentFontRefreshableSession),
        NativeSheetRasterSource, NativeSheetRaster {
        private val raster = checkNotNull(delegate.nativeSheetRaster)
        override val nativeSheetRaster: NativeSheetRaster get() = this

        override fun renderSheetWithOriginal(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal,
            admitted: List<Rect>?, onOriginal: ((Bitmap, List<RasterRegion>?) -> Unit)?,
            admission: SheetRenderAdmission<*>?): Bitmap {
            if (viewport.scale > gate.oldScale && admission?.isRequired != false) {
                gate.entered.countDown()
                while (!gate.release.await(10, TimeUnit.MILLISECONDS)) {
                    signal.throwIfCanceled()
                    check(SystemClock.uptimeMillis() < gate.deadline) { "Worksheet raster gate expired" }
                }
            }
            signal.throwIfCanceled()
            return raster.renderSheetWithOriginal(viewport, settings, signal, admitted, onOriginal, admission)
        }
    }

    private data class SampleState(
        val view: NativeWorksheetView, val geometry: SheetGeometry, val owner: Long, val revision: Long,
        val pose: SheetPosition, val body: Rect, val headerX: Float, val headerY: Float,
        val width: Float, val height: Float, val density: Double, val frame: SheetFrame?
    ) {
        val displayScale get() = worksheetScale(pose.zoom, density)
        val world get() = RectF(pose.x.toFloat(), pose.y.toFloat(),
            (pose.x + width / displayScale).toFloat(), (pose.y + height / displayScale).toFloat())
        val exact: Boolean
            get() {
                val pixels = frame ?: return false
                val padded = worksheetRequest(pose, width.toDouble(), height.toDouble(), density)
                val ratio = padded.scale / displayScale
                val visible = SheetViewport(pose.sheet, pose.x, pose.y, padded.scale,
                    ceil(width * ratio).toInt().coerceIn(1, padded.width),
                    ceil(height * ratio).toInt().coerceIn(1, padded.height))
                return pixels.regions.none { it.bitmap.isRecycled } &&
                    worksheetRegionsCover(visible, pixels.regions.size) { pixels.regions[it].viewport }
            }

        fun sameWindow(other: SampleState) = view === other.view && geometry === other.geometry &&
            owner == other.owner && revision == other.revision && body == other.body &&
            headerX == other.headerX && headerY == other.headerY && width == other.width &&
            height == other.height && density == other.density

        fun at(expected: SheetPosition) = pose.sheet == expected.sheet && abs(pose.zoom - expected.zoom) < .01f &&
            abs(pose.x - expected.x) * displayScale <= 3 && abs(pose.y - expected.y) * displayScale <= 3
    }

    private data class Photo(val bitmap: Bitmap, val state: SampleState, val copyStartNs: Long,
        val copyReturnNs: Long, val commitMonoNs: Long, val copyStartMonoNs: Long, val copyReturnMonoNs: Long) : Closeable {
        override fun close() = bitmap.recycle()
    }

    private class WorksheetWindow(
        private val scenario: ActivityScenario<ReaderTestActivity>, private val reader: ReaderModel,
        private val root: android.view.View, private val deadline: Long, private val phases: JSONArray,
        private val bindTiming: BindTiming?, private val requestTiming: WorksheetRequestTiming?
    ) {
        // Same test-only binding read as ReaderWorksheetRetainedTransitionTest. The model
        // can publish before the View is rebound, so its sheetFrame alone is insufficient.
        private val boundFrame = NativeWorksheetView::class.java.getDeclaredField("frame").apply { isAccessible = true }
        private var frameMetrics: OwnedWindowFrameMetrics? = null
        private var measuredPinch: Touch? = null
        private var completedPinch: OwnedWindowFrameMetrics.MovementWindow? = null
        private var measuredPan: Touch? = null

        private fun startFrameMetrics(report: JSONObject, activity: ReaderTestActivity, window: Window) {
            try { frameMetrics = OwnedWindowFrameMetrics.attachWorksheet(activity, window, deadline) }
            catch (failure: Exception) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                report.put("frameMetrics", OwnedWindowFrameMetrics.unavailableWorksheetReport("attach:${failure.javaClass.simpleName}"))
            }
        }

        fun finishFrameMetrics(report: JSONObject) {
            val metrics = frameMetrics ?: return
            try {
                report.put("frameMetrics", metrics.awaitWorksheetReport {
                    listOfNotNull(completedPinch ?: measuredPinch?.movementWindow("pinch"),
                        measuredPan?.movementWindow("pan"))
                })
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                report.put("frameMetrics", OwnedWindowFrameMetrics.unavailableWorksheetReport("observer-interrupted"))
            } catch (failure: Exception) {
                report.put("frameMetrics", OwnedWindowFrameMetrics.unavailableWorksheetReport("close:${failure.javaClass.simpleName}"))
            }
        }

        fun exercise(directory: File, gate: RasterGate?, report: JSONObject, activity: ReaderTestActivity,
            window: Window, flick: Boolean, ungatedReversePan: Boolean, requiredMissFirstCoverage: Boolean) {
            observe("ready", SheetPosition(0), exact = true).use { initial ->
                val start = initial.state
                check(start.geometry.sheet.usedRows >= 10001 && start.geometry.sheet.usedColumns >= 12)
                check(start.geometry.sheet.freezeRows == 0 && start.geometry.sheet.freezeColumns == 0)
                report.put("bodyWidthPx", start.body.width()).put("bodyHeightPx", start.body.height())
                    .put("density", start.density).put("usedRows", start.geometry.sheet.usedRows)
                    .put("usedColumns", start.geometry.sheet.usedColumns)
                save(initial, directory, "ready")
                if (requiredMissFirstCoverage) {
                    check(gate == null)
                    requiredMissAndFirstCoverage(directory, initial, report)
                    return
                }
                if (flick) {
                    repeatedFlick(activity, initial, directory)
                    return
                }
                if (gate == null) startFrameMetrics(report, activity, window)
                if (ungatedReversePan) {
                    check(gate == null && frameMetrics != null) { "Ungated case requires the owned-window frame observer" }
                    ungatedPinchAndReversePan(directory, initial)
                    return
                }

                val pinch = newPhase("pinch")
                val touch = Touch(start, pinch)
                if (frameMetrics != null) measuredPinch = touch
                val zoomed = SheetPosition(start.pose.sheet,
                    start.pose.x + start.width * FOCUS_X / start.displayScale / 2,
                    start.pose.y + start.height * FOCUS_Y / start.displayScale / 2, 2f)
                if (gate != null) gate.oldScale = checkNotNull(start.frame).viewport.scale
                try {
                    touch.spread()
                    if (gate == null) {
                        val up = touch.finishPinch()
                        observe("pinch", zoomed, true, initial, phase = pinch, inputNs = up).use { enlarged ->
                            save(enlarged, directory, "pinch")
                            val pan = newPhase("pan")
                            val drag = Touch(enlarged.state, pan)
                            if (frameMetrics != null) measuredPan = drag
                            try {
                                val end = drag.pan(continued = false)
                                observe("pan", panTarget(enlarged.state), true, enlarged, phase = pan,
                                    inputNs = end).use { save(it, directory, "pan") }
                            } finally { drag.cancelIfDown() }
                        }
                    } else {
                        check(gate.entered.await(4, TimeUnit.SECONDS)) { "No new-scale native request reached the gate" }
                        val target = observe("pinch-overlap", zoomed, false, initial, start.world, pinch).use { enlarged ->
                            check(enlarged.state.frame == start.frame)
                            val pan = newPhase("pan")
                            touch.events = pan.getJSONArray("events")
                            touch.pan(continued = true, hold = true)
                            val target = panTarget(enlarged.state)
                            observe("pan-overlap", target, false, enlarged, start.world, pan).use { moved ->
                                check(moved.state.frame == start.frame)
                                touch.finishPan()
                                gate.release.countDown()
                                save(enlarged, directory, "pinch-overlap")
                                save(moved, directory, "pan-overlap")
                            }
                            target
                        }
                        observe("refined", target, true, initial, exposedOutside = start.world)
                            .use { save(it, directory, "refined") }
                    }
                } finally {
                    gate?.release?.countDown()
                    touch.cancelIfDown()
                }
            }
        }

        /** Ungated diagnostic. Accessibility steps are demand dispatches, not physical input latency. */
        private fun requiredMissAndFirstCoverage(directory: File, initial: Photo, report: JSONObject) {
            val timing = checkNotNull(requestTiming)
            val start = initial.state
            check(start.body.width().toLong() * start.body.height() <= 4_000_000) {
                "Diagnostic raw-copy budget requires a body of at most four million pixels"
            }
            fun modelField(name: String) = ReaderModel::class.java.getDeclaredField(name).apply { isAccessible = true }
            fun viewField(name: String) = NativeWorksheetView::class.java.getDeclaredField(name).apply { isAccessible = true }
            val tilesField = modelField("sheetTiles")
            val generationField = modelField("sheetGeneration")
            val budgetField = modelField("sheetRegionBudget\$delegate")
            val appearanceField = modelField("sheetRegionAppearance")
            val regionOwnerField = modelField("sheetRegionDocument")
            val regionSelectionField = modelField("sheetRegionSelection")
            val requestField = modelField("sheetRequest")
            val visibleField = modelField("sheetVisibleRequest")
            val selectionFields = listOf("selection", "selectionAnchor", "selectionFocus", "selectionTextOpen").map(::viewField)
            val viewOwnerField = viewField("ownerRevision")
            val viewKeyField = viewField("documentKey")
            val identities = ArrayList<java.lang.ref.WeakReference<Any>>()
            fun identity(value: Any?): Any {
                if (value == null) return JSONObject.NULL
                val found = identities.indexOfFirst { it.get() === value }
                if (found >= 0) return found + 1
                check(identities.size < 1024) { "Diagnostic identity ledger exhausted" }
                identities.add(java.lang.ref.WeakReference(value))
                return identities.size
            }
            fun viewport(value: SheetViewport?) = value?.let {
                JSONObject().put("sheet", it.sheet).put("x", it.x).put("y", it.y).put("scale", it.scale)
                    .put("width", it.width).put("height", it.height)
            } ?: JSONObject.NULL
            fun visible(state: SampleState): SheetViewport {
                val padded = worksheetRequest(state.pose, state.width.toDouble(), state.height.toDouble(), state.density)
                val ratio = padded.scale / state.displayScale
                return SheetViewport(state.pose.sheet, state.pose.x, state.pose.y, padded.scale,
                    ceil(state.width * ratio).toInt().coerceIn(1, padded.width),
                    ceil(state.height * ratio).toInt().coerceIn(1, padded.height))
            }
            fun rasters(values: List<app.smallthingz.alldoc.engine.SheetRaster>) = JSONArray().apply {
                check(values.size <= 256) { "Diagnostic region inventory exceeds its bound" }
                values.forEach { raster -> put(JSONObject().put("bitmapId", identity(raster.bitmap))
                    .put("viewport", viewport(raster.viewport)).put("recycled", raster.bitmap.isRecycled)
                    .put("allocationBytes", if (raster.bitmap.isRecycled) 0 else raster.bitmap.allocationByteCount)) }
            }
            var expectedGeneration = 0L
            var expectedViewOwner = 0L
            var expectedViewKey = 0L
            var expectedSelection = emptyList<Any?>()
            var expectedAppearance: ThemeSettings? = null
            var expectedFrozen = false
            scenario.onActivity {
                expectedAppearance = reader.effectiveSettings
                expectedFrozen = reader.showFrozenPanes
                expectedGeneration = generationField.getLong(reader)
                expectedViewOwner = viewOwnerField.getLong(start.view)
                expectedViewKey = viewKeyField.getLong(start.view)
                expectedSelection = selectionFields.map { field -> field.get(start.view) }
            }
            fun admit(state: SampleState) {
                check(start.sameWindow(state) && state.pose.sheet == start.pose.sheet &&
                    state.pose.zoom == start.pose.zoom && reader.sheetPosition == state.pose &&
                    generationField.getLong(reader) == expectedGeneration &&
                    viewOwnerField.getLong(state.view) == expectedViewOwner &&
                    viewKeyField.getLong(state.view) == expectedViewKey &&
                    selectionFields.map { it.get(state.view) } == expectedSelection &&
                    reader.effectiveSettings == expectedAppearance && reader.showFrozenPanes == expectedFrozen) {
                    "Diagnostic document/generation/geometry/selection/appearance/scale/body owner changed"
                }
            }
            fun indexed(): List<app.smallthingz.alldoc.engine.SheetRaster> {
                val map = tilesField.get(reader) as Map<*, *>
                check(map.size <= 256)
                // Iteration only: never access the access-ordered map by key or alter cache residency.
                return map.values.map { it as app.smallthingz.alldoc.engine.SheetRaster }
            }
            fun covers(state: SampleState, values: List<app.smallthingz.alldoc.engine.SheetRaster>): Boolean {
                val live = values.filter { !it.bitmap.isRecycled }
                return worksheetRegionsCover(visible(state), live.size) { live[it].viewport }
            }
            fun inventory(state: SampleState): JSONObject {
                admit(state)
                val index = indexed()
                val indexKeys = (tilesField.get(reader) as Map<*, *>).keys.map { it as WorksheetTileKey }
                val compatible = regionOwnerField.getLong(reader) == state.owner &&
                    regionSelectionField.getLong(reader) == state.revision && appearanceField.get(reader) == expectedAppearance
                val model = reader.sheetFrame
                return JSONObject().put("observedNs", System.nanoTime()).put("documentId", state.owner)
                    .put("generation", expectedGeneration).put("selectionRevision", state.revision)
                    .put("viewOwnerRevision", expectedViewOwner).put("viewDocumentKey", expectedViewKey)
                    .put("geometryId", identity(state.geometry)).put("viewId", identity(state.view))
                    .put("pose", state.pose.toString()).put("appearance", expectedAppearance.toString())
                    .put("selection", expectedSelection.toString()).put("density", state.density)
                    .put("body", JSONArray(listOf(state.body.left, state.body.top, state.body.right, state.body.bottom)))
                    .put("visible", viewport(visible(state))).put("request", viewport(requestField.get(reader) as? SheetViewport))
                    .put("modelVisibleRequest", viewport(visibleField.get(reader) as? SheetViewport))
                    .put("indexedCompatible", compatible).put("indexedExact", compatible && covers(state, index))
                    .put("indexed", rasters(index)).put("indexedKeys", JSONArray().apply {
                        indexKeys.forEach { key -> put(JSONObject().put("sheet", key.sheet).put("scale", key.scale)
                            .put("gridX", key.gridX).put("gridY", key.gridY)) }
                    }).put("indexedChargedBytes", index.sumOf {
                        maxOf(WORKSHEET_TILE_BYTES, if (it.bitmap.isRecycled) 0L else it.bitmap.allocationByteCount.toLong())
                    }).put("modelFrameId", identity(model))
                    .put("modelRegions", rasters(model?.regions.orEmpty())).put("boundFrameId", identity(state.frame))
                    .put("boundRegions", rasters(state.frame?.regions.orEmpty())).put("boundExact", state.exact)
                    .put("loading", reader.sheetsLoading)
                    .put("regionBudgetBytes", (budgetField.get(reader) as Lazy<*>).value)
                    .put("retentionReason", "UNOBSERVED: inventory shows residency, not a production retention-reason hook")
            }
            report.put("requiredMissDiagnostic", JSONObject().put("schema", 1)
                .put("inputKind", "owned NativeWorksheetView accessibility page-step dispatch")
                .put("artificialRasterGate", false).put("physicalInputLatencyKnown", false)
                .put("firstMeaning", "first coherent raw copy OBSERVED after demand; not necessarily first hardware frame")
                .put("observerCostCalibrated", false).put("clock", "System.nanoTime").put("maxAttemptsPerLeg", 8).put("maxPixelsPerCopy", 4_000_000)
                .put("maxPngFilesIncludingReady", 17).put("requestGeometryHookAvailable", false))

            report.put("frameMetrics", OwnedWindowFrameMetrics.unavailableWorksheetReport("not-requested-required-miss-diagnostic"))
            val outbound = newPhase("required-miss").put("clock", "System.nanoTime")
            val steps = JSONArray()
            outbound.put("dispatches", steps)
            var target = start.pose
            var stepsTaken = 0
            var missDispatchNs = 0L
            var witnessed = false
            scenario.onActivity { activity ->
                repeat(8) {
                    if (!witnessed) {
                        val before = checkNotNull(snapshot(activity))
                        val beforeRow = inventory(before)
                        val beforeIndex = indexed()
                        val beforeBound = before.frame?.regions.orEmpty()
                        val at = System.nanoTime()
                        val accepted = before.view.performAccessibilityAction(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
                        val after = checkNotNull(snapshot(activity))
                        val row = JSONObject().put("dispatchStartNs", at).put("dispatchEndNs", System.nanoTime())
                            .put("accepted", accepted).put("before", beforeRow).put("after", inventory(after))
                            .put("priorIndexedCoversTarget", covers(after, beforeIndex))
                            .put("priorBoundCoversTarget", covers(after, beforeBound))
                        steps.put(row)
                        check(accepted && after.pose.y > before.pose.y && after.pose.x == start.pose.x)
                        stepsTaken++
                        target = after.pose
                        if (!row.getBoolean("priorIndexedCoversTarget") && !row.getBoolean("priorBoundCoversTarget") &&
                            !row.getJSONObject("after").getBoolean("indexedExact") && !after.exact) {
                            witnessed = true
                            missDispatchNs = at
                            outbound.put("missAtDispatch", row)
                        }
                    }
                }
            }
            check(witnessed) { "UNOBSERVED: no required miss within eight ungated page steps; no cache reset or replacement run" }

            fun captureLeg(label: String, phase: JSONObject, pose: SheetPosition): Photo {
                val attempts = TimingAttempts()
                val rows = JSONArray()
                phase.put("rawAttempts", rows).put("targetPose", pose.toString()).put("firstRaw", JSONObject.NULL)
                    .put("firstUsable", JSONObject.NULL).put("finalExact", JSONObject.NULL)
                val limit = minOf(deadline, SystemClock.uptimeMillis() + 8_000)
                var firstRaw = false
                var firstUsable = false
                try {
                    repeat(8) { index ->
                        check(SystemClock.uptimeMillis() < limit) { "Diagnostic capture budget exhausted" }
                        val row = JSONObject().put("attempt", index).put("status", "refused_no_stable_state")
                        rows.put(row)
                        var candidate: SampleState? = null
                        scenario.onActivity { activity ->
                            candidate = snapshot(activity)?.also { state ->
                                admit(state)
                                check(state.pose == pose) { "Diagnostic pose moved before raw capture" }
                                row.put("before", inventory(state))
                            }
                        }
                        val state = candidate
                        if (state == null) attempts.record(TimingAttemptReason.NO_READY_FRAME)
                        else {
                            val photo = copyCommittedWindow(state, limit, attempts) { rejected, status, stable ->
                                // Retain even unsuccessful/unstable destinations, labelled unqualified, before recycling.
                                val name = "$label-$index-rejected"
                                saveFirstHeld(rejected, directory, name)
                                row.put("status", "rejected_copy_retained").put("png", "$name.png")
                                    .put("pixelCopyStatus", status).put("stable", stable)
                            }
                            if (photo != null) {
                                var transferred = false
                                try {
                                    val name = "$label-$index-raw"
                                    saveFirstHeld(photo, directory, name) // Deliberately BEFORE pixel/readiness scoring.
                                    row.put("status", "coherent_raw_saved").put("png", "$name.png")
                                        .put("commitMonoNs", photo.commitMonoNs).put("copyStartMonoNs", photo.copyStartMonoNs)
                                        .put("copyReturnMonoNs", photo.copyReturnMonoNs)
                                    scenario.onActivity { activity ->
                                        val after = checkNotNull(snapshot(activity))
                                        admit(after)
                                        check(after.pose == pose)
                                        row.put("after", inventory(after))
                                    }
                                    if (!firstRaw) { firstRaw = true; phase.put("firstRaw", index) }
                                    val scores = landmarks(photo, null, null, null)
                                    val usable = photo.state.frame != null && scores.total >= 8 && scores.colors >= 3 &&
                                        scores.matched * 10 >= scores.total * 9
                                    row.put("sampledLandmarks", scores.total).put("matchedLandmarks", scores.matched)
                                        .put("colors", scores.colors).put("usable", usable).put("boundExactAtCopy", state.exact)
                                    requestEndpoint(photo)?.let { row.put("requestEndpoint", it) }
                                    if (usable && !firstUsable) { firstUsable = true; phase.put("firstUsable", index) }
                                    if (usable && state.exact) {
                                        phase.put("finalExact", index).put("captureStatus", "observed")
                                            .put("requestTimingEndpoint", checkNotNull(requestEndpoint(photo)))
                                        transferred = true
                                        return photo
                                    }
                                    attempts.record(if (usable) TimingAttemptReason.PIXELS_ACCEPTED else TimingAttemptReason.PIXELS_REJECTED)
                                } finally { if (!transferred) photo.close() }
                            } else if (row.getString("status") == "refused_no_stable_state") row.put("status", "copy_not_coherent")
                        }
                        SystemClock.sleep(20)
                    }
                    error("Diagnostic raw copies retained; no usable exact endpoint within eight attempts")
                } finally { phase.put("requestTimingAttempts", attempts.report()) }
            }
            captureLeg("miss", outbound, target).use { final ->
                val end = checkNotNull(requestEndpoint(final))
                check(end.getString("status") == "joined")
                val contributed = end.getJSONArray("contributingRequestIds")
                val ids = (0 until contributed.length()).map { contributed.getInt(it) }.toSet()
                val requestSnapshot = timing.snapshot()
                val required = requestSnapshot.records.filter { it.id in ids && !it.optional &&
                    it.times[WorksheetRequestTiming.Stage.SELECTED.ordinal] >= missDispatchNs &&
                    it.times[WorksheetRequestTiming.Stage.EXCHANGE_START.ordinal] != WorksheetRequestTiming.UNSET &&
                    it.times[WorksheetRequestTiming.Stage.EXCHANGE_END.ordinal] != WorksheetRequestTiming.UNSET &&
                    it.outcome == WorksheetRequestTiming.Outcome.COMPLETE }
                outbound.put("requiredContributingRequestIds", JSONArray(required.map { it.id }))
                    .put("requestJoinScope", "required native exchange and publication contributors during stable target demand; timing tokens have no per-request viewport")
                check(!requestSnapshot.failed && requestSnapshot.dropped == 0 && required.isNotEmpty()) {
                    "UNOBSERVED: missing complete required native-request contributor for witnessed miss"
                }
                val revisit = newPhase("revisit").put("clock", "System.nanoTime")
                val dispatches = JSONArray()
                revisit.put("dispatches", dispatches)
                scenario.onActivity { activity ->
                    repeat(stepsTaken) {
                        val before = checkNotNull(snapshot(activity))
                        val row = JSONObject().put("before", inventory(before)).put("dispatchStartNs", System.nanoTime())
                        dispatches.put(row)
                        check(before.view.performAccessibilityAction(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                        row.put("dispatchEndNs", System.nanoTime()).put("after", inventory(checkNotNull(snapshot(activity))))
                    }
                }
                captureLeg("revisit", revisit, start.pose).use { returned ->
                    check(returned.state.pose == start.pose && returned.state.sameWindow(start))
                }
            }
        }

        private fun ungatedPinchAndReversePan(directory: File, initial: Photo) {
            val start = initial.state
            val pinch = newPhase("pinch")
            val touch = Touch(start, pinch)
            fun pose(): SheetPosition {
                var current = start.pose
                scenario.onActivity { current = start.view.currentPosition }
                return current
            }
            fun heldPhoto(label: String, target: SheetPosition, phase: JSONObject, pointerCount: Int): Photo {
                val events = phase.getJSONArray("events")
                val moveIndex = events.length() - 1
                val move = events.getJSONObject(moveIndex)
                check(move.getString("action") == MotionEvent.actionToString(MotionEvent.ACTION_MOVE) &&
                    move.getJSONArray("pointers").length() == pointerCount)
                phase.put("heldAfterMoveIndex", moveIndex).put("heldPointerCount", pointerCount)
                    .put("heldAfterMoveNs", move.getLong("dispatchNs"))
                return observe(label, target, null, initial, retainedWorld = start.world,
                    phase = phase, fixedPose = true, warm = initial, heldDirectory = directory)
            }

            var middleCopyNs = 0L
            var middleZoom = 0f
            try {
                touch.spread {
                    val middle = pose()
                    check(middle.zoom > start.pose.zoom + .2f) { "Pinch did not enlarge the worksheet before sampling" }
                    heldPhoto("pinch-held", middle, pinch, pointerCount = 2).use {
                        middleCopyNs = it.copyReturnNs
                        middleZoom = it.state.pose.zoom
                    }
                }
                val nextPinchMove = touch.events.getJSONObject(pinch.getInt("heldAfterMoveIndex") + 1)
                check(nextPinchMove.getString("action") == MotionEvent.actionToString(MotionEvent.ACTION_MOVE) &&
                    nextPinchMove.getJSONArray("pointers").length() == 2 &&
                    middleCopyNs in 1L until nextPinchMove.getLong("dispatchNs")) {
                    "Mid-pinch copy must finish before the remaining two-pointer moves"
                }
                val pinched = pose()
                check(pinched.zoom in 1.95f..2.05f && pinched.zoom > middleZoom + .01f) {
                    "Pinch did not continue to 2× after the held sample"
                }
                completedPinch = checkNotNull(touch.movementWindow("pinch"))
                val pan = newPhase("pan")
                touch.startMeasuredPhase(pan)
                measuredPan = touch
                val scale = worksheetScale(pinched.zoom, start.density)
                var turn = pinched
                touch.panThenReverse {
                    turn = pose()
                    check(turn.zoom == pinched.zoom && (turn.y - pinched.y) * scale > start.height * .15) {
                        "Forward pan did not advance the worksheet: $pinched to $turn"
                    }
                    pan.put("turnPose", turn.toString()).put("turnMoveIndex", touch.events.length() - 1)
                }
                val reversed = pose()
                check(reversed.zoom == pinched.zoom && (turn.y - reversed.y) * scale > start.height * .07 &&
                    (reversed.y - pinched.y) * scale > start.height * .05) {
                    "Reverse pan did not return through the warm viewport: $pinched to $turn to $reversed"
                }
                val up = heldPhoto("reverse-pan-held", reversed, pan, pointerCount = 1).use { held ->
                    val released = touch.finishPan()
                    check(middleCopyNs in 1L until released && held.copyReturnNs < released) {
                        "Held captures must finish before final UP"
                    }
                    released
                }
                observe("refined", reversed, true, initial, inputNs = up, fixedPose = true).use {
                    check(it.copyStartNs >= up) { "Refined capture must follow final UP" }
                    save(it, directory, "refined")
                }
            } finally {
                touch.cancelIfDown()
            }
        }

        private fun repeatedFlick(activity: ReaderTestActivity, initial: Photo, directory: File) {
            val start = initial.state
            val phase = newPhase("flick-sequence")
            val samples = JSONArray()
            phase.put("samples", samples).put("sampleClock", "elapsedRealtimeNanos")
            val animator = NativeWorksheetView::class.java.getDeclaredField("animation").apply { isAccessible = true }
            fun coasting() = animator.get(start.view) != null
            val limit = minOf(deadline, SystemClock.uptimeMillis() + 7_000)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var last = start.pose

            // Run one observation/input turn without waiting for the main queue to become idle.
            fun turn(block: () -> Unit) {
                val task = java.util.concurrent.FutureTask<Unit> {
                    check(SystemClock.uptimeMillis() < limit) { "Flick trace budget exhausted" }
                    block()
                }
                instrumentation.runOnMainSync(task)
                try { task.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            }

            fun sample(tag: String): SheetPosition {
                val pose = start.view.currentPosition
                samples.put(JSONObject().put("tag", tag).put("ns", SystemClock.elapsedRealtimeNanos())
                    .put("x", pose.x).put("y", pose.y).put("zoom", pose.zoom).put("sheet", pose.sheet)
                    .put("animating", coasting()))
                check(start.view.isShown && start.view.hasWindowFocus() && reader.documentId == start.owner &&
                    reader.sheetSelectionRevision == start.revision && reader.sheetGeometry === start.geometry)
                val modelPose = reader.sheetPosition
                check(pose == modelPose && pose.sheet == start.pose.sheet && pose.zoom == start.pose.zoom &&
                    pose.y >= last.y) { "Unexpected worksheet pose at $tag: $last -> $pose, model=$modelPose" }
                // The vertical stroke may launch both spline axes. Its total cross-axis
                // displacement must still round to zero display pixels, excluding ties.
                val crossAxisPx = (pose.x - start.pose.x) * start.displayScale
                check(abs(crossAxisPx) < 0.5) { "Worksheet moved sideways at $tag: $crossAxisPx px from start" }
                last = pose
                return pose
            }

            val slop = ViewConfiguration.get(activity).scaledTouchSlop
            val minSpeed = ViewConfiguration.get(activity).scaledMinimumFlingVelocity
            phase.put("slopPx", slop).put("minFlingPxPerSec", minSpeed).put("displayScale", start.displayScale)
            val maxSpeed = ViewConfiguration.get(activity).scaledMaximumFlingVelocity.toFloat()
            val timeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong()
            // At nominal cadence aim for at most one third of the cap, leaving room for carry.
            val stepPx = minOf(start.height * .055f, maxSpeed * .004f)
            val tolerance = maxOf(2f, maxSpeed * .002f)
            val gainMargin = 4 * tolerance
            val launches = JSONArray()
            phase.put("launches", launches).put("maxPxPerSec", maxSpeed).put("stepPx", stepPx)
                .put("tolerancePxPerSec", tolerance).put("gainMarginPxPerSec", gainMargin)
                .put("carryWindowMs", timeoutMs)
            fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
            val catchable = start.view.field("catchableFling")
            val interrupted = start.view.field("interruptedFling")
            val decay = SplineBasedFloatDecayAnimationSpec(Density(start.view.context))
            var firstFling: Any? = null
            var firstLaunchY = 0f
            var caughtToken: Any? = null
            var residualY = 0f
            val tracker = VelocityTracker.obtain()
            val touch = Touch(start, phase, tracker)

            fun readLaunch(repeated: Boolean) {
                val events = touch.events
                val up = events.getJSONObject(events.length() - 1)
                val down = events.getJSONObject(events.length() - 8)
                val duration = up.getLong("eventUptimeMs") - down.getLong("eventUptimeMs")
                tracker.computeCurrentVelocity(1000, maxSpeed)
                val rawX = tracker.getXVelocity(0)
                val rawY = tracker.getYVelocity(0)
                val expected = (rawY + residualY).coerceIn(-maxSpeed, maxSpeed)
                val row = JSONObject().put("repeated", repeated).put("strokeMs", duration)
                    .put("touchX", rawX).put("touchY", rawY).put("residualY", residualY).put("expectedY", expected)
                launches.put(row)
                val fling = checkNotNull(catchable.get(start.view)) { "No catchable launch after UP" }
                val axis = checkNotNull(fling.field("y").get(fling))
                val actual = axis.field("initial").getFloat(axis)
                row.put("launchY", actual)
                check(up.getLong("downUptimeMs") == down.getLong("eventUptimeMs") &&
                    rawY <= -minSpeed && abs(rawX) < abs(rawY)) { "Expected an upward vertical release" }
                if (repeated) {
                    check(duration in 1L..timeoutMs && residualY < 0f && fling !== firstFling)
                    check(minOf(abs(expected) - abs(rawY), abs(expected) - abs(firstLaunchY)) > gainMargin) {
                        "Carry not discriminable at the measured releases, residual and device cap"
                    }
                    check(abs(actual) > maxOf(abs(rawY), abs(firstLaunchY)) + tolerance) {
                        "Second launch did not gain speed over its touch and the first launch"
                    }
                } else {
                    firstFling = fling
                    firstLaunchY = actual
                }
                check(abs(actual) <= maxSpeed && abs(actual - expected) <= tolerance) {
                    "Expected signed worksheet launch $expected px/s, observed $actual px/s"
                }
            }

            fun stroke(down: SheetPosition, repeated: Boolean): SheetPosition {
                // DOWN was sent by the caller. Six moving samples and a further-displaced UP.
                val events = phase.getJSONArray("events")
                val downIndex = events.length() - 1
                for (step in 1..7) {
                    SystemClock.sleep(12)
                    turn {
                        val before = sample("before-input")
                        if (step == 7) check((before.y - down.y) * start.displayScale > slop) { "Drag did not pan before UP" }
                        val action = if (step == 7) MotionEvent.ACTION_UP else MotionEvent.ACTION_MOVE
                        if (repeated && step == 7) {
                            check(caughtToken != null && interrupted.get(start.view) === caughtToken) { "Catch lost before UP" }
                        }
                        touch.flickEvent(activity, action, step * stepPx)
                        sample(if (step == 7) "released" else "drag")
                        if (step == 7) readLaunch(repeated)
                    }
                }
                for (index in downIndex + 1..downIndex + 7) {
                    val previous = events.getJSONObject(index - 1)
                    val event = events.getJSONObject(index)
                    val gap = event.getLong("eventUptimeMs") - previous.getLong("eventUptimeMs")
                    val from = previous.getJSONArray("pointers").getJSONArray(0)
                    val to = event.getJSONArray("pointers").getJSONArray(0)
                    val travel = from.getDouble(2) - to.getDouble(2)
                    check(gap in 1L..40L && from.getDouble(1) == to.getDouble(1) && travel * 1000 / gap > minSpeed) {
                        "Moving-release input cadence outside admission at event $index ($gap ms)"
                    }
                }
                return last
            }

            // Count distinct no-input advances from the pose sampled after dispatch of this UP.
            // For the catch, inspect the live animator and inject DOWN in the very same main turn.
            fun coast(release: SheetPosition, catchFirst: Boolean): SheetPosition {
                var advances = 0
                var complete = false
                while (!complete) {
                    SystemClock.sleep(10)
                    turn {
                        val old = last
                        val now = sample(if (catchFirst) "first-coast" else "second-coast")
                        if (now.y > old.y) advances++
                        val progressed = advances >= 2 && (now.y - release.y) * start.displayScale > slop
                        if (catchFirst) {
                            check(coasting()) { "First coast finished before the repeated DOWN" }
                            if (progressed) {
                                val first = checkNotNull(firstFling)
                                check(catchable.get(start.view) === first)
                                val nanos = first.field("time").getLong(first)
                                val duration = decay.getDurationNanos(0f, firstLaunchY)
                                phase.put("firstSplineTimeAtCatchNs", nanos).put("firstSplineDurationNs", duration)
                                check(nanos in 0L until duration) { "Vertical spline has no live catch interval" }
                                residualY = decay.getVelocityFromNanos(nanos, 0f, firstLaunchY)
                                phase.put("residualAtCatchY", residualY)
                                touch.flickEvent(activity, MotionEvent.ACTION_DOWN, 0f)
                                caughtToken = interrupted.get(start.view)
                                phase.put("retainedAtCatch", caughtToken != null)
                                check(caughtToken != null) { "Repeated DOWN did not retain an eligible fling" }
                                check(sample("caught") == now && !coasting()) { "Repeated DOWN changed the catch pose" }
                                complete = true
                            }
                        } else if (!coasting()) {
                            check(progressed) { "Second release did not coast" }
                            complete = true
                        }
                    }
                }
                return last
            }

            try {
                turn {
                    check(sample("start") == start.pose && !coasting())
                    touch.flickEvent(activity, MotionEvent.ACTION_DOWN, 0f)
                    check(sample("down") == start.pose)
                }
                val firstRelease = stroke(start.pose, repeated = false)
                val events = phase.getJSONArray("events")
                fun lastEventMs() = events.getJSONObject(events.length() - 1).getLong("eventUptimeMs")
                val firstUpMs = lastEventMs()
                val caught = coast(firstRelease, catchFirst = true)
                val repeatGap = lastEventMs() - firstUpMs
                phase.put("upToRepeatDownMs", repeatGap)
                check(repeatGap in 1L..200L) { "Repeat missed the rapid catch window ($repeatGap ms)" }
                val endpoint = coast(stroke(caught, repeated = true), catchFirst = false)
                observe("settled", endpoint, true, initial, exposedOutside = start.world, fixedPose = true).use { photo ->
                    save(photo, directory, "settled")
                    check(photo.state.pose == endpoint)
                    scenario.onActivity { check(sample("after-copy") == endpoint && !coasting()) }
                }
            } finally {
                try { touch.cancelIfDown() } finally { tracker.recycle() }
            }
        }

        private fun newPhase(name: String) = JSONObject().put("name", name).put("events", JSONArray()).also { phases.put(it) }

        private fun panTarget(state: SampleState) = state.pose.copy(
            x = state.pose.x + state.width * PAN_X / state.displayScale,
            y = state.pose.y + state.height * PAN_Y / state.displayScale)

        private fun snapshot(activity: ReaderTestActivity): SampleState? {
            activity.verifyTestDisplay()
            val decor = activity.window.decorView
            check(decor.display?.displayId == 0 && decor.isHardwareAccelerated && !activity.isFinishing)
            check(reader.error == null && reader.sheetsError == null) { reader.error ?: reader.sheetsError.orEmpty() }
            val view = nativeTestViews(root).filterIsInstance<NativeWorksheetView>().singleOrNull() ?: return null
            val geometry = reader.sheetGeometry ?: return null
            if (!decor.hasWindowFocus() || !view.isShown || !view.isLaidOut || view.isLayoutRequested) return null
            val size = view.bodySize
            val header = view.headerSize
            val body = Rect(ceil(header.x).toInt(), ceil(header.y).toInt(),
                floor(header.x + size.width).toInt(), floor(header.y + size.height).toInt())
            val visible = Rect()
            check(view.getLocalVisibleRect(visible) && visible.contains(body))
            check(body.width() >= 320 && body.height() >= 400 && body.width().toLong() * body.height() <= 4_000_000)
            val location = IntArray(2).also(view::getLocationInWindow)
            body.offset(location[0], location[1])
            return SampleState(view, geometry, reader.documentId, reader.sheetSelectionRevision, view.currentPosition,
                body, header.x, header.y, size.width, size.height,
                view.resources.displayMetrics.density.toDouble(), boundFrame.get(view) as? SheetFrame)
        }

        private fun observe(label: String, target: SheetPosition, exact: Boolean?, previous: Photo? = null,
            retainedWorld: RectF? = null, phase: JSONObject = newPhase(label), inputNs: Long? = null,
            exposedOutside: RectF? = null, fixedPose: Boolean = false, warm: Photo? = null,
            heldDirectory: File? = null): Photo {
            phase.put("capture", label).put("targetPose", target.toString()).put("captureStatus", "unobserved")
            inputNs?.let { phase.put("finalUpNs", it) }
            val attempts = if (requestTiming != null) TimingAttempts() else null
            if (attempts != null) phase.put("requestTimingEndpoint", JSONObject().put("clock", "System.nanoTime")
                .put("status", "unjoined").put("reason", "no accepted photo yet"))
            try {
                val limit = minOf(deadline, SystemClock.uptimeMillis() + (if (warm == null) 8_000L else 3_000L))
                var best = 0
                while (SystemClock.uptimeMillis() < limit) {
                    var state: SampleState? = null
                    scenario.onActivity { state = snapshot(it) }
                    val candidate = state
                    if (fixedPose && candidate != null) check(candidate.pose == target && previous?.state?.sameWindow(candidate) == true) {
                        "Settled worksheet moved or changed owner before endpoint capture"
                    }
                    if (candidate != null && candidate.at(target) &&
                        (exact == null || candidate.frame != null && candidate.exact == exact)) {
                        check(previous == null || previous.state.sameWindow(candidate)) { "Worksheet owner or body changed" }
                        if (warm != null) check(warm.state.world.contains(candidate.world)) {
                            "Held viewport is outside proven warm coverage: ${candidate.world}"
                        }
                        val photo = copyCommittedWindow(candidate, limit, attempts)
                        if (photo != null) {
                            var transferred = false
                            try {
                                val frame = candidate.frame
                                var heldEndpoint: JSONObject? = null
                                if (warm != null) {
                                    phase.put("captureStatus", "held_copy_captured")
                                        .put("pose", candidate.pose.toString())
                                        .put("copyStartNs", photo.copyStartNs).put("copyReturnNs", photo.copyReturnNs)
                                        .put("boundFramePresent", frame != null)
                                        .put("boundRasterScale", frame?.viewport?.scale ?: JSONObject.NULL)
                                    try {
                                        heldEndpoint = requestEndpoint(photo)
                                        heldEndpoint?.let { phase.put("heldCopyRequestEndpoint", it) }
                                    } finally {
                                        saveFirstHeld(photo, checkNotNull(heldDirectory), label)
                                        phase.put("heldPngSaved", true)
                                    }
                                    phase.put("exactCoverage", candidate.exact)
                                }
                                val scores = landmarks(photo, previous, retainedWorld, exposedOutside, warm)
                                best = maxOf(best, scores.matched)
                                phase.put("bestMatchedLandmarks", best).put("sampledLandmarks", scores.total)
                                if (exposedOutside != null) phase.put("matchedOutsideInitialViewport", scores.exposed)
                                if (warm != null) {
                                    phase.put("matchedLandmarks", scores.matched).put("differentFromPrior", scores.different)
                                        .put("matchedColors", scores.colors)
                                }
                                val heldCopyAfterMove = warm == null || photo.copyStartNs >= phase.getLong("heldAfterMoveNs")
                                if (frame != null && heldCopyAfterMove && scores.total >= 8 && scores.colors >= 3 &&
                                    (if (warm == null) scores.matched * 10 >= scores.total * 9 else scores.matched == scores.total) &&
                                    (previous == null || scores.different >= 4) &&
                                    (exposedOutside == null || scores.exposed > 0)) {
                                    phase.put("captureStatus", "observed").put("pose", candidate.pose.toString())
                                        .put("matchedLandmarks", scores.matched).put("differentFromPrior", scores.different)
                                        .put("boundRasterScale", frame.viewport.scale).put("exactCoverage", exact ?: candidate.exact)
                                        .put("copyStartNs", photo.copyStartNs).put("copyReturnNs", photo.copyReturnNs)
                                    inputNs?.let { phase.put("correctWindowCopyUpperBoundMs", (photo.copyReturnNs - it) / 1_000_000.0) }
                                    attempts?.record(TimingAttemptReason.PIXELS_ACCEPTED)
                                    val endpoint = if (warm == null) requestEndpoint(photo) else heldEndpoint
                                    endpoint?.let { phase.put("requestTimingEndpoint", it) }
                                    transferred = true
                                    return photo
                                }
                                attempts?.record(TimingAttemptReason.PIXELS_REJECTED)
                                if (warm != null) {
                                    phase.put("captureStatus", "held_pixels_rejected")
                                    error("First coherent $label copy: ${scores.matched}/${scores.total} warm landmarks, " +
                                        "${scores.colors} colors, ${scores.different} moved, frame=${frame != null}, afterMove=$heldCopyAfterMove")
                                }
                            } finally {
                                if (!transferred) photo.close()
                            }
                        }
                    } else attempts?.record(TimingAttemptReason.NO_READY_FRAME)
                    SystemClock.sleep(20)
                }
                phase.put("captureStatus", "observation_budget_exhausted")
                error("No correct worksheet window pixels for $label, best landmark count=$best")
            } finally { attempts?.let { phase.put("requestTimingAttempts", it.report()) } }
        }

        private fun requestEndpoint(photo: Photo): JSONObject? {
            val timing = requestTiming ?: return null
            val contributors = timing.contributors(photo.state.frame?.regions.orEmpty().map { it.bitmap }, photo.commitMonoNs) {
                it is Bitmap && !it.isRecycled
            }
            val joined = contributors.complete && photo.commitMonoNs <= photo.copyStartMonoNs &&
                photo.copyStartMonoNs <= photo.copyReturnMonoNs
            return JSONObject().put("clock", "System.nanoTime")
                .put("status", if (joined) "joined" else "unjoined")
                .put("contributingRequestIds", JSONArray(contributors.ids))
                .put("commitCallbackNs", photo.commitMonoNs).put("copyStartNs", photo.copyStartMonoNs)
                .put("copyReturnNs", photo.copyReturnMonoNs)
                .put("lastPublicationToCommitNs", if (joined) photo.commitMonoNs -
                    requireNotNull(contributors.lastPublicationNs) else JSONObject.NULL)
                .put("commitToCopyReturnNs", if (joined) photo.copyReturnMonoNs - photo.commitMonoNs else JSONObject.NULL)
        }

        private fun copyCommittedWindow(state: SampleState, limit: Long, attempts: TimingAttempts?,
            rejectedCopy: ((Photo, Int, Boolean) -> Unit)? = null): Photo? {
            val committed = CountDownLatch(1)
            var commitMonoNs = WorksheetRequestTiming.UNSET
            val callback = Runnable {
                if (requestTiming != null) commitMonoNs = System.nanoTime()
                committed.countDown()
            }
            var armed = false
            scenario.onActivity { activity ->
                if (snapshot(activity) == state) {
                    state.view.viewTreeObserver.registerFrameCommitCallback(callback)
                    armed = true
                    state.view.invalidate()
                }
            }
            if (!armed) { attempts?.record(TimingAttemptReason.COMMIT_NOT_ARMED); return null }
            if (!committed.await(remaining(limit), TimeUnit.MILLISECONDS)) {
                attempts?.record(TimingAttemptReason.COMMIT_TIMEOUT)
                scenario.onActivity { if (state.view.viewTreeObserver.isAlive)
                    state.view.viewTreeObserver.unregisterFrameCommitCallback(callback) }
                return null
            }
            val done = CompletableFuture<Pair<Int, Long>>()
            var bitmap: Bitmap? = null
            var start = 0L
            var copyStartMonoNs = WorksheetRequestTiming.UNSET
            var copyReturnMonoNs = WorksheetRequestTiming.UNSET
            scenario.onActivity { activity ->
                if (snapshot(activity) == state) {
                    val dest = Bitmap.createBitmap(state.body.width(), state.body.height(), Bitmap.Config.ARGB_8888)
                    try {
                        if (requestTiming != null) copyStartMonoNs = System.nanoTime()
                        start = SystemClock.elapsedRealtimeNanos()
                        // The Window overload may offset its source rectangle by the surface insets.
                        PixelCopy.request(activity.window, Rect(state.body), dest,
                            { status ->
                                if (requestTiming != null) copyReturnMonoNs = System.nanoTime()
                                done.complete(status to SystemClock.elapsedRealtimeNanos())
                            }, Handler(Looper.getMainLooper()))
                        bitmap = dest
                    } catch (failure: Throwable) { dest.recycle(); throw failure }
                }
            }
            val copied = bitmap ?: run { attempts?.record(TimingAttemptReason.POSE_CHANGED_BEFORE_COPY); return null }
            // Keep at most one outstanding destination even if the platform callback is late.
            val result = try { done.get((limit - SystemClock.uptimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS) }
            catch (_: TimeoutException) { attempts?.record(TimingAttemptReason.COPY_TIMEOUT); done.thenRun { copied.recycle() }; return null }
            catch (failure: Throwable) { attempts?.record(TimingAttemptReason.COPY_EXCEPTION); done.thenRun { copied.recycle() }; throw failure }
            try {
                var stable = false
                scenario.onActivity { stable = snapshot(it) == state }
                if (result.first == PixelCopy.SUCCESS && stable && SystemClock.uptimeMillis() <= limit) {
                    bitmap = null
                    attempts?.record(TimingAttemptReason.COPY_RETURNED_STABLE)
                    return Photo(copied, state, start, result.second, commitMonoNs, copyStartMonoNs, copyReturnMonoNs)
                }
                attempts?.record(TimingAttemptReason.COPY_REJECTED_OR_UNSTABLE)
                rejectedCopy?.invoke(Photo(copied, state, start, result.second, commitMonoNs,
                    copyStartMonoNs, copyReturnMonoNs), result.first, stable)
                return null
            } finally { bitmap?.recycle() }
        }

        private fun remaining(limit: Long) = (limit - SystemClock.uptimeMillis()).coerceIn(1, 750)

        private data class LandmarkScores(val total: Int, val matched: Int, val different: Int, val colors: Int, val exposed: Int)

        private fun landmarks(photo: Photo, previous: Photo?, retainedWorld: RectF?, exposedOutside: RectF?,
            warm: Photo? = null): LandmarkScores {
            val sample = photo.state
            val world = sample.world
            val geometry = sample.geometry
            val colors = mutableSetOf<Int>()
            var total = 0
            var matched = 0
            var different = 0
            var exposed = 0
            val offsetX = ceil(sample.headerX).toInt() - sample.headerX
            val offsetY = ceil(sample.headerY).toInt() - sample.headerY
            val firstRow = geometry.rowAt(world.top.toDouble())
            val lastRow = geometry.rowAt(world.bottom.toDouble()).coerceAtMost(10000)
            val firstColumn = geometry.columnAt(world.left.toDouble())
            val lastColumn = geometry.columnAt(world.right.toDouble()).coerceAtMost(11)
            for (r in firstRow..lastRow) for (c in firstColumn..lastColumn) {
                val top = geometry.rowEdge(r)
                val height = geometry.rowEdge(r + 1) - top
                val left = geometry.columnEdge(c)
                val width = geometry.columnEdge(c + 1) - left
                val x = left + width * .22
                val low = top + height * .22
                val high = top + height * .78
                if (retainedWorld != null && (!retainedWorld.contains(x.toFloat(), low.toFloat()) ||
                        !retainedWorld.contains(x.toFloat(), high.toFloat()))) continue
                val px = floor((x - sample.pose.x) * sample.displayScale - offsetX).toInt()
                val py0 = floor((low - sample.pose.y) * sample.displayScale - offsetY).toInt()
                val py1 = floor((high - sample.pose.y) * sample.displayScale - offsetY).toInt()
                if (px !in 3 until photo.bitmap.width - 3 || py0 < 3 || py1 >= photo.bitmap.height - 3) continue
                val expected = populatedWorksheetLandmarkColor(r, c)
                if (warm != null && !warmLandmark(warm, x, low, high, expected)) continue
                total++
                val lowMatches = matches(photo.bitmap, px, py0, expected)
                val highMatches = matches(photo.bitmap, px, py1, expected)
                if (lowMatches || highMatches) {
                    matched++
                    colors += expected
                    if (exposedOutside != null && (lowMatches && !exposedOutside.contains(x.toFloat(), low.toFloat()) ||
                            highMatches && !exposedOutside.contains(x.toFloat(), high.toFloat()))) exposed++
                }
                if (previous != null && !matches(previous.bitmap, px, py0, expected) &&
                    !matches(previous.bitmap, px, py1, expected)) different++
            }
            return LandmarkScores(total, matched, different, colors.size, exposed)
        }

        private fun warmLandmark(warm: Photo, x: Double, low: Double, high: Double, expected: Int): Boolean {
            val state = warm.state
            val scale = state.displayScale
            val px = floor((x - state.pose.x) * scale - (ceil(state.headerX).toInt() - state.headerX)).toInt()
            val offsetY = ceil(state.headerY).toInt() - state.headerY
            val py0 = floor((low - state.pose.y) * scale - offsetY).toInt()
            val py1 = floor((high - state.pose.y) * scale - offsetY).toInt()
            return px in 3 until warm.bitmap.width - 3 && py0 >= 3 && py1 < warm.bitmap.height - 3 &&
                (matches(warm.bitmap, px, py0, expected) || matches(warm.bitmap, px, py1, expected))
        }

        private fun matches(bitmap: Bitmap, x: Int, y: Int, expected: Int): Boolean {
            val color = bitmap.getPixel(x, y)
            return abs(Color.red(color) - Color.red(expected)) <= 12 &&
                abs(Color.green(color) - Color.green(expected)) <= 12 && abs(Color.blue(color) - Color.blue(expected)) <= 12
        }

        private fun saveFirstHeld(photo: Photo, directory: File, label: String) {
            val path = File(directory, "$label.png").toPath()
            Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
                check(photo.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }

        private fun save(photo: Photo, directory: File, label: String) {
            File(directory, "$label.png").outputStream().use { check(photo.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }

        private inner class Touch(private val basis: SampleState, phase: JSONObject,
            private val flickTracker: VelocityTracker? = null) {
            var events: JSONArray = phase.getJSONArray("events")
            private var downTime = 0L
            private var held = emptyList<Finger>()
            private var firstMovingNs = 0L
            private var lastMovingNs = 0L
            private var firstMovingEvent = -1
            private var lastMovingEvent = -1

            fun movementWindow(name: String): OwnedWindowFrameMetrics.MovementWindow? {
                if (firstMovingNs <= 0L || lastMovingNs <= firstMovingNs || firstMovingEvent < 0 ||
                    lastMovingEvent <= firstMovingEvent || lastMovingEvent >= events.length()) return null
                var minGap = Long.MAX_VALUE
                var maxGap = 0L
                var previous = events.getJSONObject(firstMovingEvent).getLong("dispatchNs")
                for (index in firstMovingEvent + 1..lastMovingEvent) {
                    val next = events.getJSONObject(index).getLong("dispatchNs")
                    val gap = next - previous
                    if (gap <= 0L) return null
                    minGap = minOf(gap, minGap)
                    maxGap = maxOf(gap, maxGap)
                    previous = next
                }
                return OwnedWindowFrameMetrics.MovementWindow(name, firstMovingNs, lastMovingNs,
                    firstMovingEvent, lastMovingEvent, minGap, maxGap)
            }

            private fun touchSlop(): Int {
                var slop = 0
                scenario.onActivity { slop = ViewConfiguration.get(it).scaledTouchSlop }
                return slop
            }

            fun startMeasuredPhase(phase: JSONObject) {
                events = phase.getJSONArray("events")
                firstMovingNs = 0L
                lastMovingNs = 0L
                firstMovingEvent = -1
                lastMovingEvent = -1
            }

            fun spread(atMiddle: (() -> Unit)? = null) {
                val center = basis.width * FOCUS_X
                val y = basis.height * FOCUS_Y
                val half = basis.width * .12f
                val slop = touchSlop()
                check(half > slop + 3)
                fun fingers(span: Float) = listOf(Finger(0, center - span, y), Finger(1, center + span, y))
                send(MotionEvent.ACTION_DOWN, fingers(half).take(1))
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), fingers(half))
                // Only the uninterrupted first segment belongs in the measured pinch window.
                val measuredEnd = if (atMiddle == null) PINCH_MOVE_COUNT - 1 else PINCH_MOVE_COUNT / 2
                repeat(PINCH_MOVE_COUNT) { step ->
                    SystemClock.sleep(16)
                    send(MotionEvent.ACTION_MOVE, fingers(half + slop + 3 + (half - slop - 3) * step / (PINCH_MOVE_COUNT - 1)),
                        movementBoundary = step == 0 || step == measuredEnd)
                    if (step == measuredEnd) atMiddle?.invoke()
                }
            }

            fun finishPinch(): Long {
                liftOtherFinger()
                return up()
            }

            private fun liftOtherFinger() {
                send(MotionEvent.ACTION_POINTER_UP, held)
                held = held.drop(1)
            }

            fun pan(continued: Boolean, hold: Boolean = false): Long {
                if (continued) liftOtherFinger() else send(MotionEvent.ACTION_DOWN,
                    listOf(Finger(0, basis.width * .72f, basis.height * .84f)))
                val finger = held.single()
                val end = finger.copy(x = finger.x - basis.width * PAN_X, y = finger.y - basis.height * PAN_Y)
                val distance = hypot(end.x - finger.x, end.y - finger.y)
                val first = maxOf(1f / PAN_MOVE_COUNT, (touchSlop() + 3) / distance)
                check(first < 1f)
                repeat(PAN_MOVE_COUNT) { step ->
                    SystemClock.sleep(18)
                    val progress = first + (1f - first) * step / (PAN_MOVE_COUNT - 1)
                    send(MotionEvent.ACTION_MOVE, listOf(finger.copy(x = finger.x + (end.x - finger.x) * progress,
                        y = finger.y + (end.y - finger.y) * progress)), movementBoundary = step == 0 || step == PAN_MOVE_COUNT - 1)
                }
                return if (hold) 0L else finishPan()
            }

            fun panThenReverse(atTurn: () -> Unit) {
                liftOtherFinger()
                val finger = held.single()
                // Keep the viewport inside the original 1× body after a centered 2× pinch.
                val forward = .21f * basis.height
                val backward = .10f * basis.height
                val turn = PAN_MOVE_COUNT / 2
                for (step in 1..PAN_MOVE_COUNT) {
                    val offset = if (step <= turn) forward * step / turn
                        else forward - backward * (step - turn) / (PAN_MOVE_COUNT - turn)
                    SystemClock.sleep(18)
                    send(MotionEvent.ACTION_MOVE, listOf(finger.copy(y = finger.y - offset)),
                        movementBoundary = step == 1 || step == PAN_MOVE_COUNT)
                    if (step == turn) atTurn()
                }
            }

            fun finishPan(): Long {
                val end = held.single()
                // Let pan velocity decay while the finger remains down. The timing
                // starts at UP and excludes the deliberate end-of-drag stationary tail.
                repeat(2) { SystemClock.sleep(65); send(MotionEvent.ACTION_MOVE, listOf(end)) }
                return up()
            }

            fun flickEvent(activity: ReaderTestActivity, action: Int, travelPx: Float) {
                val finger = Finger(0, basis.width * .52f, basis.height * .82f - travelPx)
                send(action, listOf(finger), owner = activity)
            }

            fun up(): Long = send(MotionEvent.ACTION_UP, held)

            fun cancelIfDown() {
                if (held.isNotEmpty()) send(MotionEvent.ACTION_CANCEL, held)
            }

            private fun send(action: Int, fingers: List<Finger>, movementBoundary: Boolean = false, owner: ReaderTestActivity? = null): Long {
                var dispatched = 0L
                val submittedNs = System.nanoTime()
                val dispatch: (ReaderTestActivity) -> Unit = { activity ->
                    val enteredNs = System.nanoTime()
                    val enteredCpuNs = Debug.threadCpuTimeNanos()
                    val masked = action and MotionEvent.ACTION_MASK
                    val now = SystemClock.uptimeMillis()
                    if (masked == MotionEvent.ACTION_DOWN) downTime = now
                    val location = IntArray(2).also(basis.view::getLocationInWindow)
                    val properties = fingers.map { finger -> MotionEvent.PointerProperties().apply {
                        id = finger.id; toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }.toTypedArray()
                    val coords = fingers.map { finger -> MotionEvent.PointerCoords().apply {
                        check(finger.x >= 0f && finger.x < basis.width && finger.y >= 0f && finger.y < basis.height)
                        x = location[0] + basis.headerX + finger.x
                        y = location[1] + basis.headerY + finger.y
                        pressure = 1f; size = 1f
                    } }.toTypedArray()
                    val event = MotionEvent.obtain(downTime, now, action, fingers.size, properties, coords,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    held = if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) emptyList() else fingers
                    var dispatchStartNs = 0L
                    var dispatchEndNs = 0L
                    var dispatchCpuStartNs = 0L
                    var dispatchCpuEndNs = 0L
                    try {
                        if (flickTracker != null) {
                            if (masked == MotionEvent.ACTION_DOWN) flickTracker.clear()
                            flickTracker.addMovement(event)
                        }
                        if (movementBoundary && frameMetrics != null) {
                            val at = System.nanoTime()
                            if (firstMovingNs == 0L) {
                                firstMovingNs = at
                                firstMovingEvent = events.length()
                            } else {
                                lastMovingNs = at
                                lastMovingEvent = events.length()
                            }
                        }
                        dispatched = SystemClock.elapsedRealtimeNanos()
                        val capture = if (masked == MotionEvent.ACTION_MOVE) bindTiming?.children else null
                        if (capture == null) {
                            dispatchStartNs = System.nanoTime()
                            dispatchCpuStartNs = Debug.threadCpuTimeNanos()
                            try {
                                check(activity.dispatchTouchEvent(event) || masked == MotionEvent.ACTION_CANCEL) {
                                    "Owned Activity rejected ${MotionEvent.actionToString(action)}"
                                }
                            } finally {
                                dispatchCpuEndNs = Debug.threadCpuTimeNanos()
                                dispatchEndNs = System.nanoTime()
                            }
                        } else {
                            dispatchStartNs = System.nanoTime()
                            dispatchCpuStartNs = Debug.threadCpuTimeNanos()
                            try {
                                check(capture.measure(2, dispatchStartNs) { activity.dispatchTouchEvent(event) }) {
                                    "Owned Activity rejected ${MotionEvent.actionToString(action)}"
                                }
                            } finally {
                                dispatchCpuEndNs = Debug.threadCpuTimeNanos()
                                dispatchEndNs = System.nanoTime()
                            }
                        }
                    } finally { event.recycle() }
                    events.put(JSONObject().put("action", MotionEvent.actionToString(action)).put("dispatchNs", dispatched)
                        .put("pointers", JSONArray(fingers.map { listOf(it.id, it.x, it.y) }))
                        .put("timingClock", "System.nanoTime").put("submittedNs", submittedNs)
                        .put("mainEnteredNs", enteredNs).put("mainEnteredCpuNs", enteredCpuNs)
                        .put("dispatchStartNs", dispatchStartNs).put("dispatchEndNs", dispatchEndNs)
                        .put("dispatchCpuStartNs", dispatchCpuStartNs).put("dispatchCpuEndNs", dispatchCpuEndNs)
                        .apply {
                            if (owner != null) put("eventUptimeMs", now).put("downUptimeMs", downTime)
                                .put("windowX", coords[0].x).put("windowY", coords[0].y)
                        })
                }
                if (owner == null) scenario.onActivity { dispatch(it) } else dispatch(owner)
                return dispatched
            }
        }
    }

    private data class Finger(val id: Int, val x: Float, val y: Float)

    private fun sha(file: File): String = file.inputStream().use { stream ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val PINCH_MOVE_COUNT = 18
        const val PAN_MOVE_COUNT = 13
        const val FOCUS_X = .43f
        const val FOCUS_Y = .64f
        const val PAN_X = .25f
        const val PAN_Y = .54f
    }
}
