package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeViewportProbeTest {
    private class Fixture(context: Context, image: Bitmap) {
        val current = AtomicInteger(-1)
        val finishes = AtomicInteger()
        val directions = AtomicInteger()
        val anchor = AtomicReference(0 to 0f)
        val pose = AtomicReference(ViewportState())
        var state = NativeReaderPagesState(
            identity = 110L, count = 6, page = 0, fraction = 0f, viewport = ViewportState(), positionRevision = 0L,
            images = (0..5).associateWith { ReaderPageImage(image) }, aspects = (0..5).associateWith { .5f },
            details = emptyMap(), text = emptyMap(), failedPages = emptySet(), searchHighlight = null,
            horizontal = false, active = true, accessiblePageText = false, retainInactiveRegions = false,
            paper = Color.WHITE, leadingInset = (16 * context.resources.displayMetrics.density).toInt(),
            trailingInset = (16 * context.resources.displayMetrics.density).toInt(),
            selectionInsets = ReaderSelectionToolbarInsets())
        val pages = NativeReaderPages(context, NativeReaderPagesCallbacks(
            allowed = { true }, visiblePages = { _, _ -> },
            position = { _, page, fraction -> anchor.set(page to fraction); state = state.copy(page = page, fraction = fraction) },
            viewport = { _, viewport -> pose.set(viewport); state = state.copy(viewport = viewport) },
            gestureEnd = { finishes.incrementAndGet() }, zoomAnimation = { _, _ -> },
            currentPage = { _, page -> current.set(page) }, navigationSettled = {},
            scrollDirection = { _, _ -> directions.incrementAndGet() }, tap = {}, revealControls = { false },
            retryPage = { _, _ -> }, readText = null, requestPageText = { _, _ -> }, selectPageText = null,
            visibleRegions = { _, _ -> }))
        fun bind(horizontal: Boolean = state.horizontal) {
            state = state.copy(horizontal = horizontal)
            pages.bind(state)
        }
        fun page(index: Int): View? = (pages.layoutManager as LinearLayoutManager).findViewByPosition(index)
        fun bounds(view: View): RectF {
            val point = IntArray(2)
            view.getLocationInWindow(point)
            return RectF(point[0].toFloat(), point[1].toFloat(), (point[0] + view.width).toFloat(), (point[1] + view.height).toFloat())
        }
    }

    private fun await(test: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5000
        while (!test()) {
            check(SystemClock.uptimeMillis() < end) { "Native viewport did not settle" }
            SystemClock.sleep(16)
        }
    }

    private fun mount(activity: ReaderTestActivity, image: Bitmap, width: Int, height: Int, context: Context = activity): Fixture {
        val fixture = Fixture(context, image)
        fixture.bind()
        activity.setContentView(FrameLayout(activity).apply {
            addView(fixture.pages, FrameLayout.LayoutParams(width, height))
        })
        return fixture
    }

    @Test fun readingProbeTracksTheNotesSizedViewportWhileAnchorsAndEndPaddingStayIndependent() {
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                var density = 1f
                scenario.onActivity { activity ->
                    density = activity.resources.displayMetrics.density
                    fixture = mount(activity, bitmap, (240 * density).toInt(), (600 * density).toInt())
                }
                try {
                    await { fixture.current.get() == 1 }
                    assertEquals("The probe must not replace the first-visible anchor", 0 to 0f, fixture.anchor.get())
                    scenario.onActivity {
                        val area = fixture.bounds(fixture.pages)
                        val first = fixture.bounds(requireNotNull(fixture.page(0)))
                        assertEquals(16f * density, first.top - area.top, 1f)
                    }
                    var before = fixture.finishes.get()
                    scenario.onActivity { fixture.bind(true) }
                    await { fixture.current.get() == 1 && fixture.anchor.get().first == 1 && fixture.finishes.get() > before }
                    before = fixture.finishes.get()
                    scenario.onActivity { fixture.bind(false) }
                    await { fixture.current.get() == 1 && fixture.anchor.get().first == 0 && fixture.finishes.get() > before }
                    val restored = fixture.anchor.get()
                    scenario.onActivity { fixture.pages.layoutParams = fixture.pages.layoutParams.apply { height = (300 * density).toInt() } }
                    await { fixture.current.get() == 0 }
                    assertEquals(restored, fixture.anchor.get())
                    assertEquals("Resizing/restoring cannot masquerade as user scrolling", 0, fixture.directions.get())
                    var scrolled = false
                    for (attempt in 0 until 16) {
                        var atEnd = false
                        scenario.onActivity {
                            if (!fixture.pages.canScrollVertically(1)) atEnd = true
                            else scrolled = fixture.pages.performAccessibilityAction(
                                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) || scrolled
                        }
                        if (atEnd) break
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        SystemClock.sleep(100)
                    }
                    assertTrue("Accessibility scrolling must be accepted", scrolled)
                    await {
                        var atEnd = false
                        scenario.onActivity {
                            val last = fixture.page(5)
                            if (last != null) {
                                val area = fixture.bounds(fixture.pages)
                                atEnd = kotlin.math.abs(area.bottom - fixture.bounds(last).bottom - 16f * density) < 1f
                            }
                        }
                        atEnd
                    }
                    assertTrue(fixture.anchor.get().first > 0)
                } finally { scenario.onActivity { fixture.pages.dispose() } }
            }
        } finally { bitmap.recycle() }
    }

    @Test fun switchingModesAtAnExactGapMidpointKeepsTheDisplayedPage() {
        val image = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                scenario.onActivity { activity ->
                    val configuration = Configuration(activity.resources.configuration).apply { densityDpi = 160 }
                    fixture = mount(activity, image, 240, 404, activity.createConfigurationContext(configuration))
                }
                try {
                    await { fixture.current.get() == 0 }
                    scenario.onActivity {
                        val area = fixture.bounds(fixture.pages)
                        val first = fixture.bounds(requireNotNull(fixture.page(0)))
                        val second = fixture.bounds(requireNotNull(fixture.page(1)))
                        assertEquals(240f, area.width(), 0f)
                        assertEquals(404f, area.height(), 0f)
                        val probe = area.top + 16f + (area.height() - 32f) / 3f
                        assertEquals(140f, probe - area.top, 0f)
                        assertEquals(4f, probe - first.bottom, 0f)
                        assertEquals(4f, second.top - probe, 0f)
                    }
                    for (horizontal in listOf(true, false)) {
                        val before = fixture.finishes.get()
                        scenario.onActivity { fixture.bind(horizontal) }
                        await { fixture.finishes.get() > before && fixture.current.get() == 0 }
                        assertEquals("Mode changes must retain the page shown by the counter", 0, fixture.anchor.get().first)
                        assertEquals(0f, fixture.anchor.get().second, .001f)
                    }
                } finally { scenario.onActivity { fixture.pages.dispose() } }
            }
        } finally { image.recycle() }
    }

    @Test fun zoomingInALaterPageGapUsesItsAdjacentEdge() {
        val image = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var fixture: Fixture
                scenario.onActivity { activity ->
                    val density = activity.resources.displayMetrics.density
                    fixture = mount(activity, image, (240 * density).toInt(), (540 * density).toInt())
                }
                try {
                    await { fixture.current.get() == 1 }
                    var edge = 0f
                    var focus = 0f
                    val before = fixture.finishes.get()
                    scenario.onActivity {
                        val area = fixture.bounds(fixture.pages)
                        val previous = fixture.bounds(requireNotNull(fixture.page(1)))
                        edge = fixture.bounds(requireNotNull(fixture.page(2))).top
                        focus = area.centerY()
                        assertTrue("The zoom center must be in the gap after two visible pages", focus > previous.bottom && focus < edge)
                        assertTrue("The following page is the closer edge", edge - focus < focus - previous.bottom)
                        assertTrue(requireNotNull(nativeTestAction(fixture.pages, "Zoom in"))())
                    }
                    await { fixture.pose.get().zoom == 1.5f && fixture.finishes.get() > before }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity {
                        val after = fixture.bounds(requireNotNull(fixture.page(2))).top
                        val expected = focus + (edge - focus) * fixture.pose.get().zoom
                        assertEquals("Zoom must stay local to the touched gap", expected, after, 2f)
                    }
                } finally { scenario.onActivity { fixture.pages.dispose() } }
            }
        } finally { image.recycle() }
    }
}
