package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.widget.FrameLayout
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.TextBox
import app.smallthingz.alldoc.state.ViewportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private operator fun PointF.plus(other: PointF) = PointF(x + other.x, y + other.y)
private operator fun PointF.minus(other: PointF) = PointF(x - other.x, y - other.y)
private operator fun PointF.times(value: Float) = PointF(x * value, y * value)
private fun PointF.getDistance() = kotlin.math.hypot(x, y)
private val RectF.topLeft get() = PointF(left, top)
private val RectF.center get() = PointF(centerX(), centerY())
private val RectF.width get() = width()
private val RectF.height get() = height()
private fun RectF.contains(point: PointF) = contains(point.x, point.y)

/** Real pointer/clipboard routing with ink-backed synthetic line geometry, not an engine qualification. */
@RunWith(AndroidJUnit4::class)
class ReaderPageSelectionCropTest {
    private lateinit var pages: NativeReaderPages
    @Test fun croppedLineHeightKeepsHandlesAndCopyInNormal() = checkCrop(false)
    @Test fun croppedLineHeightKeepsHandlesAndCopyInPresent() = checkCrop(true)

    @Test fun selectionFillsOrdinaryAndRenderedGlyphInteriorsOnceAndLeavesGaps() {
        val boxes = listOf(
            TextBox(0, 1, .50f, .20f, .60f, .40f, resolvedRtl = true),
            TextBox(1, 2, .40f, .22f, .53f, .40f, resolvedRtl = true),
            TextBox(3, 4, .80f, .20f, .81f, .40f),
            TextBox(5, 6, .46f, .41f, .56f, .54f),
        )
        val text = PageText("אב X Y", boxes)
        val selection = NativePageSelectionController(CoroutineScope(Dispatchers.Unconfined), 1, { true }, { text },
            { _, _ -> }, null, {}, {})
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(selection.beginWord(0, PointF(.55f, .30f), PointF(.02f, .02f), PointF(1f, 1f)))
            assertTrue(selection.selectAll())
            val paint = Paint()
            val canvas = Canvas(bitmap)
            val authored = 0xff4d9242.toInt()
            val crop = RectF(0f, 0f, 1f, .43f)
            for (renderedLabels in listOf(false, true)) {
                for (background in listOf(Color.BLACK, Color.WHITE, authored)) {
                    bitmap.eraseColor(background)
                    paint.color = authored
                    canvas.drawRect(45f, 27f, 58f, 44f, paint)
                    canvas.save()
                    canvas.scale(100f, 100f)
                    canvas.clipRect(crop)
                    selection.draw(canvas, 0, 1f, paint, renderedLabels = renderedLabels)
                    canvas.restore()
                    assertNotEquals(authored, bitmap.getPixel(50, 30))
                    assertEquals("Overlapping RTL bounds must receive a single tint", bitmap.getPixel(55, 30), bitmap.getPixel(50, 30))
                    assertEquals(bitmap.getPixel(50, 30), bitmap.getPixel(50, 42))
                    assertNotEquals(background, bitmap.getPixel(80, 30))
                    assertEquals(background, bitmap.getPixel(55, 19))
                    assertEquals(background, bitmap.getPixel(70, 30))
                }
            }
            // Authored heading and body ink/backing pairs from the rendered Office/PDF samples.
            for ((ink, paper, minimum) in listOf(
                Triple(0xff171c1e.toInt(), authored, 3.0),
                Triple(0xff235d75.toInt(), Color.WHITE, 4.5),
                Triple(Color.WHITE, 0xff1f5c75.toInt(), 4.5),
                Triple(0xffe0e0e0.toInt(), Color.BLACK, 4.5),
            )) {
                bitmap.eraseColor(paper)
                paint.color = ink
                canvas.drawRect(48f, 27f, 52f, 34f, paint)
                canvas.save()
                canvas.scale(100f, 100f)
                selection.draw(canvas, 0, 1f, paint, renderedLabels = false)
                canvas.restore()
                val selectedPaper = bitmap.getPixel(55, 30)
                paint.color = 0x333f74d8
                canvas.drawRect(2f, 2f, 3f, 3f, paint)
                assertEquals("Selected paper uses one 20% source-over fill", bitmap.getPixel(2, 2), selectedPaper)
                assertNotEquals(paper, selectedPaper)
                assertTrue(ColorUtils.calculateContrast(bitmap.getPixel(50, 30), selectedPaper) >= minimum)
            }
            val tightCrop = RectF(0f, .25f, 1f, .35f)
            bitmap.eraseColor(authored)
            canvas.save()
            canvas.scale(100f, 100f)
            canvas.clipRect(tightCrop)
            selection.draw(canvas, 0, 1f, paint, renderedLabels = false)
            canvas.restore()
            assertEquals(authored, bitmap.getPixel(39, 30))
            assertNotEquals(authored, bitmap.getPixel(50, 30))
        } finally { selection.close(); bitmap.recycle() }
    }

    private fun checkCrop(horizontal: Boolean) {
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.WHITE)
            val canvas = Canvas(this)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 32f }
            canvas.drawText("VISIBLE", 60f, 300f, paint)
            canvas.drawText("EXTRA", 220f, 300f, paint)
            // Decorative top marks make this a normal page-sized ink extent for margin detection.
            canvas.drawRect(40f, 40f, 44f, 44f, paint)
            canvas.drawRect(352f, 40f, 356f, 44f, paint)
        }
        val crop = requireNotNull(detectPageMargins(bitmap, CancellationSignal()))
        val source = RectF(crop.left * 400, crop.top * 400, crop.right * 400, crop.bottom * 400)
        val word = TextBox(0, 7, .15f, .65f, .5f, .9f)
        val extra = TextBox(8, 13, .55f, .65f, .85f, .9f)
        val text = PageText("VISIBLE EXTRA", listOf(word, extra))
        assertTrue("The line's logical bottom must lie beyond the ink crop", word.bottom > crop.bottom)
        assertTrue("The visible word must intersect the crop", word.top < crop.bottom)
        var pose = ViewportState()
        try {
            launchReaderTestActivity().use { scenario ->
                var density = 1f
                var clipboard: ClipboardManager? = null
                var previous: ClipData? = null
                scenario.onActivity { activity ->
                    density = activity.resources.displayMetrics.density
                    clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    previous = clipboard?.primaryClip
                    check(previous?.let { clip -> (0 until clip.itemCount).all {
                        clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null && clip.getItemAt(it).text != null
                    } } != false) { "Crop selection test requires a restorable plain-text clipboard" }
                    pages = NativeReaderPages(activity, NativeReaderPagesCallbacks(
                        allowed = { it == 904L }, visiblePages = { _, _ -> }, position = { _, _, _ -> },
                        viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> }, currentPage = { _, _ -> },
                        navigationSettled = {}, scrollDirection = { _, _ -> }, tap = {}, revealControls = { false },
                        retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> },
                        selectPageText = null, visibleRegions = { _, _ -> }))
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(pages, FrameLayout.LayoutParams((280 * density).toInt(), (400 * density).toInt()))
                    })
                    pages.bind(NativeReaderPagesState(904L, 1, 0, 0f, pose, 0L,
                        mapOf(0 to ReaderPageImage(bitmap, crop)), mapOf(0 to source.height / source.width),
                        emptyMap(), mapOf(0 to text), emptySet(), null, horizontal, true, true, false,
                        android.graphics.Color.WHITE, 0, 0, ReaderSelectionToolbarInsets()))

                }
                try {
                    for (rotation in 0..3) {
                        scenario.onActivity { pose = ViewportState(rotation = rotation); pages.bind(NativeReaderPagesState(904L, 1, 0, 0f, pose, 0L,
                            mapOf(0 to ReaderPageImage(bitmap, crop)), mapOf(0 to source.height / source.width),
                            emptyMap(), mapOf(0 to text), emptySet(), null, horizontal, true, true, false,
                            android.graphics.Color.WHITE, 0, 0, ReaderSelectionToolbarInsets())) }
                        await {
                            var painted = false
                            scenario.onActivity { painted = pages.displayedPagePose(0)?.rotation == rotation }
                            painted && nodeBounds(scenario, "Page 1") != null
                        }
                        frames(scenario)
                        val page = requireNotNull(nodeBounds(scenario, "Page 1"))
                        var geometry: NativePageGeometry? = null
                        scenario.onActivity { geometry = pages.pageGeometry(0) }
                        val transform = requireNotNull(geometry)
                        val press = page.topLeft + transform.itemAt(.3f, .71f * transform.fullHeight)
                        touch(scenario, press, longPress = true)
                        await { nodeBounds(scenario, "Copy", button = true) != null }
                        for ((label, x) in listOf("Selection start handle" to word.left, "Selection end handle" to word.right)) {
                            val expected = page.topLeft + transform.itemAt(x, crop.bottom * transform.fullHeight)
                            await { nodeBounds(scenario, label)?.let { RectF(it).apply { inset(-2f, -2f) }.contains(expected.x, expected.y) } == true }
                            // Pick a point owned only by the intended hit rectangle.
                            val own = requireNotNull(nodeBounds(scenario, label))
                            val other = requireNotNull(nodeBounds(scenario, if (label == "Selection start handle")
                                "Selection end handle" else "Selection start handle"))
                            val grab = (1..9).flatMap { ix -> (1..9).map { iy ->
                                PointF(own.left + own.width() * ix / 10f, own.top + own.height() * iy / 10f)
                            } }.firstOrNull { !other.contains(it.x, it.y) }
                                ?: error("Both handles must have an independently grabbable point")
                            val viewport = requireNotNull(nodeBounds(scenario, "Document pages"))
                            assertTrue("The off-center grab must stay on the page", page.contains(grab))
                            assertTrue("The off-center grab must stay inside the input viewport", viewport.contains(grab))
                            val target = page.topLeft + transform.itemAt(.7f, crop.bottom * transform.fullHeight)
                            val excursion = grab + (target - expected)
                            assertTrue("The drag must stay inside the input viewport", viewport.contains(excursion))
                            val expandedEnd = page.topLeft + transform.itemAt(extra.right, crop.bottom * transform.fullHeight)
                            val baselineEnd = requireNotNull(nodeBounds(scenario, "Selection end handle"))
                            assertFalse("The expanded endpoint must differ from baseline", RectF(baselineEnd).apply { inset(-2f, -2f) }.contains(expandedEnd.x, expandedEnd.y))
                            touch(scenario, grab, excursion = excursion, onMoved = {
                                // A no-op dispatch cannot reach the second token's distinct range endpoint.
                                await { nodeBounds(scenario, "Selection end handle")?.let {
                                    RectF(it).apply { inset(-2f, -2f) }.contains(expandedEnd.x, expandedEnd.y)
                                } == true }
                            }, onReturned = {
                                await { listOf("Selection start handle" to word.left, "Selection end handle" to word.right).all { (name, edge) ->
                                    val restored = page.topLeft + transform.itemAt(edge, crop.bottom * transform.fullHeight)
                                    nodeBounds(scenario, name)?.let { RectF(it).apply { inset(-2f, -2f) }.contains(restored.x, restored.y) } == true
                                } }
                            })
                        }
                        scenario.onActivity { clipboard!!.setPrimaryClip(ClipData.newPlainText("test", "crop-selection-sentinel")) }
                        touch(scenario, requireNotNull(nodeBounds(scenario, "Copy", button = true)).center)
                        await {
                            var copied = false
                            scenario.onActivity { copied = clipboard!!.primaryClip?.getItemAt(0)?.text?.toString() == "VISIBLE" }
                            copied
                        }
                        touch(scenario, requireNotNull(nodeBounds(scenario, "Clear", button = true)).center)
                        await { nodeBounds(scenario, "Copy", button = true) == null }
                    }
                } finally {
                    scenario.onActivity {
                        pages.dispose()
                        val current = clipboard!!.primaryClip
                        val ownText = current?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.let {
                            if (it.uri == null && it.intent == null) it.text?.toString() else null
                        }
                        if (ownText == "crop-selection-sentinel" || ownText == "VISIBLE") {
                            previous?.let { clipboard!!.setPrimaryClip(it) } ?: clipboard!!.clearPrimaryClip()
                        }
                    }
                }
            }
        } finally { bitmap.recycle() }
    }

    private fun nodeBounds(scenario: ActivityScenario<ReaderTestActivity>, label: String, button: Boolean = false): RectF? {
        var result: RectF? = null
        scenario.onActivity { activity ->
            if (label == "Selection start handle" || label == "Selection end handle") {
                val page = pages.findViewHolderForAdapterPosition(0)?.itemView ?: return@onActivity
                val id = if (label == "Selection start handle") 1 else 2
                val node = nativeTestSelectionHandleProvider(page)?.createAccessibilityNodeInfo(id) ?: return@onActivity
                try {
                    val rect = android.graphics.Rect().also(node::getBoundsInScreen)
                    val screen = IntArray(2).also(page::getLocationOnScreen)
                    val window = IntArray(2).also(page::getLocationInWindow)
                    rect.offset(window[0] - screen[0], window[1] - screen[1])
                    result = RectF(rect)
                } finally { @Suppress("DEPRECATION") node.recycle() }
            } else if (label == "Page 1") {
                pages.findViewHolderForAdapterPosition(0)?.itemView?.let { page ->
                    val position = IntArray(2).also(page::getLocationInWindow)
                    result = RectF(position[0].toFloat(), position[1].toFloat(),
                        (position[0] + page.width).toFloat(), (position[1] + page.height).toFloat())
                }
            } else if (label == "Document pages") {
                result = nativeTestBounds(pages)
            } else if (button) {
                result = activity.testViewWindows(includeDialogs = true).firstNotNullOfOrNull { root ->
                    nativeTestTextAction(root, label)?.let { view ->
                        val location = IntArray(2).also(view::getLocationOnScreen)
                        val screen = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
                        val window = IntArray(2).also(activity.window.decorView::getLocationInWindow)
                        RectF((location[0] - screen[0] + window[0]).toFloat(),
                            (location[1] - screen[1] + window[1]).toFloat(),
                            (location[0] - screen[0] + window[0] + view.width).toFloat(),
                            (location[1] - screen[1] + window[1] + view.height).toFloat())
                    }
                }
            }
        }
        return result
    }

    private fun touch(scenario: ActivityScenario<ReaderTestActivity>, point: PointF, longPress: Boolean = false,
        excursion: PointF? = null, onMoved: () -> Unit = {}, onReturned: () -> Unit = {},
    ) {
        val down = SystemClock.uptimeMillis()
        var targetRoot: android.view.View? = null
        fun send(action: Int, at: PointF = point) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            val decor = activity.window.decorView
            assertTrue(decor.isAttachedToWindow)
            val screen = IntArray(2).also(decor::getLocationOnScreen)
            val window = IntArray(2).also(decor::getLocationInWindow)
            val screenX = at.x + screen[0] - window[0]
            val screenY = at.y + screen[1] - window[1]
            val root = targetRoot ?: activity.testViewWindows(includeDialogs = true).asReversed().first { candidate ->
                val location = IntArray(2).also(candidate::getLocationOnScreen)
                screenX >= location[0] && screenX < location[0] + candidate.width &&
                    screenY >= location[1] && screenY < location[1] + candidate.height
            }.also { targetRoot = it }
            val origin = IntArray(2).also(root::getLocationOnScreen)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                screenX - origin[0], screenY - origin[1], 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        try {
            if (longPress) SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 80)
            if (excursion != null) {
                send(MotionEvent.ACTION_MOVE, excursion)
                onMoved()
                send(MotionEvent.ACTION_MOVE, point)
                onReturned()
            }
            send(MotionEvent.ACTION_UP)
        } catch (failure: Throwable) {
            send(MotionEvent.ACTION_CANCEL)
            throw failure
        }
    }

    private fun frames(scenario: ActivityScenario<ReaderTestActivity>) {
        val done = java.util.concurrent.CountDownLatch(1)
        scenario.onActivity { activity -> activity.window.decorView.postOnAnimation {
            activity.window.decorView.postOnAnimation { done.countDown() }
        } }
        assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(20)
        }
        fail("Cropped page selection did not settle")
    }
}
