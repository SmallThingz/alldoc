package smallthingz.ui.email

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.graphics.ViewGrain
import smallthingz.ui.graphics.bindGrainLayer
import kotlin.math.min
import kotlin.math.roundToInt

/** Proportional storage ring. The host supplies a visible, accessible category legend in the same order. */
class EmailStorageChart(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bounds = RectF()
    private val grainMask = Path()
    private var grain: ViewGrain? = null
    private val preferredDiameter = (128 * resources.displayMetrics.density).roundToInt()
    private var ends = FloatArray(0)
    private var palette: NativeColorScheme? = null
    private var slicePaints: IntArray? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(bytes: List<Long>, colors: NativeColorScheme) = bindPalette(bytes, colors, null)

    /** The caller supplies one paint per value and can reuse the same paints in its legend. */
    fun bind(bytes: List<Long>, colors: NativeColorScheme, sliceColors: List<Int>) {
        require(bytes.size == sliceColors.size)
        bindPalette(bytes, colors, sliceColors.toIntArray())
    }

    private fun bindPalette(bytes: List<Long>, colors: NativeColorScheme, sliceColors: IntArray?) {
        require(bytes.all { it >= 0 })
        palette = colors
        slicePaints = sliceColors
        grain = bindGrainLayer(grain, colors.foregroundGrain)
        val total = bytes.sumOf { it.toDouble() }
        var cumulative = 0.0
        ends = if (total == 0.0) FloatArray(0) else FloatArray(bytes.size) { index ->
            cumulative += bytes[index].toDouble()
            (360.0 * (cumulative / total)).toFloat()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(preferredDiameter + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(preferredDiameter + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        bounds.setEmpty()
        grainMask.rewind()
        val availableWidth = width - paddingLeft - paddingRight
        val availableHeight = height - paddingTop - paddingBottom
        val diameter = min(min(availableWidth, availableHeight), preferredDiameter).toFloat()
        if (diameter <= 0f) return
        paint.strokeWidth = diameter * .19f
        val radius = (diameter - paint.strokeWidth) / 2f
        val centerX = paddingLeft + availableWidth / 2f
        val centerY = paddingTop + availableHeight / 2f
        bounds.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
        grainMask.fillType = Path.FillType.EVEN_ODD
        grainMask.addCircle(centerX, centerY, diameter / 2f, Path.Direction.CW)
        grainMask.addCircle(centerX, centerY, diameter / 2f - paint.strokeWidth, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val colors = palette ?: return
        if (bounds.isEmpty) return
        if (ends.isEmpty()) {
            paint.color = colors.outline
            canvas.drawOval(bounds, paint)
        } else {
            drawSegments(canvas, colors)
        }
        grain?.draw(canvas, grainMask)
    }

    private fun drawSegments(canvas: Canvas, colors: NativeColorScheme) {
        var start = 0f
        for (index in ends.indices) {
            val end = ends[index]
            if (end > start) {
                paint.color = slicePaints?.get(index) ?: categoryColor(index, colors)
                canvas.drawArc(bounds, start - 90f, end - start, false, paint)
            }
            start = end
        }
    }

    companion object {
        fun categoryColor(index: Int, colors: NativeColorScheme): Int = when (index % 5) {
            0 -> colors.primary
            1 -> colors.tertiary
            2 -> colors.secondary
            3 -> colors.outline
            else -> colors.onSurface
        }
    }
}
