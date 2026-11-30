package app.smallthingz.alldoc.ui

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.graphics.Canvas
import app.smallthingz.alldoc.state.RecentDismissal
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette

/** Retains model receipts until the user acts or the accessible timeout expires. */
internal class NativeReaderNotices(private val host: FrameLayout, private val model: ReaderModel) {
    private val context = host.context
    private var current: Any? = null
    private var bar: NativeReaderNoticeBar? = null
    private var expire: Runnable? = null

    fun bind(active: Boolean) {
        if (!active) { clearView(); return }
        val message = model.notice
        val export = model.exportResult
        val undo = model.recentUndo?.takeUnless { it.hash in model.recentDismissPending }
        val key: Any? = if (message != null) export ?: message else undo
        if (key == null) { clearView(); return }
        val palette = noticePalette()
        if (key == current && bar != null) {
            bar?.applyPalette(palette)
            bar?.bringToFront()
            return
        }
        clearView()
        current = key
        val action = when { export != null && message != null -> "Open"; undo != null && message == null -> "Undo"; else -> null }
        val row = NativeReaderNoticeBar(context, palette, message ?: "Removed from Recents", action)
        row.actionButton?.bind(action.orEmpty(), true, android.graphics.Color.TRANSPARENT, palette.accent, onClick = run@{
            if (!owns(key, row)) return@run
            if (export != null && message != null) model.openExportResult(export) { uri, mime ->
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("Exported file", uri) })
            } else if (undo != null && message == null) model.undoRecentDismissal(undo)
            clearView(key, row)
        })
        row.closeButton.bind("Close", true, android.graphics.Color.TRANSPARENT, palette.accent, onClick = { dismiss(key, row) })
        bar = row
        host.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(12), dp(12), dp(12), dp(12))
        })
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val timeout = if (Build.VERSION.SDK_INT >= 29) accessibility?.getRecommendedTimeoutMillis(10_000,
            AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS) ?: 10_000 else 10_000
        if (timeout < Int.MAX_VALUE) {
            expire = Runnable { dismiss(key, row) }.also { host.postDelayed(it, timeout.toLong()) }
        }
    }

    fun dispose() = clearView()

    private fun dismiss(key: Any, row: NativeReaderNoticeBar) {
        if (!owns(key, row)) return
        when (key) {
            is ReaderModel.ExportResult -> model.dismissExportResult(key)
            is String -> model.dismissNotice(key)
            is RecentDismissal -> model.dismissRecentUndo(key)
        }
        clearView(key, row)
    }

    private fun owns(key: Any, row: NativeReaderNoticeBar) = current == key && bar === row && row.parent === host

    private fun clearView(key: Any, row: NativeReaderNoticeBar) {
        if (owns(key, row)) clearView()
    }

    private fun clearView() {
        expire?.let(host::removeCallbacks)
        expire = null
        bar?.let(host::removeView)
        bar = null
        current = null
    }

    private fun noticePalette(): ControlPalette {
        val theme = NativeReaderTheme.palette(context, model.appAppearance)
        return NativeControlStyle(theme.inverseOnSurface, theme.inverseOnSurface, theme.inversePrimary,
            theme.inverseSurface, theme.inverseSurface, basePalette = NativeControlStyle(theme).palette).palette
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
}

private class NoticeMessageLabel(context: Context, var noticePalette: ControlPalette, message: String) :
    NativeText(context, noticePalette, NativeTextStyle(sizeSp = 14f, lineHeightSp = 20f, letterSpacingSp = .25f)) {
    init {
        text = message
        minHeight = context.readerDp(48)
        gravity = Gravity.CENTER_VERTICAL
    }

    fun bindInk(surface: View) = AllDocAppearance.bindSurfaceLabel(this, surface as NativeSurface, noticePalette)
}

