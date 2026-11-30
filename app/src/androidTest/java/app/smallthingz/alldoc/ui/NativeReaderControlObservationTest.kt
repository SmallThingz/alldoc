package app.smallthingz.alldoc.ui

import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderControlObservationTest {
    @Test fun visibilityUpdatesChromeWithoutReplacingDocument() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeFalse((context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).isTouchExplorationEnabled)
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val parent = FrameLayout(activity)
                val document = View(activity)
                val chrome = TextView(activity)
                parent.addView(document)
                parent.addView(chrome)
                activity.setContentView(parent)
                var updates = 0
                val controls = NativeReaderControls(document, initialVisible = true) {
                    updates++
                    chrome.text = if (it) "Controls shown" else "Controls hidden"
                }
                controls.hide()
                assertEquals("Controls hidden", chrome.text.toString())
                assertEquals(1, updates)
                assertSame(document, parent.getChildAt(0))
                controls.reveal()
                assertEquals("Controls shown", chrome.text.toString())
                assertEquals(2, updates)
                assertSame(document, parent.getChildAt(0))
                controls.dispose()
            }
        }
    }
}
