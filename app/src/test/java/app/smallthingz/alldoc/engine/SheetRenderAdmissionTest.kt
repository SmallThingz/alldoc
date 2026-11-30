package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SheetRenderAdmissionTest {
    @Test fun obsoleteOptionalWorkIsRejectedBeforeAllocationAndCannotRevive() {
        val admission = SheetRenderAdmission(setOf("fringe"))
        assertFalse(admission.isRequired)
        assertFalse(admission.isObsolete())
        admission.updateMissingVisible(emptySet())
        assertFalse(admission.isObsolete())
        admission.updateMissingVisible(setOf("fringe", "visible"))
        assertFalse(admission.isObsolete())
        admission.updateMissingVisible(setOf("new-visible"))
        assertTrue(admission.isObsolete())
        admission.updateMissingVisible(setOf("fringe"))
        assertTrue(admission.isObsolete())
    }

    @Test fun requiredScaleReversalRemainsUsefulAtEachAdmissionCheck() {
        var latestScale = 1.0
        val admission = SheetRenderAdmission(emptySet<Unit>()) { latestScale != 1.0 }
        assertTrue(admission.isRequired)
        assertFalse(admission.isObsolete())
        latestScale = 2.0
        assertTrue(admission.isObsolete())
        latestScale = 1.0
        assertFalse(admission.isObsolete())
        val original = Any()
        assertSame(original, admission.afterDecode(original) { fail("Current required pixels released") })
    }

    @Test fun newlyMissingVisibleTilesRetireDecodedOptionalWorkBeforeCoverAndTheme() {
        val admission = SheetRenderAdmission(setOf("fringe"))
        val decoding = CountDownLatch(1)
        val decoded = CountDownLatch(1)
        val stages = ArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val worker = executor.submit {
                // Model a native exchange already in flight when main receives the new viewport.
                stages.add("decode")
                decoding.countDown()
                check(decoded.await(5, TimeUnit.SECONDS))
                try {
                    admission.afterDecode("original") { stages.add("release:$it") }
                    stages.add("cover")
                    stages.add("theme")
                    stages.add("split")
                } catch (_: SheetRenderSuperseded) {
                    stages.add("replan")
                }
            }
            assertTrue(decoding.await(5, TimeUnit.SECONDS))
            admission.updateMissingVisible(setOf("new-visible"))
            decoded.countDown()
            worker.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("decode", "release:original", "replan"), stages)
        } finally {
            decoded.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun optionalPixelsThatNowSatisfyVisibleDemandRemainAdmittedUnchanged() {
        val admission = SheetRenderAdmission(setOf("fringe"))
        admission.updateMissingVisible(setOf("fringe", "other-visible"))
        var released = false
        val original = Any()
        assertSame(original, admission.afterDecode(original) { released = true })
        assertFalse(released)
    }

    @Test fun fullyCachedMovementDoesNotDiscardOptionalPixels() {
        val admission = SheetRenderAdmission(setOf("fringe"))
        admission.updateMissingVisible(emptySet())
        val original = Any()
        assertSame(original, admission.afterDecode(original) { fail("Useful optional pixels released") })
    }

    @Test fun supersededDecisionCannotBeRevivedByLaterMovement() {
        val admission = SheetRenderAdmission(setOf("fringe"))
        admission.updateMissingVisible(setOf("new-visible"))
        admission.updateMissingVisible(setOf("fringe"))
        var releases = 0
        try {
            admission.afterDecode(Any()) { releases++ }
            fail("Superseded work admitted")
        } catch (_: SheetRenderSuperseded) {
            assertEquals(1, releases)
        }
    }
}
