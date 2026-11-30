package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import org.junit.Assert.*
import org.junit.Test

class WorksheetFrozenPanesTest {
    private val geometry = SheetGeometry(SheetInfo(0, "Sheet", 1000, 100, 1000, 100,
        12000.0, 28000.0, freezeRows = 2, freezeColumns = 1))

    @Test fun fringeOnlyFiltersPinnedSeamsAfterBudgetAndUsesTheRequestedZoom() {
        val request = SheetViewport(0, 512.0, 512.0, 1.0, 512, 512)
        val safeHeight = 80.0
        val oldScaleKey = WorksheetTileKey(0, 1.0, 1, 1)
        val cached = setOf(oldScaleKey)
        fun fringe(view: SheetViewport, slots: Int): List<WorksheetTile> {
            val budget = slots * WORKSHEET_TILE_BYTES
            val full = planFrozenWorksheetTiles(geometry, view, safeHeight, -1.0, -1.0, budget, cached)
            val actual = planWorksheetFringe(geometry, view, true, safeHeight, -1.0, -1.0, budget, cached)
            assertEquals(full.fringe, actual)
            assertTrue(actual.none { tile -> full.visible.any { it.key == tile.key } })
            return actual
        }
        // The three nearest ring entries are the corner and two pinned strips.
        assertTrue(fringe(request, 3).isEmpty())
        assertEquals(listOf(2L to 0L, 0L to 2L), fringe(request, 5).map { it.key.gridX to it.key.gridY })
        // At 2x the ordinary visible tile moves to (2,2). (1,1) is now optional.
        // Neither the previous covered set nor the 1x cache key may suppress it.
        val zoomed = fringe(request.copy(scale = 2.0), 1).single()
        assertEquals(oldScaleKey.copy(scale = 2.0), zoomed.key)
        assertEquals(SheetViewport(0, 256.0, 256.0, 2.0, 512, 512), zoomed.viewport)
    }

    @Test fun admittedFrozenFringeReusesVisibleTilesAndPreservesSeamsAndBudget() {
        val request = SheetViewport(0, 512.0, 512.0, 1.0, 512, 512)
        val cached = setOf(WorksheetTileKey(0, 1.0, 1, 1))
        for (scale in listOf(1.0, 2.0)) for (safeHeight in listOf<Double?>(null, 80.0)) {
            val view = request.copy(scale = scale)
            for (slots in listOf(0, 1, 3, 5, 8)) {
                val budget = slots * WORKSHEET_TILE_BYTES
                val full = planFrozenWorksheetTiles(geometry, view, safeHeight, -1.0, -1.0, budget, cached)
                var reads = 0
                val admitted = object : AbstractList<WorksheetTile>() {
                    override val size: Int get() = full.visible.size
                    override fun get(index: Int): WorksheetTile { reads++; return full.visible[index] }
                }
                val actual = planWorksheetFringe(geometry, view, true, safeHeight,
                    -1.0, -1.0, budget, cached, admitted)
                assertEquals(full.fringe, actual)
                val rawRing = planWorksheetTiles(view, geometry.sheet.width, geometry.sheet.height,
                    -1.0, -1.0, budget, cached).fringe
                assertEquals("A nonempty ring consumes the admitted plan once", if (rawRing.isEmpty()) 0 else full.visible.size, reads)
                assertTrue(actual.none { tile -> full.visible.any { it.key == tile.key } })
                assertTrue(actual.size <= slots)
                if (scale == 1.0 && safeHeight == 80.0 && slots == 3) assertTrue(actual.isEmpty())
                if (scale == 1.0 && safeHeight == 80.0 && slots == 5)
                    assertEquals(listOf(2L to 0L, 0L to 2L), actual.map { it.key.gridX to it.key.gridY })
            }
        }
    }

    @Test fun frozenHitsUseOriginalCellsWhileBodyTracksScroll() {
        val panes = worksheetPanes(geometry, 1200.0, 2800.0, 600.0, 800.0, true)
        assertEquals(4, panes.size)
        for ((x, y, column, row) in listOf(
            listOf(10.0, 10.0, 0.0, 0.0), listOf(200.0, 10.0, 11.0, 0.0),
            listOf(10.0, 100.0, 0.0, 103.0), listOf(200.0, 100.0, 11.0, 103.0))) {
            val pane = requireNotNull(panes.paneAt(x, y))
            assertEquals(column.toInt(), geometry.columnAt(pane.x + x))
            assertEquals(row.toInt(), geometry.rowAt(pane.y + y))
        }
        assertNull(panes.paneAt(-1.0, 0.0))
        assertNull(panes.paneAt(600.0, 800.0))
    }

