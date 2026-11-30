package app.smallthingz.alldoc.ui

import android.os.Build
import android.os.SystemClock
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ReaderModalWindowTest {
    @Test fun panelsPreserveFullscreenAcrossFocusAndModeChanges() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        for (name in listOf("about", "appearance")) {
            launchReaderTestActivity().use { scenario ->
                lateinit var panel: NativeReaderPanels
                var closed = false
                scenario.onActivity { activity ->
                    WindowCompat.setDecorFitsSystemWindows(activity.window, false)
                    configureHost(activity.window, true)
                    panel = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId,
                        { closed = true }, {}, {}, {})
                    panel.syncWindow(true)
                    panel.show(name)
                }
                fun assertMode(immersive: Boolean) {
                    await("Focused dialog preserves immersive=$immersive") {
                        var ready = false
                        scenario.onActivity { activity ->
                            val window = panel.currentDialog?.window
                            val insets = window?.decorView?.let(ViewCompat::getRootWindowInsets)
                            if (window != null && insets != null && window.decorView.hasWindowFocus()) {
                                ready = if (immersive) barsHidden(window) else insets.isVisible(WindowInsetsCompat.Type.statusBars())
                                if (ready) assertEquals(activity.window.attributes.layoutInDisplayCutoutMode, window.attributes.layoutInDisplayCutoutMode)
                            }
                        }
                        ready
                    }
                }
                assertMode(true)
                scenario.onActivity { configureHost(it.window, false); panel.syncWindow(false) }
                assertMode(false)
                scenario.onActivity { configureHost(it.window, true); panel.syncWindow(true) }
                assertMode(true)
                scenario.onActivity { requireNotNull(panel.currentDialog).cancel() }
                await("Closing dialog restores immersive reader") {
                    var ready = false
                    scenario.onActivity { ready = closed && it.window.decorView.hasWindowFocus() && barsHidden(it.window) }
                    ready
                }
                scenario.onActivity { panel.dispose() }
            }
        }
    }

    private fun barsHidden(window: Window): Boolean {
        val insets = ViewCompat.getRootWindowInsets(window.decorView) ?: return false
        return !insets.isVisible(WindowInsetsCompat.Type.statusBars()) && !insets.isVisible(WindowInsetsCompat.Type.navigationBars())
    }

    private fun configureHost(window: Window, immersive: Boolean) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = when {
                !immersive -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun await(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(40)
        }
        fail(message)
    }
}
