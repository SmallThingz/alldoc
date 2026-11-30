package app.smallthingz.alldoc.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeCircularProgress
import smallthingz.ui.components.NativeIndeterminateLinearProgress
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale
import smallthingz.ui.platform.AndroidUiDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock

private val readerProgressFrames: MonotonicFrameClock
    get() = requireNotNull(AndroidUiDispatcher.Main[MonotonicFrameClock])

internal fun readerCircularProgress(context: Context, color: Int, scope: CoroutineScope,
    strokeWidthDp: Float = 2f): NativeCircularProgress = NativeCircularProgress(
    context, color, readerProgressFrames, scope, { readCachedAnimatorDurationScale(context) }, strokeWidthDp).apply {
    AllDocAppearance.bindProgress(this, nativeSystemControlPalette(context))
}

internal fun readerIndeterminateProgress(context: Context, indicator: Int, track: Int,
    scope: CoroutineScope): NativeIndeterminateLinearProgress = NativeIndeterminateLinearProgress(
    context, indicator, track, context.resources.displayMetrics.density, readerProgressFrames, scope,
    { readCachedAnimatorDurationScale(context) }).apply {
    AllDocAppearance.bindProgress(this, nativeSystemControlPalette(context))
}

private val stoppedProgressJob = Job().apply { cancel() }

// A view-backed owner is resolved at admission; no new scheduler or active Job belongs to a row.
internal fun readerProgressScope(host: View): CoroutineScope = object : CoroutineScope {
    override val coroutineContext
        get() = host.findViewTreeLifecycleOwner()?.lifecycleScope?.coroutineContext ?: stoppedProgressJob
}

/** Keeps the allotted slot while owning exactly one attached official progress indicator. */
internal class ReaderProgressSlot(val view: FrameLayout) : DefaultLifecycleObserver, View.OnAttachStateChangeListener {
    private var requested: View? = null
    private var lifecycle: Lifecycle? = null

    init { view.addOnAttachStateChangeListener(this) }

    fun show(indicator: View?) {
        if (requested === indicator) return
        requested = indicator
        reconcileOwner()
    }

    override fun onViewAttachedToWindow(v: View) = reconcileOwner()
    override fun onViewDetachedFromWindow(v: View) {
        lifecycle?.removeObserver(this)
        lifecycle = null
        mount(null)
    }
    override fun onStart(owner: LifecycleOwner) = mount(requested)
    override fun onStop(owner: LifecycleOwner) = mount(null)
    override fun onDestroy(owner: LifecycleOwner) = mount(null)

    private fun reconcileOwner() {
        val owner = if (requested != null && view.isAttachedToWindow) view.findViewTreeLifecycleOwner()?.lifecycle else null
        if (lifecycle !== owner) {
            lifecycle?.removeObserver(this)
            lifecycle = owner
            owner?.addObserver(this)
        }
        mount(requested.takeIf { owner?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true })
    }

    private fun mount(indicator: View?) {
        val current = view.getChildAt(0)
        if (current === indicator) return
        val transferFocus = current?.isAccessibilityFocused == true
        if (current != null) view.removeView(current)
        if (indicator != null) {
            view.addView(indicator, FrameLayout.LayoutParams(-1, -1))
            if (transferFocus) indicator.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }
}
