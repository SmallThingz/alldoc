package app.smallthingz.alldoc.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest.FullscreenTransitionTiming
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import android.view.animation.Transformation
import app.smallthingz.alldoc.BuildConfig
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** Synthetic spans/queues and the real fade wrapper; no Activity, window, document or capture. */
@RunWith(AndroidJUnit4::class)
class FullscreenTransitionTimingContractTest {
    private class Clock {
        var wallNs = 0L
        var cpuNs = 0L
        var wallReads = 0
        var cpuReads = 0
        var failWall = false
        var failCpu = false
        val reads: Int get() = wallReads + cpuReads
        fun at(wall: Long) { wallNs = wall; cpuNs = wall / 10L }
        fun readWall(): Long { wallReads++; check(!failWall) { "wall clock failure" }; return wallNs }
        fun readCpu(): Long { cpuReads++; check(!failCpu) { "cpu clock failure" }; return cpuNs }
        fun observer() = FullscreenTransitionTiming(::readWall, ::readCpu)
    }

    // Synthetic bracket data only, never presented as a measured window or performance result.
    private fun frames() = JSONObject()
        .put("rawColumns", JSONArray(listOf("intendedVsyncNs", "vsyncNs", "dropped")))
        .put("rawRows", JSONArray().put(JSONArray(listOf(19_000L, 19_000L, 0L))))
        .put("phases", JSONArray().put(JSONObject().put("fromMonotonicNs", 1L).put("untilMonotonicNs", 20_000L)))
        .put("capacityDrops", 0).put("frameworkReportDrops", 0).put("invalidDropCounts", 0)
        .put("foreignWindowReports", 0).put("reportsAfterDeadline", 0)

    private fun visibility(clock: Clock, observer: FullscreenTransitionTiming) {
        clock.at(100L)
        val token = observer.begin("AllDoc.chrome.visibilityBind")
        assertEquals(0, token)
        clock.at(200L)
        observer.end(token)
    }

    @Test fun unownedUnknownAndSealedSpansDoNotReadClocks() {
        val clock = Clock(); val observer = clock.observer()
        assertEquals(-1, observer.begin("AllDoc.route.pages"))
        assertEquals(-1, observer.begin("unregistered"))
        assertEquals(0, clock.reads)
        visibility(clock, observer)
        clock.at(300L)
        val outer = observer.begin("AllDoc.route.occupiedRender")
        val beforeUnknown = clock.reads
        assertEquals(-1, observer.begin("AllDoc.sheet.controls"))
        assertEquals(beforeUnknown, clock.reads)
        clock.at(400L); observer.end(outer)
        observer.seal()
        val beforeSeal = clock.reads
        assertFalse(observer.isActive)
        assertEquals(-1, observer.begin("AllDoc.chrome.visibilityBind"))
        assertEquals(-1, observer.begin("AllDoc.route.notes"))
        assertEquals(beforeSeal, clock.reads)
        val report = observer.report(frames())
        assertEquals("observed", report.getString("status"))
        assertEquals(2, report.getJSONArray("spans").length())
        assertTrue(report.isNull("openSpanAtReport"))
        assertEquals(0, report.getInt("dropped"))
    }

    @Test fun nestedAndSiblingSpansKeepParentsAndInclusiveDurations() {
        val clock = Clock(); val observer = clock.observer()
        visibility(clock, observer)
        clock.at(300L); val outer = observer.begin("AllDoc.route.occupiedRender")
        clock.at(400L); val pages = observer.begin("AllDoc.route.pages")
        clock.at(500L); val selection = observer.begin("AllDoc.route.selectionProjection")
        clock.at(600L); observer.end(selection)
        clock.at(700L); observer.end(pages)
        clock.at(800L); val notes = observer.begin("AllDoc.route.notes")
        clock.at(900L); observer.end(notes)
        clock.at(1_000L); observer.end(outer)
        observer.seal()
        val report = observer.report(frames())
        assertEquals("observed", report.getString("status"))
        val spans = report.getJSONArray("spans")
        assertEquals(5, spans.length())
        assertTrue(spans.getJSONObject(0).isNull("parentSpanId"))
        assertTrue(spans.getJSONObject(outer).isNull("parentSpanId"))
        assertEquals(outer, spans.getJSONObject(pages).getInt("parentSpanId"))
        assertEquals(pages, spans.getJSONObject(selection).getInt("parentSpanId"))
        assertEquals(outer, spans.getJSONObject(notes).getInt("parentSpanId"))
        assertEquals(700L, spans.getJSONObject(outer).getLong("wallNs"))
        assertEquals(70L, spans.getJSONObject(outer).getLong("mainCpuNs"))
        assertEquals(300L, spans.getJSONObject(pages).getLong("wallNs"))
        assertEquals(30L, spans.getJSONObject(pages).getLong("mainCpuNs"))
        assertEquals(100L, spans.getJSONObject(selection).getLong("wallNs"))
        assertEquals(10L, spans.getJSONObject(selection).getLong("mainCpuNs"))
        assertEquals(100L, spans.getJSONObject(notes).getLong("wallNs"))
        assertEquals(10L, spans.getJSONObject(notes).getLong("mainCpuNs"))
        // The selection's10 CPU units are inside pages'30, not another direct child of outer.
        assertEquals(30L, spans.getJSONObject(outer).getLong("mainCpuNs") -
            spans.getJSONObject(pages).getLong("mainCpuNs") - spans.getJSONObject(notes).getLong("mainCpuNs"))
        assertTrue(report.isNull("openSpanAtReport"))
        assertEquals(0, report.getInt("invalidSpans"))
        assertEquals(0, report.getJSONArray("unlinkedSpanIds").length())
        assertFalse(report.getBoolean("observerCostCalibrated"))
    }

