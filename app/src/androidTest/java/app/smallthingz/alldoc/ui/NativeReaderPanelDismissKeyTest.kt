package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class NativeReaderPanelDismissKeyTest {
    @Test fun cancelledBackAndEscapeKeepLargeTextAppearanceUntilFreshDismissal() =
        checkDismissKeys("appearance", 2f)

    @Test fun cancelledBackAndEscapeKeepFloatingAboutUntilFreshDismissal() =
        checkDismissKeys("about", 1f)

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun checkDismissKeys(name: String, requestedFontScale: Float): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            var dismissals = 0
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    this.fontScale = requestedFontScale
                })
                val context = object : ContextWrapper(activity) {
                    override fun getResources(): Resources = scaled.resources
                }
                panels = NativeReaderPanels(context, fixture.reader, fixture.reader.documentId,
                    { closed -> assertEquals(name, closed); dismissals++ }, {}, {}, {})
            }
            fun await(message: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 5_000
                var accepted = false
                while (!accepted && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { accepted = predicate() }
                    if (!accepted) SystemClock.sleep(20)
                }
                assertTrue(message, accepted)
            }
            fun key(down: Long, code: Int, action: Int, repeat: Int = 0, flags: Int = 0) =
                KeyEvent(down, SystemClock.uptimeMillis(), action, code, repeat, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
            try {
                for (code in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)) {
                    lateinit var opened: NativeReaderPanels.ReaderPanelDialog
                    val beforeDismissals = dismissals
                    scenario.onActivity {
                        panels.show(name)
                        opened = requireNotNull(panels.currentDialog)
                    }
                    await("Owned panel reaches a focused painted state") {
                        opened.isShowing && opened.window?.decorView?.hasWindowFocus() == true &&
                            opened.contentRoot.isAttachedToWindow && !opened.contentRoot.isLayoutRequested &&
                            opened.contentRoot.width > 0 && opened.contentRoot.height > 0 &&
                            opened.contentRoot.drawingTime > 0 && opened.contentRoot.clipBounds == null &&
                            opened.contentRoot.alpha == 1f && opened.contentRoot.translationY == 0f &&
                            requireNotNull(opened.window).attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
                    }
                    scenario.onActivity {
                        val window = requireNotNull(opened.window)
                        val opener = descendants(window.decorView).single {
                            it.contentDescription == if (name == "about") "Close About" else "Sheet controls"
                        }
                        assertTrue(nativeTestRequestFocus(opener))
                        val focus = window.decorView.findFocus()
                        assertSame(opener, focus)
                        val scroll = opened.bodyScrollView
                        val scrollY = scroll.scrollY
                        val owner = fixture.reader.documentId
                        val appearance = fixture.reader.appearanceForControls
                        assertEquals(requestedFontScale, opened.contentRoot.resources.configuration.fontScale, 0f)
                        val down = SystemClock.uptimeMillis()
                        assertTrue(opened.dispatchKeyEvent(key(down, code, KeyEvent.ACTION_DOWN)))
                        assertTrue(opened.dispatchKeyEvent(key(down, code, KeyEvent.ACTION_DOWN, repeat = 1)))
                        assertTrue(opened.dispatchKeyEvent(key(down, code, KeyEvent.ACTION_UP, flags = KeyEvent.FLAG_CANCELED)))
                        assertSame("Cancelled key-up retains the same owned dialog", opened, panels.currentDialog)
                        assertTrue(opened.isShowing)
                        assertEquals("Cancelled key must not retire the panel's input", 0,
                            window.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                        assertSame("Cancelled key retains focused control", focus, window.decorView.findFocus())
                        assertSame(scroll, opened.bodyScrollView)
                        assertEquals(scrollY, scroll.scrollY)
                        assertEquals(owner, fixture.reader.documentId)
                        assertEquals(appearance, fixture.reader.appearanceForControls)
                        assertEquals(beforeDismissals, dismissals)
                        val fresh = SystemClock.uptimeMillis()
                        assertTrue(opened.dispatchKeyEvent(key(fresh, code, KeyEvent.ACTION_DOWN)))
                        assertTrue(opened.dispatchKeyEvent(key(fresh, code, KeyEvent.ACTION_UP)))
                    }
                    await("A fresh uncancelled sequence completes exactly one dismissal") {
                        panels.currentDialog == null && dismissals == beforeDismissals + 1 && !opened.isShowing
                    }
                    scenario.onActivity {
                        opened.dispatchKeyEvent(key(SystemClock.uptimeMillis(), code, KeyEvent.ACTION_UP))
                        assertNull(panels.currentDialog)
                        assertEquals("Retired listener cannot dismiss twice", beforeDismissals + 1, dismissals)
                    }
                }
            } finally {
                scenario.onActivity { panels.dispose() }
            }
        }
        Unit
    }
}
