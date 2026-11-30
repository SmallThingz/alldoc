package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import smallthingz.ui.alldoc.AllDocHomeGroupGrain
import smallthingz.ui.controls.ControlPalette
import kotlin.math.roundToInt

internal fun nativeHomeDocumentGroups(items: List<NativeHomeItem>): List<IntRange> {
    val result = ArrayList<IntRange>()
    var first = -1
    items.forEachIndexed { index, item ->
        val document = item.kind == NativeHomeKind.RECENT || item.kind == NativeHomeKind.COVER
        if (document && first < 0) first = index
        if (!document && first >= 0) { result += first until index; first = -1 }
    }
    if (first >= 0) result += first until items.size
    return result
}

/** Only row kind and full-span featured rows affect the enclosure offsets. */
internal fun sameHomeGroupLayout(previous: List<NativeHomeItem>, current: List<NativeHomeItem>): Boolean =
    previous.size == current.size && current.indices.all { index ->
        val before = previous[index]
        val after = current[index]
        before.kind == after.kind && before.featured == after.featured
    }

/** One enclosure around committed document groups; rows remain independently recycled/focusable. */
internal class NativeHomeGroupDecoration(
    context: Context,
    private val items: () -> List<NativeHomeItem>,
    private val enabled: () -> Boolean,
    private val columns: () -> Int,
    private val addOuterInset: Boolean,
) : RecyclerView.ItemDecoration() {
    private val density = context.resources.displayMetrics.density
    private val outerInset = (6f * density).roundToInt()
    private val topInset = (8f * density).roundToInt()
    private val radius = 12f * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grain = AllDocHomeGroupGrain()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
    private val childBounds = Rect()
    private val groupBounds = RectF()
    private var committed: List<NativeHomeItem>? = null
    private var groups: List<IntRange> = emptyList()
    private var groupForPosition = IntArray(0)
    private var frame = 0
    private var positionStamp = IntArray(0)
    private var positionTop = IntArray(0)
    private var positionBottom = IntArray(0)
    private var groupStamp = IntArray(0)
    private var groupTop = IntArray(0)
    private var groupBottom = IntArray(0)
    private var visibleGroups = IntArray(0)
    private var pendingOffsetsChanged = false

    fun setColors(fillColor: Int, outlineColor: Int, palette: ControlPalette? = null) {
        fill.color = fillColor
        line.color = outlineColor
        grain.bind(palette)
    }

    fun itemsCommitted(): Boolean {
        sync()
        val changed = pendingOffsetsChanged
        pendingOffsetsChanged = false
        return changed
    }

    private fun sync() {
        val current = items()
        if (committed === current) return
        val previous = committed
        committed = current
        // New covers and captions keep the same row boundaries and drawing buffers.
        if (previous != null && sameHomeGroupLayout(previous, current)) return
        pendingOffsetsChanged = true
        groups = nativeHomeDocumentGroups(current)
        groupForPosition = IntArray(current.size) { -1 }
        groups.forEachIndexed { group, positions -> positions.forEach { groupForPosition[it] = group } }
        positionStamp = IntArray(current.size)
        positionTop = IntArray(current.size)
        positionBottom = IntArray(current.size)
        groupStamp = IntArray(groups.size)
        groupTop = IntArray(groups.size)
        groupBottom = IntArray(groups.size)
        visibleGroups = IntArray(groups.size)
        frame = 0
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        outRect.setEmpty()
        if (!enabled()) return
        sync()
        val position = parent.getChildAdapterPosition(view)
        if (position !in groupForPosition.indices) return
        val group = groupForPosition[position]
        if (group < 0) return
        val count = columns().coerceAtLeast(1)
        val grid = parent.layoutManager as? GridLayoutManager
        val positions = groups[group]
        val spans = view.layoutParams as? GridLayoutManager.LayoutParams
        // GridLayoutManager assigns spans before measuring a row and requesting its offsets.
        if (grid != null && count == 2 && !state.isPreLayout && spans != null &&
            spans.spanIndex >= 0 && spans.spanSize > 0 && spans.spanIndex + spans.spanSize <= count) {
            if (position - spans.spanIndex == positions.first) outRect.top = topInset
            if (addOuterInset && (position == positions.last || position == positions.last - 1 &&
                spans.spanIndex == 0 && spans.spanSize == 1 && grid.spanSizeLookup.getSpanSize(positions.last) == 1)) {
                outRect.bottom = topInset
            }
        } else {
            val firstRow = if (grid != null) {
                grid.spanSizeLookup.getSpanGroupIndex(position, count) ==
                    grid.spanSizeLookup.getSpanGroupIndex(positions.first, count)
            } else if (committed?.getOrNull(positions.first)?.kind != NativeHomeKind.COVER) {
                position == positions.first
            } else position - positions.first < count
            if (firstRow) outRect.top = topInset
            if (addOuterInset && spans != null && grid != null &&
                grid.spanSizeLookup.getSpanGroupIndex(position, count) ==
                grid.spanSizeLookup.getSpanGroupIndex(positions.last, count)) outRect.bottom = topInset
        }
        if (addOuterInset && spans != null) {
            val start = if (spans.spanIndex == 0) outerInset else 0
            val end = if (spans.spanIndex + spans.spanSize == count) outerInset else 0
            if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL) { outRect.left = end; outRect.right = start }
            else { outRect.left = start; outRect.right = end }
        }
    }

    override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (!enabled() || state.isPreLayout || parent.width <= 0 || parent.height <= 0) return
        sync()
        if (groups.isEmpty()) return
        if (frame == Int.MAX_VALUE) {
            java.util.Arrays.fill(positionStamp, 0)
            java.util.Arrays.fill(groupStamp, 0)
            frame = 0
        }
        val currentFrame = ++frame
        var visibleCount = 0
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            val position = parent.getChildAdapterPosition(child)
            if (position !in groupForPosition.indices) continue
            parent.getDecoratedBoundsWithMargins(child, childBounds)
            positionStamp[position] = currentFrame
            positionTop[position] = childBounds.top
            positionBottom[position] = childBounds.bottom
            val group = groupForPosition[position]
            if (group < 0) continue
            if (groupStamp[group] != currentFrame) {
                groupStamp[group] = currentFrame
                groupTop[group] = childBounds.top
                groupBottom[group] = childBounds.bottom
                visibleGroups[visibleCount++] = group
            } else {
                groupTop[group] = minOf(groupTop[group], childBounds.top)
                groupBottom[group] = maxOf(groupBottom[group], childBounds.bottom)
            }
        }
        val left = parent.paddingLeft.toFloat()
        val right = (parent.width - parent.paddingRight).toFloat()
        // The enclosure must continue as far as the cards it surrounds.
        val visibleTop = if (parent.clipToPadding) parent.paddingTop.toFloat() else 0f
        val visibleBottom = if (parent.clipToPadding) (parent.height - parent.paddingBottom).toFloat() else parent.height.toFloat()
        if (right <= left || visibleBottom <= visibleTop) return
        val save = canvas.save()
        canvas.clipRect(left, visibleTop, right, visibleBottom)
        val halfStroke = line.strokeWidth / 2f
        for (index in 0 until visibleCount) {
            val group = visibleGroups[index]
            val positions = groups[group]
            val preceding = positions.first - 1
            val following = positions.last + 1
            val actualTop = when {
                positionStamp[positions.first] == currentFrame -> groupTop[group].toFloat()
                preceding >= 0 && positionStamp[preceding] == currentFrame -> positionBottom[preceding].toFloat()
                else -> minOf(groupTop[group].toFloat(), visibleTop - radius)
            }
            val actualBottom = when {
                positionStamp[positions.last] == currentFrame -> groupBottom[group].toFloat()
                following < positionStamp.size && positionStamp[following] == currentFrame -> positionTop[following].toFloat()
                else -> maxOf(groupBottom[group].toFloat(), visibleBottom + radius)
            }
            if (actualBottom <= actualTop) continue
            groupBounds.set(left + halfStroke, actualTop + halfStroke, right - halfStroke, actualBottom - halfStroke)
            canvas.drawRoundRect(groupBounds, radius, radius, fill)
            grain.draw(canvas, parent, groupBounds, radius, fill.color)
            grain.drawOutline(canvas, parent, groupBounds, radius, line)
        }
        canvas.restoreToCount(save)
    }
}
