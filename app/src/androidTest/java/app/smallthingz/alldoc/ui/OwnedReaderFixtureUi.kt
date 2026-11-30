package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import org.junit.Assert.fail

/** Only the explicitly owned fixture Activity supplies nodes and actions. */
internal class OwnedReaderFixtureUi(private val scenario: ActivityScenario<ReaderTestActivity>) {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun visit(test: (View) -> Boolean): Boolean {
        var result = false
        scenario.onActivity { activity ->
            var count = 0
            fun walk(view: View, depth: Int): Boolean {
                check(++count <= 4096) { "Owned fixture Views exceeded their bound" }
                if (depth > 24 || !view.isShown ||
                    view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS ||
                    !view.getLocalVisibleRect(Rect())) return false
                if (view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO && test(view)) return true
                return view is ViewGroup && (0 until view.childCount).any { walk(view.getChildAt(it), depth + 1) }
            }
            result = walk(activity.window.decorView, 0)
        }
        return result
    }

    private fun matches(view: View, label: String) =
        (view is TextView && view.text.toString() == label) || view.contentDescription?.toString() == label

    fun visible(label: String) = visit { matches(it, label) }

    fun countLabel(label: String): Int {
        var count = 0
        visit { if (matches(it, label)) count++; false }
        return count
    }

    fun labelBounds(label: String): Rect? {
        var result: Rect? = null
        visit { view ->
            if (!matches(view, label)) false else {
                val local = Rect()
                val position = IntArray(2)
                if (!view.getLocalVisibleRect(local)) false else {
                    view.getLocationInWindow(position)
                    local.offset(position[0], position[1])
                    result = local
                    true
                }
            }
        }
        return result
    }

    fun clickLabel(label: String) = await {
        visit { view ->
            if (!matches(view, label)) false else {
                var owner: View? = view
                while (owner != null && !owner.hasOnClickListeners()) owner = owner.parent as? View
                owner?.let { it.isEnabled && it.isShown && it.performClick() } == true
            }
        }
    }

    fun await(scroll: Boolean = false, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            if (ready()) return
            if (scroll) visit { view -> view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) }
            SystemClock.sleep(40)
        }
        fail("Owned fixture did not expose the expected state")
    }
}
