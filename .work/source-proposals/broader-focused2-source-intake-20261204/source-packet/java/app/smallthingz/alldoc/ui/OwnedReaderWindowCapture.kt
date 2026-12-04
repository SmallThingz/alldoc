package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.InputDevice
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.descendants
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentEngine
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class OwnedSettledReaderWindow<T : Any>(val frame: T, val bitmap: Bitmap)

// Readiness may lapse before the committing pre-draw. The strict helper still requires
// its committed candidate to equal both PixelCopy boundary samples; it never retries them.
internal fun <T : Any> copyOwnedSettledReaderWindow(
    scenario: ActivityScenario<ReaderTestActivity>, root: View, phase: String,
    bounds: (T) -> Rect, deadline: Long = SystemClock.uptimeMillis() + 3_000,
    stamp: (ReaderTestActivity) -> T?,
): OwnedSettledReaderWindow<T> {
    lateinit var accepted: T
    val bitmap = copyOwnedCommittedReaderWindow(scenario, root, phase, bounds, deadline) { activity ->
        stamp(activity)?.also { accepted = it }
    }
    // On successful return the final sample equals the committed candidate.
    return OwnedSettledReaderWindow(accepted, bitmap)
}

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
