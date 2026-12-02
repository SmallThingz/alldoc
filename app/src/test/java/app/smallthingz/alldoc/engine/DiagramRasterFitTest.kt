package app.smallthingz.alldoc.engine

import org.junit.Assert.*
import org.junit.Test

class DiagramRasterFitTest {
    private val root = DiagramRect(-40f, 25f, 160f, 125f)
    private val display = DiagramRect(12f, 20f, 212f, 120f)
    private val box = DiagramRect(.375f, .25f, .625f, .75f)

    @Test fun measuredFlowMapsANonzeroRootIntoTheParsedViewportOnce() {
        val width = 415.54448
        val painted = Float.fromBits(0x43cfc5b1)
        val fit = requireNotNull(DiagramRasterFit.forMathViewport(width, 64.0, painted, 64f, 1024, 158, 4f, 4f))
        val origin = fit.imagePoint(DiagramPoint(4f, 4f))
        assertEquals(0f, origin.x, 0f)
        val middle = fit.imagePoint(DiagramPoint(4f + width.toFloat() / 2, 36f))
        val expected = (.5 * width / painted).toFloat()
        assertEquals(expected, middle.x, 0f)
        assertEquals(.5f, middle.y, 0.000001f)
        assertEquals(expected, requireNotNull(fit.imageBounds(DiagramRect(.5f, 0f, .75f, 1f))).left, 0f)
    }

    @Test fun centeredMeetRejectsTheLetterboxAndMapsBothDirections() {
        val fit = DiagramRasterFit.create(root, 100, 100, DiagramAspectFit.MEET)
        assertEquals(DiagramPoint(0f, .25f), fit.imagePoint(DiagramPoint(-40f, 25f)))
        assertEquals(DiagramRect(87f, 57.5f, 137f, 82.5f), fit.displayBounds(box, display))
        assertEquals(DiagramPoint(.375f, .25f), fit.hit(DiagramPoint(87f, 57.5f), display))
        assertNull(fit.hit(DiagramPoint(60f, 40f), display))
        assertNull(fit.hit(DiagramPoint(11f, 70f), display))
    }

    @Test fun sliceClipsBoxesAndCannotHitACroppedRootPoint() {
        val fit = DiagramRasterFit.create(root, 100, 100, DiagramAspectFit.SLICE)
        assertNull(fit.displayBounds(DiagramRect(0f, 0f, .125f, 1f), display))
        assertEquals(DiagramRect(12f, 20f, 62f, 120f),
            fit.displayBounds(DiagramRect(.125f, 0f, .375f, 1f), display))
        assertEquals(DiagramPoint(.25f, .5f), fit.hit(DiagramPoint(12f, 70f), display))
        assertNull(fit.hit(DiagramPoint(11f, 70f), display))
    }

    @Test fun stretchHasNoLetterboxEvenWhenRasterAndDisplayAspectsDiffer() {
        val fit = DiagramRasterFit.create(root, 301, 80, DiagramAspectFit.STRETCH)
        assertEquals(DiagramPoint(1f, 1f), fit.imagePoint(DiagramPoint(160f, 125f)))
        assertEquals(DiagramRect(87f, 45f, 137f, 95f), fit.displayBounds(box, display))
        assertEquals(DiagramPoint(.375f, .25f), fit.hit(DiagramPoint(87f, 45f), display))
    }

    @Test fun edgeAlignmentMatchesSameGeometryInPortraitAndLandscape() {
        val bottom = DiagramRasterFit.create(root, 100, 100, DiagramAspectFit.MEET, alignY = 1f)
        assertEquals(DiagramPoint(0f, .5f), bottom.imagePoint(DiagramPoint(-40f, 25f)))
        assertNull(bottom.hit(DiagramPoint(87f, 65f), display))
        val right = DiagramRasterFit.create(root, 400, 100, DiagramAspectFit.MEET, alignX = 1f)
        assertEquals(DiagramPoint(.5f, 0f), right.imagePoint(DiagramPoint(-40f, 25f)))
        assertNull(right.hit(DiagramPoint(87f, 70f), display))
    }

    @Test fun unstableRoundedRootExtentsDoNotCreateSelectionFit() {
        assertNull(DiagramRasterFit.exactViewBox(100000000f, 25f, 15f, 100f))
        assertEquals(root, DiagramRasterFit.exactViewBox(-40f, 25f, 200f, 100f))

        // Widths 15 and 16 share this endpoint, but the renderer would paint different fits.
        val ambiguous = DiagramTextViewBox(100000000f, 25f, 16f, 100f)
        assertNull(DiagramRasterFit.forViewBox(ambiguous, 100000016f, 125f, 100, 100, DiagramAspectFit.MEET))
    }

    @Test fun fractionalRootUsesTheMeasuredExtentWhenEndpointRoundingIsSubpixel() {
        val box = DiagramTextViewBox(4f, 4f, 61.2f, 60f)
        val right = box.minX + box.width
        assertTrue(right - box.minX != box.width)
        val fit = requireNotNull(DiagramRasterFit.forViewBox(box, right, 64f, 400, 200, DiagramAspectFit.MEET,
            alignX = 0f))
        val fittedWidth = box.width * (200f / box.height) / 400f
        val whole = requireNotNull(fit.imageBounds(DiagramRect(0f, 0f, 1f, 1f)))
        assertEquals(fittedWidth, whole.right, 0f)
        assertEquals(1f, whole.bottom, 0.000001f)
        assertTrue(fit.conservativeVectorScale(1f) < 1.0)
        assertNull(DiagramRasterFit.forViewBox(box, Math.nextUp(right), 64f, 400, 200, DiagramAspectFit.MEET))
    }

    @Test fun endAlignmentRejectsCombinedDisplacementFromTwoRoundedExtents() {
        val box = DiagramTextViewBox(131072f, 131072f, 127.9921875f, 128.0078125f)
        val sharedEnd = 131200f
        assertEquals(sharedEnd, box.minX + box.width, 0f)
        assertEquals(sharedEnd, box.minY + box.height, 0f)
        assertEquals(sharedEnd, box.minX + box.height, 0f)
        assertEquals(sharedEnd, box.minY + box.width, 0f)
        assertNull(DiagramRasterFit.forViewBox(box, sharedEnd, sharedEnd, 1000, 999,
            DiagramAspectFit.MEET, alignX = 1f))
    }

    @Test fun fullyOutsideAndDegenerateRangesHaveNoHit() {
        val fit = DiagramRasterFit.create(root, 100, 100, DiagramAspectFit.SLICE, alignX = 0f)
        assertNull(fit.imageBounds(DiagramRect(.5f, 0f, 1f, 1f)))
        assertNull(fit.hit(DiagramPoint(Float.NaN, 70f), display))
        assertThrows(IllegalArgumentException::class.java) {
            DiagramRasterFit.create(root, 0, 100, DiagramAspectFit.MEET)
        }
    }
}