private class NativeReaderNoticeBar(
    context: Context,
    palette: ControlPalette,
    message: String,
    action: String?,
    private val label: NoticeMessageLabel = NoticeMessageLabel(context, palette, message),
) : NativeSurface(context, noticeSurface(palette), onPaintedSurfaceChanged = label::bindInk) {
    init { AllDocAppearance.bindSurface(this, palette, noticeSurface(palette)) }
    val actionButton = action?.let { button(it, palette) }
    val closeButton = button("Close", palette)
    private val actions = LinearLayout(context).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        actionButton?.let(::addView)
        addView(closeButton)
    }
    private val messageScroll = NativeScrollIndicatorScrollView(context).apply {
        addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    private val actionScroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(actions, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    private val body = object : ViewGroup(context) {
        private var below = false

        init {
            setPaddingRelative(context.readerDp(16), 0, context.readerDp(8), 0)
            addView(messageScroll, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(actionScroll, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthBounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
            val heightBounded = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED
            val heightLimit = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
            var actionWidth = 0
            for (index in 0 until actions.childCount) {
                val child = actions.getChildAt(index)
                child.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                actionWidth += child.measuredWidth + if (index > 0) context.readerDp(4) else 0
            }
            if (!widthBounded) messageScroll.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val gap = context.readerDp(8)
            val available = if (widthBounded)
                (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            else messageScroll.measuredWidth + actionWidth + gap
            below = widthBounded && actionWidth + gap + context.readerDp(112) > available
            val stacked = widthBounded && actionWidth > available
            actions.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            for (index in 0 until actions.childCount) {
                arrange(actions.getChildAt(index), if (stacked) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT,
                    start = if (!stacked && index > 0) context.readerDp(4) else 0,
                    top = if (stacked && index > 0) context.readerDp(4) else 0)
            }
            val actionParams = actions.layoutParams as FrameLayout.LayoutParams
            val actionContentWidth = if (stacked) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
            if (actionParams.width != actionContentWidth) {
                actionParams.width = actionContentWidth
                actions.layoutParams = actionParams
            }
            actions.measure(MeasureSpec.makeMeasureSpec(available, if (stacked) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            var minimumActionViewport = context.readerDp(48)
            for (index in 0 until actions.childCount)
                minimumActionViewport = maxOf(minimumActionViewport, actions.getChildAt(index).measuredHeight)
            // Both regions remain scrollable when a large-font notice exceeds a short viewport.
            val actionHeightLimit = if (!below) heightLimit else if (heightLimit > minimumActionViewport)
                heightLimit - minOf(context.readerDp(48), heightLimit - minimumActionViewport)
            else (heightLimit + 1) / 2
            actionScroll.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST),
                heightSpec(actionHeightLimit, heightBounded))
            val messageWidth = if (below) available else (available - actionScroll.measuredWidth - gap).coerceAtLeast(0)
            val messageHeightLimit = if (below) (heightLimit - actionScroll.measuredHeight).coerceAtLeast(0) else heightLimit
            measureMessage(messageWidth, messageHeightLimit, heightBounded)
            val height = if (below) messageScroll.measuredHeight + actionScroll.measuredHeight
                else maxOf(messageScroll.measuredHeight, actionScroll.measuredHeight)
            setMeasuredDimension(resolveSize(available + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
            val contentLeft = paddingLeft
            val contentRight = width - paddingRight
            val contentHeight = height - paddingTop - paddingBottom
            val actionLeft = if (rtl) contentLeft else contentRight - actionScroll.measuredWidth
            if (below) {
                messageScroll.layout(contentLeft, paddingTop, contentRight, paddingTop + messageScroll.measuredHeight)
                val actionTop = paddingTop + messageScroll.measuredHeight
                actionScroll.layout(actionLeft, actionTop, actionLeft + actionScroll.measuredWidth,
                    actionTop + actionScroll.measuredHeight)
            } else {
                val messageLeft = if (rtl) contentLeft + actionScroll.measuredWidth + context.readerDp(8) else contentLeft
                val messageTop = paddingTop + (contentHeight - messageScroll.measuredHeight) / 2
                messageScroll.layout(messageLeft, messageTop, messageLeft + messageScroll.measuredWidth,
                    messageTop + messageScroll.measuredHeight)
                val actionTop = paddingTop + (contentHeight - actionScroll.measuredHeight) / 2
                actionScroll.layout(actionLeft, actionTop, actionLeft + actionScroll.measuredWidth,
                    actionTop + actionScroll.measuredHeight)
                if (label.lineCount == 1) {
                    val firstAction = actions.getChildAt(0)
                    val messageBaseline = messageScroll.top + label.top + label.baseline - messageScroll.scrollY
                    val actionBaseline = actions.top + firstAction.top + firstAction.baseline - actionScroll.scrollY
                    val alignedTop = (messageBaseline - actionBaseline).coerceIn(paddingTop,
                        paddingTop + (contentHeight - actionScroll.measuredHeight).coerceAtLeast(0))
                    actionScroll.offsetTopAndBottom(alignedTop - actionScroll.top)
                }
            }
        }

        private fun measureMessage(width: Int, height: Int, bounded: Boolean) {
            val widthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
            val heightSpec = heightSpec(height, bounded)
            messageScroll.measure(widthSpec, heightSpec)
            val multiline = label.lineCount > 1
            val minimum = context.readerDp(if (multiline) 68 else 48)
            val firstBaseline = label.layout?.getLineBaseline(0) ?: -label.paint.fontMetricsInt.ascent
            val top = if (multiline) (context.readerDp(30) - firstBaseline).coerceAtLeast(0) else context.readerDp(6)
            val bottom = context.readerDp(6)
            val gravity = if (multiline) Gravity.TOP else Gravity.CENTER_VERTICAL
            if (label.minHeight != minimum || label.paddingTop != top || label.paddingBottom != bottom || label.gravity != gravity) {
                label.minHeight = minimum
                label.gravity = gravity
                label.setPadding(0, top, 0, bottom)
                messageScroll.measure(widthSpec, heightSpec)
            }
        }

        private fun heightSpec(limit: Int, bounded: Boolean) =
            MeasureSpec.makeMeasureSpec(if (bounded) limit.coerceAtLeast(0) else 0,
                if (bounded) MeasureSpec.AT_MOST else MeasureSpec.UNSPECIFIED)

        private fun arrange(view: View, width: Int, start: Int = 0, top: Int = 0) {
            val previous = view.layoutParams as? LinearLayout.LayoutParams
            if (previous != null && previous.width == width && previous.height == LayoutParams.WRAP_CONTENT &&
                previous.marginStart == start && previous.topMargin == top) return
            view.layoutParams = LinearLayout.LayoutParams(width, LayoutParams.WRAP_CONTENT).apply {
                marginStart = start
                topMargin = top
            }
        }
    }

    init {
        messageScroll.bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
        messageScroll.bindIndicatorUnderlay(paintedTextSurface)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(body, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val maximum = context.readerDp(624)
        val width = if (mode == MeasureSpec.UNSPECIFIED) maximum else minOf(MeasureSpec.getSize(widthMeasureSpec), maximum)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, if (mode == MeasureSpec.UNSPECIFIED) MeasureSpec.AT_MOST else mode),
            heightMeasureSpec)
    }

    override fun dispatchDraw(canvas: Canvas) {
        // Read this retained surface's sampled paint before its message child draws.
        messageScroll.bindIndicatorUnderlay(paintedTextSurface)
        super.dispatchDraw(canvas)
    }

    fun applyPalette(palette: ControlPalette) {
        label.noticePalette = palette
        messageScroll.bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
        AllDocAppearance.bindSurface(this, palette, noticeSurface(palette))
        messageScroll.bindIndicatorUnderlay(paintedTextSurface)
        label.applyPalette(palette)
        label.bindInk(this)
        val actionPalette = palette.copy(content = palette.accent)
        actionButton?.bindReaderAction(actionPalette)
        closeButton.bindReaderAction(actionPalette)
    }

    private fun button(label: String, palette: ControlPalette) = readerAction(context, label,
        palette.copy(content = palette.accent), style = NativeMaterialButtonStyle(12, radiusDp = 20f)) {}

}

private fun noticeSurface(palette: ControlPalette) = NativeSurfaceStyle(
    fillColor = palette.surface, cornerRadiusDp = 4f, elevationDp = 6f,
)
