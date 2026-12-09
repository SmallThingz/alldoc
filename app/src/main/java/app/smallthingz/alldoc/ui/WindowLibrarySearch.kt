package app.smallthingz.alldoc.ui

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.text.InputFilter
import android.text.SpannableStringBuilder
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppAppearanceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import smallthingz.ui.components.NativeMaterialButtonView
import java.io.Closeable
import java.util.function.IntPredicate

/** One search section visit in the same Activity content frame that hosts the published Home. */
internal class WindowLibrarySearch(private val host: FrameLayout, query: String, private val focusOnMount: Boolean,
    private val visit: LibraryQuerySelections.Visit, private val scope: CoroutineScope,
    private val current: () -> Boolean, private val ready: IntPredicate) : Closeable {
    private var appearance = AppAppearance()
    private var colors = NativeControlStyle(NativeReaderTheme.palette(host.context, appearance))
    private val field = librarySearchField(host.context, colors.palette,
        librarySearchStyle(colors.palette).copy(containerColor = colors.field))
    private var appearanceRead: Job? = null
    private val resourcesChanged = object : ComponentCallbacks {
        override fun onConfigurationChanged(config: Configuration) = applyAppearance()
        override fun onLowMemory() = Unit
    }
    private val input = field.editor
    private var closed = false
    private var mounted = false
    private var retired = false
    private var escapedSinceSample = false
    private var inputRevision = 0L
    private var sampledRevision = 0L
    // Stock keeps editing across ordinary focus traversal, but not across menu dismissal.
    private val fieldFocus = input.onFocusChangeListener
    // null before the first focus request: attachment alone must not create another focus target.
    private var editing: Boolean? = if (focusOnMount) null else false
    private var launcher: NativeMaterialButtonView? = null
    private var focusRequest = 0L
    private val ime = host.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val keyboard = Runnable {
        if (canRequestKeyboard() && input.hasFocus())
            ime.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    init {
        field.isSaveEnabled = false
        input.isSaveEnabled = false
        // The shared single-line reducer removes CR/LF. Filter after the stock length cap
        // so even a large paste edits a bounded buffer and keeps the remaining spans.
        input.filters += InputFilter { source, start, end, _, _, _ ->
            if ((start until end).none { source[it] == '\n' || source[it] == '\r' }) null
            else SpannableStringBuilder(source, start, end).apply {
                for (i in lastIndex downTo 0) if (this[i] == '\n' || this[i] == '\r') delete(i, i + 1)
            }
        }
        input.setOnFocusChangeListener { view, focused ->
            fieldFocus?.onFocusChange(view, focused)
            if (focused) observeEditingFocus()
        }
        input.setOnKeyListener { _, code, event ->
            if (code != KeyEvent.KEYCODE_ESCAPE || event.action != KeyEvent.ACTION_DOWN ||
                !ownsField() || (editing != true && !input.hasFocus())) false
            else {
                // Stock ends editing synchronously; later edits still belong to this Editable.
                escapedSinceSample = true
                dismissEditing(returnFocus = true)
                if (ownsField() && !ready.test(1)) retired = true
                true
            }
        }
        input.setText(query)
        input.setSelection(input.length())
        input.restoreLibraryQuery(query, visit.selection)
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH || !ownsField()) false
            else {
                cancelKeyboardRequest()
                ime.hideSoftInputFromWindow(input.windowToken, 0)
                true
            }
        }
    }

    private fun observeEditingFocus() {
        if (editing == true || !input.hasFocus() || !ownsField()) return
        editing = true
        if (launcher?.parent != null) {
            // Like stock, let TextView finish its first touch using the original layout.
            if (input.isInTouchMode) input.post { if (ownsField()) updateLauncher() } else updateLauncher()
        }
        // Use the existing dirty notification: take() samples both live values.
        if (!ready.test(1)) retired = true
    }

    private fun ownsField() = !closed && !retired && visit.isCurrent() && current() && field.parent === host && field.isAttachedToWindow
    private val watcher = input.doAfterTextChanged {
        inputRevision++
        if (ownsField()) updateLauncher()
        if (ownsField() && !ready.test(1)) retired = true
    }
    // A later return to this same window is not a new Find activation.
    private val windowFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) cancelKeyboardRequest()
    }
    private var focusTree: ViewTreeObserver? = null
    private fun unwatchWindowFocus() {
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(windowFocus)
        focusTree = null
    }

    private val detached = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (!closed && !retired && focusTree == null) {
                focusTree = v.viewTreeObserver.also { it.addOnWindowFocusChangeListener(windowFocus) }
            }
        }
        override fun onViewDetachedFromWindow(v: View) {
            retire()
        }
    }

    private fun applyAppearance() {
        if (!ownsField()) return
        val next = NativeControlStyle(NativeReaderTheme.palette(host.context, appearance))
        if (next == colors) return
        colors = next
        launcher?.bindReaderAction(next.palette)
        field.applyPalette(next.palette)
        field.applyStyle(librarySearchStyle(next.palette).copy(containerColor = next.field))
    }

    private fun watchAppearance() {
        host.context.registerComponentCallbacks(resourcesChanged)
        val store = AppAppearanceStore(host.context)
        appearanceRead = scope.launch {
            try {
                val saved = ReaderStateQueue.read { store.currentAppearance() }
                if (ownsField()) {
                    appearance = saved
                    applyAppearance()
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                Log.w("AllDoc", "Unable to read Library search appearance", failure)
            }
        }
    }

    private fun stopWatchingAppearance() {
        val job = appearanceRead ?: return
        appearanceRead = null
        job.cancel()
        host.context.unregisterComponentCallbacks(resourcesChanged)
    }

    private fun retire(): Boolean {
        unwatchWindowFocus()
        stopWatchingAppearance()
        if (!closed && !retired) {
            retired = true
            cancelKeyboardRequest()
            ready.test(0)
        }
        return false
    }

    private var measuredWidth = 0
    private var measuredRtl = false
    private var measuredConfig: Configuration? = null
    private var bareHeight = 0
    private var launcherHeight = 0

    // Measure the shared field both ways without resizing the live Editable. A height
    // budget or editing change at this width then selects between two cached sizes.
    fun preferredHeight(width: Int, limit: Int, rtl: Boolean): Int {
        if (closed || retired || !visit.isCurrent() || !current() ||
            width !in 1..View.MEASURED_SIZE_MASK || limit <= 0) return 0
        val ctx = host.context
        val config = ctx.resources.configuration
        val available = width - field.paddingLeft - field.paddingRight
        val target = ctx.readerDp(LIBRARY_ACTION_DP)
        if (width != measuredWidth || rtl != measuredRtl || config != measuredConfig) {
            val probe = librarySearchField(ctx, colors.palette, librarySearchStyle(colors.palette))
            probe.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val exact = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            val unbounded = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            probe.measure(exact, unbounded)
            bareHeight = probe.measuredHeight
            launcherHeight = 0
            if (available >= target) {
                val button = librarySearchLauncher(ctx, colors.palette) {}
                try {
                    probe.setLeadingContent(button)
                    probe.measure(exact, unbounded)
                    if (button.measuredWidth >= target && button.measuredHeight >= target)
                        launcherHeight = probe.measuredHeight
                } finally {
                    probe.setLeadingContent(null)
                    button.close()
                }
            }
            measuredWidth = width
            measuredRtl = rtl
            measuredConfig = Configuration(config)
        }
        val wantFind = measureLibraryFind(available, target, ctx.readerDp(LIBRARY_EDITOR_DP),
            editing == false && input.length() == 0)
        return if (wantFind && launcherHeight in 1..limit) launcherHeight else bareHeight
    }

    private fun updateLauncher(returningFromEditor: Boolean = false) {
        val slot = field.layoutParams ?: return
        val ctx = host.context
        // The shared field handles wrapping and RTL. The Shell may cap its natural
        // height to protect results or menu choices; don't install a clipped action.
        val show = editing == false && (!input.hasFocus() || returningFromEditor) && input.length() == 0 &&
            measuredWidth == slot.width && launcherHeight in 1..slot.height
        if (show == (launcher?.parent != null)) return
        input.preservingLibrarySelection({ inputRevision }, ::ownsField) {
            if (show) {
                val button = launcher ?: librarySearchLauncher(ctx, colors.palette) {
                    if (ownsField() && editing == false && input.length() == 0 && launcher?.isShown == true &&
                        input.isEnabled && input.hasWindowFocus()) focus()
                }.also { launcher = it }
                field.setLeadingContent(button)
            } else {
                launcher?.cancelInput()
                if (launcher?.hasFocus() == true) field.withoutLibraryFocusFallback { field.setLeadingContent(null) }
                else field.setLeadingContent(null)
            }
        }
    }

    /** Called after successful ordinary Home presentation. Reflow leaves the Editable in place. */
    fun place(left: Int, top: Int, right: Int, bottom: Int): Boolean {
        if (closed || retired || !current() || right <= left || bottom <= top || !host.isAttachedToWindow) return retire()
        val old = field.layoutParams as? FrameLayout.LayoutParams
        if (!mounted || old == null || old.leftMargin != left || old.topMargin != top ||
            old.width != right - left || old.height != bottom - top) {
            val params = FrameLayout.LayoutParams(right - left, bottom - top, Gravity.LEFT or Gravity.TOP)
            params.leftMargin = left
            params.topMargin = top
            if (!mounted) {
                field.addOnAttachStateChangeListener(detached)
                // Passive section entry must not take focus or ask the IME to open.
                // Restore normal descendant traversal immediately after attachment.
                if (focusOnMount) host.addView(field, params)
                else field.withoutLibraryFocusFallback { host.addView(field, params) }
                mounted = true
                watchAppearance()
                if (focusOnMount) {
                    observeEditingFocus()
                    if (focusRequest == 0L) focus()
                }
            } else field.layoutParams = params
        }
        if (!ownsField()) return retire()
        updateLauncher()
        if (host.getChildAt(host.childCount - 1) !== field) field.bringToFront()
        return true
    }

    // Sample both changes on the UI thread. Focus and text share one coalescing wake;
    // equal final text does not mean a held Clear belongs to this edit anymore.
    fun takeEditingChanges(): Int {
        if (!ownsField()) return -1
        val focus = if (editing == true || input.hasFocus()) 1 else 0
        val changed = inputRevision != sampledRevision
        sampledRevision = inputRevision
        val escaped = escapedSinceSample
        escapedSinceSample = false
        return focus or (if (changed) 2 else 0) or (if (escaped) 4 else 0)
    }

    fun query(): String? = if (ownsField()) input.text.toString() else null

    fun clearWithoutFocus(): Boolean {
        if (!ownsField()) return false
        if (!input.text.isNullOrEmpty()) {
            val expected = inputRevision + 1
            input.text?.clear()
            // Shell commits its own Clear immediately. Don't reject the next fresh Close
            // because of its echoed wake, or acknowledge any intervening reentrant edit.
            if (inputRevision == expected && input.length() == 0) sampledRevision = expected
        }
        return ownsField()
    }

    fun clearAndFocus() {
        if (clearWithoutFocus()) focus()
    }

    fun dismissEditing(returnFocus: Boolean) {
        if (closed || retired || !visit.isCurrent() || !current()) return
        editing = false
        val request = cancelKeyboardRequest()
        if (!ownsField()) return
        input.preservingLibrarySelection({ inputRevision }, ::ownsField) {
            // Like stock, return keyboard focus only from the owned editor, never
            // from a newer control. Only the actual inline launcher belongs to this
            // binding; do not guess at an SDK Clear button or post a focus request.
            if (returnFocus && !input.isInTouchMode && input.hasWindowFocus() && host.rootView.findFocus() === input) {
                updateLauncher(returningFromEditor = true)
                val target = launcher
                if (target != null && target.isShown && target.isEnabled && target.isFocusable &&
                    request == focusRequest && ownsField() && input.hasWindowFocus() && host.rootView.findFocus() === input)
                    target.requestFocus()
            }
            if (!ownsField() || request != focusRequest) return@preservingLibrarySelection
            field.releaseLibraryEditorFocus()
            if (ownsField()) updateLauncher()
            // A focus listener may have transferred input to a different editor/window.
            val focused = host.rootView.findFocus()
            if (request == focusRequest && ownsField() && input.hasWindowFocus() &&
                (focused === input || focused?.onCheckIsTextEditor() != true)) {
                ime.hideSoftInputFromWindow(input.windowToken, 0)
            }
        }
    }

    /** Invalidate both stages: the next-layout focus request and the already posted IME show. */
    private fun cancelKeyboardRequest(): Long {
        input.removeCallbacks(keyboard)
        return ++focusRequest
    }

    private fun canRequestKeyboard() = ownsField() && input.hasWindowFocus() && input.isShown && input.isEnabled

    private fun focus() {
        val request = cancelKeyboardRequest()
        if (!canRequestKeyboard()) return
        val previous = host.findFocus()
        input.doOnLayout {
            if (request != focusRequest || !canRequestKeyboard() || (host.findFocus() !== previous && !input.hasFocus())) return@doOnLayout
            input.preservingLibrarySelection({ inputRevision }, ::ownsField) {
                if (input.requestFocus() && request == focusRequest && canRequestKeyboard() && input.hasFocus()) input.post(keyboard)
            }
        }
    }

    override fun close() {
        if (closed) return
        val selection = if (ownsField()) input.libraryQuerySnapshot() else null
        visit.finish(selection)
        closed = true
        unwatchWindowFocus()
        stopWatchingAppearance()
        cancelKeyboardRequest()
        input.removeTextChangedListener(watcher)
        input.setOnEditorActionListener(null)
        input.onFocusChangeListener = fieldFocus
        input.setOnKeyListener(null)
        field.removeOnAttachStateChangeListener(detached)
        if (field.parent === host) {
            if (input.hasFocus()) ime.hideSoftInputFromWindow(input.windowToken, 0)
            host.removeView(field)
        }
        launcher?.let {
            field.setLeadingContent(null)
            it.close()
        }
    }
}
