package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderMotionTest {
    @Test fun cancelledBackRestoresTheSameSurfaceAndCommitClosesOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val closed = AtomicInteger()
        lateinit var motion: NativeReaderMotion
        lateinit var view: View
        instrumentation.runOnMainSync {
            view = View(ApplicationProvider.getApplicationContext<Context>())
            view.layout(0, 0, 200, 100)
            motion = NativeReaderMotion(view) {
                assertNull("Close must release its clip before handing the retained view back", view.clipBounds)
                closed.incrementAndGet()
            }
            motion.follow(.5f)
            assertEquals(.5f, motion.openness, .001f)
            assertEquals(Rect(0, 50, 200, 100), view.clipBounds)
            assertEquals(0f, view.translationX, 0f)
            assertEquals(0f, view.translationY, 0f)
            motion.cancelBack()
        }
        instrumentation.waitForIdleSync()
        val restoreDeadline = SystemClock.uptimeMillis() + 5000
        var restored = false
        while (!restored && SystemClock.uptimeMillis() < restoreDeadline) {
            instrumentation.runOnMainSync { restored = motion.openness == 1f }
            if (!restored) SystemClock.sleep(20)
        }
        instrumentation.runOnMainSync {
            assertEquals(1f, motion.openness, .001f)
            assertEquals(0f, view.translationX, .001f)
            assertEquals(0f, view.translationY, .001f)
            assertNull("Cancellation restores the original full surface", view.clipBounds)
            assertEquals(0, closed.get())
            motion.follow(.5f)
            motion.commitBack()
        }
        val closeDeadline = SystemClock.uptimeMillis() + 5000
        while (closed.get() == 0 && SystemClock.uptimeMillis() < closeDeadline) SystemClock.sleep(20)
        instrumentation.runOnMainSync {
            assertEquals(0f, motion.openness, .001f)
            assertEquals(1, closed.get())
            assertNull("A completed exit has retired its clip owner", view.clipBounds)
            motion.commitBack()
            assertEquals(1, closed.get())
            motion.dispose()
            assertNull("Retirement must release the clip owner", view.clipBounds)
        }
    }

    @Test fun completedExitReturnsAttachedFocusedSurfaceBeforeItsSuccessorStarts() {
        launchReaderTestActivity().use { scenario ->
            lateinit var surface: View
            var completed: NativeReaderMotion? = null
            var successor: NativeReaderMotion? = null
            val callbacks = AtomicInteger()
            scenario.onActivity { activity ->
                surface = View(activity).apply { isFocusableInTouchMode = true }
                activity.setContentView(surface)
            }
            try {
                var ready = false
                val deadline = SystemClock.uptimeMillis() + 5000
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { ready = surface.isAttachedToWindow && surface.width > 20 && surface.height > 20 }
                    if (!ready) SystemClock.sleep(20)
                }
                assertTrue("The retained surface must be attached and measured", ready)
                scenario.onActivity {
                    val original = Rect(2, 2, surface.width - 2, surface.height - 2)
                    surface.clipBounds = original
                    val retainedParent = surface.parent
                    assertTrue(surface.requestFocus())
                    val old = NativeReaderMotion(surface, fromTop = true) {
                        assertTrue("Completion must not detach the retained surface", surface.isAttachedToWindow)
                        assertSame(retainedParent, surface.parent)
                        assertTrue("Paint ownership must not change keyboard focus", surface.hasFocus())
                        assertEquals("Release precedes the navigation callback", original, surface.clipBounds)
                        callbacks.incrementAndGet()
                        successor = NativeReaderMotion(surface) { fail("The successor was never dismissed") }.also {
                            it.follow(.5f)
                        }
                    }
                    completed = old
                    // An already-hidden endpoint completes synchronously without changing system animation settings.
                    old.follow(1f)
                    old.commitBack()
                    assertEquals(1, callbacks.get())
                    val successorClip = Rect(requireNotNull(surface.clipBounds))
                    assertTrue(successorClip.top > original.top)
                    assertEquals(original.bottom, successorClip.bottom)
                    old.dispose()
                    old.commitBack()
                    assertEquals(1, callbacks.get())
                    assertEquals("Retiring the completed owner cannot clear its successor", successorClip, surface.clipBounds)
                    assertEquals(0f, surface.translationX, 0f)
                    assertEquals(0f, surface.translationY, 0f)
                }
            } finally {
                scenario.onActivity { completed?.dispose(); successor?.dispose() }
            }
        }
    }

    @Test fun disposedMotionCannotClearSuccessorClipOrDeliverItsCloseCallback() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = View(ApplicationProvider.getApplicationContext<Context>()).apply {
                layout(0, 0, 200, 100)
                clipBounds = Rect(10, 10, 190, 90)
            }
            val retiredCallbacks = AtomicInteger()
            val old = NativeReaderMotion(view, fromTop = true) { retiredCallbacks.incrementAndGet() }
            var successor: NativeReaderMotion? = null
            try {
                old.follow(.5f)
                assertEquals(Rect(10, 10, 190, 50), view.clipBounds)
                old.dispose()
                assertEquals(Rect(10, 10, 190, 90), view.clipBounds)
                successor = NativeReaderMotion(view) { fail("The successor was never dismissed") }
                successor.follow(.25f)
                val successorClip = Rect(10, 25, 190, 90)
                assertEquals(successorClip, view.clipBounds)
                old.follow(.9f)
                old.reveal { retiredCallbacks.incrementAndGet() }
                old.dismiss { retiredCallbacks.incrementAndGet() }
                old.dispose()
                assertEquals("Retired callbacks must not change the successor's clip", successorClip, view.clipBounds)
                assertEquals(0, retiredCallbacks.get())
                assertEquals(0f, view.translationX, 0f)
                assertEquals(0f, view.translationY, 0f)
            } finally {
                old.dispose()
                successor?.dispose()
            }
            assertEquals("Each owner restores the inherited clip", Rect(10, 10, 190, 90), view.clipBounds)
        }
    }

    @Test fun resizeAndDetachPreserveClipOwnership() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val surface = View(activity)
                activity.setContentView(surface)
                assertTrue(surface.isAttachedToWindow)
                surface.layout(0, 0, 200, 100)
                surface.clipBounds = Rect(10, 10, 190, 90)
                val top = NativeReaderMotion(surface, fromTop = true) { fail("No exit was requested") }
                try {
                    top.follow(.5f)
                    assertEquals(Rect(10, 10, 190, 50), surface.clipBounds)
                    surface.layout(0, 0, 160, 120)
                    assertEquals(Rect(10, 10, 160, 60), surface.clipBounds)

                    val foreign = Rect(5, 6, 90, 95)
                    surface.clipBounds = foreign
                    surface.layout(0, 0, 160, 140)
                    top.follow(.75f)
                    top.dispose()
                    assertEquals("The previous owner must preserve the external crop", foreign, surface.clipBounds)

                    val bottom = NativeReaderMotion(surface) { fail("No exit was requested") }
                    try {
                        bottom.follow(.5f)
                        assertEquals(Rect(5, 70, 90, 95), surface.clipBounds)
                        activity.setContentView(View(activity))
                        assertFalse(surface.isAttachedToWindow)
                        assertEquals("Detach restores the inherited crop", foreign, surface.clipBounds)
                        bottom.follow(.75f)
                        assertEquals("Detached progress cannot reclaim the crop", foreign, surface.clipBounds)
                    } finally { bottom.dispose() }
                } finally { top.dispose() }
            }
        }
    }
}
