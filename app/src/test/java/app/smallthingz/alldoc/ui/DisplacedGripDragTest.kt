package app.smallthingz.alldoc.ui

import org.junit.Assert.*
import org.junit.Test

class DisplacedGripDragTest {
    @Test fun measuredLeadingGripCanReachFirstAtomWithoutLeavingTheScreen() {
        val drag = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, 58f, 145.77423f))
        assertEquals(145.77423f, drag.sample(58f), 0f)
        assertTrue(drag.sample(20f) < 52.71275f)
        assertEquals(0f, drag.sample(0f), 0f)
        assertEquals(1080f, drag.sample(1080f), 0f)
        drag.sample(20f)
        assertEquals(145.77423f, drag.sample(58f), 0f) // Return to DOWN is independent of prior movement.
    }

    @Test fun bothMeasuredGripsAreMonotonicAcrossEveryVisiblePixel() {
        for ((down, anchor) in listOf(58f to 145.77423f, 175f to 121.89921f)) {
            val drag = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, down, anchor))
            var previous = drag.sample(0f)
            for (pixel in 1..1080) {
                val next = drag.sample(pixel.toFloat())
                assertTrue(next > previous)
                previous = next
            }
            assertEquals(anchor, drag.sample(down), 0f)
        }
    }

    @Test fun rtlAndNonzeroViewportOriginsPreserveTheSameReach() {
        val left = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, 58f, 145.77423f))
        val rtl = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, 1022f, 934.22577f))
        val inset = requireNotNull(DisplacedGripDrag.atDown(40f, 1120f, 98f, 185.77423f))
        for (pixel in 0..1080) {
            assertEquals(1080f - left.sample(pixel.toFloat()), rtl.sample(1080f - pixel), .001f)
            assertEquals(40f + left.sample(pixel.toFloat()), inset.sample(40f + pixel), .001f)
        }
    }

    @Test fun nearEdgeGrabsRemainFiniteAndStationaryAndNewGesturesAreIndependent() {
        for (down in listOf(.5f, 1079.5f)) {
            val drag = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, down, 145f))
            assertEquals(145f, drag.sample(down), 0f)
            assertEquals(0f, drag.sample(0f), 0f)
            assertEquals(1080f, drag.sample(1080f), 0f)
            assertTrue(drag.sample(down / 2f).isFinite())
        }
        val next = requireNotNull(DisplacedGripDrag.atDown(0f, 1080f, 175f, 122f))
        assertEquals(122f, next.sample(175f), 0f)
    }

    @Test fun exactEdgeOrInvalidDownUsesOrdinaryTranslationFallback() {
        for (down in listOf(0f, 1080f, -1f, 1081f, Float.NaN, Float.POSITIVE_INFINITY))
            assertNull(DisplacedGripDrag.atDown(0f, 1080f, down, 145f))
        for (anchor in listOf(0f, 1080f, Float.NaN, Float.NEGATIVE_INFINITY))
            assertNull(DisplacedGripDrag.atDown(0f, 1080f, 58f, anchor))
        assertNull(DisplacedGripDrag.atDown(10f, 10f, 10f, 10f))
        assertNull(DisplacedGripDrag.atDown(Float.NaN, 1080f, 58f, 145f))
        assertNull(DisplacedGripDrag.atDown(-Float.MAX_VALUE, Float.MAX_VALUE, 0f, 145f))
    }
}
