package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import org.junit.Assert.*
import org.junit.Test

class NativeTableScrollGroupTest {
    @Test fun fragmentsSharePanAndShortFragmentDoesNotOverwriteGroupPosition() {
        lateinit var first: HorizontalScrollView
        lateinit var second: HorizontalScrollView
        lateinit var short: HorizontalScrollView
        lateinit var group: NativeTableScrollGroup
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                fun fragment(width: Int): HorizontalScrollView = HorizontalScrollView(activity).apply {
                    addView(TextView(activity).apply { text = "Table fragment" }, ViewGroup.LayoutParams(width, 100))
                    root.addView(this, LinearLayout.LayoutParams(300, 100))
                }
                first = fragment(2000); second = fragment(2000); short = fragment(350)
                group = NativeTableScrollGroup { _, _ -> }
                group.attach(first); group.attach(second); group.attach(short)
                activity.setContentView(root)
            }
            await(scenario) { first.width == 300 && first.getChildAt(0).width == 2000 }
            scenario.onActivity {
                first.scrollTo(500, 0)
                assertEquals(500, first.scrollX)
                assertEquals(500, second.scrollX)
                assertEquals(50, short.scrollX)
                assertEquals("Clamping a short fragment must not change the shared column", 500, group.currentOffset())
                group.detach(second)
                first.scrollTo(700, 0)
                assertEquals(500, second.scrollX)
                group.attach(second)
            }
            await(scenario) { second.scrollX == 700 }
            scenario.onActivity {
                assertEquals(700, group.currentOffset())
                group.clear()
                assertFalse(group.isMounted())
            }
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for table fragment", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
