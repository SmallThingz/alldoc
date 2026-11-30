package app.smallthingz.alldoc.engine

/** Measured page-normalized geometry; deliberately has no logical text offsets. */
data class PageSearchBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())
        require(left >= 0f && top >= 0f && right <= 1f && bottom <= 1f && right > left && bottom > top)
    }
}

/** Opaque platform stream identity. Neither value is an offset into an exported UTF-16 String. */
data class NativePageMatchId(val ordinal: Int, val textStartIndex: Int) {
    init { require(ordinal >= 0 && textStartIndex >= 0) }
}

/** Only compact IDs survive a page scan. Geometry is returned for one verified selected ID.
 * Counts cover located platform matches, not text with no measurable page bounds. */
data class NativePageSearchResult(
    val matches: List<NativePageMatchId>,
    val truncated: Boolean,
    val selectedBounds: List<PageSearchBounds> = emptyList(),
) {
    companion object { const val MAX_MATCHES = 10000 }
}
