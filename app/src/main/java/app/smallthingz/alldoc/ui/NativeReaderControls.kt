package app.smallthingz.alldoc.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import androidx.core.view.ViewCompat
import kotlin.math.hypot

/** Controls chrome visibility without taking ownership of the document's touch stream. */
internal class NativeReaderControls(
    private val view: View,
    initialVisible: Boolean = true,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val config = ViewConfiguration.get(view.context)
    private val accessibility = view.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    private var exploring = accessibility.isTouchExplorationEnabled
    private var pinned = false
    private var holds = 0
    private var visible = initialVisible
    private var disposed = false
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastUp = Long.MIN_VALUE
    private var lastX = 0f
    private var lastY = 0f
    private var tap = false
    private var doubleTap = false
    private var pendingTap = false
    private var gestureActive = false
    private var readingAreaConfigured = false
    private var accessibilityActionId = View.NO_ID
    private val tapRunnable = Runnable { pendingTap = false; toggle() }
    private val touchListener = AccessibilityManager.TouchExplorationStateChangeListener {
        exploring = it
        changed()
    }

    val shown: Boolean get() = visible || pinned || exploring
    val held: Boolean get() = pinned || exploring || holds > 0

    init {
        accessibility.addTouchExplorationStateChangeListener(touchListener)
    }

    fun setPinned(value: Boolean) { if (!disposed && pinned != value) { pinned = value; changed() } }
    fun reveal() { if (!disposed) { visible = true; changed() } }
    fun hide() { if (!disposed && !held) { visible = false; changed() } }
    fun toggle() { if (!disposed) { if (shown) hide() else reveal() } }
    fun press() { if (!disposed) holds++ }
    fun release() { if (!disposed) holds = (holds - 1).coerceAtLeast(0) }

    /** Forward each event from dispatchTouchEvent; the document still receives the event. */
    fun observeTouch(event: MotionEvent, enabled: Boolean = true, toggle: Boolean = true) {
        if (disposed) return
        if (!enabled) {
            handler.removeCallbacks(tapRunnable)
            pendingTap = false
            lastUp = Long.MIN_VALUE
            if (gestureActive) { gestureActive = false; tap = false; release() }
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val elapsed = event.eventTime - lastUp
                doubleTap = lastUp != Long.MIN_VALUE && elapsed in 40L..ViewConfiguration.getDoubleTapTimeout().toLong() &&
                    hypot(event.x - lastX, event.y - lastY) <= config.scaledDoubleTapSlop
                handler.removeCallbacks(tapRunnable)
                if (pendingTap && !doubleTap) toggle()
                pendingTap = false
                downX = event.x; downY = event.y; downAt = event.eventTime
                tap = toggle && !doubleTap
                gestureActive = true
                press()
            }
            MotionEvent.ACTION_POINTER_DOWN -> tap = false
            MotionEvent.ACTION_MOVE -> if (hypot(event.x - downX, event.y - downY) > config.scaledTouchSlop) tap = false
            MotionEvent.ACTION_UP -> {
                if (!gestureActive) return
                gestureActive = false
                release()
                tap = tap && event.eventTime - downAt < ViewConfiguration.getLongPressTimeout()
                lastUp = if (tap) event.eventTime else Long.MIN_VALUE
                if (tap) {
                    lastX = downX; lastY = downY
                    if (!shown) reveal() else {
                        pendingTap = true
                        handler.postDelayed(tapRunnable, ViewConfiguration.getDoubleTapTimeout().toLong())
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                tap = false; lastUp = Long.MIN_VALUE
                if (gestureActive) { gestureActive = false; release() }
            }
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        handler.removeCallbacks(tapRunnable)
        if (accessibilityActionId != View.NO_ID) ViewCompat.removeAccessibilityAction(view, accessibilityActionId)
        accessibility.removeTouchExplorationStateChangeListener(touchListener)
    }

    /** Exposes the same show/hide operation to screen readers as the touch gesture. */
    fun configureReadingArea() {
        if (disposed) return
        readingAreaConfigured = true
        view.contentDescription = "Reading area"
        ViewCompat.setStateDescription(view, "Full screen")
        updateAccessibilityAction()
    }

    private fun updateAccessibilityAction() {
        if (!readingAreaConfigured) return
        if (accessibilityActionId != View.NO_ID) ViewCompat.removeAccessibilityAction(view, accessibilityActionId)
        accessibilityActionId = View.NO_ID
        if (!shown || !held) {
            val label = if (shown) "Hide reading controls" else "Show reading controls"
            accessibilityActionId = ViewCompat.addAccessibilityAction(view, label) { _, _ ->
                toggle()
                true
            }
        }
    }

    private fun changed() { onVisibilityChanged(shown); updateAccessibilityAction() }
}
