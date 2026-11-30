package app.smallthingz.alldoc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the same adapter as the document callers, with actual draw/commit/PixelCopy. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class OwnedSettledReaderWindowTest {
    private data class Stamp(val raster: Bitmap, val generation: Int, val bounds: Rect)

    private class RasterView(context: Context, val a: Bitmap, val b: Bitmap) : View(context) {
        var published = a
        var drawn: Bitmap? = null
        var tokenOverride: IBinder? = null
        override fun getWindowToken(): IBinder? = tokenOverride ?: super.getWindowToken()
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawBitmap(published, null, Rect(0, 0, width, height), null)
            drawn = published
        }
        fun publishB() { published = b; invalidate() }
        fun sample(activity: ReaderTestActivity): Stamp? {
            activity.verifyTestDisplay()
            assertSame(activity.window.decorView, rootView)
            if (!isAttachedToWindow || !isShown || !hasWindowFocus() || !isHardwareAccelerated ||
                isLayoutRequested || activity.window.decorView.isLayoutRequested ||
                width <= 16 || height <= 16 || drawn !== published) return null
            val at = IntArray(2).also(::getLocationInWindow)
            return Stamp(published, published.generationId,
                Rect(at[0] + 4, at[1] + 4, at[0] + width - 4, at[1] + height - 4))
        }
    }

    @Test(timeout = 15_000)
    fun initialAThenPendingPreDrawThenDrawnBAcceptsBPixelsAndMetadata() = withFixture { scenario, view ->
        val initial = awaitDrawn(scenario, view)
        assertSame(view.a, initial.raster)
        var first = true
        var pendingObserved = false
        var readyBObserved = false
        val captured = copyOwnedSettledReaderWindow(scenario, view, "A-pending-B", Stamp::bounds) { activity ->
            // This is the helper's first pre-draw stamp, not a timed background publication.
            if (first) {
                first = false
                assertSame(view.a, view.drawn)
                view.publishB()
                val pending = view.sample(activity)
                assertNull("New model raster must wait for its actual onDraw", pending)
                pendingObserved = true
                pending
            } else view.sample(activity).also {
                if (it != null) { assertSame(view.b, it.raster); readyBObserved = true }
            }
        }
        try {
            assertTrue(pendingObserved)
            assertTrue(readyBObserved)
            assertNotEquals(initial, captured.frame)
            assertBlue(view, captured)
        } finally { captured.bitmap.recycle() }
    }

    @Test(timeout = 15_000)
    fun initialAThenAlreadyDrawnBBeforeFirstCapturePreDrawAcceptsB() = withFixture { scenario, view ->
        val initial = awaitDrawn(scenario, view)
        assertSame(view.a, initial.raster)
        scenario.onActivity { view.publishB() }
        val drawnB = awaitDrawn(scenario, view)
        assertSame(view.b, drawnB.raster)
        val captured = copyOwnedSettledReaderWindow(scenario, view, "A-ready-B", Stamp::bounds) {
            view.sample(it)
        }
        try {
            assertEquals(drawnB, captured.frame)
            assertNotEquals(initial, captured.frame)
            assertBlue(view, captured)
        } finally { captured.bitmap.recycle() }
    }

    @Test(timeout = 15_000)
    fun nullBeforePixelCopyStillFails() = rejectChangedStamp(afterCopy = false, missing = true)

    @Test(timeout = 15_000)
    fun differentBeforePixelCopyStillFails() = rejectChangedStamp(afterCopy = false, missing = false)

    @Test(timeout = 15_000)
    fun nullAfterPixelCopyStillFails() = rejectChangedStamp(afterCopy = true, missing = true)

    @Test(timeout = 15_000)
    fun differentAfterPixelCopyStillFails() = rejectChangedStamp(afterCopy = true, missing = false)

    private fun rejectChangedStamp(afterCopy: Boolean, missing: Boolean) = withFixture { scenario, view ->
        awaitDrawn(scenario, view)
        var committed = false
        var postCommitSamples = 0
        var injected = false
        var boundsRead = false
        var marker: Runnable? = null
        try {
            val failure = failureOf {
                copyOwnedSettledReaderWindow(scenario, view, "strict-boundary", { stamp: Stamp ->
                    boundsRead = true
                    stamp.bounds
                }) { activity ->
                    val current = checkNotNull(view.sample(activity))
                    if (!committed) {
                        // Both callbacks belong to the same submitted frame. The next onActivity
                        // sample runs after callback dispatch; no sleeps or helper test hooks.
                        marker?.let(view.viewTreeObserver::unregisterFrameCommitCallback)
                        marker = Runnable { committed = true }.also(view.viewTreeObserver::registerFrameCommitCallback)
                        current
                    } else {
                        postCommitSamples++
                        if (postCommitSamples == if (afterCopy) 2 else 1) {
                            injected = true
                            if (missing) null else current.copy(generation = current.generation + 1)
                        } else current
                    }
                }.bitmap.recycle()
            }
            assertTrue("The fault must occur after the committing frame", committed)
            assertTrue("The requested boundary must be exercised", injected)
            assertEquals(if (afterCopy) 2 else 1, postCommitSamples)
            assertEquals("Only the after-copy case may reach PixelCopy bounds", afterCopy, boundsRead)
            assertStrictAssertion(failure)
        } finally {
            scenario.onActivity { marker?.let(view.viewTreeObserver::unregisterFrameCommitCallback) }
        }
    }

    @Test(timeout = 15_000)
    fun changedOwnershipTokenAfterCommitStillFailsBeforeStamp() = withFixture { scenario, view ->
        awaitDrawn(scenario, view)
        var committed = false
        var sampledAfterCommit = false
        var marker: Runnable? = null
        try {
            val failure = failureOf {
                copyOwnedSettledReaderWindow(scenario, view, "strict-owner", Stamp::bounds) { activity ->
                    if (committed) sampledAfterCommit = true
                    marker?.let(view.viewTreeObserver::unregisterFrameCommitCallback)
                    marker = Runnable {
                        committed = true
                        // Inject only the token reported by this owned test view. No foreign
                        // activity/window is launched, and the real window remains attached.
                        view.tokenOverride = Binder()
                    }.also(view.viewTreeObserver::registerFrameCommitCallback)
                    view.sample(activity)
                }.bitmap.recycle()
            }
            assertTrue(committed)
            assertFalse("Helper ownership verification must fail before calling stamp", sampledAfterCommit)
            assertStrictAssertion(failure)
        } finally {
            scenario.onActivity {
                view.tokenOverride = null
                marker?.let(view.viewTreeObserver::unregisterFrameCommitCallback)
            }
        }
    }

    @Test(timeout = 15_000)
    fun neverReadyTimesOutWithoutRenewingDeadline() = withFixture { scenario, view ->
        awaitDrawn(scenario, view)
        var samples = 0
        val start = SystemClock.uptimeMillis()
        val failure = failureOf {
            copyOwnedSettledReaderWindow<Stamp>(scenario, view, "never-ready", Stamp::bounds,
                deadline = start + 250) { samples++; null }.bitmap.recycle()
        }
        assertTrue("The real pre-draw pending branch must run", samples > 0)
        assertTrue(causes(failure).any { it is TimeoutException })
        // Scheduling/cleanup allowance only; the actual helper deadline above stays 250 ms.
        assertTrue("Pending must not renew the deadline", SystemClock.uptimeMillis() - start < 3_000)
        // A second actual capture also checks that timeout cleanup did not poison the window.
        val captured = copyOwnedSettledReaderWindow(scenario, view, "after-timeout", Stamp::bounds) {
            view.sample(it)
        }
        try { assertSame(view.a, captured.frame.raster) } finally { captured.bitmap.recycle() }
    }

    private fun assertBlue(view: RasterView, captured: OwnedSettledReaderWindow<Stamp>) {
        assertSame(view.b, captured.frame.raster)
        assertEquals(view.b.generationId, captured.frame.generation)
        assertEquals(captured.frame.bounds.width(), captured.bitmap.width)
        assertEquals(captured.frame.bounds.height(), captured.bitmap.height)
        val pixels = IntArray(captured.bitmap.width * captured.bitmap.height)
        captured.bitmap.getPixels(pixels, 0, captured.bitmap.width, 0, 0,
            captured.bitmap.width, captured.bitmap.height)
        assertTrue("Owned PixelCopy must contain B's opaque blue raster, not A's red", pixels.all { it == Color.BLUE })
    }

    private fun assertStrictAssertion(failure: Throwable) {
        assertTrue("Expected the unchanged strict helper's assertion, got $failure",
            causes(failure).any { cause -> cause is AssertionError && cause.stackTrace.any {
                it.className.contains("ImageBearingPdfWindowTestKt") && it.methodName.contains("copyOwnedCommitted")
            } })
    }

    private fun causes(failure: Throwable): List<Throwable> = generateSequence(failure) { it.cause }.toList()

    private fun failureOf(block: () -> Unit): Throwable {
        try { block() } catch (failure: Throwable) { return failure }
        throw AssertionError("Capture unexpectedly accepted a forbidden state")
    }

    private fun awaitDrawn(scenario: ActivityScenario<ReaderTestActivity>, view: RasterView): Stamp {
        val until = SystemClock.uptimeMillis() + 3_000
        while (SystemClock.uptimeMillis() < until) {
            var sampled: Stamp? = null
            scenario.onActivity { sampled = view.sample(it) }
            sampled?.let { return it }
            SystemClock.sleep(10)
        }
        throw AssertionError("Owned raster fixture did not draw")
    }

    private fun withFixture(block: (ActivityScenario<ReaderTestActivity>, RasterView) -> Unit) {
        checkOwnedPdfWindowFixtureAdmission()
        val a = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var view: RasterView
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    view = RasterView(activity, a, b)
                    activity.setContentView(view, ViewGroup.LayoutParams(160, 160))
                }
                block(scenario, view)
            }
        } finally { a.recycle(); b.recycle() }
    }
}
