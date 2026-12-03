package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.PageBaseObservation
import app.smallthingz.alldoc.engine.PageBaseObservation.Kind
import app.smallthingz.alldoc.engine.PageBaseObservation.Reason
import app.smallthingz.alldoc.engine.observePageBase

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/** The fitted target depends on these inputs even when the bitmap was reduced to meet its budget. */
internal data class WordPageFit(val viewportWidth: Int, val sideways: Boolean, val budget: Long) {
    fun matches(width: Int, rotated: Boolean, byteBudget: Long) =
        viewportWidth == width && sideways == rotated && budget == byteBudget
}

/** Label geometry owns its bitmap. Other native diagram fits use the renderer's actual pixel width. */
internal inline fun cappedPageFitMatches(widthLimit: Int?, zoom: Float, hasLabels: Boolean, bitmapWidth: Int,
    targetWidth: () -> Int?): Boolean? {
    if (widthLimit == null || zoom != 1f || hasLabels) return null
    return targetWidth()?.let { bitmapWidth == minOf(it, widthLimit) }
}

internal inline fun needsPageRaster(bytes: Int, budget: Long, renderedWidth: Int, fitMatches: Boolean?,
    sameRaster: (Int) -> Boolean = { false },
    observation: PageBaseObservation? = null, targetWidth: () -> Int): Boolean {
    if (bytes > budget) {
        observePageBase(observation) { it.add(Kind.REUSE, Reason.OVER_BUDGET, budget = budget, charged = bytes.toLong(), result = true) }
        return true
    }
    if (fitMatches != null) {
        observePageBase(observation) { it.add(Kind.REUSE, if (fitMatches) Reason.FIT_MATCH else Reason.FIT_MISMATCH, result = !fitMatches) }
        return !fitMatches
    }
    if (bytes >= budget * .7) {
        observePageBase(observation) { it.add(Kind.REUSE, Reason.BUDGET_SUFFICIENT, budget = budget, charged = bytes.toLong(), result = false) }
        return false
    }
    val target = targetWidth()
    if (renderedWidth >= target * .8) {
        observePageBase(observation) { it.add(Kind.REUSE, Reason.WIDTH_SUFFICIENT, result = false, width = target) }
        return false
    }
    val same = sameRaster(target)
    observePageBase(observation) { it.add(Kind.REUSE, if (same) Reason.SAME_RASTER else Reason.WIDTH_UPGRADE, result = !same, width = target) }
    return !same
}

/** Layout geometry comes from the document, independently of raster pixel rounding. */
internal fun pageDisplayAspect(aspect: Float, cropWidth: Float, cropHeight: Float): Float =
    aspect * cropHeight / cropWidth

/** Crop affects displayed detail; the byte budget still covers the complete source raster. */
internal fun pageRenderWidth(baseWidth: Int, scale: Float, aspect: Float, sideways: Boolean,
    budget: Long, cropWidth: Float = 1f, cropHeight: Float = 1f): Int {
    val fullAspect = aspect.coerceAtLeast(.001f)
    val across = if (sideways) fullAspect * cropHeight else cropWidth
    val desired = ceil(baseWidth * scale / across.coerceAtLeast(.001f)).toInt().coerceIn(1, 4096)
    return minOf(desired, sqrt(budget / 4.0 / fullAspect).toInt().coerceAtLeast(1))
}

/** Unknown margins need one detector-sized probe, including a restored high-zoom view. */
internal fun pageMarginProbeWidth(target: Int, aspect: Float): Int =
    minOf(target, (4096f / max(1f, aspect)).toInt().coerceAtLeast(1))
