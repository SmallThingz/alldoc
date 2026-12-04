package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import org.junit.Assert.*
import org.junit.Test

class WorksheetTilePlanTest {
    @Test fun frozenVisiblePlanningKeepsFirstPaneOrderWithoutDuplicateDescriptors() {
        val geometry = SheetGeometry(SheetInfo(3, "Frozen", 100, 100, 100, 100, 2048.0, 2048.0,
            freezeRows = 1, freezeColumns = 1), rowHeight = 64.0, columnWidth = 64.0)
        val request = SheetViewport(3, .25, .25, 1.0, 1024, 1024)
        val panes = worksheetPaneRequests(geometry, request, true, 1024.0)
        val perPane = panes.map { planWorksheetTiles(it, geometry.sheet.width, geometry.sheet.height).visible }
        assertEquals(listOf(9, 3, 3, 1), perPane.map { it.size })
        val reference = perPane.flatten().distinctBy { it.key }
        assertEquals(16, perPane.sumOf { it.size })
        assertEquals(9, reference.size)
        val expectedOrder = (0L..2L).flatMap { y -> (0L..2L).map { x -> WorksheetTileKey(3, 1.0, x, y) } }
        assertEquals(expectedOrder, reference.map { it.key })
        val actual = planFrozenWorksheetTiles(geometry, request, 1024.0)
        assertEquals(reference, actual.visible)
        assertTrue(actual.fringe.isEmpty())
        // This is call-local deduplication, not a cache or a retained raster result.
        val next = planFrozenWorksheetTiles(geometry, request.copy(x = .5, y = .5), 1024.0).visible
        assertEquals(reference, next)
        assertNotSame(actual.visible, next)
    }

    @Test fun frozenVisibleDedupPreservesFractionalClippingSafeSeamAndFringe() {
        val geometry = SheetGeometry(SheetInfo(3, "Partial", 100, 100, 100, 100, 550.25, 525.5,
            freezeRows = 2, freezeColumns = 1))
        val requests = listOf(
            SheetViewport(3, 360.25, 352.5, 1.5, 480, 360),
            SheetViewport(3, 32.0, 96.0, 1.0, 320, 200),
            SheetViewport(3, 512.0, 512.0, 1.0, 256, 256),
            SheetViewport(3, 0.0, 0.0, 73.0 / 997.0, 128, 128),
            SheetViewport(3, 600.0, 600.0, 1.0, 128, 128))
        for (request in requests) for (seam in listOf<Double?>(null, 40.0, 80.0)) {
            val reference = worksheetPaneRequests(geometry, request, true, seam).flatMap {
                planWorksheetTiles(it, geometry.sheet.width, geometry.sheet.height).visible
            }.distinctBy { it.key }
            val rawRing = planWorksheetTiles(request, geometry.sheet.width, geometry.sheet.height,
                -2.0, 1.0, 3 * WORKSHEET_TILE_BYTES).fringe
            val expectedFringe = rawRing.filter { tile -> reference.none { it.key == tile.key } }
            val actual = planFrozenWorksheetTiles(geometry, request, seam, -2.0, 1.0,
                3 * WORKSHEET_TILE_BYTES)
            assertEquals("Full descriptors, including partial sheet edges", reference, actual.visible)
            assertEquals(expectedFringe, actual.fringe)
            assertEquals("No-snapshot fringe also uses frozenVisibleTiles", expectedFringe,
                planWorksheetFringe(geometry, request, true, seam, -2.0, 1.0,
                    3 * WORKSHEET_TILE_BYTES, emptySet()))
        }
        val seamGeometry = SheetGeometry(geometry.sheet.copy(width = 4096.0, height = 4096.0))
        val seamRequest = SheetViewport(3, 600.0, 976.0, 1.0, 512, 512)
        assertNotEquals(planFrozenWorksheetTiles(seamGeometry, seamRequest, null).visible,
            planFrozenWorksheetTiles(seamGeometry, seamRequest, 40.0).visible)
    }

