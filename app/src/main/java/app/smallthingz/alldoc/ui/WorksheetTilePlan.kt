package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetViewport
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

internal const val WORKSHEET_TILE_EDGE = 512
internal const val WORKSHEET_TILE_BYTES = 4L * WORKSHEET_TILE_EDGE * WORKSHEET_TILE_EDGE

/** Recovers an integer raster origin only when it reconstructs the original coordinate exactly. */
internal fun worksheetAlignedPixel(origin: Double, scale: Double): Double? {
    val pixel = round(origin * scale)
    return pixel.takeIf { it.isFinite() && it / scale == origin }
}

/** Document identity and revision are owned by the caller, outside this key. */
internal data class WorksheetTileKey(val sheet: Int, val scale: Double, val gridX: Long, val gridY: Long)

internal data class WorksheetTile(
    val key: WorksheetTileKey,
    val pixelLeft: Long,
    val pixelTop: Long,
    val viewport: SheetViewport,
)

internal data class WorksheetTilePlan(val visible: List<WorksheetTile>, val fringe: List<WorksheetTile>)

private fun validateWorksheetTilePlan(request: SheetViewport, sheetWidth: Double, sheetHeight: Double,
    dx: Double, dy: Double, fringeByteAllowance: Long) {
    request.checked()
    require(sheetWidth.isFinite() && sheetWidth in 0.0..1e9 &&
        sheetHeight.isFinite() && sheetHeight in 0.0..1e9 &&
        dx.isFinite() && dy.isFinite() && fringeByteAllowance >= 0) { "Invalid worksheet tile plan" }
}

internal fun planFrozenWorksheetTiles(geometry: SheetGeometry, request: SheetViewport, safePaneHeight: Double?,
    dx: Double = 0.0, dy: Double = 0.0, fringeByteAllowance: Long = 0L,
    cachedKeys: Set<WorksheetTileKey> = emptySet()): WorksheetTilePlan {
    val fringe = worksheetRing(request, geometry.sheet.width, geometry.sheet.height, dx, dy,
        fringeByteAllowance, cachedKeys, visible = null)
    val visible = frozenVisibleTiles(geometry, request, safePaneHeight)
    return WorksheetTilePlan(visible, excludePinnedTiles(fringe, visible))
}

private fun frozenVisibleTiles(geometry: SheetGeometry, request: SheetViewport, safePaneHeight: Double?) =
    // Preserve first-pane order without constructing duplicate tile/viewport descriptors.
    worksheetUpperTiles(geometry, worksheetPaneRequests(geometry, request, true, safePaneHeight), emptySet())

private fun excludePinnedTiles(fringe: List<WorksheetTile>, visible: List<WorksheetTile>): List<WorksheetTile> {
    if (fringe.isEmpty()) return fringe
    val required = visible.mapTo(HashSet()) { it.key }
    return fringe.filter { it.key !in required }
}

internal fun planWorksheetFringe(geometry: SheetGeometry, request: SheetViewport, frozen: Boolean,
    safePaneHeight: Double?, dx: Double, dy: Double, fringeByteAllowance: Long,
    cachedKeys: Set<WorksheetTileKey>, admittedVisible: List<WorksheetTile>? = null): List<WorksheetTile> {
    val fringe = worksheetRing(request, geometry.sheet.width, geometry.sheet.height, dx, dy,
        fringeByteAllowance, cachedKeys, visible = null)
    if (!frozen || fringe.isEmpty()) return fringe
    // Exclude after budget selection, without backfilling a removed pinned tile.
    // A supplied plan must match current geometry, request and safe seam; the model revalidates it here.
    return excludePinnedTiles(fringe, admittedVisible ?: frozenVisibleTiles(geometry, request, safePaneHeight))
}

/**
 * Plans the request's intersection with the sheet. Pixel coordinates are anchored at the sheet
 * origin, so overlapping requests at the same exact scale share keys and raster geometry.
 * dx and dy describe movement in sheet coordinates; they only affect fringe order.
 */
internal fun planWorksheetTiles(
    request: SheetViewport,
    sheetWidth: Double,
    sheetHeight: Double,
    dx: Double = 0.0,
    dy: Double = 0.0,
    fringeByteAllowance: Long = 0,
    cachedKeys: Set<WorksheetTileKey> = emptySet(),
): WorksheetTilePlan {
    val visible = ArrayList<WorksheetTile>()
    val fringe = worksheetRing(request, sheetWidth, sheetHeight, dx, dy, fringeByteAllowance, cachedKeys, visible)
    return WorksheetTilePlan(visible, fringe)
}

/** A single visible grid for unfrozen demand. Stores raster descriptors only. */
internal class WorksheetVisibleTileMemo {
    private data class Entry(val grid: WorksheetTileGrid, val tiles: List<WorksheetTile>)
    private var entry: Entry? = null

