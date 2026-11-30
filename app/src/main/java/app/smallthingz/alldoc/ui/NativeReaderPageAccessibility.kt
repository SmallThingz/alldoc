package app.smallthingz.alldoc.ui

import android.graphics.PointF
import android.graphics.RectF
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope

/** Normalized source bounds visible through the same crop/rotation/zoom used to paint the page. */
internal fun nativeAccessiblePageRegion(width: Int, height: Int, source: RectF, visible: RectF,
    sourceAt: (PointF) -> PointF): RectF? {
    if (width <= 0 || height <= 0 || visible.width() <= 0f || visible.height() <= 0f) return null
    val points = listOf(PointF(visible.left, visible.top), PointF(visible.right, visible.top),
        PointF(visible.left, visible.bottom), PointF(visible.right, visible.bottom)).map(sourceAt)
    val left = maxOf(source.left, points.minOf { it.x }).coerceIn(0f, width.toFloat())
    val top = maxOf(source.top, points.minOf { it.y }).coerceIn(0f, height.toFloat())
    val right = minOf(source.right, points.maxOf { it.x }).coerceIn(0f, width.toFloat())
    val bottom = minOf(source.bottom, points.maxOf { it.y }).coerceIn(0f, height.toFloat())
    if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite() || left >= right || top >= bottom) return null
    return RectF(left / width, top / height, right / width, bottom / height)
}

/** Measured runs intersect the painted viewport. Explicit whole-page metadata is separately
 * qualified in spoken semantics; an empty measured layout never implies that fallback. */
internal fun nativeAccessiblePageExcerpt(page: PageText, region: RectF): String? =
    nativeAccessiblePageExcerpt(page, listOf(region))

internal fun nativeAccessiblePageExcerpt(page: PageText, visible: List<RectF>): String? {
    if (!page.complete) return null
    val regions = visible.filter { it.width().isFinite() && it.height().isFinite() && it.width() > 0f && it.height() > 0f }
    if (regions.isEmpty()) return null
    if (page.scope == PageTextScope.WHOLE_PAGE) {
        val end = page.graphemes.floor(minOf(page.text.length, ACCESSIBLE_PAGE_CHARACTERS - ACCESSIBLE_PAGE_OMISSION.length))
        val excerpt = page.text.substring(0, end) + if (end < page.text.length) ACCESSIBLE_PAGE_OMISSION else ""
        return excerpt.takeIf { it.isNotBlank() }
    }
    val runs = page.boxes.filter { box ->
        regions.any { box.left < it.right && box.right > it.left && box.top < it.bottom && box.bottom > it.top }
    }.sortedWith(compareBy({ it.start }, { it.end }))
    if (runs.isEmpty()) return null
    val out = StringBuilder()
    val limit = ACCESSIBLE_PAGE_CHARACTERS - ACCESSIBLE_PAGE_OMISSION.length
    fun appendRange(start: Int, end: Int): Boolean {
        val until = page.graphemes.floor(minOf(end, start + limit - out.length))
        if (until > start) out.append(page.text, start, until)
        return until == end
    }
    var end = -1
    var truncated = false
    for (run in runs) {
        val runStart = page.graphemes.floor(run.start)
        val runEnd = page.graphemes.ceiling(run.end)
        if (runEnd <= end) continue
        if (out.length >= limit) { truncated = true; break }
        if (end >= 0 && runStart > end) {
            if ((end until runStart).all { page.text[it].isWhitespace() }) {
                if (!appendRange(end, runStart)) { truncated = true; break }
            } else out.append('\n')
        }
        if (!appendRange(maxOf(runStart, end), runEnd)) { truncated = true; break }
        end = runEnd
    }
    if (truncated) out.append(ACCESSIBLE_PAGE_OMISSION)
    return out.toString().takeIf { it.isNotBlank() }
}

internal const val ACCESSIBLE_PAGE_CHARACTERS = 8_192
internal const val ACCESSIBLE_PAGE_OMISSION = "\n[More page text omitted]"

/** One provider description entry, prepared with the excerpt on the projection worker. */
internal fun accessiblePageDescription(index: Int, scope: PageTextScope, excerpt: String): String {
    val qualification = if (scope == PageTextScope.WHOLE_PAGE)
        "Whole-page text excerpt; may include text outside the visible area" else "Page text excerpt"
    return "Page ${index + 1}\n$qualification\n$excerpt"
}


internal fun nativePageRenderDescription(index: Int, hasImage: Boolean, failed: Boolean): String {
    val status = when {
        failed && !hasImage -> "Unavailable, tap to retry"
        failed -> "Detail unavailable"
        hasImage -> "Ready"
        else -> "Loading"
    }
    return "Page ${index + 1}, $status"
}
