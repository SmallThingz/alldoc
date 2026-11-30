package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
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

class NativeMarkdownTableFormattingTest {
    @Test fun projectedTableRetainsLinksBoldAndRightToLeftGlyphDirection() {
        val document = MarkdownDocument.parse("| Heading | Value |\n|---|---|\n" +
            "| עברית | [TARGET_LINK](https://example.invalid/) |\n" +
            "| plain | **TARGET_BOLD** |\n")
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
                await(scenario) {
                    val row = tableText(view)
                    row?.layout != null && row.text.toString().contains("TARGET_BOLD") &&
                        (row.text as? Spanned)?.getSpans(0, row.text.length, ClickableSpan::class.java)?.isNotEmpty() == true
                }
                scenario.onActivity {
                    val row = requireNotNull(tableText(view))
                    val text = row.text as Spanned
                    val link = text.toString().indexOf("TARGET_LINK")
                    val bold = text.toString().indexOf("TARGET_BOLD")
                    val rtl = text.toString().indexOf("עברית")
                    assertTrue(link >= 0 && bold >= 0 && rtl >= 0)
                    assertEquals(1, text.getSpans(link, link + "TARGET_LINK".length, ClickableSpan::class.java).size)
                    assertTrue(text.getSpans(bold, bold + "TARGET_BOLD".length, StyleSpan::class.java)
                        .any { it.style and Typeface.BOLD != 0 })
                    assertTrue(row.layout.isRtlCharAt(rtl))
                    val line = row.layout.getLineForOffset(rtl)
                    assertTrue(row.layout.getLineBottom(line) > row.layout.getLineTop(line))
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun tableText(view: View): TextView? {
        if (view is TextView && view.text.toString().contains("TARGET_LINK")) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) tableText(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for projected table", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
