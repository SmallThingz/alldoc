package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderOverlayLifecycleTest {
    private fun find(view: View, description: String): View? {
        if (view.contentDescription == description || (description == "File info" && view is TextView &&
            view.contentDescription?.toString() == "${view.text}, File info")) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index), description)?.let { return it }
        return null
    }
    @Suppress("DEPRECATION")
    private fun assertFileInfoName(title: TextView, expectedTitle: String) {
        assertEquals(expectedTitle, title.text.toString())
        assertEquals("$expectedTitle, File info", title.contentDescription.toString())
        val node = title.createAccessibilityNodeInfo()
        try {
            assertEquals(Button::class.java.name, node.className.toString())
            assertEquals(expectedTitle, node.text.toString())
            assertEquals("$expectedTitle, File info", node.contentDescription.toString())
            assertTrue(node.isClickable)
            assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        } finally { node.recycle() }
    }
    private fun state(identity: Long, title: String, active: Boolean = true) = NativeDocumentChromeState(
        identity, active, title, false, true, false, "", "", false, false, false, false,
        true, true, true, true, true, false, false, false, true, true, false, 0, 3,
        emptyList(), 0, null, NativeReaderPalette(false, -1, -1, -1, -16777216, -16777216, -16777216))
    private fun callbacks(allowed: (Long) -> Boolean, onInfo: (Long) -> Unit) = NativeDocumentChromeCallbacks(
        allowed = allowed, home = {}, info = onInfo, share = {}, export = {}, cancelWork = {}, openSearch = {},
        query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {}, contents = {}, notes = {},
        appearance = {}, pageView = { _, _ -> }, textView = {}, jump = { _, _ -> }, sheet = { _, _ -> })

    @Test fun hiddenOverlayRetainsViewsReadsLatestStateAndReleasesInputOnOwnerChange() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var root: FrameLayout
            lateinit var title: TextView
            var current = 1L
            val invoked = mutableListOf<Long>()
            val documentTaps = AtomicInteger()
            scenario.onActivity { activity ->
                val document = Button(activity).apply { text = "Document surface"; setOnClickListener { documentTaps.incrementAndGet() } }
                root = FrameLayout(activity).apply { addView(document, FrameLayout.LayoutParams(-1, -1)) }
                chrome = NativeDocumentChrome(activity, callbacks({ it == current }, { invoked.add(it) }))
                root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
                activity.setContentView(root)
                chrome.bind(state(1, "First overlay title"))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                title = requireNotNull(find(chrome, "File info")) as TextView
                assertTrue(title.isShown)
                assertFileInfoName(title, "First overlay title")
                assertTrue(title.requestFocusFromTouch())
                chrome.bind(state(1, "Renamed visible document.md"))
                assertSame("Rebinding keeps the focused title", title, find(chrome, "File info"))
                assertTrue(title.hasFocus())
                assertFileInfoName(title, "Renamed visible document.md")
                assertTrue(title.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(listOf(1L), invoked)
                chrome.toggleFromDocumentTap(1)
                assertFalse(title.isShown)
                chrome.bind(state(1, "Updated hidden title"))
                assertFalse(title.isShown)
                title.performClick()
                assertEquals("Hidden controls reject retained clicks", listOf(1L), invoked)
                val now = SystemClock.uptimeMillis()
                val x = root.width / 2f; val y = root.height / 2f
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, x, y, 0)
                try { assertTrue(root.dispatchTouchEvent(down)); assertTrue(root.dispatchTouchEvent(up)) }
                finally { down.recycle(); up.recycle() }
                assertEquals("Hidden controls must let the document receive touches", 1, documentTaps.get())
                chrome.toggleFromDocumentTap(1)
                assertSame("Reveal retains the native view", title, find(chrome, "File info"))
                assertFileInfoName(title, "Updated hidden title")
                assertTrue(title.isShown)
                current = 2
                title.performClick()
                assertEquals("Retired document cannot receive input", listOf(1L), invoked)
                chrome.bind(state(2, "Second document"))
                assertSame("Document replacement retains the title control", title, find(chrome, "File info"))
                assertFileInfoName(title, "Second document")
                title.performClick()
                assertEquals(listOf(1L, 2L), invoked)
                chrome.dispose()
                title.performClick()
                assertEquals("Disposed owner cannot receive input", listOf(1L, 2L), invoked)
            }
        }
    }

    @Test fun tooltipAndItsActionRetireWhenOwnerIsHiddenOrInactive() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            val calls = AtomicInteger()
            scenario.onActivity { activity ->
                val handlers = callbacks({ true }, {}).copy(appearance = { calls.incrementAndGet() })
                chrome = NativeDocumentChrome(activity, handlers)
                activity.setContentView(chrome)
                chrome.bind(state(1, "Document"))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val anchor = requireNotNull(find(chrome, "Reading appearance"))
                assertEquals("Reading appearance", anchor.tooltipText)
                assertTrue(anchor.performClick())
                assertEquals(1, calls.get())
                chrome.bind(state(1, "Document", active = false))
                assertNull("Inactive owner retires tooltip", anchor.tooltipText)
                anchor.performClick()
                assertEquals(1, calls.get())
                chrome.bind(state(1, "Document"))
                assertSame(anchor, find(chrome, "Reading appearance"))
                assertEquals("Reading appearance", anchor.tooltipText)
                chrome.toggleFromDocumentTap(1)
                assertNull("Hidden chrome retires tooltip", anchor.tooltipText)
                anchor.performClick()
                assertEquals(1, calls.get())
                chrome.toggleFromDocumentTap(1)
                assertEquals("Reading appearance", anchor.tooltipText)
                chrome.dispose()
                assertNull("Disposed owner retires tooltip", anchor.tooltipText)
                anchor.performClick()
                assertEquals(1, calls.get())
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun visibleTooltipAndPendingShowAreRetiredWithTheOverlay() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var anchor: View
            scenario.onActivity { activity ->
                chrome = NativeDocumentChrome(activity, callbacks({ true }, {}))
                activity.setContentView(chrome)
                chrome.bind(state(1, "Document"))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            fun containsTooltip(view: View): Boolean {
                if (view is TextView && view.isShown && view.text == "Reading appearance") return true
                if (view is ViewGroup) for (index in 0 until view.childCount) if (containsTooltip(view.getChildAt(index))) return true
                return false
            }
            fun popup(): Boolean {
                var found = false
                scenario.onActivity { activity -> found = activity.testViewWindows(includeDialogs = true).any(::containsTooltip) }
                return found
            }
            fun await(message: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 5000
                while (!predicate()) {
                    assertTrue(message, SystemClock.uptimeMillis() < deadline)
                    SystemClock.sleep(20)
                }
            }
            scenario.onActivity {
                anchor = requireNotNull(find(chrome, "Reading appearance"))
                anchor.requestRectangleOnScreen(Rect(0, 0, anchor.width, anchor.height), true)
                assertTrue(anchor.performLongClick())
            }
            await("The owned tooltip did not appear", ::popup)
            scenario.onActivity { chrome.bind(state(1, "Document", active = false)) }
            await("Inactive chrome retained the tooltip") { !popup() }
            scenario.onActivity { chrome.bind(state(1, "Document")); assertTrue(anchor.performLongClick()) }
            await("The restored tooltip did not appear", ::popup)
            scenario.onActivity { chrome.toggleFromDocumentTap(1) }
            await("Hidden chrome retained the tooltip") { !popup() }
            scenario.onActivity {
                chrome.toggleFromDocumentTap(1)
                assertTrue(anchor.performLongClick())
                chrome.toggleFromDocumentTap(1)
            }
            await("A same-turn tooltip survived hiding") { !popup() }
            SystemClock.sleep(100)
            assertFalse("A retired tooltip appeared late", popup())
            scenario.onActivity { chrome.dispose() }
        }
    }
}