    @Test fun saturationDropsWithoutPushingAndEnclosingSpanStillCloses() {
        val clock = Clock(); val observer = clock.observer()
        visibility(clock, observer)
        clock.at(300L); val outer = observer.begin("AllDoc.route.occupiedRender")
        repeat(30) { index ->
            clock.at(400L + index * 20L)
            val child = observer.begin("AllDoc.route.pages")
            assertEquals(index + 2, child)
            clock.at(410L + index * 20L); observer.end(child)
        }
        val beforeDrop = clock.reads
        clock.at(1_000L)
        assertEquals(-1, observer.begin("AllDoc.route.notes"))
        assertEquals(beforeDrop, clock.reads)
        clock.at(1_100L); observer.end(outer)
        observer.seal()
        val report = observer.report(frames())
        assertEquals("partial", report.getString("status"))
        assertEquals(32, report.getInt("capacity"))
        assertEquals(1, report.getInt("dropped"))
        assertEquals(0, report.getInt("invalidSpans"))
        assertFalse(report.getBoolean("observerFailed"))
        assertTrue(report.isNull("openSpanAtReport"))
        val spans = report.getJSONArray("spans")
        assertEquals(32, spans.length())
        for (index in 2 until spans.length()) assertEquals(outer, spans.getJSONObject(index).getInt("parentSpanId"))
        assertEquals(800L, spans.getJSONObject(outer).getLong("wallNs"))
    }

    @Test fun outOfOrderEndLatchesFailureWithoutThrowingOrLosingParentCleanup() {
        val clock = Clock(); val observer = clock.observer()
        visibility(clock, observer)
        clock.at(300L); val outer = observer.begin("AllDoc.route.occupiedRender")
        clock.at(400L); val child = observer.begin("AllDoc.route.pages")
        observer.end(outer) // Deliberately mismatched; observation must fail, not the caller.
        assertFalse(observer.isActive)
        val beforeRejected = clock.reads
        assertEquals(-1, observer.begin("AllDoc.route.notes"))
        assertEquals(beforeRejected, clock.reads)
        clock.at(500L); observer.end(child)
        clock.at(600L); observer.end(outer)
        observer.seal()
        val report = observer.report(frames())
        assertEquals("partial", report.getString("status"))
        assertTrue(report.getBoolean("observerFailed"))
        assertEquals(0, report.getInt("invalidSpans"))
        assertTrue(report.isNull("openSpanAtReport"))
        assertEquals(3, report.getJSONArray("spans").length())
    }

    @Test fun eitherBeginClockFailureKeepsExistingParentAndCannotReportObserved() {
        for (wallFailure in listOf(true, false)) {
            val clock = Clock(); val observer = clock.observer()
            visibility(clock, observer)
            clock.at(300L); val outer = observer.begin("AllDoc.route.occupiedRender")
            clock.at(400L); clock.failWall = wallFailure; clock.failCpu = !wallFailure
            assertEquals(-1, observer.begin("AllDoc.route.pages"))
            assertFalse(observer.isActive)
            clock.failWall = false; clock.failCpu = false
            clock.at(500L); observer.end(outer)
            observer.seal()
            val report = observer.report(frames())
            assertEquals("partial", report.getString("status"))
            assertTrue(report.getBoolean("observerFailed"))
            assertEquals(1, report.getInt("invalidSpans"))
            assertTrue(report.isNull("openSpanAtReport"))
            assertEquals(2, report.getJSONArray("spans").length())
        }
    }

