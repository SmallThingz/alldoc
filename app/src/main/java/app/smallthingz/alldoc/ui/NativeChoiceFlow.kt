package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocReaderActionFlow
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeSwatchGrid
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Give the retained grid balanced rows without replacing its own layout, focus, or drawing. */
internal fun NativeSegmentedChoice.balanceRowsWithin(width: Int?) {
    val count = childCount
    val density = resources.displayMetrics.density
    val target = (48 * density).roundToInt()
    var minimum = target
    if (count > 0 && width != null) {
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val gap = (gapDp * density).roundToInt()
        val iconWidth = (((this as? NativeSwatchGrid)?.swatchSizeDp ?: 0f) * density).roundToInt()
        var largest = target
        for (index in 0 until count) {
            val chip = getChildAt(index) as NativeChip
            val textWidth = ceil(chip.paint.measureText(chip.text.toString())).toInt()
            largest = maxOf(largest, maxOf(textWidth, iconWidth) + chip.compoundPaddingLeft + chip.compoundPaddingRight)
        }
        val capacity = ((available + gap) / (largest + gap).coerceAtLeast(1)).coerceIn(1, count)
        val rows = (count + capacity - 1) / capacity
        val columns = (count + rows - 1) / rows
        if (columns < capacity) minimum = (available + gap) / columns - gap
    }
    // Measure against natural content above, then release any previous width's imposed minimum.
    for (index in 0 until count) {
        val chip = getChildAt(index) as NativeChip
        if (chip.minWidth != minimum) chip.minWidth = minimum
    }
}

internal typealias NativeChoiceFlow = AllDocReaderActionFlow
