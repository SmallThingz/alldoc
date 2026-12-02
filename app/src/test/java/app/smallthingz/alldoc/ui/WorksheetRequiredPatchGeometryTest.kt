package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.state.SheetPosition
import kotlin.math.round
import org.junit.Assert.*
import org.junit.Test

/** Geometry evidence for grouping required tiles; optional prefetch keeps its own context policy. */
class WorksheetRequiredPatchGeometryTest {
    @Test fun visibleDemandFitsOnePatchEvenWhenFirstTileContextsNeedMany() {
        val visible = SheetViewport(0, 2304.0, 2304.0, 1.0, 1080, 1400)
        val ordinary = SheetViewport(0, 2112.0, 2112.0, 1.0, 1464, 2304)
        val tiles = planWorksheetTiles(visible, 10000.0, 10000.0).visible
        assertEquals(12, tiles.size)
        val missing = tiles.toMutableList()
        var oldCount = 0
        while (missing.isNotEmpty()) {
            val patch = worksheetFringePatch(missing.first(), ordinary, 10000.0, 10000.0)
            val left = round(patch.x * patch.scale).toLong()
            val top = round(patch.y * patch.scale).toLong()
            val admitted = missing.filter { it.pixelLeft >= left && it.pixelTop >= top &&
                it.pixelLeft + it.viewport.width <= left + patch.width &&
                it.pixelTop + it.viewport.height <= top + patch.height }
            assertTrue(admitted.isNotEmpty())
            missing.removeAll(admitted.toSet())
            oldCount++
        }
        assertEquals(6, oldCount)
        val grouped = worksheetRequiredTilePatches(tiles, ordinary)
        assertEquals(1, grouped.size)
        assertEquals(tiles, grouped.single().tiles)
        assertEquals(1536, grouped.single().viewport.width)
        assertEquals(2048, grouped.single().viewport.height)
        assertEquals(1.0, grouped.single().viewport.scale, 0.0)
        grouped.single().viewport.checked()
    }

    @Test fun requiredPartitionsStayWithinNativeLimitsAndRetainEveryTile() {
        val request = SheetViewport(0, 1.0, 1.0, 1.0, 4000, 2000)
        val tiles = planWorksheetTiles(request, 10000.0, 10000.0).visible
        assertNull(worksheetTilePatch(tiles))
        val ordinary = SheetViewport(0, 0.0, 0.0, 1.0, 1000, 1800)
        val patches = worksheetRequiredTilePatches(tiles, ordinary)
        assertTrue(patches.size > 1)
        assertEquals(tiles, patches.flatMap { it.tiles })
        for (patch in patches) {
            patch.viewport.checked()
            assertTrue(patch.viewport.width.toLong() * patch.viewport.height <= 1000L * 1800)
            val x = round(patch.viewport.x * patch.viewport.scale).toLong()
            val y = round(patch.viewport.y * patch.viewport.scale).toLong()
            assertTrue(patch.tiles.all { it.pixelLeft >= x && it.pixelTop >= y &&
                it.pixelLeft + it.viewport.width <= x + patch.viewport.width &&
                it.pixelTop + it.viewport.height <= y + patch.viewport.height })
        }
    }

    @Test fun separatedCacheMissesDoNotRasterizeTheCachedMiddle() {
        val ordinary = SheetViewport(0, 0.0, 0.0, 1.0, 2048, 512)
        val row = planWorksheetTiles(ordinary, 4096.0, 512.0).visible
        val missing = listOf(row.first(), row.last())
        val patches = worksheetRequiredTilePatches(missing, ordinary)
        assertEquals(missing, patches.flatMap { it.tiles })
        assertEquals(2L * 512 * 512, patches.sumOf { it.viewport.width.toLong() * it.viewport.height })
    }

    @Test fun sparseDiagonalMissesBudgetRasterAreaAgainstTheEnclosingPatchBaseline() {
        val ordinary = SheetViewport(0, 0.0, 0.0, 1.0, 4096, 1536)
        val grid = planWorksheetTiles(ordinary, 4096.0, 1536.0).visible
        val missing = listOf(grid.first(), grid.last())
        val baseline = requireNotNull(worksheetTilePatch(missing))
        val baselinePixels = baseline.width.toLong() * baseline.height
        val planned = worksheetRequiredTilePatches(missing, ordinary)
        val plannedPixels = planned.sumOf { it.viewport.width.toLong() * it.viewport.height }
        assertEquals(6_291_456L, baselinePixels)
        assertEquals(524_288L, plannedPixels)
        assertTrue(plannedPixels * 5 <= baselinePixels)
    }

