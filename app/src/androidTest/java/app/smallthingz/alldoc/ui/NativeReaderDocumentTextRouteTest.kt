package app.smallthingz.alldoc.ui

import android.net.Uri
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import android.widget.HorizontalScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeReaderDocumentTextRouteTest {
    @Test fun projectedTablePanPublishesSourceAnchor() = ReaderPersistenceTest().Fixture().use { fixture ->
        val source = File(fixture.context.root, "route-table.md").apply {
            writeText("| " + (1..12).joinToString(" | ") { "Long column $it" } + " |\n" +
                "| " + (1..12).joinToString(" | ") { "---" } + " |\n" +
                "| " + (1..12).joinToString(" | ") { "Long cell contents $it" } + " |\n")
        }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(source)) }
        fixture.await { !it.loading && it.info != null }
        fixture.act { it.setTextMode(true) }
        fixture.await { it.textMode && !it.textLoading && it.markdown != null }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            var collector: Job? = null
            try {
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    activity.setContentView(route.view)
                    collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                    route.bind(true)
                }
                await(scenario) {
                    val reader = findReader(route.view)
                    val table = reader?.let(::findTable)
                    table != null && table.childCount > 0 && table.getChildAt(0).width > table.width
                }
                scenario.onActivity {
                    val table = requireNotNull(findReader(route.view)?.let(::findTable))
                    table.scrollTo(200, 0)
                    assertTrue("Projected table must pan", table.scrollX > 0)
                }
                fixture.await { it.textPosition.horizontalOffset >= 0 }
            } finally {
                scenario.onActivity { collector?.cancel(); route.dispose() }
            }
        }
    }

    @Test fun restoredSourceAnchorSurvivesRouteRecreationAndTextCanBeSelectedByTouch() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "route-text.md").apply {
                writeText((0 until 600).joinToString("\n\n") { "Paragraph $it with readable content and more words." })
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && (it.markdown != null || it.text != null) }
            var offset = -1
            fixture.act { model ->
                val canonical = model.markdown?.plainText ?: requireNotNull(model.text)
                offset = canonical.indexOf("Paragraph 400")
                assertTrue(offset > 0)
                model.updateTextPosition(TextPosition(offset = offset))
            }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) { visibleText(route.view).any { "Paragraph 400" in it.text } }
                    scenario.onActivity { activity ->
                        route.dispose()
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        route.bind(true)
                    }
                    await(scenario) { visibleText(route.view).any { "Paragraph 400" in it.text } }
                    var x = 0f
                    var y = 0f
                    var down = 0L
                    fun control(label: String) = nativeTestViews(route.view).first { it.isShown && it.contentDescription == label }
                    fun selectedWord(): String? {
                        val row = visibleText(route.view).firstOrNull { "Paragraph 400" in it.text } ?: return null
                        val spans = row.text as? Spanned ?: return null
                        val selection = spans.getSpans(0, spans.length, BackgroundColorSpan::class.java)
                            .firstOrNull { it.backgroundColor == 0x663f74d8 } ?: return null
                        return spans.subSequence(spans.getSpanStart(selection), spans.getSpanEnd(selection)).toString()
                    }
                    scenario.onActivity {
                        assertTrue(control("Find").performClick())
                        val editor = control("Find in text") as EditText
                        assertTrue(editor.hasFocus())
                        editor.setText("Paragraph 400")
                    }
                    await(scenario) { findReader(route.view)?.selectedSearchOffset() == offset &&
                        visibleText(route.view).any { "Paragraph 400" in it.text && !it.isLayoutRequested } }
                    scenario.onActivity {
                        val reader = requireNotNull(findReader(route.view))
                        val row = visibleText(reader).first { "Paragraph 400" in it.text }
                        val target = row.text.indexOf("readable") + 3
                        val line = row.layout.getLineForOffset(target)
                        val readerLocation = IntArray(2); val rowLocation = IntArray(2)
                        reader.getLocationOnScreen(readerLocation); row.getLocationOnScreen(rowLocation)
                        x = rowLocation[0] - readerLocation[0] + row.totalPaddingLeft + row.layout.getPrimaryHorizontal(target)
                        y = (rowLocation[1] - readerLocation[1] + row.totalPaddingTop + row.layout.getLineBaseline(line)).toFloat()
                        down = SystemClock.uptimeMillis()
                        val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0)
                        try { reader.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong() + 150)
                    scenario.onActivity {
                        val reader = requireNotNull(findReader(route.view))
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
                        try { reader.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    await(scenario) { selectedWord() == "readable" }
                    scenario.onActivity {
                        assertTrue(requireNotNull(findReader(route.view)).hasFocus())
                        assertTrue(route.handleBack())
                        assertNull(selectedWord())
                        assertEquals("Paragraph 400", (control("Find in text") as TextView).text.toString())
                        assertEquals(offset, requireNotNull(findReader(route.view)).selectedSearchOffset())
                        assertTrue(route.handleBack())
                        assertFalse(nativeTestViews(route.view).any { it.isShown && it.contentDescription == "Close search" })
                    }
                    await(scenario) { findReader(route.view)?.selectedSearchOffset() == null &&
                        visibleText(route.view).any { "Paragraph 400" in it.text } }
                    scenario.onActivity {
                        val reader = requireNotNull(findReader(route.view))
                        val row = visibleText(reader).first { "Paragraph 400" in it.text }
                        val range = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 9)
                        }
                        assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, range))
                        assertFalse(route.canPredictBack())
                        assertFalse(route.followBack(.5f))
                        assertTrue(route.handleBack())
                        assertSame(reader, findReader(route.view))
                        assertNull(selectedWord())
                    }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    @Test fun linkFailuresStayVisibleAndRetainedLinksCannotLaunchFromAnotherDocument() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "route-link.md").apply {
                writeText("[Open link](https://example.invalid/first)\n")
            }
            val replacement = File(fixture.context.root, "route-link-next.md").apply {
                writeText("[Open another link](https://example.invalid/second)\n")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && it.markdown != null }
            val originalIdentity = fixture.reader.documentId
            val originalText = fixture.reader.text
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                val unavailable = ActivityNotFoundException("synthetic missing link handler").apply {
                    initCause(IllegalStateException("synthetic handler cause"))
                }
                val denied = SecurityException("synthetic denied link handler")
                var failure: RuntimeException? = unavailable
                val launched = mutableListOf<Intent>()
                fun currentLink(): Pair<TextView, ClickableSpan>? = visibleText(route.view).firstNotNullOfOrNull { row ->
                    val spans = row.text as? Spanned
                    spans?.getSpans(0, spans.length, ClickableSpan::class.java)?.firstOrNull()?.let { row to it }
                }
                lateinit var retained: Pair<TextView, ClickableSpan>
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {}, launchLink = { intent ->
                            launched += intent
                            failure?.let { throw it }
                        })
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    await(scenario) { currentLink() != null }
                    scenario.onActivity {
                        retained = requireNotNull(currentLink())
                        retained.second.onClick(retained.first)
                        assertEquals(1, launched.size)
                        val missingHandler = requireNotNull(fixture.reader.errorPresentation)
                        assertEquals("No app can open this link. Install a compatible app and try again.", fixture.reader.error)
                        assertEquals(unavailable.stackTraceToString(), missingHandler.diagnostic)
                        assertFalse(missingHandler.retryOpening)
                        assertEquals(originalIdentity, fixture.reader.documentId)
                        assertEquals(originalText, fixture.reader.text)
                        retained.second.onClick(retained.first)
                        assertEquals(1, launched.size)
                        assertSame(missingHandler, fixture.reader.errorPresentation)
                        fixture.reader.dismissError(); route.bind(true)
                        assertNull(fixture.reader.errorPresentation)
                        failure = denied
                        requireNotNull(currentLink()).let { (row, link) -> link.onClick(row) }
                        assertEquals(2, launched.size)
                        val deniedAccess = requireNotNull(fixture.reader.errorPresentation)
                        assertEquals("This link could not be opened. Check that you have permission to open it.",
                            fixture.reader.error)
                        assertEquals(denied.stackTraceToString(), deniedAccess.diagnostic)
                        assertFalse(deniedAccess.retryOpening)
                        assertEquals(originalIdentity, fixture.reader.documentId)
                        assertEquals(originalText, fixture.reader.text)
                        fixture.reader.dismissError(); route.bind(true)
                        failure = null
                        requireNotNull(currentLink()).let { (row, link) -> link.onClick(row) }
                        assertEquals(3, launched.size)
                        assertEquals(Intent.ACTION_VIEW, launched.last().action)
                        assertEquals(Uri.parse("https://example.invalid/first"), launched.last().data)
                        assertEquals(originalIdentity, fixture.reader.documentId)
                        assertEquals(originalText, fixture.reader.text)
                        assertNull(fixture.reader.error)
                        route.bind(false)
                        retained.second.onClick(retained.first)
                        assertEquals(3, launched.size)
                        assertNull(fixture.reader.error)
                        route.bind(true)
                    }
                    fixture.act { it.open(Uri.fromFile(replacement)) }
                    fixture.await { it.documentId != originalIdentity && !it.loading && it.info != null }
                    fixture.act { it.setTextMode(true) }
                    fixture.await { it.textMode && !it.textLoading && it.markdown != null }
                    await(scenario) { currentLink()?.first?.text?.contains("Open another link") == true }
                    scenario.onActivity {
                        retained.second.onClick(retained.first)
                        assertEquals(3, launched.size)
                        assertNull(fixture.reader.error)
                        failure = null
                        requireNotNull(currentLink()).let { (row, link) -> link.onClick(row) }
                        assertEquals(4, launched.size)
                        assertEquals(Intent.ACTION_VIEW, launched.last().action)
                        assertEquals(Uri.parse("https://example.invalid/second"), launched.last().data)
                        assertNull(fixture.reader.error)
                    }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
        }
    }

    private fun findReader(view: View): NativeReaderTextView? {
        if (view is NativeReaderTextView && view.isShown) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findReader(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun findTable(view: View): HorizontalScrollView? {
        if (view is HorizontalScrollView && view.isShown) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findTable(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun visibleText(view: View): List<TextView> {
        val found = ArrayList<TextView>()
        fun visit(child: View) {
            if (!child.isShown) return
            if (child is TextView && child.parent is RecyclerView) found.add(child)
            if (child is ViewGroup) for (i in 0 until child.childCount) visit(child.getChildAt(i))
        }
        visit(view)
        return found
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for native text", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