    fun plan(request: SheetViewport, sheetWidth: Double, sheetHeight: Double,
        dx: Double, dy: Double): List<WorksheetTile> {
        validateWorksheetTilePlan(request, sheetWidth, sheetHeight, dx, dy, fringeByteAllowance = 0L)
        val grid = worksheetTileGrid(request, sheetWidth, sheetHeight)
        if (grid == null) {
            clear()
            return emptyList()
        }
        val previous = entry
        if (previous != null && previous.grid == grid) return previous.tiles
        val tiles = buildList { grid.appendVisibleTo(this) }
        entry = Entry(grid, tiles)
        return tiles
    }

    fun clear() { entry = null }
}

private data class WorksheetTileGrid(
    val sheet: Int, val scale: Double, val sheetRight: Long, val sheetBottom: Long,
    val firstX: Long, val firstY: Long, val lastX: Long, val lastY: Long,
) {
    fun key(x: Long, y: Long) = WorksheetTileKey(sheet, scale, x, y)

    fun tile(key: WorksheetTileKey): WorksheetTile {
        val px = key.gridX * WORKSHEET_TILE_EDGE
        val py = key.gridY * WORKSHEET_TILE_EDGE
        val width = minOf(WORKSHEET_TILE_EDGE.toLong(), sheetRight - px).toInt()
        val height = minOf(WORKSHEET_TILE_EDGE.toLong(), sheetBottom - py).toInt()
        return WorksheetTile(key, px, py, SheetViewport(sheet, px / scale, py / scale, scale, width, height).checked())
    }

    fun appendVisibleTo(visible: MutableList<WorksheetTile>) {
        for (y in firstY..lastY) for (x in firstX..lastX) visible.add(tile(key(x, y)))
    }
}

private fun worksheetTileGrid(request: SheetViewport, sheetWidth: Double, sheetHeight: Double): WorksheetTileGrid? {
    val scale = request.scale
    val sheetRight = ceil(sheetWidth * scale).toLong()
    val sheetBottom = ceil(sheetHeight * scale).toLong()
    val left = worksheetAlignedPixel(request.x, scale) ?: request.x * scale
    val top = worksheetAlignedPixel(request.y, scale) ?: request.y * scale
    val right = minOf(left + request.width, sheetWidth * scale)
    val bottom = minOf(top + request.height, sheetHeight * scale)
    if (left >= right || top >= bottom) return null

    return WorksheetTileGrid(request.sheet, scale, sheetRight, sheetBottom,
        floor(left / WORKSHEET_TILE_EDGE).toLong(), floor(top / WORKSHEET_TILE_EDGE).toLong(),
        ceil(right / WORKSHEET_TILE_EDGE).toLong() - 1, ceil(bottom / WORKSHEET_TILE_EDGE).toLong() - 1)
}

internal fun worksheetUpperTiles(geometry: SheetGeometry, panes: List<SheetViewport>,
    ordinary: Set<WorksheetTileKey>): List<WorksheetTile> {
    val width = geometry.sheet.width
    val height = geometry.sheet.height
    val seen = HashSet<WorksheetTileKey>()
    val tiles = ArrayList<WorksheetTile>()
    for (pane in panes) {
        validateWorksheetTilePlan(pane, width, height, dx = 0.0, dy = 0.0, fringeByteAllowance = 0L)
        val grid = worksheetTileGrid(pane, width, height) ?: continue
        for (y in grid.firstY..grid.lastY) for (x in grid.firstX..grid.lastX) {
            val key = grid.key(x, y)
            if (key !in ordinary && seen.add(key)) tiles.add(grid.tile(key))
        }
    }
    return tiles
}

