package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeReaderTextCoverTest {
    @Test fun coveringReaderPublishesVisibleTextAnchorBeforeRevokingInput() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "cover.md").apply {
                writeText((0 until 600).joinToString("\n\n") { "Paragraph $it has text to scroll." })
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && (it.text != null || it.markdown != null) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var collector: Job? = null
                var active = true
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }
                        route.bind(true)
                    }
                    await(scenario) { findText(route.view)?.let { it.isShown && it.childCount > 0 } == true }
                    scenario.onActivity { requireNotNull(findText(route.view)).scrollBy(0, 1000) }
                    await(scenario) { fixture.reader.textPosition.offset > 0 }
                    scenario.onActivity {
                        val text = requireNotNull(findText(route.view))
                        val visible = text.captureViewport()
                        assertTrue(visible.offset > 0)
                        // A state update can precede the cover before a scheduled view refresh.
                        fixture.reader.updateTextPosition(TextPosition())
                        active = false
                        route.bind(false)
                        assertEquals("Cover must publish the final visible source position", visible, fixture.reader.textPosition)
                        assertTrue(text.createAccessibilityNodeInfo().actionList.none { it.label == "Zoom in" })
                    }
                    scenario.onActivity {
                        active = true
                        route.bind(true)
                        assertTrue(fixture.reader.textPosition.offset > 0)
                    }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    private fun findText(view: View): NativeReaderTextView? {
        if (view is NativeReaderTextView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findText(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Reader did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
