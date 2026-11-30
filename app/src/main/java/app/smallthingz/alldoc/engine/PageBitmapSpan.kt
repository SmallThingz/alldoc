package app.smallthingz.alldoc.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.style.ReplacementSpan

/** Session-owned bitmap. Text spans and reading ink do not modify its paint. */
internal class PageBitmapSpan(private val bitmap: Bitmap, private val size: android.util.Size? = null) : ReplacementSpan() {
    private val source = if (size == null) null else Rect(0, 0, bitmap.width, bitmap.height)
    private val destination = RectF()
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val height get() = size?.height ?: bitmap.height

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        fm?.apply { ascent = -height; top = ascent; descent = 0; bottom = 0 }
        return size?.width ?: bitmap.width
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
        top: Int, y: Int, bottom: Int, paint: Paint) {
        if (size == null) {
            canvas.drawBitmap(bitmap, x, (y - bitmap.height).toFloat(), null)
        } else {
            destination.set(x, (y - height).toFloat(), x + size.width, y.toFloat())
            canvas.drawBitmap(bitmap, source, destination, filter)
        }
    }
}
