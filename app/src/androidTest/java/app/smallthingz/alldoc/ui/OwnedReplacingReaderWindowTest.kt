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

/** Real PixelCopy with a deterministic post-copy publication barrier; no renderer or phone input. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class OwnedReplacingReaderWindowTest {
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
        fun publish(next: Bitmap) { published = next; invalidate() }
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

    private fun replacement(before: Stamp, after: Stamp): Boolean = before.raster !== after.raster &&
        before.bounds == after.bounds && !before.raster.isRecycled && !after.raster.isRecycled &&
        before.generation == before.raster.generationId && after.generation == after.raster.generationId

    @Test(timeout = 15_000)
    fun postCopyReplacementDiscardsAPixelsAndRecapturesBWithMatchingMetadata() = withFixture { scenario, view ->
        awaitDrawn(scenario, view)
        var attempts = 0
        var discards = 0
        var firstCopy: Bitmap? = null
        val captured = copyOwnedReplacingReaderWindow(scenario, view, "replace-A-B", Stamp::bounds,
            SystemClock.uptimeMillis() + 5_000, ::replacement,
            onAttempt = { attempts = it },
            onDiscard = { before, after ->
                discards++
                assertSame(view.a, before.raster); assertSame(view.b, after.raster)
                assertTrue("Reject cleanup precedes any recapture", checkNotNull(firstCopy).isRecycled)
            },
            afterCopyForTest = { attempt, image ->
                if (attempt == 1) {
                    firstCopy = image
                    assertPixels(image, Color.RED)
                    scenario.onActivity { view.publish(view.b) }
                    assertSame(view.b, awaitDrawn(scenario, view).raster)
                }
            }, stamp = view::sample)
        try {
            assertEquals(2, attempts); assertEquals(1, discards)
            assertSame(view.b, captured.frame.raster)
            assertEquals(view.b.generationId, captured.frame.generation)
            assertEquals(captured.frame.bounds.width(), captured.bitmap.width)
            assertEquals(captured.frame.bounds.height(), captured.bitmap.height)
            assertNotSame(firstCopy, captured.bitmap)
            assertPixels(captured.bitmap, Color.BLUE)
        } finally { captured.bitmap.recycle() }
    }

    @Test(timeout = 15_000)
    fun nullAndUnrelatedPostCopyDriftRemainTerminalWithRetryEnabled() {
        for (missing in listOf(true, false)) withFixture { scenario, view ->
            awaitDrawn(scenario, view)
            var afterCopy = false
            var attempts = 0
            var discarded = 0
            var copied: Bitmap? = null
            val failure = failureOf {
                copyOwnedReplacingReaderWindow(scenario, view, "unrelated-drift", Stamp::bounds,
                    SystemClock.uptimeMillis() + 3_000, ::replacement,
                    onAttempt = { attempts = it }, onDiscard = { _, _ -> discarded++ },
                    afterCopyForTest = { _, image -> copied = image; afterCopy = true },
                    stamp = { activity ->
                        val current = view.sample(activity)
                        if (!afterCopy) current else if (missing) null
                        else checkNotNull(current).let { it.copy(generation = it.generation + 1) }
                    }).bitmap.recycle()
            }
            assertTrue(causes(failure).any { it is AssertionError })
            assertFalse(causes(failure).any { it is CaptureCandidateSuperseded })
            assertEquals(1, attempts); assertEquals(0, discarded)
            assertTrue("Even terminal stamp failures recycle the copied image", checkNotNull(copied).isRecycled)
        }
    }

    @Test(timeout = 15_000)
    fun changedOwnerBetweenAttemptsFailsBeforeAnotherCapture() = withFixture { scenario, view ->
        awaitDrawn(scenario, view)
        var attempts = 0
        var discards = 0
        var copies = 0
        var firstCopy: Bitmap? = null
        var recycledBeforeInjection = false
        var injected = false
        try {
            val failure = failureOf {
                copyOwnedReplacingReaderWindow(scenario, view, "owner-between-attempts", Stamp::bounds,
                    SystemClock.uptimeMillis() + 5_000, ::replacement,
                    onAttempt = { attempts = it },
                    onDiscard = { _, _ ->
                        discards++
                        recycledBeforeInjection = firstCopy?.isRecycled == true
                        scenario.onActivity { view.tokenOverride = Binder(); injected = true }
                    },
                    afterCopyForTest = { _, image ->
                        copies++; firstCopy = image
                        scenario.onActivity { view.publish(view.b) }
                        awaitDrawn(scenario, view)
                    }, stamp = view::sample).bitmap.recycle()
            }
            assertTrue("The changed ownership token was actually installed", injected)
            assertTrue("Rejected bitmap was recycled before token injection", recycledBeforeInjection)
            assertTrue("Pinned ownership verification must reject the changed token", causes(failure).any { cause ->
                cause is AssertionError && cause.stackTrace.any {
                    it.className.contains("ImageBearingPdfWindowTestKt") && it.methodName.contains("verifyPinned")
                }
            })
            assertFalse(causes(failure).any { it is CaptureCandidateSuperseded })
            assertEquals(1, attempts); assertEquals(1, discards); assertEquals(1, copies)
        } finally { scenario.onActivity { view.tokenOverride = null } }
        val recovered = copyOwnedSettledReaderWindow(scenario, view, "owner-restored", Stamp::bounds, stamp = view::sample)
        try { assertPixels(recovered.bitmap, Color.BLUE) } finally { recovered.bitmap.recycle() }
    }

    @Test(timeout = 20_000)
    fun retryLimitAndOriginalDeadlineBothExhaustWithoutLeakingCopies() {
        for (expireAfterFirst in listOf(false, true)) withFixture { scenario, view ->
            awaitDrawn(scenario, view)
            val deadline = SystemClock.uptimeMillis() + 3_000
            val copied = ArrayList<Bitmap>()
            var attempts = 0
            var discards = 0
            val failure = failureOf {
                copyOwnedReplacingReaderWindow(scenario, view, "bounded-replacement", Stamp::bounds,
                    deadline, ::replacement, onAttempt = { attempts = it },
                    onDiscard = { _, _ ->
                        discards++
                        assertTrue(copied.all { it.isRecycled })
                        if (expireAfterFirst) {
                            // Consume the original allowance after a real rejection, not a new per-attempt timeout.
                            SystemClock.sleep((deadline - SystemClock.uptimeMillis()).coerceAtLeast(0) + 1)
                        }
                    },
                    afterCopyForTest = { _, image ->
                        copied.add(image)
                        scenario.onActivity { view.publish(if (view.published === view.a) view.b else view.a) }
                        awaitDrawn(scenario, view)
                    }, stamp = view::sample).bitmap.recycle()
            }
            assertEquals(if (expireAfterFirst) 1 else 2, attempts)
            assertEquals(attempts, discards); assertEquals(attempts, copied.size)
            assertTrue(copied.all { it.isRecycled })
            if (expireAfterFirst) assertTrue(causes(failure).any { it is TimeoutException })
            else assertTrue(failure is CaptureCandidateSuperseded)
            // Exhaustion must remove draw/commit callbacks and leave the real window reusable.
            val recovered = copyOwnedSettledReaderWindow(scenario, view, "after-exhaustion", Stamp::bounds, stamp = view::sample)
            try {
                assertSame(view.published, recovered.frame.raster)
                assertPixels(recovered.bitmap, if (view.published === view.a) Color.RED else Color.BLUE)
            } finally { recovered.bitmap.recycle() }
        }
    }

    private fun assertPixels(image: Bitmap, color: Int) {
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        assertTrue("Captured pixels differ from the accepted raster", pixels.all { it == color })
    }
    private fun causes(failure: Throwable): List<Throwable> = generateSequence(failure) { it.cause }.toList()
    private fun failureOf(block: () -> Unit): Throwable {
        try { block() } catch (failure: Throwable) { return failure }
        throw AssertionError("Capture unexpectedly accepted a forbidden state")
    }
    private fun awaitDrawn(scenario: ActivityScenario<ReaderTestActivity>, view: RasterView): Stamp {
        val deadline = SystemClock.uptimeMillis() + 3_000
        while (SystemClock.uptimeMillis() < deadline) {
            var frame: Stamp? = null
            scenario.onActivity { frame = view.sample(it) }
            frame?.let { return it }
            SystemClock.sleep(10)
        }
        throw AssertionError("Owned replacement fixture did not draw")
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
