package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocReaderActionFlow as NativeChoiceFlow

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView

import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocSelectableLabels
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.reverb.ReverbApplicationWidgets
import smallthingz.ui.unit.Density

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.DocumentReadPolicy
import app.smallthingz.alldoc.editing.MarkdownCopyState
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.theme.ThemeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeChoiceColor
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeFloatingDialog
import smallthingz.ui.components.NativeFloatingDialogContent
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeSettingsRowStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import java.util.Date

/** Reject a whole replacement before Editable mutation; never truncate an insertion. */
internal class MarkdownSourceInputFilter(private val codec: () -> MarkdownSourceCodec?,
    private val rejected: (String) -> Unit) : InputFilter {
    override fun filter(source: CharSequence, start: Int, end: Int, dest: Spanned,
        dstart: Int, dend: Int): CharSequence? {
        require(start in 0..source.length && end in start..source.length &&
            dstart in 0..dest.length && dend in dstart..dest.length) { "Invalid text replacement range" }
        val current = codec() ?: return null
        try {
            val incomingLength = end.toLong() - start
            val retainedLength = dest.length.toLong() - (dend - dstart)
            // CRLF normalization removes at most one of every two incoming code units.
            // Reject an impossible paste before inspecting or materializing its characters.
            if (retainedLength + (incomingLength + 1L) / 2L > DocumentReadPolicy.TEXT_LIMIT)
                throw IllegalArgumentException("This editor supports complete Markdown source up to 512 KiB. The insertion was not applied.")
            var hasCr = false
            var normalizedLength = end.toLong() - start
            for (index in start until end) if (source[index] == '\r') {
                hasCr = true
                if (index + 1 < end && source[index + 1] == '\n') normalizedLength--
            }
            if (dest.length.toLong() - (dend - dstart) + normalizedLength > DocumentReadPolicy.TEXT_LIMIT)
                throw IllegalArgumentException("This editor supports complete Markdown source up to 512 KiB. The insertion was not applied.")
            val normalized = if (hasCr) SpannableStringBuilder(source, start, end).apply {
                for (index in length - 1 downTo 0) if (this[index] == '\r') {
                    if (index + 1 < length && this[index + 1] == '\n') delete(index, index + 1)
                    else replace(index, index + 1, "\n")
                }
            } else null
            if (normalized != null) {
                current.encodedReplacementByteCount(dest, dstart, dend, normalized, 0, normalized.length)
                return normalized
            }
            current.encodedReplacementByteCount(dest, dstart, dend, source, start, end)
            return null
        } catch (failure: Exception) {
            rejected(failure.message ?: "This insertion cannot be saved without changing the source encoding.")
            return if (dstart == dend) "" else SpannableString(dest.subSequence(dstart, dend))
        } catch (_: OutOfMemoryError) {
            rejected("Not enough memory for this insertion. The existing text was preserved.")
            return if (dstart == dend) "" else dest.subSequence(dstart, dend)
        }
    }
}

/** Publication only stages a result. Delivery remains separate from ordinary Back/cancel. */
internal class MarkdownExternalResultActions(
    val publish: suspend (MarkdownEditResultSnapshot) -> Boolean,
    val onPublished: () -> Unit)