    @Test fun eitherEndClockFailurePreservesOriginalBodyExceptionAndReportsOpenSpan() {
        for (wallFailure in listOf(true, false)) {
            val clock = Clock(); val observer = clock.observer()
            visibility(clock, observer)
            clock.at(300L); val outer = observer.begin("AllDoc.route.occupiedRender")
            clock.at(400L); clock.failWall = wallFailure; clock.failCpu = !wallFailure
            val original = IllegalArgumentException("original body failure")
            val caught = assertThrows(IllegalArgumentException::class.java) {
                try { throw original } finally { observer.end(outer) }
            }
            assertSame(original, caught)
            assertFalse(observer.isActive)
            observer.seal()
            val report = observer.report(frames())
            assertEquals("partial", report.getString("status"))
            assertTrue(report.getBoolean("observerFailed"))
            assertEquals(1, report.getInt("invalidSpans"))
            assertEquals(outer, report.getInt("openSpanAtReport"))
            assertEquals(1, report.getJSONArray("spans").length())
        }
    }

    @Test fun visibilityHotCallsExcludeOnlyDirectChildrenAndRejectUnownedMeasurement() {
        val clock = Clock(); val observer = clock.observer()
        val names = listOf("palette", "actions", "fonts", "tabs", "find", "visibility", "occupied")
            .map { "AllDoc.chrome.$it" }
        for (name in names) assertEquals(-1, observer.begin(name))
        assertEquals(0, clock.reads)
        clock.at(100L); val outer = observer.begin("AllDoc.chrome.visibilityBind")
        for ((index, name) in names.withIndex()) {
            clock.at(200L + index * 100L); val child = observer.begin(name)
            if (name.endsWith("occupied")) {
                clock.at(810L); val projection = observer.begin("AllDoc.route.selectionProjection")
                clock.at(830L); observer.end(projection)
            }
            clock.at(250L + index * 100L); observer.end(child)
        }
        clock.at(1_000L); observer.end(outer)
        observer.seal()
        val spans = observer.report(frames()).getJSONArray("spans")
        assertEquals(9, spans.length())
        assertEquals(550L, spans.getJSONObject(outer).getLong("wallOutsideMeasuredChildrenNs"))
        assertEquals(55L, spans.getJSONObject(outer).getLong("cpuOutsideMeasuredChildrenNs"))
        val occupied = spans.getJSONObject(7)
        assertEquals(30L, occupied.getLong("wallOutsideMeasuredChildrenNs"))
        assertEquals(3L, occupied.getLong("cpuOutsideMeasuredChildrenNs"))
        val reads = clock.reads
        assertEquals(-1, observer.begin(names.first()))
        assertEquals(reads, clock.reads)
    }

    @Test fun fadeTimingRecordsEffectiveScaleAndDrawEndpointsButNotRetargetProbes() {
        assertTrue("This contract requires the explicitly diagnostic APK", BuildConfig.DEBUG && BuildConfig.READER_TIMING)
        val unobserved = ReaderChromeFadeAnimation(1f, false) { 1f }
        assertNull(unobserved.timing)
        var scale = 1f
        val owner = Clock().observer()
        val fade = withReaderUiObservation(owner) { ReaderChromeFadeAnimation(1f, false) { scale } }
        val timing = checkNotNull(fade.timing)
        assertEquals(0, timing.draws)
        fade.alphaForRetarget(1_000L)
        assertEquals(0, timing.draws)
        val transformation = Transformation()
        fade.getTransformation(1_000L, transformation)
        assertEquals(1, timing.draws)
        assertEquals(1_000L, timing.firstTimeMillis)
        assertTrue(timing.firstNs >= timing.targetNs)
        scale = .5f
        fade.alphaForRetarget(1_020L)
        assertEquals(1, timing.draws)
        fade.getTransformation(1_040L, transformation)
        scale = 0f
        assertFalse(fade.getTransformation(1_050L, transformation))
        assertEquals(3, timing.draws)
        assertEquals(2, timing.scaleChanges)
        assertEquals(1f, timing.targetScale, 0f)
        assertEquals(1f, timing.firstScale, 0f)
        assertEquals(0f, timing.lastScale, 0f)
        assertEquals(0f, timing.minScale, 0f)
        assertEquals(1f, timing.maxScale, 0f)
        assertEquals(1_050L, timing.endpointTimeMillis)
        assertTrue(timing.endpointNs >= timing.firstNs)
        assertEquals(0f, transformation.alpha, 0f)
        owner.seal()
        fade.getTransformation(1_060L, transformation)
        assertEquals(3, timing.draws)
        assertEquals(1_050L, timing.lastTimeMillis)
        assertEquals(1_060L, checkNotNull(fade.lastDraw).timeMillis)
    }