    @Test fun sparseRequiredTilesAndSheetEdgesNeverAdmitOtherTiles() {
        val request = SheetViewport(5, 1024.0, 1024.0, 2.0, 1400, 1200)
        val ordinary = SheetViewport(5, 1000.0, 1000.0, 2.0, 1800, 1800)
        val all = planWorksheetTiles(request, 1700.25, 1600.25).visible
        val missing = listOf(all.first(), all.last())
        val patches = worksheetRequiredTilePatches(missing, ordinary)
        assertEquals(missing, patches.flatMap { it.tiles })
        assertTrue(patches.all { it.viewport.width.toLong() * it.viewport.height <= 1800L * 1800 })
        assertTrue(all.any { it.viewport.width < WORKSHEET_TILE_EDGE || it.viewport.height < WORKSHEET_TILE_EDGE })
        assertTrue(worksheetRequiredTilePatches(emptyList(), ordinary).isEmpty())
    }


    @Test fun wholeSetAdmissionPrecedesSparsePrefixPartitioning() {
        val ordinary = SheetViewport(0, 0.0, 0.0, 1.0, 2048, 512)
        val row = planWorksheetTiles(ordinary, 4096.0, 512.0).visible
        val priority = listOf(row[0], row[3], row[1], row[2])
        val partitioned = worksheetRequiredTilePatches(priority.take(2), ordinary)
        assertEquals(2, partitioned.size)
        val complete = worksheetRequiredTilePatches(priority, ordinary).single()
        assertEquals(ordinary, complete.viewport)
        assertEquals("The full set fills the gap without changing priority", priority, complete.tiles)

        val prepared = worksheetPrepareRequiredTilePatch(priority, ordinary)
        val rebuilt = priority.map { it.copy(viewport = it.viewport.copy()) }
        assertEquals(complete, prepared.patch)
        assertSame("Equivalent fresh geometry reuses the prepared patch", prepared.patch,
            worksheetFirstRequiredTilePatch(rebuilt, ordinary.copy(), prepared))
        assertEquals("A prepared prefix cannot stand in for the complete fresh demand", complete,
            worksheetFirstRequiredTilePatch(rebuilt, ordinary, worksheetPrepareRequiredTilePatch(priority.take(2), ordinary)))

        val reordered = rebuilt.reversed()
        assertEquals(reordered, worksheetFirstRequiredTilePatch(reordered, ordinary, prepared).tiles)
        val smaller = ordinary.copy(width = WORKSHEET_TILE_EDGE)
        assertEquals(worksheetRequiredTilePatches(rebuilt, smaller).first(),
            worksheetFirstRequiredTilePatch(rebuilt, smaller, prepared))
        val incompatible = rebuilt.dropLast(1) + rebuilt.last().let { it.copy(key = it.key.copy(sheet = 1)) }
        assertThrows(IllegalArgumentException::class.java) {
            worksheetFirstRequiredTilePatch(incompatible, ordinary, prepared)
        }
    }

    @Test fun splitPreparationReusesOnlyTheCompleteOrderedInputAndPixelLimit() {
        val visible = SheetViewport(0, 0.0, 0.0, 2.0, 2048, 1024)
        val tiles = planWorksheetTiles(visible, 4096.0, 4096.0).visible
        val pixelLimit = 2L * WORKSHEET_TILE_EDGE * WORKSHEET_TILE_EDGE
        val prepared = worksheetPrepareRequiredTilePatch(tiles, visible, pixelLimit)
        val rebuilt = tiles.map { it.copy(viewport = it.viewport.copy()) }
        assertEquals(tiles.take(2), prepared.patch.tiles)
        assertEquals(worksheetRequiredTilePatches(tiles, visible, pixelLimit).first(), prepared.patch)
        assertSame(prepared, worksheetPrepareRequiredTilePatch(rebuilt, visible.copy(), pixelLimit, prepared))

        val changedTail = listOf(rebuilt.dropLast(1), rebuilt.take(2) + rebuilt.drop(2).reversed())
        for (latest in changedTail) {
            val replanned = worksheetPrepareRequiredTilePatch(latest, visible, pixelLimit, prepared)
            assertNotSame(prepared, replanned)
            assertEquals(latest, replanned.missing)
            assertEquals(prepared.patch, replanned.patch)
        }
        val wider = worksheetPrepareRequiredTilePatch(rebuilt, visible, pixelLimit * 2, prepared)
        assertEquals(tiles.take(4), wider.patch.tiles)
        assertNotSame(prepared, worksheetPrepareRequiredTilePatch(rebuilt, visible.copy(x = 1.0), pixelLimit, prepared))

        val incompatible = rebuilt.dropLast(1) + rebuilt.last().let { it.copy(key = it.key.copy(sheet = 1)) }
        assertThrows(IllegalArgumentException::class.java) {
            worksheetPrepareRequiredTilePatch(incompatible, visible, pixelLimit, prepared)
        }
    }

