package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Button
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Native replacements for the five former ReaderMotionState coroutine regressions.
 * Callback ownership and modal priority are exercised through the APIs the app now uses. */
@RunWith(AndroidJUnit4::class)
class NativeReaderMotionLegacyParityTest {
    @Test fun laterNativeBackEventsCannotReplaceExplicitDismiss() = motionCase { scenario, motion, closed, deadline ->
        scenario.onActivity {
            motion.dismiss()
            val committed = motion.openness
            assertTrue(motion.closing)
            for (progress in listOf(.6f, .1f, .99f)) {
                motion.follow(progress)
                motion.cancelBack()
                motion.commitBack()
                assertTrue("A later gesture must not reopen a committed exit", motion.closing)
                assertEquals(committed, motion.openness, 0f)
            }
        }
        await(scenario, deadline, "the explicit dismiss") { closed.get() == 1 && motion.openness == 0f }
        scenario.onActivity {
            motion.follow(.4f); motion.cancelBack(); motion.commitBack()
            assertTrue(motion.closing)
            assertEquals(0f, motion.openness, 0f)
            assertEquals("Only the original dismiss may close the surface", 1, closed.get())
        }
    }

    @Test fun committedNativeBackSurvivesCallbackCancellationAndRemoval() = motionCase { scenario, motion, closed, deadline ->
        var callback: OnBackPressedCallback? = null
        try {
            scenario.onActivity { activity ->
                val registered = object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() { motion.commitBack() }
                    override fun handleOnBackProgressed(backEvent: BackEventCompat) { motion.follow(backEvent.progress) }
                    override fun handleOnBackCancelled() { motion.cancelBack() }
                }
                callback = registered
                activity.onBackPressedDispatcher.addCallback(activity, registered)
                activity.onBackPressedDispatcher.dispatchOnBackStarted(back(.0f))
                activity.onBackPressedDispatcher.dispatchOnBackProgressed(back(.5f))
                assertEquals(.5f, motion.openness, .001f)
                activity.onBackPressedDispatcher.onBackPressed()
                assertTrue(motion.closing)
                // The native exit owns its animator independently of the callback registration.
                registered.handleOnBackCancelled()
                registered.remove()
                motion.follow(.8f)
                assertTrue("Retiring the callback must not roll back committed Back", motion.closing)
            }
            await(scenario, deadline, "the committed callback exit") { closed.get() == 1 && motion.openness == 0f }
            scenario.onActivity {
                requireNotNull(callback).handleOnBackCancelled()
                assertTrue(motion.closing)
                assertEquals(0f, motion.openness, 0f)
                assertEquals(1, closed.get())
            }
        } finally { scenario.onActivity { callback?.remove() } }
    }

    @Test fun modalPriorityLossThenCancellationRestoresTheSameRoute() = routeCase { fixture ->
        fixture.onMain {
            fixture.follow(.6f)
            fixture.host.showPanel("about")
            fixture.host.cancelBack()
        }
        fixture.await("modal ownership after predictive cancellation") { fixture.retained(blocked = true) }
        fixture.onMain {
            fixture.assertRetained(blocked = true)
            fixture.examples.button.performClick()
            assertEquals("The modal keeps restored content inactive", 0, fixture.examples.activations)
            fixture.host.dismissPanel()
        }
        fixture.await("input after dismissing the priority owner") { fixture.retained(blocked = false) }
        fixture.onMain { fixture.assertRetained(blocked = false); fixture.assertInputRestored() }
    }

    @Test fun modalPriorityLossThenCompletionConsumesTheModalNotTheRoute() = routeCase { fixture ->
        fixture.onMain {
            fixture.follow(.7f)
            fixture.host.showPanel("about")
            assertTrue("Back completion must be consumed by the current priority owner", fixture.host.pop())
        }
        fixture.await("the same route after modal Back completion") {
            fixture.snapshot().getString("nativeReaderPanel") == null && fixture.retained(blocked = false)
        }
        fixture.onMain { fixture.assertRetained(blocked = false); fixture.assertInputRestored() }
    }

    @Test fun newModalRetainsTheRouteAcrossTheCommitBoundary() = routeCase { fixture ->
        fixture.onMain {
            fixture.follow(.5f)
            if (ValueAnimator.areAnimatorsEnabled()) {
                assertTrue(fixture.host.pop())
                assertFalse(fixture.examples.active)
                assertEquals(listOf("home", "examples"), fixture.routes())
                fixture.host.showPanel("about")
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("alldoc.motion.priorityStage", "modal requested during animated commit")
                })
            } else {
                // With animation disabled the commit is synchronous, so there is no unfinished
                // animator to interrupt. Exercise the same priority rule at commit admission.
                fixture.host.showPanel("about")
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("alldoc.motion.priorityStage", "modal requested before instantaneous commit")
                })
            }
        }
        fixture.await("modal cancellation of the unfinished exit") { fixture.retained(blocked = true) }
        fixture.onMain {
            fixture.assertRetained(blocked = true)
            fixture.examples.button.performClick()
            assertEquals(0, fixture.examples.activations)
            assertTrue(fixture.host.pop())
        }
        fixture.await("the retained route after the modal closes") { fixture.retained(blocked = false) }
        fixture.onMain { fixture.assertRetained(blocked = false); fixture.assertInputRestored() }
    }

    private fun motionCase(block: (ActivityScenario<ReaderTestActivity>, NativeReaderMotion, AtomicInteger, Long) -> Unit) {
        val deadline = deadline()
        launchReaderTestActivity().use { scenario ->
            lateinit var surface: View
            var motion: NativeReaderMotion? = null
            val closed = AtomicInteger()
            try {
                scenario.onActivity { activity ->
                    surface = View(activity)
                    activity.setContentView(surface)
                    motion = NativeReaderMotion(surface) { closed.incrementAndGet() }
                }
                await(scenario, deadline, "the attached native motion surface") { surface.isAttachedToWindow && surface.width > 0 }
                block(scenario, requireNotNull(motion), closed, deadline)
                assertTrue("Motion case exceeded its shared deadline", SystemClock.elapsedRealtime() < deadline)
            } finally { scenario.onActivity { motion?.dispose() } }
        }
    }

    private fun routeCase(block: (RouteFixture) -> Unit) {
        val deadline = deadline()
        ReaderPersistenceTest().Fixture().use { persistence ->
            persistence.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                val fixture = RouteFixture(scenario, deadline)
                try {
                    fixture.onMain { activity ->
                        fixture.host = NativeReaderHost(activity, activity, persistence.reader, null, { false }, { name ->
                            Probe(Button(activity)).also { fixture.surfaces[name] = it }
                        }, null, {}, {}, { _, _ -> }, {})
                        activity.setContentView(fixture.host)
                        fixture.host.start()
                        fixture.host.push("examples")
                    }
                    fixture.await("the active examples route") { fixture.retained(blocked = false) && fixture.examples.view.width > 0 }
                    block(fixture)
                    assertTrue("Route case exceeded its shared deadline", SystemClock.elapsedRealtime() < deadline)
                } finally { scenario.onActivity { fixture.dispose() } }
            }
        }
    }

    private class RouteFixture(val scenario: ActivityScenario<ReaderTestActivity>, private val deadline: Long) {
        lateinit var host: NativeReaderHost
        val surfaces = mutableMapOf<String, Probe>()
        val examples get() = requireNotNull(surfaces["examples"])
        val home get() = requireNotNull(surfaces["home"])
        fun onMain(block: (ReaderTestActivity) -> Unit) {
            assertTrue("Route case deadline expired", SystemClock.elapsedRealtime() < deadline)
            scenario.onActivity { block(it) }
            assertTrue("Route case deadline expired", SystemClock.elapsedRealtime() < deadline)
        }
        fun await(label: String, condition: () -> Boolean) = await(scenario, deadline, label, condition)
        fun snapshot() = Bundle().also(host::saveState)
        fun routes(): List<String> = snapshot().getStringArrayList("nativeReaderRoutes").orEmpty()
        fun retained(blocked: Boolean) = routes() == listOf("home", "examples") && examples.view.visibility == View.VISIBLE &&
            examples.view.translationX == 0f && examples.view.translationY == 0f && examples.view.clipBounds == null &&
            examples.active == !blocked && !home.active
        fun assertRetained(blocked: Boolean) {
            assertEquals(listOf("home", "examples"), routes())
            assertEquals(View.VISIBLE, examples.view.visibility)
            assertEquals(0f, examples.view.translationX, .001f)
            assertEquals(0f, examples.view.translationY, .001f)
            assertNull("A retained route must regain its full paint bounds", examples.view.clipBounds)
            assertEquals(!blocked, examples.active)
            assertFalse(home.active)
        }
        fun follow(progress: Float) {
            host.followBack(progress)
            val clip = requireNotNull(examples.view.clipBounds)
            assertEquals(Rect(0, clip.top, examples.view.width, examples.view.height), clip)
            assertTrue("Predictive Back must clip part of the stationary route", clip.top > 0 && clip.top < examples.view.height)
            assertEquals(0f, examples.view.translationX, 0f)
            assertEquals(0f, examples.view.translationY, 0f)
            assertFalse(examples.active)
            assertFalse(home.active)
        }
        fun assertInputRestored() {
            examples.button.performClick()
            assertEquals("The retained route regains its original action", 1, examples.activations)
            home.button.performClick()
            assertEquals("The covered home route stays inactive", 0, home.activations)
        }
        fun dispose() { if (::host.isInitialized) host.dispose() }
    }

    private class Probe(val button: Button) : NativeReaderRoute {
        var active = false
        var activations = 0
        init { button.setOnClickListener { if (active) activations++ } }
        override val view: View get() = button
        override fun bind(active: Boolean) { this.active = active }
        override fun canPredictBack() = true
        override fun dispose() { active = false }
    }

    companion object {
        private fun back(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)
        private fun deadline(): Long {
            val now = SystemClock.elapsedRealtime()
            val supplied = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
                requireNotNull(it.toLongOrNull()) { "Invalid supplied motion-test deadline" }
            }
            return (supplied ?: Long.MAX_VALUE).also { check(it > now) { "Motion-test deadline has expired" } }
        }
        private fun await(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, label: String, condition: () -> Boolean) {
            val conditionDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 5_000L)
            while (true) {
                var ready = false
                scenario.onActivity { ready = condition() }
                assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < conditionDeadline)
                if (ready) return
                SystemClock.sleep(20)
            }
        }
    }
}