    @Test fun endpointDrainKeepsOriginalPhaseEndAndWaitsForEarlierQueuedCallbacks() {
        var clock = 200L
        val drain = OwnedWindowFrameMetrics.OrdinaryTransitionDrain { clock }
        val queue = java.util.ArrayDeque<Runnable>()
        val events = mutableListOf<String>()
        queue.add(Runnable { events.add("already-queued-frame") })
        drain.seal(100L) { queue.add(it) }
        drain.seal(900L) { error("Repeated sealing must not enqueue or stretch the phase") }
        assertEquals(100L, drain.phaseEndNs)
        assertEquals("pending", drain.report().getString("status"))
        assertEquals(2, queue.size)
        queue.removeFirst().run()
        assertEquals(listOf("already-queued-frame"), events)
        assertEquals("pending", drain.report().getString("status"))
        clock = 240L; queue.removeFirst().run()
        assertEquals(240L, drain.await(1L))
        assertEquals(100L, drain.phaseEndNs)
        assertEquals("drained", drain.report().getString("status"))
    }

    @Test fun rejectedAndUndeliveredDrainNeverClaimCompletion() {
        val rejected = OwnedWindowFrameMetrics.OrdinaryTransitionDrain { 200L }
        rejected.seal(100L) { false }
        val failure = assertThrows(ExecutionException::class.java) { rejected.await(1L) }
        assertTrue(failure.cause is IllegalStateException)
        assertEquals("failed", rejected.report().getString("status"))
        assertTrue(rejected.report().isNull("barrierReachedNs"))
        val pending = OwnedWindowFrameMetrics.OrdinaryTransitionDrain { 200L }
        pending.seal(100L) { true } // Accepted but deliberately never dispatched.
        assertThrows(TimeoutException::class.java) { pending.await(1L) }
        assertEquals("pending", pending.report().getString("status"))
        assertEquals(100L, pending.phaseEndNs)
    }

    @Test fun interruptedDrainStillDetachesAndJoinsPreservingPrimaryAndSuppressedFailures() {
        val wasInterrupted = Thread.interrupted()
        try {
            for (bodyFailed in listOf(false, true)) {
                val body = IllegalArgumentException("original test body")
                val interruption = InterruptedException("drain interrupted")
                val detach = IllegalStateException("owned detach failed")
                val report = IllegalStateException("worker join failed")
                val order = mutableListOf<String>()
                val caught = assertThrows(Throwable::class.java) {
                    try {
                        finishFullscreenObservation(
                            { order += "drain"; throw interruption },
                            { order += "detach"; throw detach },
                            { order += "report"; throw report },
                        )
                    } catch (cleanup: Throwable) {
                        if (bodyFailed) { body.addSuppressed(cleanup); throw body }
                        throw cleanup
                    }
                }
                assertTrue(Thread.interrupted()) // Restore interruption only after bounded cleanup has run.
                assertEquals(listOf("drain", "detach", "report"), order)
                assertSame(if (bodyFailed) body else interruption, caught)
                if (bodyFailed) assertSame(interruption, body.suppressed.single())
                assertEquals(listOf(detach, report), interruption.suppressed.toList())
            }
        } finally {
            Thread.interrupted()
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    @Test fun fadeReportDistinguishesImmediateMissingInvalidAndCompletedObservations() {
        assertEquals("inapplicable", fullscreenFadeTimingReport(false, null).getString("status"))
        assertEquals("unavailable", fullscreenFadeTimingReport(true, null).getString("status"))
        val absent = fullscreenFadeTimingReport(true, ReaderChromeFadeAnimation.Timing(1f, 100L))
        assertEquals("unavailable", absent.getString("status"))
        assertTrue(absent.isNull("firstTransformationMonotonicNs"))
        assertTrue(absent.isNull("firstAnimationTimeMillis"))
        assertTrue(absent.isNull("firstCompletedTransformationMonotonicNs"))
        val invalid = ReaderChromeFadeAnimation.Timing(Float.NaN, 100L)
        invalid.draw(10L, 200L, 1f, true)
        val partial = fullscreenFadeTimingReport(true, invalid)
        assertEquals("partial", partial.getString("status"))
        assertTrue(partial.isNull("targetScale"))
        assertTrue(partial.isNull("firstCompletedAnimationTimeMillis"))
        val reasons = partial.getJSONArray("reasons")
        assertEquals(setOf("no-completed-transformation-recorded", "invalid-duration-scale"),
            (0 until reasons.length()).map { reasons.getString(it) }.toSet())
        val complete = ReaderChromeFadeAnimation.Timing(.5f, 100L)
        complete.draw(10L, 200L, .5f, true)
        complete.draw(90L, 300L, .5f, false)
        val observed = fullscreenFadeTimingReport(true, complete)
        assertEquals("observed", observed.getString("status"))
        assertEquals(200L, observed.getLong("firstTransformationMonotonicNs"))
        assertEquals(300L, observed.getLong("firstCompletedTransformationMonotonicNs"))
        assertEquals(90L, observed.getLong("firstCompletedAnimationTimeMillis"))
    }
}
