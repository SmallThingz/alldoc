/*
 * Row weight/intrinsic arithmetic adapted from AndroidX foundation-layout 1.11.2.
 * Copyright 2019, 2022 The Android Open Source Project.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package smallthingz.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.graphics.ViewGrain
import smallthingz.ui.graphics.bindGrainLayer
import smallthingz.ui.text.view.ParagraphView
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontFamily
import smallthingz.ui.text.style.TextOverflow
import smallthingz.ui.unit.Density
import kotlin.math.max
import kotlin.math.roundToInt

/** Source-compatible content name for callers of the lower-level native renderer. */
typealias NativeDropdownContent<T> = smallthingz.ui.common.DropdownContent<T>

data class NativeDropdownColors(
    val collapsed: Int,
    val expanded: Int,
    val muted: Int,
    val ink: Int,
    val divider: Int,
)

class NativeDropdownIcon(val view: View, val setTint: (Int) -> Unit)

/** Noninteractive option content. The dropdown option remains the single action and accessibility node. */
data class NativeDropdownOptionContent(
    val leading: View? = null,
    val trailing: View? = null,
    val stateDescription: String? = null,
)

/** Dropdown trigger and live label presentation. The owner retains selection and popup lifetime. */
class NativeDropdown<T>(
    context: Context,
    private val title: ParagraphView,
    private val selected: ParagraphView,
    private val arrow: NativeDropdownIcon,
    initialColors: NativeDropdownColors,
    inputRoot: () -> View?,
    private val onBinding: (View, NativeDropdownContent<T>) -> Unit,
    private val open: (View, NativeDropdownContent<T>) -> Unit,
    private val foregroundColor: (ViewColorTransition, Int, Int) -> Int = { _, _, ink -> ink },
) : NativeClickableRow(context, inputRoot), AutoCloseable {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var grain: ViewGrain? = null
    private val divider = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeWidth = 1f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private var colorMotion:ViewColorTransition?=null
    private var content: NativeDropdownContent<T>? = null
    private var textHeight = 0
    private var textGap = 0
    private var textWidth = 0
    private var iconGap = 0
    private var optionHeights: DropdownOptionHeights? = null
    private var choiceLabel = false
    private var closed = false
    private var leadingSpace = 0
    private var trailingSpace = 0
    private var optionContent: NativeDropdownOptionContent? = null
    internal var optionAccessibilityLabel: CharSequence? = null
    override val hasRowAction get() = content != null
    override fun activateRow() { content?.let { open(this, it) } }

    var dividerAtStart: Boolean = false
        set(value) { if (field != value) { field = value; invalidate() } }

    init {
        setWillNotDraw(false)
        ViewCompat.setScreenReaderFocusable(this, true)
        // A source merging clickable keeps separate unmerged Text/Icon nodes. No joined label.
        ViewCompat.setScreenReaderFocusable(title, false)
        ViewCompat.setScreenReaderFocusable(selected, false)
        arrow.view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        selected.setTextLayout(maxLines = 1)
        fill.color = initialColors.collapsed
        addView(title)
        addView(selected)
        addView(arrow.view)
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    fun bindTypography(titleStyle: TextStyle, selectedStyle: TextStyle, density: Density,
        resolver: FontFamily.Resolver) {
        if (closed) return
        title.setTypography(titleStyle, density, resolver)
        selected.setTypography(selectedStyle, density, resolver)
        optionHeights?.bindTypography(selectedStyle, density, resolver)
    }

    internal fun useChoiceLabel() {
        choiceLabel = true
        title.visibility = GONE
    }

    internal fun hideChoiceMark() {
        arrow.view.visibility = GONE
    }

    internal fun wrapValues(heights: DropdownOptionHeights? = null) {
        selected.wrapDropdownValue()
        optionHeights = heights
    }

    internal fun bindOptionContent(value: NativeDropdownOptionContent?) {
        val previous = optionContent
        if (previous == value) return
        optionContent = value
        fun replace(old: View?, next: View?) {
            if (old === next) return
            if (old != null) removeView(old)
            if (next != null) {
                next.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                next.isFocusable = false
                addView(next)
            }
        }
        replace(previous?.leading, value?.leading)
        replace(previous?.trailing, value?.trailing)
        selected.setTextLayout(maxLines = 2, overflow = TextOverflow.Ellipsis)
        ViewCompat.setStateDescription(this, value?.stateDescription)
        requestLayout()
    }

    /** A decorative leading view on the trigger. The row retains its action and focus. */
    fun setLeadingContent(view: View?) {
        if (closed || optionContent?.leading === view) return
        bindOptionContent((optionContent ?: NativeDropdownOptionContent()).copy(leading = view))
    }

    internal fun currentOptionContent(): NativeDropdownOptionContent? = optionContent

    fun bindDescription(description: CharSequence?) {
        if (!closed) arrow.view.contentDescription = description
    }

    /** Texture this row's fill behind the label, value and arrow. */
    fun setNoiseIntensity(intensity: Float) { grain = bindGrainLayer(grain, intensity) }

    /** Resolve trigger paint and grain from the same shared color scheme. */
    fun bind(next: NativeDropdownContent<T>, expanded: Boolean, scheme: NativeColorScheme) {
        if (closed) return
        setNoiseIntensity(scheme.surfacePreset?.foregroundGrain ?: 0f)
        bind(next, expanded, NativeDropdownColors(scheme.field, scheme.raised, scheme.muted, scheme.ink, scheme.border))
    }

    fun bind(next: NativeDropdownContent<T>, expanded: Boolean, palette: NativeDropdownColors) {
        bind(next, expanded, palette, present = next.options.size > 1)
    }

    internal fun bind(next: NativeDropdownContent<T>, expanded: Boolean, palette: NativeDropdownColors, present: Boolean) {
        if (closed) return
        content = next
        optionHeights?.let { heights ->
            val labels = next.options.map(next.optionLabel)
            if (heights.bindLabels(labels)) requestLayout()
        }
        if (visibility != VISIBLE || !present) {
            colorMotion?.close()
            colorMotion = null
        }
        visibility = if (present) VISIBLE else GONE
        if (!choiceLabel) title.setText(next.label)
        selected.setText(next.optionLabel(next.selected))
        val colors = intArrayOf(if (expanded) palette.expanded else palette.collapsed,
            palette.muted, palette.ink, palette.divider)
        val motion = colorMotion ?: ViewColorTransition(this, colors, ::publishColors)
            .also { colorMotion = it }
        motion.retarget(*colors)
        publishColors()
        bindAction(present, palette.ink)
        onBinding(this, next)
        invalidate()
    }

    private fun publishColors() {
        val colors = colorMotion ?: return
        fill.color = colors.color(0)
        val muted = foregroundColor(colors, fill.color, colors.color(1))
        title.setTextColor(muted)
        selected.setTextColor(foregroundColor(colors, fill.color, colors.color(2)))
        arrow.setTint(if (choiceLabel) colors.color(2) else muted)
        divider.color = colors.color(3)
        invalidate()
    }

    fun intrinsicHeight(width: Int): Int {
        val textWidth = availableTextWidth(width)
        val valueHeight = max(selected.intrinsicTextHeight(textWidth), optionHeights?.height(textWidth, layoutDirection) ?: 0)
        val stack = valueHeight + if (choiceLabel) 0 else title.intrinsicTextHeight(textWidth) + dp(2)
        return max(dp(72), dp(10) * 2 + max(stack, dp(24)))
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val innerWidth = (width - dp(14) * 2).coerceAtLeast(0)
        val unboundedHeight = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
        val innerMaximumHeight = if (unboundedHeight) {
            Int.MAX_VALUE
        } else (MeasureSpec.getSize(heightSpec) - dp(10) * 2).coerceAtLeast(0)
        val markSize = if (arrow.view.visibility == GONE) 0 else dp(24)
        arrow.view.measure(exact(minOf(markSize, innerWidth)), exact(minOf(markSize, innerMaximumHeight)))
        iconGap = if (markSize == 0) 0 else minOf(dp(10), (innerWidth - arrow.view.measuredWidth).coerceAtLeast(0))
        fun heightLimit(limit: Int) = if (unboundedHeight) unspecified() else atMost(limit)
        val available = (innerWidth - arrow.view.measuredWidth - iconGap).coerceAtLeast(0)
        val leading = optionContent?.leading
        val trailing = optionContent?.trailing
        val leadingWidth = if (leading != null) minOf(dp(24), available) else 0
        leading?.measure(exact(leadingWidth), exact(minOf(dp(24), innerMaximumHeight)))
        leadingSpace = if (leading != null) minOf(available, leadingWidth + dp(10)) else 0
        val center = available - leadingSpace
        trailing?.measure(atMost((center - dp(40)).coerceAtLeast(0)), heightLimit(innerMaximumHeight))
        trailingSpace = if (trailing != null) minOf(center, trailing.measuredWidth + dp(6)) else 0
        textWidth = center - trailingSpace
        val titleHeight = if (choiceLabel) 0 else {
            title.measure(atMost(textWidth), heightLimit(innerMaximumHeight))
            title.measuredHeight
        }
        val afterTitle = (innerMaximumHeight - titleHeight).coerceAtLeast(0)
        textGap = if (choiceLabel) 0 else minOf(dp(2), afterTitle)
        selected.measure(atMost(textWidth), heightLimit((afterTitle - textGap).coerceAtLeast(0)))
        textHeight = titleHeight + textGap + selected.measuredHeight
        val reserved = optionHeights?.height(textWidth, layoutDirection) ?: 0
        val valueHeight = max(selected.measuredHeight, reserved)
        val height = max(dp(72), dp(10) * 2 + maxOf(titleHeight + textGap + valueHeight, arrow.view.measuredHeight,
            leading?.measuredHeight ?: 0, trailing?.measuredHeight ?: 0))
        setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(height, heightSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rowHeight = (height - dp(10) * 2).coerceAtLeast(0)
        val textY = dp(10) + ((rowHeight - textHeight) / 2f).roundToInt()
        if (!choiceLabel) placeStart(title, dp(14) + leadingSpace, textY)
        placeStart(selected, dp(14) + leadingSpace, textY + textHeight - selected.measuredHeight)
        optionContent?.leading?.let { placeStart(it, dp(14), (height - it.measuredHeight) / 2) }
        optionContent?.trailing?.let {
            placeStart(it, width - dp(14) - arrow.view.measuredWidth - iconGap - it.measuredWidth,
                (height - it.measuredHeight) / 2)
        }
        placeStart(arrow.view, dp(14) + leadingSpace + textWidth + trailingSpace + iconGap,
            dp(10) + ((rowHeight - arrow.view.measuredHeight) / 2f).roundToInt())
        layoutRowIndication()
    }

    private fun placeStart(child: View, start: Int, top: Int) {
        val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - start - child.measuredWidth else start
        child.layout(x, top, x + child.measuredWidth, top + child.measuredHeight)
    }
    private fun availableTextWidth(width: Int): Int =
        (width - dp(14) * 2 - (if (arrow.view.visibility == GONE) 0 else dp(10) + dp(24))).coerceAtLeast(0)

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        grain?.draw(canvas, 0f, 0f, width.toFloat(), height.toFloat())
        super.onDraw(canvas)
    }
    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        if (dividerAtStart) {
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - 0.5f else 0.5f
            canvas.drawLine(x, 0f, x, height.toFloat(), divider)
        }
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // The released clickable Surface supplies no Role.Button and no parent Text value.
        info.className = if (optionAccessibilityLabel == null) View::class.java.name else "android.widget.Button"
        info.text = null
        info.contentDescription = optionAccessibilityLabel
    }
    override fun close() {
        if (closed) return
        closed = true
        retireRow()
        colorMotion?.close()
        colorMotion = null
        content = null
    }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}

/** A decorative trailing mark. Selection propagates from the clickable option row. */
internal fun createDropdownChoiceMark(context: Context, palette: NativeDropdownColors): NativeDropdownIcon {
    val mark = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        var ink = palette.ink
        override fun onDraw(canvas: Canvas) {
            if (!isSelected) return
            val unit = minOf(width, height) / 24f
            val x = width / 2f
            val y = height / 2f
            paint.color = ink
            canvas.drawCircle(x, y, 9f * unit, paint)
            paint.color = palette.collapsed
            paint.strokeWidth = 2f * unit
            canvas.drawLine(x - 4f * unit, y, x - unit, y + 3f * unit, paint)
            canvas.drawLine(x - unit, y + 3f * unit, x + 4f * unit, y - 3f * unit, paint)
        }
    }
    return NativeDropdownIcon(mark) { ink ->
        if (mark.ink != ink) {
            mark.ink = ink
            mark.invalidate()
        }
    }
}