    @Test fun frozenVisibleDedupRetainsRequestAndGeometryValidation() {
        val geometry = SheetGeometry(SheetInfo(3, "Frozen", 100, 100, 100, 100, 2048.0, 2048.0,
            freezeRows = 1, freezeColumns = 1))
        val request = SheetViewport(3, 0.0, 0.0, 1.0, 512, 512)
        assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(geometry, request.copy(width = 0), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(geometry, request.copy(scale = Double.NaN), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(geometry, request, null, Double.NaN, 0.0)
        }
        val invalid = SheetGeometry(geometry.sheet.copy(width = Double.POSITIVE_INFINITY))
        assertThrows(IllegalArgumentException::class.java) {
            planFrozenWorksheetTiles(invalid, request, null)
        }
    }

    @Test fun memoReusesOrderedRasterDescriptorsWithinTheSameBounds() {
        val memo = WorksheetVisibleTileMemo()
        val request = SheetViewport(3, 32.25, 40.125, 1.0, 832, 720)
        val moved = request.copy(x = 120.5, y = 115.75, width = 848, height = 736)
        val first = memo.plan(request, 5000.0, 5000.0, 1.0, 0.0)
        assertEquals(listOf(0L to 0L, 1L to 0L, 0L to 1L, 1L to 1L),
            first.map { it.key.gridX to it.key.gridY })
        assertSame(first, memo.plan(moved, 5000.0, 5000.0, -1.0, 2.0))
        assertEquals(planWorksheetTiles(moved, 5000.0, 5000.0).visible, first)
    }

    @Test fun memoMissesAtExactRasterEdgesAndKeepsOnlyTheMostRecentGrid() {
        val memo = WorksheetVisibleTileMemo()
        val scale = 73.0 / 997.0
        val origin = WORKSHEET_TILE_EDGE / scale
        val request = SheetViewport(0, origin, origin, scale, WORKSHEET_TILE_EDGE, WORKSHEET_TILE_EDGE)
        fun plan(view: SheetViewport) = memo.plan(view, 100000.0, 100000.0, 0.0, 0.0)

        val aligned = plan(request)
        assertEquals(listOf(WorksheetTileKey(0, scale, 1, 1)), aligned.map { it.key })
        val justBefore = plan(request.copy(x = Math.nextDown(origin)))
        assertEquals(listOf(WorksheetTileKey(0, scale, 0, 1), WorksheetTileKey(0, scale, 1, 1)),
            justBefore.map { it.key })
        val returned = plan(request)
        assertEquals(aligned, returned)
        assertNotSame(aligned, returned)

        // The right boundary crosses exactly 1024 raster pixels while the left tile is unchanged.
        val wider = plan(request.copy(width = request.width + 1))
        assertEquals(listOf(WorksheetTileKey(0, scale, 1, 1), WorksheetTileKey(0, scale, 2, 1)),
            wider.map { it.key })
    }

    @Test fun memoRejectsChangedClippingSheetAndExactScaleEvenInsideOneTile() {
        val memo = WorksheetVisibleTileMemo()
        val request = SheetViewport(0, 650.0, 550.0, 1.0, 128, 128)
        fun plan(view: SheetViewport = request, width: Double = 700.25, height: Double = 600.5) =
            memo.plan(view, width, height, 0.0, 0.0)

        val corner = plan()
        assertEquals(SheetViewport(0, 512.0, 512.0, 1.0, 189, 89), corner.single().viewport)
        assertSame(corner, plan(width = 700.5, height = 600.75))
        val expanded = plan(width = 701.25, height = 601.5)
        assertEquals(corner.single().key, expanded.single().key)
        assertEquals(corner.single().viewport.copy(width = 190, height = 90), expanded.single().viewport)
        assertNotSame(corner, expanded)
        val otherSheet = plan(request.copy(sheet = 1), 701.25, 601.5)
        assertEquals(expanded.single().key.copy(sheet = 1), otherSheet.single().key)
        assertNotSame(expanded, otherSheet)
        val nextScale = Math.nextUp(1.0)
        val zoomed = request.copy(sheet = 1, scale = nextScale)
        val otherScale = plan(zoomed, 701.25, 601.5)
        assertEquals(otherSheet.single().key.copy(scale = nextScale), otherScale.single().key)
        assertEquals(planWorksheetTiles(zoomed, 701.25, 601.5).visible, otherScale)
        assertNotSame(otherSheet, otherScale)
    }

    @Test fun memoRevalidatesHitsAndClearsAfterEmptyDemandOrOwnerReset() {
        val memo = WorksheetVisibleTileMemo()
        val request = SheetViewport(0, 0.0, 0.0, 1.0, 256, 256)
        fun plan(view: SheetViewport = request) = memo.plan(view, 2048.0, 2048.0, 0.0, 0.0)

        val initial = plan()
        assertThrows(IllegalArgumentException::class.java) {
            memo.plan(request, 2048.0, 2048.0, Double.NaN, 0.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(request.copy(width = 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            memo.plan(request, 2048.0, Double.POSITIVE_INFINITY, 0.0, 0.0)
        }
        assertSame(initial, plan())
        assertTrue(plan(request.copy(x = 2048.0)).isEmpty())
        val afterEmpty = plan()
        assertEquals(initial, afterEmpty)
        assertNotSame(initial, afterEmpty)
        memo.clear()
        val afterReset = plan()
        assertEquals(afterEmpty, afterReset)
        assertNotSame(afterEmpty, afterReset)
    }

    @Test fun fringeOnlyKeepsAlignedRingOrderAndChargesOnlyUncachedSlots() {
        val geometry = SheetGeometry(SheetInfo(0, "Sheet", 100, 100, 100, 100, 4096.0, 4096.0))
        val request = SheetViewport(0, 512.0, 512.0, 1.0, 1024, 1024)
        val cached = setOf(WorksheetTileKey(0, 1.0, 3, 0))
        val bytes = 2 * WORKSHEET_TILE_BYTES + WORKSHEET_TILE_BYTES - 1
        for (dx in listOf(1.0, -1.0)) {
            val full = planWorksheetTiles(request, 4096.0, 4096.0, dx, 0.0, bytes, cached)
            assertEquals(4, full.visible.size)
            val fringe = planWorksheetFringe(geometry, request, false, null, dx, 0.0, bytes, cached)
            assertEquals(full.fringe, fringe)
            val expected = if (dx > 0) listOf(3L to 1L, 3L to 2L) else listOf(0L to 0L, 0L to 1L)
            assertEquals(expected, fringe.map { it.key.gridX to it.key.gridY })
        }
    }

    @Test fun fringeOnlyClipsPartialEdgesAndHandlesEmptyDemand() {
        val geometry = SheetGeometry(SheetInfo(0, "Sheet", 100, 100, 100, 100, 700.25, 600.5))
        val request = SheetViewport(0, 0.0, 0.0, 1.0, 512, 512)
        fun fringe(view: SheetViewport, budget: Long): List<WorksheetTile> {
            val result = planWorksheetFringe(geometry, view, false, null, 1.0, 1.0, budget, emptySet())
            assertEquals(planWorksheetTiles(view, 700.25, 600.5, 1.0, 1.0, budget).fringe, result)
            return result
        }
        val corner = fringe(request, WORKSHEET_TILE_BYTES).single()
        assertEquals(SheetViewport(0, 512.0, 512.0, 1.0, 189, 89), corner.viewport)
        assertTrue(fringe(request, 0L).isEmpty())
        assertTrue(fringe(request, WORKSHEET_TILE_BYTES - 1).isEmpty())
        assertTrue(fringe(request.copy(x = 701.0), WORKSHEET_TILE_BYTES).isEmpty())
    }

    @Test fun fractionalRequestIsCoveredByStableExactScaleTiles() {
        val request = SheetViewport(3, 251.25, 94.125, 1.75, 1300, 900)
        val plan = planWorksheetTiles(request, 10000.0, 10000.0)
        val overlap = planWorksheetTiles(request.copy(x = request.x + 30, y = request.y + 20), 10000.0, 10000.0)
        assertEquals(12, plan.visible.size)
        assertTrue(plan.visible.all { tile ->
            tile.viewport.checked() == tile.viewport && tile.viewport.scale == request.scale &&
                tile.viewport.x == tile.pixelLeft / request.scale && tile.viewport.y == tile.pixelTop / request.scale
        })
        val byKey = overlap.visible.associateBy { it.key }
        assertTrue(plan.visible.filter { it.key in byKey }.all { byKey[it.key] == it })
        for (y in 0 until request.height step 31) for (x in 0 until request.width step 31) {
            val px = request.x * request.scale + x
            val py = request.y * request.scale + y
            assertTrue(plan.visible.any { px >= it.pixelLeft && px < it.pixelLeft + it.viewport.width &&
                py >= it.pixelTop && py < it.pixelTop + it.viewport.height })
        }
    }

    @Test fun alignedViewportAtFractionalScaleSelectsOnlyItsOwnTile() {
        val scale = 73.0 / 997.0
        val origin = WORKSHEET_TILE_EDGE / scale
        val request = SheetViewport(0, origin, origin, scale, WORKSHEET_TILE_EDGE, WORKSHEET_TILE_EDGE)

        assertEquals(listOf(WorksheetTileKey(0, scale, 1, 1)),
            planWorksheetTiles(request, 100000.0, 100000.0).visible.map { it.key })
        assertEquals(2, planWorksheetTiles(request.copy(x = Math.nextDown(origin)),
            100000.0, 100000.0).visible.size)
    }

    @Test fun sheetAndScaleArePartOfIdentityAndOwnerRemainsExternal() {
        val request = SheetViewport(1, 0.0, 0.0, 1.0, 100, 100)
        val tile = planWorksheetTiles(request, 1000.0, 1000.0).visible.single()
        assertNotEquals(tile.key, planWorksheetTiles(request.copy(sheet = 2), 1000.0, 1000.0).visible.single().key)
        assertNotEquals(tile.key, planWorksheetTiles(request.copy(scale = 1.0000001), 1000.0, 1000.0).visible.single().key)
        assertEquals(tile.key, planWorksheetTiles(request, 1000.0, 1000.0).visible.single().key)
    }

    @Test fun diagonalAndReverseMotionPrioritizeTheirLeadingCorners() {
        val request = SheetViewport(0, 1024.0, 1024.0, 1.0, 512, 512)
        val forward = planWorksheetTiles(request, 5000.0, 5000.0, 4.0, 2.0, 8L * 512 * 512 * 4)
        val reverse = planWorksheetTiles(request, 5000.0, 5000.0, -4.0, -2.0, 8L * 512 * 512 * 4)
        assertEquals(WorksheetTileKey(0, 1.0, 3, 3), forward.fringe.first().key)
        assertEquals(WorksheetTileKey(0, 1.0, 1, 1), reverse.fringe.first().key)
        assertEquals(forward.visible, reverse.visible)
        assertEquals(8, forward.fringe.size)
        assertEquals(2, planWorksheetTiles(request, 5000.0, 5000.0, 1.0, 1.0, 2L * 512 * 512 * 4).fringe.size)
    }

    @Test fun cachedFringeDoesNotConsumeFreeSlotsAndThinEdgesChargeWholeSlots() {
        val request = SheetViewport(0, 1024.0, 1024.0, 1.0, 512, 512)
        val first = planWorksheetTiles(request, 5000.0, 5000.0, 1.0, 1.0, WORKSHEET_TILE_BYTES).fringe.single()
        val next = planWorksheetTiles(request, 5000.0, 5000.0, 1.0, 1.0, WORKSHEET_TILE_BYTES,
            cachedKeys = setOf(first.key)).fringe.single()
        assertNotEquals(first.key, next.key)
        val thin = SheetViewport(0, 0.0, 512.0, 1.0, 1, 512)
        assertTrue(planWorksheetTiles(thin, 1.0, 5000.0,
            fringeByteAllowance = WORKSHEET_TILE_BYTES - 1).fringe.isEmpty())
        assertEquals(1, planWorksheetTiles(thin, 1.0, 5000.0,
            fringeByteAllowance = WORKSHEET_TILE_BYTES).fringe.size)
    }

    @Test fun fringeContextKeepsOrdinaryExtentAndContainsItsAdmittedTile() {
        val ordinary = SheetViewport(0, 1200.25, 900.5, 1.25, 1120, 2480)
        val tile = planWorksheetTiles(ordinary, 10000.0, 10000.0).visible.last()
        val patch = worksheetFringePatch(tile, ordinary, 10000.0, 10000.0)
        assertEquals(ordinary.width, patch.width)
        assertEquals(ordinary.height, patch.height)
        assertEquals(ordinary.scale, patch.scale, 0.0)
        val left = kotlin.math.round(patch.x * patch.scale).toLong()
        val top = kotlin.math.round(patch.y * patch.scale).toLong()
        assertEquals(0L, left % WORKSHEET_TILE_EDGE)
        assertEquals(0L, top % WORKSHEET_TILE_EDGE)
        assertTrue(tile.pixelLeft >= left && tile.pixelTop >= top &&
            tile.pixelLeft + tile.viewport.width <= left + patch.width &&
            tile.pixelTop + tile.viewport.height <= top + patch.height)
        assertEquals(patch, worksheetFringePatch(tile, ordinary, 10000.0, 10000.0))
    }

    @Test fun skinnyOrdinaryViewExpandsOnlyAsNeededToContainFringeTile() {
        for ((width, height) in listOf(1 to 4096, 4096 to 1)) {
            val ordinary = SheetViewport(0, 1024.0, 1024.0, 1.0, width, height)
            val tile = planWorksheetTiles(ordinary, 10000.0, 10000.0, dx = 1.0, dy = 1.0,
                fringeByteAllowance = WORKSHEET_TILE_BYTES).fringe.single()
            val patch = worksheetFringePatch(tile, ordinary, 10000.0, 10000.0)
            assertEquals(maxOf(width, WORKSHEET_TILE_EDGE), patch.width)
            assertEquals(maxOf(height, WORKSHEET_TILE_EDGE), patch.height)
            assertEquals(patch, patch.checked())
            assertTrue(tile.pixelLeft >= patch.x && tile.pixelLeft + tile.viewport.width <= patch.x + patch.width)
            assertTrue(tile.pixelTop >= patch.y && tile.pixelTop + tile.viewport.height <= patch.y + patch.height)
        }
    }

    @Test fun clipsAtOriginAndSheetEdgeAndDoesNotPrefetchOutsideSheet() {
        val plan = planWorksheetTiles(SheetViewport(0, 0.0, 0.0, 1.0, 512, 512), 700.25, 600.5,
            fringeByteAllowance = 4L * 512 * 512 * 4)
        assertEquals(1, plan.visible.size)
        assertEquals(3, plan.fringe.size)
        assertTrue((plan.visible + plan.fringe).all { it.key.gridX in 0L..1L && it.key.gridY in 0L..1L })
        val corner = plan.fringe.single { it.key.gridX == 1L && it.key.gridY == 1L }
        assertEquals(189, corner.viewport.width)
        assertEquals(89, corner.viewport.height)
        assertTrue(planWorksheetTiles(SheetViewport(0, 800.0, 800.0, 1.0, 1, 1), 700.0, 600.0).visible.isEmpty())
    }

    @Test fun extremeCheckedViewportRemainsBoundedAndExact() {
        val request = SheetViewport(1023, 999999000.125, 999999000.25, 256.0, 4000, 2000)
        val plan = planWorksheetTiles(request, 1e9, 1e9, Double.MAX_VALUE, -Double.MAX_VALUE, 16L * 512 * 512 * 4)
        assertTrue(plan.visible.isNotEmpty())
        assertTrue(plan.visible.size <= 45)
        assertTrue(plan.fringe.size <= 16)
        assertTrue((plan.visible + plan.fringe).all { it.viewport.checked().scale == 256.0 })
    }

    @Test fun patchEnclosesAlignedTilesAndRespectsNativeLimits() {
        val plan = planWorksheetTiles(SheetViewport(2, 100.0, 300.0, 1.5, 800, 600), 5000.0, 5000.0)
        val patch = worksheetTilePatch(plan.visible)!!
        assertEquals(0.0, patch.x, 0.0)
        assertEquals(0.0, patch.y, 0.0)
        assertEquals(1024, patch.width)
        assertEquals(1536, patch.height)
        assertTrue(plan.visible.all { it.pixelLeft + it.viewport.width <= patch.width &&
            it.pixelTop + it.viewport.height <= patch.height })
        val huge = planWorksheetTiles(SheetViewport(2, 1.0, 1.0, 1.0, 4000, 2000), 5000.0, 5000.0)
        assertNull(worksheetTilePatch(huge.visible))
        val patches = worksheetTilePatches(huge.visible)
        assertTrue(patches.size > 1)
        assertEquals(huge.visible, patches.flatMap { it.tiles })
        assertTrue(patches.all { it.viewport.checked() == it.viewport })
        assertNull(worksheetTilePatch(emptyList()))
    }

    @Test fun rejectsInvalidGeometryAndMotion() {
        val request = SheetViewport(0, 0.0, 0.0, 1.0, 1, 1)
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 1e9 + 1)) {
            try {
                planWorksheetTiles(request, invalid, 100.0)
                fail("accepted invalid sheet width: $invalid")
            } catch (_: IllegalArgumentException) { }
        }
        try {
            planWorksheetTiles(request, 100.0, 100.0, dx = Double.NaN)
            fail("accepted invalid motion")
        } catch (_: IllegalArgumentException) { }
    }
}