    @Test fun retainedFourKTransitionFitsFourBatchesUnderTheSameThreeBufferBudget() {
        val position = SheetPosition(sheet = 0, x = 0.0, y = 0.0, zoom = 2f)
        val current = SheetViewport(0, 0.0, 0.0, 2.0, 3840, 2000)
        val ordinary = worksheetRequest(position, 3840.0, 2000.0, 1.0)
        assertEquals(current.copy(width = 3894, height = 2054), ordinary)
        val oldTiles = planWorksheetTiles(current.copy(scale = 1.0), 4096.0, 4096.0).visible
        val newTiles = planWorksheetTiles(current, 4096.0, 4096.0).visible
        assertEquals(32, oldTiles.size)
        assertEquals(32, newTiles.size)
        val cap = 96L * 1024 * 1024
        val protected = (oldTiles.size + newTiles.size) * WORKSHEET_TILE_BYTES
        assertEquals(95_979_312L, worksheetRequiredPatchReserve(ordinary))
        assertTrue(protected > maxOf(newTiles.size * WORKSHEET_TILE_BYTES, cap - worksheetRequiredPatchReserve(ordinary)))
        val limit = worksheetRetainedTransitionPixelLimit(cap, protected)
        assertEquals(2_796_202L, limit)
        val patches = worksheetRequiredTilePatches(newTiles, ordinary, limit)
        assertEquals(4, patches.size)
        assertEquals(newTiles, patches.flatMap { it.tiles })
        for (patch in patches) {
            assertEquals(4096, patch.viewport.width)
            assertEquals(512, patch.viewport.height)
            assertEquals(92_274_688L, protected + worksheetRequiredPatchReserve(patch.viewport))
            assertTrue(protected + worksheetRequiredPatchReserve(patch.viewport) <= cap)
        }

        val lowRamCap = 24L * 1024 * 1024
        val minimumBatch = current.copy(width = WORKSHEET_TILE_EDGE, height = WORKSHEET_TILE_EDGE)
        val minimumReserve = worksheetRequiredPatchReserve(minimumBatch)
        val limitAtExactFit = worksheetRetainedTransitionPixelLimit(lowRamCap, lowRamCap - minimumReserve)
        assertEquals(WORKSHEET_TILE_EDGE.toLong() * WORKSHEET_TILE_EDGE, limitAtExactFit)
        val limitOneByteOver = worksheetRetainedTransitionPixelLimit(lowRamCap, lowRamCap - minimumReserve + 1)
        assertThrows(IllegalArgumentException::class.java) {
            worksheetPrepareRequiredTilePatch(newTiles, ordinary, limitOneByteOver)
        }
    }

