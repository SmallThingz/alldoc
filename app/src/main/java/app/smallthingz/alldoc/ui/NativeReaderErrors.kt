package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocEditableFields
import smallthingz.ui.alldoc.AllDocFieldOutlines

import smallthingz.ui.alldoc.AllDocFieldLabels

import android.content.Context
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.takeScalarSafe
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeActionSheetIcon
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.geometry.Size
import smallthingz.ui.input.NativeAndroidInteropRequests
import smallthingz.ui.input.phase.NativeAndroidInteropNode
import kotlin.math.roundToInt

/** Owns error dialogs independently of route rebinds and preserves password input. */
internal class NativeReaderErrors(private val anchor: View, private val model: ReaderModel) {
    private val context get() = anchor.context
    private var dialog: NativeActionSheet? = null
    private var releaseContent: (() -> Unit)? = null
    private var errorKey: Pair<Long, String>? = null
    private var shownError: ReaderModel.ErrorPresentation? = null
    private var exportKey: ReaderModel.ExportFailure? = null
    private var active = false
    private var immersive = false
    private var updatePalette: ((NativeReaderPalette) -> Unit)? = null

    fun bind(active: Boolean, readerRoute: Boolean, panelVisible: Boolean, immersive: Boolean = false) {
        this.active = active
        this.immersive = immersive
        if (!active || !anchor.isAttachedToWindow) { close(); return }
        val presentation = model.errorPresentation
        if (presentation != null) {
            val message = presentation.message
            val key = model.documentId to message
            if (errorKey == key && shownError === presentation && dialog?.isShowing == true) {
                refreshPalette()
                return
            }
            close()
            errorKey = key
            shownError = presentation
            val identity = key.first
            val passwordNeeded = model.passwordRequired
            val openingError = model.info == null && readerRoute
            val title = if (passwordNeeded) "Password" else if (openingError) "Couldn’t open document" else "Error"
            val palette = NativeReaderTheme.palette(context, model.appAppearance)
            val controls = NativeControlStyle(palette).palette
            val content = ErrorContent(message, palette)
            val passwordField = if (passwordNeeded) NativeLabeledTextField(
                context, controls, "Password", passwordStyle(palette),
            ).apply {
                AllDocFieldLabels.enable(this)
                AllDocFieldOutlines.enable(this)
                val passwordTypeface = editor.typeface
                editor.setSingleLine(true)
                editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                editor.imeOptions = EditorInfo.IME_ACTION_GO
                editor.typeface = passwordTypeface
                editor.filters = arrayOf(InputFilter.LengthFilter(256))
                AllDocEditableFields.enablePassword(editor)
                content.addField(this)
            } else null
            val password = passwordField?.editor
            lateinit var shown: NativeActionSheet
            fun owns() = this.active && dialog === shown && errorKey == key && shownError === presentation &&
                anchor.isAttachedToWindow && model.documentId == identity && model.errorPresentation === presentation
            fun dismissError() {
                if (owns()) {
                    model.dismissError(identity, message)
                    shown.dismiss()
                }
            }
            val closeIcon = readerSheetClose(context, controls)
            shown = sheet(title, palette, ::dismissError, closeIcon)
            if (password != null) {
                content.addAction("Cancel", ::owns, ::dismissError)
                content.addDiagnostic(presentation.diagnostic, ::owns)
                var submitted = false
                fun submitPassword() {
                    if (!owns() || submitted) return
                    val value = password.text.toString().takeScalarSafe(256)
                    if (value.isNotEmpty()) {
                        submitted = true
                        model.retryWithPassword(value, identity, message)
                        shown.dismiss()
                    }
                }
                val open = content.addAction("Open", ::owns, ::submitPassword).apply { isEnabled = false }
                var enterDown: Long? = null
                var enterKey: Int? = null
                fun clearEnter() { enterDown = null; enterKey = null }
                val focusChanges = ViewTreeObserver.OnGlobalFocusChangeListener { old, _ ->
                    if (old === password) clearEnter()
                }
                val windowFocusChanges = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                    if (!focused) clearEnter()
                }
                var focusTree: ViewTreeObserver? = null
                fun unwatchFocus() {
                    clearEnter()
                    focusTree?.takeIf { it.isAlive }?.let {
                        it.removeOnGlobalFocusChangeListener(focusChanges)
                        it.removeOnWindowFocusChangeListener(windowFocusChanges)
                    }
                    focusTree = null
                }
                fun watchFocus() {
                    unwatchFocus()
                    password.viewTreeObserver.also {
                        it.addOnGlobalFocusChangeListener(focusChanges)
                        it.addOnWindowFocusChangeListener(windowFocusChanges)
                        focusTree = it
                    }
                }
                val attachment = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) = watchFocus()
                    override fun onViewDetachedFromWindow(view: View) = unwatchFocus()
                }
                password.addOnAttachStateChangeListener(attachment)
                if (password.isAttachedToWindow) watchFocus()
                fun editorOwns() = owns() && shown.isShowing && shown.hasCurrentWindowFocus &&
                    password.isAttachedToWindow && password.isShown && password.isEnabled && password.isFocused
                password.setOnEditorActionListener { _, actionId, event ->
                    when {
                        event == null && actionId == EditorInfo.IME_ACTION_GO -> {
                            clearEnter()
                            if (editorOwns()) submitPassword()
                            true
                        }
                        event != null && (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) -> {
                            val admitted = editorOwns() && event.hasNoModifiers() && !event.isCanceled
                            when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    clearEnter()
                                    if (admitted && event.repeatCount == 0) {
                                        enterDown = event.downTime
                                        enterKey = event.keyCode
                                    }
                                }
                                KeyEvent.ACTION_UP -> {
                                    val matched = enterDown == event.downTime && enterKey == event.keyCode
                                    clearEnter()
                                    if (admitted && matched && event.repeatCount == 0) submitPassword()
                                }
                                else -> clearEnter()
                            }
                            true
                        }
                        else -> { clearEnter(); false }
                    }
                }
                val watcher = object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        open.isEnabled = !s.isNullOrEmpty()
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                }
                password.addTextChangedListener(watcher)
                content.releaseEditor = {
                    unwatchFocus()
                    password.removeOnAttachStateChangeListener(attachment)
                    password.setOnEditorActionListener(null)
                    password.removeTextChangedListener(watcher)
                }
            } else {
                content.addAction("Close", ::owns, ::dismissError)
                content.addDiagnostic(presentation.diagnostic, ::owns)
                if (openingError && model.canRetryOpening) content.addAction("Retry", ::owns) {
                    model.retryOpening(identity, message)
                    shown.dismiss()
                }
            }
            present(shown, title, palette, closeIcon, content, password, ::owns) { value ->
                passwordField?.applyPalette(NativeControlStyle(value).palette)
                passwordField?.applyStyle(passwordStyle(value))
            }
            return
        }
        val failure = model.exportFailure.takeUnless { panelVisible }
        if (failure != null) {
            if (exportKey === failure && dialog?.isShowing == true) {
                refreshPalette()
                return
            }
            close()
            exportKey = failure
            val title = "Couldn’t export document"
            val palette = NativeReaderTheme.palette(context, model.appAppearance)
            val content = ErrorContent("${failure.sourceName}\n\n${failure.message}", palette)
            lateinit var shown: NativeActionSheet
            fun owns() = this.active && dialog === shown && anchor.isAttachedToWindow &&
                exportKey === failure && model.exportFailure === failure
            fun dismissExport() {
                if (owns()) {
                    model.dismissExportFailure(failure)
                    shown.dismiss()
                }
            }
            val closeIcon = readerSheetClose(context, NativeControlStyle(palette).palette)
            shown = sheet(title, palette, ::dismissExport, closeIcon)
            content.addAction("Close", ::owns, ::dismissExport)
            present(shown, title, palette, closeIcon, content, null, ::owns)
            return
        }
        close()
    }

    fun dispose() { active = false; close() }

    private fun sheet(title: String, palette: NativeReaderPalette, dismiss: () -> Unit,
        closeIcon: NativeActionSheetIcon) = NativeActionSheet.create(
        anchor, readerSheetStyle(context, palette), title, dismiss, closeIcon,
    )

    private fun passwordStyle(palette: NativeReaderPalette) = NativeLabeledTextFieldStyle(
        errorColor = palette.error,
        editorStyle = NativeTextFieldStyle(radiusDp = 4f, minHeightDp = 56f, verticalPaddingDp = 16f,
            textStyle = NativeTextStyle(16f, lineHeightSp = 24f, letterSpacingSp = .5f)),
    )

    private fun present(shown: NativeActionSheet, title: String, palette: NativeReaderPalette, closeIcon: NativeActionSheetIcon,
        content: ErrorContent, initialFocus: View?, owns: () -> Boolean,
        paintField: (NativeReaderPalette) -> Unit = {}) {
        val opener = anchor.rootView.findFocus()
        dialog = shown
        releaseContent = content::close
        shown.setOnDismissListener {
            if (dialog === shown) {
                clearPresentation()
                content.close()
                if (active && anchor.hasWindowFocus() && opener != null && opener.isAttachedToWindow &&
                    opener.isShown && opener.isEnabled && opener.rootView === anchor.rootView &&
                    anchor.rootView.findFocus() == null) opener.requestFocus()
            }
        }
        updatePalette = { value ->
            AllDocAppearance.bindForegroundIcon(closeIcon.view.background, NativeControlStyle(value).palette)
            shown.updateStyle(readerSheetStyle(context, value))
            content.applyPalette(value)
            paintField(value)
            shown.window?.let { window ->
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = when {
                        !immersive -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                        Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !value.dark
                    isAppearanceLightNavigationBars = !value.dark
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    if (immersive) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        try {
            ViewCompat.setAccessibilityPaneTitle(shown.contentView, title)
            val hit = shown.contentContext.hit(content.view, listOf(content.input), minimumTouchTarget = Size.Zero)
            content.releaseViewport = shown.installReaderViewport(anchor, content.view, listOf(hit))::close
            shown.setDismissalAdmission(owns)
            shown.show()
            if (owns() && initialFocus?.rootView === shown.window?.decorView) initialFocus?.requestFocus()
            updatePalette?.invoke(palette)
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun refreshPalette() = updatePalette?.invoke(NativeReaderTheme.palette(context, model.appAppearance))

    private fun close() {
        val previous = dialog
        val release = releaseContent
        clearPresentation()
        try { previous?.dismiss() } finally { release?.invoke() }
    }

    private fun clearPresentation() {
        dialog = null
        releaseContent = null
        errorKey = null
        shownError = null
        exportKey = null
        updatePalette = null
    }

    /** The complete error, form and text actions share one bounded scroll owner. */
    private inner class ErrorContent(message: String, palette: NativeReaderPalette) {
        private var controls = NativeControlStyle(palette).palette
        private val messageView = NativeText(context, controls,
            NativeTextStyle(16f, lineHeightSp = 24f, letterSpacingSp = .5f)).apply {
            text = message
        }
        private var diagnosticView: NativeText? = null
        private val actions = ErrorActions(context)
        private val requests = NativeAndroidInteropRequests()
        var releaseEditor: (() -> Unit)? = null
        var releaseViewport: (() -> Unit)? = null
        val view = object : LinearLayout(context) {
            override fun requestDisallowInterceptTouchEvent(disallow: Boolean) {
                requests.request(disallow)
                super.requestDisallowInterceptTouchEvent(disallow)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            addView(messageView, row())
            addView(actions, row(gap = 12))
        }
        val input = NativeAndroidInteropNode(view, requests)

        fun addField(field: View) { view.addView(field, view.indexOfChild(actions), row(gap = 12)) }

        fun addAction(label: String, owns: () -> Boolean, action: () -> Unit) = NativeChip(context, controls,
            NativeChoiceStyle(radiusDp = 24f, outlined = false, normalTextRole = NativeTextRole.ACCENT,
                textStyle = NativeTextStyle(14f, lineHeightSp = 20f, weight = 500, letterSpacingSp = .1f)),
            NativeChoiceSemantics.BUTTON).apply {
            bindButton(label)
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            contentDescription = label
            onActivationRequest = {
                if (!owns() || !isShown || !isAttachedToWindow) false else { action(); true }
            }
            actions.add(this)
        }

        fun addDiagnostic(diagnostic: String?, owns: () -> Boolean) {
            if (diagnostic.isNullOrEmpty()) return
            val body = NativeText(context, controls,
                NativeTextStyle(14f, lineHeightSp = 20f)).apply {
                text = diagnostic
                visibility = View.GONE
            }
            diagnosticView = body
            // The existing actions stay above the full diagnostic in the same scroll owner.
            view.addView(body, row(gap = 12))
            var expanded = false
            lateinit var details: NativeChip
            details = addAction(context.getString(R.string.action_details), owns) {
                expanded = !expanded
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                val label = context.getString(if (expanded) R.string.action_hide_details else R.string.action_details)
                details.bindButton(label)
                details.contentDescription = label
            }
        }

        fun applyPalette(palette: NativeReaderPalette) {
            controls = NativeControlStyle(palette).palette
            messageView.applyPalette(controls)
            diagnosticView?.applyPalette(controls)
            actions.buttons.forEach { it.applyPalette(controls) }
        }

        fun close() {
            releaseEditor?.invoke()
            releaseEditor = null
            try { releaseViewport?.invoke() } finally {
                releaseViewport = null
                try { input.close() } finally { actions.buttons.forEach(NativeChip::close) }
            }
        }

        private fun row(gap: Int = 0) = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(gap) }
    }

    /** Error actions keep the confirmation above dismissal on narrow windows. */
    private inner class ErrorActions(context: Context) : LinearLayout(context) {
        val buttons = ArrayList<NativeChip>(3)

        init { gravity = Gravity.END; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun add(button: NativeChip) {
            buttons += button
            addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val width = buttons.sumOf { button -> button.measure(natural, natural); button.measuredWidth }
            val stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                width + dp(8) * (buttons.size - 1) > MeasureSpec.getSize(widthMeasureSpec)
            val direction = if (stack) VERTICAL else HORIZONTAL
            if (orientation != direction) {
                orientation = direction
                if (stack) for (index in buttons.indices.reversed()) bringChildToFront(buttons[index])
                else buttons.forEach(::bringChildToFront)
            }
            for (index in buttons.indices) {
                val params = getChildAt(index).layoutParams as LayoutParams
                params.topMargin = if (stack && index != 0) dp(12) else 0
                params.marginStart = if (!stack && index != 0) dp(8) else 0
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
}
