package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.CopySettings
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.scroll.NativeVerticalViewport

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class NativeReaderClearCopiesKeyboardTest {
    @Test fun keyboardCancelTraversesCompactClearCopiesAndReturnsToExactOpener() =
        ReaderPersistenceTest().Fixture().use { state ->
            val body = "<FictionBook><body><section><p>Keep this owned copy.</p></section></body></FictionBook>"
            state.store.saveCopySettings(CopySettings(enabled = true, maxBytes = 4096, maxCount = 16))
            val (hash, uri) = state.retained(body)
            val copy = File(requireNotNull(uri.path))
            assertTrue("The fixture starts with the seeded copy", copy.isFile)
            state.launch(width = 0)
            state.await { it.compoundSettingsReady && !it.storageBusy && it.copyUsageCount == 1 }

            launchReaderTestActivity(doubleFont = true).use { scenario ->
                var mountedHost: NativeReaderHost? = null
                var initialTouchMode: TouchModeSnapshot? = null
                var testFailure: Throwable? = null
                try {
                    val host = read(scenario) { activity ->
                        assertEquals(2f, activity.resources.configuration.fontScale, 0f)
                        // The production host must see the real Activity to capture its currentFocus.
                        lateinit var host: NativeReaderHost
                        host = NativeReaderHost(activity, activity, state.reader, null, { false }, { route ->
                            check(route == "settings") { "Unexpected fixture route: $route" }
                            NativeReaderSettings(activity, state.reader, null, {}, {}, {}, { host.showClearCopies() }, {})
                        }, Bundle().apply { putStringArrayList("nativeReaderRoutes", arrayListOf("home", "settings")) },
                            {}, {}, { _, _ -> }, {})
                        mountedHost = host
                        activity.setContentView(host)
                        host.start()
                        host
                    }
                    await(scenario, "The mounted Settings opener never became ready") { activity ->
                        activity.window.decorView.hasWindowFocus() && clearOpener(host)?.let {
                            it.isEnabled && it.isAttachedToWindow && it.width > 0 && !it.isLayoutRequested
                        } == true
                    }
                    read(scenario) { activity ->
                        val decor = activity.window.decorView
                        assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                        val displayId = requireNotNull(decor.display).displayId
                        val inTouchMode = decor.isInTouchMode
                        if (inTouchMode) {
                            val admittedDisplay = InstrumentationRegistry.getArguments()
                                .getString("alldocClearCopiesTouchStartDisplay")
                            check(admittedDisplay == "0" && displayId == Display.DEFAULT_DISPLAY) {
                                "Clear Copies touch start requires host admission for physical display 0"
                            }
                            requireSingleFixtureDisplay(activity, displayId)
                        }
                        initialTouchMode = TouchModeSnapshot(decor, displayId, inTouchMode)
                        if (inTouchMode) press(activity.window, KeyEvent.KEYCODE_TAB, mayLeaveTouchMode = true)
                    }
                    await(scenario, "Window-delivered Tab did not enter keyboard mode") { activity ->
                        !activity.window.decorView.isInTouchMode
                    }
                    val opener = read(scenario) {
                        requireNotNull(clearOpener(host)).also {
                            // Seed the starting focus. From here every activation and traversal is by key.
                            assertTrue("Clear copies accepts starting keyboard focus", it.requestFocus())
                        }
                    }
                    await(scenario, "Clear copies did not own visible Settings focus") { activity ->
                        activity.currentFocus === opener && fullyVisible(opener)
                    }
                    read(scenario) { activity ->
                        assertNull(activity.clearCopiesSheet())
                        assertSame(opener, activity.currentFocus)
                        press(activity.window, KeyEvent.KEYCODE_ENTER)
                    }

                    await(scenario, "Enter on Clear copies did not open the owned dialog") { activity ->
                        activity.clearCopiesSheet()?.hasCurrentWindowFocus == true
                    }
                    val sheet = read(scenario) { requireNotNull(it.clearCopiesSheet()) }
                    val window = read(scenario) { requireNotNull(sheet.window) }
                    val dialogDecor = read(scenario) { window.decorView }
                    val compactSize = read(scenario) { activity ->
                        assertEquals(activity.window.decorView.display?.displayId, dialogDecor.display?.displayId)
                        val density = activity.resources.displayMetrics.density
                        val width = (320 * density).roundToInt()
                        val height = (240 * density).roundToInt()
                        window.setLayout(width, height)
                        width to height
                    }
                    val viewport = read(scenario) {
                        nativeTestViews(sheet.contentView).filterIsInstance<NativeVerticalViewport>().single()
                    }
                    await(scenario, "The owned sheet did not settle at the compact window bounds") { activity ->
                        val frame = sheet.contentView.parent as? View
                        activity.clearCopiesSheet() === sheet && sheet.hasCurrentWindowFocus &&
                            !dialogDecor.isInTouchMode && frame != null && frame.height in 1..compactSize.second &&
                            sheet.contentView.width in 1..compactSize.first && !sheet.contentView.isLayoutRequested &&
                            viewport.height > 0 && !viewport.isLayoutRequested &&
                            viewport.getChildAt(0)?.isLayoutRequested == false && fullyVisible(sheet.contentView)
                    }

                    val (cancel, clear) = read(scenario) { activity ->
                        assertFalse("The modal must cover the Settings opener", opener.isEnabled)
                        assertTrue("Settings must relinquish opener focus while covered", activity.currentFocus !== opener)
                        val buttons = nativeTestViews(viewport).filterIsInstance<NativeMaterialButtonView>()
                        val cancel = buttons.single {
                            it.label.getText() == activity.getString(R.string.clear_saved_copies_cancel)
                        }
                        val clear = buttons.single {
                            it.label.getText() == activity.getString(R.string.clear_saved_copies_confirm)
                        }
                        assertEquals(2f, cancel.resources.configuration.fontScale, 0f)
                        cancel to clear
                    }
                    val actions = read(scenario) { (clear.parent as ViewGroup).also { assertSame(it, cancel.parent) } }
                    val actionWidth = read(scenario) {
                        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                        clear.measure(free, free)
                        cancel.measure(free, free)
                        val width = maxOf(clear.measuredWidth, cancel.measuredWidth) + actions.paddingLeft + actions.paddingRight
                        val windowWidth = width + sheet.contentView.width - actions.width
                        actions.requestLayout()
                        window.setLayout(windowWidth, compactSize.second)
                        width
                    }
                    await(scenario, "The short dialog did not settle at the measured single-action width") { activity ->
                        activity.clearCopiesSheet() === sheet && sheet.hasCurrentWindowFocus &&
                            !viewport.isLayoutRequested && !viewport.getChildAt(0).isLayoutRequested &&
                            !actions.isLayoutRequested && !cancel.isLayoutRequested && !clear.isLayoutRequested &&
                            actions.width == actionWidth && viewport.height in 1..compactSize.second &&
                            fullyVisible(sheet.contentView)
                    }
                    read(scenario) {
                        assertTrue("Confirmation must be above Cancel in the measured stack",
                            clear.height > 0 && cancel.height > 0 && clear.bottom <= cancel.top)
                        assertTrue("The short viewport must clip the large-font content",
                            viewport.getChildAt(0).height > viewport.height)
                    }
                    tabToClippedCancel(scenario, sheet, window, cancel, viewport)
                    await(scenario, "Tab focused Cancel but did not reveal its whole action") {
                        sheet.hasCurrentWindowFocus && dialogDecor.findFocus() === cancel &&
                            fullyVisible(cancel) && containedInViewport(cancel, viewport)
                    }
                    read(scenario) { activity ->
                        assertSame(sheet, activity.clearCopiesSheet())
                        assertSame(cancel, dialogDecor.findFocus())
                        assertTrue(cancel.isEnabled)
                        assertFalse(state.reader.storageBusy)
                        assertTrue("Cancel must still be wholly visible immediately before Enter",
                            fullyVisible(cancel) && containedInViewport(cancel, viewport))
                        press(window, KeyEvent.KEYCODE_ENTER)
                    }
                    await(scenario, "Keyboard Cancel did not retire the dialog and return exact opener focus") { activity ->
                        activity.clearCopiesSheet() == null && !sheet.isShowing && !dialogDecor.isAttachedToWindow &&
                            activity.window.decorView.hasWindowFocus() && !opener.isInTouchMode && opener.isEnabled &&
                            clearOpener(host) === opener && activity.currentFocus === opener
                    }
                    state.stateBarrier()
                    state.await { !it.storageBusy && it.copyUsageCount == 1 }
                    val usage = state.sources.observeStatus(state.store.copySettings())
                    assertEquals("Keyboard Cancel preserves the scoped storage count", 1, usage.count)
                    assertEquals("Keyboard Cancel preserves the accounted bytes", body.toByteArray().size.toLong(), usage.bytes)
                    assertTrue("Keyboard Cancel preserves the seeded copy", copy.isFile)
                    assertArrayEquals(body.toByteArray(), copy.readBytes())
                    assertEquals(uri.toString(), state.store.get(hash)?.metadata?.importUri)
                } catch (failure: Throwable) {
                    testFailure = failure
                    throw failure
                } finally {
                    var failure = testFailure
                    try {
                        initialTouchMode?.takeIf { it.inTouchMode }?.let { restoreTouchMode(scenario, it) }
                    } catch (cleanup: Throwable) {
                        if (failure == null) failure = cleanup else if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                    try {
                        scenario.onActivity { mountedHost?.dispose() }
                    } catch (cleanup: Throwable) {
                        if (failure == null) failure = cleanup else if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                    if (testFailure == null) failure?.let { throw it }
                }
            }
        }

    private data class TouchModeSnapshot(val decor: View, val displayId: Int, val inTouchMode: Boolean)

    private fun requireSingleFixtureDisplay(activity: ReaderTestActivity, displayId: Int) {
        // This app-visible check supplements the host's complete display inventory.
        val displays = activity.getSystemService(DisplayManager::class.java).displays
        check(displays.singleOrNull()?.displayId == displayId) {
            "Clear Copies touch-mode restoration requires the fixture to be on the only visible display"
        }
    }

    private fun restoreTouchMode(scenario: ActivityScenario<ReaderTestActivity>, initial: TouchModeSnapshot) {
        var requested = false
        await(scenario, "Clear Copies could not verify touch-mode restoration in a focused fixture window") { activity ->
            val decor = activity.window.decorView
            if (decor !== initial.decor || !decor.isAttachedToWindow || decor.display?.displayId != initial.displayId) {
                return@await false
            }
            val focused = if (decor.hasWindowFocus()) decor else activity.clearCopiesSheet()?.window?.peekDecorView()
            if (focused == null || !focused.isAttachedToWindow || !focused.hasWindowFocus() ||
                focused.display?.displayId != initial.displayId) return@await false
            if (focused.isInTouchMode == initial.inTouchMode) return@await true
            if (!requested) {
                requireSingleFixtureDisplay(activity, initial.displayId)
                InstrumentationRegistry.getInstrumentation().setInTouchMode(initial.inTouchMode)
                requested = true
            }
            false
        }
    }

    private fun clearOpener(host: NativeReaderHost): NativeMaterialButtonView? =
        nativeTestViews(host).filterIsInstance<NativeMaterialButtonView>()
            .singleOrNull { it.contentDescription == "Clear copies" }

    private fun ReaderTestActivity.clearCopiesSheet(): NativeActionSheet? =
        testViewWindows(includeDialogs = true)
            .mapNotNull { it.findViewTreeOnBackPressedDispatcherOwner() as? NativeActionSheet }
            .distinct()
            .singleOrNull {
                ViewCompat.getAccessibilityPaneTitle(it.contentView)?.toString() ==
                    getString(R.string.clear_saved_copies_title)
            }

    private fun tabToClippedCancel(scenario: ActivityScenario<ReaderTestActivity>,
        sheet: NativeActionSheet, window: Window, cancel: View, viewport: View) {
        repeat(12) {
            val (previous, cancelWasClipped) = read(scenario) { activity ->
                assertSame(sheet, activity.clearCopiesSheet())
                assertTrue(cancel.isAttachedToWindow && cancel.isShown && cancel.width > 0 && cancel.height > 0)
                val focused = window.decorView.findFocus()
                val clipped = !containedInViewport(cancel, viewport)
                press(window, KeyEvent.KEYCODE_TAB)
                focused to clipped
            }
            await(scenario, "Dialog Tab did not move focus") {
                val focused = window.decorView.findFocus()
                sheet.hasCurrentWindowFocus && focused != null && focused !== previous
            }
            if (previous != null && previous !== cancel && cancelWasClipped &&
                read(scenario) { window.decorView.findFocus() === cancel }) return
        }
        fail("Normal Tab traversal never moved focus from another control to a viewport-clipped Cancel")
    }

    private fun press(window: Window, keyCode: Int, mayLeaveTouchMode: Boolean = false) {
        val decor = window.decorView
        assertTrue("Key events belong only to the focused fixture window",
            decor.isAttachedToWindow && decor.hasWindowFocus())
        assertTrue("Only the initial Tab may leave touch mode", mayLeaveTouchMode || !decor.isInTouchMode)
        val down = SystemClock.uptimeMillis()
        fun key(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action, keyCode,
            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        try { window.injectInputEvent(key(KeyEvent.ACTION_DOWN)) }
        finally { window.injectInputEvent(key(KeyEvent.ACTION_UP)) }
    }

    private fun containedInViewport(action: View, viewport: View): Boolean {
        val childOrigin = IntArray(2).also(action::getLocationInWindow)
        val viewportOrigin = IntArray(2).also(viewport::getLocationInWindow)
        val top = childOrigin[1] - viewportOrigin[1]
        return top >= 0 && top + action.height <= viewport.height
    }

    private fun fullyVisible(view: View): Boolean {
        val visible = Rect()
        return view.isShown && view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(visible) &&
            visible.width() >= view.width - 1 && visible.height() >= view.height - 1
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, message: String,
        ready: (ReaderTestActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (read(scenario, ready)) return
            SystemClock.sleep(20)
        }
        fail(message)
    }

    private fun <T> read(scenario: ActivityScenario<ReaderTestActivity>, block: (ReaderTestActivity) -> T): T {
        var result: Result<T>? = null
        scenario.onActivity { activity ->
            result = runCatching {
                activity.verifyTestDisplay()
                block(activity)
            }
        }
        return requireNotNull(result).getOrThrow()
    }
}
