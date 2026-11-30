package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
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
import java.util.concurrent.atomic.AtomicReference

class NativeMarkdownCodePanLifecycleTest {
    @Test fun panFollowsCodeFragmentsThroughRecyclingZoomAndRecreation() {
        val document = MarkdownDocument.parse(buildString {
            append("```\n")
            repeat(100) { append("wide content ".repeat(20)).append(it).append(" TARGET\n") }
            append("```\n")
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val position = AtomicReference(TextPosition())
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (view.adapter?.itemCount ?: 0) > 1 && firstTable(view)?.let { it.childCount > 0 && it.getChildAt(0).width > it.width + 200 } == true }
                scenario.onActivity { requireNotNull(firstTable(view)).scrollTo(200, 0) }
                await(scenario) { position.get().horizontalOffset >= 0 && firstTable(view)?.scrollX == 200 }
                val anchor = position.get().horizontalOffset
                scenario.onActivity { view.scrollToPosition(view.adapter!!.itemCount - 1) }
                await(scenario) { view.findViewHolderForAdapterPosition(view.adapter!!.itemCount - 1) != null && firstTable(view)?.scrollX == 200 }
                scenario.onActivity { view.scrollToPosition(0) }
                await(scenario) { view.findViewHolderForAdapterPosition(0) != null && firstTable(view)?.scrollX == 200 }
                scenario.onActivity {
                    val zoom = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }.id
                    assertTrue(view.performAccessibilityAction(zoom, null))
                }
                await(scenario) { position.get().zoom > 1f && (firstTable(view)?.scrollX ?: 0) > 0 }
                assertEquals("Zoom retains the horizontal source column", anchor, position.get().horizontalOffset)
                val saved = position.get()
                scenario.onActivity { activity ->
                    view.dispose()
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, saved, Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (firstTable(view)?.scrollX ?: 0) > 0 }
                assertEquals(anchor, position.get().horizontalOffset)
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun firstTable(view: View): HorizontalScrollView? {
        if (view is HorizontalScrollView && view.isShown) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) firstTable(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for code pan", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
