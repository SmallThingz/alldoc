package app.smallthingz.alldoc.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.FrameLayout
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign
import androidx.core.graphics.ColorUtils
import app.smallthingz.alldoc.R
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.common.NativeSurfaceInputAdmission
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import java.lang.ref.WeakReference

/** An owned, wrapping selection surface, bounded by the visible reading pane. */
internal class NativePageSelectionActions(
    private val view: View,
    private val allowed: () -> Boolean,
    private val onCopy: () -> Unit,
    private val onSelectAll: () -> Unit,
    private val onClear: () -> Unit,
    // The reading host supplies app chrome colors independently of the document's paper.
    private val palette: () -> NativeReaderPalette? = { null },
    private val restoreReadingFocus: (() -> Unit) -> Unit = { restore -> restore() },
    private val refreshAfterLayout: (() -> Unit)? = null,
) : AutoCloseable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingShow: Runnable? = null
    private var layer: FrameLayout? = null
    private var panel: NativeSurface? = null
    private var choices: NativeChoiceFlow? = null
    private var scroll: NativeScrollIndicatorScrollView? = null
    private var copyButton: NativeMaterialButtonView? = null
    private var buttons = emptyList<View>()
    private val bounds = Rect()
    private val handleBounds = Rect()
    private var insets = ReaderSelectionToolbarInsets()
    private var canSelectAll = false
    private var generation = 0L
    private var requestRevision = 0L
    private var closed = false
    private var style: NativeControlStyle? = null
    private var keyWindow: Window? = null
    private var previousCallback: Window.Callback? = null
    private var keyCallback: Window.Callback? = null
    private var keyCode = KeyEvent.KEYCODE_UNKNOWN
    private var previousFocus: WeakReference<View>? = null
    private var observer: ViewTreeObserver? = null
    private var measuredWidthLimit = -1
    private var measuredHeightLimit = -1
    private val placement = ViewTreeObserver.OnPreDrawListener { place(); true }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = hide()
    }

    fun show(
        anchor: Rect,
        selectAll: Boolean,
        insets: ReaderSelectionToolbarInsets = ReaderSelectionToolbarInsets(),
        paper: Int? = null,
        handleExclusion: Rect? = null,
    ) {
        cancelPendingShow()
        if (closed || !view.isAttachedToWindow) return
        val request = ++requestRevision
        val host = if (layer == null) selectionHost() ?: return else null
        if (host?.isInLayout == true) {
            val requestedAnchor = Rect(anchor)
            val requestedExclusion = handleExclusion?.let { Rect(it) }
            val showAfterLayout = Runnable {
                if (requestRevision != request) return@Runnable
                cancelPendingShow()
                if (closed || !view.isAttachedToWindow || !allowed() || selectionHost() !== host) return@Runnable
                if (refreshAfterLayout != null) refreshAfterLayout()
                else show(requestedAnchor, selectAll, insets, paper, requestedExclusion)
            }
            pendingShow = showAfterLayout
            view.addOnAttachStateChangeListener(attachment)
            mainHandler.post(showAfterLayout)
            return
        }
        bounds.set(anchor)
        if (handleExclusion == null) handleBounds.setEmpty() else handleBounds.set(handleExclusion)
        this.insets = insets
        canSelectAll = selectAll
        if (host != null && !attach(host)) return
        if (requestRevision != request) return
        val shownButtons = buttons
        if (!selectAll && shownButtons[1].hasFocus()) shownButtons[0].requestFocusFromTouch()
        if (requestRevision != request) return
        shownButtons[1].visibility = if (selectAll) View.VISIBLE else View.GONE
        val enabled = allowed()
        shownButtons.forEach {
            if (requestRevision != request) return
            it.isEnabled = enabled
        }
        if (requestRevision != request) return
        applyStyle(paper)
        if (requestRevision == request) place()
    }

    private fun selectionHost(): ViewGroup? =
        view.rootView.findViewById<ViewGroup>(android.R.id.content) ?: (view.parent as? FrameLayout)

    private fun cancelPendingShow() {
        val pending = pendingShow ?: return
        pendingShow = null
        mainHandler.removeCallbacks(pending)
        view.removeOnAttachStateChangeListener(attachment)
    }

    private fun attach(host: ViewGroup): Boolean {
        val owner = ++generation
        val overlay = object : FrameLayout(view.context), NativeSurfaceInputAdmission {
            override fun admitsSurfaceInput(descendant: View): Boolean =
                !closed && owner == generation && layer === this && isShown &&
                    view.isAttachedToWindow && view.isShown && allowed()
        }.apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            clipChildren = true
            clipToPadding = true
        }
        val flow = NativeChoiceFlow(view.context)
        val scroller = NativeScrollIndicatorScrollView(view.context).apply {
            isFillViewport = false
            isHorizontalScrollBarEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(flow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val toolbar = NativeSurface(view.context, NativeSurfaceStyle(
            fillColor = Color.TRANSPARENT, cornerRadiusDp = 12f, elevationDp = 4f,
        ), onPaintedSurfaceChanged = { surface ->
            scroller.bindIndicatorUnderlay((surface as NativeSurface).paintedTextSurface)
        }).apply {
            accessibilityPaneTitle = "Text selection actions"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        fun button(label: String, action: () -> Unit,
            available: () -> Boolean = { true }): NativeChip =
            NativeChip(view.context, nativeSystemControlPalette(view.context), actionStyle(),
                NativeChoiceSemantics.BUTTON).apply {
                bindButton(label)
                contentDescription = label
                onActivationRequest = {
                    if (closed || owner != generation || layer !== overlay || !isShown ||
                        !view.isAttachedToWindow || !view.isShown || !allowed() || !available()) false
                    else { action(); true }
                }
            }
        // One shared button owns its accent fill, grain and contrast throughout palette motion.
        // The common ancestor admission also rejects a retained action after ownership changes.
        val copy = readerAction(view.context, "Copy", nativeSystemControlPalette(view.context),
            primary = true, style = NativeMaterialButtonStyle(horizontalPaddingDp = 8,
                minimumWidthDp = 48, minimumHeightDp = 48, radiusDp = 12f)) {
            if (overlay.admitsSurfaceInput(overlay)) onCopy()
        }
        copyButton = copy
        buttons = listOf(copy, button("Select all", onSelectAll) { canSelectAll },
            button("Clear", { hide(clear = true) }))
        flow.addView(copy)
        flow.addView(buttons[1])
        flow.addView(buttons[2])
        overlay.addView(toolbar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layer = overlay
        panel = toolbar
        choices = flow
        scroll = scroller
        measuredWidthLimit = -1
        measuredHeightLimit = -1
        style = null
        host.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // A hierarchy callback can retire or replace the just-published overlay.
        if (layer !== overlay || generation != owner) return false
        if (overlay.parent !== host || !view.isAttachedToWindow || selectionHost() !== host) {
            hide()
            return false
        }
        observer = view.viewTreeObserver.also { it.addOnPreDrawListener(placement) }
        view.addOnAttachStateChangeListener(attachment)
        installKeyboardHandler()
        return true
    }

    private fun applyStyle(paper: Int?) {
        val next = palette()?.let(::NativeControlStyle) ?: paperStyle(paper)
        copyButton?.bindReaderAction(next.palette, primary = true)
        scroll?.bindIndicator(next.palette, ReverbDesign.appearance.scrollIndicator)
        if (style == next) return
        style = next
        panel?.let { AllDocAppearance.bindSurface(it, next.palette,
            NativeSurfaceStyle(fillColor = next.raised, cornerRadiusDp = 12f,
                outlineColor = next.palette.outline, elevationDp = 4f))
            scroll?.bindIndicatorUnderlay(it.paintedTextSurface)
        }
        (buttons[1] as NativeChip).applyPalette(next.palette)
        (buttons[2] as NativeChip).applyPalette(next.palette)
    }

    private fun paperStyle(paper: Int?): NativeControlStyle {
        val attributes = view.context.obtainStyledAttributes(R.styleable.NativePageSelectionColors)
        return try {
            val background = ColorUtils.setAlphaComponent(paper ?: attributes.getColor(R.styleable.NativePageSelectionColors_android_colorBackground, Color.WHITE), 255)
            val preferred = ColorUtils.setAlphaComponent(attributes.getColor(R.styleable.NativePageSelectionColors_android_textColorPrimary, Color.BLACK), 255)
            val foreground = if (ColorUtils.calculateContrast(preferred, background) >= 4.5) preferred
                else if (ColorUtils.calculateContrast(Color.BLACK, background) > ColorUtils.calculateContrast(Color.WHITE, background)) Color.BLACK else Color.WHITE
            val accent = ColorUtils.setAlphaComponent(attributes.getColor(R.styleable.NativePageSelectionColors_android_colorAccent, foreground), 255).let {
                if (ColorUtils.calculateContrast(it, background) >= 3.0) it else foreground
            }
            NativeControlStyle(foreground, ColorUtils.blendARGB(foreground, background, .28f), accent,
                background, ColorUtils.blendARGB(background, foreground, .06f))
        } finally { attributes.recycle() }
    }

    private fun actionStyle() = NativeChoiceStyle(
        radiusDp = 12f,
        outlined = false,
        horizontalPaddingDp = 8f,
        verticalPaddingDp = 8f,
        normalTextRole = NativeTextRole.CONTENT,
        textStyle = NativeTextStyle(sizeSp = 14f, weight = 500),
    )

    private fun place() {
        val overlay = layer ?: return
        val toolbar = panel ?: return
        val flow = choices ?: return
        val visible = Rect()
        if (!view.isAttachedToWindow || !view.isShown || !view.getLocalVisibleRect(visible)) {
            toolbar.visibility = View.INVISIBLE
            return
        }
        val origin = IntArray(2).also(view::getLocationOnScreen)
        visible.offset(origin[0], origin[1])
        val viewport = Rect(origin[0] + insets.left.coerceIn(0, view.width), origin[1] + insets.top.coerceIn(0, view.height),
            origin[0] + view.width - insets.right.coerceIn(0, view.width), origin[1] + view.height - insets.bottom.coerceIn(0, view.height))
        val hostVisible = Rect()
        val overlayOrigin = IntArray(2).also(overlay::getLocationOnScreen)
        if (!viewport.intersect(visible) || !overlay.getLocalVisibleRect(hostVisible)) {
            toolbar.visibility = View.INVISIBLE
            return
        }
        hostVisible.offset(overlayOrigin[0], overlayOrigin[1])
        if (!viewport.intersect(hostVisible)) { toolbar.visibility = View.INVISIBLE; return }
        val gap = view.context.readerDp(8)
        val minimum = view.context.readerDp(48)
        viewport.inset(minOf(gap, ((viewport.width() - minimum) / 2).coerceAtLeast(0)),
            minOf(gap, ((viewport.height() - minimum) / 2).coerceAtLeast(0)))
        if (viewport.isEmpty) { toolbar.visibility = View.INVISIBLE; return }
        val anchor = Rect(bounds).apply { offset(origin[0], origin[1]) }
        val exclusion = Rect(bounds).apply {
            union(handleBounds)
            offset(origin[0], origin[1])
        }
        val above = (exclusion.top - gap).coerceIn(viewport.top, viewport.bottom)
        val below = (exclusion.bottom + gap).coerceIn(viewport.top, viewport.bottom)
        val clearHeight = maxOf(above - viewport.top, viewport.bottom - below)
        val widthLimit = viewport.width()
        // Wrap at the available width. If neither side fits the full toolbar, its existing
        // scroller can retain a full touch target on the larger clear side.
        val heightLimit = if (!handleBounds.isEmpty && clearHeight >= minimum) clearHeight else viewport.height()
        val heightNeedsMeasure = heightLimit != measuredHeightLimit &&
            (toolbar.measuredHeight >= measuredHeightLimit || toolbar.measuredHeight > heightLimit)
        if (widthLimit != measuredWidthLimit || heightNeedsMeasure || toolbar.isLayoutRequested || flow.isLayoutRequested) {
            toolbar.measure(View.MeasureSpec.makeMeasureSpec(widthLimit, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(heightLimit, View.MeasureSpec.AT_MOST))
            measuredWidthLimit = widthLimit
            measuredHeightLimit = heightLimit
            toolbar.layoutParams.let { params ->
                if (params.width != toolbar.measuredWidth || params.height != toolbar.measuredHeight) {
                    params.width = toolbar.measuredWidth
                    params.height = toolbar.measuredHeight
                    toolbar.layoutParams = params
                }
            }
        }
        val width = toolbar.measuredWidth.coerceAtMost(widthLimit)
        val height = toolbar.measuredHeight.coerceAtMost(heightLimit)
        val x = (anchor.centerX() - width / 2).coerceIn(viewport.left, viewport.right - width)
        val y = when {
            above - height >= viewport.top -> above - height
            below + height <= viewport.bottom -> below
            handleBounds.isEmpty -> anchor.centerY() - height / 2
            above - viewport.top >= viewport.bottom - below -> viewport.top
            else -> viewport.bottom - height
        }.coerceIn(viewport.top, viewport.bottom - height)
        toolbar.translationX = (x - overlayOrigin[0] - toolbar.left).toFloat()
        toolbar.translationY = (y - overlayOrigin[1] - toolbar.top).toFloat()
        toolbar.visibility = View.VISIBLE
    }

    private fun installKeyboardHandler() {
        if (keyCallback != null) return
        val window = view.context.activity()?.window ?: return
        val previous = window.callback
        val callback = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = handleKey(event) || previous.dispatchKeyEvent(event)
            override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean = handleKey(event) || previous.dispatchKeyShortcutEvent(event)
        }
        keyWindow = window
        previousCallback = previous
        keyCallback = callback
        window.callback = callback
    }

    private fun handleKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            if (keyCode != KeyEvent.KEYCODE_UNKNOWN && event.keyCode == keyCode) {
                keyCode = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        keyCode = KeyEvent.KEYCODE_UNKNOWN
        val toolbar = panel
        if (closed || layer == null || !view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus() || !allowed() ||
            toolbar == null || !toolbar.isShown || toolbar.width <= 0 || toolbar.height <= 0 ||
            !toolbar.getLocalVisibleRect(Rect()) || event.isAltPressed) return false
        val focused = view.rootView.findFocus()
        var ancestor = focused
        while (ancestor != null && ancestor !== view && ancestor !== toolbar) ancestor = ancestor.parent as? View
        if (focused != null && ancestor == null) return false
        val command = event.isCtrlPressed || event.isMetaPressed
        if (!command && event.keyCode == KeyEvent.KEYCODE_TAB) {
            val targets = buttons.filter { it.visibility == View.VISIBLE && it.isEnabled }
            if (targets.isEmpty()) return false
            val current = targets.indexOfFirst { it.hasFocus() }
            if (current < 0) {
                if (focused != null && ancestor !== view) return false
                previousFocus = focused?.let(::WeakReference)
            }
            val next = if (current < 0) (if (event.isShiftPressed) targets.lastIndex else 0)
                else current + if (event.isShiftPressed) -1 else 1
            // Selection actions are not modal: native focus traversal leaves either end.
            if (next !in targets.indices) return false
            targets[next].requestFocusFromTouch()
            keyCode = event.keyCode
            return true
        }
        if (event.isShiftPressed) return false
        val action = when {
            event.isNativeSelectionCopyChord() -> onCopy
            command && event.keyCode == KeyEvent.KEYCODE_A && canSelectAll -> onSelectAll
            !command && event.keyCode == KeyEvent.KEYCODE_ESCAPE -> { { hide(clear = true) } }
            else -> return false
        }
        if (event.repeatCount == 0) action()
        keyCode = event.keyCode
        return true
    }

    private fun removeKeyboardHandler() {
        val window = keyWindow
        if (window != null && window.callback === keyCallback) window.callback = previousCallback
        keyWindow = null
        previousCallback = null
        keyCallback = null
        keyCode = KeyEvent.KEYCODE_UNKNOWN
    }

    fun hide(clear: Boolean = false) {
        cancelPendingShow()
        val request = ++requestRevision
        val current = layer
        val retiredButtons = buttons
        val focusRoot = view.rootView.takeIf {
            current?.hasFocus() == true && view.isAttachedToWindow && view.hasWindowFocus() && allowed()
        }
        val focusWindow = view.windowToken
        val priorFocus = previousFocus?.get()
        previousFocus = null
        layer = null
        panel = null
        choices = null
        scroll = null
        copyButton = null
        buttons = emptyList()
        style = null
        val retiredGeneration = ++generation
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(placement)
        observer = null
        view.removeOnAttachStateChangeListener(attachment)
        removeKeyboardHandler()
        fun ownsFocusReturn(): Boolean {
            if (focusRoot == null || requestRevision != request || generation != retiredGeneration || layer != null ||
                !view.isAttachedToWindow || !view.isShown || !view.isEnabled || !view.hasWindowFocus() ||
                view.rootView !== focusRoot || view.windowToken !== focusWindow || !allowed()) return false
            // A visibility or hierarchy callback may already have transferred focus.
            var focused = focusRoot.findFocus() ?: return true
            while (focused !== current) focused = focused.parent as? View ?: return false
            return true
        }
        fun removeAndRestoreFocus() {
            val host = current?.parent as? ViewGroup
            if (current != null && host != null) {
                if (host.isInLayout) {
                    // The host may be laying out the reader against a captured child count.
                    // Retire input and drawing now, then remove only this old overlay.
                    current.visibility = View.INVISIBLE
                    mainHandler.post {
                        if (current.parent === host) host.removeView(current)
                    }
                } else host.removeView(current)
            }
            if (ownsFocusReturn()) {
                val previous = priorFocus?.takeIf { it.isAttachedToWindow && it.isShown && it.isEnabled &&
                    it.rootView === focusRoot && it.windowToken === focusWindow }
                if (previous?.requestFocusFromTouch() != true && ownsFocusReturn()) view.requestFocusFromTouch()
            }
        }
        if (focusRoot != null) restoreReadingFocus(::removeAndRestoreFocus) else removeAndRestoreFocus()
        retiredButtons.forEach { (it as AutoCloseable).close() }
        if (clear && !closed && requestRevision == request) onClear()
    }

    override fun close() {
        if (closed) return
        closed = true
        hide()
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext !== this) baseContext.activity() else null
    else -> null
}