    @Test fun hidingPanesRestoresWholeScrollableBodyAndPreservesWorkbook() {
        val original = geometry.sheet
        val panes = worksheetPanes(geometry, 1200.0, 2800.0, 600.0, 800.0, false)
        assertEquals(listOf(WorksheetPane(0.0, 0.0, 600.0, 800.0, 1200.0, 2800.0)), panes)
        assertSame(original, geometry.sheet)
        val top = worksheetPanes(geometry, 0.0, 0.0, 600.0, 800.0, false).single()
        assertEquals(0, geometry.rowAt(top.y))
        assertEquals(0, geometry.columnAt(top.x))
    }

    @Test fun scrolledExportCapturesPinnedCellsAndKeepsSingleRasterWhenUnpinned() {
        val pose = SheetPosition(0, 1200.0, 2800.0)
        val body = WorksheetSize(600f, 800f)
        val plan = requireNotNull(worksheetImageExport(geometry, pose, body, 1.0, true, null))
        fun part(left: Int, top: Int, x: Double, y: Double, w: Int, h: Int) =
            WorksheetExportPart(left, top, SheetViewport(0, x, y, 1.0, w, h))
        assertEquals(setOf(part(120, 56, 1320.0, 2856.0, 480, 744), part(120, 0, 1320.0, 0.0, 480, 56),
            part(0, 56, 0.0, 2856.0, 120, 744), part(0, 0, 0.0, 0.0, 120, 56)), plan.parts.toSet())
        val noFreeze = SheetGeometry(geometry.sheet.copy(freezeRows = 0, freezeColumns = 0))
        for (direct in listOf(
            worksheetImageExport(geometry, pose, body, 1.0, false, null),
            worksheetImageExport(noFreeze, pose, body, 1.0, true, null),
            worksheetImageExport(geometry, SheetPosition(0), body, 1.0, true, null))) {
            requireNotNull(direct)
            assertEquals(listOf(WorksheetExportPart(0, 0, direct.viewport)), direct.parts)
        }
    }

    @Test fun downsampledOversizedPanesUseMeasuredBodyAndSafeHeightAtSharedSeams() {
        val oversized = SheetGeometry(geometry.sheet.copy(freezeRows = 40, freezeColumns = 20))
        val pose = SheetPosition(0, 1200.125, 2800.25)
        val plan = requireNotNull(worksheetImageExport(oversized, pose, WorksheetSize(604.125f, 3840f),
            1.0, true, safePaneHeight = 600.0))
        val scale = 2800.0 / 3840
        assertEquals(442, plan.viewport.width)
        assertEquals(2800, plan.viewport.height)
        // Half the true body width maps to 220 px; halving the rounded PNG width would give 221.
        // Forty frozen rows exceed the 300-unit half-safe seam, which maps to 219 px.
        val edges = setOf(listOf(0, 0, 220, 219), listOf(220, 0, 442, 219),
            listOf(0, 219, 220, 2800), listOf(220, 219, 442, 2800))
        assertEquals(edges, plan.parts.map { (x, y, v) -> listOf(x, y, x + v.width, y + v.height) }.toSet())
        for ((x, y, v) in plan.parts) {
            assertEquals(if (x == 0) 0.0 else pose.x + x / scale, v.x, 1e-9)
            assertEquals(if (y == 0) 0.0 else pose.y + y / scale, v.y, 1e-9)
            assertEquals(scale, v.scale, 0.0)
        }
    }

    @Test fun largestComposedExportKeepsOutputAndEveryTemporaryWithinPixelBudget() {
        val plan = requireNotNull(worksheetImageExport(geometry, SheetPosition(0, 1200.0, 2800.0),
            WorksheetSize(2800f, 2800f), 1.0, true, null))
        val total = 2800L * 2800
        var covered = 0L
        assertEquals(2800, plan.viewport.width)
        assertEquals(2800, plan.viewport.height)
        assertEquals(160_000L, SheetViewport.MAX_PIXELS - total)
        // 47 scrolling bands at up to 59 rows, one header, three left bands and the corner.
        assertEquals(52, plan.parts.size)
        for ((i, part) in plan.parts.withIndex()) {
            val v = part.source
            val pixels = v.width.toLong() * v.height
            assertTrue(total + pixels <= SheetViewport.MAX_PIXELS)
            assertTrue(part.left >= 0 && part.top >= 0 && part.left + v.width <= 2800 && part.top + v.height <= 2800)
            for (other in plan.parts.take(i)) assertTrue(part.left + v.width <= other.left ||
                other.left + other.source.width <= part.left || part.top + v.height <= other.top ||
                other.top + other.source.height <= part.top)
            assertEquals((if (part.left < 120) 0.0 else 1200.0) + part.left, v.x, 0.0)
            assertEquals((if (part.top < 56) 0.0 else 2800.0) + part.top, v.y, 0.0)
            covered += pixels
        }
        assertEquals(total, covered)
    }