    @Test fun incrementalBoundsPreserveExactPartitionsAcrossScaleEdgesAndPriorityOrders() {
        var cases = 0
        for (scale in listOf(.0625, .75, 1.0, 2.0, 2.6312501430511475, 256.0)) {
            val sheetWidth = 1700.25 / scale
            val sheetHeight = 1600.25 / scale
            val whole = SheetViewport(5, 0.0, 0.0, scale, 1800, 1800)
            val tiles = planWorksheetTiles(whole, sheetWidth, sheetHeight).visible
            val inputs = listOf(emptyList(), tiles, tiles.reversed(),
                tiles.filterIndexed { index, _ -> index % 2 == 0 },
                listOf(tiles.first(), tiles.last()),
                listOf(tiles.first(), tiles.last()) + tiles.drop(1).dropLast(1))
            for ((width, height) in listOf(512 to 512, 1000 to 1800, 1800 to 1800)) {
                val ordinary = whole.copy(width = width, height = height)
                for (input in inputs) {
                    val expected = previousRequiredTilePatches(input, ordinary)
                    val actual = worksheetRequiredTilePatches(input, ordinary)
                    assertEquals("scale=$scale envelope=$width x $height input=${input.size}", expected, actual)
                    assertEquals(input, actual.flatMap { it.tiles })
                    actual.forEach { it.viewport.checked() }
                    cases++
                }
            }
            for (bad in listOf(tiles.first().copy(key = tiles.first().key.copy(sheet = 6)),
                tiles.first().copy(key = tiles.first().key.copy(scale = scale / 2)))) {
                for (input in listOf(listOf(bad), listOf(tiles.first(), bad))) {
                    assertThrows(IllegalArgumentException::class.java) { previousRequiredTilePatches(input, whole) }
                    assertThrows(IllegalArgumentException::class.java) { worksheetRequiredTilePatches(input, whole) }
                }
            }
        }
        assertEquals(108, cases)
    }

    @Test fun planningReadsTileInputLinearlyForWholeAndPartitionedDemands() {
        class CountedTiles(private val values: List<WorksheetTile>) : AbstractList<WorksheetTile>() {
            var reads = 0
            override val size: Int get() = values.size
            override fun get(index: Int): WorksheetTile { reads++; return values[index] }
        }
        val visible = SheetViewport(0, 2304.0, 2304.0, 1.0, 1080, 1400)
        val wholeEnvelope = SheetViewport(0, 2112.0, 2112.0, 1.0, 1464, 2304)
        val tiles = planWorksheetTiles(visible, 10000.0, 10000.0).visible
        for (ordinary in listOf(wholeEnvelope, wholeEnvelope.copy(width = 512, height = 512))) {
            val referenceInput = CountedTiles(tiles)
            val expected = previousRequiredTilePatches(referenceInput, ordinary)
            val input = CountedTiles(tiles)
            val actual = worksheetRequiredTilePatches(input, ordinary)
            assertEquals(expected, actual)
            assertTrue("The old repeated scans must exceed the new access budget", referenceInput.reads > 3 * tiles.size)
            assertTrue("At most two passes plus a bounded margin; no input rescans per growing group",
                input.reads <= 3 * tiles.size)
        }
    }

    /** Groups only required tiles while retaining the existing ordinary-patch memory envelope. */
    private fun previousRequiredTilePatches(
        tiles: List<WorksheetTile>,
        ordinary: SheetViewport,
    ): List<WorksheetTilePatch> {
        ordinary.checked()
        val maxPixels = maxOf(WORKSHEET_TILE_EDGE, ordinary.width).toLong() *
            maxOf(WORKSHEET_TILE_EDGE, ordinary.height)
        fun bounded(group: List<WorksheetTile>): SheetViewport? {
            if (group.any { it.key.sheet != ordinary.sheet || it.key.scale != ordinary.scale }) return null
            val patch = worksheetTilePatch(group) ?: return null
            // A cache hit between distant misses should not consume a full raster pass.
            // Allow a single tile of context for partial edges or a small interior gap.
            val requestedPixels = group.sumOf { it.viewport.width.toLong() * it.viewport.height }
            val contextPixels = WORKSHEET_TILE_EDGE.toLong() * WORKSHEET_TILE_EDGE
            return patch.takeIf { it.width.toLong() * it.height <= minOf(maxPixels, requestedPixels + contextPixels) }
        }
        if (tiles.isEmpty()) return emptyList()
        bounded(tiles)?.let { return listOf(WorksheetTilePatch(it, tiles.toList())) }
        val result = ArrayList<WorksheetTilePatch>()
        var group = ArrayList<WorksheetTile>()
        for (tile in tiles) {
            if (group.isNotEmpty() && bounded(group + tile) == null) {
                result.add(WorksheetTilePatch(checkNotNull(bounded(group)), group))
                group = ArrayList()
            }
            group.add(tile)
            require(bounded(group) != null) { "Invalid required worksheet tile" }
        }
        if (group.isNotEmpty()) result.add(WorksheetTilePatch(checkNotNull(bounded(group)), group))
        return result
    }
}
