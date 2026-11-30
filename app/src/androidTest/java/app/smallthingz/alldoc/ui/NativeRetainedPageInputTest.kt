package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.ViewportState
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeRetainedPageInputTest {
    @Test fun presentStepSettlesWhileCoveredAndDoesNotAdvanceOnReturn() {
        assumeTrue("Reduced motion has no in-flight scroll to interrupt", ValueAnimator.areAnimatorsEnabled())
        val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888)
        try {
            for (initial in listOf(0, 2)) launchReaderTestActivity().use { scenario ->
                val anchor = AtomicReference(initial to 0f)
                val failure = AtomicReference<Throwable>()
                lateinit var pages: NativeReaderPages
                var ownedPages: NativeReaderPages? = null
                lateinit var state: NativeReaderPagesState
                val listener = AtomicReference<ViewTreeObserver.OnPreDrawListener>()
                val covered = AtomicBoolean(false)
                var movingX = 0
                var startX = 0
                var movingOffset = 0
                val direction = if (initial == 0) 1 else -1
                val deadline = SystemClock.uptimeMillis() + 10_000
                fun await(message: String, ready: () -> Boolean) {
                    while (!ready()) {
                        assertTrue(message, SystemClock.uptimeMillis() < deadline)
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        SystemClock.sleep(16)
                    }
                }
                AutoCloseable {
                    scenario.onActivity {
                        ownedPages?.let { owned ->
                            AutoCloseable { (owned.parent as? ViewGroup)?.removeView(owned) }.use {
                                AutoCloseable { owned.dispose() }.use {
                                    if (owned.viewTreeObserver.isAlive) {
                                        listener.get()?.let(owned.viewTreeObserver::removeOnPreDrawListener)
                                    }
                                }
                            }
                        }
                    }
                }.use {
                    scenario.onActivity { activity ->
                        val callbacks = NativeReaderPagesCallbacks(
                            allowed = { !covered.get() }, visiblePages = { _, _ -> },
                            position = { _, page, fraction -> anchor.set(page to fraction) },
                            viewport = { _, _ -> }, gestureEnd = {}, zoomAnimation = { _, _ -> },
                            currentPage = { _, _ -> }, navigationSettled = {}, scrollDirection = { _, _ -> },
                            tap = {}, revealControls = { false }, retryPage = { _, _ -> }, readText = null,
                            requestPageText = { _, _ -> }, selectPageText = null, visibleRegions = { _, _ -> })
                        pages = NativeReaderPages(activity, callbacks).also { ownedPages = it }
                        state = NativeReaderPagesState(identity = 7001L, count = 3, page = initial, fraction = 0f,
                            viewport = ViewportState(), positionRevision = 0L,
                            images = (0..2).associateWith { ReaderPageImage(bitmap) },
                            aspects = (0..2).associateWith { 1.5f }, details = emptyMap(), text = emptyMap(),
                            failedPages = emptySet(), searchHighlight = null, horizontal = true, active = true,
                            accessiblePageText = false, retainInactiveRegions = false, paper = Color.WHITE,
                            leadingInset = 0, trailingInset = 0, selectionInsets = ReaderSelectionToolbarInsets())
                        pages.bind(state)
                        val density = activity.resources.displayMetrics.density
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(pages, FrameLayout.LayoutParams((240 * density + .5f).toInt(), (320 * density + .5f).toInt()))
                        })
                    }
                    await("Initial page was not placed") {
                        var ready = false
                        scenario.onActivity {
                            val manager = pages.layoutManager as LinearLayoutManager
                            ready = manager.findViewByPosition(initial)?.width?.let { it > 0 } == true && !pages.isLayoutRequested
                        }
                        ready
                    }
                    scenario.onActivity {
                        val manager = pages.layoutManager as LinearLayoutManager
                        val original = requireNotNull(manager.findViewByPosition(initial))
                        startX = original.left
                        assertEquals("Initial page must be aligned", 0, startX)
                        assertEquals("Initial page must fill the slot", pages.width, original.width)
                        val observer = ViewTreeObserver.OnPreDrawListener {
                            try {
                                val pixels = (startX - original.left) * direction
                                if (pixels > 0) {
                                    movingX = original.left
                                    movingOffset = pages.computeHorizontalScrollOffset()
                                    assertTrue("The modal must interrupt a visible partial step", pixels < pages.width && original.right > 0 && original.left < pages.width)
                                    pages.viewTreeObserver.removeOnPreDrawListener(listener.get())
                                    covered.set(true)
                                    pages.bind(state.copy(active = false))
                                }
                            } catch (error: Throwable) {
                                failure.set(error)
                                pages.viewTreeObserver.removeOnPreDrawListener(listener.get())
                            }
                            true
                        }
                        listener.set(observer)
                        pages.viewTreeObserver.addOnPreDrawListener(observer)
                        val action = if (direction > 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        assertTrue("The page surface must accept the accessibility step", pages.performAccessibilityAction(action, null))
                    }
                    await("No placed partial step was available to interrupt") { covered.get() || failure.get() != null }
                    failure.get()?.let { throw it }
                    assertTrue((startX - movingX) * direction in 1 until pages.width)
                    await("Present did not settle while covered") {
                        var aligned = false
                        scenario.onActivity {
                            val manager = pages.layoutManager as LinearLayoutManager
                            val target = manager.findViewByPosition(1)
                            aligned = pages.scrollState == RecyclerView.SCROLL_STATE_IDLE && target != null && target.left == 0 && target.width == pages.width
                        }
                        aligned && anchor.get().first == 1 && kotlin.math.abs(anchor.get().second) < .00001f
                    }
                    var held = 0
                    scenario.onActivity {
                        held = pages.computeHorizontalScrollOffset()
                        assertNotEquals("The fixture must interrupt before the aligned destination", movingOffset, held)
                    }
                    SystemClock.sleep(400)
                    scenario.onActivity {
                        assertEquals("Covered viewport kept moving", held, pages.computeHorizontalScrollOffset())
                        covered.set(false)
                        pages.bind(state.copy(active = true))
                    }
                    SystemClock.sleep(300)
                    scenario.onActivity {
                        val destination = requireNotNull((pages.layoutManager as LinearLayoutManager).findViewByPosition(1))
                        assertEquals("Closing a modal advanced the page", 1, anchor.get().first)
                        assertEquals("Closing a modal replayed the interrupted step", held, pages.computeHorizontalScrollOffset())
                        assertEquals("Returned destination must be aligned", 0, destination.left)
                        assertEquals("Returned destination must fill the slot", pages.width, destination.width)
                    }
                }
            }
        } finally { bitmap.recycle() }
    }
}