    @Test fun oversizedPanesLeaveHalfOfEachAxisScrollable() {
        val tiny = worksheetPanes(geometry, 1200.0, 2800.0, 100.0, 80.0, true)
        assertEquals(50.0, tiny.first().left, 0.0)
        assertEquals(40.0, tiny.first().top, 0.0)
        assertEquals(8000.0, tiny.sumOf { (it.right - it.left) * (it.bottom - it.top) }, 0.0)

        val oversized = SheetGeometry(geometry.sheet.copy(freezeRows = 40, freezeColumns = 0))
        val visible = SheetViewport(0, 0.0, 1650.0, 1.0, 256, 1000)
        val safeHeight = 600.0
        val drawBody = worksheetPanes(oversized, visible.x, visible.y, 256.0, 1000.0, true, safeHeight).first()
        assertEquals(300.0, drawBody.top, 0.0)
        assertTrue(oversized.rowEdge(40) > 500)
        val sourceY = drawBody.y + drawBody.top + 50
        assertTrue(drawBody.y + drawBody.top < 2048 && visible.y + 500 > 2048)
        fun coversSample(tile: WorksheetTile) = sourceY >= tile.pixelTop &&
            sourceY < tile.pixelTop + tile.viewport.height
        val full = planFrozenWorksheetTiles(oversized, visible, safePaneHeight = null)
        val safe = planFrozenWorksheetTiles(oversized, visible, safePaneHeight = safeHeight)
        assertFalse("The full-height seam misses the scrolled source tile", full.visible.any(::coversSample))
        assertTrue("Demand must cover the source below the displayed safe seam", safe.visible.any(::coversSample))
        assertEquals(listOf(3L, 4L, 5L, 0L), safe.visible.map { it.key.gridY })
        assertTrue(full.fringe.isEmpty())
        assertTrue(safe.fringe.isEmpty())
    }

    @Test fun frozenPlanKeepsPaneOrderAndFringeBudget() {
        val overlapping = SheetViewport(0, 0.0, 0.0, 1.0, 768, 768)
        fun keys(tiles: List<WorksheetTile>) = tiles.map { it.key.gridX to it.key.gridY }
        assertEquals(listOf(0L to 0L, 1L to 0L, 0L to 1L, 1L to 1L),
            keys(planFrozenWorksheetTiles(geometry, overlapping, safePaneHeight = null).visible))

        val scrolled = SheetViewport(0, 512.0, 512.0, 1.0, 512, 512)
        val visibleOnly = planFrozenWorksheetTiles(geometry, scrolled, safePaneHeight = null)
        assertEquals(listOf(1L to 1L, 1L to 0L, 0L to 1L, 0L to 0L), keys(visibleOnly.visible))
        val left = planFrozenWorksheetTiles(geometry, scrolled, safePaneHeight = null,
            dx = -1.0, fringeByteAllowance = 3 * WORKSHEET_TILE_BYTES)
        assertEquals(visibleOnly.visible, left.visible)
        assertEquals(listOf(0L to 2L), keys(left.fringe))

        val right = planFrozenWorksheetTiles(geometry, scrolled, safePaneHeight = null,
            dx = 1.0, fringeByteAllowance = 2 * WORKSHEET_TILE_BYTES,
            cachedKeys = setOf(WorksheetTileKey(0, 1.0, 2, 0)))
        assertEquals(visibleOnly.visible, right.visible)
        assertEquals(listOf(2L to 1L, 2L to 2L), keys(right.fringe))
    }

    @Test fun visibleOnlyFrozenPlanRetainsOrdinaryValidation() {
        val request = SheetViewport(0, 512.0, 512.0, 1.0, 512, 512)
        val viewportFailure = assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(geometry, request.copy(width = 0), safePaneHeight = null)
        }
        assertEquals("Invalid worksheet viewport", viewportFailure.message)
        val motionFailure = assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(geometry, request, safePaneHeight = null, dx = Double.NaN)
        }
        assertEquals("Invalid worksheet tile plan", motionFailure.message)
        val invalidSheet = SheetGeometry(geometry.sheet.copy(width = Double.POSITIVE_INFINITY))
        val sheetFailure = assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(invalidSheet, request, safePaneHeight = null)
        }
        assertEquals("Invalid worksheet tile plan", sheetFailure.message)
    }

    @Test fun distantPaneTilesStayWithinExistingPatchAllocationEnvelope() {
        val request = SheetViewport(0, 10000.0, 24000.0, 2.0, 1200, 1600)
        val plan = planFrozenWorksheetTiles(geometry, request, safePaneHeight = null)
        val tiles = plan.visible
        assertTrue(plan.fringe.isEmpty())
        assertTrue(tiles.any { it.key.gridX == 0L && it.key.gridY == 0L })
        assertTrue(tiles.any { it.key.gridX > 0 && it.key.gridY > 0 })
        val patches = worksheetRequiredTilePatches(tiles, request)
        assertEquals(tiles.map { it.key }.toSet(), patches.flatMap { it.tiles }.map { it.key }.toSet())
        assertTrue(patches.all { it.viewport.width.toLong() * it.viewport.height <= 1200L * 1600 })
    }
}
