package app.smallthingz.alldoc.ui

import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.FrameMetrics
import android.view.Window
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.ReaderTestActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Instrumentation-only measurements for one already admitted Activity window. */
internal class OwnedWindowFrameMetrics private constructor(
    private val window: Window,
    private val deadlineMs: Long,
    private val verifyOwner: () -> Unit,
    private val displayId: Int,
    private var initialRefreshRate: Float,
    private val worksheet: Boolean,
    private val pdfFling: Boolean = false,
    private val ordinaryTransition: Boolean = false,
    private val retainOrdinaryRows: Boolean = false,
) {
    data class MovementWindow(val name: String, val fromNs: Long, val untilNs: Long,
        val firstEventIndex: Int, val lastEventIndex: Int, val minInputGapNs: Long, val maxInputGapNs: Long)

    private val movementNames = if (pdfFling) listOf("fling", "return") else listOf("pinch", "pan")
    private val movementMeasurement = if (pdfFling) "owned-pdf-fling-window-frame-metrics"
        else "owned-worksheet-window-frame-metrics"
    private val worksheetReady = if (worksheet) CompletableFuture<Handler>() else null
    private val worker = object : HandlerThread("alldoc-owned-frame-metrics") {
        override fun onLooperPrepared() {
            worksheetReady?.complete(Handler(checkNotNull(Looper.myLooper())))
        }
    }
    private val capacity = if (worksheet) 1024 else 4096
    // Worksheet-only extension: keep PDF/ordinary observers and the legacy raw-row shape unchanged.
    private val worksheetPipeline = worksheet && !pdfFling
    private val stride = when {
        worksheetPipeline -> 19
        worksheet -> 15
        ordinaryTransition -> if (retainOrdinaryRows) 15 else 11
        else -> 9
    }
    private val samples = LongArray(capacity * stride)
    private val phases = ArrayList<Pair<String, Long>>(16)
    private var count = 0
    private var callbacksReceived = 0L
    private var capacityDrops = 0L
    private var reportDrops = 0L
    private var invalidDropCounts = 0L
    private var foreignWindowReports = 0L
    private var reportsAfterDeadline = 0L
    private var endedNanos = 0L
    private var finalRefreshRate = initialRefreshRate
    @Volatile private var worksheetClosing = false
    @Volatile private var detached = false
    private var registered = false  // Activity thread only.
    private val ordinaryDrain = if (retainOrdinaryRows) OrdinaryTransitionDrain() else null

    /** One FIFO barrier, not a quiet-period timer. Phase membership freezes before it is queued. */
    internal class OrdinaryTransitionDrain(private val clock: () -> Long = System::nanoTime) {
        var phaseEndNs = 0L; private set
        private val barrier = CompletableFuture<Long>()
        fun seal(endNs: Long, post: (Runnable) -> Boolean) {
            if (phaseEndNs != 0L) return
            require(endNs > 0L)
            phaseEndNs = endNs
            if (!post(Runnable { barrier.complete(clock()) }))
                barrier.completeExceptionally(IllegalStateException("Frame worker rejected drain barrier"))
        }
        fun await(timeoutMs: Long): Long {
            require(phaseEndNs > 0L && timeoutMs in 1L..750L)
            return barrier.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
        fun report(): JSONObject = JSONObject().put("phaseEndNs", phaseEndNs)
            .put("barrierReachedNs", if (barrier.isDone && !barrier.isCompletedExceptionally) barrier.getNow(0L) else JSONObject.NULL)
            .put("status", when { barrier.isCompletedExceptionally -> "failed"; barrier.isDone -> "drained"; else -> "pending" })
            .put("scope", "Callbacks queued ahead of one worker barrier; no guarantee for later RenderThread reports")
    }

    fun sealOrdinaryTransition() {
        check(Looper.myLooper() == Looper.getMainLooper() && ordinaryTransition && !detached)
        val drain = checkNotNull(ordinaryDrain)
        if (endedNanos == 0L) {
            verifyOwner()
            endedNanos = System.nanoTime()
            drain.seal(endedNanos) { Handler(worker.looper).post(it) }
        }
    }

    fun awaitOrdinaryTransitionDrain() {
        check(Looper.myLooper() != Looper.getMainLooper())
        val drain = ordinaryDrain ?: return
        if (drain.phaseEndNs == 0L) return // Failure before a qualified endpoint: normal detach owns cleanup.
        val remaining = minOf(remainingMs(), 750L)
        if (remaining <= 0L) throw TimeoutException("No time remains for frame-report drain")
        drain.await(remaining)
    }

    private fun remainingMs(): Long {
        val now = if (worksheet) SystemClock.uptimeMillis() else SystemClock.elapsedRealtime()
        return deadlineMs - now
    }

    private fun worksheetUnavailable(reason: String): JSONObject {
        val closed = !worker.isAlive
        val result = unavailableMovementReport(reason, movementMeasurement, movementNames)
            .put("workerClosed", closed).put("accountingAvailable", closed)
        return if (closed) worksheetAccounting(result) else result
    }

    private fun worksheetAccounting(report: JSONObject): JSONObject = report
        .put("callbacksReceived", callbacksReceived).put("samplesRetained", count)
        .put("capacity", capacity).put("frameworkReportDrops", reportDrops).put("capacityDrops", capacityDrops)
        .put("invalidDropCounts", invalidDropCounts).put("foreignWindowReports", foreignWindowReports)

    // Worker-owned admission, separated so full-buffer rejection can be tested without a live window callback.
    internal fun hasSampleCapacity(): Boolean = if (count == capacity) {
        capacityDrops++
        false
    } else true

    // The framework reuses FrameMetrics. Copy its scalar values during this callback;
    // never retain the object, sort, serialize, allocate a row, or write a file here.
    private val listener = Window.OnFrameMetricsAvailableListener { observedWindow, metrics, dropped ->
        val callbackStartNs = if (worksheet) System.nanoTime() else 0L
        val callbackCpuStartNs = if (worksheet) Debug.threadCpuTimeNanos() else 0L
        if (worksheet) callbacksReceived++
        if (observedWindow !== window) {
            foreignWindowReports++
        } else {
            if (dropped < 0) invalidDropCounts++ else reportDrops += dropped.toLong()
            if (remainingMs() <= 0) reportsAfterDeadline++
            if (hasSampleCapacity()) {
                val base = count * stride
                samples[base] = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
                samples[base + 1] = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                samples[base + 2] = metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME)
                samples[base + 3] = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
                samples[base + 4] = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
                samples[base + 5] = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                samples[base + 6] = metrics.getMetric(FrameMetrics.DRAW_DURATION)
                samples[base + 7] = metrics.getMetric(FrameMetrics.ANIMATION_DURATION)
                samples[base + 8] = metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
                if (worksheet || ordinaryTransition) {
                    samples[base + 9] = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
                    samples[base + 10] = dropped.toLong()
                }
                if (worksheetPipeline) {
                    samples[base + 15] = metrics.getMetric(FrameMetrics.SYNC_DURATION)
                    samples[base + 16] = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
                    samples[base + 17] = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
                    samples[base + 18] = gpuDuration(Build.VERSION.SDK_INT) { metrics.getMetric(FrameMetrics.GPU_DURATION) }
                }
                if (worksheet) {
                    samples[base + 11] = callbackStartNs
                    samples[base + 12] = callbackCpuStartNs
                    samples[base + 13] = Debug.threadCpuTimeNanos()
                    samples[base + 14] = System.nanoTime()
                }
                if (retainOrdinaryRows) {
                    samples[base + 11] = metrics.getMetric(FrameMetrics.SYNC_DURATION)
                    samples[base + 12] = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
                    samples[base + 13] = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
                    samples[base + 14] = gpuDuration(Build.VERSION.SDK_INT) { metrics.getMetric(FrameMetrics.GPU_DURATION) }
                }
                count++
            }
        }
    }

    /** Called on the Activity thread immediately before an owned interaction. */
    fun mark(name: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(!worksheet && !detached && remainingMs() > 0)
        verifyOwner()
        require(name.matches(Regex("[a-z][a-z0-9_-]{0,39}")))
        check(phases.size < 32) { "Frame phase bound exceeded" }
        phases += name to System.nanoTime()
    }

    /** Always remove the listener from this exact window, including failure cleanup. */
    fun detach() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (detached) return
        if (endedNanos == 0L) endedNanos = System.nanoTime()
        try {
            finalRefreshRate = window.decorView.display?.refreshRate ?: Float.NaN
        } finally {
            unregister()
        }
    }

    private fun unregister() {
        try {
            if (registered) window.removeOnFrameMetricsAvailableListener(listener)
        } finally {
            registered = false
            detached = true
            stopWorker()
        }
    }

    private fun stopWorker() {
        val ready = worksheetReady
        if (ready == null) worker.quitSafely() else ready.thenAccept { it.looper.quitSafely() }
    }

    private fun awaitWorksheetStep(result: CompletableFuture<*>, untilUptimeMs: Long) {
        val remaining = untilUptimeMs - SystemClock.uptimeMillis()
        if (remaining <= 0) throw TimeoutException("Worksheet frame observer deadline reached")
        result.get(remaining, TimeUnit.MILLISECONDS)
    }

    private fun scheduleWorksheetDetach(): CompletableFuture<Unit> {
        worksheetClosing = true
        val done = CompletableFuture<Unit>()
        if (!Handler(Looper.getMainLooper()).post {
                try { detach(); done.complete(Unit) }
                catch (failure: RuntimeException) { done.completeExceptionally(failure) }
            }) done.completeExceptionally(IllegalStateException("Cannot post worksheet observer removal"))
        return done
    }

    /** Instrumentation worker only, before Scenario.close and the original test deadline. */
    fun awaitReport(): JSONObject = awaitReport(null)

    fun awaitWorksheetReport(movementWindows: () -> List<MovementWindow>): JSONObject {
        check(!pdfFling)
        return awaitMovementReport(movementWindows)
    }

    fun awaitPdfFlingReport(movementWindows: () -> List<MovementWindow>): JSONObject {
        check(pdfFling)
        return awaitMovementReport(movementWindows)
    }

    private fun awaitMovementReport(movementWindows: () -> List<MovementWindow>): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        val detach = scheduleWorksheetDetach()
        try { awaitWorksheetStep(detach, minOf(deadlineMs, SystemClock.uptimeMillis() + WORKSHEET_HANDOFF_MS)) }
        catch (_: TimeoutException) {
            stopWorker()
            return worksheetUnavailable("detach-not-confirmed")
        } catch (_: ExecutionException) {
            stopWorker()
            return worksheetUnavailable("detach-failed")
        } catch (failure: InterruptedException) {
            stopWorker()
            throw failure
        }
        val movement = movementWindows()
        val phases = movement.map { it.name }
        check(worksheet && phases == movementNames.filter { it in phases })
        check(movement.all { it.fromNs > 0 && it.untilNs > it.fromNs && it.untilNs <= endedNanos } &&
            movement.zipWithNext().all { (first, next) -> first.untilNs <= next.fromNs })
        return awaitReport(movement)
    }

    private fun awaitReport(movement: List<MovementWindow>?): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(detached) { "Detach the exact window before collecting metrics" }
        val remaining = remainingMs()
        if (movement != null && remaining <= 0) return worksheetUnavailable("deadline-before-worker-join")
        check(remaining > 0) { "No time remains for frame worker closure" }
        worker.join(minOf(remaining, 750L))
        if (movement != null && worker.isAlive) return worksheetUnavailable("worker-drain-incomplete")
        check(!worker.isAlive) { "Frame worker did not close within the original deadline" }
        if (movement != null && remainingMs() <= 0) return worksheetUnavailable("deadline-after-worker-join")
        check(remainingMs() > 0)
        val groups = JSONArray()
        var attributed = 0
        var observedMovements = 0
        val ranges = movement?.map { Triple(it.name, it.fromNs, it.untilNs) } ?: phases.mapIndexed { phase, (name, from) ->
            Triple(name, from, phases.getOrNull(phase + 1)?.second ?: endedNanos)
        }
        ranges.forEach { (name, from, end) ->
            val indices = (0 until count).filter { samples[it * stride] in from until end }
            attributed += indices.size
            val ordinary = indices.filter { samples[it * stride + 2] == 0L }
            val deadlines = ordinary.filter { samples[it * stride + 1] >= 0L && samples[it * stride + 3] > 0L }
            val misses = deadlines.count { samples[it * stride + 1] >= samples[it * stride + 3] }
            val result = JSONObject().put("phase", name).put("fromMonotonicNs", from).put("untilMonotonicNs", end)
                .put("deliveredFrames", indices.size).put("ordinaryFrames", ordinary.size)
                .put("firstDrawFrames", indices.count { samples[it * stride + 2] == 1L })
                .put("unknownFirstDrawFrames", indices.count { samples[it * stride + 2] !in 0L..1L })
                .put("deadlineAvailableFrames", deadlines.size)
                .put("deadlineMisses", if ((movement != null || ordinaryTransition) && deadlines.isEmpty()) JSONObject.NULL else misses)
            for ((metric, offset) in listOf("total" to 1, "input" to 4, "layoutMeasure" to 5,
                "draw" to 6, "animation" to 7, "uiDelay" to 8)) {
                val values = ordinary.map { samples[it * stride + offset] }.filter { it >= 0L }.sorted()
                val stats = JSONObject().put("available", values.size).put("unavailable", ordinary.size - values.size)
                if (values.isNotEmpty()) {
                    fun percentile(percent: Int) = values[((values.size.toLong() * percent + 99) / 100 - 1).toInt()]
                    stats.put("p50Ns", percentile(50)).put("p95Ns", percentile(95))
                        .put("p99Ns", percentile(99)).put("maxNs", values.last())
                }
                result.put(metric, stats)
            }
            if (movement != null) {
                val phase = movement.single { it.name == name }
                val cadence = cadence(indices)
                val durationCount = result.getJSONObject("total").getInt("available")
                val deadlineStatus = when {
                    deadlines.isEmpty() -> "unavailable"
                    deadlines.size < ordinary.size -> "partial"
                    else -> "observed"
                }
                val status = when {
                    ordinary.isEmpty() -> "unavailable"
                    cadence.getString("status") != "observed" || durationCount < ordinary.size ||
                        result.getInt("unknownFirstDrawFrames") > 0 || Build.VERSION.SDK_INT >= 31 && deadlineStatus != "observed" -> "partial"
                    else -> "observed"
                }
                if (status == "observed") observedMovements++
                result.put("status", status).put("deadlineStatus", deadlineStatus).put("appVsyncCadence", cadence)
                    .put("firstMovingEventIndex", phase.firstEventIndex).put("lastMovingEventIndex", phase.lastEventIndex)
                    .put("minMovingInputDispatchGapNs", phase.minInputGapNs).put("maxMovingInputDispatchGapNs", phase.maxInputGapNs)
            }
            if (ordinaryTransition) result.put("appVsyncCadence", cadence(indices))
            groups.put(result)
        }
        val report = JSONObject().put("schema", 1)
            .put("measurement", if (movement == null) "owned-main-window-frame-metrics" else movementMeasurement)
            .put("qualification", "MEASUREMENTS_ONLY_NO_PERFORMANCE_PASS")
            .put("displayId", displayId).put("apiLevel", Build.VERSION.SDK_INT)
            .put("initialRefreshRateHz", initialRefreshRate.takeIf { it.isFinite() }?.toDouble() ?: JSONObject.NULL)
            .put("finalRefreshRateHz", finalRefreshRate.takeIf { it.isFinite() }?.toDouble() ?: JSONObject.NULL)
            .put("deliveredFrames", count).put("unattributedFrames", count - attributed)
            .put("capacity", capacity).put("capacityDrops", capacityDrops).put("frameworkReportDrops", reportDrops)
            .put("invalidDropCounts", invalidDropCounts).put("foreignWindowReports", foreignWindowReports)
            .put("reportsAfterDeadline", reportsAfterDeadline).put("workerClosed", true).put("phases", groups)
            .put("limits", "Only delivered reports for this window. Dialog windows, queued reports lost at detach, compositor presentation and event-to-photon latency are not measured. First-draw frames are counted separately. No fixed 60Hz assumption; deadline classification is unavailable before API31.")
        if (ordinaryTransition) report
            .put("phaseAttribution", "Intended vsync from actual owned action to observed fade endpoint")
            .put("dropCountScope", "owned window")
            .put("presentationTimestampKnown", false)
            .put("unobservedTailReportsPossible", true)
        if (retainOrdinaryRows) {
            appendRawRows(report, observerTimings = false)
            report.put("endpointQueueDrain", checkNotNull(ordinaryDrain).report())
        }
        if (movement != null) {
            val invalidIntendedVsyncs = (0 until count).count { samples[it * stride] <= 0L }
            val partial = observedMovements != 2 || invalidIntendedVsyncs != 0 || reportDrops != 0L ||
                capacityDrops != 0L || invalidDropCounts != 0L || foreignWindowReports != 0L || reportsAfterDeadline != 0L
            val phasesByName = (0 until groups.length()).associate { groups.getJSONObject(it).getString("phase") to groups.getJSONObject(it) }
            report.put("phases", JSONArray().apply {
                for (name in movementNames) put(phasesByName[name] ?: JSONObject().put("phase", name)
                    .put("status", "unavailable").put("reason", "movement-boundary-incomplete"))
            })
            worksheetAccounting(report).put("status", when {
                attributed == 0 -> "unavailable"
                partial -> "partial"
                else -> "observed"
            })
                .put("phaseClock", "System.nanoTime")
                .put("phaseAttribution", "intended-vsync in [first changing MOVE, last changing MOVE)")
                .put("invalidIntendedVsyncFrames", invalidIntendedVsyncs)
                .put("accountingAvailable", true)
                .put("dropCountScope", "owned-window")
                .put("phaseStatusScope", "delivered-samples-only")
                .put("presentationTimestampKnown", false)
                .put("unobservedTailReportsPossible", true)
            appendRawRows(report, observerTimings = true)
                .put("observerTimingScope", "retained callback body through scalar copy; excludes final stores/return; HandlerThread, not main")
        }
        return report
    }

    // Existing scalar samples, serialized only after the listener worker has joined.
    private fun appendRawRows(report: JSONObject, observerTimings: Boolean): JSONObject {
        val columns = mutableListOf("intendedVsyncNs", "totalNs", "firstDraw", "deadlineNs", "inputNs",
            "layoutMeasureNs", "drawNs", "animationNs", "uiDelayNs", "vsyncNs", "dropped")
        if (observerTimings) columns.addAll(listOf("observerStartNs", "observerCpuStartNs", "observerCpuEndNs", "observerEndNs"))
        if (retainOrdinaryRows) columns.addAll(listOf("syncNs", "commandIssueNs", "swapBuffersNs", "gpuNs"))
        report.put("rawColumns", JSONArray(columns)).put("rawRows", JSONArray().apply {
            repeat(count) { index -> put(JSONArray().apply { repeat(columns.size) { put(samples[index * stride + it]) } }) }
        })
        if (worksheetPipeline) report.put("pipelineTiming", JSONObject().put("schema", 1)
            .put("join", "Same row index as rawRows; same retained FrameMetrics callback")
            .put("units", "nanosecond durations; not timestamps; -1 means unavailable")
            .put("scope", "Delivered rendering pipeline durations; may overlap, not additive or physical presentation times")
            .put("columns", JSONArray(listOf("syncNs", "commandIssueNs", "swapBuffersNs", "gpuNs")))
            .put("rows", JSONArray().apply {
                repeat(count) { index -> put(JSONArray().apply { repeat(4) { put(samples[index * stride + 15 + it]) } }) }
            }))
        return report
    }

    private fun cadence(indices: List<Int>): JSONObject {
        // Do not bridge excluded frames, missing callbacks or invalid timestamps.
        var invalid = 0
        var nonIncreasing = 0
        var interruptedPairs = 0
        var highWater = 0L
        var previousVsync = 0L
        var previousIndex = -1
        val gaps = ArrayList<Long>()
        for (index in indices) {
            val base = index * stride
            val vsync = samples[base + 9]
            when {
                samples[base + 2] != 0L -> { previousVsync = 0L; continue }
                vsync <= 0L -> { invalid++; previousVsync = 0L; continue }
                vsync <= highWater -> { nonIncreasing++; previousVsync = 0L; continue }
            }
            if (previousVsync > 0L) {
                if (index == previousIndex + 1 && samples[base + 10] == 0L) gaps += vsync - previousVsync
                else interruptedPairs++
            }
            highWater = vsync
            previousVsync = vsync
            previousIndex = index
        }
        gaps.sort()
        val result = JSONObject().put("gapCount", gaps.size).put("invalidAppVsyncFrames", invalid)
            .put("nonIncreasingAppVsyncPairs", nonIncreasing).put("interruptedPairs", interruptedPairs)
            .put("status", when {
                gaps.isEmpty() -> "unavailable"
                invalid > 0 || nonIncreasing > 0 || interruptedPairs > 0 -> "partial"
                else -> "observed"
            })
        if (gaps.isNotEmpty()) result.put("p50Ns", gaps[(gaps.size - 1) / 2]).put("maxNs", gaps.last())
        return result
    }

    companion object {
        // Inline: the listener allocates no callback object and never queries GPU_DURATION below API31.
        internal inline fun gpuDuration(apiLevel: Int, read: () -> Long): Long =
            if (apiLevel >= 31) read() else -1L

        private const val WORKSHEET_HANDOFF_MS = 250L
        // Leave both original 8-second endpoint observation budgets and time to dispatch input.
        private const val ENDPOINT_RESERVE_MS = 18_000L

        fun unavailableWorksheetReport(reason: String): JSONObject =
            unavailableMovementReport(reason, "owned-worksheet-window-frame-metrics", listOf("pinch", "pan"))

        fun unavailablePdfFlingReport(reason: String): JSONObject =
            unavailableMovementReport(reason, "owned-pdf-fling-window-frame-metrics", listOf("fling", "return"))

        private fun unavailableMovementReport(reason: String, measurement: String, names: List<String>): JSONObject =
            JSONObject().put("schema", 1).put("measurement", measurement).put("status", "unavailable")
            .put("reason", reason).put("presentationTimestampKnown", false).put("accountingAvailable", false)
            .put("unobservedTailReportsPossible", true)
            .put("phases", JSONArray().apply {
                for (name in names) put(JSONObject().put("phase", name).put("status", "unavailable"))
            })

        fun attach(activity: MainActivity, verifyOwner: () -> Unit): OwnedWindowFrameMetrics {
            check(Looper.myLooper() == Looper.getMainLooper())
            verifyOwner()
            val deadline = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")).toLong()
            val remaining = deadline - SystemClock.elapsedRealtime()
            require(remaining in 1L..21_000L)
            val decor = activity.window.decorView
            check(decor.isAttachedToWindow && decor.hasWindowFocus() && decor.isHardwareAccelerated)
            val display = requireNotNull(decor.display)
            require(display.displayId > 0)
            val collector = OwnedWindowFrameMetrics(activity.window, deadline, verifyOwner, display.displayId, display.refreshRate, false)
            collector.worker.start()
            try { collector.register(Handler(collector.worker.looper)) }
            catch (failure: Throwable) { collector.stopWorker(); throw failure }
            return collector
        }

        fun attachOrdinaryTransition(activity: MainActivity, retainRawRows: Boolean = false): OwnedWindowFrameMetrics {
            check(Looper.myLooper() == Looper.getMainLooper())
            OrdinaryMainActivityScope.verify(activity)
            val window = activity.window
            val decor = window.decorView
            val token = checkNotNull(decor.windowToken)
            val display = requireNotNull(decor.display)
            check(display.displayId == Display.DEFAULT_DISPLAY &&
                decor.isAttachedToWindow && decor.hasWindowFocus() && decor.isHardwareAccelerated)
            val collector = OwnedWindowFrameMetrics(window, SystemClock.elapsedRealtime() + 15_000, {
                OrdinaryMainActivityScope.verify(activity)
                check(activity.window === window && window.decorView === decor &&
                    decor.windowToken === token && decor.display?.displayId == Display.DEFAULT_DISPLAY)
            }, display.displayId, display.refreshRate, false, ordinaryTransition = true,
                retainOrdinaryRows = retainRawRows)
            collector.worker.start()
            try { collector.register(Handler(collector.worker.looper)) }
            catch (failure: Throwable) { collector.stopWorker(); throw failure }
            return collector
        }

        fun attachWorksheet(activity: ReaderTestActivity, window: Window, deadlineUptimeMs: Long): OwnedWindowFrameMetrics =
            attachDefaultDisplayMovement(activity, window, deadlineUptimeMs, pdfFling = false)

        fun attachPdfFling(activity: ReaderTestActivity, window: Window, deadlineUptimeMs: Long): OwnedWindowFrameMetrics =
            attachDefaultDisplayMovement(activity, window, deadlineUptimeMs, pdfFling = true)

        private fun attachDefaultDisplayMovement(activity: ReaderTestActivity, window: Window, deadlineUptimeMs: Long,
            pdfFling: Boolean): OwnedWindowFrameMetrics {
            check(Looper.myLooper() != Looper.getMainLooper())
            val now = SystemClock.uptimeMillis()
            val until = minOf(now + WORKSHEET_HANDOFF_MS, deadlineUptimeMs - ENDPOINT_RESERVE_MS)
            if (until <= now) throw TimeoutException("Observer skipped to preserve endpoint budget")
            val collector = OwnedWindowFrameMetrics(window, deadlineUptimeMs, { activity.verifyTestDisplay() },
                Display.DEFAULT_DISPLAY, Float.NaN, true, pdfFling)
            val ready = checkNotNull(collector.worksheetReady)
            collector.worker.start()
            try {
                collector.awaitWorksheetStep(ready, until)
                val callback = checkNotNull(ready.getNow(null))
                val attached = CompletableFuture<Unit>()
                check(Handler(Looper.getMainLooper()).post {
                    try {
                        check(!collector.worksheetClosing && SystemClock.uptimeMillis() < until)
                        collector.verifyOwner()
                        val decor = window.decorView
                        check(activity.window === window && decor.isAttachedToWindow && decor.hasWindowFocus() &&
                            decor.isHardwareAccelerated && !activity.isFinishing)
                        val display = checkNotNull(decor.display)
                        check(display.displayId == Display.DEFAULT_DISPLAY)
                        collector.initialRefreshRate = display.refreshRate
                        collector.register(callback)
                        check(!collector.worksheetClosing && SystemClock.uptimeMillis() < until)
                        attached.complete(Unit)
                    } catch (failure: Exception) {
                        try { collector.detach() }
                        catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                        attached.completeExceptionally(failure)
                    }
                })
                collector.awaitWorksheetStep(attached, until)
            } catch (failure: Throwable) {
                try { collector.scheduleWorksheetDetach() }
                finally { collector.stopWorker() }
                throw failure
            }
            return collector
        }
    }

    private fun register(handler: Handler) {
        if (worksheet) registered = true // Android may throw after adding the observer to the View.
        window.addOnFrameMetricsAvailableListener(listener, handler)
        registered = true
    }
}