private fun worksheetRing(request: SheetViewport, sheetWidth: Double, sheetHeight: Double,
    dx: Double, dy: Double, fringeByteAllowance: Long, cachedKeys: Set<WorksheetTileKey>,
    visible: MutableList<WorksheetTile>?): List<WorksheetTile> {
    validateWorksheetTilePlan(request, sheetWidth, sheetHeight, dx, dy, fringeByteAllowance)
    if (visible == null && fringeByteAllowance < WORKSHEET_TILE_BYTES) return emptyList()
    val grid = worksheetTileGrid(request, sheetWidth, sheetHeight) ?: return emptyList()
    val firstX = grid.firstX
    val firstY = grid.firstY
    val lastX = grid.lastX
    val lastY = grid.lastY
    val maxX = (grid.sheetRight - 1) / WORKSHEET_TILE_EDGE
    val maxY = (grid.sheetBottom - 1) / WORKSHEET_TILE_EDGE

    if (visible != null) grid.appendVisibleTo(visible)
    if (fringeByteAllowance < WORKSHEET_TILE_BYTES) return emptyList()

    val candidates = ArrayList<Pair<Long, Long>>()
    for (y in maxOf(0, firstY - 1)..minOf(maxY, lastY + 1)) {
        for (x in maxOf(0, firstX - 1)..minOf(maxX, lastX + 1)) {
            if (x !in firstX..lastX || y !in firstY..lastY) candidates.add(x to y)
        }
    }
    // Normalize before the dot product so very large finite movement cannot overflow.
    val magnitude = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
    val vx = if (magnitude == 0.0) 0.0 else dx / magnitude
    val vy = if (magnitude == 0.0) 0.0 else dy / magnitude
    fun direction(x: Long, y: Long): Double {
        val ox = when { x < firstX -> -1.0; x > lastX -> 1.0; else -> 0.0 }
        val oy = when { y < firstY -> -1.0; y > lastY -> 1.0; else -> 0.0 }
        return ox * vx + oy * vy
    }
    candidates.sortWith(compareByDescending<Pair<Long, Long>> { direction(it.first, it.second) }
        .thenBy { it.second }.thenBy { it.first })
    val fringe = ArrayList<WorksheetTile>()
    var remaining = fringeByteAllowance
    for ((x, y) in candidates) {
        if (remaining < WORKSHEET_TILE_BYTES) break
        val candidate = grid.key(x, y)
        if (candidate in cachedKeys) continue
        fringe.add(grid.tile(candidate))
        remaining -= WORKSHEET_TILE_BYTES
    }
    return fringe
}

/** An aligned enclosing patch, or null when the tiles cannot fit one native render. */
internal fun worksheetTilePatch(tiles: List<WorksheetTile>): SheetViewport? {
    if (tiles.isEmpty()) return null
    val first = tiles.first()
    if (tiles.any { it.key.sheet != first.key.sheet || it.key.scale != first.key.scale }) return null
    val left = tiles.minOf { it.pixelLeft }
    val top = tiles.minOf { it.pixelTop }
    val right = tiles.maxOf { it.pixelLeft + it.viewport.width }
    val bottom = tiles.maxOf { it.pixelTop + it.viewport.height }
    val width = right - left
    val height = bottom - top
    if (width !in 1..SheetViewport.MAX_EDGE.toLong() || height !in 1..SheetViewport.MAX_EDGE.toLong() ||
        width * height > SheetViewport.MAX_PIXELS) return null
    return SheetViewport(first.key.sheet, left / first.key.scale, top / first.key.scale, first.key.scale,
        width.toInt(), height.toInt()).checked()
}

internal data class WorksheetTilePatch(val viewport: SheetViewport, val tiles: List<WorksheetTile>)

/** Partition in caller priority order when a full set exceeds native render limits. */
internal fun worksheetTilePatches(tiles: List<WorksheetTile>): List<WorksheetTilePatch> {
    val result = ArrayList<WorksheetTilePatch>()
    var group = ArrayList<WorksheetTile>()
    for (tile in tiles) {
        if (worksheetTilePatch(group + tile) == null && group.isNotEmpty()) {
            result.add(WorksheetTilePatch(checkNotNull(worksheetTilePatch(group)), group))
            group = ArrayList()
        }
        group.add(tile)
        require(worksheetTilePatch(group) != null) { "Invalid worksheet tile" }
    }
    if (group.isNotEmpty()) result.add(WorksheetTilePatch(checkNotNull(worksheetTilePatch(group)), group))
    return result
}

/** A deterministic ordinary-view-sized context for ahead supply. Only admitted full tiles
 * are cropped from it; cached neighbors are never reclassified by optional work. */
internal fun worksheetFringePatch(tile: WorksheetTile, ordinary: SheetViewport,
    sheetWidth: Double, sheetHeight: Double): SheetViewport {
    ordinary.checked()
    require(tile.key.sheet == ordinary.sheet && tile.key.scale == ordinary.scale)
    fun axis(start: Long, length: Int, extent: Int, sheetEnd: Long): Pair<Long, Int> {
        val desired = maxOf(WORKSHEET_TILE_EDGE, extent)
        val lowest = ceil(maxOf(0L, start + length - desired).toDouble() / WORKSHEET_TILE_EDGE).toLong()
        val highest = start / WORKSHEET_TILE_EDGE
        val ideal = kotlin.math.round((start - (desired - length) / 2.0) / WORKSHEET_TILE_EDGE).toLong()
        val left = ideal.coerceIn(lowest, highest) * WORKSHEET_TILE_EDGE
        return left to minOf(desired.toLong(), sheetEnd - left).toInt()
    }
    val (left, width) = axis(tile.pixelLeft, tile.viewport.width, ordinary.width, ceil(sheetWidth * ordinary.scale).toLong())
    val (top, height) = axis(tile.pixelTop, tile.viewport.height, ordinary.height, ceil(sheetHeight * ordinary.scale).toLong())
    return SheetViewport(ordinary.sheet, left / ordinary.scale, top / ordinary.scale,
        ordinary.scale, width, height).checked()
}
