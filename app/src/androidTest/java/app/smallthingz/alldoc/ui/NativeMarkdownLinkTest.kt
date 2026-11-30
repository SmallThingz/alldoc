package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NativeMarkdownLinkTest {
    @Test fun linkConsumesTapWhileBlankAreaTogglesReaderControls() {
        val document = MarkdownDocument.parse("[Read more](https://example.invalid/reader)")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val opened = AtomicReference<String>()
        val taps = AtomicInteger()
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, target -> opened.set(target) },
                        onSearchResult = { _, _, _ -> }, onTap = { taps.incrementAndGet() },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (view.findViewHolderForAdapterPosition(0)?.itemView as? TextView)?.layout != null }
                scenario.onActivity {
                    val row = view.findViewHolderForAdapterPosition(0)!!.itemView as TextView
                    val location = IntArray(2); val root = IntArray(2)
                    row.getLocationOnScreen(location); view.getLocationOnScreen(root)
                    val layout = row.layout
                    val x = location[0] - root[0] + row.paddingLeft + layout.getPrimaryHorizontal(1)
                    val y = location[1] - root[1] + row.paddingTop + (layout.getLineTop(0) + layout.getLineBottom(0)) / 2f
                    tap(view, x, y)
                }
                await(scenario) { opened.get() != null }
                assertEquals("https://example.invalid/reader", opened.get())
                assertEquals("A link must not toggle controls", 0, taps.get())
                scenario.onActivity { tap(view, view.width * .8f, view.height * .8f) }
                await(scenario) { taps.get() == 1 }
                assertEquals("https://example.invalid/reader", opened.get())
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun tap(view: NativeReaderTextView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for Markdown reader", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
