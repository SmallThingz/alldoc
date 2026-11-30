package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.os.SystemClock
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import androidx.core.view.ViewCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderControlsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun controlsStayVisibleWithoutInput() {
        launchReaderTestActivity().use { scenario ->
            lateinit var controls: NativeReaderControls
            lateinit var view: View
            scenario.onActivity { activity ->
                view = View(activity)
                activity.setContentView(view)
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            while (!view.hasWindowFocus() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            assertTrue("Fixture must have window focus", view.hasWindowFocus())
            scenario.onActivity { controls = NativeReaderControls(view, initialVisible = true) { } }
            try {
                SystemClock.sleep(5500)
                scenario.onActivity { assertTrue("Controls stay visible until the user hides them", controls.shown) }
            } finally { scenario.onActivity { controls.dispose() } }
        }
    }

    @Test fun scrollKeepsVisibilityAndDisabledGestureReleasesItsHold() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeFalse((context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).isTouchExplorationEnabled)
        instrumentation.runOnMainSync {
            val view = View(context)
            val controls = NativeReaderControls(view, initialVisible = true) { }
            try {
                fun event(action: Int, x: Float, y: Float, time: Long, enabled: Boolean = true) {
                    val motion = MotionEvent.obtain(time - 20, time, action, x, y, 0)
                    try { controls.observeTouch(motion, enabled) } finally { motion.recycle() }
                }
                val now = SystemClock.uptimeMillis()
                event(MotionEvent.ACTION_DOWN, 100f, 100f, now)
                event(MotionEvent.ACTION_MOVE, 100f, 400f, now + 20)
                event(MotionEvent.ACTION_UP, 100f, 400f, now + 40)
                assertTrue("Scrolling cannot hide visible controls", controls.shown)
                controls.hide()
                assertFalse(controls.shown)
                event(MotionEvent.ACTION_DOWN, 100f, 400f, now + 100)
                event(MotionEvent.ACTION_MOVE, 100f, 100f, now + 120)
                event(MotionEvent.ACTION_UP, 100f, 100f, now + 140)
                assertFalse("Scrolling cannot reveal hidden controls", controls.shown)
                event(MotionEvent.ACTION_DOWN, 100f, 100f, now + 200)
                assertTrue(controls.held)
                event(MotionEvent.ACTION_MOVE, 100f, 100f, now + 220, enabled = false)
                assertFalse("Disabling an active gesture releases its hold", controls.held)
                controls.reveal()
                controls.hide()
                assertFalse(controls.shown)
            } finally { controls.dispose() }
        }
    }

    @Test fun accessibilityActionAndPinnedControlsRespectVisibility() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeFalse((context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).isTouchExplorationEnabled)
        instrumentation.runOnMainSync {
            val view = View(context)
            val controls = NativeReaderControls(view, initialVisible = true) { }
            try {
                controls.configureReadingArea()
                assertEquals("Reading area", view.contentDescription)
                fun invoke(label: String) {
                    val info = view.createAccessibilityNodeInfo()
                    val action = info.actionList.single { it.label == label }
                    assertTrue(ViewCompat.performAccessibilityAction(view, action.id, Bundle()))
                    info.recycle()
                }
                invoke("Hide reading controls")
                assertFalse(controls.shown)
                invoke("Show reading controls")
                assertTrue(controls.shown)
                controls.setPinned(true)
                controls.hide()
                assertTrue("Pinned controls stay visible", controls.shown)
                controls.setPinned(false)
                controls.hide()
                assertFalse(controls.shown)
                controls.dispose()
                controls.reveal()
                controls.setPinned(true)
                assertFalse("Retired controls ignore stale input", controls.shown)
            } finally { controls.dispose() }
        }
    }
}
