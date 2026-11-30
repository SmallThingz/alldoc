package app.smallthingz.alldoc.ui

import android.app.Application
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.components.NativeMaterialButtonView
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderAccessRouteTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun accessRequestRequiresReadyPermissionAndSkipRemainsAvailable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val preferences = "native-access-test-${UUID.randomUUID()}"
        val granted = AtomicBoolean(false)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var access: ReaderAccessModel
        val store = ViewModelStore()
        instrumentation.runOnMainSync {
            access = ReaderAccessModel(app, granted::get, preferences)
            store.put("access", access)
        }
        try {
            val deadline = SystemClock.uptimeMillis() + 5000
            while (!access.state.value.ready && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10)
            assertTrue(access.state.value.ready)
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    var requests = 0
                    var skips = 0
                    val route = NativeReaderAccessRoute(activity, access, { requests++ }, { skips++ })
                    activity.setContentView(route.view)
                    route.bind(true)
                    val buttons = descendants(route.view).filterIsInstance<NativeMaterialButtonView>().toList()
                    val allow = buttons.first { it.label.getText() == "Allow device access" }
                    val skip = buttons.first { it.label.getText() == "Not now" }
                    assertTrue(allow.performClick())
                    assertTrue(skip.performClick())
                    assertEquals(1, requests)
                    assertEquals(1, skips)
                    assertTrue(access.beginRequest(false))
                    route.bind(true)
                    assertFalse("A request already in progress cannot launch again", allow.isEnabled)
                    assertTrue("Skipping remains available during the request", skip.isEnabled)
                    assertFalse(access.returned())
                    route.bind(true)
                    assertTrue(allow.isEnabled)
                    assertTrue(descendants(route.view).filterIsInstance<android.widget.TextView>()
                        .any { it.text.contains("Access not granted") })
                    granted.set(true)
                    assertTrue(access.refresh())
                    route.bind(true)
                    assertFalse("Granted access cannot be requested again", allow.isEnabled)
                    route.bind(false)
                    allow.performClick()
                    skip.performClick()
                    assertEquals(1, requests)
                    assertEquals(1, skips)
                    route.dispose()
                }
            }
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            runBlocking { ReaderModel.orderedStateRead { app.deleteSharedPreferences(preferences) } }
        }
    }
}
