package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.graphics.RectF
import android.content.res.Configuration
import android.os.SystemClock
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Keep the same native selection owner across size changes; its context owns the toolbar font scale. */
class ReaderPageSelectionToolbarLayoutTest {
    @Test fun actionsStayInsideTheViewportThroughFontAndSizeChanges() {
        val copy = AtomicInteger()
        val selectAll = AtomicInteger()
        val clear = AtomicInteger()
        val normalTextSp = mutableMapOf<String, Float>()
        val groups = listOf(listOf(Triple(320, 180, 1f)),
            listOf(Triple(320, 180, 2f), Triple(240, 180, 2f), Triple(240, 140, 2f)),
            listOf(Triple(320, 180, 1f)))
        for ((groupIndex, cases) in groups.withIndex()) {
            launchReaderTestActivity().use { scenario ->
                var actions: NativePageSelectionActions? = null
                lateinit var owner: View
                try {
                    for ((width, height, scale) in cases) {
                        var expectedCopies = 0
                        var expectedSelections = 0
                        scenario.onActivity { activity ->
                            val density = activity.resources.displayMetrics.density
                            if (actions == null) {
                                val context = ContextThemeWrapper(activity, android.R.style.Theme_Material_Light_NoActionBar)
                                context.applyOverrideConfiguration(Configuration(activity.resources.configuration).apply { fontScale = scale })
                                val frame = FrameLayout(context)
                                owner = View(context)
                                frame.addView(owner, FrameLayout.LayoutParams((width * density).toInt(), (height * density).toInt()))
                                activity.setContentView(frame)
                                actions = NativePageSelectionActions(owner, { true }, { copy.incrementAndGet() },
                                    { selectAll.incrementAndGet() }, { clear.incrementAndGet() })
                            } else {
                                val targetWidth = (width * density).toInt()
                                val targetHeight = (height * density).toInt()
                                owner.layoutParams = owner.layoutParams.apply {
                                    this.width = targetWidth
                                    this.height = targetHeight
                                }
                            }
                        }
                        await(scenario) {
                            val d = owner.resources.displayMetrics.density
                            owner.isAttachedToWindow && !owner.isLayoutRequested &&
                                kotlin.math.abs(owner.width - width * d) <= 1f && kotlin.math.abs(owner.height - height * d) <= 1f
                        }
                        scenario.onActivity {
                            val d = owner.resources.displayMetrics.density
                            requireNotNull(actions).show(Rect(((width / 2f - 30f) * d).toInt(), ((height - 50) * d).toInt(),
                                ((width / 2f + 30f) * d).toInt(), ((height - 10) * d).toInt()), true)
                        }
                        val labels = listOf("Copy", "Select all", "Clear")
                        await(scenario) {
                            val viewport = screenBounds(owner)
                            labels.all { label -> findAction(owner.context, label)?.let { action ->
                                val bounds = screenBounds(action)
                                !action.isLayoutRequested && selectionActionTextMetrics(action) != null &&
                                    kotlin.math.abs(action.resources.configuration.fontScale - scale) < .01f &&
                                    bounds.left >= viewport.left - 1 && bounds.top >= viewport.top - 1 &&
                                    bounds.right <= viewport.right + 1 && bounds.bottom <= viewport.bottom + 1
                            } == true }
                        }
                        scenario.onActivity { activity ->
                            val viewport = screenBounds(owner)
                            val d = activity.resources.displayMetrics.density
                            val boxes = labels.associateWith { label ->
                                val view = requireNotNull(findAction(activity, label))
                                assertTrue("$label must remain enabled", view.isEnabled)
                                val bounds = screenBounds(view)
                                val visible = Rect()
                                assertTrue("$label must be visible", view.getLocalVisibleRect(visible))
                                visible.offset(bounds.left.toInt(), bounds.top.toInt())
                                assertTrue("$label must not be clipped", visible.left <= bounds.left + 1 && visible.top <= bounds.top + 1 &&
                                    visible.right >= bounds.right - 1 && visible.bottom >= bounds.bottom - 1)
                                assertTrue("$label must retain a 48 dp target", bounds.width() >= 48 * d - 1 && bounds.height() >= 48 * d - 1)
                                assertTrue("$label must stay inside the reading viewport", bounds.left >= viewport.left - 1 &&
                                    bounds.top >= viewport.top - 1 && bounds.right <= viewport.right + 1 && bounds.bottom <= viewport.bottom + 1)
                                val text = requireNotNull(selectionActionTextMetrics(view))
                                assertEquals("$label must inherit the requested font scale", scale, text.label.resources.configuration.fontScale, .01f)
                                if (scale == 1f) normalTextSp.putIfAbsent(label, text.textSizePx / text.label.resources.displayMetrics.density)
                                val expectedTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                                    normalTextSp.getValue(label), text.label.resources.displayMetrics)
                                assertEquals("$label must render at the requested font scale", expectedTextSize, text.textSizePx, .5f)
                                assertCompleteSelectionActionLabel(label, text)
                                bounds
                            }
                            labels.forEachIndexed { index, label -> labels.drop(index + 1).forEach { other ->
                                val a = boxes.getValue(label); val b = boxes.getValue(other)
                                assertTrue("Actions must not overlap", a.right <= b.left + 1 || b.right <= a.left + 1 ||
                                    a.bottom <= b.top + 1 || b.bottom <= a.top + 1)
                            } }
                            val selectedTop = viewport.top + (height - 50) * d
                            val selectedBottom = viewport.top + (height - 10) * d
                            val top = boxes.values.minOf { it.top }; val bottom = boxes.values.maxOf { it.bottom }
                            val toolbarHeight = bottom - top; val gap = 8 * d
                            if (selectedTop - viewport.top >= toolbarHeight + 2 * gap) assertTrue(bottom <= selectedTop - gap + 1)
                            else if (viewport.bottom - selectedBottom >= toolbarHeight + 2 * gap) assertTrue(top >= selectedBottom + gap - 1)
                            if (scale == 1f) assertTrue(boxes.values.all { kotlin.math.abs(it.centerY() - boxes.getValue("Copy").centerY()) <= 1f })
                            assertEquals("Live viewport resize must not clear selection", 0, clear.get())
                            expectedCopies = copy.get() + 1
                            expectedSelections = selectAll.get() + 1
                            tap(activity, requireNotNull(findAction(activity, "Copy")))
                            tap(activity, requireNotNull(findAction(activity, "Select all")))
                        }
                        await(scenario) { copy.get() == expectedCopies && selectAll.get() == expectedSelections }
                    }
                    assertEquals(0, clear.get())
                    if (groupIndex == groups.lastIndex) {
                        scenario.onActivity { activity -> tap(activity, requireNotNull(findAction(activity, "Clear"))) }
                        await(scenario) { clear.get() == 1 && findAction(owner.context, "Copy") == null }
                    }
                } finally { scenario.onActivity { actions?.close() } }
            }
        }
        assertEquals(groups.sumOf { it.size }, copy.get())
        assertEquals(groups.sumOf { it.size }, selectAll.get())
        assertEquals(1, clear.get())
    }

    private fun findAction(context: android.content.Context, label: String): View? {
        var current = context
        while (current is android.content.ContextWrapper && current !is ReaderTestActivity) current = current.baseContext
        val activity = current as? ReaderTestActivity ?: return null
        return activity.testViewWindows().firstNotNullOfOrNull { root ->
            nativeTestTextAction(root, label)
        }
    }

    private fun tap(activity: ReaderTestActivity, target: View) {
        activity.verifyTestDisplay()
        val root = target.rootView
        assertTrue("Selection action must belong to an owned app window", activity.testViewWindows().any { it === root })
        assertTrue(root.isAttachedToWindow && target.isShown)
        val origin = IntArray(2).also(root::getLocationOnScreen)
        val bounds = screenBounds(target)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now + if (action == MotionEvent.ACTION_UP) 1L else 0L,
                action, bounds.centerX() - origin[0], bounds.centerY() - origin[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private fun screenBounds(view: View): RectF {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return RectF(location[0].toFloat(), location[1].toFloat(), (location[0] + view.width).toFloat(), (location[1] + view.height).toFloat())
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (true) {
            var ready = false
            scenario.onActivity { ready = predicate() }
            if (ready) return
            assertTrue("Native selection toolbar did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
