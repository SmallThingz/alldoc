package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.SheetViewport

private const val WORKSHEET_REQUIRED_PATCH_BYTES_PER_PIXEL = 3L * 4L

internal fun worksheetRequiredPatchReserve(patch: SheetViewport): Long =
    patch.width.toLong() * patch.height * WORKSHEET_REQUIRED_PATCH_BYTES_PER_PIXEL

internal fun worksheetRetainedTransitionPixelLimit(budget: Long, protectedBytes: Long): Long =
    (budget - protectedBytes).coerceAtLeast(0L) / WORKSHEET_REQUIRED_PATCH_BYTES_PER_PIXEL

internal data class WorksheetPreparedRequiredPatch(
    val ordinary: SheetViewport,
    val missing: List<WorksheetTile>,
    val pixelLimit: Long,
    val patch: WorksheetTilePatch,
)

internal fun worksheetFirstRequiredTilePatch(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
    prepared: WorksheetPreparedRequiredPatch?,
): WorksheetTilePatch = worksheetPrepareRequiredTilePatch(tiles, ordinary, prepared = prepared).patch

internal fun worksheetPrepareRequiredTilePatch(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
    pixelLimit: Long = Long.MAX_VALUE,
    prepared: WorksheetPreparedRequiredPatch? = null,
): WorksheetPreparedRequiredPatch {
    if (prepared != null && prepared.ordinary == ordinary &&
        prepared.pixelLimit == pixelLimit && prepared.missing == tiles) return prepared
    val first = worksheetRequiredTilePatches(tiles, ordinary, pixelLimit, firstOnly = true).first()
    return WorksheetPreparedRequiredPatch(ordinary, tiles, pixelLimit, first)
}

/** Groups only required tiles while retaining the existing ordinary-patch memory envelope. */
internal fun worksheetRequiredTilePatches(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
    pixelLimit: Long = Long.MAX_VALUE,
): List<WorksheetTilePatch> = worksheetRequiredTilePatches(tiles, ordinary, pixelLimit, firstOnly = false)

private fun worksheetRequiredTilePatches(
    tiles: List<WorksheetTile>,
    ordinary: SheetViewport,
    pixelLimit: Long,
    firstOnly: Boolean,
): List<WorksheetTilePatch> {
    ordinary.checked()
    if (tiles.isEmpty()) return emptyList()
    val bounds = RequiredWorksheetBounds(ordinary, pixelLimit)
    // Admission is not prefix-monotone: later tiles can fill an initially sparse gap.
    for (tile in tiles) bounds.add(tile)
    bounds.patch()?.let { return listOf(WorksheetTilePatch(it, tiles.toList())) }
    bounds.reset()
    val result = ArrayList<WorksheetTilePatch>()
    var group: ArrayList<WorksheetTile>? = ArrayList()
    var groupPatch: SheetViewport? = null
    for (tile in tiles) {
        var next = bounds.tryAdd(tile)
        if (groupPatch != null && next == null) {
            group?.let { result.add(WorksheetTilePatch(checkNotNull(groupPatch), it)) }
            // Validate the remaining partitions even when only the first one is returned.
            group = if (firstOnly) null else ArrayList()
            bounds.reset()
            next = bounds.tryAdd(tile)
        }
        require(next != null) { "Invalid required worksheet tile" }
        group?.add(tile)
        groupPatch = next
    }
    group?.let { result.add(WorksheetTilePatch(checkNotNull(groupPatch), it)) }
    return result
}

/** One request-local accumulator; no raster/cache ownership or cross-request state. */
private class RequiredWorksheetBounds(private val ordinary: SheetViewport, pixelLimit: Long) {
    private val maxPixels = minOf(pixelLimit, maxOf(WORKSHEET_TILE_EDGE, ordinary.width).toLong() *
        maxOf(WORKSHEET_TILE_EDGE, ordinary.height))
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
