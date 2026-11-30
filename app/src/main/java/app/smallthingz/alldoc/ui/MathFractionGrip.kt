package app.smallthingz.alldoc.ui

import app.smallthingz.alldoc.engine.DiagramRect

internal fun DiagramRect.overlaps(left: Float, top: Float, right: Float, bottom: Float): Boolean =
    this.left < right && left < this.right && this.top < bottom && top < this.bottom

/** Clear the denominator and, if horizontally aligned, the other complete artwork. */
internal fun fractionGripDisplayTop(fraction: DiagramRect, original: DiagramRect, otherGrip: DiagramRect): Float {
    val below = fraction.bottom + 1f
    return if (original.left < otherGrip.right && otherGrip.left < original.right &&
        below < otherGrip.bottom && below + original.height > otherGrip.top) maxOf(below, otherGrip.bottom + 1f) else below
}

/** One nearby alternative when stacking below the trailing grip would cover the next row. */
internal fun fractionGripBeside(fraction: DiagramRect, original: DiagramRect, otherGrip: DiagramRect,
    rtl: Boolean): DiagramRect? {
    val top = fraction.bottom + 1f
    if (original.left >= otherGrip.right || original.right <= otherGrip.left ||
        top >= otherGrip.bottom || top + original.height <= otherGrip.top) return null
    val left = if (rtl) otherGrip.right + 1f else otherGrip.left - original.width - 1f
    // Never move an endpoint across the formula or search farther away for spare space.
    if (kotlin.math.abs(left - original.left) > original.width + 1f) return null
    return DiagramRect(left, top, left + original.width, top + original.height)
}

internal data class FractionGripPair(val leading: DiagramRect, val trailing: DiagramRect)

private fun DiagramRect.finiteArtwork(): Boolean =
    left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
        width.isFinite() && height.isFinite() && width > 0f && height > 0f

private fun DiagramRect.inside(viewport: DiagramRect): Boolean =
    left >= viewport.left && right <= viewport.right && top >= viewport.top && bottom <= viewport.bottom

/** Fit the adjacent pair at an edge, moving the trailing artwork only as far as required. */
internal fun fractionGripBesidePair(fraction: DiagramRect, original: DiagramRect, otherGrip: DiagramRect,
    viewport: DiagramRect, rtl: Boolean): FractionGripPair? {
    if (!fraction.finiteArtwork() || !original.finiteArtwork() || !otherGrip.finiteArtwork() ||
        !viewport.finiteArtwork() || otherGrip.top < fraction.bottom) return null
    val beside = fractionGripBeside(fraction, original, otherGrip, rtl) ?: return null
    val left = minOf(beside.left, otherGrip.left)
    val right = maxOf(beside.right, otherGrip.right)
    val shift = when {
        left < viewport.left -> viewport.left - left
        right > viewport.right -> viewport.right - right
        else -> return null // The ordinary single-grip candidate already fits horizontally.
    }
    val leading = beside.copy(left = beside.left + shift, right = beside.right + shift)
    val trailing = otherGrip.copy(left = otherGrip.left + shift, right = otherGrip.right + shift)
    if (kotlin.math.abs(shift) > otherGrip.width + 1f ||
        kotlin.math.abs(leading.left - original.left) > original.width + 1f ||
        !leading.inside(viewport) || !trailing.inside(viewport)) return null
    return FractionGripPair(leading, trailing)
}

/** The second grip moves horizontally below the entire fraction; retain its full swept obstacle area. */
internal fun fractionGripTrailingSweep(fraction: DiagramRect, original: DiagramRect, fitted: DiagramRect,
    viewport: DiagramRect, leading: DiagramRect): DiagramRect? {
    if (!original.finiteArtwork() || !fitted.finiteArtwork() || !fitted.inside(viewport) ||
        fitted.top != original.top || fitted.bottom != original.bottom ||
        kotlin.math.abs(fitted.width - original.width) > .01f ||
        kotlin.math.abs(fitted.left - original.left) > original.width + 1f ||
        fitted.top < fraction.bottom || fitted.overlaps(leading.left, leading.top, leading.right, leading.bottom)) return null
    return DiagramRect(minOf(original.left, fitted.left), original.top,
        maxOf(original.right, fitted.right), original.bottom)
}

/** Validate fitted artwork, then let the caller stream obstacles against this swept area. */
internal fun fractionGripSweep(fraction: DiagramRect, original: DiagramRect, fitted: DiagramRect,
    viewport: DiagramRect, otherGrip: DiagramRect): DiagramRect? {
    if (!original.overlaps(fraction.left, fraction.top, fraction.right, fraction.bottom) ||
        fitted.top <= original.top || fitted.top < fraction.bottom ||
        fitted.left < viewport.left || fitted.right > viewport.right ||
        fitted.top < viewport.top || fitted.bottom > viewport.bottom ||
        fitted.overlaps(otherGrip.left, otherGrip.top, otherGrip.right, otherGrip.bottom)) return null
    // Do not jump past a neighboring math row/control into a later blank region.
    return DiagramRect(minOf(original.left, fitted.left), original.top,
        maxOf(original.right, fitted.right), maxOf(original.bottom, fitted.bottom))
}
