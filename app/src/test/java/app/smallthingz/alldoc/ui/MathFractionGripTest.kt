package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DiagramRect
import org.junit.Assert.*
import org.junit.Test

class MathFractionGripTest {
    // Numeric full-artwork observation from the owned 307-byte TeX phone visit, op222.
    private val measuredBody = DiagramRect(52.71275f, 342.66226f, 170.54018f, 444.35498f)
    private val measuredStart = DiagramRect(58.77423f, 383.84103f, 174.77423f, 441.84103f)
    private val measuredEnd = DiagramRect(92.89921f, 444.35498f, 208.8992f, 502.35498f)
    private val measuredViewport = DiagramRect(0f, 0f, 1080f, 2400f)

    @Test fun measuredFullArtworkPairFitsBeforeTheNextWholeTextHolder() {
        val beside = requireNotNull(fractionGripBeside(measuredBody, measuredStart, measuredEnd, false))
        assertTrue(beside.left < 0f)
        val pair = requireNotNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd, measuredViewport, false))
        assertEquals(0f, pair.leading.left, .001f)
        assertEquals(116f, pair.leading.right, .001f)
        assertEquals(117f, pair.trailing.left, .001f)
        assertEquals(233f, pair.trailing.right, .001f)
        assertEquals(measuredEnd.top, pair.trailing.top, 0f)
        val startSweep = requireNotNull(fractionGripSweep(measuredBody, measuredStart, pair.leading, measuredViewport, pair.trailing))
        val endSweep = requireNotNull(fractionGripTrailingSweep(measuredBody, measuredEnd, pair.trailing, measuredViewport, pair.leading))
        assertFalse(startSweep.overlaps(0f, 510f, 1080f, 559f))
        assertFalse(endSweep.overlaps(0f, 510f, 1080f, 559f))
        assertTrue(endSweep.overlaps(220f, 450f, 240f, 490f)) // An actual control in the new area still blocks it.
    }

    @Test fun measuredPairMirrorsAtTheOppositeViewportEdge() {
        fun mirror(r: DiagramRect) = r.copy(left = 1080f - r.right, right = 1080f - r.left)
        val left = requireNotNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd, measuredViewport, false))
        val right = requireNotNull(fractionGripBesidePair(mirror(measuredBody), mirror(measuredStart), mirror(measuredEnd), measuredViewport, true))
        assertEquals(mirror(left.leading).left, right.leading.left, .001f)
        assertEquals(mirror(left.leading).right, right.leading.right, .001f)
        assertEquals(mirror(left.trailing).left, right.trailing.left, .001f)
        assertEquals(mirror(left.trailing).right, right.trailing.right, .001f)
    }

    @Test fun pairCannotFitByClippingOrMovingAnArtworkIntoTheFraction() {
        assertNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd, measuredViewport.copy(right = 232f), false))
        assertNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd, measuredViewport.copy(bottom = 503f), false))
        assertNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd.copy(top = 443f), measuredViewport, false))
        assertNull(fractionGripBesidePair(fraction, original, other, viewport, false)) // Single-grip candidate fits already.
    }

    @Test fun trailingSweepRejectsVerticalMovementClampingAndOverlappingGrips() {
        val pair = requireNotNull(fractionGripBesidePair(measuredBody, measuredStart, measuredEnd, measuredViewport, false))
        assertNull(fractionGripTrailingSweep(measuredBody, measuredEnd, pair.trailing.copy(top = pair.trailing.top + 1f), measuredViewport, pair.leading))
        assertNull(fractionGripTrailingSweep(measuredBody, measuredEnd, pair.trailing.copy(left = 0f), measuredViewport, pair.leading))
        assertNull(fractionGripTrailingSweep(measuredBody, measuredEnd, pair.trailing, measuredViewport.copy(right = 232f), pair.leading))
        assertNull(fractionGripTrailingSweep(measuredBody, measuredEnd, pair.trailing.copy(left = 400f, right = 516f), measuredViewport, pair.leading))
    }

    @Test fun besideCandidateFitsWhereStackingWouldEnterFollowingProse() {
        // Synthetic narrow-artwork case. The full-width physical regression is exercised below.
        val body = DiagramRect(50f, 340f, 172f, 445f)
        val start = DiagramRect(88f, 384f, 146f, 443f)
        val end = DiagramRect(122f, 444f, 180f, 502f)
        val clip = DiagramRect(0f, 0f, 1080f, 2000f)
        val stackedTop = fractionGripDisplayTop(body, start, end)
        assertTrue(stackedTop + start.height > 519f)
        val beside = requireNotNull(fractionGripBeside(body, start, end, false))
        assertTrue(beside.top > body.bottom)
        assertTrue(beside.right < end.left)
        assertTrue(beside.bottom < 519f)
        val sweep = requireNotNull(fractionGripSweep(body, start, beside, clip, end))
        assertFalse(sweep.overlaps(0f, 511f, 1080f, 560f))
        assertTrue(sweep.overlaps(0f, 500f, 1080f, 560f)) // A tighter real holder must still reject it.
    }

    @Test fun besideCandidateMirrorsTheLeadingArtworkDirection() {
        fun mirror(r: DiagramRect) = r.copy(left = 200f - r.right, right = 200f - r.left)
        val left = requireNotNull(fractionGripBeside(fraction, original, other, false))
        val right = requireNotNull(fractionGripBeside(mirror(fraction), mirror(original), mirror(other), true))
        assertEquals(mirror(left), right)
    }

    @Test fun besideCandidateCannotEscapeViewportOrJumpFartherThanOneArtwork() {
        val candidate = requireNotNull(fractionGripBeside(fraction, original, other, false))
        assertNull(fractionGripSweep(fraction, original, candidate, viewport.copy(left = candidate.left + 1f), other))
        assertNull(fractionGripBeside(fraction, original, other.copy(left = 0f, right = 100f), false))
        assertNull(fractionGripBeside(fraction, original, other.copy(left = 90f, right = 110f), false))
    }

    private val fraction = DiagramRect(10f, 10f, 80f, 60f)
    private val original = DiagramRect(45f, 30f, 65f, 70f)
    private val other = DiagramRect(48f, 60f, 68f, 100f)
    private val viewport = DiagramRect(0f, 0f, 200f, 200f)
    private fun fitted(top: Float) = DiagramRect(original.left, top, original.right, top + original.height)

    @Test fun compactFractionClearsBothDenominatorAndTrailingArtwork() {
        val top = fractionGripDisplayTop(fraction, original, other)
        assertEquals(101f, top, 0f)
        assertNotNull(fractionGripSweep(fraction, original, fitted(top), viewport, other))
        assertNull(fractionGripSweep(fraction, original, fitted(61f), viewport, other))
    }

    @Test fun horizontallySeparateTrailingGripDoesNotAddVerticalTravel() {
        val separate = other.copy(left = 90f, right = 110f)
        assertEquals(61f, fractionGripDisplayTop(fraction, original, separate), 0f)
        assertNotNull(fractionGripSweep(fraction, original, fitted(61f), viewport, separate))
    }

    @Test fun fittedViewportClampAndPartialArtworkCannotHideTheDenominatorAgain() {
        assertNull(fractionGripSweep(fraction, original, fitted(29f), viewport, other))
        assertNull(fractionGripSweep(fraction, original, fitted(59f), viewport, other.copy(left = 90f, right = 110f)))
        assertNull(fractionGripSweep(fraction, original, fitted(101f), viewport.copy(bottom = 140f), other))
        assertNull(fractionGripSweep(fraction, original, fitted(101f).copy(left = -1f), viewport, other))
    }

    @Test fun sweptAreaRejectsAnAdjacentRowOrDockEvenWhenFinalArtworkWouldClearIt() {
        val sweep = requireNotNull(fractionGripSweep(fraction, original, fitted(101f), viewport, other))
        assertTrue(sweep.overlaps(40f, 75f, 90f, 85f)) // Another math row between the two placements.
        assertTrue(sweep.overlaps(0f, 130f, 200f, 200f)) // Visible dock.
        assertFalse(sweep.overlaps(90f, 75f, 110f, 85f)) // Unrelated content beside it.
    }

    @Test fun nonoverlappingOriginalArtworkNeedsNoAdjustment() {
        assertNull(fractionGripSweep(fraction, original.copy(top = 61f, bottom = 101f), fitted(110f), viewport, other))
    }
}