/** Retains the shared editor while a separate revision-owned semantic preview is visible. */
internal class NativeReaderEditRoute(private val activity: Activity,
    private val model: MarkdownEditModel, private val onBack: () -> Unit,
    private val onSaveCopy: (String) -> Unit, private val appTheme: () -> AppTheme,
    private val externalResult: MarkdownExternalResultActions? = null,
    private val captureBackOwner: () -> (() -> Boolean) = { { true } },
    private val appAppearance: () -> AppAppearance = { AppAppearance(appTheme()) },
    private val fontDocumentIdentity: () -> Long? = { null },
    private val onFontInteraction: (Any, Boolean, Long) -> Unit = { _, _, _ -> },
    documentWindow: DocumentEditWindow? = null) : NativeReaderRoute {
    private val routeOwner = documentWindow?.lifecycleFor(activity) ?: requireNotNull(activity as? ComponentActivity) {
        "The native editor requires the receiving Activity's own document window"
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = false
    private var started = routeOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    private var disposed = false
    private var retainedInStack = false
    private var fontInteractionBound = false
    private var syncing = false
    private var leaving = false
    private var allowPop = false
    private var mountedPresentation: Bundle? = null
    private var detailsVisible = false
    private var reloadDialog: NativeFloatingDialog? = null
    private var updateReloadPalette: (() -> Unit)? = null
    private var pickerReviewDialog: NativeFloatingDialog? = null
    private var updatePickerReviewPalette: (() -> Unit)? = null
    internal val currentReloadDialog: NativeFloatingDialog? get() = reloadDialog
    private var boundDraft: String? = null
    private var boundAdmission = -1L
    private val historyField = Any()
    private var inputBindingDiagnostics: String? = null
    private var inputBindingNoticeReported = false
    private var boundRows: List<MarkdownDraftSummary>? = null
    private var savedSelection: Pair<Int, Int>? = null
    private var savedDraft: String? = null
    private data class SourceFocus(val draftId: String, val admission: Long)
    private var pendingSourceFocus: SourceFocus? = null
    private var stoppedSourceFocus: SourceFocus? = null
    private val sourceFocusAttachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { restoreSourceFocus(model.state.value) }
        override fun onViewDetachedFromWindow(view: View) = Unit
    }
    private var viewportBinding: MarkdownTextViewportBinding? = null
    private var bindingViewport = false
    private var colors: NativeReaderPalette = NativeReaderTheme.palette(activity, appAppearance())
    private var palette: ControlPalette = NativeControlStyle(colors).palette
    private var viewportIndicatorReady = false
    private val root = NativeSurface(activity, NativeSurfaceStyle(palette.surface, cornerRadiusDp = 0f, noise = colors.paper),
        onPaintedSurfaceChanged = { bindViewportIndicatorUnderlay(it as NativeSurface) })
    override val view: View get() = root
    private val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val header = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56); setPadding(dp(4), 0, dp(4), 0)
    }
    private val back = iconButton("Back", R.drawable.ic_reader_back, radiusDp = 24f) {
        if (allowed()) handleBack()
    }
    private val title = text("Drafts", NativeTextStyle(17f, 24f, 600)).apply {
        AllDocAppearance.enableSingleLineDisplayLabelGrain(this)
        gravity = Gravity.START; isSingleLine = true; ellipsize = TextUtils.TruncateAt.MIDDLE; isAccessibilityHeading = true
    }
    private val draftStatus = text("", NativeTextStyle(12f, 16f), NativeTextRole.MUTED).apply {
        maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val titleGroup = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(title, LinearLayout.LayoutParams(-1, -2))
        addView(draftStatus, LinearLayout.LayoutParams(-1, -2))
    }
    private val draftsButton = button("Drafts") { rememberViewport(); model.showDrafts() }
    private val headerEndSpace = View(activity).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val retainedButton = button("Current text") { rememberViewport(); model.showRetainedText() }
    private val returnedPickerButton = button("Continue returned picker result") { model.resumeReturnedPicker() }
    private val reviewPickerButton = button("Review selected file") { showPickerReview() }
    private val actions = NativeChoiceFlow(activity, gapDp = 4f).apply { setPadding(dp(4), 0, dp(4), 0) }
    private val actionRail = NativeSurface(activity, NativeSurfaceStyle(colors.field,
        cornerRadiusDp = 18f, outlineColor = palette.outline, outlineWidthDp = 1f)).apply {
        AllDocAppearance.bindSurface(this, palette, NativeSurfaceStyle(colors.field, cornerRadiusDp = 18f,
            outlineColor = palette.outline, outlineWidthDp = 1f))
        addView(actions, FrameLayout.LayoutParams(-1, -2))
    }
    // Padding, rather than margins, keeps the outer viewport's exact premeasurement accurate.
    private val actionContainer = FrameLayout(activity).apply {
        setPadding(dp(8), dp(4), dp(8), dp(4))
        addView(actionRail, FrameLayout.LayoutParams(-1, -2))
    }
    private val editButton = modeButton("Edit") { rememberViewport(); model.showPreview(false) }
    private val previewButton = modeButton("Preview") {
        rememberViewport()
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(editor.windowToken, 0)
        model.showPreview(true)
    }
    private val undoButton = iconButton("Undo", R.drawable.ic_reader_undo) { replayHistory(MarkdownEditHistory.Direction.UNDO) }
    private val redoButton = iconButton("Redo", R.drawable.ic_reader_redo) { replayHistory(MarkdownEditHistory.Direction.REDO) }
    private val saveButton = button(if (externalResult == null) "Save copy" else activity.getString(R.string.markdown_edit_result_return_edits),
        primary = true, style = NativeMaterialButtonStyle(10, minimumHeightDp = 48, radiusDp = 18f)) {
        val current = model.state.value
        if (!canSave(current)) return@button
        if (externalResult != null) returnEdits(current) else current.draft?.id?.let(onSaveCopy)
    }
    private val progressSlot = ReaderProgressSlot(FrameLayout(activity))
    private val progress = readerIndeterminateProgress(activity, palette.accent, palette.outline, scope).apply {
        AllDocAppearance.bindProgress(this, palette)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }


    private val status = text("", NativeTextStyle(13f, 18f), NativeTextRole.MUTED).apply {
        maxLines = 3; ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(16), dp(6), dp(16), dp(6)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val messages = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(8))
    }
    private val errorText = AllDocSelectableLabels.create(activity, palette, "", NativeTextStyle(14f, 20f))
    private val detailsButton = button("Show details") { detailsVisible = !detailsVisible; render(model.state.value) }
    private val retryButton = button("Retry") {
        val state = model.state.value
        if (!retryAvailable(state)) return@button
        when {
            !state.writesReady || state.draftsUnavailable -> model.retryRecovery()
            state.previewVisible -> model.showPreview(true)
            state.draft == null -> model.showDrafts()
            state.dirty || model.canRetryStoppedCheckpoint -> scope.launch { model.retryCheckpoint() }
        }
    }
    private val cancelButton = button("Cancel saving") { model.state.value.pendingCopy?.requestId?.let(model::cancelCopy) }
    private val stopPickerButton = button("Stop waiting for file picker") {
        model.state.value.pendingCopy?.takeIf { it.state == MarkdownCopyState.AWAITING_PICKER }?.let {
            model.cancelPendingPicker(it.requestId, "Stopped waiting for this picker. Any created file was left untouched; your draft is preserved.")
        }
    }
    private val reviewedButton = button("I reviewed the previous copy") {
        model.state.value.draft?.attempt?.takeIf { it.state == MarkdownCopyState.UNKNOWN }?.requestId
            ?.let(model::acknowledgeUncertain)
    }
    private val reviewDraftButton = button("Open draft needing review") {
        model.state.value.pendingCopy?.takeIf { it.state == MarkdownCopyState.UNKNOWN }?.draftId?.let(model::openDraft)
    }
    private val receiptButton = button("Retry recording copy outcome") { model.retryCopyReceipt() }
    private val reloadButton = button("Reload saved draft") { showReloadConfirmation() }
    private val commandButtons = listOf(back, undoButton, redoButton, draftsButton, detailsButton, retryButton, cancelButton,
        stopPickerButton, reviewedButton, reviewDraftButton, receiptButton, reloadButton, retainedButton, returnedPickerButton, reviewPickerButton)
    private val messageActions = NativeChoiceFlow(activity)
    private val body = NativeSurface(activity, NativeSurfaceStyle(colors.field, cornerRadiusDp = 0f)).apply {
        AllDocAppearance.bindSurface(this, palette, NativeSurfaceStyle(colors.field, cornerRadiusDp = 0f))
    }
    private val editorFocusIndicator = NativeSurface(activity, NativeSurfaceStyle(palette.accent, cornerRadiusDp = 1f)).apply {
        AllDocAppearance.bindSurface(this, palette, NativeSurfaceStyle(palette.accent, cornerRadiusDp = 1f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val editor = MarkdownHistoryTextField(activity, palette, NativeTextFieldStyle(radiusDp = 0f, outlined = false,
        horizontalPaddingDp = 16f, verticalPaddingDp = 12f, textStyle = NativeTextStyle(16f, 24f))).apply {
        contentDescription = "Markdown source"
        setSingleLine(false)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        gravity = Gravity.TOP or Gravity.START; typeface = Typeface.MONOSPACE; setHorizontallyScrolling(false)
        setOnFocusChangeListener { _, focused ->
            editorFocusIndicator.visibility = if (focused && isEnabled && visibility == View.VISIBLE) View.VISIBLE else View.GONE
        }
        filters = arrayOf(MarkdownSourceInputFilter({ if (syncing) null else model.state.value.draft?.codec }) {
            model.reportInputFailure(it); announceForAccessibility(it)
        })
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!syncing && !disposed && boundDraft == model.state.value.draft?.id && boundAdmission == model.state.value.editorAdmission)
                    boundDraft?.let { model.retainEditorCommit(it, boundAdmission, s?.toString().orEmpty()) }
            }
        })
    }
    private val preview = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
        onPosition = { key, position ->
            if (!bindingViewport && allowed()) viewportBinding?.takeIf { it.requestKey == key }
                ?.let { model.rememberTextViewport(it, position) }
        },
        onScrollEnd = {},
        onLink = { key, target ->
            if (allowed() && key == model.state.value.previewKey) {
                try { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
                catch (_: android.content.ActivityNotFoundException) { model.reportInputFailure("No app can open this link.") }
                catch (_: SecurityException) { model.reportInputFailure("This link could not be opened with the available access.") }
            }
        },
        onSearchResult = { _, _, _ -> },
    ))
    private val draftRows = DraftRows()
    private val draftList = RecyclerView(activity).apply {
        layoutManager = LinearLayoutManager(activity)
        adapter = draftRows
        setPadding(dp(16), dp(12), dp(16), dp(16)); clipToPadding = false
    }
    private val emptyDrafts = text("", NativeTextStyle(16f, 24f)).apply {
        setPadding(dp(16), dp(12), dp(16), dp(16))
    }
    // Keep chrome and recovery actions reachable when the IME or large text leaves little height.
    // The retained editor/preview still has an exact viewport; it never expands to document height.
    private val viewport: NativeScrollIndicatorScrollView = object : NativeScrollIndicatorScrollView(activity) {
        init {
            isFillViewport = true
            clipToPadding = true
            clipChildren = true
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val contentWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
                column.paddingLeft - column.paddingRight).coerceAtLeast(0)
            val childWidth = MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY)
            val freeHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            var chromeHeight = column.paddingTop + column.paddingBottom
            for (index in 0 until column.childCount) {
                val child = column.getChildAt(index)
                if (child === body || child.visibility == View.GONE) continue
                val params = child.layoutParams as LinearLayout.LayoutParams
                child.measure(childWidth, if (params.height >= 0)
                    MeasureSpec.makeMeasureSpec(params.height, MeasureSpec.EXACTLY) else freeHeight)
                chromeHeight += child.measuredHeight + params.topMargin + params.bottomMargin
            }
            var minimumBody = maxOf(editor.minimumHeight,
                editor.lineHeight + editor.compoundPaddingTop + editor.compoundPaddingBottom, 1)
            if (emptyDrafts.visibility == View.VISIBLE) {
                // Its wrapped guidance has no inner scroll path; include all of it in the outer scroll extent.
                emptyDrafts.measure(childWidth, freeHeight)
                minimumBody = maxOf(minimumBody, emptyDrafts.measuredHeight)
            }
            val availableHeight = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
                chromeHeight + minimumBody
            else (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
            val bodyHeight = maxOf(minimumBody, availableHeight - chromeHeight)
            val params = body.layoutParams as LinearLayout.LayoutParams
            if (params.height != bodyHeight || params.weight != 0f) {
                params.height = bodyHeight; params.weight = 0f
                body.layoutParams = params
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    private val viewportContentRightPadding = viewport.paddingRight

    private fun bindViewportIndicatorUnderlay(surface: NativeSurface) {
        if (!viewportIndicatorReady || disposed) return
        viewport.bindIndicatorUnderlay(surface.paintedTextSurface)
    }

    private fun bindViewportIndicator() {
        val style = ReverbDesign.appearance.scrollIndicator
        // Physical right matches the shared indicator, including RTL. Keep content out of its AA edge.
        viewport.setPadding(viewport.paddingLeft, viewport.paddingTop,
            maxOf(viewportContentRightPadding, style.contentGutterPx(activity.resources.displayMetrics.density)),
            viewport.paddingBottom)
        viewport.bindIndicator(palette, style)
        bindViewportIndicatorUnderlay(root)
    }

    private val observer = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            stoppedSourceFocus = null; started = true; render(model.state.value)
        }
        override fun onStop(owner: LifecycleOwner) {
            // Save may follow Stop; retain prior ownership before the lifecycle disables input.
            stoppedSourceFocus = ownedSourceFocus(model.state.value)
            rememberViewport(); releaseViewport(); model.editorHistoryBoundary(historyField)
            started = false; managedLeave?.release(); model.requestCheckpoint(); render(model.state.value)
        }
    }
    private val collector: Job

    init {
        require((externalResult != null) == model.externalResultOnly) { "Editor presentation and session ownership differ." }
        editor.addOnAttachStateChangeListener(sourceFocusAttachment)
        editor.onMutationStart = { model.beginEditorHistoryMutation(historyField) }
        editor.onMutationSettled = { token, mutation ->
            (token as? MarkdownEditModel.EditorHistoryAnchor)?.let { anchor ->
                model.finishEditorHistoryMutation(anchor, mutation.start, mutation.removed, mutation.inserted,
                    MarkdownEditHistory.Selection(mutation.beforeSelection.start, mutation.beforeSelection.end),
                    MarkdownEditHistory.Selection(mutation.afterSelection.start, mutation.afterSelection.end),
                    when (mutation.mergeHint) {
                        MarkdownHistoryTextField.MergeHint.INSERT -> MarkdownEditHistory.Merge.INSERT
                        MarkdownHistoryTextField.MergeHint.BACKSPACE -> MarkdownEditHistory.Merge.BACKSPACE
                        MarkdownHistoryTextField.MergeHint.FORWARD_DELETE -> MarkdownEditHistory.Merge.FORWARD_DELETE
                        MarkdownHistoryTextField.MergeHint.NONE -> MarkdownEditHistory.Merge.NONE
                    })
            }
            refreshHistoryButtons()
        }
        editor.onBoundary = { model.editorHistoryBoundary(historyField); refreshHistoryButtons() }
        editor.onHistoryInvalidated = { token, message ->
            model.invalidateEditorHistory(historyField, token, message)
            if (!editor.inputBindingAvailable) reportInputBindingFailure()
            refreshHistoryButtons()
        }
        editor.onHistoryCommand = { redo ->
            replayHistory(if (redo) MarkdownEditHistory.Direction.REDO else MarkdownEditHistory.Direction.UNDO)
        }
        editor.onAvailabilityChanged = { refreshHistoryButtons() }
        header.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(titleGroup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(draftsButton, LinearLayout.LayoutParams(-2, -2))
        header.addView(headerEndSpace, LinearLayout.LayoutParams(dp(48), dp(48)))
        actions.addView(editButton); actions.addView(previewButton)
        actions.addView(undoButton); actions.addView(redoButton); actions.addView(saveButton)
        messageActions.addView(detailsButton); messageActions.addView(retryButton); messageActions.addView(cancelButton)
        messageActions.addView(stopPickerButton); messageActions.addView(reviewedButton)
        messageActions.addView(reviewDraftButton); messageActions.addView(receiptButton)
        messageActions.addView(reloadButton); messageActions.addView(retainedButton); messageActions.addView(returnedPickerButton)
        messageActions.addView(reviewPickerButton)
        messages.addView(errorText, LinearLayout.LayoutParams(-1, -2)); messages.addView(messageActions)
        body.addView(editor, FrameLayout.LayoutParams(-1, -1)); body.addView(preview, FrameLayout.LayoutParams(-1, -1))
        body.addView(draftList, FrameLayout.LayoutParams(-1, -1))
        body.addView(emptyDrafts, FrameLayout.LayoutParams(-1, -1))
        // A short focus cue leaves native caret/selection visible without framing the whole document.
        body.addView(editorFocusIndicator, FrameLayout.LayoutParams(dp(28), dp(2), Gravity.TOP or Gravity.START).apply {
            marginStart = dp(16); topMargin = dp(4)
        })
        column.addView(header); column.addView(progressSlot.view, LinearLayout.LayoutParams(-1, dp(3)))
        column.addView(status); column.addView(messages); column.addView(body, LinearLayout.LayoutParams(-1, editor.minimumHeight))
        // The existing viewport reserves this rail's measured height, including wrapped large text.
        // It stays above the IME without detaching the editor or replacing its selection/scroll state.
        column.addView(actionContainer, LinearLayout.LayoutParams(-1, -2))
        viewport.addView(column, FrameLayout.LayoutParams(-1, -2))
        root.addView(viewport, FrameLayout.LayoutParams(-1, -1))
        viewportIndicatorReady = true
        bindViewportIndicator()
        collector = routeOwner.lifecycleScope.launch {
            routeOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { model.state.collect { if (!disposed) render(it) } }
        }
        routeOwner.lifecycle.addObserver(observer); render(model.state.value)
    }
    override fun bind(active: Boolean) = bind(active, retainedInStack = active || retainedInStack)
    fun bind(active: Boolean, retainedInStack: Boolean) {
        this.retainedInStack = retainedInStack && !disposed
        fontInteractionBound = true
        if (this.active && !active) { pendingSourceFocus = null; stoppedSourceFocus = null }
        if (!active) { rememberViewport(); releaseViewport(); model.editorHistoryBoundary(historyField) }
        this.active = active && !disposed
        if (!this.active) { managedLeave?.release(); model.requestCheckpoint(); reloadDialog?.dismiss(); pickerReviewDialog?.dismiss() }
        render(model.state.value)
    }
    private fun render(state: MarkdownEditState) {
        if (disposed) return
        restoreMountedPresentation()
        if (fontInteractionBound) model.bindDocumentFontInteraction(retainedInStack, active,
            fontDocumentIdentity(), onFontInteraction)
        val next = NativeReaderTheme.palette(activity, appAppearance())
        if (next != colors) {
            colors = next; palette = NativeControlStyle(colors).palette
            root.applyStyle(NativeSurfaceStyle(palette.surface, cornerRadiusDp = 0f, noise = colors.paper))
            listOf(title, draftStatus, status, errorText).forEach { it.applyPalette(palette) }
            commandButtons.forEach { it.bindReaderAction(palette) }
            editButton.applyPalette(palette); previewButton.applyPalette(palette)
            editor.bindMarkdownAppearance(palette)
            AllDocAppearance.bindProgress(progress, palette)
            progress.bindColors(palette.accent, palette.outline, activity.resources.displayMetrics.density)
            AllDocAppearance.bindSurface(body, palette, NativeSurfaceStyle(colors.field, cornerRadiusDp = 0f))
            AllDocAppearance.bindSurface(editorFocusIndicator, palette, NativeSurfaceStyle(palette.accent, cornerRadiusDp = 1f))
            AllDocAppearance.bindSurface(actionRail, palette, NativeSurfaceStyle(colors.field, cornerRadiusDp = 18f,
                outlineColor = palette.outline, outlineWidthDp = 1f))
            updateReloadPalette?.invoke(); updatePickerReviewPalette?.invoke()
            boundRows = null
        }
        // Recompute the physical gutter even when palette equality skips the surface update.
        bindViewportIndicator()
        preview.applyAppPalette(colors)
        val draft = state.draft
        val showingDocument = state.showingDocument
        val rows = if (!state.writesReady) state.recoveryInspection?.drafts.orEmpty().map {
            MarkdownDraftSummary(it.id, it.source.name, it.revision, null, null)
        } else state.listedDrafts
        val canAct = allowed() && !state.loading && (externalResult == null || !leaving)
        title.text = state.displayedName ?: if (state.draftChoiceRequired) "Matching drafts" else "Drafts"
        title.contentDescription = title.text
        draftsButton.bindReaderAction(palette, text = if (state.draftChoiceRequired) "All drafts" else "Drafts",
            enabled = canAct && !leaving)
        draftsButton.visibility = if ((showingDocument || state.draftChoiceRequired) && externalResult == null) View.VISIBLE else View.GONE
        // Balance the Back target while the listing has no trailing action.
        headerEndSpace.visibility = if ((showingDocument || state.draftChoiceRequired) && externalResult == null) View.GONE else View.VISIBLE
        actionContainer.visibility = if (showingDocument) View.VISIBLE else View.GONE
        editButton.bindButton(if (state.readOnly) "Source" else "Edit",
            selected = !state.previewVisible, enabled = canAct && state.previewVisible)
        previewButton.bindButton("Preview", selected = state.previewVisible, enabled = canAct && !state.previewVisible)
        val needsReview = needsCopyReview(state)
        val busy = state.recoveryChecking || state.loading || state.previewLoading || state.checkpointing || state.preparingCopy || state.writingCopy || state.retiringReturnedPicker || externalResult != null && leaving
        progressSlot.show(progress.takeIf { allowed() && busy })
        if (boundDraft != draft?.id || draft != null && boundAdmission != state.editorAdmission) saveButton.cancelInput()
        if (draft != null && (boundDraft != draft.id || boundAdmission != state.editorAdmission)) {
            var sessionBound = false
            syncing = true
            val replaced = try {
                editor.withHistoryBinding {
                    editor.setText(state.text)
                    val restore = savedSelection.takeIf { savedDraft == draft.id }
                    editor.setSelection((restore?.first ?: 0).coerceIn(0, editor.length()),
                        (restore?.second ?: 0).coerceIn(0, editor.length()))
                    sessionBound = editor.bindSession(draft.id, state.editorAdmission)
                }
            } finally { syncing = false }
            if (replaced && sessionBound && editor.inputBindingAvailable) {
                model.releaseEditorHistoryField(historyField)
                savedSelection = null; savedDraft = null; boundDraft = draft.id
                boundAdmission = state.editorAdmission; detailsVisible = false
                model.bindEditorHistoryField(historyField, draft.id, state.editorAdmission)
            } else reportInputBindingFailure()
        } else if (draft == null) {
            if (editor.bindSession(null, state.editorAdmission)) {
                model.releaseEditorHistoryField(historyField)
                boundDraft = null; boundAdmission = -1L
            } else reportInputBindingFailure()
        }
        val canSave = canSave(state)
        saveButton.bindReaderAction(palette, enabled = canSave, primary = true, container = palette.selection,
            ink = if (canSave) colors.colorScheme.onPrimaryContainer else palette.muted)
        val failureSummary = if (!busy && editor.inputBindingAvailable) nativeEditorFailureStatus(state.error) else null
        val progressText = when {
            !editor.inputBindingAvailable -> "Editing is unavailable in this view. Go back and reopen the editor; your text is retained."
            failureSummary != null && !busy -> failureSummary
            state.recoveryChecking -> if (externalResult == null) "Checking draft recovery… Editing and Save copy are paused."
                else activity.getString(R.string.markdown_edit_result_recovery_checking)
            !state.writesReady -> if (state.dirty) "Read-only recovery · Unsaved current text is still here. Retry before leaving."
                else if (externalResult == null) "Read-only recovery · Editing and Save copy are paused."
                else activity.getString(R.string.markdown_edit_result_recovery_read_only)
            state.recoveryDraft != null -> "Verified saved source · Read only"
            state.retiringReturnedPicker -> "Checking the previous save… The selected file will stay unchanged."
            state.returnedPicker != null -> "The previous save needs attention. Use the actions below to continue or review it."
            state.loading -> "Opening draft…"
            externalResult != null && leaving -> activity.getString(R.string.markdown_edit_result_preparing_return)
            state.writingCopy -> "Saving copy…"
            state.preparingCopy -> "Preparing copy…"
            state.draftChoiceRequired && state.error == null -> state.notice.orEmpty()
            state.copyReceiptPending -> "The copy outcome needs to be recorded. Your draft is preserved."
            state.pendingCopy?.state == MarkdownCopyState.UNKNOWN -> "The previous copy needs your review before saving another."
            state.pendingCopy?.state == MarkdownCopyState.AWAITING_PICKER -> "Choose a new file in the document picker."
            state.previewLoading -> "Preparing preview…"
            state.notice != null -> state.notice.lineSequence().firstOrNull().orEmpty()
            state.dirty || state.checkpointing -> "Saving draft on this device…"
            draft != null && draft.lastCopiedRevision == draft.revision -> "Draft saved on this device · copy saved"
            draft != null -> if (externalResult == null) "Draft saved on this device · original unchanged"
                else activity.getString(R.string.markdown_edit_result_draft_saved)
            !state.hydrated -> "Loading drafts…"
            else -> if (externalResult == null) "Source edits stay on this device until you save a copy."
                else activity.getString(R.string.markdown_edit_result_retained_until_return)
        }
        val recoveryDetails = state.recoveryError?.let { primary ->
            val issues = state.recoveryInspection?.issues.orEmpty().joinToString("\n") { "${it.entryName}: ${it.message}" }
            listOf(primary, "Inspection reads verified committed drafts without changing them.", issues).filter { it.isNotBlank() }.joinToString("\n")
        }
        val returnedDetails = state.returnedPicker?.let {
            "A returned picker result is retained in this open editor. No automatic continuation was started.\nRequest: ${it.requestId}\nDestination: ${it.destination ?: "Picker cancelled"}"
        }
        val retiredDetails = state.retiredPickerResult?.let {
            "The earlier picker result was dismissed after checking its recorded outcome. This check did not open, change or remove the selected file.\nRequest: ${it.requestId}\nDestination: ${it.destination ?: "Picker cancelled"}\nRecorded outcome: ${it.recordedState}"
        }
        val failure = listOfNotNull(recoveryDetails, state.error, returnedDetails, retiredDetails, inputBindingDiagnostics)
            .takeIf { it.isNotEmpty() }?.joinToString("\n\n")
            ?: state.pendingCopy?.message ?: draft?.attempt?.takeIf {
            it.state == MarkdownCopyState.FAILED || it.state == MarkdownCopyState.UNKNOWN
        }?.let { listOfNotNull(it.message, it.destination?.let { uri -> "Destination: $uri" }).joinToString("\n") }
        val previewWarnings = state.preview?.takeIf { state.previewVisible }?.warnings
            ?.takeIf { it.isNotEmpty() }?.joinToString("\n")
        val diagnostics = listOfNotNull(failure, previewWarnings).takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        val compactStatus = if (showingDocument && failure == null) when (progressText) {
            "Saving draft on this device…" -> "Saving draft…"
            "Draft saved on this device · copy saved" -> "Saved · Copy saved"
            "Draft saved on this device · original unchanged" -> "Saved · Original unchanged"
            else -> null
        } else null
        draftStatus.visibility = if (compactStatus != null) View.VISIBLE else View.GONE
        if (draftStatus.text.toString() != compactStatus.orEmpty()) draftStatus.text = compactStatus.orEmpty()
        draftStatus.contentDescription = compactStatus?.let { progressText }
        status.visibility = if (compactStatus == null) View.VISIBLE else View.GONE
        if (status.text.toString() != progressText) status.text = progressText
        // Keep one selectable diagnostic buffer while disclosure and viewport size change.
        if (!TextUtils.equals(errorText.text, diagnostics.orEmpty())) errorText.text = diagnostics.orEmpty()
        val diagnosticLines = if (detailsVisible) Int.MAX_VALUE else 2
        if (errorText.maxLines != diagnosticLines) errorText.maxLines = diagnosticLines
        val diagnosticEllipsize = if (detailsVisible) null else TextUtils.TruncateAt.END
        if (errorText.ellipsize != diagnosticEllipsize) errorText.ellipsize = diagnosticEllipsize
        errorText.visibility = if (failure != null || detailsVisible && previewWarnings != null) View.VISIBLE else View.GONE
        detailsButton.visibility = if (diagnostics != null) View.VISIBLE else View.GONE
        detailsButton.bindReaderAction(palette, text = if (detailsVisible) "Hide details" else "Show details")
        retryButton.visibility = if (retryNeeded(state)) View.VISIBLE else View.GONE
        retryButton.bindReaderAction(palette, text = if (!state.writesReady) "Retry recovery" else "Retry",
            enabled = canAct && retryAvailable(state))
        cancelButton.visibility = if (state.writingCopy) View.VISIBLE else View.GONE
        stopPickerButton.visibility = if (state.writesReady && state.pendingCopy?.state == MarkdownCopyState.AWAITING_PICKER && !state.copyReceiptPending) View.VISIBLE else View.GONE
        reviewedButton.visibility = if (state.writesReady && needsReview) View.VISIBLE else View.GONE
        reviewDraftButton.visibility = if (state.pendingCopy?.state == MarkdownCopyState.UNKNOWN &&
            draft?.id != state.pendingCopy.draftId) View.VISIBLE else View.GONE
        receiptButton.visibility = if (state.writesReady && state.copyReceiptPending && !state.writingCopy) View.VISIBLE else View.GONE
        reloadButton.visibility = if (!state.readOnly && state.canReloadSavedDraft) View.VISIBLE else View.GONE
        reloadButton.bindReaderAction(palette, enabled = canAct && !leaving && !state.readOnly)
        reviewedButton.bindReaderAction(palette, enabled = canAct && state.writesReady)
        receiptButton.bindReaderAction(palette, enabled = canAct && state.writesReady)
        stopPickerButton.bindReaderAction(palette, enabled = canAct && state.writesReady &&
            state.returnedPicker?.requestId != state.pendingCopy?.requestId && !state.retiringReturnedPicker)
        retainedButton.visibility = if (draft != null && (state.recoveryListing || state.recoveryDraft != null)) View.VISIBLE else View.GONE
        retainedButton.bindReaderAction(palette, enabled = canAct && !leaving)
        returnedPickerButton.visibility = if (state.writesReady && state.returnedPicker != null) View.VISIBLE else View.GONE
        returnedPickerButton.bindReaderAction(palette,
            text = if (state.returnedPicker?.destination == null) "Confirm picker cancellation" else "Save to selected file",
            enabled = canAct && state.writesReady && !state.writingCopy && !leaving &&
                !state.copyReceiptPending && !state.retiringReturnedPicker && state.returnedPicker?.requestId == state.pendingCopy?.requestId)
        reviewPickerButton.visibility = if (state.writesReady && state.returnedPicker != null) View.VISIBLE else View.GONE
        reviewPickerButton.bindReaderAction(palette, enabled = canAct && !leaving && !state.writingCopy && !state.preparingCopy &&
            !state.copyReceiptPending && !state.retiringReturnedPicker)
        messages.visibility = if (!state.writesReady || state.recoveryListing && draft != null || state.recoveryDraft != null && draft != null || diagnostics != null || state.pendingCopy != null || needsReview || state.copyReceiptPending ||
            state.canReloadSavedDraft) View.VISIBLE else View.GONE
        val currentEditor = ownsEditorBinding(state)
        editor.visibility = if (showingDocument && !state.readOnly && !state.previewVisible && currentEditor) View.VISIBLE else View.GONE
        editor.isEnabled = canAct && (!leaving || settlingInput) && !state.readOnly && currentEditor
        editorFocusIndicator.visibility = if (editor.visibility == View.VISIBLE && editor.isEnabled && editor.hasFocus()) View.VISIBLE else View.GONE
        refreshHistoryButtons()
        val showRenderedText = showingDocument && (state.readOnly || state.previewVisible)
        preview.visibility = if (showRenderedText) View.VISIBLE else View.GONE
        draftList.visibility = if (!showingDocument && rows.isNotEmpty()) View.VISIBLE else View.GONE
        emptyDrafts.visibility = if (!showingDocument && rows.isEmpty()) View.VISIBLE else View.GONE
        emptyDrafts.applyPalette(palette)
        emptyDrafts.text = if (!state.writesReady && state.hydrated) "No verified saved drafts are available to read. Retry recovery; any current text remains in this editor."
            else if (!state.hydrated) "Loading drafts…"
            else if (state.draftChoiceRequired) "No matching drafts are available. Choose All drafts to review saved drafts."
            else "No drafts yet. Open a Markdown document and choose Edit."
        val rawSource = state.readOnly && !state.previewVisible
        val kind = if (rawSource) MarkdownTextViewportKind.SOURCE else MarkdownTextViewportKind.PREVIEW
        val visible = allowed() && showRenderedText
        if (!visible || viewportBinding?.let(model::ownsTextViewport) != true) {
            releaseViewport()
            viewportBinding = if (visible) model.bindTextViewport(state.previewKey, kind) else null
        }
        // Request keys still retire stale work; unchanged content keeps its own viewport.
        // Synchronous stop/layout callbacks during binding cannot replace that anchor.
        bindingViewport = true
        try {
            preview.bind(NativeReaderTextState(state.previewKey, if (rawSource) state.displayedText else state.preview?.plainText,
                if (rawSource) null else state.preview,
                state.previewLoading, model.textViewportPosition(kind), colors.content, colors.background, "",
                visible, ThemeSettings().resolved(colors.dark)))
        } finally { bindingViewport = false }
        if (!showingDocument && boundRows != rows) {
            draftRows.replace(rows)
            boundRows = rows
        }
        restoreSourceFocus(state)
    }

    private inner class DraftHolder(val group: NativeSurface, val open: NativeSettingsRow,
        val chevron: ImageView) : RecyclerView.ViewHolder(group) {
        var draftId: String? = null
    }
    private inner class DraftRows : RecyclerView.Adapter<DraftHolder>() {
        private var rows = emptyList<MarkdownDraftSummary>()
        private val identities = HashMap<String, Long>()
        private var nextIdentity = 1L
        init { setHasStableIds(true) }
        fun replace(value: List<MarkdownDraftSummary>) {
            rows = value
            value.forEach { identities.getOrPut(it.id) { nextIdentity++ } }
            notifyDataSetChanged()
        }
        override fun getItemCount() = rows.size
        override fun getItemId(position: Int) = requireNotNull(identities[rows[position].id])
        private fun surfaceStyle() = NativeSurfaceStyle(colors.field, cornerRadiusDp = 16f,
            outlineColor = palette.outline, outlineWidthDp = 1f)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DraftHolder {
            val open = NativeSettingsRow(activity, palette, NativeSettingsRowStyle(
                minHeightDp = 72f, horizontalPaddingDp = 12f, verticalPaddingDp = 12f,
                cornerRadiusDp = 16, titleTextStyle = NativeTextStyle(16f, 24f, 500),
                detailTextStyle = NativeTextStyle(13f, 18f), detailGapDp = 4f))
            val chevron = ImageView(activity).apply {
                setImageDrawable(AllDocAppearance.foregroundIcon(this,
                    activity.getDrawable(R.drawable.ic_reader_chevron_right)?.mutate()?.apply {
                        isAutoMirrored = true
                    }, palette))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isFocusable = false; isClickable = false
            }
            open.setAccessory(chevron, FrameLayout.LayoutParams(dp(24), dp(24)))
            val group = NativeSurface(activity, surfaceStyle()).apply {
                AllDocAppearance.bindSurface(this, palette, surfaceStyle())
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
                addView(open, FrameLayout.LayoutParams(-1, -2))
            }
            return DraftHolder(group, open, chevron)
        }
        override fun onBindViewHolder(holder: DraftHolder, position: Int) {
            val row = rows[position]
            if (holder.draftId != row.id) {
                holder.open.cancelPendingInputEvents()
                holder.open.isPressed = false
            }
            holder.draftId = row.id
            AllDocAppearance.bindSurface(holder.group, palette, surfaceStyle())
            holder.open.applyPalette(palette)
            AllDocAppearance.bindForegroundIcon(holder.chevron.drawable, palette)
            holder.chevron.setColorFilter(palette.muted)
            val writesReady = model.state.value.writesReady
            val notCopied = writesReady && row.recoveryMessage == null && row.copiedRevision != row.revision
            val description = if (!writesReady) "Verified saved source · Read only"
                else if (row.recoveryMessage != null) "Previous copy needs review · draft preserved"
                else if (row.copiedRevision == row.revision) "Copy saved"
                else "Not copied"
            val updated = row.updatedAtMillis?.takeIf { it > 0L }?.let { millis ->
                val date = Date(millis)
                activity.getString(R.string.markdown_draft_updated,
                    DateFormat.getDateFormat(activity).format(date), DateFormat.getTimeFormat(activity).format(date))
            }
            val detail = listOfNotNull("Version ${row.revision} · $description", updated).joinToString("\n")
            holder.open.bind(row.name, detail, onClick = {
                val currentPosition = holder.bindingAdapterPosition
                if (allowed() && !leaving && currentPosition != RecyclerView.NO_POSITION &&
                    rows.getOrNull(currentPosition)?.id == holder.draftId)
                    model.openDraft(rows[currentPosition].id)
            })
            if (notCopied) {
                holder.open.contentDescription = "${row.name}, " + listOfNotNull(
                    "Version ${row.revision} · Unsaved to a document · stored on this device", updated,
                ).joinToString("\n")
            }
        }
        override fun onViewRecycled(holder: DraftHolder) {
            holder.open.cancelPendingInputEvents()
            holder.open.isPressed = false
            holder.open.bind("", onClick = null)
            holder.draftId = null
            super.onViewRecycled(holder)
        }
    }
    private fun returnEdits(current: MarkdownEditState) {
        val actions = externalResult ?: return
        val draft = current.draft ?: return
        if (!editor.historySettled) {
            model.reportInputFailure(activity.getString(R.string.markdown_edit_result_finish_composition))
            return
        }
        if (!TextUtils.equals(editor.editableText, current.text)) {
            model.reportInputFailure(activity.getString(R.string.markdown_edit_result_editor_catching_up))
            return
        }
        val admission = current.editorAdmission
        val selection = editor.selectionStart to editor.selectionEnd
        rememberViewport()
        leaving = true
        render(current)
        if (!editor.bindSession(null, admission)) {
            leaving = false
            reportInputBindingFailure()
            render(model.state.value)
            return
        }
        model.releaseEditorHistoryField(historyField)
        scope.launch {
            var delivered = false
            try {
                if (!model.flushForLeave() || !allowed()) return@launch
                val snapshot = model.resultSnapshot(draft.id, admission)
                if (snapshot == null) {
                    model.reportInputFailure(activity.getString(R.string.markdown_edit_result_draft_changed))
                    return@launch
                }
                // The publisher checks this same snapshot immediately before its durable publication.
                val published = actions.publish(snapshot)
                if (!published) {
                    model.reportInputFailure(activity.getString(R.string.markdown_edit_result_return_incomplete))
                } else if (!model.ownsResultSnapshot(snapshot) || !allowed()) {
                    model.reportInputFailure(activity.getString(R.string.markdown_edit_result_return_interrupted))
                } else {
                    actions.onPublished()
                    delivered = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                model.reportResultFailure(failure)
            } catch (_: OutOfMemoryError) {
                model.reportInputFailure(activity.getString(R.string.markdown_edit_result_return_memory))
            } finally {
                leaving = delivered
                if (!disposed) {
                    val latest = model.state.value
                    if (!delivered && latest.draft?.id == draft.id && latest.editorAdmission == admission) {
                        savedDraft = draft.id
                        savedSelection = selection.takeIf { latest.text == current.text }
                        boundDraft = null; boundAdmission = -1L
                    }
                    render(latest)
                }
            }
        }
    }

    private var managedLeave: ManagedLeave? = null
    private var settlingInput = false

    // A refusal fence for the Window, never proof of editor leave or permission
    // to consume an incoming occurrence. Includes accepted ordinary Back work.
    internal val hasLeaveCommitment: Boolean
        get() = leaving || managedLeave != null || allowPop

    /** Reserve this exact physical editor for a retained Activity attempt. The caller must
     * install its ticket before start(); a synchronous checkpoint can answer immediately.
     */
    internal fun holdManagedLeave(mounted: () -> Boolean, fence: () -> Boolean,
        answer: (Boolean) -> Unit): ManagedLeave? {
        if (!allowed() || leaving || managedLeave != null || externalResult != null ||
            reloadDialog != null || pickerReviewDialog != null || !editor.isShown) return null
        val identity = model.managedLeaveIdentity(historyField) ?: return null
        val hold = ManagedLeave(identity, mounted, fence, answer)
        managedLeave = hold
        leaving = true // reserve Back/route ownership before either caller predicate
        try {
            if (!hold.reserved()) { hold.release(); return null }
            return hold
        } catch (failure: Throwable) {
            try { hold.release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    internal fun publicationFence(): java.util.function.BooleanSupplier? = managedLeave

    internal inner class ManagedLeave internal constructor(
        private val original: MarkdownEditModel.ManagedLeaveIdentity,
        private val mounted: () -> Boolean, private val fence: () -> Boolean,
        private val answer: (Boolean) -> Unit,
    ) : java.util.function.BooleanSupplier {
        private var identity: MarkdownEditModel.ManagedLeaveIdentity? = null
        private var waiter: Job? = null
        private var started = false
        private var released = false
        private var replied = false
        private var approved = false
        private var taken = false
        private var failureReported = false

        private fun owns(): Boolean = !released && managedLeave === this && allowed() && editor.isShown &&
            reloadDialog == null && pickerReviewDialog == null && mounted() && fence() &&
            !released && managedLeave === this && allowed() && editor.isShown &&
            reloadDialog == null && pickerReviewDialog == null
        internal fun reserved(): Boolean = owns()
        private fun current(): Boolean = owns() && identity?.let(model::managedLeaveCurrent) == true

        fun start() {
            try { begin() }
            catch (failure: Throwable) {
                try { release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        private fun begin() {
            if (started || released) return
            started = true
            val inputSettled = if (!owns() || !model.managedLeaveCurrent(original) || !owns()) false else {
                settlingInput = true
                try {
                    render(model.state.value) // an unchanged hold may have been rendered disabled
                    owns() && model.managedLeaveCurrent(original) && owns() &&
                        editor.settleForLeave(original.draft, original.admission)
                } finally { settlingInput = false }
            }
            if (!inputSettled) {
                reply(false); return
            }
            val settled = model.managedLeaveIdentity(historyField)
            if (settled == null || !original.sameDestination(settled) ||
                !TextUtils.equals(editor.editableText, settled.text) || !owns()) {
                reply(false); return
            }
            identity = settled
            rememberViewport()
            leaving = true
            render(model.state.value)
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val saved = try { current() && model.settleManagedLeave(settled, ::current) && current() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { release(); throw cancelled }
                catch (failure: Exception) {
                    // A caller predicate may be the failure. Do not call it
                    // again while retiring this exact, still-unanswered hold.
                    release()
                    return@launch
                }
                reply(saved)
            }
            waiter = job
            job.start()
        }

        private fun reply(value: Boolean) {
            if (released || replied || managedLeave !== this) return
            val decision = try {
                value && current() && identity?.let(model::managedCheckpointDrained) == true
            } catch (failure: Exception) {
                release()
                return
            }
            if (released || replied || managedLeave !== this) return
            replied = true
            approved = decision
            try { answer(approved) }
            catch (failure: Throwable) {
                try { release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        /** Compare-and-consume is separate from enqueuing the asynchronous decision. */
        fun consume(): Boolean {
            if (taken || !replied || !approved || !current() ||
                identity?.let(model::managedCheckpointDrained) != true) return false
            taken = true
            return true
        }
        override fun getAsBoolean(): Boolean = taken && approved && current() &&
            identity?.let(model::managedCheckpointDrained) == true

        /** Notice for this already consumed leave only. Not input/open authority.
         * Native finish revoked its proof on admission failure, so never reuse that
         * proof as a success decision. Check the actual editor and receiving epoch
         * instead; old A cannot overwrite the notice or request of B.
         */
        fun reportAdmissionFailure(message: String, currentNotice: () -> Boolean): Boolean {
            val settled = identity ?: return false
            fun local() = taken && approved && !released && !failureReported && managedLeave === this &&
                allowed() && editor.isShown && reloadDialog == null && pickerReviewDialog == null
            if (!local() || !model.managedCheckpointDrained(settled) || !mounted() ||
                !currentNotice() || !local() || !model.managedCheckpointDrained(settled)) return false
            failureReported = true // spend before the existing StateFlow/renderer can reenter
            model.reportInputFailure(message)
            return true
        }

        fun release() {
            if (released) return
            released = true
            val unanswered = !replied
            replied = true
            val job = waiter; waiter = null
            val owned = managedLeave === this
            if (owned) { managedLeave = null; leaving = false }
            try { job?.cancel() } // not the model's accepted checkpoint writer
            finally {
                try { if (owned && !disposed) render(model.state.value) }
                finally { if (unanswered) answer(false) }
            }
        }
    }

    internal suspend fun prepareExternalOpen(): Boolean {
        fun available() = allowed() && reloadDialog == null && pickerReviewDialog == null
        if (!available() || leaving) return false
        rememberViewport()
        leaving = true
        render(model.state.value)
        return try {
            model.prepareExternalOpen() && available()
        } finally {
            leaving = false
            if (!disposed) render(model.state.value)
        }
    }

    override fun handleBack(): Boolean {
        managedLeave?.let { it.release(); return true } // withdraw this waiter; keep the edited document
        if (externalResult != null && leaving) return true
        reloadDialog?.takeIf { it.isShowing }?.let { it.dismiss(); return true }
        pickerReviewDialog?.takeIf { it.isShowing }?.let { it.dismiss(); return true }
        if (allowPop) { allowPop = false; return false }
        rememberViewport()
        if (model.state.value.previewVisible) { model.showPreview(false); return true }
        if (model.state.value.recoveryDraft != null) { model.showRecoveryDrafts(); return true }
        if (model.state.value.recoveryListing && model.state.value.draft != null) { model.showRetainedText(); return true }
        if (leaving) return true
        val ownsBack = captureBackOwner()
        val destination = model.backIdentity()
        leaving = true // reserve before IME callbacks; nested Back cannot start another leave
        if (externalResult == null) {
            var settled = false
            try {
                settled = allowed() && ownsBack() && model.backDestinationCurrent(destination) &&
                    settleSourceForBack() && model.backDestinationCurrent(destination) && allowed() && ownsBack()
            } finally {
                if (!settled) { leaving = false; if (!disposed) render(model.state.value) }
            }
            if (!settled) return true
        }
        val settled = model.backIdentity()
        fun current(): Boolean = destination.sameDestination(settled) && model.backContentCurrent(settled) &&
            allowed() && ownsBack() && model.backContentCurrent(settled)
        render(model.state.value)
        scope.launch {
            try {
                val saved = current() &&
                    (if (externalResult == null) model.prepareExternalOpen() else model.flushForLeave())
                if (saved && current()) { allowPop = true; onBack() }
            }
            finally { leaving = false; if (!disposed) render(model.state.value) }
        }
        return true
    }
    /** Queued Shell navigation consumes its receipt directly, not a synthetic second Back. */
    internal fun deferBackPop() { allowPop = false }

    private fun settleSourceForBack(): Boolean {
        val before = model.state.value
        val draft = before.draft ?: return true
        if (!before.showingDocument || before.readOnly || before.previewVisible) return true
        if (!ownsEditorBinding(before) || editor.visibility != View.VISIBLE) return false
        settlingInput = true
        return try {
            // Render/reentrant model notifications must not disable the original connection
            // before its composition and accepted batches settle. Never drain a replacement.
            render(before)
            allowed() && editor.settleForLeave(draft.id, before.editorAdmission) &&
                model.state.value.let { after ->
                    after.draft?.id == draft.id && after.editorAdmission == before.editorAdmission &&
                        editor.text?.toString().orEmpty() == after.text
                }
        } finally { settlingInput = false }
    }

    override fun saveState(out: Bundle) {
        val pending = mountedPresentation
        val loading = model.state.value
        if (pending != null && (!loading.hydrated || loading.loading || loading.recoveryChecking)) {
            out.putAll(pending) // original presentation-only bundle, no attempt/URI/approval
            model.requestCheckpoint()
            return
        }
        rememberViewport()
        out.remove("markdownDraft"); out.remove("markdownSelectionStart"); out.remove("markdownSelectionEnd")
        out.remove("markdownSourceFocusAdmission")
        val current = model.state.value
        val focus = ownedSourceFocus(current) ?: stoppedSourceFocus?.takeIf {
            !started && active && !current.readOnly && !current.previewVisible &&
                current.draft?.id == it.draftId && current.editorAdmission == it.admission
        }
        focus?.let { out.putLong("markdownSourceFocusAdmission", it.admission) }
        current.draft?.id?.let { id ->
            out.putString("markdownDraft", id)
            val selection = if (editor.inputBindingAvailable && boundDraft == id && boundAdmission == current.editorAdmission)
                editor.selectionStart to editor.selectionEnd
            else savedSelection.takeIf { savedDraft == id }
            selection?.let {
                out.putInt("markdownSelectionStart", it.first); out.putInt("markdownSelectionEnd", it.second)
            }
        }
        model.requestCheckpoint()
    }
    /** Recreated receiving-Activity presentation, never a navigation instruction.
     * Hydration uses the existing model path. A replaced draft consumes this snapshot without
     * reopening it; only the currently admitted draft may receive its selection/focus metadata.
     */
    internal fun restoreMountedState(saved: Bundle) {
        if (disposed) return
        mountedPresentation = Bundle(saved)
        restoreMountedPresentation()
    }

    private fun restoreMountedPresentation() {
        val saved = mountedPresentation ?: return
        val state = model.state.value
        if (!state.hydrated || state.loading || state.recoveryChecking) return
        mountedPresentation = null // consume before selection/focus callbacks can reenter
        val id = saved.getString("markdownDraft") ?: return
        if (state.draft?.id != id || state.recoveryListing || state.recoveryDraft != null) return
        restoreState(saved, navigate = false)
    }

    override fun restoreState(saved: Bundle) = restoreState(saved, navigate = true)

    private fun restoreState(saved: Bundle, navigate: Boolean) {
        if (!navigate && model.state.value.draft?.id != saved.getString("markdownDraft")) return
        pendingSourceFocus = saved.getString("markdownDraft")?.takeIf {
            saved.containsKey("markdownSourceFocusAdmission")
        }?.let { SourceFocus(it, saved.getLong("markdownSourceFocusAdmission")) }
        saved.getString("markdownDraft")?.let {
            savedDraft = it
            savedSelection = if (saved.containsKey("markdownSelectionStart") && saved.containsKey("markdownSelectionEnd"))
                saved.getInt("markdownSelectionStart") to saved.getInt("markdownSelectionEnd") else null
            val current = model.state.value
            if (current.draft?.id != it) { if (navigate) model.openDraft(it) }
            else if (editor.inputBindingAvailable && boundDraft == it && boundAdmission == current.editorAdmission && savedSelection != null) {
                val selection = requireNotNull(savedSelection)
                editor.setSelection(selection.first.coerceIn(0, editor.length()), selection.second.coerceIn(0, editor.length()))
                savedDraft = null; savedSelection = null
            }
        }
        restoreSourceFocus(model.state.value)
    }
    override fun dispose() {
        mountedPresentation = null
        pendingSourceFocus = null; stoppedSourceFocus = null
        editor.removeOnAttachStateChangeListener(sourceFocusAttachment)
        rememberViewport(); releaseViewport()
        disposed = true; active = false
        managedLeave?.release()
        retainedInStack = false
        if (fontInteractionBound && !activity.isChangingConfigurations) model.endDocumentFontInteraction(onFontInteraction)
        model.releaseEditorHistoryField(historyField)
        if (!editor.bindSession(null, -1L)) reportInputBindingFailure()
        model.requestCheckpoint()
        reloadDialog?.dismiss(); reloadDialog = null; updateReloadPalette = null
        pickerReviewDialog?.dismiss(); pickerReviewDialog = null; updatePickerReviewPalette = null
        progressSlot.show(null)
        editButton.close(); previewButton.close()
        commandButtons.forEach { it.close() }; saveButton.close()
        routeOwner.lifecycle.removeObserver(observer); collector.cancel(); preview.dispose(); scope.cancel()
    }
    private fun ownedSourceFocus(state: MarkdownEditState): SourceFocus? {
        val draft = state.draft ?: return null
        return if (active && !disposed && !state.readOnly && !state.previewVisible &&
            editor.visibility == View.VISIBLE && editor.hasFocus() && editor.inputBindingAvailable &&
            boundDraft == draft.id && boundAdmission == state.editorAdmission)
            SourceFocus(draft.id, state.editorAdmission) else null
    }

    private fun restoreSourceFocus(state: MarkdownEditState) {
        val pending = pendingSourceFocus ?: return
        if (disposed || !editor.inputBindingAvailable) { pendingSourceFocus = null; return }
        if (!state.hydrated || state.loading || state.recoveryChecking) return
        if (state.readOnly || state.previewVisible || state.draft?.id != pending.draftId ||
            state.editorAdmission != pending.admission) { pendingSourceFocus = null; return }
        // Construction/restore precede attachment and the host's active bind. Wait for those
        // existing callbacks, never post a later focus request that could outlive this owner.
        if (!allowed() || leaving || !editor.isAttachedToWindow || !editor.isShown || !editor.isEnabled ||
            boundDraft != pending.draftId || boundAdmission != pending.admission) return
        val focused = activity.currentFocus
        pendingSourceFocus = null
        if (focused == null || focused === editor) editor.requestFocus()
    }

    private fun reportInputBindingFailure() {
        val failure = editor.inputBindingFailure ?: return
        if (inputBindingDiagnostics == null) inputBindingDiagnostics =
            "The previous keyboard connection could not finish. Editing is unavailable in this view; go back and reopen the editor. " +
                "Your retained source has not been replaced.\n\n" + failure.stackTraceToString()
        // A disposed route no longer owns the notice, even if a recreated editor has the same admission.
        if (disposed) return
        if (!inputBindingNoticeReported) {
            inputBindingNoticeReported = true
            model.reportInputFailure("The keyboard connection could not finish. Go back and reopen the editor; your current text is retained.")
        }
    }

    private fun historyActionsAllowed(): Boolean {
        val state = model.state.value
        return allowed() && !leaving && !syncing && !state.loading && state.writesReady &&
            !state.readOnly && !state.recoveryListing && !state.previewVisible &&
            state.draft != null && boundDraft == state.draft.id && boundAdmission == state.editorAdmission &&
            editor.visibility == View.VISIBLE && editor.isEnabled && editor.inputBindingAvailable &&
            editor.historySettled && editor.nativeHistoryDisabled
    }

    private fun refreshHistoryButtons() {
        val enabled = historyActionsAllowed()
        undoButton.bindReaderAction(palette, enabled = enabled && model.canUndoEditorHistory)
        redoButton.bindReaderAction(palette, enabled = enabled && model.canRedoEditorHistory)
    }

    private fun replayHistory(direction: MarkdownEditHistory.Direction) {
        if (!historyActionsAllowed()) return
        val editable = editor.editableText
        val beforeText = model.state.value.text
        if (!TextUtils.equals(editable, beforeText)) {
            model.invalidateEditorHistory(historyField, null, "Undo is unavailable while the editor catches up. Your text is preserved.")
            refreshHistoryButtons()
            return
        }
        val replay = model.prepareEditorHistoryReplay(historyField, direction) ?: run {
            refreshHistoryButtons(); return
        }
        try {
            val ran = editor.withHistoryReplay {
                try {
                    val end = replay.start.toLong() + replay.removed.length
                    if (replay.start < 0 || end > editable.length ||
                        !TextUtils.equals(editable.subSequence(replay.start, end.toInt()), replay.removed)) {
                        model.abandonEditorHistoryReplay(historyField, replay)
                        return@withHistoryReplay
                    }
                    // Keep the codec filter and ordinary retainEditorCommit watcher active.
                    editable.replace(replay.start, end.toInt(), replay.inserted)
                    // Validate the model's existing immutable string once; rejected input keeps its cursor.
                    val acceptedText = model.state.value.text
                    if (TextUtils.equals(editable, acceptedText) &&
                        model.validateEditorHistoryReplay(historyField, replay, acceptedText) &&
                        replay.selection.start in 0..editable.length && replay.selection.end in 0..editable.length)
                        editor.setSelection(replay.selection.start, replay.selection.end)
                    finishHistoryReplayFromField(replay)
                } catch (_: RuntimeException) {
                    // A replacement may already be retained. Never roll accepted text back.
                    finishHistoryReplayFromField(replay)
                }
            }
            if (!ran) model.abandonEditorHistoryReplay(historyField, replay)
        } catch (_: OutOfMemoryError) {
            model.abandonEditorHistoryReplay(historyField, replay)
        } catch (_: RuntimeException) {
            model.abandonEditorHistoryReplay(historyField, replay)
        } finally { refreshHistoryButtons() }
    }

    private fun finishHistoryReplayFromField(replay: MarkdownEditModel.EditorHistoryReplay) {
        val acceptedText = model.state.value.text
        if (TextUtils.equals(editor.editableText, acceptedText))
            model.finishEditorHistoryReplay(historyField, replay, acceptedText,
                MarkdownEditHistory.Selection(editor.selectionStart, editor.selectionEnd))
        else model.abandonEditorHistoryReplay(historyField, replay)
    }

    private fun rememberViewport() {
        val binding = viewportBinding ?: return
        if (allowed() && !bindingViewport && model.ownsTextViewport(binding))
            model.rememberTextViewport(binding, preview.captureInteractionViewport())
    }
    private fun releaseViewport() {
        viewportBinding?.let(model::releaseTextViewport)
        viewportBinding = null
    }
    private fun allowed() = active && started && !disposed
    private fun ownsEditorBinding(state: MarkdownEditState) = editor.inputBindingAvailable && state.draft != null &&
        boundDraft == state.draft.id && boundAdmission == state.editorAdmission
    private fun needsCopyReview(state: MarkdownEditState) = state.draft?.attempt?.let {
        it.state == MarkdownCopyState.UNKNOWN && !it.uncertaintyAcknowledged
    } == true
    private fun canSave(state: MarkdownEditState) = allowed() && !leaving && !state.loading && !state.readOnly &&
        !state.recoveryListing && !state.preparingCopy && state.pendingCopy == null && !state.writingCopy &&
        !needsCopyReview(state) && !state.copyReceiptPending && state.returnedPicker == null &&
        !state.retiringReturnedPicker && ownsEditorBinding(state)
    private fun retryNeeded(state: MarkdownEditState) = !state.writesReady ||
        state.error != null && !state.writingCopy && state.pendingCopy == null &&
            (state.previewVisible || state.draft == null || state.dirty || model.canRetryStoppedCheckpoint)
    private fun retryAvailable(state: MarkdownEditState): Boolean {
        if (state.loading || state.recoveryChecking || !retryNeeded(state)) return false
        // Recovery owns the first branch; a running preview only blocks its own retry.
        return !state.writesReady || state.draftsUnavailable || !state.previewVisible || !state.previewLoading
    }

    private fun showReloadConfirmation() {
        if (!allowed() || reloadDialog != null) return
        val request = model.prepareReloadSavedDraft() ?: return
        var accepted = false
        lateinit var dialog: NativeFloatingDialog
        fun owns() = allowed() && reloadDialog === dialog && dialog.isShowing
        try {
            dialog = NativeFloatingDialog(reloadButton, activity.resources.displayMetrics.density, { dialog.dismiss() }) { context, _, _ ->
                val cancel = readerAction(context, "Cancel", palette) { if (owns()) dialog.dismiss() }
                val confirm = readerAction(context, "Discard and reload", palette) {
                    if (!owns()) return@readerAction
                    accepted = true
                    dialog.dismiss()
                    scope.launch { if (model.reloadSavedDraft(request) && allowed()) editor.requestFocus() }
                }
                confirmationContent(context, "Discard local changes?",
                    "Discard the local changes currently shown in this editor and reload the latest saved draft? The saved draft and original file will not be changed.",
                    cancel, confirm, { updateReloadPalette = it }) {
                    if (reloadDialog === dialog) {
                        reloadDialog = null; updateReloadPalette = null
                        if (allowed() && reloadButton.isShown) reloadButton.requestFocus()
                    }
                    if (!accepted) model.cancelReloadSavedDraft(request)
                }
            }
            reloadDialog = dialog
            showConfirmationWindow(dialog)
        } catch (failure: Exception) {
            try { reloadDialog?.dismiss() } catch (_: Exception) { /* Preserve the initial presentation failure. */ }
            reloadDialog = null; updateReloadPalette = null
            model.cancelReloadSavedDraft(request)
            model.reportInputFailure("Couldn’t show reload confirmation. Your local text is preserved. ${failure.message.orEmpty()}")
        }
    }
    private fun showPickerReview() {
        if (!allowed() || pickerReviewDialog != null) return
        val request = model.prepareReturnedPickerRetirement() ?: return
        var accepted = false
        lateinit var dialog: NativeFloatingDialog
        fun owns() = allowed() && pickerReviewDialog === dialog && dialog.isShowing
        try {
            dialog = NativeFloatingDialog(reviewPickerButton, activity.resources.displayMetrics.density, { dialog.dismiss() }) { context, _, _ ->
                val cancel = readerAction(context, "Cancel", palette) { if (owns()) dialog.dismiss() }
                val confirm = readerAction(context, "Check and dismiss", palette) {
                    if (!owns()) return@readerAction
                    accepted = true
                    dialog.dismiss()
                    scope.launch { model.retireReturnedPicker(request) }
                }
                confirmationContent(context, "Review selected file",
                    "Check the earlier save request before dismissing this file-picker result? This does not save to, change or delete the selected file. If the request is still active or cannot be verified, its result stays available.",
                    cancel, confirm, { updatePickerReviewPalette = it }) {
                    if (pickerReviewDialog === dialog) {
                        pickerReviewDialog = null; updatePickerReviewPalette = null
                        if (allowed() && reviewPickerButton.isShown) reviewPickerButton.requestFocus()
                    }
                    if (!accepted) model.cancelReturnedPickerRetirement(request)
                }
            }
            pickerReviewDialog = dialog
            showConfirmationWindow(dialog)
        } catch (failure: Exception) {
            try { pickerReviewDialog?.dismiss() } catch (_: Exception) { /* Preserve the initial presentation failure. */ }
            pickerReviewDialog = null; updatePickerReviewPalette = null
            model.cancelReturnedPickerRetirement(request)
            model.reportInputFailure("Couldn’t show the selected-file review. Its result is preserved. ${failure.message.orEmpty()}")
        }
    }

    private fun showConfirmationWindow(dialog: NativeFloatingDialog) {
        dialog.window?.let { window ->
            window.setSoftInputMode((window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST) or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        dialog.show()
    }

    private fun confirmationContent(context: Context, title: String, detail: String,
        cancel: NativeMaterialButtonView, confirm: NativeMaterialButtonView,
        onAppearance: (() -> Unit) -> Unit, onDispose: () -> Unit): NativeFloatingDialogContent {
        val recipe = ReverbDesign.appearance.modals.floating
        val widgets = ReverbApplicationWidgets(context, ReverbDesign.windowTheme(
            Density(context), readerFontResolver(context), colors.colorScheme))
        val heading = NativeText(context, palette, widgets.nativeTextStyle(recipe.headlineRole)).apply {
            text = title
            isAccessibilityHeading = true
        }
        val explanation = NativeText(context, palette, widgets.nativeTextStyle(recipe.summaryRole)).apply {
            text = detail
            setPadding(0, dp(recipe.headingGapDp), 0, dp(recipe.headingGapDp))
        }
        val actions = NativeChoiceFlow(context).apply { addView(cancel); addView(confirm) }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(recipe.horizontalPaddingDp), dp(recipe.topPaddingDp),
                dp(recipe.horizontalPaddingDp), dp(recipe.bottomPaddingDp))
            addView(heading); addView(explanation); addView(actions)
        }
        val scroll = NativeScrollIndicatorScrollView(context).apply {
            bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
            addView(column)
        }
        fun style() = AllDocAppearance.floatingSurfaceStyle(colors.colorScheme)
        val surface = object : NativeSurface(context, style(),
            onPaintedSurfaceChanged = { scroll.bindIndicatorUnderlay((it as NativeSurface).paintedTextSurface) }) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val max = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) dp(480)
                    else minOf(dp(480), (MeasureSpec.getSize(widthMeasureSpec) - dp(32)).coerceAtLeast(0))
                super.onMeasure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply {
            AllDocAppearance.bindModalSurface(this, colors.colorScheme, style(), ReverbDesign.appearance)
            scroll.bindIndicatorUnderlay(paintedTextSurface)
            addView(scroll, FrameLayout.LayoutParams(-1, -2))
        }
        val content = FrameLayout(context).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            ViewCompat.setOnApplyWindowInsetsListener(this) { target, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                target.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }
        cancel.isFocusableInTouchMode = true
        cancel.doOnAttach { it.requestFocus() }
        onAppearance {
            scroll.bindIndicator(palette, ReverbDesign.appearance.scrollIndicator)
            AllDocAppearance.bindModalSurface(surface, colors.colorScheme, style(), ReverbDesign.appearance)
            scroll.bindIndicatorUnderlay(surface.paintedTextSurface)
            heading.applyPalette(palette); explanation.applyPalette(palette)
            cancel.bindReaderAction(palette); confirm.bindReaderAction(palette)
        }
        return NativeFloatingDialogContent(content, predictiveMotionTarget = surface,
            bindWindowAccessibility = { ViewCompat.setAccessibilityPaneTitle(it, title) },
            dispose = {
                onDispose()
                cancel.close(); confirm.close()
            })
    }
    private fun dp(value: Int) = dp(value.toFloat())
    private fun dp(value: Float) = (value * activity.resources.displayMetrics.density + .5f).toInt()
    private fun text(value: String, style: NativeTextStyle, role: NativeTextRole = NativeTextRole.CONTENT) =
        NativeText(activity, palette, style, role).apply { text = value }
    private fun modeButton(value: String, action: () -> Unit) = NativeChip(activity, palette,
        NativeChoiceStyle(radiusDp = 16f, outlined = false, selectedOutlined = false,
            visualMinHeightDp = 32f, horizontalPaddingDp = 8f,
            textStyle = NativeTextStyle(14f, 20f, 600),
            normalTextRole = NativeTextRole.MUTED,
            selectedTextRole = NativeTextRole.ACCENT,
            disabledSelectedContent = NativeChoiceColor(NativeTextRole.ACCENT)),
        NativeChoiceSemantics.BUTTON).apply {
        text = value; setOnClickListener { if (allowed() && !leaving) action() }
    }
    private fun button(value: String, primary: Boolean = false,
        style: NativeMaterialButtonStyle = NativeMaterialButtonStyle(12, minimumHeightDp = 48), action: () -> Unit) =
        readerAction(activity, value, palette, primary = primary, style = style) { if (allowed() && !leaving) action() }
    private fun iconButton(label: String, drawable: Int, radiusDp: Float = 20f, action: () -> Unit) =
        readerAction(activity, "", palette, style = NativeMaterialButtonStyle(0, minimumWidthDp = 48,
            minimumHeightDp = 48, iconSizeDp = 24, radiusDp = radiusDp, showLabel = false), onClick = action).apply {
        setLeadingIcon(activity.getDrawable(drawable)?.mutate())
        contentDescription = label; tooltipText = label
    }
}
