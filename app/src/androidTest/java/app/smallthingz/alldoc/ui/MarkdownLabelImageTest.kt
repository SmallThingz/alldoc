package app.smallthingz.alldoc.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.PointF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import androidx.core.graphics.ColorUtils
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.engine.TextBox
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownLabelImageTest {
    @Test fun embeddedSelectionTintsOverlappingGlyphsOnceAndPreservesTheGap() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                for ((ink, paper) in listOf(0xffbebebe.toInt() to 0xff11111a.toInt(),
                    0xff333333.toInt() to 0xffececff.toInt())) {
                    val input = Bitmap.createBitmap(100, 40, Bitmap.Config.ARGB_8888)
                    val result = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
                    val image = MarkdownLabelImage(activity)
                    try {
                        input.density = Bitmap.DENSITY_NONE
                        input.eraseColor(paper)
                        Canvas(input).drawRect(10f, 8f, 85f, 12f, Paint().apply { color = ink })
                        image.scaleType = ImageView.ScaleType.FIT_CENTER
                        image.setImageBitmap(input)
                        image.layout(0, 0, 100, 80)
                        image.documentRange = NativeReaderPageSelection(0, "ABC", listOf(
                            TextBox(0, 1, .1f, .1f, .45f, .8f), TextBox(1, 2, .3f, .1f, .55f, .8f),
                            TextBox(2, 3, .7f, .1f, .85f, .8f)), PointF(.1f, .8f), PointF(.85f, .8f))
                        image.draw(Canvas(result))
                        val selectedInk = result.getPixel(20, 30)
                        val selectedPaper = result.getPixel(20, 35)
                        for (x in listOf(35, 75)) {
                            assertEquals(selectedInk, result.getPixel(x, 30))
                            assertEquals(selectedPaper, result.getPixel(x, 35))
                        }
                        assertTrue(ColorUtils.calculateContrast(selectedInk, selectedPaper) >= 4.5)
                        assertTrue(ColorUtils.calculateContrast(selectedPaper, paper) >= 1.4)
                        assertEquals(ink, result.getPixel(60, 30))
                        assertEquals(paper, result.getPixel(60, 35))
                        assertEquals(0, result.getPixel(35, 3))
                    } finally {
                        image.setImageDrawable(null)
                        input.recycle()
                        result.recycle()
                    }
                }
            }
        }
    }

    @Test fun platformHandleBelowTheBitmapKeepsItsGrabOffsetUntilTheImageResizes() {
        launchReaderTestActivity().use { scenario ->
            lateinit var image: MarkdownLabelImage
            val word = TextBox(0, 3, .2f, .8f, .8f, 1f)
            val glyphs = listOf(TextBox(0, 1, .2f, .8f, .4f, 1f),
                TextBox(1, 2, .4f, .8f, .6f, 1f), TextBox(2, 3, .6f, .8f, .8f, 1f))
            val page = PageText("ABC", listOf(word), glyphs = glyphs, scope = PageTextScope.RENDERED_LABELS)
            scenario.onActivity { activity ->
                image = MarkdownLabelImage(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888))
                    requestLabels = { error("Grabbing an existing handle must not start a label lookup") }
                }
                activity.setContentView(FrameLayout(activity).apply {
                    addView(image, FrameLayout.LayoutParams(400, 300))
                })
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val selection = requireNotNull(nativeRenderedWordSelection(0, page, word))
                image.accept(selection, null)
                val content = RectF(requireNotNull(image.drawable).bounds)
                image.imageMatrix.mapRect(content)
                val artwork = ReaderSelectionGrips(image.context)
                val clip = RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
                val start = content.left + content.width() * selection.start.x
                val end = content.left + content.width() * selection.end.x
                artwork.setViewport(clip)
                artwork.place(NativeReaderSelectionHandle.Start, start, content.bottom, rtl = false, visible = true)
                artwork.place(NativeReaderSelectionHandle.End, end, content.bottom, rtl = false, visible = true)
                val bounds = RectF()
                assertTrue(artwork.copyPaintedBounds(NativeReaderSelectionHandle.End, bounds))
                val x = bounds.centerX()
                val y = bounds.centerY()
                assertNull(image.bitmapPoint(x, y))
                val now = SystemClock.uptimeMillis()
                fun touch(action: Int, at: Float) {
                    val event = MotionEvent.obtain(now, now, action, at, y, 0)
                    try { assertTrue(image.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, x)
                touch(MotionEvent.ACTION_UP, x)
                assertEquals("ABC", image.createAccessibilityNodeInfo().text)
                touch(MotionEvent.ACTION_DOWN, x)
                val moved = x - content.width() * .2f
                touch(MotionEvent.ACTION_MOVE, moved)
                touch(MotionEvent.ACTION_UP, moved)
                assertEquals("AB", image.createAccessibilityNodeInfo().text)
                image.accept(selection, null)
                touch(MotionEvent.ACTION_DOWN, x)
                image.layout(image.left, image.top, image.left + 600, image.bottom)
                touch(MotionEvent.ACTION_MOVE, x)
                assertEquals("ABC", image.createAccessibilityNodeInfo().text)
                touch(MotionEvent.ACTION_UP, x)
                assertEquals("ABC", image.createAccessibilityNodeInfo().text)
                image.retire()
            }
        }
    }

    @Test fun accessibilityLongClickAndWordActionsUseVisibleMeasuredOccurrences() {
        launchReaderTestActivity().use { scenario ->
            lateinit var image: MarkdownLabelImage
            val a = TextBox(0, 1, .1f, .2f, .3f, .5f)
            val b = TextBox(2, 3, .4f, .2f, .7f, .5f)
            val page = PageText("A\nB", listOf(a, b), complete = false, glyphs = listOf(a, b), scope = PageTextScope.RENDERED_LABELS)
            scenario.onActivity { activity ->
                image = MarkdownLabelImage(activity).apply {
                    setImageBitmap(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888))
                    requestLabels = { false }
                }
                activity.setContentView(FrameLayout(activity).apply { addView(image, FrameLayout.LayoutParams(100, 100)) })
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                assertFalse(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
                assertFalse(image.hasLabelSelection)
                image.requestLabels = { hit ->
                    assertNull(hit)
                    image.accept(requireNotNull(markdownVisibleWord(page, requireNotNull(image.visibleBitmapBounds()))), null)
                    true
                }
                assertTrue(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
                fun step(label: String) = image.createAccessibilityNodeInfo().actionList.single { it.label == label }.id
                assertEquals("A", image.createAccessibilityNodeInfo().text)
                assertTrue(image.performAccessibilityAction(step("Next visible diagram word"), null))
                assertEquals("B", image.createAccessibilityNodeInfo().text)
                assertTrue(image.performAccessibilityAction(step("Previous visible diagram word"), null))
                assertEquals("A", image.createAccessibilityNodeInfo().text)
                assertEquals("B", markdownVisibleWord(page, RectF(.35f, 0f, 1f, 1f))?.text)
                image.retire()
            }
        }
    }

    @Test fun retiredLongPressCannotStartARequestOrCopyThePreviousSelection() {
        launchReaderTestActivity().use { scenario ->
            val requests = AtomicInteger()
            lateinit var image: MarkdownLabelImage
            scenario.onActivity { activity ->
                image = MarkdownLabelImage(activity).apply {
                    setImageBitmap(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888))
                    requestLabels = {
                        requests.incrementAndGet()
                        true
                    }
                }
                activity.setContentView(FrameLayout(activity).apply { addView(image, FrameLayout.LayoutParams(100, 100)) })
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
                try { image.dispatchTouchEvent(event) } finally { event.recycle() }
                image.retire()
                val box = TextBox(0, 1, .2f, .2f, .8f, .8f)
                val page = PageText("A", listOf(box), glyphs = listOf(box))
                val point = PointF(.5f, .5f)
                image.accept(requireNotNull(nativePageWordSelection(0, page, point)), point)
                assertTrue(image.createAccessibilityNodeInfo().actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY))
                image.retire()
                assertFalse(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 1)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(0, requests.get())
        }
    }

    @Test fun horizontalScrollClippingAndFitCenterMarginsUseTheDrawnBitmap() {
        launchReaderTestActivity().use { scenario ->
            lateinit var image: MarkdownLabelImage
            lateinit var scroll: HorizontalScrollView
            scenario.onActivity { activity ->
                image = MarkdownLabelImage(activity).apply {
                    minimumWidth = 400
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888))
                }
                scroll = HorizontalScrollView(activity).apply { addView(image, FrameLayout.LayoutParams(400, 200)) }
                activity.setContentView(FrameLayout(activity).apply { addView(scroll, FrameLayout.LayoutParams(160, 200)) })
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                scroll.scrollTo(100, 0)
                assertEquals(100, scroll.scrollX)
                val content = RectF(requireNotNull(image.drawable).bounds)
                image.imageMatrix.mapRect(content)
                val y = content.centerY()
                assertNull(image.bitmapPoint(80f, y))
                assertNull(image.bitmapPoint(280f, y))
                assertNull(image.bitmapPoint(150f, content.top - 1f))
                val point = requireNotNull(image.bitmapPoint(150f, y))
                assertEquals((150f - content.left) / content.width(), point.x, .00001f)
                assertEquals(.5f, point.y, .00001f)
                image.retire()
            }
        }
    }
}
