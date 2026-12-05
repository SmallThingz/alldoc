package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocEditableFields

import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocMenuIcons
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable

import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMenuAction
import smallthingz.ui.components.NativeModalWindowRuntime
import smallthingz.ui.components.NativePopupMenu
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.interaction.view.isNativeClickActivationKey
import smallthingz.ui.scroll.NativeVerticalScrollState
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.text.font.createFontFamilyResolver
import smallthingz.ui.unit.Density

/** Stable editor and controls for either page or text search. Search itself belongs to the reader. */
internal class NativeReaderFindBar(context: Context) : smallthingz.ui.scroll.NativeScrollIndicatorScrollView(context) {
    private var active = false
    private var updating = false
    private var allowed: () -> Boolean = { true }
    private var changed: (String) -> Unit = {}
    private var step: (Int) -> Unit = {}
    private var close: () -> Unit = {}
    private var fallback: () -> Unit = {}
    private var showDetails: (View) -> Unit = {}
    private var boundFailure: String? = null
    private var detailsAvailable = false
    private var generation = 0L
    private var boundQuery = ""
    private class SearchOptions(val popup: NativePopupMenu<Int>, val finish: () -> Unit)

    private var searchOptions: SearchOptions? = null
    internal val currentOptionsMenu: NativePopupMenu<Int>? get() = searchOptions?.popup
    private val initialTheme = NativeReaderTheme.palette(context, AppTheme.SYSTEM)
    private val initialPalette = NativeControlStyle(initialTheme).palette
    private var menuScheme = initialTheme.colorScheme
    private var menuPalette = initialPalette
    private val field = FrameLayout(context)
    private val editor = NativeTextField(context, initialPalette.copy(raised = initialPalette.surface),
        NativeTextFieldStyle(radiusDp = 4f, minHeightDp = 56f, horizontalPaddingDp = 16f,
            verticalPaddingDp = 16f, textStyle = NativeTextStyle(16f, 24f))).apply {
        AllDocEditableFields.enable(this)
        hint = "Find in document"
        contentDescription = "Find in document"
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
    }
    private val count = statusText(11f).apply {
        gravity = Gravity.CENTER
        maxWidth = dp(80)
        setPaddingRelative(dp(8), 0, dp(8), 0)
    }
    private val stackedCount = statusText(12f).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    private val statusLabels = listOf(count, stackedCount)
    private val previous = action("Previous match", R.drawable.ic_reader_expand_less) {}
    private val next = action("Next match", R.drawable.ic_reader_expand_more) {}
    private val options = action("Search options", R.drawable.ic_reader_more_vert) { showOptions() }
    private val retry = action("Retry search", R.drawable.ic_reader_refresh) {}
    private val dismiss = action("Close search", R.drawable.ic_reader_close) { hideKeyboard(); close() }
    private val matchActions = listOf(previous, next, options, retry)
    private var stacked = false
    private var fieldRowHeight = 0
    private var separateActionRow = false
    private var matchRowHeight = 0

