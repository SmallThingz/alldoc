package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Jump content and hardware key handling, restricted to this Activity's dialog window. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ReaderPageJumpTest {
    private fun await(message: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            assertTrue(message, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(10)
        }
    }

    private fun ReaderTestActivity.jumpField(): Pair<View, EditText>? =
        testViewWindows(includeDialogs = true).firstNotNullOfOrNull { decor ->
            nativeTestViews(decor).filterIsInstance<EditText>().firstOrNull { it.contentDescription == "Page number" }
                ?.let { decor to it }
        }

    private fun frames(scenario: ActivityScenario<ReaderTestActivity>, decor: View) {
        val ready = CountDownLatch(1)
        val callback = object : Runnable {
            var count = 0
            override fun run() {
                if (++count == 3) ready.countDown() else decor.postOnAnimation(this)
            }
        }
        scenario.onActivity { decor.postOnAnimation(callback) }
        try { assertTrue("The owned Jump window did not deliver three frames", ready.await(5, TimeUnit.SECONDS)) }
        finally { scenario.onActivity { decor.removeCallbacks(callback) } }
    }

    @Test fun jumpWaitsForInputEligibilityThenHardwareKeysNavigateOnce() {
        launchReaderTestActivity().use { scenario ->
            var allowed = false
            val pages = AtomicInteger()
            val destination = AtomicInteger(-1)
            lateinit var chrome: NativeDocumentChrome
            fun state(active: Boolean) = NativeDocumentChromeState(
                identity = 1, active = active, title = "Document", loading = false, hasDocument = true,
                searching = false, query = "", searchCount = "", searchCanStep = false,
                searchUnavailable = false, searchTextFallback = false, searchRetry = false,
                canSearch = true, canShare = true, canExport = true, canContents = true,
                canNotes = true, notesVisible = false, textMode = false, horizontal = false,
                textAvailable = true, presentationAvailable = true, continuous = false,
                page = 0, pageCount = 217, sheets = emptyList(), selectedSheet = 0, working = null,
                palette = NativeReaderPalette(false, -1, -1, -1, -16777216, -16777216, -16777216))
            scenario.onActivity { activity ->
                val saved = Bundle().apply {
                    putBoolean("readerChromeShown", true)
                    putString("readerChromeDialog", "jump")
                    putLong("readerChromeDialogIdentity", 1L)
                }
                chrome = NativeDocumentChrome(activity, NativeDocumentChromeCallbacks(
                    allowed = { allowed }, home = {}, info = {}, share = {}, export = {}, cancelWork = {},
                    openSearch = {}, query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {},
                    contents = {}, notes = {}, appearance = {}, pageView = { _, _ -> }, textView = {},
                    jump = { _, page -> destination.set(page); pages.incrementAndGet() }, sheet = { _, _ -> }), saved)
                activity.setContentView(chrome)
                chrome.bind(state(false))
            }
            var activityDecor: View? = null
            scenario.onActivity { activityDecor = it.window.decorView }
            frames(scenario, requireNotNull(activityDecor))
            scenario.onActivity { activity ->
                assertNull("Suspended Jump must not take field focus", activity.jumpField())
                assertEquals(0, pages.get())
                allowed = true
                chrome.bind(state(true))
            }
            lateinit var dialog: View
            await("Jump did not automatically focus when input became eligible") {
                var focused = false
                scenario.onActivity { activity ->
                    activity.jumpField()?.let { (decor, field) ->
                        focused = decor.hasWindowFocus() && field.isFocused && field.width > 0
                        if (focused) dialog = decor
                    }
                }
                focused
            }
            scenario.onActivity { activity ->
                val field = requireNotNull(activity.jumpField()).second
                assertEquals("1", field.text.toString())
                assertEquals(0, field.selectionStart)
                assertEquals(1, field.selectionEnd)
                assertEquals(0, pages.get())
            }
            fun key(code: Int) {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val (decor, field) = requireNotNull(activity.jumpField())
                    assertSame(dialog, decor)
                    assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                    assertTrue("Hardware keys must reach the actually focused field",
                        field.isFocused)
                    val time = SystemClock.uptimeMillis()
                    fun event(action: Int) = KeyEvent(time, SystemClock.uptimeMillis(), action,
                        code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                    try { decor.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN)) }
                    finally { decor.dispatchKeyEvent(event(KeyEvent.ACTION_UP)) }
                }
            }
            key(KeyEvent.KEYCODE_2)
            key(KeyEvent.KEYCODE_1)
            key(KeyEvent.KEYCODE_5)
            await("Hardware digit keys did not replace the initially selected page") {
                var typed = false
                scenario.onActivity { activity ->
                    typed = activity.jumpField()?.second?.text?.toString() == "215"
                }
                typed
            }
            assertEquals("Typing must not navigate before Enter", 0, pages.get())
            key(KeyEvent.KEYCODE_ENTER)
            await("Hardware Enter did not navigate and dismiss Jump") {
                pages.get() == 1 && destination.get() == 214
            }
            await("Dismissed Jump retained its editable content") {
                var absent = false
                scenario.onActivity { absent = it.jumpField() == null }
                absent
            }
            assertEquals(1, pages.get())
            assertEquals(214, destination.get())
            scenario.onActivity { chrome.dispose() }
        }
    }
}
