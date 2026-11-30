package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.components.NativeSettingsRow
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderPanelFocusTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun acceptedPanelDismissalRejectsFocusedEnter(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val file = File(fixture.context.root, "panel-focus.md").apply { writeText("Panel focus fixture\n") }
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.info != null && !it.loading && it.canExport }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            var exports = 0
            var dismissals = 0
            scenario.onActivity { activity ->
                panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId,
                    { dismissals++ }, {}, { exports++ }, {})
                panels.show("export")
            }
            fun focusedText(): NativeSettingsRow {
                var target: NativeSettingsRow? = null
                val deadline = SystemClock.uptimeMillis() + 5000
                while (target == null && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val dialog = panels.currentDialog
                        val button = dialog?.window?.decorView?.let { root -> descendants(root).filterIsInstance<NativeSettingsRow>().firstOrNull { it.titleView.text == "Text" } }
                        if (dialog?.window?.decorView?.hasWindowFocus() == true && button?.requestFocus() == true) target = button
                    }
                    if (target == null) SystemClock.sleep(20)
                }
                return requireNotNull(target) { "Export action did not gain focus" }
            }
            fun enter(button: View) {
                button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            val initial = focusedText()
            scenario.onActivity { enter(initial) }
            val firstDeadline = SystemClock.uptimeMillis() + 5000
            var firstComplete = false
            while (!firstComplete && SystemClock.uptimeMillis() < firstDeadline) {
                scenario.onActivity { firstComplete = exports == 1 }
                if (!firstComplete) SystemClock.sleep(20)
            }
            scenario.onActivity {
                assertEquals("Open action accepts focused Enter", 1, exports)
                panels.show("export")
            }
            val retained = focusedText()
            scenario.onActivity {
                assertTrue(panels.requestDismiss())
                enter(retained)
                retained.performClick()
                assertEquals("Accepted dismissal blocks queued focused input", 1, exports)
            }
            val end = SystemClock.uptimeMillis() + 5000
            var complete = false
            while (!complete && SystemClock.uptimeMillis() < end) {
                scenario.onActivity { complete = dismissals >= 2 }
                if (!complete) SystemClock.sleep(20)
            }
            scenario.onActivity {
                assertTrue("Dismissal must complete", complete)
                assertEquals(1, exports)
                panels.dispose()
            }
        }
        Unit
    }
}
