package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

/** Synthetic commit delivery only: no animation setting, Activity, real pixels or runtime credit. */
class FullscreenCommittedMotionCaptureTest {
    private class Frames {
        val callbacks = mutableListOf<Runnable>()
        val requests = mutableListOf<Pair<Long, Float>>()
        val errors = mutableListOf<Throwable>()
        var time = 0L
        var alpha = 1f
        var inCommit = false
        var samples = 0
        val gate = FullscreenCommitSampler<Float>(
            register = { callbacks.add(it); Unit },
            unregister = { callbacks.remove(it); Unit },
            sample = {
                assertTrue("Sampling must occur at commit, not pre-draw", inCommit)
                samples++
                alpha.takeIf { it > .1f && it < .9f }
            },
            request = {
                assertTrue("Copy must be submitted inside the qualifying commit", inCommit)
                requests.add(time to it)
            },
            failed = { errors.add(it); Unit },
        )
        fun commit(at: Long, value: Float) {
            time = at; alpha = value
            val callback = callbacks.removeAt(0)
            inCommit = true
            try { callback.run() } finally { inCommit = false }
        }
    }

    @Test fun oneInteriorFrameOfShortHideAndShowIsUsedWithoutAnotherFrameOrPostedTurn() {
        for (shown in listOf(false, true)) {
            val frames = Frames()
            frames.alpha = if (shown) 0f else 1f
            frames.gate.beforeDraw()
            assertEquals(0, frames.samples)
            frames.commit(0L, frames.alpha) // First actual frame still has the start endpoint.
            frames.gate.beforeDraw()
            assertEquals(1, frames.samples) // Previous draw is still an endpoint; it must not gate registration.
            frames.commit(16L, .5f) // The ONLY synthetic interior frame.
            assertEquals(listOf(16L to .5f), frames.requests) // Must already have submitted, before next turn.
            frames.alpha = if (shown) 1f else 0f; frames.time = 32L
            frames.gate.beforeDraw()
            assertTrue(frames.callbacks.isEmpty())
            assertEquals(1, frames.requests.size)
            assertTrue(frames.errors.isEmpty())
        }
    }

    @Test fun staleInteriorBeforeDrawCannotQualifyAnEndpointCommit() {
        val frames = Frames(); frames.alpha = .5f
        frames.gate.beforeDraw()
        frames.commit(32L, 0f)
        assertTrue(frames.requests.isEmpty())
        frames.gate.close()
    }

    @Test fun endpointOnlyFramesNeverPretendToCaptureAnIntermediateImage() {
        val frames = Frames()
        for ((i, alpha) in listOf(1f, 1f, 0f, 0f).withIndex()) {
            frames.gate.beforeDraw(); frames.commit(i * 16L, alpha)
        }
        assertEquals(4, frames.samples)
        assertTrue(frames.requests.isEmpty())
        frames.gate.close()
    }

    @Test fun onlyOneCommitIsPendingAndOnlyOneCopyCanBeRequested() {
        val frames = Frames()
        repeat(3) { frames.gate.beforeDraw() }
        assertEquals(1, frames.callbacks.size)
        val duplicate = frames.callbacks.single()
        frames.commit(16L, .5f)
        duplicate.run() // Late duplicate delivery cannot sample or issue a second request.
        frames.gate.beforeDraw()
        assertEquals(1, frames.samples); assertEquals(1, frames.requests.size)
        assertTrue(frames.callbacks.isEmpty())
    }

    @Test fun closeUnregistersAndIgnoresAlreadyQueuedDelivery() {
        val frames = Frames(); frames.gate.beforeDraw()
        val late = frames.callbacks.single()
        frames.gate.close()
        assertTrue(frames.callbacks.isEmpty())
        late.run(); frames.gate.beforeDraw()
        assertEquals(0, frames.samples); assertTrue(frames.requests.isEmpty())
    }

    @Test fun sampleAndCopyErrorsAreTerminalWithoutRetry() {
        for (failSample in listOf(true, false)) {
            val callbacks = mutableListOf<Runnable>()
            var requests = 0
            val expected = IllegalStateException("synthetic failure")
            val errors = mutableListOf<Throwable>()
            val gate = FullscreenCommitSampler<Float>(
                register = { callbacks.add(it); Unit }, unregister = { callbacks.remove(it); Unit },
                sample = { if (failSample) throw expected else .5f },
                request = { requests++; throw expected }, failed = { errors.add(it); Unit })
            gate.beforeDraw(); callbacks.removeAt(0).run(); gate.beforeDraw()
            assertTrue(callbacks.isEmpty()); assertEquals(if (failSample) 0 else 1, requests)
            assertEquals(1, errors.size); assertSame(expected, errors.single())
        }
    }

    @Test fun unchangedPixelOracleRejectsEndpointsAndSpatialEndpointMixtures() {
        val shown = IntArray(256) { 0xffeeeeee.toInt() }
        val hidden = IntArray(256) { 0xff121212.toInt() }
        val interior = IntArray(256) { 0xff808080.toInt() }
        val qualified = qualifyMotionBlend(shown, hidden, interior, 16)
        assertEquals(.5, qualified.alpha, .001)
        assertEquals(256, qualified.samples)
        for (invalid in listOf(shown.copyOf(), hidden.copyOf(),
            IntArray(256) { if (it % 16 < 8) shown[it] else hidden[it] })) {
            var rejected = false
            try { qualifyMotionBlend(shown, hidden, invalid, 16) }
            catch (_: IllegalStateException) { rejected = true }
            assertTrue("Endpoint or spatial mixture must fail the unchanged rendered-pixel oracle", rejected)
        }
    }
}
