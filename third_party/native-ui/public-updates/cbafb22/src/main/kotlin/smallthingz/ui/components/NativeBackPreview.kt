package smallthingz.ui.components

import android.animation.ValueAnimator
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import smallthingz.ui.R

/** Seeks the visible surface while its owner keeps control of the single committed Back action. */
class NativeBackPreview(
    enabled: Boolean,
    private val target: () -> View?,
    private val owner: () -> Any? = target,
    private val revealBehind: () -> Boolean = { false },
    private val travelDp: Float = 32f,
    private val prepare: () -> Unit = {},
    private val progressChanged: (Float) -> Unit = {},
    private val commit: (fromGesture: Boolean) -> Unit,
) : OnBackPressedCallback(enabled), View.OnAttachStateChangeListener, ViewTreeObserver.OnWindowFocusChangeListener {
    private var started = false
    private var active: View? = null
    private var windowRoot: View? = null
    private var identity: Any? = null
    private var originalAlpha = 1f
    private var originalX = 0f
    private var distance = 0f

    override fun handleOnBackStarted(backEvent: BackEventCompat) {
        restore()
        started = true
        prepare()
        val view = target()?.takeIf { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() } ?: return
        identity = owner() ?: return
        val window = view.rootView
        retireInWindow(window)
        active = view
        windowRoot = window
        window.setTag(R.id.native_back_preview, this)
        originalAlpha = view.alpha
        originalX = view.translationX
        distance = travelDp * view.resources.displayMetrics.density * if (backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        view.addOnAttachStateChangeListener(this)
        view.viewTreeObserver.addOnWindowFocusChangeListener(this)
        handleOnBackProgressed(backEvent)
    }

    override fun handleOnBackProgressed(backEvent: BackEventCompat) {
        val view = active ?: return
        if (!current(view)) {
            retirePreview()
            return
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            val progress = backEvent.progress.coerceIn(0f, 1f)
            view.translationX = originalX + distance * progress
            view.alpha = originalAlpha * (1f - progress * if (revealBehind()) 1f else .25f)
            progressChanged(progress)
        }
    }

    override fun handleOnBackCancelled() {
        restore()
        started = false
    }

    override fun handleOnBackPressed() {
        val fromGesture = started
        val accepted = !started || active?.let(::current) == true
        restore()
        started = false
        if (accepted) commit(fromGesture)
    }

    private fun current(view: View) = isEnabled && view === target() && owner() == identity &&
        view.isAttachedToWindow && view.isShown && view.hasWindowFocus()

    /** A late commit from this gesture is consumed after the window or the route retires. */
    fun retirePreview() = restore()

    private fun restore() {
        val view = active ?: return
        active = null
        windowRoot?.let { if (it.getTag(R.id.native_back_preview) === this) it.setTag(R.id.native_back_preview, null) }
        windowRoot = null
        identity = null
        view.removeOnAttachStateChangeListener(this)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(this)
        view.translationX = originalX
        view.alpha = originalAlpha
        progressChanged(0f)
    }

    internal companion object {
        // AndroidX retains the handler that started a gesture even after a picker takes priority.
        fun retireInWindow(windowView: View) {
            (windowView.rootView.getTag(R.id.native_back_preview) as? NativeBackPreview)?.retirePreview()
        }
    }

    override fun onViewDetachedFromWindow(view: View) = retirePreview()
    override fun onViewAttachedToWindow(view: View) = Unit
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) retirePreview()
    }
}
