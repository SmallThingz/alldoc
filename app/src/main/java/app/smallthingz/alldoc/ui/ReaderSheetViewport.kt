package app.smallthingz.alldoc.ui

import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Space
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import smallthingz.ui.alldoc.AllDocReaderSheet
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.geometry.Size
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.scroll.NativeVerticalPhaseBinding
import smallthingz.ui.scroll.NativeVerticalScrollAccessibilityBinding
import kotlin.math.roundToInt

/** Caps reader sheet content while the official sheet retains its Window and gesture handling. */
internal fun NativeActionSheet.installReaderViewport(anchor: View, body: View,
    bodyHits: List<NativeViewPointerHitLayout>): AutoCloseable {
    val environment = contentContext
    val sheetWindow = window
    val context = body.context
    val viewport = AllDocReaderSheet.viewport(context, environment)
    val configuration = ViewConfiguration.get(context)
    val input = NativeVerticalPhaseBinding(viewport, { configuration.scaledTouchSlop.toFloat() },
        { configuration.scaledMaximumFlingVelocity.toFloat() }, environment.interestedParent)
    val sourceNode = { environment.accessibility.sourceNode(viewport) }
    viewport.sourceAccessibilityNode = sourceNode
    val accessibility = NativeVerticalScrollAccessibilityBinding(viewport, environment.scrollEvents) { sourceNode().present }
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    val boundedBody = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = MeasureSpec.getSize(heightMeasureSpec)
            val windowHeight = sheetWindow?.attributes?.height?.takeIf { it > 0 } ?: anchor.rootView.height
            val ime = ViewCompat.getRootWindowInsets(environment.inputRoot)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val availableWindow = (windowHeight - ime).coerceAtLeast(available)
            // The sheet already deducts safe insets.
            val limit = (available - (availableWindow * .12f).roundToInt())
                .coerceAtLeast(minOf(dp(48), available))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }.apply {
        addView(viewport, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    viewport.setContent(body)
    val viewportHit = environment.hit(viewport, input.nodes, children = { bodyHits }, minimumTouchTarget = Size.Zero,
        clip = { it.x >= 0f && it.x < viewport.width && it.y >= 0f && it.y < viewport.height })
    val release = AutoCloseable {
        try { input.close() } finally {
            try { accessibility.close() } finally { viewport.sourceAccessibilityNode = null }
        }
    }
    try {
        setContent(boundedBody, Space(context), listOf(viewportHit))
    } catch (failure: Throwable) {
        try { release.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
        throw failure
    }
    return release
}
