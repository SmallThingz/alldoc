package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*

/** A rejected copy, never an accepted image with relabelled frame metadata. */
internal class CaptureCandidateSuperseded : AssertionError("Post-copy candidate superseded")

internal fun <T : Any> copyOwnedCommittedReaderWindow(scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long = SystemClock.uptimeMillis() + 3_000,
    stamp: (ReaderTestActivity) -> T?): Bitmap =
    copyOwnedCommittedWindow(scenario, root, phase, bounds, deadline, { it.verifyTestDisplay() }, stamp = stamp)

internal fun <A : android.app.Activity, T : Any> copyOwnedCommittedWindow(
    scenario: ActivityScenario<A>, root: View, phase: String, bounds: (T) -> Rect, deadline: Long,
    verifyOwner: (A) -> Unit, captureWindow: ((A) -> android.view.Window)? = null,
    postCopyReplacement: ((T, T) -> Boolean)? = null,
    afterCopyForTest: ((Bitmap) -> Unit)? = null, stamp: (A) -> T?,
): Bitmap {
    fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
    lateinit var observer: ViewTreeObserver
    lateinit var preDraw: ViewTreeObserver.OnPreDrawListener
    lateinit var owner: A
    lateinit var ownedWindow: android.view.Window
    lateinit var token: android.os.IBinder
    var pending: Runnable? = null
    val committed = CompletableFuture<T>()
    fun ownedStamp(activity: A): T? {
        verifyOwner(activity)
        assertSame(owner, activity)
        assertSame(token, root.windowToken)
        if (captureWindow != null) {
            assertSame(ownedWindow, captureWindow(activity))
            assertSame(ownedWindow.decorView, root.rootView)
        }
        return stamp(activity)
    }
    scenario.onActivity { activity ->
        owner = activity
        ownedWindow = captureWindow?.invoke(activity) ?: activity.window
        token = checkNotNull(root.windowToken)
        observer = root.viewTreeObserver
        preDraw = ViewTreeObserver.OnPreDrawListener {
            val previous = pending
            // Replace the registration if the previous pre-draw did not submit a frame.
            if (!committed.isDone && (previous == null || observer.unregisterFrameCommitCallback(previous))) {
                try {
                    val before = ownedStamp(activity)
                    pending = if (before == null) {
                        if (SystemClock.uptimeMillis() < deadline) root.postInvalidateOnAnimation()
                        null
                    } else Runnable { committed.complete(before) }.also(observer::registerFrameCommitCallback)
                } catch (failure: Throwable) { committed.completeExceptionally(failure) }
            }
            true
        }
        observer.addOnPreDrawListener(preDraw)
        root.postInvalidateOnAnimation()
    }
    val frame = try { committed.get(remaining(), TimeUnit.MILLISECONDS) }
    finally {
        scenario.onActivity {
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(preDraw)
                pending?.let(observer::unregisterFrameCommitCallback)
            }
        }
    }
    val result = CompletableFuture<Bitmap>()
    val bitmap = try {
        scenario.onActivity { activity ->
            assertEquals(frame, ownedStamp(activity))
            val captureBounds = bounds(frame)
            check(!captureBounds.isEmpty && captureBounds.width().toLong() * captureBounds.height() <= 16_777_216)
            val image = Bitmap.createBitmap(captureBounds.width(), captureBounds.height(), Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(ownedWindow, Rect(captureBounds), image, { status ->
                    if (status == PixelCopy.SUCCESS) {
                        if (!result.complete(image)) image.recycle()
                    } else {
                        image.recycle()
                        result.completeExceptionally(AssertionError("$phase PixelCopy status $status"))
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (failure: Throwable) { image.recycle(); throw failure }
        }
        result.get(remaining(), TimeUnit.MILLISECONDS)
    } catch (failure: Throwable) {
        result.whenComplete { image, _ -> image?.recycle() }
        result.cancel(false)
        throw failure
    }
    try {
        afterCopyForTest?.invoke(bitmap)
        var superseded = false
        scenario.onActivity {
            // Ownership failures and null stamps never become retryable frame replacement.
            val after = ownedStamp(it)
            if (after != null && frame != after && postCopyReplacement?.invoke(frame, after) == true)
                superseded = true
            else assertEquals(frame, after)
        }
        // Emit on the calling thread, avoiding ActivityScenario exception translation.
        if (superseded) throw CaptureCandidateSuperseded()
        return bitmap
    } catch (failure: Throwable) { bitmap.recycle(); throw failure }
}
