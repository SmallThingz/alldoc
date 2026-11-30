package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ReaderTextRestorationTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()
    // NativeReaderTextRestorationTest.accessibleZoomRetainsAnchorAndInactiveReaderRejectsResetKey
    // retains the former nativeTextZoomKeepsTheCharacterAnchorAndKeyboardStopsWhenInactive case.

    @Test fun nearEndAnchorRemainsVisibleAcrossReflowAndFreshCompositionWithoutSavingClamps() {
        val marker = "TARGET final line."
        val source = (0 until 599).joinToString("\n", postfix = "\n$marker") { "Line $it has enough text to wrap differently when the viewport changes." }
        val saved = TextPosition(source.indexOf(marker), .35f)
        val writes = AtomicInteger()
        val flushes = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var root: FrameLayout
        lateinit var view: NativeReaderTextView
        var zoom = 1f
        launchReaderTestActivity().use { scenario ->
            fun state() = NativeReaderTextState(1, source, null, false, saved.copy(zoom = zoom), Color.BLACK, Color.WHITE, "", true)
            fun attach(activity: ReaderTestActivity) {
                view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                    onPosition = { _, _ -> writes.incrementAndGet() }, onScrollEnd = { flushes.incrementAndGet() },
                    onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                ))
                root.addView(view, FrameLayout.LayoutParams(if (zoom == 1f) 420 else 640, 540))
                view.bind(state())
            }
            try {
                scenario.onActivity { activity -> root = FrameLayout(activity); activity.setContentView(root); attach(activity) }
                await(scenario) { markerVisible(view, marker) }
                var original = Rect()
                scenario.onActivity { original = requireNotNull(markerBounds(view, marker)); view.layoutParams = FrameLayout.LayoutParams(420, 0) }
                await(scenario) { view.height == 0 }
                scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(420, 540) }
                await(scenario) { markerVisible(view, marker) }
                scenario.onActivity {
                    zoom = 1.8f
                    view.layoutParams = FrameLayout.LayoutParams(640, 540)
                    view.bind(state())
                }
                await(scenario) { markerBounds(view, marker)?.let { it.height() > original.height() * 1.2f && markerVisible(view, marker) } == true }
                var enlarged = Rect()
                scenario.onActivity { activity ->
                    enlarged = requireNotNull(markerBounds(view, marker))
                    root.removeView(view); view.dispose(); attach(activity)
                }
                await(scenario) { markerBounds(view, marker)?.let { it.height() == enlarged.height() && markerVisible(view, marker) } == true }
                scenario.onActivity {
                    assertEquals("A fresh native view retains the requested source glyph", enlarged.top.toDouble(), requireNotNull(markerBounds(view, marker)).top.toDouble(), 1.0)
                    assertEquals("Layout clamps must not overwrite the saved character", 0, writes.get())
                    assertEquals("Restoration is not a user scroll", 0, flushes.get())
                }
            } finally { scenario.onActivity { view.dispose() }; scope.cancel() }
        }
    }

    @Test fun positiveHeightRoundTripRestoresPlainAndMarkdownAnchorsWithoutSavingClamps() {
        for (rich in listOf(false, true)) ReaderPersistenceTest().Fixture().use { fixture ->
            deadline.check()
            val marker = "TARGET final line."
            val source = File(fixture.context.root, if (rich) "restoration.md" else "restoration.txt").apply {
                writeText((0 until 160).joinToString("\n\n", postfix = "\n\n$marker") { "Paragraph $it has enough native text for several wrapped lines." })
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            deadline.awaitModel(fixture) { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            deadline.awaitModel(fixture) { it.textMode && !it.textLoading && (it.text != null || it.markdown != null) }
            val canonical = fixture.reader.markdown?.plainText ?: requireNotNull(fixture.reader.text)
            val requested = TextPosition(canonical.indexOf(marker), .35f)
            assertTrue(requested.offset >= 0)
            fixture.act { it.updateTextPosition(requested) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var root: FrameLayout
                var collector: Job? = null
                var active = true
                try {
                    scenario.onActivity { activity ->
                        root = FrameLayout(activity)
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        root.addView(route.view, FrameLayout.LayoutParams(520, 500))
                        activity.setContentView(root)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }
                        route.bind(true)
                    }
                    await(scenario) { markerVisible(route.view, marker) }
                    var initial = Rect()
                    scenario.onActivity {
                        initial = requireNotNull(markerBounds(route.view, marker))
                        route.view.layoutParams = FrameLayout.LayoutParams(520, 760)
                    }
                    await(scenario) { route.view.height == 760 && markerVisible(route.view, marker) }
                    scenario.onActivity {
                        assertTrue("The larger viewport must exercise a real end clamp", requireNotNull(markerBounds(route.view, marker)).top > initial.top + 100)
                        assertEquals("A layout clamp must not replace the requested anchor", requested, fixture.reader.textPosition)
                        active = false
                        route.bind(false)
                        assertEquals("An idle cover must preserve the requested source anchor despite the temporary clamp", requested, fixture.reader.textPosition)
                        route.view.layoutParams = FrameLayout.LayoutParams(520, 500)
                        active = true
                        route.bind(true)
                    }
                    await(scenario) { markerBounds(route.view, marker)?.let { kotlin.math.abs(it.top - initial.top) <= 1 } == true }
                    scenario.onActivity { activity ->
                        collector?.cancel(); route.dispose(); root.removeAllViews()
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        root.addView(route.view, FrameLayout.LayoutParams(520, 500))
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(active) } }
                        route.bind(true)
                    }
                    await(scenario) { markerBounds(route.view, marker)?.let { kotlin.math.abs(it.top - initial.top) <= 1 } == true }
                    lateinit var text: NativeReaderTextView
                    scenario.onActivity { text = requireNotNull(findText(route.view)) }
                    val down = SystemClock.uptimeMillis()
                    fun touch(action: Int, y: Float) = scenario.onActivity {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, text.width * .5f, y, 0)
                        try { assertTrue(text.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    touch(MotionEvent.ACTION_DOWN, 80f)
                    try {
                        repeat(8) { index -> deadline.check(); SystemClock.sleep(20); touch(MotionEvent.ACTION_MOVE, 80f + (index + 1) * 35f) }
                        scenario.onActivity {
                            val visible = text.captureViewport()
                            assertNotEquals("The held drag must move to another source anchor", requested, visible)
                            // Exercise the finalizer with the pointer still held and a stale model value.
                            fixture.reader.updateTextPosition(requested)
                            active = false
                            route.bind(false)
                            assertEquals("Cover must publish the final measured drag position", visible, fixture.reader.textPosition)
                        }
                    } finally {
                        scenario.onActivity {
                            val cancel = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, text.width * .5f, 360f, 0)
                            try { text.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                        }
                    }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
        }
    }

    private fun all(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(all(view.getChildAt(index)))
    }
    private fun findText(view: View): NativeReaderTextView? = all(view).filterIsInstance<NativeReaderTextView>().firstOrNull()
    private fun markerBounds(view: View, marker: String): Rect? {
        for (row in all(view).filterIsInstance<TextView>()) {
            val offset = row.text.indexOf(marker)
            if (offset < 0 || !row.isShown) continue
            val layout = row.layout ?: continue
            val line = layout.getLineForOffset(offset)
            val location = IntArray(2).also(row::getLocationOnScreen)
            return Rect(location[0] + row.paddingLeft, location[1] + row.paddingTop + layout.getLineTop(line),
                location[0] + row.width - row.paddingRight, location[1] + row.paddingTop + layout.getLineBottom(line))
        }
        return null
    }
    private fun markerVisible(view: View, marker: String): Boolean {
        val bounds = markerBounds(view, marker) ?: return false
        val clip = Rect()
        return view.getGlobalVisibleRect(clip) && Rect.intersects(bounds, clip)
    }
    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val conditionEnd = deadline.conditionDeadline()
        while (true) {
            deadline.check(conditionEnd)
            var ready = false
            scenario.onActivity { ready = condition() }
            deadline.check(conditionEnd)
            if (ready) return
            SystemClock.sleep(20)
        }
    }
}
