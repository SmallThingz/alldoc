package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReaderFocusTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun inactiveReaderSearchRejectsKeysWhileForegroundFieldAcceptsThem() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "focus-reader.md").apply { writeText("# Searchable document\n") }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = "text/markdown") }
            fixture.await { !it.loading && it.info != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var foreground: EditText
                lateinit var search: EditText
                var collector: Job? = null
                var active = true
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        val root = FrameLayout(activity)
                        root.addView(route.view, FrameLayout.LayoutParams(-1, -1))
                        foreground = EditText(activity).apply {
                            contentDescription = "Foreground setting"
                            isEnabled = false
                            visibility = View.GONE
                        }
                        root.addView(foreground, FrameLayout.LayoutParams(-1, -2))
                        activity.setContentView(root)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }
                        route.bind(true)
                        requireNotNull(find(route.view, "Find")).performClick()
                    }
                    await { var ready = false; scenario.onActivity {
                        val found = find(route.view, "Find in text") as? EditText
                            ?: find(route.view, "Find in document") as? EditText
                        if (found != null && found.isShown && found.isEnabled) { search = found; ready = true }
                    }; ready }
                    scenario.onActivity { assertTrue(search.requestFocus()) }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_A)
                    await { var value = ""; scenario.onActivity { value = search.text.toString() }; value.equals("a", true) }
                    var savedQuery = ""
                    scenario.onActivity {
                        savedQuery = search.text.toString()
                        active = false
                        route.bind(false)
                        route.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        foreground.visibility = View.VISIBLE
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, route.view.importantForAccessibility)
                        assertFalse(search.isEnabled)
                        assertFalse(foreground.isEnabled)
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_B)
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals("An inactive retained search must not receive hardware input", savedQuery, search.text.toString())
                        assertEquals("A disabled foreground fixture must not receive input", "", foreground.text.toString())
                        foreground.isEnabled = true
                        assertTrue(foreground.requestFocus())
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_C)
                    await { var value = ""; scenario.onActivity { value = foreground.text.toString() }; value.equals("c", true) }
                    scenario.onActivity {
                        assertEquals("Typing in the foreground must not change hidden search", savedQuery, search.text.toString())
                        foreground.visibility = View.GONE
                        active = true
                        route.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        route.bind(true)
                        assertTrue(search.requestFocus())
                        search.setSelection(search.text.length)
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_D)
                    await { var value = ""; scenario.onActivity { value = search.text.toString() }; value.length == savedQuery.length + 1 }
                    scenario.onActivity { assertTrue(search.text.toString().endsWith("d", true)) }
                } finally {
                    scenario.onActivity { collector?.cancel(); route.dispose() }
                }
            }
        }
    }

    private fun find(view: View, description: String): View? {
        if (view.contentDescription == description) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), description)?.let { return it }
        }
        return null
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(30)
        }
        fail("Reader focus did not settle")
    }
}
