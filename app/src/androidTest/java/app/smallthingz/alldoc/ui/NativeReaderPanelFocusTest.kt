package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.KeyCharacterMap
import android.view.InputDevice
import android.view.WindowManager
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

    @Test fun replacementPanelRejectsRetiredDismissKeysButAcceptsItsOwnFreshPress(): Unit =
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady }
            launchReaderTestActivity().use { scenario ->
                lateinit var panels: NativeReaderPanels
                var dismissals = 0
                scenario.onActivity { activity ->
                    activity.setContentView(android.widget.FrameLayout(activity))
                    panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId,
                        { dismissals++ }, {}, {}, {})
                }
                var nextDown = SystemClock.uptimeMillis()
                fun key(down: Long, code: Int, action: Int, repeat: Int = 0, flags: Int = 0) =
                    KeyEvent(down, maxOf(down, SystemClock.uptimeMillis()), action, code, repeat, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
                fun await(message: String, ready: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    while (SystemClock.uptimeMillis() < deadline) {
                        var complete = false
                        scenario.onActivity { complete = ready() }
                        if (complete) return
                        SystemClock.sleep(20)
                    }
                    scenario.onActivity { assertTrue(message, ready()) }
                }
                fun assertOpen(current: NativeReaderPanels.ReaderPanelDialog, expectedDismissals: Int) {
                    assertSame(current, panels.currentDialog)
                    assertTrue(current.isShowing)
                    // close() keeps currentDialog during its exit animation. This immediate
                    // flag assertion detects a wrongly accepted close before that animation ends.
                    assertEquals("A stale release must not begin dismissing the replacement", 0,
                        requireNotNull(current.window).attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                    assertEquals(expectedDismissals, dismissals)
                }
                try {
                    for ((expectedDismissals, code) in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE).withIndex()) {
                        lateinit var retired: NativeReaderPanels.ReaderPanelDialog
                        lateinit var current: NativeReaderPanels.ReaderPanelDialog
                        val heldDown = ++nextDown
                        scenario.onActivity {
                            panels.show("appearance")
                            retired = requireNotNull(panels.currentDialog)
                        }
                        await("Initial panel must own its window") { retired.window?.decorView?.hasWindowFocus() == true }
                        scenario.onActivity {
                            assertTrue(retired.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_DOWN)))
                            panels.show("about")
                            current = requireNotNull(panels.currentDialog)
                            assertNotSame(retired, current)
                        }
                        await("Replacement panel must own its window") { current.window?.decorView?.hasWindowFocus() == true }
                        scenario.onActivity {
                            assertOpen(current, expectedDismissals)
                            current.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_UP))
                            assertOpen(current, expectedDismissals)
                            // A held repeat cannot arm the new dialog either.
                            current.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_DOWN, repeat = 1))
                            current.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_UP))
                            assertOpen(current, expectedDismissals)
                            retired.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_UP))
                            assertOpen(current, expectedDismissals)

                            val cancelled = ++nextDown
                            current.dispatchKeyEvent(key(cancelled, code, KeyEvent.ACTION_DOWN))
                            current.dispatchKeyEvent(key(cancelled, code, KeyEvent.ACTION_UP, flags = KeyEvent.FLAG_CANCELED))
                            current.dispatchKeyEvent(key(cancelled, code, KeyEvent.ACTION_UP))
                            assertOpen(current, expectedDismissals)
                            val mismatched = ++nextDown
                            current.dispatchKeyEvent(key(mismatched, code, KeyEvent.ACTION_DOWN))
                            current.dispatchKeyEvent(key(mismatched + 1, code, KeyEvent.ACTION_UP))
                            assertOpen(current, expectedDismissals)

                            val fresh = ++nextDown
                            current.dispatchKeyEvent(key(fresh, code, KeyEvent.ACTION_DOWN))
                            current.dispatchKeyEvent(key(fresh, code, KeyEvent.ACTION_DOWN, repeat = 1))
                            current.dispatchKeyEvent(key(fresh, code, KeyEvent.ACTION_UP))
                        }
                        await("A fresh paired press must dismiss exactly once") {
                            panels.currentDialog == null && dismissals == expectedDismissals + 1
                        }
                        scenario.onActivity {
                            current.dispatchKeyEvent(key(heldDown, code, KeyEvent.ACTION_UP))
                            assertEquals(expectedDismissals + 1, dismissals)
                        }
                    }
                } finally { scenario.onActivity { panels.dispose() } }
            }
            Unit
        }
}
