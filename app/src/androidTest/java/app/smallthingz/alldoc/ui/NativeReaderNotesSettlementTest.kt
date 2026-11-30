package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class NativeReaderNotesSettlementTest {
    @Test fun navigationResizesCurrentNotesOnceAndDeferredSettlementSurvivesCover() {
        val info = DocumentInfo("Slides", "application/pdf", "pdf", 3, true, "visual", supportsNotes = true)
        val notes = DocumentNotes(listOf(DocumentNote("Long first note", page = 0), DocumentNote("Short second note", page = 1)))
        val sizes = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            lateinit var pane: NativeReaderNotesPane
            fun bind(page: Int, active: Boolean, navigation: Int) {
                pane.bind(info, notes, false, page, 1, active, { active }, {}, null, { sizes.incrementAndGet() }, navigation)
            }
            scenario.onActivity { activity ->
                pane = NativeReaderNotesPane(activity)
                activity.setContentView(pane)
                bind(0, true, 0)
            }
            await(scenario) { visible(pane, "Long first note") }
            assertEquals(0, sizes.get())
            scenario.onActivity { bind(1, false, 1) }
            assertEquals("A covered pane must defer sizing", 0, sizes.get())
            scenario.onActivity { bind(1, true, 1) }
            await(scenario) { visible(pane, "Short second note") }
            assertEquals("Settled navigation causes one sizing change", 1, sizes.get())
            scenario.onActivity { bind(1, true, 1) }
            assertEquals("Unchanged binding cannot repeat the resize", 1, sizes.get())
            scenario.onActivity {
                val filter = nativeTestViews(pane).first { it.contentDescription == "Show all notes" }
                assertTrue(filter.performClick())
            }
            await(scenario) { visible(pane, "Long first note") && visible(pane, "Short second note") }
            val afterFilter = sizes.get()
            scenario.onActivity { bind(0, true, 2) }
            assertEquals("All-notes view does not resize on page navigation", afterFilter, sizes.get())
            scenario.onActivity { pane.release() }
        }
    }

    private fun visible(root: View, text: String): Boolean = nativeTestViews(root)
        .filterIsInstance<TextView>().any { it.isShown && it.text.toString().contains(text) }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, ready: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (true) {
            var done = false
            scenario.onActivity { done = ready() }
            if (done) return
            assertTrue("Timed out waiting for notes", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(16)
        }
    }
}
