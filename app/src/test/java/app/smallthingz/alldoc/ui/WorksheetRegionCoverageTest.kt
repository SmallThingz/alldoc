package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetViewport
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class WorksheetRegionCoverageTest {
    private fun region(x: Double, y: Double, width: Int, height: Int, scale: Double = 1.0, sheet: Int = 0) =
        SheetViewport(sheet, x, y, scale, width, height)
    private fun covers(request: SheetViewport, vararg regions: SheetViewport) =
        worksheetRegionsCover(request, regions.size) { regions[it] }

    @Test fun retainedCoverageAllowsScalingButNeverChangesTheExactDensityOracle() {
        val request = region(32.0, 48.0, 128, 96, 2.0)
        val retained = region(0.0, 0.0, 128, 128)
        assertTrue(worksheetRetainedRegionsCover(request, 1) { retained })
        assertFalse(covers(request, retained))
        assertFalse(worksheetRetainedRegionsCover(request.copy(x = 96.01), 1) { retained })
        assertFalse(worksheetRetainedRegionsCover(request, 1) { retained.copy(sheet = 1) })
    }

    @Test fun retainedUnionRejectsHolesAndInvalidPixelExtents() {
        val request = region(0.0, 0.0, 200, 200, 2.0)
        val parts = listOf(region(0.0, 0.0, 50, 100), region(50.0, 0.0, 50, 100))
        assertTrue(worksheetRetainedRegionsCover(request, parts.size) { parts[it] })
        val gap = parts[1].copy(x = Math.nextUp(50.0))
        assertFalse(worksheetRetainedRegionsCover(request, 2) { if (it == 0) parts[0] else gap })
        for (bad in listOf(parts[0].copy(scale = 0.0), parts[0].copy(scale = Double.NaN),
            parts[0].copy(scale = Double.MIN_VALUE), parts[0].copy(height = 0)))
            assertFalse(worksheetRetainedRegionsCover(request, 1) { bad })
    }

    @Test fun retainedMixedScaleSlabsRejectAOneUlpVerticalGap() {
        val request = region(0.0, 0.0, 8, 8)
        val topLeft = region(0.0, 0.0, 4, 4, scale = 2.0)
        val bottomLeft = region(0.0, 2.0, 2, 6)
        val right = region(2.0, 0.0, 3, 4, scale = .5)
        val parts = listOf(right, bottomLeft, topLeft)
        assertTrue(worksheetRetainedRegionsCover(request, parts.size) { parts[it] })
        val gap = listOf(right, bottomLeft.copy(y = Math.nextUp(2.0)), topLeft)
        assertFalse(worksheetRetainedRegionsCover(request, gap.size) { gap[it] })
    }

    @Test fun retainedCoverageRejectsOverflowOfEitherRegionEdge() {
        val request = region(0.0, 0.0, 2, 2)
        val left = region(0.0, 0.0, 1, 2)
        for ((width, height) in listOf(1 to 2, 2 to 1)) {
            // At this scale a one-pixel extent stays finite; a two-pixel extent overflows.
            val invalidRight = region(1.0, 0.0, width, height, scale = 1e-308)
            val parts = listOf(left, invalidRight)
            assertFalse(worksheetRetainedRegionsCover(request, parts.size) { parts[it] })
        }
    }

    @Test fun retainedCoverageMustIncludeFrozenPanesAndExtendedPaint() {
        val sheet = app.smallthingz.alldoc.engine.SheetGeometry(
            app.smallthingz.alldoc.engine.SheetInfo(0, "Frozen", 100, 100, 10, 10, 12000.0, 2800.0,
                freezeRows = 1, freezeColumns = 1))
        val request = region(512.0, 512.0, 512, 768, 2.0)
        val panes = worksheetPaneRequests(sheet, request, frozen = true, safeHeight = 256.0)
        assertEquals(4, panes.size)
        val bodyOnly = region(512.0, 512.0, 512, 512)
        assertTrue(worksheetRetainedRegionsCover(panes.first(), 1) { bodyOnly })
        assertFalse(panes.all { pane -> worksheetRetainedRegionsCover(pane, 1) { bodyOnly } })
        val full = region(0.0, 0.0, 1024, 1024)
        assertTrue(panes.all { pane -> worksheetRetainedRegionsCover(pane, 1) { full } })
        val safeOnly = region(512.0, 512.0, 256, 256)
        assertFalse(worksheetRetainedRegionsCover(request, 1) { safeOnly })
    }

    @Test fun adjacentAndOverlappingRegionsCoverBothAxes() {
        val request = region(10.0, 20.0, 200, 160)
        assertTrue(covers(request, region(0.0, 0.0, 110, 200), region(110.0, 0.0, 120, 200)))
        assertTrue(covers(request, region(0.0, 0.0, 250, 100), region(0.0, 90.0, 250, 110)))
        assertTrue(covers(request, region(10.0, 20.0, 100, 80), region(110.0, 20.0, 100, 80),
            region(10.0, 100.0, 100, 80), region(110.0, 100.0, 100, 80)))
    }

    @Test fun boundingBoxAndAreaCannotHideAnInteriorHole() {
        val request = region(0.0, 0.0, 100, 100)
        assertFalse(covers(request, region(0.0, 0.0, 100, 40), region(0.0, 60.0, 100, 40),
            region(0.0, 0.0, 40, 100), region(60.0, 0.0, 40, 100)))
        assertFalse(covers(request, region(0.0, 0.0, 50, 100), region(50.00001, 0.0, 50, 100)))
        assertFalse(covers(request, region(0.0, 0.0, 100, 50), region(0.0, 50.00001, 100, 50)))
    }

    @Test fun otherSheetAndReducedDensityNeverQualifyMissingPixels() {
        val request = region(0.0, 0.0, 100, 100)
        assertFalse(covers(request, request.copy(sheet = 1)))
        assertFalse(covers(request, request.copy(scale = .5)))
        assertFalse(covers(request, request.copy(scale = 1.0 + 1e-10)))
        assertFalse(covers(request, request.copy(scale = 2.0, width = 200, height = 200)))
        assertFalse(covers(request, region(0.0, 0.0, 50, 100), region(50.0, 0.0, 50, 100, sheet = 1)))
    }

    @Test fun fractionalScaleAndFarOriginsRetainExactCoverage() {
        val request = region(1900000.125, 29000000.125, 800, 600, 2.5)
        assertTrue(covers(request, request.copy(width = 400), request.copy(x = request.x + 160.0, width = 400)))
        assertFalse(covers(request, request.copy(width = 400), request.copy(x = request.x + 160.001, width = 400)))
        assertFalse(covers(request))
    }

    @Test fun alignedFractionalScaleTilesJoinWithoutHidingAGenuineGap() {
        val scale = 78.0 / 997.0
        val request = region(1024 / scale, 1024 / scale, 1024, 1024, scale)
        val tiles = planWorksheetTiles(request, 100000.0, 100000.0).visible.map { it.viewport }
        assertEquals(4, tiles.size)
        assertTrue(covers(request, *tiles.toTypedArray()))
        val shifted = tiles.map { if (it.x > request.x) it.copy(x = Math.nextUp(it.x)) else it }
        assertFalse(covers(request, *shifted.toTypedArray()))
    }

    @Test fun invalidRegionsNeverMasqueradeAsCoverage() {
        val request = region(0.0, 0.0, 100, 100)
        for (bad in listOf(request.copy(scale = Double.NaN), request.copy(scale = 0.0),
            request.copy(width = 0), request.copy(height = -1), request.copy(x = Double.NaN), request.copy(y = Double.NaN))) assertFalse(covers(request, bad))
        assertFalse(covers(request.copy(x = Double.NaN), request))
    }

    @Test fun boundedUnionAgreesWithIndependentIntegerCellOracle() {
        val random = Random(73496)
        val request = region(0.0, 0.0, 8, 6)
        repeat(400) {
            val regions = List(random.nextInt(0, 10)) {
                region(random.nextInt(-2, 9).toDouble(), random.nextInt(-2, 7).toDouble(),
                    random.nextInt(1, 10), random.nextInt(1, 8))
            }
            val expected = (0 until 6).all { y -> (0 until 8).all { x -> regions.any { rect ->
                x + .5 >= rect.x && x + .5 < rect.x + rect.width &&
                    y + .5 >= rect.y && y + .5 < rect.y + rect.height
            } } }
            assertEquals("Coverage mismatch for $regions", expected,
                worksheetRegionsCover(request, regions.size) { regions[it] })
        }
    }
}
