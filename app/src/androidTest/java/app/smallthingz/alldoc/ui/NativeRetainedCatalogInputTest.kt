package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.EditText
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeRetainedCatalogInputTest {
    private fun requireMotion() = assumeTrue("Reduced motion has no in-flight scroll to interrupt", ValueAnimator.areAnimatorsEnabled())

    @Test fun licensesListAndDetailsStopWhenCoveredWithoutResettingTheirOffsets() {
        requireMotion()
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeLicensesRoute
            scenario.onActivity { activity ->
                route = NativeLicensesRoute(activity, activity, onBack = {})
                mount(activity, route.view)
                route.bind(true)
            }
            val list = awaitList(scenario)
            val listTarget = list.height / 2
            val listMoving = interrupt(scenario, list, listTarget) {
                val row = visibleAction(list)
                assertTrue("A visible license row must open details", row.performClick())
            }
            assertTrue("License list must be interrupted before its target", listMoving in 1 until listTarget)
            await("License details must be populated") {
                var ready = false
                scenario.onActivity { activity -> ready = list.isShown && findInput(activity.window.decorView)?.isShown == false &&
                    list.adapter?.itemCount?.let { it > 1 } == true && list.canScrollVertically(1) }
                ready
            }
            val detailTarget = list.height / 2
            val detailMoving = interrupt(scenario, list, detailTarget) { route.bind(false) }
            assertTrue("License detail must be interrupted before its target", detailMoving in 1 until detailTarget)
            val detailHeld = stopped(scenario, list)
            scenario.onActivity { route.bind(true) }
            SystemClock.sleep(150)
            assertEquals("Returning reset or replayed license detail scrolling", detailHeld, offset(scenario, list))
            scenario.onActivity { assertTrue(route.handleBack()) }
            await("License catalog must return") {
                var ready = false
                scenario.onActivity { activity -> ready = list.isShown && findInput(activity.window.decorView)?.isShown == true &&
                    list.adapter?.itemCount?.let { it > 1 } == true && list.canScrollVertically(1) }
                ready
            }
            assertEquals("Returning from details reset the catalog offset", listMoving, offset(scenario, list))
            scenario.onActivity { route.dispose() }
        }
    }

    @Test fun examplesStopWhenOpeningADocumentAndKeepTheirOffsetOnReturn() {
        requireMotion()
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeExamplesRoute
            var opened = 0
            scenario.onActivity { activity ->
                route = NativeExamplesRoute(activity, activity, onBack = {}, onOpen = { opened++; route.bind(false) })
                mount(activity, route.view)
                route.bind(true)
            }
            val list = awaitList(scenario)
            val target = list.height / 2
            val moving = interrupt(scenario, list, target) {
                assertTrue("A visible example must open", visibleAction(list).performClick())
            }
            assertTrue("The examples list must be interrupted before its target", moving in 1 until target)
            val held = stopped(scenario, list)
            scenario.onActivity { assertEquals(1, opened); route.bind(true) }
            SystemClock.sleep(150)
            assertEquals("Returning replayed example scrolling", held, offset(scenario, list))
            scenario.onActivity { route.dispose() }
        }
    }

    private fun mount(activity: ReaderTestActivity, view: View) {
        val density = activity.resources.displayMetrics.density
        activity.setContentView(FrameLayout(activity).apply {
            addView(view, FrameLayout.LayoutParams((320 * density).roundToInt(), (360 * density).roundToInt()))
        })
    }

    private fun awaitList(scenario: ActivityScenario<ReaderTestActivity>): RecyclerView {
        val result = AtomicReference<RecyclerView>()
        await("Scrollable catalog did not load") {
            scenario.onActivity { activity ->
                findRecycler(activity.window.decorView)?.takeIf {
                    it.isShown && it.height > 0 && (it.adapter?.itemCount ?: 0) > 1 && it.canScrollVertically(1)
                }?.let(result::set)
            }
            result.get() != null
        }
        return result.get()
    }

    private fun findRecycler(view: View): RecyclerView? {
        if (view is RecyclerView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findRecycler(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun findInput(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findInput(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun visibleAction(list: RecyclerView): View = requireNotNull((0 until list.childCount)
        .map(list::getChildAt).firstOrNull { it.isShown && it.isClickable && it.bottom > list.paddingTop && it.top < list.height - list.paddingBottom })

    private fun interrupt(scenario: ActivityScenario<ReaderTestActivity>, list: RecyclerView, target: Int,
        cover: () -> Unit): Int {
        val moved = AtomicReference<Int>()
        val failure = AtomicReference<Throwable>()
        scenario.onActivity {
            val start = list.computeVerticalScrollOffset()
            val anchor = requireNotNull(list.getChildAt(0))
            val anchorTop = anchor.top
            val listener = object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val delta = recyclerView.computeVerticalScrollOffset() - start
                    if (delta <= 0 || moved.get() != null || failure.get() != null) return
                    recyclerView.removeOnScrollListener(this)
                    recyclerView.stopScroll()
                    val placedDistance = anchorTop - anchor.top
                    if (anchor.parent !== recyclerView || placedDistance <= 0 || placedDistance >= target) {
                        failure.set(AssertionError("The visible catalog row must move partially before interruption"))
                        return
                    }
                    moved.set(delta)
                    recyclerView.post { try { cover() } catch (error: Throwable) { failure.set(error) } }
                }
            }
            list.addOnScrollListener(listener)
            list.smoothScrollBy(0, target)
        }
        await("No partial animated scroll was available") { moved.get() != null || failure.get() != null }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        failure.get()?.let { throw it }
        return moved.get()
    }

    private fun offset(scenario: ActivityScenario<ReaderTestActivity>, list: RecyclerView): Int {
        var result = 0
        scenario.onActivity { result = list.computeVerticalScrollOffset() }
        return result
    }

    private fun stopped(scenario: ActivityScenario<ReaderTestActivity>, list: RecyclerView): Int {
        SystemClock.sleep(100)
        val held = offset(scenario, list)
        SystemClock.sleep(400)
        assertEquals("A covered retained viewport kept moving", held, offset(scenario, list))
        return held
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(16)
        }
    }
}
