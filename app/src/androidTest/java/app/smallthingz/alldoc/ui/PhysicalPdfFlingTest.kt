package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.PixelCopy
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.ReaderTiming
import app.smallthingz.alldoc.pdf.PdfColdStage
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One ungated fit-mode fling and reverse stroke in the owned reader window. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PhysicalPdfFlingTest {
    private val appearance = AppAppearance(AppTheme.DARK, paper = false, tint = false)
    private val settings = ThemeSettings(ReadingMode.ADAPTIVE, paper = false, tint = false)

    @Test(timeout = 55_000)
    fun fieldNotesAdaptiveFlingAndReturnReportsOwnedWindowFrames() = runCase(measureOpen = false)

    @Test(timeout = 55_000)
    fun fieldNotesAdaptiveOpenReportsFirstUsableCommittedPage() = runCase(measureOpen = true)

    /** Normal renderer measurement; native phase attribution remains a separate strict diagnostic case. */
    @Test(timeout = 55_000)
    fun fieldNotesNormalRendererAdaptiveOpenReportsFirstUsableCommittedPage() =
        runCase(measureOpen = true, diagnosticFirstBase = false)

    @Test(timeout = 55_000)
    fun fieldNotesStableTwoTimesHeldDragPublishesUncachedPixelsBeforeRelease() =
        runCase(measureOpen = false, heldDrag = true)

    @Test(timeout = 55_000)
    fun fieldNotesUncachedPageAppearsDuringPostUpCoast() = runCase(measureOpen = false, movingCoast = true)

    private fun runCase(measureOpen: Boolean, heldDrag: Boolean = false, diagnosticFirstBase: Boolean = true,
        movingCoast: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        assumeTrue("Supply a fresh PDF fling evidence nonce", nonce != null)
        require(requireNotNull(nonce).matches(Regex("[a-f0-9]{32}")))
        require(listOf("listener", "alldocDisplayId", "alldocHeadless").none(args::containsKey))
        checkOwnedPdfWindowFixtureAdmission()
        val elapsedBound = args.getString("alldocDeadlineElapsedMs")?.toLong()?.let {
            it - SystemClock.elapsedRealtime()
        } ?: 42_000L
        val deadline = SystemClock.uptimeMillis() + minOf(42_000L, elapsedBound)
        val directory = File(instrumentation.targetContext.cacheDir, "pdf-fling-$nonce")
        check(directory.mkdir()) { "Evidence nonce was already used" }
        val phases = JSONArray()
        val report = JSONObject().put("schema", if (measureOpen) 2 else 1).put("nonce", nonce).put("phases", phases)
            .put("fixture", "field-notes-48").put("status", "failed").put("presentationTimestampKnown", false)
            .put("clock", "System.nanoTime").put("endpoint", "observed correct settled PixelCopy upper bound")
            .put("frameMetrics", OwnedWindowFrameMetrics.unavailablePdfFlingReport("observer-not-started"))
        if (measureOpen) report.put("case", if (diagnosticFirstBase) "diagnostic-first-page" else "normal-renderer-first-page")
            .put("nativePhaseAttributionRequested", diagnosticFirstBase)
        if (heldDrag) report.put("case", "stable-2x-held-drag")
            .put("endpoint", "same initially uncached page committed and pixel-verified while touch remains held")
            .put("setup", "scoped saved reading state at zoom2; no injected motion/visible-page callbacks")
        if (movingCoast) report.put("case", "uncached-post-up-coast")
            .put("endpoint", "correct page-one marker copied and verified during the same moving coast")
        var failure: Throwable? = null
        try {
            val bytes = instrumentation.context.assets.open("pdf-performance/field-notes-48.pdf").use { it.readBytes() }
            check(bytes.size == 740_925 && sha(bytes) == SOURCE_SHA)
            report.put("sourceSha256", SOURCE_SHA).put("sourceBytes", bytes.size)
                .put("targetApkSha256", sha(File(instrumentation.targetContext.applicationInfo.sourceDir)))
                .put("testApkSha256", sha(File(instrumentation.context.applicationInfo.sourceDir)))
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "field-notes-48.pdf")
                check(source.createNewFile())
                source.writeBytes(bytes)
                if (heldDrag || movingCoast) fixture.store.open(SOURCE_SHA,
                    DocumentMetadata("Field notes", "application/pdf", bytes.size.toLong()),
                    DocumentState(viewport = ViewportState(zoom = 2f, centerX = .25f),
                        pageFraction = if (movingCoast) 0f else .15f, appearance = settings))
                fixture.store.saveCopySettings(CopySettings(enabled = false))
                AppAppearanceStore(fixture.context).writeAppearance(appearance)
                fixture.launch(width = 0)
                fixture.act { it.setAppearance(settings) }
                fixture.stateBarrier()
                var fixtureFailure: Throwable? = null
                try {
                    check(SystemClock.uptimeMillis() < deadline) { "No time remains for the owned window" }
                    launchReaderTestActivity().use { scenario ->
                        lateinit var activity: ReaderTestActivity
                        var route: NativeReaderDocumentRoute? = null
                        var binding: Job? = null
                        var bindFrame: Runnable? = null
                        var openingExercise: Exercise? = null
                        var mountedFailure: Throwable? = null
                        try {
                            scenario.onActivity { host ->
                                activity = host
                                host.verifyTestDisplay()
                                check(host.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                                check(host.window.decorView.display?.displayId == Display.DEFAULT_DISPLAY)
                                val reader = fixture.reader
                                val mounted = NativeReaderDocumentRoute(host, reader, {}, {}, {})
                                route = mounted
                                host.setContentView(mounted.view)
                                var pending = false
                                val bind = Runnable { pending = false; mounted.bind(true) }
                                bindFrame = bind
                                binding = host.lifecycleScope.launch {
                                    reader.changes.collect {
                                        if (!pending) {
                                            pending = true
                                            mounted.view.postOnAnimation(bind)
                                        }
                                    }
                                }
                                mounted.bind(true)
                                if (measureOpen) {
                                    val root = mounted.view as? ViewGroup
                                        ?: error("Mounted reader route root must be a ViewGroup")
                                    openingExercise = Exercise(scenario, activity, root, reader,
                                        deadline, directory, phases, report, measureOpen = true, diagnosticFirstBase = diagnosticFirstBase).also {
                                        it.beginOpenObservation()
                                    }
                                }
                                val uri = Uri.fromFile(source)
                                val openTiming = openingExercise?.markOpenDispatch()
                                if (openTiming == null) reader.open(uri, mimeHint = "application/pdf")
                                else reader.open(uri, mimeHint = "application/pdf", observation = openTiming)
                                openingExercise?.markOpenReturned()
                            }
                            val root = requireNotNull(route).view as? ViewGroup
                                ?: error("Mounted reader route root must be a ViewGroup")
                            val exercise = openingExercise ?: Exercise(scenario, activity, root, fixture.reader,
                                deadline, directory, phases, report)
                            exercise.run(heldDrag, movingCoast)
                        } catch (error: Throwable) { mountedFailure = error; throw error }
                        finally {
                            try {
                                scenario.onActivity {
                                    openingExercise?.closeOpenObservation()
                                    binding?.cancel()
                                    bindFrame?.let { route?.view?.removeCallbacks(it) }
                                    route?.dispose()
                                }
                            }
                            catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                        }
                    }
                } catch (error: Throwable) { fixtureFailure = error; throw error }
                finally {
                    try {
                        val after = sha(source)
                        report.put("sourceSha256After", after)
                        check(after == SOURCE_SHA && !fixture.store.copySettings().enabled)
                    } catch (verification: Throwable) { fixtureFailure?.addSuppressed(verification) ?: throw verification }
                }
            }
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("error", error.toString().take(1024))
            throw error
        } finally {
            try {
                val partial = File(directory, "report.json.part")
                partial.writeText(report.toString(2))
                check(partial.renameTo(File(directory, "report.json")))
            } catch (writeFailure: Throwable) { failure?.addSuppressed(writeFailure) ?: throw writeFailure }
        }
    }

    private inner class Exercise(
        val scenario: ActivityScenario<ReaderTestActivity>, val activity: ReaderTestActivity, val root: ViewGroup,
        val reader: ReaderModel, val deadline: Long, val directory: File, val phases: JSONArray, val report: JSONObject,
        val measureOpen: Boolean = false,
        val diagnosticFirstBase: Boolean = true,
    ) {
        private val window = activity.window
        private val palette = DocumentColors.palette(settings)
        // This test-only seam is also used by NativePageAnchorGestureTest to distinguish custom coast from RecyclerView idle.
        private val coasting = NativeReaderPages::class.java.getDeclaredField("coasting").apply { isAccessible = true }
        private var epoch = 0L
        private lateinit var pages: NativeReaderPages
        private lateinit var token: android.os.IBinder
        private var opening: OpenObservation? = null

        fun beginOpenObservation() {
            check(measureOpen && opening == null)
            check(reader.info == null && reader.documentHash == null && reader.pageImages.isEmpty())
            opening = OpenObservation().also { it.attach() }
        }
        fun markOpenDispatch() = requireNotNull(opening).start()
        fun markOpenReturned() = requireNotNull(opening).openReturned()
        fun closeOpenObservation() { opening?.close() }

        fun run(heldDrag: Boolean = false, movingCoast: Boolean = false) {
            await("source admission") { host ->
                check(host === activity && host.window === window)
                check(reader.error == null)
                if (!reader.readerVisible || reader.loading || reader.documentHash != SOURCE_SHA) return@await false
                check(reader.info?.pageCount == 48)
                epoch = reader.documentId
                reader.setTextMode(false, epoch)
                reader.setHorizontalPages(false, epoch)
                reader.setHideMargins(false, epoch)
                token = requireNotNull(root.windowToken)
                true
            }
            await("mounted page surface") {
                if (!root.isShown || !root.hasWindowFocus() || !root.isHardwareAccelerated) return@await false
                root.descendants.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown }
                    ?.let { pages = it; true } ?: false
            }
            if (movingCoast) {
                await("two-times coast start") { host ->
                    owner(host)
                    reader.viewport.zoom == 2f && reader.viewport.rotation == 0 && reader.pageImages[0] != null &&
                        pages.displayedPagePose(0) == reader.viewport && !baseRenderRunning() &&
                        !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates()
                }
                val start = endpoint("before-coast", expectedPage = 0, zoomedStart = true)
                check(start.decodedPage == 0)
                val capture = MovingCapture()
                try {
                    val leg = stroke("uncached-coast", 1, capture)
                    capture.finish(leg)
                } finally { capture.releaseEvidence() }
                return
            }
            if (heldDrag) { runHeldDrag(); return }
            val openCommit = opening?.awaitCommit()
            val start = endpoint("start", expectedPage = 0, openCommit = openCommit)
            report.put("viewportWidthPx", start.pane.width()).put("viewportHeightPx", start.pane.height())
            if (measureOpen) return // Opening has its own selector; do not repeat the existing fling workload.
            val legs = ArrayList<Stroke>(2)
            val observer = try { OwnedWindowFrameMetrics.attachPdfFling(activity, window, deadline) }
            catch (error: InterruptedException) { Thread.currentThread().interrupt(); throw error }
            catch (error: Exception) {
                report.put("frameMetrics", OwnedWindowFrameMetrics.unavailablePdfFlingReport("attach:${error.javaClass.simpleName}"))
                null
            }
            var exerciseFailure: Throwable? = null
            try {
                val forward = stroke("fling", 1).also { legs.add(it) }
                val advanced = endpoint("fling", stroke = forward)
                check(advanced.page > start.page) { "Forward fling did not advance the current page" }
                check(start.decodedPage != advanced.page && advanced.decodedPage != start.page) {
                    "The actual captures must reject one another as wrong-page controls"
                }
                report.put("capturedWrongPageRejected", true)
                val returned = stroke("return", -1).also { legs.add(it) }
                val back = endpoint("return", stroke = returned)
                check(back.page < advanced.page && back.page in start.visible) {
                    "The reverse stroke did not revisit a page visible at the start"
                }
                report.put("returnedToPageZero", back.page == 0)
            } catch (error: Throwable) { exerciseFailure = error; throw error }
            finally {
                if (observer != null) try {
                    val metrics = observer.awaitPdfFlingReport { legs.map(Stroke::movement) }
                    report.put("frameMetrics", metrics).put("coastMetrics", coastMetrics(metrics, legs))
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    report.put("frameMetrics", OwnedWindowFrameMetrics.unavailablePdfFlingReport("observer-interrupted"))
                    exerciseFailure?.addSuppressed(error) ?: throw error
                } catch (error: Exception) {
                    report.put("frameMetrics", OwnedWindowFrameMetrics.unavailablePdfFlingReport("close:${error.javaClass.simpleName}"))
                    exerciseFailure?.addSuppressed(error)
                }
            }
        }

        private var heldPointer = false
        private val gesture = NativeReaderPages::class.java.getDeclaredField("gesture").apply { isAccessible = true }
        private val modelMotion = ReaderModel::class.java.getDeclaredField("zoomAnimationStart").apply { isAccessible = true }

        private fun requireHeldOwner(host: ReaderTestActivity) {
            owner(host)
            check(heldPointer && gesture.getBoolean(pages) && !coasting.getBoolean(pages) &&
                modelMotion.get(reader) != null && reader.viewport.zoom == 2f && reader.viewport.rotation == 0) {
                "The held drag lost its actual pointer/view/model motion ownership"
            }
        }

        private fun baseRenderRunning(): Boolean {
            val task = ReaderModel::class.java.getDeclaredField("rendering").apply { isAccessible = true }.get(reader)
            return (task.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(task) as? Job)?.isActive == true
        }

        private fun runHeldDrag() {
            val evidence = JSONObject().put("status", "pending").put("targetPage", 1)
                .put("releaseNs", JSONObject.NULL).put("nativeCallCount", JSONObject.NULL)
            report.put("heldDrag", evidence)
            val main = Handler(Looper.getMainLooper())
            val enabled = AtomicBoolean(true)
            val moves = LongArray(MOVE_COUNT)
            var downTime = 0L
            var x = 0f
            var from = 0f
            var to = 0f
            var lastY = 0f
            var failure: Throwable? = null
            fun send(action: Int, y: Float) {
                owner(activity)
                val time = SystemClock.uptimeMillis()
                check(time < deadline)
                if (action == MotionEvent.ACTION_DOWN) downTime = time
                lastY = y
                val event = MotionEvent.obtain(downTime, time, action, x, y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { check(activity.dispatchTouchEvent(event)) { "Held drag did not own ${MotionEvent.actionToString(action)}" } }
                finally { event.recycle() }
            }
            try {
                await("restored two-times start") { host ->
                    owner(host)
                    reader.viewport.zoom == 2f && reader.viewport.rotation == 0 &&
                        reader.pageImages[0] != null && !baseRenderRunning() && pages.displayedPagePose(0) == reader.viewport &&
                        !pages.isLayoutRequested && !pages.hasPendingAdapterUpdates() && !coasting.getBoolean(pages)
                }
                postGestureStep(main, deadline, enabled) {
                    owner(activity)
                    check(!heldPointer && !gesture.getBoolean(pages) && modelMotion.get(reader) == null)
                    check(1 !in reader.pageImages) { "Target already cached; this gesture cannot qualify missing-base admission" }
                    val pane = windowBounds(pages)
                    val bounds = windowBounds(window.decorView)
                    check(pane.intersect(bounds))
                    val exposed = readerExposedPageIndexes(pane, (0 until pages.childCount).map { pages.getChildAt(it) }
                        .map { pages.getChildAdapterPosition(it) to windowBounds(it) }).filter { it >= 0 }
                    val demanded = ReaderModel::class.java.getDeclaredField("visiblePages").apply { isAccessible = true }
                        .get(reader) as IntRange
                    check(1 !in exposed && 1 !in demanded && reader.page != 1 && !baseRenderRunning()) {
                        "Target already exposed/demanded or base work active before the touch"
                    }
                    evidence.put("visibleBeforeDown", JSONArray(exposed)).put("baseRenderIdleBeforeDown", true)
                    x = pane.left + pane.width() * .5f
                    from = pane.top + pane.height() * .77f
                    to = pane.top + pane.height() * .12f
                    check(from - to > ViewConfiguration.get(pages.context).scaledTouchSlop * 4)
                    evidence.put("residentBeforeDown", JSONArray(reader.pageImages.keys.sorted()))
                        .put("missingBeforeDown", true).put("documentEpoch", epoch)
                        .put("sourceSha256", reader.documentHash).put("zoomBeforeDown", reader.viewport.zoom.toDouble())
                        .put("fromY", from.toDouble()).put("toY", to.toDouble()).put("x", x.toDouble())
                        .put("downNs", System.nanoTime())
                    heldPointer = true
                    send(MotionEvent.ACTION_DOWN, from)
                }
                for (i in moves.indices) {
                    Thread.sleep(16)
                    val y = from + (to - from) * (i + 1f) / MOVE_COUNT
                    postGestureStep(main, deadline, enabled) {
                        moves[i] = System.nanoTime()
                        send(MotionEvent.ACTION_MOVE, y)
                    }
                }
                evidence.put("movesNs", JSONArray(moves.toList())).put("lastMoveNs", moves.last())
                // Existing owned commit/PixelCopy oracle must succeed with the pointer STILL DOWN.
                val captured = endpoint("held-page1", expectedPage = 1, heldMotion = true)
                check(captured.page == 1 && captured.decodedPage == 1)
                postGestureStep(main, deadline, enabled) {
                    requireHeldOwner(activity)
                    evidence.put("verifiedBeforeReleaseNs", System.nanoTime())
                    val release = System.nanoTime()
                    send(MotionEvent.ACTION_UP, lastY)
                    heldPointer = false
                    evidence.put("releaseNs", release).put("releaseAction", "UP").put("status", "passed")
                }
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                enabled.set(false)
                try {
                    scenario.onActivity { host ->
                        if (heldPointer && host === activity && token === root.windowToken) {
                            try {
                                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, lastY, 0)
                                    .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                                try { host.dispatchTouchEvent(event) } finally { event.recycle() }
                                evidence.put("cleanupCancelNs", System.nanoTime())
                            } finally { heldPointer = false }
                        }
                    }
                } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }

        private fun owner(host: ReaderTestActivity) {
            host.verifyTestDisplay()
            check(host === activity && host.window === window && token === root.windowToken &&
                !host.isFinishing && !host.isDestroyed && pages.isAttachedToWindow && pages.isShown &&
                pages.windowToken === token && pages.rootView === window.decorView && pages.hasWindowFocus() &&
                root.rootView === window.decorView && root.isShown && root.hasWindowFocus() &&
                root.isHardwareAccelerated && reader.documentId == epoch && reader.documentHash == SOURCE_SHA && reader.error == null)
        }

        private fun await(label: String, ready: (ReaderTestActivity) -> Boolean) {
            val until = minOf(deadline, SystemClock.uptimeMillis() + 6_000)
            while (SystemClock.uptimeMillis() < until) {
                var done = false
                scenario.onActivity { it.verifyTestDisplay(); done = ready(it) }
                if (done) return
                Thread.sleep(20)
            }
            error("$label did not settle before the observation limit")
        }

        private fun stroke(label: String, direction: Int, capture: MovingCapture? = null): Stroke {
            val moves = LongArray(if (capture == null) MOVE_COUNT else 3)
            val settled = CompletableFuture<Coast>()
            val main = Handler(Looper.getMainLooper())
            val inputEnabled = AtomicBoolean(true)
            var upNs = 0L
            var coastPixels = 0
            var downTime = 0L
            var pressed = false
            var lastY = 0f
            var x = 0f
            var from = 0f
            var to = 0f
            var slop = 0
            var resident = emptyList<Int>()
            var strokeFailure: Throwable? = null
            val listener = object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (upNs != 0L && (capture == null || coasting.getBoolean(pages))) coastPixels += dy
                }
            }
            val watch = object : Runnable {
                override fun run() {
                    if (!inputEnabled.get() || SystemClock.uptimeMillis() >= deadline ||
                        pages.windowToken !== token || !pages.isAttachedToWindow || !pages.hasWindowFocus()) {
                        settled.completeExceptionally(IllegalStateException("Owned coast lost its window or deadline"))
                    } else if (coasting.getBoolean(pages) || pages.isLayoutRequested || pages.hasPendingAdapterUpdates()) {
                        pages.postOnAnimation(this)
                    } else settled.complete(Coast(System.nanoTime(), coastPixels))
                }
            }
            fun send(host: ReaderTestActivity, action: Int, y: Float, onDispatch: (Long) -> Unit = {}) {
                owner(host)
                val time = SystemClock.uptimeMillis()
                check(inputEnabled.get() && time < deadline)
                if (action == MotionEvent.ACTION_DOWN) downTime = time
                lastY = y
                val event = MotionEvent.obtain(downTime, time, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try {
                    check(inputEnabled.get() && SystemClock.uptimeMillis() < deadline)
                    onDispatch(System.nanoTime())
                    check(host.dispatchTouchEvent(event)) { "$label did not own ${MotionEvent.actionToString(action)}" }
                } finally { event.recycle() }
            }
            try {
                // ActivityScenario.onActivity waits for idle before scheduling off-main callers.
                // A gesture must instead contend for the real main queue, including while coast frames are posted.
                postGestureStep(main, deadline, inputEnabled) {
                    val host = activity
                    owner(host)
                    check(pages.canScrollVertically(direction) && !coasting.getBoolean(pages))
                    val at = IntArray(2).also(pages::getLocationInWindow)
                    val top = at[1] + pages.paddingTop
                    val height = pages.height - pages.paddingTop - pages.paddingBottom
                    slop = ViewConfiguration.get(pages.context).scaledTouchSlop
                    x = at[0] + pages.width * .5f
                    from = top + height * (if (direction > 0) .77f else .27f)
                    to = top + height * (if (direction > 0) .27f else .77f)
                    if (capture != null) {
                        val first = requireNotNull(pages.layoutManager?.findViewByPosition(0))
                        // Use the same physical exposure edge as requireAbsent, including
                        // rows drawn in padding (NativeReaderPages.clipToPadding is false).
                        val pane = windowBounds(pages).apply { check(intersect(windowBounds(window.decorView))) }
                        val firstBounds = windowBounds(first)
                        val runway = firstBounds.bottom - pane.bottom
                        to = from - minOf(height * .50f, runway * .85f)
                        capture.recordStrokePlan(pane, firstBounds, from, to, slop)
                        check(runway > 0) { "No positive physical runway before the coast target" }
                        capture.requireAbsent("down")
                    }
                    check(abs(from - to) > slop * 4)
                    resident = reader.pageImages.keys.sorted()
                    pages.addOnScrollListener(listener)
                    pressed = true
                    send(host, MotionEvent.ACTION_DOWN, from)
                }
                for (index in moves.indices) {
                    Thread.sleep(16)
                    val y = from + (to - from) * (index + 1f) / moves.size
                    postGestureStep(main, deadline, inputEnabled) {
                        send(activity, MotionEvent.ACTION_MOVE, y) { moves[index] = it }
                    }
                }
                postGestureStep(main, deadline, inputEnabled) {
                    capture?.requireAbsent("up")
                    send(activity, MotionEvent.ACTION_UP, to) { upNs = it }
                    pressed = false
                    check(coasting.getBoolean(pages)) { "$label did not start a fling" }
                    if (capture != null) {
                        coastPixels = 0
                        capture.start { coastPixels }
                    }
                    pages.postOnAnimation(watch)
                }
                val remaining = deadline - SystemClock.uptimeMillis()
                check(remaining > 0)
                val coast = settled.get(minOf(remaining, 4_000L), TimeUnit.MILLISECONDS)
                check(coast.pixels * direction > slop) { "$label had insufficient measured post-release travel" }
                val gaps = moves.asList().zipWithNext { a, b -> b - a }
                check(gaps.all { it > 0L })
                return Stroke(OwnedWindowFrameMetrics.MovementWindow(label, moves.first(), moves.last(), 1, moves.size,
                    gaps.min(), gaps.max()), moves, upNs, coast, resident)
            } catch (error: Throwable) { strokeFailure = error; throw error }
            finally {
                inputEnabled.set(false)
                try {
                    scenario.onActivity { host ->
                        try {
                            if (pressed && host === activity && token === root.windowToken) {
                                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, lastY, 0)
                                    .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                                try { host.dispatchTouchEvent(event) } finally { event.recycle() }
                            }
                        } finally {
                            capture?.detach()
                            pages.removeCallbacks(watch)
                            pages.removeOnScrollListener(listener)
                        }
                    }
                } catch (cleanup: Throwable) { strokeFailure?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }

        /** Sample natural commits only. A translated frame is discarded; no idle wait or forced draw. */
        private inner class MovingCapture : ViewTreeObserver.OnPreDrawListener {
            private val row = JSONObject().put("phase", "uncached-coast").put("status", "pending")
            private val main = Handler(Looper.getMainLooper())
            private lateinit var travel: () -> Int
            private var observer: ViewTreeObserver? = null
            private var commit: Runnable? = null
            private var copying = false
            private var attempts = 0
            private var probes = 0
            private var observerNs = 0L
            private var failure: Throwable? = null
            private var accepted: Bitmap? = null
            private var observedNs = 0L
            private var observedTravel = 0

            init { phases.put(row) }

            fun recordStrokePlan(pane: Rect, first: Rect, from: Float, to: Float, slop: Int) {
                row.put("strokePane", JSONArray(listOf(pane.left, pane.top, pane.right, pane.bottom)))
                    .put("strokeFirstBounds", JSONArray(listOf(first.left, first.top, first.right, first.bottom)))
                    .put("strokePaddingTop", pages.paddingTop).put("strokePaddingBottom", pages.paddingBottom)
                    .put("strokeFromY", from.toDouble()).put("strokeToY", to.toDouble()).put("strokeSlop", slop)
            }

            fun requireAbsent(stage: String) {
                owner(activity)
                val pane = windowBounds(pages).apply { check(intersect(windowBounds(window.decorView))) }
                val children = (0 until pages.childCount).map {
                    val child = pages.getChildAt(it)
                    pages.getChildAdapterPosition(child) to windowBounds(child)
                }
                val exposed = readerExposedPageIndexes(pane, children).filter { it >= 0 }
                val demand = ReaderModel::class.java.getDeclaredField("visiblePages").apply { isAccessible = true }
                    .get(reader) as IntRange
                // Retain the exact inputs even when this pre-release premise fails.
                // Evaluate the same predicate against these snapshots, without another read.
                val resident = reader.pageImages.keys.sorted()
                val currentPage = reader.page
                val renderRunning = baseRenderRunning()
                row.put("requireAbsentStage", stage)
                    .put(stage + "Pane", JSONArray(listOf(pane.left, pane.top, pane.right, pane.bottom)))
                    .put(stage + "ChildBounds", JSONArray(children.map { (index, bounds) ->
                        listOf(index, bounds.left, bounds.top, bounds.right, bounds.bottom)
                    }))
                    .put(stage + "Resident", JSONArray(resident))
                    .put(stage + "Visible", JSONArray(exposed))
                    .put(stage + "Demand", JSONArray(demand.toList()))
                    .put(stage + "CurrentPage", currentPage)
                    .put(stage + "BaseRenderRunning", renderRunning)
                    .put(stage + "CheckNs", System.nanoTime())
                check(1 !in exposed && 1 !in demand && 1 !in resident && currentPage == 0 && !renderRunning)
            }

            fun start(distance: () -> Int) {
                travel = distance
                observer = root.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            }

            private fun stamp(): Frame? {
                owner(activity)
                if (gesture.getBoolean(pages) || modelMotion.get(reader) == null || travel() <= 0 ||
                    SystemClock.uptimeMillis() >= deadline) return null
                return currentFrame(1, movingCoast = true)
            }

            private fun observe(block: () -> Unit) {
                val begin = System.nanoTime()
                try { block() } catch (error: Throwable) { failure = error }
                finally { observerNs += System.nanoTime() - begin }
            }

            override fun onPreDraw(): Boolean {
                val tree = observer ?: return true
                if (accepted != null || failure != null || copying || attempts >= 8 || probes >= 120) return true
                observe {
                    // A previous pre-draw may have been cancelled before submission.
                    commit?.let { if (!tree.unregisterFrameCommitCallback(it)) return@observe }
                    commit = null
                    probes++
                    val frame = stamp() ?: return@observe
                    val callback = Runnable {
                        commit = null
                        if (observer != null) observe {
                            if (stamp() == frame) copy(frame)
                        }
                    }
                    commit = callback
                    tree.registerFrameCommitCallback(callback)
                }
                return true
            }

            private fun copy(frame: Frame) {
                val bounds = frame.bounds
                check(!bounds.isEmpty && bounds.width().toLong() * bounds.height() <= 16_777_216)
                val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                val started = System.nanoTime()
                attempts++
                copying = true
                try {
                    PixelCopy.request(window, Rect(bounds), image, { status ->
                        copying = false
                        try {
                            if (observer != null) observe {
                                check(status == PixelCopy.SUCCESS) { "Coast PixelCopy status $status" }
                                if (stamp() == frame) {
                                    val ink = if (frame.applied) palette.foreground else Color.BLACK
                                    val paper = if (frame.applied) palette.background else Color.WHITE
                                    val code = decodeMarker(ink, paper) { slot, color -> matches(image, frame, frame.marker[slot], color) }
                                    check(code == 2) { "Target page 1 decoded as marker $code" }
                                    check(decodeMarker(ink, paper) { _, color -> closeColor(paper, color) } == null)
                                    observedNs = System.nanoTime()
                                    observedTravel = travel()
                                    row.put("copyRequestNs", started).put("verifiedNs", observedNs)
                                        .put("travelAtVerificationPx", observedTravel).put("decodedPage", code - 1)
                                        .put("baseTag", frame.baseTag).put("bitmapGeneration", frame.generation)
                                        .put("publicationEpoch", requireNotNull(frame.publicationEpoch))
                                        .put("childWindowXY", requireNotNull(frame.childOrigin).let { JSONArray(listOf(it.x, it.y)) })
                                        .put("markerWindowXY", JSONArray(frame.marker.map { listOf(it.x, it.y) }))
                                    accepted = image
                                }
                            }
                        } finally { if (accepted !== image) image.recycle() }
                    }, main)
                } catch (error: Throwable) { copying = false; image.recycle(); throw error }
            }

            fun detach() {
                observer?.let { tree ->
                    if (tree.isAlive) {
                        tree.removeOnPreDrawListener(this)
                        commit?.let(tree::unregisterFrameCommitCallback)
                    }
                }
                observer = null
                row.put("copyAttempts", attempts).put("preDrawProbes", probes).put("observerWallNs", observerNs)
            }

            fun finish(leg: Stroke) {
                failure?.let { throw it }
                val image = requireNotNull(accepted) { "No owned target capture before coast ended" }
                check(leg.upNs < observedNs && observedNs < leg.coast.settledNs && leg.coast.pixels > observedTravel)
                val png = File(directory, "uncached-coast.png")
                check(png.createNewFile())
                png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                row.put("upNs", leg.upNs).put("settledNs", leg.coast.settledNs)
                    .put("postUpTravelPx", leg.coast.pixels).put("movesNs", JSONArray(leg.moves.toList()))
                    .put("epoch", epoch).put("png", png.name).put("pngSha256", sha(png)).put("status", "passed")
            }

            fun releaseEvidence() { accepted?.recycle() }
        }

        private fun endpoint(label: String, expectedPage: Int? = null, stroke: Stroke? = null,
            openCommit: OpenCommit? = null, heldMotion: Boolean = false, zoomedStart: Boolean = false): Endpoint {
            val row = JSONObject().put("phase", label).put("status", "pending")
            phases.put(row)
            if (stroke != null) row.put("movesNs", JSONArray(stroke.moves.toList())).put("upNs", stroke.upNs)
                .put("settledNs", stroke.coast.settledNs).put("postReleaseTravelPx", stroke.coast.pixels)
                .put("residentBefore", JSONArray(stroke.resident))
            fun stamp(host: ReaderTestActivity): Frame? {
                owner(host)
                if (heldMotion) requireHeldOwner(host)
                return currentFrame(expectedPage, heldMotion = heldMotion, zoomedStart = zoomedStart)?.also { frame ->
                    if (openCommit != null) check(frame == openCommit.frame) {
                        "The opening commit no longer owns the captured page"
                    }
                    openCommit?.pdfBase?.let { sample ->
                        val bitmap = reader.pageImages[frame.page]?.bitmap
                        check(bitmap != null && sample.matches(bitmap)) {
                            "The capture no longer owns the exact sampled PDF bitmap"
                        }
                    }
                }
            }
            await("$label visible PDF frame") { stamp(it) != null }
            lateinit var frame: Frame
            val bitmap = copyOwnedCommittedReaderWindow(scenario, root, label, Frame::bounds,
                minOf(deadline, SystemClock.uptimeMillis() + 3_000)) { host ->
                stamp(host)?.also { frame = it }
            }
            val observedNs = System.nanoTime()
            try {
                val png = File(directory, "$label.png")
                check(png.createNewFile())
                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                row.put("page", frame.page).put("visible", JSONArray(frame.visible))
                    .put("adaptiveApplied", frame.applied).put("observedNs", observedNs)
                    .put("png", png.name).put("pngSha256", sha(png))
                val ink = if (frame.applied) palette.foreground else Color.BLACK
                val paper = if (frame.applied) palette.background else Color.WHITE
                val code = decodeMarker(ink, paper) { slot, expected -> matches(bitmap, frame, frame.marker[slot], expected) }
                check(code == frame.page + 1) { "$label did not show the mounted page ${frame.page}: marker=$code" }
                val decodedPage = requireNotNull(code) - 1
                check(decodeMarker(ink, paper) { _, expected -> closeColor(paper, expected) } == null) {
                    "Blank-paper control passed the marker oracle"
                }
                frame.panel?.let { check(matches(bitmap, frame, it.point, it.color)) { "$label authored panel color changed" } }
                if (expectedPage == 0) check(frame.applied && frame.panel != null) { "The starting route must show the Adaptive base and its authored panel" }
                if (heldMotion) scenario.onActivity { host ->
                    requireHeldOwner(host)
                    check(stamp(host) == frame) { "Held page ownership changed during PNG publication" }
                    row.put("heldFrameVerifiedNs", System.nanoTime()).put("baseTag", frame.baseTag)
                        .put("bitmapGeneration", frame.generation).put("zoom", frame.pose.zoom.toDouble())
                        .put("pointerStillDown", true)
                }
                row.put("status", "passed").put("decodedPage", decodedPage)
                    .put("panelProbed", frame.panel != null).put("blankRejected", true)
                if (stroke != null) row.put("upToObservedNs", observedNs - stroke.upNs)
                if (openCommit != null) requireNotNull(opening).acceptPixels(openCommit, observedNs)
                return Endpoint(frame.page, decodedPage, frame.visible, frame.pane)
            } finally { bitmap.recycle() }
        }

        /** Test-owned observation only; no global hook, session wrapper or alternate opening route. */
        private inner class OpenObservation : AutoCloseable {
            private val result = CompletableFuture<OpenCommit>()
            private val evidence = JSONObject().put("schema", 1).put("status", "not_started")
                .put("clock", "System.nanoTime").put("presentationTimestampKnown", false)
                .put("cacheStart", "fresh ReaderModel/source session; OS and process caches not cold")
                .put("conditioning", "asset read/write, source/APK hashes, settings and mounted route construction precede open dispatch")
                .put("endpoint", "first observed qualifying hardware commit joined to unchanged draw identity and correct PixelCopy")
                .put("nativeRenderCalls", JSONObject.NULL).put("cacheHitCount", JSONObject.NULL)
                .put("cacheMissCount", JSONObject.NULL).put("rasterDemandCount", JSONObject.NULL)
                .put("countAvailability", "No owned cumulative counter on ordinary async reader.open; PDF cold probe is synchronous/thread-local")
                .put("loadingObservation", "model flags sampled at pre-draw; not a complete placeholder visibility interval")
                .put("observerOverhead", "preDrawObserverWallNs covers callback bodies through close; other observer, PNG and PixelCopy costs are not subtracted")
            private lateinit var observer: ViewTreeObserver
            private var pending: Runnable? = null
            private var live = true
            private var startedNs = 0L
            private var openEpoch = Long.MIN_VALUE
            private var openToken: android.os.IBinder? = null
            private var preDraws = 0
            private var rejectedCandidates = 0
            private var observerWallNs = 0L
            private var firstLoadingNs = 0L
            private var firstPageLoadingNs = 0L
            private var firstMetadataNs = 0L
            private var timing: ReaderTiming.Open? = null
            private val preDraw = ViewTreeObserver.OnPreDrawListener {
                val entered = System.nanoTime()
                try {
                    if (live && startedNs != 0L && !result.isDone) {
                        preDraws++
                        if (reader.loading && firstLoadingNs == 0L) firstLoadingNs = entered
                        if (reader.pageLoading && firstPageLoadingNs == 0L) firstPageLoadingNs = entered
                        if (firstMetadataNs == 0L && reader.documentId == openEpoch &&
                            reader.documentHash == SOURCE_SHA && reader.info != null && reader.error == null)
                            firstMetadataNs = entered
                        val previous = pending
                        if (previous == null || observer.unregisterFrameCommitCallback(previous)) {
                            pending = null
                            candidate()?.let { before ->
                                lateinit var callback: Runnable
                                callback = Runnable {
                                    val committedNs = System.nanoTime()
                                    root.post {
                                        if (pending === callback) pending = null
                                        if (live && !result.isDone) try {
                                            check(reader.documentId == openEpoch && root.windowToken === openToken)
                                            owner(activity)
                                            val after = currentFrame(0)
                                            if (after == before) {
                                                val validatedNs = System.nanoTime()
                                                val display = requireNotNull(root.display)
                                                evidence.put("qualifyingPreDrawNs", entered)
                                                    .put("commitCallbackNs", committedNs)
                                                    .put("commitValidationNs", validatedNs)
                                                    .put("cacheAtCommitValidation", cacheSnapshot(before.visible))
                                                    .put("environmentAtCommitValidation", JSONObject()
                                                        .put("displayId", display.displayId)
                                                        .put("sdk", android.os.Build.VERSION.SDK_INT)
                                                        .put("refreshRateHz", display.refreshRate.toDouble())
                                                        .put("densityDpi", root.resources.configuration.densityDpi)
                                                        .put("fontScale", root.resources.configuration.fontScale.toDouble())
                                                        .put("orientation", root.resources.configuration.orientation)
                                                        .put("widthPx", before.pane.width()).put("heightPx", before.pane.height())
                                                        .put("captureWidthPx", before.bounds.width()).put("captureHeightPx", before.bounds.height()))
                                                    .put("documentEpoch", epoch).put("status", "committed_awaiting_pixels")
                                                val pdfBase = timing?.let { observation ->
                                                    reader.pageImages[0]?.bitmap?.let { observation.firstPdfBase(openEpoch, it) }
                                                }
                                                result.complete(OpenCommit(before, committedNs, validatedNs, pdfBase))
                                            } else if (SystemClock.uptimeMillis() < deadline) {
                                                // A replaced binding may otherwise become idle without another draw.
                                                rejectedCandidates++
                                                root.postInvalidateOnAnimation()
                                            } else {
                                                result.completeExceptionally(IllegalStateException("Opening observation deadline expired"))
                                            }
                                        } catch (error: Throwable) { result.completeExceptionally(error) }
                                    }
                                }
                                pending = callback
                                observer.registerFrameCommitCallback(callback)
                            }
                        }
                    }
                } catch (error: Throwable) { result.completeExceptionally(error) }
                finally { observerWallNs += System.nanoTime() - entered }
                true
            }

            fun attach() {
                report.put("openObservation", evidence)
                observer = root.viewTreeObserver
                observer.addOnPreDrawListener(preDraw)
            }

            fun start(): ReaderTiming.Open? {
                check(live && startedNs == 0L && reader.info == null && reader.pageImages.isEmpty())
                evidence.put("cacheAtDispatch", cacheSnapshot(emptyList()))
                val observation = ReaderTiming.observeOpen(reader.documentId + 1, SOURCE_SHA, captureFirstPdfBase = diagnosticFirstBase)
                timing = observation
                // Keep the actual opening call immediately after this primitive timestamp.
                startedNs = System.nanoTime()
                return observation
            }

            fun openReturned() {
                val returnedNs = System.nanoTime()
                check(startedNs > 0L && openEpoch == Long.MIN_VALUE)
                openEpoch = reader.documentId
                timing?.let { check(it.expectedEpoch == openEpoch) }
                evidence.put("openCallReturnNs", returnedNs)
            }

            private fun candidate(): Frame? {
                if (!root.isShown || !root.hasWindowFocus() || !root.isHardwareAccelerated ||
                    !reader.readerVisible || reader.loading || reader.documentHash != SOURCE_SHA ||
                    reader.info?.pageCount != 48) return null
                pages = root.descendants.filterIsInstance<NativeReaderPages>().singleOrNull { it.isShown } ?: return null
                check(reader.documentId == openEpoch) { "Opening document ownership changed" }
                epoch = openEpoch
                val currentToken = root.windowToken ?: return null
                if (openToken == null) openToken = currentToken
                check(currentToken === openToken) { "Opening window ownership changed" }
                token = currentToken
                owner(activity)
                // A ready binding is admitted before drawing, then the same frame must pass the full
                // completed CPU-draw predicate after its hardware commit and the existing pixel oracle.
                return currentFrame(0, requireCompletedDraw = false)
            }

            private fun cacheSnapshot(visible: List<Int>): JSONObject {
                val residents = reader.pageImages
                return JSONObject().put("residentPages", JSONArray(residents.keys.sorted()))
                    .put("residentBaseCount", residents.size)
                    .put("sumBaseBitmapAllocationBytes", residents.values.sumOf { it.bitmap.allocationByteCount.toLong() })
                    .put("visiblePages", JSONArray(visible)).put("visiblePageCount", visible.size)
                    .put("visibleResidentBaseCount", visible.count(residents::containsKey))
                    .put("visibleMissingBaseCount", visible.count { it !in residents })
                    .put("scope", "instantaneous main-thread published-state snapshot; not render calls, cache hits or uninterrupted residency")
            }

            fun awaitCommit(): OpenCommit = result.get(
                minOf(deadline - SystemClock.uptimeMillis(), 6_000L).coerceAtLeast(1), TimeUnit.MILLISECONDS)

            fun acceptPixels(commit: OpenCommit, pixelObservedNs: Long) {
                check(startedNs > 0L && commit.callbackNs >= startedNs &&
                    commit.validatedNs >= commit.callbackNs && pixelObservedNs >= commit.validatedNs)
                val metadataNs = timing?.let { observation ->
                    val model = requireNotNull(observation.snapshot(openEpoch)) { "Opening stage identity did not match" }
                    evidence.put("modelOpenStages", modelStageJson(model))
                    requireCompleteModelStages(model, commit)
                    requireNotNull(model.metadataPublishedNs)
                }
                evidence.put("openDispatchNs", startedNs).put("pixelObservedNs", pixelObservedNs)
                    .put("pixelValidationCompletedNs", System.nanoTime())
                    .put("openToCommitCallbackNs", commit.callbackNs - startedNs)
                    .put("openToCorrectPixelCopyUpperBoundNs", pixelObservedNs - startedNs)
                    .put("page", 0)
                // Serialize the already accepted frame after both latency endpoints were stamped.
                // Counterparts must match these values; never infer pose from a filename or viewport size.
                evidence.put("matchedOpenConditions", JSONObject().put("schema", 1)
                    .put("fingerprint", android.os.Build.FINGERPRINT)
                    .put("mode", "ADAPTIVE").put("appTheme", "DARK")
                    .put("paper", false).put("tint", false)
                    .put("page", commit.frame.page)
                    .put("visiblePages", JSONArray(commit.frame.visible))
                    .put("zoom", commit.frame.pose.zoom.toDouble())
                    .put("centerX", commit.frame.pose.centerX.toDouble())
                    .put("centerY", commit.frame.pose.centerY.toDouble())
                    .put("rotation", commit.frame.pose.rotation)
                    .put("pane", JSONArray(listOf(commit.frame.pane.left, commit.frame.pane.top,
                        commit.frame.pane.right, commit.frame.pane.bottom)))
                    .put("capture", JSONArray(listOf(commit.frame.bounds.left, commit.frame.bounds.top,
                        commit.frame.bounds.right, commit.frame.bounds.bottom)))
                    .put("pageGeometry", JSONObject()
                        .put("rotation", commit.frame.geometry.rotation)
                        .put("source", JSONArray(listOf(commit.frame.geometry.source.left.toDouble(),
                            commit.frame.geometry.source.top.toDouble(), commit.frame.geometry.source.right.toDouble(),
                            commit.frame.geometry.source.bottom.toDouble())))
                        .put("centerX", commit.frame.geometry.centerX.toDouble())
                        .put("centerY", commit.frame.geometry.centerY.toDouble())
                        .put("scale", commit.frame.geometry.scale.toDouble())
                        .put("fullHeight", commit.frame.geometry.fullHeight.toDouble())))
                if (!diagnosticFirstBase) {
                    check(metadataNs != null) { "Normal renderer measurement requires caller-side opening observations" }
                    check(commit.pdfBase == null) { "Normal renderer measurement unexpectedly enabled diagnostic raster probing" }
                    evidence.put("pdfFirstBase", JSONObject().put("schema", 1).put("status", "NOT_REQUESTED")
                        .put("reason", "Normal renderer measurement records caller stages and committed pixels, without native phase probes"))
                } else if (metadataNs != null) {
                    evidence.put("pdfFirstBase", JSONObject().put("schema", 1).put("status", "UNJOINED"))
                    val pdfBase = requireNotNull(commit.pdfBase) { "The committed page zero did not own the observed PDF raster" }
                    recordPdfFirstBase(pdfBase, metadataNs)
                }
                evidence.put("status", "accepted")
            }

            private fun recordPdfFirstBase(sample: ReaderTiming.Open.PdfBaseSample, metadataNs: Long) {
                val probe = sample.probe
                val preDrawNs = evidence.getLong("qualifyingPreDrawNs")
                check(sample.offMain && metadataNs <= sample.startNs && sample.startNs <= sample.endNs &&
                    sample.endNs <= preDrawNs)
                check(probe.page == 0 && probe.readerBaseCalls == 1 && probe.admitted && probe.completed)
                val stages = JSONObject()
                val readerBaseNs = sample.endNs - sample.startNs
                for (stage in PdfColdStage.entries) {
                    val expected = if (stage == PdfColdStage.DRAW_AUTHORED) 0 else 1
                    val elapsed = probe.elapsedNs(stage)
                    check(probe.attempts(stage) == expected && probe.completions(stage) == expected &&
                        (if (expected == 0) elapsed == null else elapsed != null && elapsed in 0..readerBaseNs)) {
                        "Unexpected page-zero cold stage ${stage.traceName}"
                    }
                    stages.put(stage.traceName, JSONObject().put("attempts", expected).put("completed", expected)
                        .put("elapsedNs", elapsed ?: JSONObject.NULL))
                }
                val native = requireNotNull(probe.nativePhases) { "Missing diagnostic PDF worker phase record" }
                val wait = requireNotNull(probe.waitParts)
                check(probe.nativeRecordsSeen == 1 && native.page == 0 && probe.waitRecords == 1 &&
                    wait.dispatchNs + wait.blockingWaitNs + wait.acceptanceNs <=
                    requireNotNull(probe.elapsedNs(PdfColdStage.WAIT_FOR_CHILD)))
                evidence.put("pdfFirstBase", JSONObject().put("schema", 1).put("status", "joined")
                    .put("page", probe.page).put("requestedWidth", probe.width).put("offMain", sample.offMain)
                    .put("callerClock", "System.nanoTime").put("workerClock", "Rust Instant durations only")
                    .put("startNs", sample.startNs).put("endNs", sample.endNs).put("readerBaseNs", readerBaseNs)
                    .put("metadataToBaseStartNs", sample.startNs - metadataNs)
                    .put("baseEndToQualifyingPreDrawNs", preDrawNs - sample.endNs)
                    .put("callerStages", stages)
                    .put("waitParts", JSONObject().put("dispatchNs", wait.dispatchNs)
                        .put("blockingWaitNs", wait.blockingWaitNs).put("acceptanceNs", wait.acceptanceNs))
                    .put("nativePhases", JSONObject().put("page", native.page).put("loadNs", native.loadNs)
                        .put("eligibilityNs", native.eligibilityNs).put("outputNs", native.outputNs)))
            }

            private fun requireCompleteModelStages(model: ReaderTiming.Open.Snapshot, commit: OpenCommit) {
                val complete = ReaderTiming.Open.Outcome.COMPLETE
                check(model.sourceMatched == true && model.outcome == complete && model.restoredStateAvailable != null)
                check(model.epochAcceptedNs <= evidence.getLong("openCallReturnNs"))
                val spans = model.spans.associateBy { it.phase }
                check(spans.size == ReaderTiming.Open.Phase.entries.size &&
                    spans.values.all { it.outcome == complete && requireNotNull(it.endNs) >= it.startNs })
                val prepare = spans.getValue(ReaderTiming.Open.Phase.PREPARE)
                val paginate = spans.getValue(ReaderTiming.Open.Phase.PAGINATE)
                val wait = spans.getValue(ReaderTiming.Open.Phase.RESTORE_WAIT)
                val restore = spans.getValue(ReaderTiming.Open.Phase.RESTORE)
                val ordered = listOf(startedNs, model.epochAcceptedNs, prepare.startNs, requireNotNull(prepare.endNs),
                    requireNotNull(model.sourceAdmittedNs), paginate.startNs, requireNotNull(paginate.endNs),
                    wait.startNs, restore.startNs, requireNotNull(restore.endNs), requireNotNull(wait.endNs),
                    requireNotNull(model.metadataPublishedNs), requireNotNull(model.finishedNs), firstMetadataNs,
                    evidence.getLong("qualifyingPreDrawNs"), commit.callbackNs)
                check(ordered.zipWithNext().all { (before, after) -> before <= after }) {
                    "Opening stages and owned window endpoints are out of order"
                }
                val source = model.sourceStages
                check(source.map { it.stage } == listOf(ReaderTiming.Stage.OPEN_STARTED, ReaderTiming.Stage.METADATA_READY,
                    ReaderTiming.Stage.SNAPSHOT_READY, ReaderTiming.Stage.ENGINE_STARTED, ReaderTiming.Stage.ENGINE_READY,
                    ReaderTiming.Stage.PREPARED))
                check(source.all { it.atNs in prepare.startNs..requireNotNull(prepare.endNs) } &&
                    source.zipWithNext().all { (before, after) -> before.atNs <= after.atNs })
                val engine = requireNotNull(model.pdfEngineSpans) { "The ordinary PDF open did not record engine detail" }
                check(engine.map { it.phase } == ReaderTiming.Open.PdfEnginePhase.entries)
                val engineStart = source.single { it.stage == ReaderTiming.Stage.ENGINE_STARTED }.atNs
                val engineReady = source.single { it.stage == ReaderTiming.Stage.ENGINE_READY }.atNs
                var previousEnd = engineStart
                for (step in engine) {
                    val end = requireNotNull(step.endNs)
                    check(step.outcome == complete && step.startNs >= previousEnd && end in step.startNs..engineReady) {
                        "PDF engine detail escaped its source engine interval or overlapped"
                    }
                    previousEnd = end
                }
            }

            private fun modelStageJson(model: ReaderTiming.Open.Snapshot): JSONObject =
                JSONObject().put("schema", 1).put("clock", "System.nanoTime").put("documentEpoch", model.documentEpoch)
                    .put("epochAcceptedNs", model.epochAcceptedNs)
                    .put("sourceAdmittedNs", model.sourceAdmittedNs ?: JSONObject.NULL)
                    .put("sourceMatched", model.sourceMatched ?: JSONObject.NULL)
                    .put("restoredStateAvailable", model.restoredStateAvailable ?: JSONObject.NULL)
                    .put("metadataPublishedNs", model.metadataPublishedNs ?: JSONObject.NULL)
                    .put("finishedNs", model.finishedNs ?: JSONObject.NULL)
                    .put("outcome", model.outcome?.name ?: "IN_PROGRESS")
                    .put("spans", JSONArray(model.spans.map {
                        JSONObject().put("phase", it.phase.name).put("startNs", it.startNs)
                            .put("endNs", it.endNs ?: JSONObject.NULL).put("outcome", it.outcome?.name ?: JSONObject.NULL)
                    }))
                    .put("sourceOrigin", if (model.sourceStages.isEmpty()) JSONObject.NULL else ReaderTiming.Origin.SOURCE.name)
                    .put("sourceStages", JSONArray(model.sourceStages.map {
                        JSONObject().put("stage", it.stage.name).put("atNs", it.atNs)
                    })).also { stages ->
                        model.pdfEngineSpans?.let { engine ->
                            stages.put("pdfEngineDetail", JSONObject().put("schema", 1).put("spans", JSONArray(engine.map {
                                JSONObject().put("phase", it.phase.name).put("startNs", it.startNs)
                                    .put("endNs", it.endNs ?: JSONObject.NULL).put("outcome", it.outcome?.name ?: JSONObject.NULL)
                            })))
                        }
                    }

            override fun close() {
                live = false
                if (::observer.isInitialized && observer.isAlive) {
                    observer.removeOnPreDrawListener(preDraw)
                    pending?.let(observer::unregisterFrameCommitCallback)
                }
                result.cancel(false)
                if (!evidence.has("modelOpenStages")) timing?.let { observation ->
                    val model = observation.snapshot(openEpoch)
                    if (model != null) evidence.put("modelOpenStages", modelStageJson(model))
                    else evidence.put("modelOpenStages", JSONObject().put("schema", 1).put("outcome", "UNJOINED"))
                }
                evidence.put("openDispatchNs", startedNs.takeIf { it != 0L } ?: JSONObject.NULL)
                    .put("observedPreDraws", preDraws).put("preDrawObserverWallNs", observerWallNs)
                    .put("rejectedCommitCandidates", rejectedCandidates)
                    .put("firstLoadingPreDrawNs", firstLoadingNs.takeIf { it != 0L } ?: JSONObject.NULL)
                    .put("firstPageLoadingPreDrawNs", firstPageLoadingNs.takeIf { it != 0L } ?: JSONObject.NULL)
                    .put("firstMetadataPreDrawNs", firstMetadataNs.takeIf { it != 0L } ?: JSONObject.NULL)
                    .put("observerClosed", true)
                if (evidence.optString("status") != "accepted") evidence.put("status", "partial_or_failed")
            }
        }

        private fun currentFrame(expectedPage: Int?, requireCompletedDraw: Boolean = true, heldMotion: Boolean = false,
            movingCoast: Boolean = false, zoomedStart: Boolean = false): Frame? {
            if (pages.isLayoutRequested || pages.hasPendingAdapterUpdates() || coasting.getBoolean(pages) != movingCoast ||
                reader.textMode || reader.horizontalPages || reader.hideMargins || reader.viewport.zoom != (if (heldMotion || movingCoast || zoomedStart) 2f else 1f) ||
                reader.viewport.rotation != 0 || reader.effectiveSettings != settings || reader.appAppearance != appearance) return null
            val index = if (heldMotion || movingCoast) requireNotNull(expectedPage) else reader.page
            if (index !in 0 until 48 || expectedPage != null && expectedPage != index) return null
            val child = pages.layoutManager?.findViewByPosition(index) ?: return null
            val image = reader.pageImages[index] ?: return null
            val geometry = pages.pageGeometry(index) ?: return null
            if (child.isLayoutRequested || image.bitmap.isRecycled || reader.pageDetails[index] != null ||
                !heldMotion && !movingCoast && !zoomedStart && pages.pageVisibleRegion(index) != null) return null
            var publicationEpoch: Long? = null
            if (requireCompletedDraw) {
                if (pages.displayedPageBitmap(index) !== image.bitmap || pages.displayedPagePose(index) != reader.viewport) return null
                val diagnostic = StringWriter().also { pages.dumpPageFrame("", PrintWriter(it)) }.toString()
                if (!diagnostic.startsWith("alldocPageFrame=")) return null
                val drawn = JSONObject(diagnostic.substringAfter('='))
                if (!readerVisibleDrawsCompleted(drawn, epoch, listOf(index))) return null
                val rows = drawn.getJSONArray("pages")
                val row = (0 until rows.length()).map(rows::getJSONObject).singleOrNull { it.getInt("page") == index } ?: return null
                val completed = row.getJSONObject("draw").getJSONObject("lastCompletedImageDraw")
                if (movingCoast) publicationEpoch = completed.getLong("publicationEpoch")
                val bitmap = completed.getJSONObject("base").getJSONObject("bitmap")
                val placed = completed.getJSONObject("geometry")
                if (completed.getJSONObject("base").getInt("wrapperTag") != System.identityHashCode(image) ||
                    bitmap.getInt("identityTag") != System.identityHashCode(image.bitmap) ||
                    bitmap.getInt("generationId") != image.bitmap.generationId || completed.optJSONObject("detail") != null ||
                    placed.getInt("rotation") != geometry.rotation || listOf(
                        "sourceLeft" to geometry.source.left, "sourceTop" to geometry.source.top,
                        "sourceRight" to geometry.source.right, "sourceBottom" to geometry.source.bottom,
                        "centerX" to geometry.centerX, "centerY" to geometry.centerY,
                        "scale" to geometry.scale, "fullHeight" to geometry.fullHeight,
                    ).any { (field, value) -> placed.getJSONObject(field).getInt("rawBits") != value.toRawBits() }) return null
            }
            val pane = windowBounds(pages)
            val bounds = windowBounds(window.decorView)
            val at = IntArray(2).also(child::getLocationInWindow)
            val exposed = Rect()
            if (!child.getLocalVisibleRect(exposed)) return null
            exposed.offset(at[0] - child.scrollX, at[1] - child.scrollY)
            val body = Rect(pane).apply { inset(0, (height() * .14f).roundToInt()) }
            val decorScreen = IntArray(2).also(window.decorView::getLocationOnScreen)
            val safe = Rect().also(window.decorView::getWindowVisibleDisplayFrame).apply {
                offset(bounds.left - decorScreen[0], bounds.top - decorScreen[1])
            }
            if (!exposed.intersect(body) || !exposed.intersect(bounds) || !exposed.intersect(safe)) return null
            fun point(x: Float, bottomY: Float): Point {
                val position = geometry.itemAt(x / 612f, (792f - bottomY) * geometry.fullHeight / 792f)
                return Point(at[0] + position.x.roundToInt(), at[1] + position.y.roundToInt())
            }
            val marker = MARKERS.firstNotNullOfOrNull { y ->
                val points = MARKER_X.map { x -> point(x, y + 4.5f) }
                points.takeIf { samples -> samples.all { exposed.contains(it.patch()) } }
            } ?: return null
            val variant = (index / 6) % 3
            val panel = when (index % 6) {
                0 -> Panel(point(242f + 324f * 18.5f / 288f, 231f + 180f * (1f - 18.5f / 160f)), TERRAIN[variant])
                3 -> Panel(point(151f + 390f * 209.5f / 240f, 173f + 465f * (1f - 31.5f / 286f)), Color.rgb(198, 198, 198))
                else -> null
            }?.takeIf { exposed.contains(it.point.patch()) }
            val applied = image.pdfSource?.applied == true
            if (expectedPage == 0 && (!applied || panel == null)) return null
            if (applied && image.pdfSource?.let { it.paper == (palette.background and 0xffffff) &&
                    it.ink == (palette.foreground and 0xffffff) } != true) return null
            val visible = readerExposedPageIndexes(pane, (0 until pages.childCount).map { pages.getChildAt(it) }
                .map { pages.getChildAdapterPosition(it) to windowBounds(it) }).filter { it >= 0 }
            if (index !in visible) return null
            return Frame(index, child, bounds, pane, geometry, reader.viewport, System.identityHashCode(image),
                image.bitmap.generationId, applied, marker, panel, visible, publicationEpoch,
                if (movingCoast) Point(at[0], at[1]) else null)
        }
    }

    private data class OpenCommit(val frame: Frame, val callbackNs: Long, val validatedNs: Long,
        val pdfBase: ReaderTiming.Open.PdfBaseSample?)
    private data class Coast(val settledNs: Long, val pixels: Int)
    private data class Stroke(val movement: OwnedWindowFrameMetrics.MovementWindow, val moves: LongArray,
        val upNs: Long, val coast: Coast, val resident: List<Int>)
    private data class Point(val x: Int, val y: Int) { fun patch() = Rect(x - 1, y - 1, x + 2, y + 2) }
    private data class Panel(val point: Point, val color: Int)
    private data class Endpoint(val page: Int, val decodedPage: Int, val visible: List<Int>, val pane: Rect)
    private data class Frame(val page: Int, val child: View, val bounds: Rect, val pane: Rect,
        val geometry: NativePageGeometry, val pose: ViewportState, val baseTag: Int, val generation: Int, val applied: Boolean,
        val marker: List<Point>, val panel: Panel?, val visible: List<Int>,
        val publicationEpoch: Long?, val childOrigin: Point?)

    private fun postGestureStep(main: Handler, deadline: Long, inputEnabled: AtomicBoolean, step: () -> Unit) {
        check(Looper.myLooper() != main.looper)
        val result = CompletableFuture<Unit>()
        val posted = Runnable {
            if (!inputEnabled.get() || result.isDone) return@Runnable
            try {
                check(SystemClock.uptimeMillis() < deadline) { "Gesture dispatch deadline reached" }
                step()
                result.complete(Unit)
            } catch (failure: Throwable) { result.completeExceptionally(failure) }
        }
        check(main.post(posted)) { "Owned main looper rejected gesture dispatch" }
        try {
            val remaining = deadline - SystemClock.uptimeMillis()
            check(remaining > 0) { "No time remains for gesture dispatch" }
            result.get(remaining, TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) { throw failure.cause ?: failure }
        catch (failure: Throwable) { inputEnabled.set(false); throw failure }
        finally { result.cancel(false); main.removeCallbacks(posted) }
    }

    private fun coastMetrics(metrics: JSONObject, strokes: List<Stroke>): JSONArray = JSONArray().apply {
        val raw = metrics.optJSONArray("rawRows")
        val deadlineSupported = metrics.optInt("apiLevel") >= 31
        val windowIssues = listOf("frameworkReportDrops", "capacityDrops", "invalidDropCounts", "foreignWindowReports",
            "reportsAfterDeadline", "invalidIntendedVsyncFrames").any { metrics.optLong(it, -1L) != 0L }
        for (stroke in strokes) {
            val delivered = if (raw == null) emptyList() else (0 until raw.length()).map(raw::getJSONArray).filter {
                it.getLong(0) in stroke.upNs until stroke.coast.settledNs
            }
            val ordinary = delivered.filter { it.getLong(2) == 0L }
            val unknownFirstDraw = delivered.count { it.getLong(2) !in 0L..1L }
            val validTotals = ordinary.filter { it.getLong(1) >= 0L }
            val durations = validTotals.map { it.getLong(1) }.sorted()
            val withDeadline = if (deadlineSupported) validTotals.filter { it.getLong(3) > 0L } else emptyList()
            val deadlineStatus = when {
                !deadlineSupported -> "unavailable"
                withDeadline.isEmpty() -> "unavailable"
                withDeadline.size != ordinary.size || unknownFirstDraw != 0 -> "partial"
                else -> "observed"
            }
            val result = JSONObject().put("phase", stroke.movement.name).put("fromNs", stroke.upNs)
                .put("untilNs", stroke.coast.settledNs).put("deliveredFrames", delivered.size)
                .put("ordinaryFrames", ordinary.size).put("firstDrawFrames", delivered.count { it.getLong(2) == 1L })
                .put("unknownFirstDrawFrames", unknownFirstDraw).put("validTotalFrames", validTotals.size)
                .put("dropCountScope", "owned-window").put("windowReportQualityIssues", windowIssues)
                .put("unobservedTailReportsPossible", metrics.optBoolean("unobservedTailReportsPossible", true))
                .put("status", when {
                    durations.isEmpty() -> "unavailable"
                    windowIssues || unknownFirstDraw != 0 || validTotals.size != ordinary.size ||
                        deadlineSupported && deadlineStatus != "observed" -> "partial"
                    else -> "observed"
                })
                .put("deadlineSupported", deadlineSupported).put("deadlineStatus", deadlineStatus)
                .put("deadlineFrames", withDeadline.size).put("deadlineMisses", if (withDeadline.isEmpty()) JSONObject.NULL
                    else withDeadline.count { it.getLong(1) >= it.getLong(3) })
            if (durations.isNotEmpty()) result.put("p50Ns", durations[(durations.size - 1) / 2])
                .put("p95Ns", durations[(durations.size * 95 + 99) / 100 - 1])
            put(result)
        }
    }

    private fun decodeMarker(ink: Int, paper: Int, matches: (Int, Int) -> Boolean): Int? {
        if (!matches(0, ink) || !matches(7, ink) || !matches(8, paper)) return null
        var code = 0
        for (bit in 0..5) {
            val isInk = matches(bit + 1, ink)
            val isPaper = matches(bit + 1, paper)
            if (isInk == isPaper) return null
            if (isInk) code = code or (1 shl bit)
        }
        return code.takeIf { it in 1..48 }
    }

    private fun matches(bitmap: Bitmap, frame: Frame, center: Point, color: Int): Boolean {
        val patch = center.patch().apply { offset(-frame.bounds.left, -frame.bounds.top) }
        return (patch.top until patch.bottom).all { y ->
            (patch.left until patch.right).all { x -> closeColor(bitmap.getPixel(x, y), color) }
        }
    }

    private fun closeColor(actual: Int, expected: Int): Boolean = Color.alpha(actual) == 255 &&
        abs(Color.red(actual) - Color.red(expected)) <= 2 && abs(Color.green(actual) - Color.green(expected)) <= 2 &&
        abs(Color.blue(actual) - Color.blue(expected)) <= 2

    private fun windowBounds(view: View): Rect {
        val at = IntArray(2).also(view::getLocationInWindow)
        return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun sha(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val SOURCE_SHA = "ad744891cde099cf7dc6c1091dee6cdc12f98db777a21691ea29e7d8527feda9"
        const val MOVE_COUNT = 9
        val MARKERS = listOf(708f, 535f, 362f, 189f)
        val MARKER_X = listOf(39f, 49f, 59f, 69f, 79f, 89f, 99f, 109f, 118f)
        val TERRAIN = listOf(Color.rgb(187, 70, 39), Color.rgb(35, 116, 146), Color.rgb(123, 84, 136))
    }
}
