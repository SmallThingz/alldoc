package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetViewport

internal data class WorksheetPreparedRequiredPatch(
    val ordinary: SheetViewport,
    val patch: WorksheetTilePatch,
)

internal fun worksheetFirstRequiredTilePatch(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
    prepared: WorksheetPreparedRequiredPatch?,
): WorksheetTilePatch {
    // The prepared batch covers the entire fresh missing list in the same order and envelope.
    if (prepared != null && prepared.ordinary == ordinary && prepared.patch.tiles == tiles) return prepared.patch
    return worksheetRequiredTilePatches(tiles, ordinary).first()
}

/** Groups only required tiles while retaining the existing ordinary-patch memory envelope. */
internal fun worksheetRequiredTilePatches(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
): List<WorksheetTilePatch> {
    ordinary.checked()
    if (tiles.isEmpty()) return emptyList()
    val bounds = RequiredWorksheetBounds(ordinary)
    // Admission is not prefix-monotone: later tiles can fill an initially sparse gap.
    for (tile in tiles) bounds.add(tile)
    bounds.patch()?.let { return listOf(WorksheetTilePatch(it, tiles.toList())) }
    bounds.reset()
    val result = ArrayList<WorksheetTilePatch>()
    var group = ArrayList<WorksheetTile>()
    var groupPatch: SheetViewport? = null
    for (tile in tiles) {
        var next = bounds.tryAdd(tile)
        if (group.isNotEmpty() && next == null) {
            result.add(WorksheetTilePatch(checkNotNull(groupPatch), group))
            group = ArrayList()
            bounds.reset()
            next = bounds.tryAdd(tile)
        }
        require(next != null) { "Invalid required worksheet tile" }
        group.add(tile)
        groupPatch = next
    }
    if (group.isNotEmpty()) result.add(WorksheetTilePatch(checkNotNull(groupPatch), group))
    return result
}

/** One request-local accumulator; no raster/cache ownership or cross-request state. */
private class RequiredWorksheetBounds(private val ordinary: SheetViewport) {
    private val maxPixels = maxOf(WORKSHEET_TILE_EDGE, ordinary.width).toLong() *
        maxOf(WORKSHEET_TILE_EDGE, ordinary.height)
    private var left = Long.MAX_VALUE
    private var top = Long.MAX_VALUE
    private var right = Long.MIN_VALUE
    private var bottom = Long.MIN_VALUE
    private var requestedPixels = 0L
    private var compatible = true

    fun reset() {
        left = Long.MAX_VALUE; top = Long.MAX_VALUE
        right = Long.MIN_VALUE; bottom = Long.MIN_VALUE
        requestedPixels = 0L; compatible = true
    }

    fun add(tile: WorksheetTile) {
        compatible = compatible && tile.key.sheet == ordinary.sheet && tile.key.scale == ordinary.scale
        left = minOf(left, tile.pixelLeft); top = minOf(top, tile.pixelTop)
        right = maxOf(right, tile.pixelLeft + tile.viewport.width)
        bottom = maxOf(bottom, tile.pixelTop + tile.viewport.height)
        requestedPixels += tile.viewport.width.toLong() * tile.viewport.height
    }

    fun patch(): SheetViewport? {
        if (!compatible) return null
        val width = right - left; val height = bottom - top
        if (width !in 1..SheetViewport.MAX_EDGE.toLong() || height !in 1..SheetViewport.MAX_EDGE.toLong() ||
            width * height > SheetViewport.MAX_PIXELS) return null
        val patch = SheetViewport(ordinary.sheet, left / ordinary.scale, top / ordinary.scale,
            ordinary.scale, width.toInt(), height.toInt()).checked()
        // Preserve the ordinary envelope and one tile of context for gaps/partial edges.
        val contextPixels = WORKSHEET_TILE_EDGE.toLong() * WORKSHEET_TILE_EDGE
        return patch.takeIf { width * height <= minOf(maxPixels, requestedPixels + contextPixels) }
    }

    fun tryAdd(tile: WorksheetTile): SheetViewport? {
        val oldLeft = left; val oldTop = top; val oldRight = right; val oldBottom = bottom
        val oldPixels = requestedPixels; val oldCompatible = compatible
        add(tile)
        val next = patch()
        if (next == null) {
            left = oldLeft; top = oldTop; right = oldRight; bottom = oldBottom
            requestedPixels = oldPixels; compatible = oldCompatible
        }
        return next
    }
}
