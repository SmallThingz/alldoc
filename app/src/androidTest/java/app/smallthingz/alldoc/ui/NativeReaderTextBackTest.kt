package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeReaderTextBackTest {
    @Test fun predictiveTextBackFollowsCancelsAndCommitsOnlyTextMode() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "back.md").apply { writeText("# Heading\n\nText for the reader.\n") }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { it.textMode && !it.textLoading && (it.text != null || it.markdown != null) }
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
                    await(scenario) { findText(route.view)?.let { it.isShown && it.width > 0 } == true && route.followBack(0f) }
                    scenario.onActivity {
                        val container = requireNotNull(findText(route.view)).parent as View
                        assertTrue(route.followBack(.5f))
                        assertEquals(container.height / 2f, requireNotNull(container.clipBounds).height().toFloat(), 1f)
                        assertEquals("The text stays stationary", 0f, container.translationX, 0f)
                        assertTrue("Progress does not navigate", fixture.reader.textMode)
                        route.cancelBack()
                        assertEquals(0f, container.translationX, 0f)
                        assertEquals(1f, container.scaleX, 0f)
                        assertTrue(fixture.reader.textMode)
                        assertTrue(route.followBack(.5f))
                        assertTrue(route.handleBack())
                        assertFalse("Commit leaves text mode", fixture.reader.textMode)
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
            assertTrue("Text did not become the active reader", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
