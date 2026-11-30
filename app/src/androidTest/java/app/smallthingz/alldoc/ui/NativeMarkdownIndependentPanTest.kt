package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class NativeMarkdownIndependentPanTest {
    @Test fun separateCodeBlocksKeepIndependentHorizontalPositionsAcrossEviction() {
        fun block(label: String) = "```\n" + (0 until 80).joinToString("\n") { "$label $it " + "wide ".repeat(60) } + "\n```\n"
        val document = MarkdownDocument.parse(block("FIRST_BLOCK") + "\nmiddle\n\n" + block("SECOND_BLOCK"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { scroller(view, "FIRST_BLOCK")?.let { it.childCount > 0 && it.getChildAt(0).width > it.width + 200 } == true }
                scenario.onActivity { requireNotNull(scroller(view, "FIRST_BLOCK")).scrollTo(180, 0) }
                await(scenario) { scroller(view, "FIRST_BLOCK")?.scrollX == 180 }
                scenario.onActivity { view.scrollToPosition(view.adapter!!.itemCount - 1) }
                await(scenario) { scroller(view, "SECOND_BLOCK")?.let { it.childCount > 0 && it.getChildAt(0).width > it.width + 100 } == true }
                scenario.onActivity {
                    val second = requireNotNull(scroller(view, "SECOND_BLOCK"))
                    assertEquals("A separate code block starts at its own column", 0, second.scrollX)
                    second.scrollTo(80, 0)
                }
                scenario.onActivity { view.scrollToPosition(0) }
                await(scenario) { view.findViewHolderForAdapterPosition(0) != null && scroller(view, "FIRST_BLOCK")?.scrollX == 180 }
                scenario.onActivity { view.scrollToPosition(view.adapter!!.itemCount - 1) }
                await(scenario) { scroller(view, "SECOND_BLOCK")?.scrollX == 80 }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun scroller(view: View, marker: String): HorizontalScrollView? {
        fun contains(v: View): Boolean = (v is TextView && marker in v.text) ||
            (v is ViewGroup && (0 until v.childCount).any { contains(v.getChildAt(it)) })
        if (view is HorizontalScrollView && view.isShown && contains(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) scroller(view.getChildAt(i), marker)?.let { return it }
        return null
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for independent code pan", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
