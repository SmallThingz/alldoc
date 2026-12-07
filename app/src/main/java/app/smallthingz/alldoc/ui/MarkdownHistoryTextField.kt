package app.smallthingz.alldoc.ui

import android.annotation.TargetApi
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.HandwritingGesture
import android.view.inputmethod.PreviewableHandwritingGesture
import android.view.inputmethod.TextAttribute
import android.widget.Scroller
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.editing.MarkdownSourceCodec
import smallthingz.ui.alldoc.AllDocApi28MarkdownCaret
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.controls.ControlPalette
import java.util.concurrent.Executor
import java.util.function.IntConsumer

/** Observes accepted replacements; the route still owns normal model publication and filtering. */
internal open class MarkdownHistoryTextField(
    context: Context,
    palette: ControlPalette,
    style: NativeTextFieldStyle,
) : NativeTextField(
    AllDocApi28MarkdownCaret.historyContext(
        context, R.style.AllDocMarkdownHistoryTheme, R.style.AllDocMarkdownHistoryCaretTheme,
    ),
    palette,
    style,
    AllDocAppearance::foregroundIcon,
) {
    enum class MergeHint { NONE, INSERT, BACKSPACE, FORWARD_DELETE }
    data class Selection(val start: Int, val end: Int)
    data class Mutation(val beforeLength: Int, val start: Int, val removed: String,
        val inserted: String, val beforeSelection: Selection, val afterSelection: Selection,
        val mergeHint: MergeHint)

    var onMutationStart: (() -> Any?)? = null
    var onMutationSettled: ((Any, Mutation) -> Unit)? = null
    var onBoundary: (() -> Unit)? = null
    var onHistoryInvalidated: ((Any?, String) -> Unit)? = null
    var onHistoryCommand: ((Boolean) -> Unit)? = null
    var onAvailabilityChanged: (() -> Unit)? = null

    private data class Session(val draftId: String, val admission: Long, val editable: Editable, val generation: Long)
    private data class OperationEntry(val session: Session, val connection: Long, val selection: Selection)
    private data class Pending(val session: Session, val connection: Long, val anchor: Any,
        val beforeLength: Int, val beforeSelection: Selection, var start: Int,
        var removed: String, var inserted: String, var complex: Boolean)
    private data class Capture(val session: Session, val connection: Long, val anchor: Any,
        val beforeLength: Int, val beforeSelection: Selection, val start: Int, val removed: String,
        val unionStart: Int, val unionBefore: String?, val prior: Pending?)

    // EditText invokes overridable methods during its constructor.
    private var ready = false
    private var session: Session? = null
    private var generation = 0L
    private var connection = 0L
    private var activeConnection: Connection? = null
    private var inputRetirementFailure: RuntimeException? = null
    private var pending: Pending? = null
    private var capture: Capture? = null
    private var openingAnchor: Any? = null
    private var operationEntry: OperationEntry? = null
    private var operationDepth = 0
    private var isolatedOperationDepth = 0
    private var batchDepth = 0
    private var bindingDepth = 0
    private var replayDepth = 0
    private var awaitingPublication = false
    private var lastSelection = Selection(-1, -1)
    private var selectionRequestEpoch = 0L
    private var textMutationEpoch = 0L
    private var selectionDepth = 0
    private var deferredSelectionBoundary = false
    private var lastAvailability = false
    private var lastSettledAt = 0L
    private var suppliedScroller = false
    private var revealMinimumY = 0
    private var revealMaximumY = -1
    private val api28Caret = AllDocApi28MarkdownCaret.attach(this, palette)

    val nativeHistoryDisabled: Boolean = this.context.obtainStyledAttributes(
        null, intArrayOf(android.R.attr.allowUndo), android.R.attr.editTextStyle, 0,
    ).let { values -> try { !values.getBoolean(0, true) } finally { values.recycle() } }

    val historySettled: Boolean
        get() = ready && inputBindingAvailable && sessionMatches() && nativeHistoryDisabled && isEnabled &&
            pending == null && capture == null && operationDepth == 0 && batchDepth == 0 &&
            bindingDepth == 0 && replayDepth == 0 && !hasComposition()

    val inputBindingAvailable: Boolean get() = inputRetirementFailure == null
    val inputBindingFailure: RuntimeException? get() = inputRetirementFailure

    init {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (!observing() || s == null || count == 0 && after == 0) return
                historySafely {
                    val owner = session ?: return@historySafely
                    val prior = pending
                    val entry = operationEntry
                    operationEntry = null
                    val anchor = prior?.anchor ?: onMutationStart?.invoke()
                    if (anchor == null) {
                        invalidateHistory("The accepted edit has no current history owner.", force = true)
                        return@historySafely
                    }
                    openingAnchor = anchor
                    require(start >= 0 && count >= 0 && start.toLong() + count <= s.length)
                    val unionStart = if (prior == null) start else minOf(start, prior.start)
                    val unionEnd = if (prior == null) start + count else maxOf(start + count, prior.start + prior.inserted.length)
                    require(unionEnd.toLong() - unionStart <= MarkdownSourceCodec.TEXT_LIMIT)
                    capture = Capture(owner, connection, anchor, prior?.beforeLength ?: s.length,
                        prior?.beforeSelection ?: entry?.takeIf { matches(it.session, it.connection) }?.selection ?: selection(),
                        start, s.subSequence(start, start + count).toString(),
                        unionStart, if (prior == null) null else s.subSequence(unionStart, unionEnd).toString(), prior)
                    openingAnchor = null
                    availabilityChanged()
                }
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (before != 0 || count != 0) textMutationEpoch++
                val event = capture ?: return
                capture = null
                if (!observing() || !matches(event.session, event.connection) || s == null) {
                    invalidateHistory("The editor changed while history was being recorded.", event.anchor)
                    return
                }
                historySafely(event.anchor) {
                    require(start == event.start && before == event.removed.length && count >= 0 && start.toLong() + count <= s.length)
                    val inserted = s.subSequence(start, start + count).toString()
                    val prior = event.prior
                    val removed: String
                    val replacement: String
                    if (prior == null) {
                        removed = event.removed
                        replacement = inserted
                    } else {
                        val union = requireNotNull(event.unionBefore)
                        val oldOffset = prior.start - event.unionStart
                        val newOffset = start - event.unionStart
                        require(union.regionMatches(oldOffset, prior.inserted, 0, prior.inserted.length))
                        require(union.regionMatches(newOffset, event.removed, 0, event.removed.length))
                        val originalSize = union.length.toLong() - prior.inserted.length + prior.removed.length
                        val replacementSize = union.length.toLong() - before + inserted.length
                        require(originalSize in 0..MarkdownSourceCodec.TEXT_LIMIT.toLong() &&
                            replacementSize in 0..MarkdownSourceCodec.TEXT_LIMIT.toLong())
                        removed = union.replaceRange(oldOffset, oldOffset + prior.inserted.length, prior.removed)
                        replacement = union.replaceRange(newOffset, newOffset + before, inserted)
                    }
                    pending = Pending(event.session, event.connection, event.anchor, event.beforeLength,
                        event.beforeSelection, event.unionStart, removed, replacement,
                        prior != null || batchDepth > 0 || isolatedOperationDepth > 0 || hasComposition())
                    awaitingPublication = true
                    availabilityChanged()
                }
            }

            override fun afterTextChanged(s: Editable?) {
                // The route's watcher follows this one. Its model commit must run before settlement.
                if (pending != null && bindingDepth == 0 && replayDepth == 0) {
                    val owner = session
                    val observedConnection = connection
                    post {
                        if (owner != null && matches(owner, observedConnection)) {
                            awaitingPublication = false
                            settleIfReady()
                        }
                    }
                }
            }
        })
        ready = true
    }

    /** Call on admission changes, and after an externally replaced Editable. */
    fun bindSession(draftId: String?, admission: Long): Boolean {
        if (!inputBindingAvailable) return false
        val current = session
        val editable = text
        if (current != null && current.draftId == draftId && current.admission == admission && current.editable === editable) return true
        if (!retireInputConnection()) return false
        invalidateHistory("The editor history binding changed.")
        generation++
        connection++
        session = if (draftId == null || editable == null) null else Session(draftId, admission, editable, generation)
        lastSelection = selection()
        boundary()
        return true
    }

    /** Settle only this mounted admission's real IME, then retire that connection.
     * A failed batch/composition retirement is not a successful editor leave.
     */
    internal fun settleForLeave(draftId: String, admission: Long): Boolean {
        val owner = session ?: return false
        if (!inputBindingAvailable || !isEnabled || owner.draftId != draftId ||
            owner.admission != admission || !sessionMatches()) return false
        val ime = activeConnection
        val epoch = connection
        try {
            if (hasComposition() && (ime == null || !ime.finishComposingText() || hasComposition())) return false
            if (session !== owner || activeConnection !== ime || connection != epoch || !sessionMatches()) return false
            if (ime?.retire() == false) return false // never drain a replacement or nested retirement
            if (session !== owner || activeConnection !== ime || connection != epoch || !sessionMatches()) return false
            boundary()
            settleIfReady() // pending history still has its original connection epoch
            if (session !== owner || activeConnection !== ime || connection != epoch || !historySettled) return false
            activeConnection = null
            connection++ // fresh input may reconnect, but old delegates can no longer commit
            return true
        } catch (failure: RuntimeException) {
            refuseInputRetirement(failure)
            return false
        }
    }

    /** Admission restoration only. This does not change the route's separate syncing flag. */
    fun withHistoryBinding(block: () -> Unit): Boolean {
        if (!retireInputConnection()) return false
        invalidateHistory("The editor admitted another text buffer.")
        bindingDepth++
        connection++
        return try { block(); true } finally {
            bindingDepth--
            val current = session
            val editable = text
            generation++
            session = if (current == null || editable == null) null else current.copy(editable = editable, generation = generation)
            lastSelection = selection()
            boundary()
        }
    }

    /** Finish the model replay ticket inside this block, before the final coalescing boundary. */
    fun withHistoryReplay(block: () -> Unit): Boolean {
        if (!historySettled) return false
        replayDepth++
        availabilityChanged()
        return try { block(); true } finally {
            replayDepth--
            lastSelection = selection()
            boundary()
        }
    }

    fun bindMarkdownAppearance(palette: ControlPalette) {
        api28Caret?.bind(palette)
        applyPalette(palette)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        api28Caret?.syncConfiguration()
        super.onConfigurationChanged(newConfig)
    }

    fun breakHistoryCoalescing() = boundary()

    private fun observing() = ready && bindingDepth == 0 && replayDepth == 0 && sessionMatches()
    private fun sessionMatches() = session?.let { it.generation == generation && it.editable === text } == true
    private fun matches(owner: Session, observedConnection: Long) = session === owner &&
        owner.generation == generation && owner.editable === text && observedConnection == connection
    private fun selection() = Selection(selectionStart, selectionEnd)
    private fun hasComposition(): Boolean = text?.let {
        BaseInputConnection.getComposingSpanStart(it) >= 0 || BaseInputConnection.getComposingSpanEnd(it) >= 0
    } == true

    private fun settleIfReady() {
        val edit = pending ?: run { availabilityChanged(); return }
        if (awaitingPublication || operationDepth != 0 || batchDepth != 0 || bindingDepth != 0 || replayDepth != 0 || hasComposition()) {
            if (hasComposition()) edit.complex = true
            availabilityChanged()
            return
        }
        if (!matches(edit.session, edit.connection)) {
            invalidateHistory("A retired editor cannot finish history.", edit.anchor)
            return
        }
        pending = null
        historySafely(edit.anchor) {
            val after = selection()
            require(after.start in 0..length() && after.end in 0..length())
            val merge = when {
                edit.complex || after.start != after.end -> MergeHint.NONE
                edit.inserted.codePointCount(0, edit.inserted.length) == 1 && !edit.inserted.any(Char::isWhitespace) &&
                    edit.start == minOf(edit.beforeSelection.start, edit.beforeSelection.end) &&
                    edit.removed.length == maxOf(edit.beforeSelection.start, edit.beforeSelection.end) - edit.start &&
                    after.start == edit.start + edit.inserted.length -> MergeHint.INSERT
                edit.beforeSelection.start != edit.beforeSelection.end -> MergeHint.NONE
                edit.inserted.isEmpty() && edit.removed.codePointCount(0, edit.removed.length) == 1 &&
                    edit.start + edit.removed.length == edit.beforeSelection.start && after.start == edit.start -> MergeHint.BACKSPACE
                edit.inserted.isEmpty() && edit.removed.codePointCount(0, edit.removed.length) == 1 &&
                    edit.start == edit.beforeSelection.start && after.start == edit.start -> MergeHint.FORWARD_DELETE
                else -> MergeHint.NONE
            }
            val now = SystemClock.uptimeMillis()
            if (lastSettledAt != 0L && now - lastSettledAt > 1_000L) onBoundary?.invoke()
            requireNotNull(onMutationSettled).invoke(edit.anchor, Mutation(edit.beforeLength, edit.start, edit.removed,
                edit.inserted, edit.beforeSelection, after, merge))
            lastSettledAt = now
            lastSelection = after
        }
        availabilityChanged()
    }

    private inline fun historySafely(anchor: Any? = null, block: () -> Unit) {
        try { block() }
        catch (failure: Exception) { invalidateHistory("Undo history could not retain this edit: ${failure.message}", anchor ?: pending?.anchor ?: capture?.anchor ?: openingAnchor, force = true) }
        catch (_: OutOfMemoryError) { invalidateHistory("Not enough memory to retain Undo history. Your text is preserved.", anchor ?: pending?.anchor ?: capture?.anchor ?: openingAnchor, force = true) }
    }

    private fun invalidateHistory(reason: String, anchor: Any? = pending?.anchor ?: capture?.anchor ?: openingAnchor, force: Boolean = false) {
        val hadWork = force || pending != null || capture != null || anchor != null
        pending = null
        capture = null
        openingAnchor = null
        operationEntry = null
        awaitingPublication = false
        if (hadWork) {
            try { onHistoryInvalidated?.invoke(anchor, reason) }
            catch (_: Exception) { /* A history callback must not prevent the normal text commit. */ }
            catch (_: OutOfMemoryError) { /* Preserve the already accepted text. */ }
        }
        availabilityChanged()
    }

    private fun availabilityChanged() {
        if (!ready || selectionDepth != 0) return
        val available = historySettled
        if (available == lastAvailability) return
        lastAvailability = available
        try { onAvailabilityChanged?.invoke() }
        catch (_: Exception) { /* Availability cannot veto accepted editor input. */ }
        catch (_: OutOfMemoryError) { /* Keep text input independent from history chrome. */ }
    }

    private fun boundary() {
        if (!ready) return
        if (bindingDepth != 0 || replayDepth != 0) { availabilityChanged(); return }
        settleIfReady()
        pending?.complex = true
        if (selectionDepth != 0) deferredSelectionBoundary = true
        else historySafely { onBoundary?.invoke() }
        availabilityChanged()
    }

    private fun <T> operation(isolated: Boolean = false, block: () -> T): T {
        val outermost = operationDepth == 0
        operationDepth++
        if (isolated) isolatedOperationDepth++
        return try {
            if (outermost) {
                operationEntry = null
                historySafely {
                    // Platform input can move the caret before Editable.replace notifies text watchers.
                    val owner = session
                    operationEntry = if (owner != null && observing()) OperationEntry(owner, connection, selection()) else null
                }
            }
            block()
        } finally {
            if (isolated) isolatedOperationDepth--
            operationDepth--
            if (outermost) operationEntry = null
            if (operationDepth == 0) awaitingPublication = false
            settleIfReady()
        }
    }

    override fun setSelection(index: Int) {
        setSelection(index, index)
    }

    override fun setSelection(start: Int, stop: Int) {
        if (!ready) {
            super.setSelection(start, stop)
            return
        }
        val request = ++selectionRequestEpoch
        val editable = text
        val owner = session
        val observedGeneration = generation
        val observedConnection = connection
        val mutation = textMutationEpoch
        val repairOwned = sessionMatches() || bindingDepth != 0
        selectionDepth++
        try {
            super.setSelection(start, stop)
            // Native controller initialization can synchronously reverse the requested endpoints.
            if (repairOwned && (sessionMatches() || bindingDepth != 0) &&
                start > stop && selectionStart == stop && selectionEnd == start &&
                selectionRequestEpoch == request && textMutationEpoch == mutation &&
                text === editable && session === owner && generation == observedGeneration &&
                connection == observedConnection && inputBindingAvailable) {
                super.setSelection(start, stop)
            }
        } finally {
            selectionDepth--
            if (selectionDepth == 0) {
                val boundaryRequested = deferredSelectionBoundary
                deferredSelectionBoundary = false
                publishSelection(boundaryRequested)
                availabilityChanged()
            }
        }
    }

    private fun publishSelection(boundaryRequested: Boolean = false) {
        if (bindingDepth != 0 || replayDepth != 0) return
        val selected = selection()
        val changed = selected != lastSelection
        lastSelection = selected
        if (boundaryRequested) historySafely { onBoundary?.invoke() }
        else if (pending == null && capture == null && operationDepth == 0 && batchDepth == 0 && changed) boundary()
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (!ready || selectionDepth != 0 || bindingDepth != 0 || replayDepth != 0) return
        publishSelection()
        availabilityChanged()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready) return super.onTouchEvent(event)
        if (!inputBindingAvailable) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) boundary()
        return operation { super.onTouchEvent(event) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (ready && !inputBindingAvailable) return historyDirection(keyCode, event) != null
        historyDirection(keyCode, event)?.let { return requestHistory(it) }
        if (!ready) return super.onKeyDown(keyCode, event)
        if (keyCode in navigationKeys || event.isCtrlPressed || event.isAltPressed) boundary()
        return operation { super.onKeyDown(keyCode, event) }
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (ready && !inputBindingAvailable) return historyDirection(keyCode, event) != null
        return historyDirection(keyCode, event)?.let(::requestHistory) ?: super.onKeyShortcut(keyCode, event)
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (ready && !inputBindingAvailable) return id == android.R.id.undo || id == android.R.id.redo
        return when (id) {
            android.R.id.undo -> requestHistory(false)
            android.R.id.redo -> requestHistory(true)
            else -> { boundary(); operation(isolated = true) { super.onTextContextMenuItem(id) } }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!ready) return super.performAccessibilityAction(action, arguments)
        if (!inputBindingAvailable) return false
        if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
            if (!isEnabled || !sessionMatches()) return false
            val editable = text ?: return false
            val replacement = arguments?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE) ?: ""
            boundary()
            return operation(isolated = true) {
                // Keep this admission's Editable; ordinary filters and the route watcher stay active.
                editable.replace(0, editable.length, replacement)
                if (editable === text && sessionMatches()) setSelection(editable.length)
                true
            }
        }
        val isolated = action == AccessibilityNodeInfo.ACTION_SET_SELECTION || action == AccessibilityNodeInfo.ACTION_SET_TEXT
        if (isolated) boundary()
        return operation(isolated) { super.performAccessibilityAction(action, arguments) }
    }

    override fun setScroller(scroller: Scroller?) {
        suppliedScroller = scroller != null
        super.setScroller(scroller)
    }

    override fun bringPointIntoView(offset: Int): Boolean = revealCurrentLine(offset, false, false)

    @TargetApi(34)
    override fun bringPointIntoView(offset: Int, requestRectWithoutFocus: Boolean): Boolean =
        revealCurrentLine(offset, requestRectWithoutFocus, true)

    private fun revealCurrentLine(offset: Int, requestRectWithoutFocus: Boolean, useTwoArguments: Boolean): Boolean {
        val priorMinimum = revealMinimumY
        val priorMaximum = revealMaximumY
        // The single-argument platform method can dispatch to the two-argument override.
        // An ineligible nested call must delegate without inheriting the outer correction.
        revealMinimumY = 0
        revealMaximumY = -1
        try {
            val currentLayout = layout
            val editable = text
            if (ready && inputBindingAvailable && sessionMatches() && bindingDepth == 0 && replayDepth == 0 &&
                isEnabled && isFocused && !isLayoutRequested && !suppliedScroller && transformationMethod == null &&
                gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP && editable != null && editable.isNotEmpty() &&
                currentLayout != null && currentLayout.text === editable && offset == selectionEnd && offset in 0..editable.length) {
                val line = currentLayout.getLineForOffset(offset)
                val top = currentLayout.getLineTop(line)
                val bottom = currentLayout.getLineTop(line + 1)
                val viewport = height - extendedPaddingTop - extendedPaddingBottom
                if (viewport > 0 && bottom > top && bottom - top <= viewport) {
                    revealMinimumY = maxOf(0, bottom - viewport)
                    revealMaximumY = minOf(top, maxOf(0, currentLayout.height - viewport))
                }
            }
            val previousY = scrollY
            // Normalize before native reveal: it can skip scrollTo when its slack target
            // already equals scrollY. The following ancestor request then sees the final Y.
            if (revealMinimumY <= revealMaximumY) scrollTo(scrollX, previousY)
            val normalized = scrollY != previousY
            val nativeChanged = if (useTwoArguments && Build.VERSION.SDK_INT >= 34) {
                super.bringPointIntoView(offset, requestRectWithoutFocus)
            } else {
                super.bringPointIntoView(offset)
            }
            return nativeChanged || normalized
        } finally {
            revealMinimumY = priorMinimum
            revealMaximumY = priorMaximum
        }
    }

    override fun scrollTo(x: Int, y: Int) {
        // Native vertical slack can clip a fitting line in a short editor. Only its
        // focused-point reveal owns this correction; manual and animated scrolls stay native.
        val targetY = if (ready && revealMinimumY <= revealMaximumY) y.coerceIn(revealMinimumY, revealMaximumY) else y
        super.scrollTo(x, targetY)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        if (ready) boundary()
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (ready) availabilityChanged()
    }

    override fun setEnabled(enabled: Boolean) {
        val accepted = enabled && (!ready || inputBindingAvailable)
        if (ready && !accepted) boundary()
        super.setEnabled(accepted)
        if (ready) availabilityChanged()
    }

    override fun onDetachedFromWindow() {
        try {
            if (ready && inputBindingAvailable) {
                boundary()
                if (retireInputConnection()) {
                    invalidateHistory("The editor detached before history settled.")
                    connection++
                }
            }
        } finally {
            super.onDetachedFromWindow()
        }
    }

    private fun historyDirection(keyCode: Int, event: KeyEvent): Boolean? {
        if (!event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return null
        return when (keyCode) { KeyEvent.KEYCODE_Z -> event.isShiftPressed; KeyEvent.KEYCODE_Y -> if (!event.isShiftPressed) true else null; else -> null }
    }

    private fun requestHistory(redo: Boolean): Boolean {
        if (ready && historySettled) {
            historySafely { onHistoryCommand?.invoke(redo) }
        }
        return true // Recognized commands never fall through to a second native history.
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (ready) {
            if (!inputBindingAvailable) return null
            boundary()
            if (!retireInputConnection()) return null
            invalidateHistory("The input connection changed before history settled.")
            connection++
        }
        val delegate = super.onCreateInputConnection(outAttrs) ?: return null
        if (!ready) return delegate
        val owner = session
        val observedConnection = connection
        return when {
            Build.VERSION.SDK_INT >= 34 -> Connection34(this, delegate, owner, observedConnection)
            Build.VERSION.SDK_INT >= 33 -> Connection33(this, delegate, owner, observedConnection)
            else -> Connection(this, delegate, owner, observedConnection)
        }.also { activeConnection = it }
    }

    private fun retireInputConnection(): Boolean {
        if (!inputBindingAvailable) return false
        val previous = activeConnection ?: return true
        try {
            if (!previous.retire()) return false
        } catch (failure: RuntimeException) {
            refuseInputRetirement(failure)
            return false
        }
        if (activeConnection === previous) activeConnection = null
        return true
    }

    private fun refuseInputRetirement(failure: RuntimeException) {
        if (inputRetirementFailure != null) return
        inputRetirementFailure = failure
        super.setEnabled(false)
        availabilityChanged()
    }

    private open class Connection(protected val field: MarkdownHistoryTextField, target: InputConnection,
        private val owner: Session?, private val epoch: Long) : InputConnectionWrapper(target, false) {
        private var ownedBatches = 0
        private var retired = false
        private var retiring = false
        private var retirementFailure: Throwable? = null
        protected fun current() = !retired && !retiring && owner != null && field.matches(owner, epoch)

        /** Balance only this delegate's accepted begins while its original Editable is still current. */
        fun retire(): Boolean {
            retirementFailure?.let { throw it }
            if (retired) return true
            if (retiring) return false // no replacement or second delegate end during this drain
            if (ownedBatches > 0 && owner?.editable !== field.text) {
                failRetirement(IllegalStateException("The previous input batch no longer owns its Editable."))
            }
            retiring = true
            field.operation {
                while (ownedBatches > 0) endOwnedBatch()
            }
            retired = true
            return true
        }

        private fun endOwnedBatch(): Boolean {
            if (ownedBatches == 0) return false
            return try {
                val result = super.endBatchEdit()
                ownedBatches--
                field.batchDepth--
                result
            } catch (failure: Throwable) {
                failRetirement(failure)
            }
        }

        private fun failRetirement(failure: Throwable): Nothing {
            recordRetirementFailure(failure)
            throw failure
        }

        private fun recordRetirementFailure(failure: Throwable) {
            retirementFailure = failure
            retiring = true
            if (failure is RuntimeException) field.refuseInputRetirement(failure)
            field.invalidateHistory("The previous input batch could not finish. Its cleanup outcome is unknown.", force = true)
        }
        protected fun edit(boundary: Boolean = false, action: () -> Boolean): Boolean {
            if (!current() || !field.isEnabled) return false
            if (boundary) field.boundary()
            return field.operation(isolated = boundary, block = action)
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int) = edit { super.commitText(text, newCursorPosition) }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int) = edit { super.setComposingText(text, newCursorPosition) }
        override fun setComposingRegion(start: Int, end: Int) = edit { super.setComposingRegion(start, end) }
        override fun finishComposingText(): Boolean {
            if (!current()) return false
            return field.operation { super.finishComposingText() }
        }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = edit { super.deleteSurroundingText(beforeLength, afterLength) }
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) = edit { super.deleteSurroundingTextInCodePoints(beforeLength, afterLength) }
        override fun setSelection(start: Int, end: Int) = edit(true) {
            field.selectionRequestEpoch++
            super.setSelection(start, end)
        }
        override fun commitCompletion(text: CompletionInfo?) = edit(true) { super.commitCompletion(text) }
        override fun commitCorrection(correctionInfo: CorrectionInfo?) = edit(true) { super.commitCorrection(correctionInfo) }
        override fun sendKeyEvent(event: KeyEvent?) = edit { super.sendKeyEvent(event) }
        override fun performEditorAction(editorAction: Int) = edit(true) { super.performEditorAction(editorAction) }
        override fun performContextMenuAction(id: Int): Boolean {
            if (!current()) return false
            return when (id) {
                android.R.id.undo -> field.requestHistory(false)
                android.R.id.redo -> field.requestHistory(true)
                else -> edit(true) { super.performContextMenuAction(id) }
            }
        }
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?) =
            edit(true) { super.commitContent(inputContentInfo, flags, opts) }
        override fun performPrivateCommand(action: String?, data: Bundle?) =
            edit(true) { super.performPrivateCommand(action, data) }
        override fun clearMetaKeyStates(states: Int) = edit { super.clearMetaKeyStates(states) }
        override fun beginBatchEdit(): Boolean {
            if (!current() || !field.isEnabled) return false
            field.operationDepth++
            return try { super.beginBatchEdit().also { if (it) { ownedBatches++; field.batchDepth++ } } } finally {
                field.operationDepth--
                field.availabilityChanged()
            }
        }
        override fun endBatchEdit(): Boolean {
            if (!current()) return false
            return try {
                field.operation { endOwnedBatch() }
            } catch (failure: RuntimeException) {
                field.refuseInputRetirement(failure)
                false
            }
        }
        override fun closeConnection() {
            if (!current()) return
            try {
                field.operation {
                    super.closeConnection()
                    field.batchDepth -= ownedBatches
                    ownedBatches = 0
                    retired = true
                }
            } catch (failure: RuntimeException) {
                recordRetirementFailure(failure)
                field.refuseInputRetirement(failure)
                return
            } catch (failure: Throwable) {
                failRetirement(failure)
            }
            if (field.activeConnection === this) {
                field.activeConnection = null
                field.invalidateHistory("The input connection closed before history settled.")
                field.connection++
                field.availabilityChanged()
            }
        }
    }

    @TargetApi(33)
    private open class Connection33(field: MarkdownHistoryTextField, target: InputConnection, owner: Session?, epoch: Long) : Connection(field, target, owner, epoch) {
        override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = edit { super.commitText(text, newCursorPosition, textAttribute) }
        override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = edit { super.setComposingText(text, newCursorPosition, textAttribute) }
        override fun setComposingRegion(start: Int, end: Int, textAttribute: TextAttribute?) = edit { super.setComposingRegion(start, end, textAttribute) }
    }

    @TargetApi(34)
    private class Connection34(field: MarkdownHistoryTextField, target: InputConnection, owner: Session?, epoch: Long) : Connection33(field, target, owner, epoch) {
        override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = edit(true) { super.replaceText(start, end, text, newCursorPosition, textAttribute) }
        override fun performHandwritingGesture(gesture: HandwritingGesture, executor: Executor?, consumer: IntConsumer?) {
            if (!current() || !field.isEnabled) return
            field.boundary()
            // Results retain their original recipient; they never admit or settle a newer editor.
            field.operation(isolated = true) { super.performHandwritingGesture(gesture, executor, consumer) }
        }
        override fun previewHandwritingGesture(gesture: PreviewableHandwritingGesture, cancellationSignal: CancellationSignal?): Boolean =
            edit(true) { super.previewHandwritingGesture(gesture, cancellationSignal) }
    }

    private companion object {
        val navigationKeys = setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_TAB)
    }
}
