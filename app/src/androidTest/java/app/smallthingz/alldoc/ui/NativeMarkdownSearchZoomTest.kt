package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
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

class NativeMarkdownSearchZoomTest {
    @Test fun selectedSearchMatchSurvivesZoomAndReaderRecreation() {
        val document = MarkdownDocument.parse("First MATCH_NEEDLE\n\n" + "Long paragraph ".repeat(600) +
            "\n\nSecond MATCH_NEEDLE\n\nThird MATCH_NEEDLE")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val result = AtomicReference<Pair<Int, Int>>()
        val position = AtomicReference(TextPosition())
        lateinit var view: NativeReaderTextView
        val callbacks = NativeReaderTextCallbacks(onPosition = { _, value -> position.set(value) },
            onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, current, count -> result.set(current to count) })
        fun state(zoom: Float) = NativeReaderTextState(1, null, document, false, TextPosition(zoom = zoom),
            Color.BLACK, Color.WHITE, "MATCH_NEEDLE", true)
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, callbacks)
                    activity.setContentView(view)
                    view.bind(state(1f))
                }
                await(scenario) { result.get() == (1 to 3) }
                var selected = -1
                scenario.onActivity {
                    view.stepMatch(1)
                    selected = requireNotNull(view.selectedSearchOffset())
                    assertEquals(document.plainText.indexOf("MATCH_NEEDLE", document.plainText.indexOf("MATCH_NEEDLE") + 1), selected)
                    val zoom = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }.id
                    assertTrue(view.performAccessibilityAction(zoom, null))
                }
                await(scenario) { position.get().zoom > 1f && result.get() == (2 to 3) }
                scenario.onActivity { assertEquals(selected, view.selectedSearchOffset()) }
                scenario.onActivity { activity ->
                    view.dispose()
                    result.set(null)
                    view = NativeReaderTextView(activity, scope, callbacks)
                    activity.setContentView(view)
                    view.bind(state(position.get().zoom))
                    view.restoreSearchOffset(selected)
                }
                await(scenario) { result.get() == (2 to 3) && view.selectedSearchOffset() == selected }
            } finally {
                scenario.onActivity { view.dispose() }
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
            assertTrue("Timed out waiting for Markdown search", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