    init {
        val rows = Rows(context)
        addView(rows, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        field.addView(editor, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        field.addView(count, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL))
        rows.addView(field)
        rows.addView(stackedCount)
        matchActions.forEach { rows.addView(it) }
        rows.addView(dismiss)
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(value: Editable?) {
                if (updating) return
                val capped = value?.toString().orEmpty().takeScalarSafe(128)
                if (value?.toString() != capped) {
                    updating = true
                    editor.setText(capped)
                    editor.setSelection(capped.length)
                    updating = false
                }
                if (active && allowed()) {
                    if (boundQuery != capped) { boundQuery = capped; generation++ }
                    changed(capped)
                }
            }
        })
        editor.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                if ((event == null || event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) &&
                    active && allowed() && next.isEnabled) step(1)
                true
            } else false
        }
    }

    fun bind(query: String, resultCount: String, enabled: Boolean, unavailable: Boolean,
        textFallbackAvailable: Boolean, retryAvailable: Boolean, active: Boolean,
        inputAllowed: () -> Boolean, onQuery: (String) -> Unit, onStep: (Int) -> Unit,
        onClose: () -> Unit, onFallbackOrRetry: () -> Unit, failureDetails: String? = null,
        onDetails: (View) -> Unit = {}) {
        val hasDetails = unavailable && failureDetails != null
        if (boundQuery != query || this.active != active || boundFailure != failureDetails || detailsAvailable != hasDetails) {
            generation++
            searchOptions?.finish?.invoke()
        }
        boundQuery = query
        boundFailure = failureDetails
        detailsAvailable = hasDetails
        this.active = active
        allowed = inputAllowed
        changed = onQuery
        step = onStep
        close = onClose
        fallback = onFallbackOrRetry
        showDetails = onDetails
        if (editor.text.toString() != query) {
            updating = true
            editor.setText(query)
            editor.setSelection(query.length)
            updating = false
        }
        editor.isEnabled = active
        val detailsAction = captureFailureDetails()
        val detailsEnabled = active && hasDetails
        statusLabels.forEach { status ->
            status.text = resultCount
            if (status.isClickable != detailsEnabled) {
                if (detailsEnabled) AllDocAppearance.bindTextActionFeedback(status, menuPalette)
                else status.foreground = null
            }
            status.setOnClickListener(if (detailsEnabled) View.OnClickListener { detailsAction() } else null)
            status.isClickable = detailsEnabled
            status.isFocusable = detailsEnabled
            status.isEnabled = !hasDetails || active
            status.isSingleLine = !hasDetails
            status.ellipsize = if (hasDetails) null else TextUtils.TruncateAt.END
            status.contentDescription = if (hasDetails) "Search failure details" else null
            status.tooltipText = if (hasDetails) "Search failure details" else resultCount
        }
        applyStatusPalette()
        previous.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
        next.visibility = previous.visibility
        options.visibility = if (textFallbackAvailable) View.VISIBLE else View.GONE
        if (!textFallbackAvailable) searchOptions?.finish?.invoke()
        retry.visibility = if (unavailable && !textFallbackAvailable) View.VISIBLE else View.GONE
        val retryLabel = if (retryAvailable) "Retry search" else "Search text instead"
        if (retry.contentDescription != retryLabel) {
            retry.setLeadingIcon(context.getDrawable(if (retryAvailable) R.drawable.ic_reader_refresh
                else R.drawable.ic_reader_description)?.mutate())
            retry.contentDescription = retryLabel
            retry.tooltipText = retryLabel
        }
        bindAction(previous, active && enabled, captureStep(-1))
        bindAction(next, active && enabled, captureStep(1))
        bindAction(retry, active, captureFallback())
        options.bindReaderAction(menuPalette, enabled = active)
        dismiss.bindReaderAction(menuPalette, enabled = active)
    }

    private inner class Rows(context: Context) : LinearLayout(context) {
        init { orientation = VERTICAL }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) dp(560)
                else MeasureSpec.getSize(widthMeasureSpec)
            val visibleActions = matchActions.filter { it.visibility != View.GONE }
            val extraActions = listOf(options, retry).count { it.visibility != View.GONE }
            val hasQuery = boundQuery.isNotEmpty()
            stacked = hasQuery && width < dp((320f * resources.configuration.fontScale.coerceAtLeast(1f)).toInt()) + extraActions * dp(48)
            count.visibility = if (hasQuery && !stacked) View.VISIBLE else View.GONE
            stackedCount.visibility = if (hasQuery && stacked) View.VISIBLE else View.GONE
            val exactAction = MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY)
            (visibleActions + dismiss).forEach { it.measure(exactAction, exactAction) }
            val trailing = if (count.visibility == View.VISIBLE) {
                count.measure(MeasureSpec.makeMeasureSpec(dp(80), MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                count.measuredWidth
            } else 0
            // The editor and its input connection never move between parents when the bar wraps.
            editor.setPaddingRelative(dp(16), dp(16), if (trailing > 0) trailing else dp(16), dp(16))
            val fieldWidth = (width - dp(8) - dp(48) - if (stacked) 0 else visibleActions.size * dp(48)).coerceAtLeast(0)
            field.measure(MeasureSpec.makeMeasureSpec(fieldWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            fieldRowHeight = maxOf(dp(48), field.measuredHeight)
            val actionWidth = visibleActions.sumOf { it.measuredWidth }
            separateActionRow = stacked && detailsAvailable && width - dp(16) - actionWidth < dp(48)
            matchRowHeight = 0
            if (stacked) {
                stackedCount.measure(MeasureSpec.makeMeasureSpec((width - dp(16) - (if (separateActionRow) 0 else actionWidth)).coerceAtLeast(0), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                matchRowHeight = maxOf(dp(48), stackedCount.measuredHeight)
            }
            setMeasuredDimension(resolveSize(width, widthMeasureSpec),
                resolveSize(fieldRowHeight + matchRowHeight + (if (separateActionRow) dp(48) else 0), heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            fun place(view: View, start: Int, rowTop: Int, rowHeight: Int) {
                val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width - start - view.measuredWidth else start
                val y = rowTop + (rowHeight - view.measuredHeight) / 2
                view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
            }
            place(field, dp(8), 0, fieldRowHeight)
            place(dismiss, width - dismiss.measuredWidth, 0, fieldRowHeight)
            val visibleActions = matchActions.filter { it.visibility != View.GONE }
            var start = if (stacked) width - visibleActions.sumOf { it.measuredWidth } else dp(8) + field.measuredWidth
            visibleActions.forEach { action ->
                when {
                    separateActionRow -> place(action, start, fieldRowHeight + matchRowHeight, dp(48))
                    stacked -> place(action, start, fieldRowHeight, matchRowHeight)
                    else -> place(action, start, 0, fieldRowHeight)
                }
                start += action.measuredWidth
            }
            if (stacked) place(stackedCount, dp(16), fieldRowHeight, matchRowHeight)
        }
    }

    fun requestSearchFocus(): Boolean {
        if (!active || !allowed() || !editor.requestFocus()) return false
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        return true
    }
    fun setSearchLabel(text: String) { editor.hint = text; editor.contentDescription = text }

    internal fun captureStep(delta: Int): () -> Unit {
        val token = generation
        return { if (token == generation && active && allowed() && next.isEnabled) step(delta) }
    }
    internal fun captureFallback(): () -> Unit {
        val token = generation
        return { if (token == generation && active && allowed() && (options.visibility == View.VISIBLE || retry.visibility == View.VISIBLE)) fallback() }
    }
    internal fun captureFailureDetails(): () -> Unit {
        val token = generation
        return {
            val opener = if (stacked) stackedCount else count
            if (token == generation && active && allowed() && detailsAvailable && opener.visibility == View.VISIBLE)
                showDetails(opener)
        }
    }
    private fun showOptions() {
        if (searchOptions != null || !options.isAttachedToWindow || !options.isShown) return
        val action = captureFallback()
        val token = generation
        val root = options.rootView
        val previousFocus = root.findFocus()
        val runtime = NativeModalWindowRuntime(context)
        val icons = AllDocMenuIcons(R.drawable.ic_reader_check) { menuScheme.pageControls }
        lateinit var popup: NativePopupMenu<Int>
        lateinit var attachment: View.OnAttachStateChangeListener
        var dismissing = false
        var keyboardFocus: View? = null
        var focusTree: ViewTreeObserver? = null
        lateinit var focusChanged: ViewTreeObserver.OnGlobalFocusChangeListener
        fun finish() {
            if (currentOptionsMenu !== popup) return
            searchOptions = null
            popup.removeOnAttachStateChangeListener(attachment)
            focusTree?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusChanged)
            keyboardFocus?.setOnKeyListener(null)
            try { popup.close() } finally { runtime.close() }
            options.post {
                if (token != generation || searchOptions != null || !active || !allowed() ||
                    !options.isAttachedToWindow || !options.isShown || !options.isEnabled ||
                    options.rootView !== root || !root.hasWindowFocus()) return@post
                val focused = root.findFocus()
                if (focused != null && focused !== previousFocus && focused !== options) return@post
                val target = previousFocus?.takeIf { it.isAttachedToWindow && it.isShown && it.isEnabled &&
                    it.isFocusable && it.rootView === root } ?: options
                target.requestFocus()
            }
        }
        fun bindKeyboardFocus(focused: View?) {
            val next = focused?.takeIf { it !== popup && it.rootView === popup.rootView && it.isClickable }
            if (keyboardFocus === next) return
            keyboardFocus?.setOnKeyListener(null)
            keyboardFocus = next
            next?.setOnKeyListener { _, key, event ->
                when {
                    !isNativeClickActivationKey(key) -> false
                    event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 -> true
                    event.action == KeyEvent.ACTION_UP && event.isCanceled -> { finish(); true }
                    else -> false
                }
            }
        }
        focusChanged = ViewTreeObserver.OnGlobalFocusChangeListener { _, next -> bindKeyboardFocus(next) }
        attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                focusTree = popup.viewTreeObserver.also { it.addOnGlobalFocusChangeListener(focusChanged) }
                bindKeyboardFocus(popup.findFocus())
            }
            override fun onViewDetachedFromWindow(view: View) = finish()
        }
        try {
            popup = NativePopupMenu(options, Density(context), ReverbDesign.appearance.typography,
                createFontFamilyResolver(context), menuScheme, NativeVerticalScrollState(),
                runtime.frames, runtime.scope, icons, recipe = ReverbDesign.appearance.modals.anchoredPanel,
                onDismissRequest = {
                    dismissing = true
                    popup.expanded(false)
                }, onTerminal = ::finish)
            searchOptions = SearchOptions(popup, ::finish)
            popup.addOnAttachStateChangeListener(attachment)
            ViewCompat.setAccessibilityPaneTitle(popup, "Search options")
            popup.bindActions(listOf(NativeMenuAction("Search text instead", R.drawable.ic_reader_description) {
                if (currentOptionsMenu === popup && !dismissing) try { action() } finally { finish() }
            }))
            runtime.setStarted(true)
            popup.show()
        } catch (failure: Exception) {
            searchOptions?.finish?.invoke() ?: runtime.close()
            if (failure !is WindowManager.BadTokenException) throw failure
        }
    }
    fun hideKeyboard() {
        val inputMethod = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        // An inactive reader shares its window token with the editor on the next route.
        // Own action focus still permits Close search; a retiring served editor may have lost focus.
        if (!hasFocus() && !inputMethod.isActive(editor)) return
        inputMethod.hideSoftInputFromWindow(editor.windowToken, 0)
    }
    fun applyPalette(palette: NativeReaderPalette) {
        val colors = NativeControlStyle(palette).palette
        val paletteChanged = menuPalette != colors
        if (background == null || paletteChanged)
            background = AllDocAppearance.foregroundDrawable(colors.surface, colors)
        bindIndicator(colors, ReverbDesign.appearance.scrollIndicator)
        bindIndicatorUnderlay((background as? NoiseDrawable)?.paintedTextSurface ?: textSurfaceRange(colors.surface))
        if (paletteChanged) {
            statusLabels.forEach { status ->
                if (status.isClickable) AllDocAppearance.bindTextActionFeedback(status, colors)
            }
        }
        menuPalette = colors
        if (menuScheme != palette.colorScheme) {
            menuScheme = palette.colorScheme
            searchOptions?.popup?.bindTheme(menuScheme)
        }
        editor.applyPalette(colors.copy(raised = colors.surface))
        applyStatusPalette()
        (matchActions + dismiss).forEach { button ->
            button.bindReaderAction(colors)
            button.isFocusable = active && button.isEnabled
        }
    }
    private fun applyStatusPalette() {
        val colors = if (detailsAvailable) menuPalette else menuPalette.copy(accent = menuPalette.content)
        count.applyPalette(colors)
        stackedCount.applyPalette(colors)
    }
    fun release() { generation++; searchOptions?.finish?.invoke(); hideKeyboard(); active = false; editor.clearFocus() }
    override fun onDetachedFromWindow() {
        searchOptions?.let { generation++; it.finish() }
        super.onDetachedFromWindow()
    }
    private fun statusText(size: Float) = object : NativeText(context, initialPalette,
        NativeTextStyle(size, 16f, weight = 500, letterSpacing = .5f / size), NativeTextRole.ACCENT) {
        override fun getAccessibilityClassName(): CharSequence =
            if (isClickable) Button::class.java.name else super.getAccessibilityClassName()
    }.apply {
        AllDocAppearance.enableSingleLineDisplayLabelGrain(this)
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun action(description: String, icon: Int, run: () -> Unit) = readerAction(context, "", initialPalette,
        style = NativeMaterialButtonStyle(0, minimumWidthDp = 48, minimumHeightDp = 48,
            iconSizeDp = 24, radiusDp = 24f, showLabel = false), onClick = { if (active && allowed()) run() }).apply {
        contentDescription = description
        tooltipText = description
        setLeadingIcon(context.getDrawable(icon)?.mutate())
    }
    private fun bindAction(button: NativeMaterialButtonView, enabled: Boolean, run: () -> Unit) {
        AllDocAppearance.bindButtonIconGrain(button, menuPalette)
        button.bind("", enabled, Color.TRANSPARENT, if (enabled) menuPalette.content else menuPalette.muted,
            onClick = run)
        button.isFocusable = active && enabled
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
