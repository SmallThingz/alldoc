package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
import java.util.concurrent.atomic.AtomicReference

class NativeMarkdownManualPanRestorationTest {
    @Test fun manualCodeAndTablePanSurvivesRecreationAfterFind() {
        fun document(prefix: Int) = MarkdownDocument.parse("```\nCODE_START " + "wide ".repeat(prefix) + "needle " + " tail".repeat(30) + " other" +
            "\n```\n\n" + (0 until 80).joinToString("\n\n", postfix = "\n\n") { "Spacer $it" } +
            "| Heading | Value |\n| --- | --- |\n| TABLE_START " + "wide ".repeat(prefix) + "needle " +
            " tail".repeat(30) + " other | End |\n")
        val document = document(35)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val result = AtomicReference<Pair<Int, Int>>()
        val position = AtomicReference(TextPosition())
        lateinit var view: NativeReaderTextView
        val callbacks = NativeReaderTextCallbacks(onPosition = { _, value -> position.set(value) }, onScrollEnd = {},
            onLink = { _, _ -> }, onSearchResult = { _, current, count -> result.set(current to count) })
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, callbacks)
                    val host = FrameLayout(activity)
                    host.addView(view, FrameLayout.LayoutParams((260 * activity.resources.displayMetrics.density).toInt(), -1))
                    activity.setContentView(host)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (view.adapter?.itemCount ?: 0) > 0 }
                scenario.onActivity { view.search("needle") }
                for ((index, label) in listOf("CODE_START", "TABLE_START").withIndex()) {
                    if (index > 0) scenario.onActivity { view.stepMatch(1) }
                    await(scenario) { result.get() == (index + 1 to 2) && scroller(view, label)?.let { glyphVisible(it, "needle") } == true }
                    var manual = 0
                    var selected = 0
                    scenario.onActivity {
                        val scroll = requireNotNull(scroller(view, label))
                        assertTrue("Find must reveal a horizontally distant match", scroll.scrollX > 100)
                        scroll.scrollTo(scroll.scrollX - 80, 0)
                        manual = scroll.scrollX
                        assertTrue(manual > 0)
                        selected = requireNotNull(view.selectedSearchOffset())
                    }
                    await(scenario) { position.get().horizontalOffset >= 0 }
                    val saved = position.get()
                    result.set(null)
                    scenario.onActivity { activity ->
                        view.dispose()
                        view = NativeReaderTextView(activity, scope, callbacks)
                        val host = FrameLayout(activity)
                        host.addView(view, FrameLayout.LayoutParams((260 * activity.resources.displayMetrics.density).toInt(), -1))
                        activity.setContentView(host)
                        view.bind(NativeReaderTextState(1, null, document, false, saved, Color.BLACK, Color.WHITE, "needle", true))
                        view.restoreSearchOffset(selected)
                    }
                    await(scenario) { result.get() == (index + 1 to 2) && scroller(view, label) != null }
                    await(scenario) { kotlin.math.abs((scroller(view, label)?.scrollX ?: -1000) - manual) <= 2 }
                    var resized = 0
                    scenario.onActivity { activity ->
                        resized = (230 * activity.resources.displayMetrics.density).toInt()
                        view.layoutParams = view.layoutParams.apply { width = resized }
                    }
                    await(scenario) { view.width == resized && scroller(view, label) != null }
                    await(scenario) { kotlin.math.abs((scroller(view, label)?.scrollX ?: -1000) - manual) <= 2 }
                }
                scenario.onActivity { view.stepMatch(-1) }
                await(scenario) { result.get() == (1 to 2) && scroller(view, "CODE_START")?.let { glyphVisible(it, "needle") } == true }
                scenario.onActivity { view.search("other") }
                await(scenario) { result.get() == (1 to 2) && scroller(view, "CODE_START")?.let { glyphVisible(it, "other") } == true }
                scenario.onActivity {
                    val scroll = requireNotNull(scroller(view, "CODE_START"))
                    scroll.scrollTo((scroll.scrollX - 80).coerceAtLeast(0), 0)
                    view.bind(NativeReaderTextState(2, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "other", true))
                }
                val originalOffset = document.plainText.indexOf("other")
                val changedOffset = document(40).plainText.indexOf("other")
                await(scenario) { result.get() == (1 to 2) && view.selectedSearchOffset() == originalOffset &&
                    scroller(view, "CODE_START")?.let { glyphVisible(it, "other") } == true }
                scenario.onActivity {
                    val scroll = requireNotNull(scroller(view, "CODE_START"))
                    scroll.scrollTo((scroll.scrollX - 80).coerceAtLeast(0), 0)
                    view.bind(NativeReaderTextState(2, null, document(40), false, TextPosition(), Color.BLACK, Color.WHITE, "other", true))
                }
                await(scenario) { result.get() == (1 to 2) && view.selectedSearchOffset() == changedOffset &&
                    scroller(view, "CODE_START")?.let { glyphVisible(it, "other") } == true }
                val selected = scenarioValue(scenario) { requireNotNull(view.selectedSearchOffset()) }
                val saved = position.get()
                scenario.onActivity {
                    view.bind(NativeReaderTextState(2, null, null, true, saved, Color.BLACK, Color.WHITE, "other", true))
                    view.restoreSearchOffset(selected)
                    view.bind(NativeReaderTextState(2, null, document(40), false, saved, Color.BLACK, Color.WHITE, "other", true))
                }
                await(scenario) { result.get() == (1 to 2) && view.selectedSearchOffset() == selected }
                scenario.onActivity { view.search("CODE_START") }
                await(scenario) { result.get() == (1 to 1) && scroller(view, "CODE_START")?.let { glyphVisible(it, "CODE_START") } == true }
                scenario.onActivity { view.scrollToPosition(view.adapter!!.itemCount - 1) }
                await(scenario) { scroller(view, "CODE_START") == null }
                scenario.onActivity { view.stepMatch(1) }
                await(scenario) { result.get() == (1 to 1) && scroller(view, "CODE_START")?.let { glyphVisible(it, "CODE_START") } == true }
                val origin = scenarioValue(scenario) { requireNotNull(scroller(view, "CODE_START")).scrollX }
                scenario.onActivity { requireNotNull(scroller(view, "CODE_START")).scrollTo(origin + 200, 0) }
                await(scenario) { (scroller(view, "CODE_START")?.scrollX ?: origin) > origin + 10 }
                scenario.onActivity { view.stepMatch(1) }
                await(scenario) { result.get() == (1 to 1) && scroller(view, "CODE_START")?.let { glyphVisible(it, "CODE_START") } == true }
                assertEquals(origin, scenarioValue(scenario) { requireNotNull(scroller(view, "CODE_START")).scrollX })
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun scroller(view: View, marker: String): HorizontalScrollView? {
        if (view is HorizontalScrollView && view.isShown && text(view)?.text?.contains(marker) == true) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) scroller(view.getChildAt(i), marker)?.let { return it }
        return null
    }
    private fun text(view: View): TextView? {
        if (view is TextView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) text(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun glyphVisible(scroll: HorizontalScrollView, marker: String): Boolean {
        val row = text(scroll) ?: return false
        val index = row.text.indexOf(marker)
        val layout = row.layout ?: return false
        if (index < 0) return false
        val rowLocation = IntArray(2); val scrollLocation = IntArray(2)
        row.getLocationOnScreen(rowLocation); scroll.getLocationOnScreen(scrollLocation)
        for (offset in index until index + marker.length) {
            val left = rowLocation[0] + row.totalPaddingLeft + minOf(layout.getPrimaryHorizontal(offset), layout.getPrimaryHorizontal(offset + 1))
            val right = rowLocation[0] + row.totalPaddingLeft + maxOf(layout.getPrimaryHorizontal(offset), layout.getPrimaryHorizontal(offset + 1))
            val line = layout.getLineForOffset(offset)
            val top = rowLocation[1] + row.totalPaddingTop + layout.getLineTop(line)
            val bottom = rowLocation[1] + row.totalPaddingTop + layout.getLineBottom(line)
            if (left >= right || top >= bottom || left < scrollLocation[0] || right > scrollLocation[0] + scroll.width ||
                top < scrollLocation[1] || bottom > scrollLocation[1] + scroll.height) return false
        }
        return true
    }
    private fun <T> scenarioValue(scenario: ActivityScenario<ReaderTestActivity>, get: () -> T): T {
        var result: T? = null
        scenario.onActivity { result = get() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for Markdown pan restoration", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
