package app.smallthingz.alldoc.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeTabBar

/** Adoption-patch fixture: requires the proposed private revealSelectedNavigation method.
 * Real attached Home and framework accessibility focus; no screen-reader traversal claim.
 */
@RunWith(AndroidJUnit4::class)
class NativeHomeNavigationRevealTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun passiveRevealPrioritizesAccessibilityOverOppositeKeyboardFocus() = withTouchExploration {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            for (accessibilityId in listOf("recents", "folders")) {
                checkReveal(direction, accessibilityId)
            }
        }
    }

    private fun checkReveal(direction: Int, accessibilityId: String) = launchReaderTestActivity().use { scenario ->
        lateinit var home: NativeReaderHome
        lateinit var tabs: NativeTabBar
        var ownedHome: NativeReaderHome? = null
        var libraryCallbacks = 0
        val keyboardId = if (accessibilityId == "recents") "folders" else "recents"
        val case = "direction=$direction accessibility=$accessibilityId keyboard=$keyboardId"
        try {
            scenario.onActivity { activity ->
                val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    fontScale = 2f
                    densityDpi = 160
                })
                home = NativeReaderHome(context).also { ownedHome = it }
                home.layoutDirection = direction
                home.onLibrarySelected = { libraryCallbacks++ }
                home.render(NativeReaderHomeState(colors = NativeHomeColors(Color.BLACK, Color.DKGRAY,
                    Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), libraryAccessGranted = true))
                tabs = nativeTestViews(home).filterIsInstance<NativeTabBar>().single()
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(context.readerDp(240), context.readerDp(320)))
                })
            }
            await("Home attached and laid out: $case") {
                home.hasWindowFocus() && home.isAttachedToWindow && !home.isLayoutRequested &&
                    !tabs.isLayoutRequested && tabs.width > 0 && tabs.height > 0
            }
            val accessibility = checkNotNull(tabs.choiceView(accessibilityId))
            val keyboard = checkNotNull(tabs.choiceView(keyboardId))
            var selected: String? = null
            var savedTab = -1
            var callbacks = -1
            var checked = emptyMap<String, Boolean>()
            val productionRequest = tabs.onSelectionRequest
            scenario.onActivity {
                assertEquals(direction, tabs.layoutDirection)
                selected = tabs.selectedId
                savedTab = home.saveHomeState().getInt("tab")
                callbacks = libraryCallbacks
                checked = listOf("recents", "library", "folders").associateWith {
                    checkNotNull(tabs.choiceView(it)).isChecked
                }
                accessibility.requestRectangleOnScreen(Rect(0, 0, accessibility.width, accessibility.height), true)
                assertTrue("Acquire actual accessibility focus: $case", accessibility.performAccessibilityAction(
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
                // Fixture-local admission, independent of the device's preceding touch-mode state.
                keyboard.isFocusableInTouchMode = true
                assertTrue(keyboard.requestFocus())
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue(accessibility.isAccessibilityFocused)
                assertTrue(keyboard.hasFocus())
                // Start at the wrong end, so a no-op or keyboard-first reveal cannot pass.
                keyboard.requestRectangleOnScreen(Rect(0, 0, keyboard.width, keyboard.height), true)
                assertTrue("Keyboard end must initially be fully visible: $case", fullyVisible(keyboard))
                assertFalse("Opposite accessibility end must initially be clipped: $case", fullyVisible(accessibility))
                NativeReaderHome::class.java.getDeclaredMethod("revealSelectedNavigation").apply {
                    isAccessible = true
                }.invoke(home)
            }
            await("Passive reveal must fully expose accessibility focus: $case") { fullyVisible(accessibility) }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue("Accessibility destination stays fully visible: $case", fullyVisible(accessibility))
                assertSame(accessibility, tabs.choiceView(accessibilityId))
                assertSame(keyboard, tabs.choiceView(keyboardId))
                assertTrue(accessibility.isAccessibilityFocused)
                assertSame(keyboard, home.findFocus())
                val accessibilityNode = checkNotNull(accessibility.createAccessibilityNodeInfo())
                val keyboardNode = checkNotNull(keyboard.createAccessibilityNodeInfo())
                try {
                    assertTrue(accessibilityNode.isAccessibilityFocused)
                    assertTrue(keyboardNode.isFocused)
                    assertEquals(accessibilityId == selected, accessibilityNode.isSelected)
                    assertEquals(keyboardId == selected, keyboardNode.isSelected)
                } finally { accessibilityNode.recycle(); keyboardNode.recycle() }
                assertEquals(selected, tabs.selectedId)
                assertEquals(savedTab, home.saveHomeState().getInt("tab"))
                assertEquals("Passive reveal cannot invoke library selection", callbacks, libraryCallbacks)
                assertSame("Keep the production activation callback", productionRequest, tabs.onSelectionRequest)
                checked.forEach { (id, value) -> assertEquals(value, checkNotNull(tabs.choiceView(id)).isChecked) }
            }
        } finally {
            scenario.onActivity {
                ownedHome?.let { owner ->
                    try {
                        nativeTestViews(owner).filter { it.isAccessibilityFocused }.forEach {
                            it.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null)
                        }
                    } finally { owner.release() }
                }
            }
        }
    }

    private fun fullyVisible(view: View): Boolean {
        val full = nativeHomeBounds(view, clipped = false) ?: return false
        val visible = nativeHomeBounds(view) ?: return false
        return visible.contains(full)
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(message)
    }

    private fun withTouchExploration(test: () -> Unit) {
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val serviceInfo = checkNotNull(automation.serviceInfo)
        val originalFlags = serviceInfo.flags
        val manager = checkNotNull(instrumentation.targetContext.getSystemService(AccessibilityManager::class.java))
        val ready = CountDownLatch(1)
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
            if (enabled) ready.countDown()
        }
        try {
            instrumentation.runOnMainSync {
                manager.addTouchExplorationStateChangeListener(listener)
                if (manager.isTouchExplorationEnabled) ready.countDown()
            }
            serviceInfo.flags = originalFlags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            automation.serviceInfo = serviceInfo
            assertTrue("Requires actual UiAutomation touch exploration", ready.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(manager.isEnabled && manager.isTouchExplorationEnabled) }
            test()
        } finally {
            try { instrumentation.runOnMainSync { manager.removeTouchExplorationStateChangeListener(listener) } }
            finally {
                serviceInfo.flags = originalFlags
                automation.serviceInfo = serviceInfo
            }
        }
    }
}
