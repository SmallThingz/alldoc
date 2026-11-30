package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class NativeReaderTextLifecycleTest {
    @Test fun detachedRowDropsSelectionActionAndReattachedRowRestoresIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        lateinit var first: TextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    view.setItemViewCacheSize(100)
                    activity.setContentView(view)
                    val text = (0 until 300).joinToString("\n") { "Line $it " + "long content ".repeat(20) }
                    view.bind(NativeReaderTextState(1, text, null, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (view.adapter?.itemCount ?: 0) > 2 && view.findViewHolderForAdapterPosition(0) != null }
                scenario.onActivity {
                    first = view.findViewHolderForAdapterPosition(0)!!.itemView as TextView
                    assertTrue(first.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
                    view.scrollToPosition(view.adapter!!.itemCount - 1)
                }
                await(scenario) { view.findViewHolderForAdapterPosition(0) == null }
                scenario.onActivity {
                    assertFalse(first.isAttachedToWindow)
                    assertTrue("A detached cached row must not keep selection actions",
                        first.createAccessibilityNodeInfo().actionList.none { it.label == "Start selection here" })
                    view.scrollToPosition(0)
                }
                await(scenario) { view.findViewHolderForAdapterPosition(0) != null }
                scenario.onActivity {
                    val current = view.findViewHolderForAdapterPosition(0)!!.itemView as TextView
                    assertTrue("Reattached or rebound rows must regain selection actions",
                        current.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" })
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun detachedEmptyTextSkipsPreparationAndPreparesWhenMountedWithText() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val prepare = NativeReaderTextView::class.java.getDeclaredField("prepare").apply { isAccessible = true }
        val empty = NativeReaderTextState(41, null, null, false, TextPosition(), Color.BLACK, Color.WHITE, "", false)
        lateinit var view: NativeReaderTextView
        var created = false
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    created = true
                    assertFalse(view.isAttachedToWindow)
                    view.bind(empty)
                    assertEquals(0, view.adapter?.itemCount)
                    assertNull("A detached empty bind must not start a text preparation job", prepare.get(view))

                    activity.setContentView(view)
                    view.bind(empty.copy(text = "The PDF text is now available.", active = true))
                }
                await(scenario) { view.findViewHolderForAdapterPosition(0) != null }
                scenario.onActivity {
                    val row = requireNotNull(view.findViewHolderForAdapterPosition(0)).itemView as TextView
                    assertEquals("The PDF text is now available.", row.text.toString())
                    val node = row.createAccessibilityNodeInfo()
                    try { assertTrue(node.actionList.any { it.label == "Start selection here" }) }
                    finally { node.recycle() }
                }
            } finally {
                if (created) scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for text row lifecycle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
