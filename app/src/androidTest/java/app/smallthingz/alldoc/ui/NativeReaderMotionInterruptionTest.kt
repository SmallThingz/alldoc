package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderMotionInterruptionTest {
    @Test fun reversedExitDoesNotCloseAndLaterGestureCannotReopenCommittedExit() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            lateinit var motion: NativeReaderMotion
            lateinit var surface: View
            val closed = AtomicInteger()
            val reversed = AtomicBoolean()
            scenario.onActivity { activity ->
                surface = View(activity)
                activity.setContentView(surface)
            }
            var ready = false
            val layoutDeadline = SystemClock.uptimeMillis() + 5000
            while (!ready && SystemClock.uptimeMillis() < layoutDeadline) {
                scenario.onActivity {
                    ready = surface.isAttachedToWindow && surface.isLaidOut && surface.width > 0 && surface.height > 0
                }
                if (!ready) SystemClock.sleep(20)
            }
            assertTrue("The surface must be attached and measured before observing its exit", ready)
            scenario.onActivity {
                motion = NativeReaderMotion(surface) { closed.incrementAndGet() }
                motion.dismiss()
                assertTrue(motion.closing)
                val deadline = SystemClock.uptimeMillis() + 5000
                val observe = object : Runnable {
                    override fun run() {
                        val clip = surface.clipBounds
                        if (motion.openness > .01f && motion.openness < .99f && clip != null &&
                            clip.top > 0 && clip.top < surface.height) {
                            assertTrue("The intermediate exit hides only the top of the stationary surface",
                                clip.top > 0 && clip.top < surface.height && clip.bottom == surface.height)
                            assertEquals(0f, surface.translationX, 0f)
                            assertEquals(0f, surface.translationY, 0f)
                            motion.reveal()
                            assertFalse(motion.closing)
                            reversed.set(true)
                        } else if (SystemClock.uptimeMillis() < deadline && surface.isAttachedToWindow) surface.postOnAnimation(this)
                    }
                }
                surface.postOnAnimation(observe)
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var restored = false
            while (!restored && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { restored = reversed.get() && motion.openness == 1f }
                if (!restored) SystemClock.sleep(20)
            }
            assertTrue("The intermediate exit must be reversed", restored)
            SystemClock.sleep(250)
            scenario.onActivity {
                assertEquals("Superseded exit must not close", 0, closed.get())
                assertNull("Reversing the exit restores the original clip", surface.clipBounds)
                motion.follow(.4f)
                assertEquals(.6f, motion.openness, .001f)
                motion.cancelBack()
            }
            var cancelled = false
            val cancelDeadline = SystemClock.uptimeMillis() + 5000
            while (!cancelled && SystemClock.uptimeMillis() < cancelDeadline) {
                scenario.onActivity { cancelled = motion.openness == 1f }
                if (!cancelled) SystemClock.sleep(20)
            }
            assertTrue("Cancelled gesture must restore the surface", cancelled)
            scenario.onActivity {
                assertNull("Cancelling predictive Back restores the original clip", surface.clipBounds)
                motion.dismiss()
                assertTrue(motion.closing)
                motion.follow(.4f)
                assertTrue("Later gestures cannot reverse a committed exit", motion.closing)
                motion.cancelBack()
                assertTrue("Cancelling a later gesture cannot reverse a committed exit", motion.closing)
            }
            val closeDeadline = SystemClock.uptimeMillis() + 5000
            while (closed.get() == 0 && SystemClock.uptimeMillis() < closeDeadline) SystemClock.sleep(20)
            scenario.onActivity {
                assertEquals(1, closed.get())
                assertEquals(0f, motion.openness, 0f)
                assertTrue(motion.closing)
                motion.dispose()
                assertNull("Disposal releases the hidden endpoint", surface.clipBounds)
            }
        }
    }
}
