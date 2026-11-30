package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.View
import android.view.ViewGroup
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

class NativeMarkdownProjectionReplacementTest {
    @Test fun highlightRetainsRowAndReplacementRejectsOldMapping() {
        val old = MarkdownDocument.parse("| Name | Value |\n|---|---|\n| Old | OLD_REQUEST |\n")
        val replacement = MarkdownDocument.parse("| Longer heading | Value |\n|---|---|\n| Longer cell | NEW_REQUEST |\n")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, old, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { row(view, "OLD_REQUEST")?.layout != null }
                lateinit var original: TextView
                scenario.onActivity { original = requireNotNull(row(view, "OLD_REQUEST")); view.search("OLD_REQUEST") }
                await(scenario) {
                    val current = row(view, "OLD_REQUEST")
                    val text = current?.text as? Spanned
                    text != null && text.getSpans(0, text.length, BackgroundColorSpan::class.java).isNotEmpty()
                }
                scenario.onActivity {
                    assertSame("Highlight should retain the native row", original, row(view, "OLD_REQUEST"))
                    view.bind(NativeReaderTextState(2, null, replacement, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { row(view, "NEW_REQUEST")?.layout != null && row(view, "OLD_REQUEST") == null }
                scenario.onActivity {
                    assertNull("The displaced projection must not remain visible", row(view, "OLD_REQUEST"))
                    assertNotNull(row(view, "NEW_REQUEST"))
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }
    private fun row(view: View, marker: String): TextView? {
        if (view is TextView && view.isShown && marker in view.text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) row(view.getChildAt(i), marker)?.let { return it }
        return null
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for table projection", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
