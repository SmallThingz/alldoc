package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.os.Looper
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.interaction.view.RowIndication
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale

/** Read-only adapter for the pinned UI implementation, not a guessed public idle API. */
private fun paintField(owner: Any, name: String, type: Class<*> = owner.javaClass): Any? =
    type.getDeclaredField(name).apply { isAccessible = true }.get(owner)

private fun paintColorRunning(motion: Any?): Boolean {
    if (motion == null) return false // No color transition has been created.
    check(motion is ViewColorTransition)
    return (paintField(motion, "state") as ColorTransition).running
}

internal data class FullscreenIndicationPaint(
    val measured: Boolean, val alpha: Float, val target: Float, val running: Boolean,
    val tokens: Int, val current: Boolean, val pendingPresses: Int,
    val releasePending: Boolean, val framePending: Boolean, val rippleWork: Int,
    val platformRipple: Boolean, val colorRunning: Boolean,
) {
    // A non-null platform ripple has no maintained exit-completion accessor. This
    // programmatic setup must never have created one; lack of scheduled work is NOT proof.
    val resting: Boolean get() = measured && alpha == 0f && target == 0f && !running &&
        tokens == 0 && !current && pendingPresses == 0 && !releasePending && !framePending &&
        rippleWork == 0 && !platformRipple && !colorRunning
    fun json(): JSONObject = JSONObject().put("measured", measured).put("alpha", alpha.toDouble())
        .put("target", target.toDouble()).put("running", running).put("tokens", tokens)
        .put("current", current).put("pendingPresses", pendingPresses).put("releasePending", releasePending)
        .put("framePending", framePending).put("rippleWork", rippleWork).put("platformRipple", platformRipple)
        .put("colorRunning", colorRunning).put("resting", resting)
}

internal fun fullscreenIndicationPaint(indication: RowIndication): FullscreenIndicationPaint {
    check(Looper.myLooper() === Looper.getMainLooper())
    val alpha = checkNotNull(paintField(indication, "stateAlpha"))
    check(alpha.javaClass.name == "smallthingz.ui.interaction.view.RowStateAlpha")
    return FullscreenIndicationPaint(
        paintField(indication, "measured") as Boolean,
        paintField(alpha, "value") as Float, paintField(alpha, "target") as Float,
        paintField(alpha, "running") as Boolean,
        (paintField(indication, "states") as Collection<*>).size,
        paintField(indication, "currentState") != null,
        (paintField(indication, "pendingPresses") as Collection<*>).size,
        paintField(indication, "resetRippleRunnable") != null,
        paintField(indication, "framePosted") as Boolean,
        (paintField(indication, "scheduledRippleWork") as Map<*, *>).size,
        paintField(indication, "ripple") != null,
        paintColorRunning(paintField(indication, "colorMotion")),
    )
}

internal fun fullscreenButtonPaint(button: NativeMaterialButtonView): JSONObject {
    check(Looper.myLooper() === Looper.getMainLooper())
    val input = checkNotNull(paintField(button, "input", NativeMaterialButtonView::class.java))
    check(input.javaClass.name == "smallthingz.ui.components.NativeMaterialButtonInput")
    val indication = paintField(input, "indication") as RowIndication
    val content = paintField(button, "content", NativeMaterialButtonView::class.java) as View
    check(paintField(input, "inputHost") === button && paintField(input, "indicationHost") === content)
    check(paintField(indication, "owner") === content && content.foreground === indication) {
        "Actual button foreground/owner differs from the pinned paint adapter"
    }
    val layoutReady = button.isAttachedToWindow && content.isAttachedToWindow && button.isShown && content.isShown &&
        content.width > 0 && content.height > 0 && !button.isLayoutRequested && !content.isLayoutRequested
    val paint = fullscreenIndicationPaint(indication)
    val colorRunning = paintColorRunning(paintField(button, "colorMotion", NativeMaterialButtonView::class.java))
    return JSONObject().put("label", button.contentDescription?.toString() ?: "")
        .put("viewIdentity", System.identityHashCode(button)).put("paint", paint.json())
        .put("focused", button.hasFocus()).put("pressed", button.isPressed).put("hovered", button.isHovered)
        .put("accessibilityFocused", button.isAccessibilityFocused).put("colorRunning", colorRunning)
        .put("layoutReady", layoutReady)
        .put("resting", layoutReady && paint.resting && !colorRunning && !button.hasFocus() && !button.isPressed && !button.isHovered)
}

/** Real indication state transitions on unattached local Views; no window/pixel qualification. */
class FullscreenButtonPaintReadinessTest {
    private fun indicationCase(block: (View, RowIndication) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val view = View(instrumentation.targetContext)
            val indication = RowIndication.install(view, Color.WHITE) { readCachedAnimatorDurationScale(view.context) }
            try { block(view, indication) }
            finally {
                // Retire only the local unmounted oracle fixture, never a captured production button.
                indication.onViewDetachedFromWindow(view)
                view.removeOnAttachStateChangeListener(indication)
                (paintField(indication, "colorMotion") as? ViewColorTransition)?.close()
                view.foreground = null
            }
        }
    }

    @Test fun focusAndHoverExitCannotPassMerelyBecauseViewFlagsAndAlphaAreZero() = indicationCase { view, indication ->
        assertFalse(fullscreenIndicationPaint(indication).resting) // Unmeasured is not an endpoint.
        indication.onMeasured(48, 48, view.resources.displayMetrics.density)
        assertTrue(fullscreenIndicationPaint(indication).resting)
        for (kind in listOf(RowIndication.StateKind.FOCUS, RowIndication.StateKind.HOVER)) {
            val token = indication.enterState(kind)
            val entering = fullscreenIndicationPaint(indication)
            assertFalse(view.isPressed || view.isFocused || view.isHovered)
            assertEquals(0f, entering.alpha, 0f)
            assertTrue(entering.target > 0f && entering.running && entering.current && entering.tokens == 1)
            assertFalse(entering.resting)
            indication.leaveState(token)
            val leaving = fullscreenIndicationPaint(indication)
            assertEquals(0f, leaving.alpha, 0f); assertEquals(0f, leaving.target, 0f)
            assertTrue(leaving.running); assertEquals(0, leaving.tokens); assertFalse(leaving.current)
            assertFalse("Queued zero-to-zero exit is still live paint work", leaving.resting)
        }
    }

    @Test fun queuedPressAndReleasedPlatformRippleCannotMasqueradeAsInactiveRest() = indicationCase { view, indication ->
        indication.press(24f, 24f)
        val pending = fullscreenIndicationPaint(indication)
        assertEquals(1, pending.pendingPresses); assertFalse(pending.platformRipple); assertFalse(pending.resting)
        indication.onMeasured(48, 48, view.resources.displayMetrics.density)
        indication.release()
        val released = fullscreenIndicationPaint(indication)
        assertFalse(view.isPressed || view.isFocused || view.isHovered)
        assertEquals(0f, released.alpha, 0f); assertFalse(released.running)
        assertEquals(0, released.pendingPresses); assertTrue(released.platformRipple)
        assertFalse("Release/zero alpha cannot prove platform ripple completion", released.resting)
    }
}
