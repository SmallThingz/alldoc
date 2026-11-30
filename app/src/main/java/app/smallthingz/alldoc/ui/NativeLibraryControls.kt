package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocFieldOutlines

import smallthingz.ui.alldoc.AllDocFieldLabels

import smallthingz.ui.alldoc.AllDocEditableFields

import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.reverb.ReverbDesign

import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.TextUtils
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibrarySort
import app.smallthingz.alldoc.R
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.widget.PopupWindow
import android.view.WindowManager
import smallthingz.ui.components.NativeChip
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocMenuIcons
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeDividerLayout
import smallthingz.ui.components.NativeGroupEdges
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMenuChoices
import smallthingz.ui.components.NativeModalWindowRuntime
import smallthingz.ui.components.NativePopupMenu
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.scroll.NativeVerticalScrollState
import smallthingz.ui.components.NativeColorScheme
import smallthingz.ui.unit.Density

internal const val LIBRARY_QUERY_LIMIT = 128

/** One retained search surface, including its document filters and catalog order. */
internal class NativeLibraryControls(context: Context) : LinearLayout(context) {
    var onQueryChange: (String) -> Unit = {}
    var onHiddenTypesChange: (Set<LibraryCategory>) -> Unit = {}
    var onSortChange: (LibrarySort) -> Unit = {}
    private var updating = false
    private var inputRevision = 0L
    private var hiddenTypes: Set<LibraryCategory> = emptySet()
    private var editing = false
    private var inputEnabled = true
    private var typesEnabled = false
    private var sort = LibrarySort.MODIFIED_DESC
    internal var currentFilterMenu: PopupWindow? = null
        private set
    private var bindFilter: (() -> Unit)? = null
    private var dismissFilter: ((Boolean) -> Unit)? = null
    private var sortMenu: NativePopupMenu<Int>? = null
    private var finishSort: ((Boolean) -> Unit)? = null
    private val filterCountLabels = (0..LibraryCategory.available.size).map { "$it/${LibraryCategory.available.size}" }
    val currentSortMenu: NativePopupMenu<Int>? get() = sortMenu
    private var style: NativeControlStyle? = null
    private val initialTheme = NativeReaderTheme.palette(context, app.smallthingz.alldoc.state.AppTheme.SYSTEM)
    private val initialPalette = NativeControlStyle(initialTheme).palette
    private var menuScheme = initialTheme.colorScheme
    private var leadingShown = false
    private var trailingMode = 0
    private var clearQuery = ""
    private val searchFieldStyle = NativeLabeledTextFieldStyle(
        containerColor = initialPalette.raised, errorColor = initialPalette.accent, minimumEditorWidthDp = 128f,
            minimumWidthDp = 0f, editorStyle = NativeTextFieldStyle(radiusDp = 16f, horizontalPaddingDp = 8f,
                verticalPaddingDp = 8f, textStyle = NativeTextStyle(16f, 24f)))
    private val searchField = NativeLabeledTextField(context, initialPalette, "Find documents", searchFieldStyle)
        .also { AllDocFieldLabels.enable(it); AllDocFieldOutlines.enable(it) }
    private val input = searchField.editor.apply {
        AllDocEditableFields.enable(this)
        contentDescription = "Find documents"
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        filters += InputFilter.LengthFilter(LIBRARY_QUERY_LIMIT)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                inputRevision++
                val query = s?.toString().orEmpty()
                if (query != clearQuery && query.isNotEmpty() && trailingMode == 1) clear.cancelInput()
                clearQuery = query
                if (updating) return
                updateSearchPresentation()
                onQueryChange(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                cancelSearchKeyboardRequest()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
                true
            } else false
        }
        setOnFocusChangeListener { _, focused ->
            val firstTouchFocus = focused && !editing && text.isEmpty() && isInTouchMode && isAttachedToWindow
            if (focused) editing = true
            if (firstTouchFocus) {
                // TextView still needs its original layout to open the IME during this tap.
                val window = windowToken
                post {
                    if (editing && inputEnabled && isAttachedToWindow && windowToken == window && isShown && hasFocus())
                        updateSearchPresentation()
                }
            } else updateSearchPresentation()
        }
        setOnKeyListener { _, code, event ->
            code == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN && handleBack()
        }
    }
    private val showSearchKeyboard = Runnable {
        if (inputEnabled && hasWindowFocus() && input.isAttachedToWindow && input.isShown && input.isEnabled && input.hasFocus()) {
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    internal val launcher: NativeMaterialButtonView = iconAction("Find documents", R.drawable.ic_reader_search) {
        if (inputEnabled && isEnabled && isShown) focusSearch()
    }
    internal val clear: NativeMaterialButtonView = iconAction("Clear search", R.drawable.ic_reader_close) {
        if (inputEnabled && isEnabled && isShown) {
            if (input.text.isNotEmpty()) {
                input.setText("")
                focusSearch()
            } else handleBack()
        }
    }.apply { visibility = GONE }
    private val filter: NativeMaterialButtonView = iconAction("Filter documents", R.drawable.ic_reader_filter_alt, 24) {
        if (actionsAllowed()) showFilter()
    }
    private val sorting: NativeMaterialButtonView = iconAction("Sort documents", R.drawable.ic_reader_sort, 24) {
        if (actionsAllowed()) showSort()
    }
    private val typeActions = NativeDividerLayout(context).apply {
        orientation = HORIZONTAL
        for (action in listOf(filter, sorting)) {
            addView(action, NativeGroupLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                dividerStart = true
            })
        }
    }
    internal val suffix = NativeText(context, initialPalette, NativeTextStyle(12f, 16f), NativeTextRole.MUTED).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    private fun iconAction(name: String, icon: Int, iconSizeDp: Int = 24, action: () -> Unit) =
        readerAction(context, name, initialPalette, style = NativeMaterialButtonStyle(
            horizontalPaddingDp = 4, minimumWidthDp = 48, minimumHeightDp = 48, iconSizeDp = iconSizeDp,
            iconGapDp = 0, radiusDp = 12f, showLabel = false), onClick = action).apply {
            contentDescription = name
            tooltipText = name
            setLeadingIcon(requireNotNull(context.getDrawable(icon)).mutate())
        }

    init {
        orientation = VERTICAL
        setPadding(context.readerDp(8), 0, context.readerDp(8), context.readerDp(4))
        filter.exposeReaderActionState()
        sorting.exposeReaderActionState()
        searchField.setTrailingContent(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(clear)
            addView(suffix, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.readerDp(4)
            })
            addView(typeActions)
        })
        addView(searchField, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        updateSearchPresentation()
    }

    fun render(query: String, hidden: Set<LibraryCategory>, enabled: Boolean, typesEnabled: Boolean,
               sort: LibrarySort = LibrarySort.MODIFIED_DESC) {
        if (!enabled || !typesEnabled) dismissMenus()
        val filterChanged = hiddenTypes != hidden
        hiddenTypes = hidden.toSet()
        val sortChanged = this.sort != sort
        this.sort = sort
        this.typesEnabled = typesEnabled
        val boundedQuery = query.takeScalarSafe(LIBRARY_QUERY_LIMIT)
        if (!TextUtils.equals(input.text, boundedQuery)) {
            updating = true
            try {
                val selection = input.selectionStart
                input.setText(boundedQuery)
                input.setSelection(selection.coerceIn(0, input.length()))
            } finally { updating = false }
        }
        inputEnabled = enabled
        if (!enabled) dismissKeyboard()
        searchField.isEnabled = enabled
        bindActionColors(style?.palette ?: initialPalette)
        updateFilterState()
        ViewCompat.setStateDescription(sorting, sort.label)
        sorting.tooltipText = "Sort documents: ${sort.label}"
        updateSearchPresentation()
        if (filterChanged) bindFilter?.invoke()
        if (sortChanged) sortMenu?.let { bindSort(it) }
    }

    private fun updateFilterState() {
        val filterState = if (hiddenTypes.isEmpty()) "All document types" else
            "${LibraryCategory.available.size - hiddenTypes.size} of ${LibraryCategory.available.size} types included"
        ViewCompat.setStateDescription(filter, filterState)
        filter.tooltipText = "Filter documents: $filterState"
        suffix.visibility = if (hiddenTypes.isEmpty()) GONE else VISIBLE
        if (hiddenTypes.isNotEmpty()) suffix.text = filterCountLabels[LibraryCategory.available.size - hiddenTypes.size]
    }

    private fun actionsAllowed() = inputEnabled && typesEnabled && isAttachedToWindow && isShown && isEnabled

    private fun bindActionColors(colors: ControlPalette) {
        launcher.bindReaderAction(colors, enabled = inputEnabled)
        clear.bindReaderAction(colors, enabled = inputEnabled)
        sorting.bindReaderAction(colors, enabled = inputEnabled && typesEnabled)
        filter.isSelected = hiddenTypes.isNotEmpty()
        filter.bindReaderAction(colors, enabled = inputEnabled && typesEnabled,
            container = if (filter.isSelected) colors.selection else Color.TRANSPARENT)
        typeActions.setDividerColor(colors.outline)
        suffix.applyPalette(colors)
    }

    private fun focusReturn(anchor: View): (Boolean) -> Unit {
        val owner = anchor.rootView
        val token = anchor.windowToken
        val original = owner.findFocus()
        return { keyboard ->
            val focused = owner.findFocus()
            if (keyboard && actionsAllowed() && currentFilterMenu == null && sortMenu == null &&
                anchor.isAttachedToWindow && anchor.rootView === owner && anchor.windowToken == token &&
                anchor.isShown && anchor.isEnabled && anchor.isFocusable &&
                (focused == null || focused === original || focused === anchor)) anchor.requestFocus()
        }
    }

    private fun showFilter() {
        if (!actionsAllowed() || currentFilterMenu != null) return
        finishSort?.invoke(false)
        preservingSearchSelection { dismissKeyboard(force = true) }
        val returnFocus = focusReturn(filter)
        val keyboard = !filter.isInTouchMode
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            val inset = context.readerDp(8)
            setPadding(inset, inset, inset, inset)
        }
        val scroll = NativeScrollIndicatorScrollView(context).apply { addView(column) }
        val group = NativeGroupLayout(context, cornerRadiusDp = 16f,
            onPaintedSurfaceChanged = { scroll.bindIndicatorUnderlay((it as NativeGroupLayout).paintedTextSurface) })
        group.addRow(scroll,
            NativeGroupLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val frame = Rect().also { filter.getWindowVisibleDisplayFrame(it) }
        var openingFocus: (() -> Unit)? = null
        var popupLaidOut = false
        val content = object : android.widget.FrameLayout(context) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                popupLaidOut = true
                openingFocus?.invoke()
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) openingFocus?.invoke()
            }

            override fun onDetachedFromWindow() {
                openingFocus = null
                super.onDetachedFromWindow()
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.hasNoModifiers()) {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled &&
                        currentFilterMenu?.contentView === this) dismissFilter?.invoke(true)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            addView(group, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            ViewCompat.setAccessibilityPaneTitle(this, "Filter documents")
        }
        val popup = PopupWindow(content, minOf(context.readerDp(280), frame.width()).coerceAtLeast(1),
            LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = context.readerDp(8).toFloat()
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        val categories = LibraryCategory.available
        val rows = categories.map { type ->
            val row = NativeGroupLayout(context, cornerRadiusDp = 12f).apply {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                setJoinedSeparatorColor(Color.TRANSPARENT)
            }
            val chip = NativeChip(context, style?.palette ?: initialPalette, NativeChoiceStyle(
                textStyle = NativeTextStyle(16f, 24f), outlined = false, selectedFill = false),
                semantics = NativeChoiceSemantics.CHECKBOX).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                AllDocAppearance.enableIconGrain(this)
                setIcons(null, requireNotNull(context.getDrawable(R.drawable.ic_reader_check)).mutate())
                bind(type.label, type !in hiddenTypes)
                contentDescription = "Library: ${type.label}"
                onCheckedChange = { included ->
                    if (currentFilterMenu === popup && popup.isShowing && actionsAllowed()) {
                        val hidden = if (included) hiddenTypes - type else hiddenTypes + type
                        if (hidden != hiddenTypes) {
                            hiddenTypes = hidden
                            bindActionColors(style?.palette ?: initialPalette)
                            updateFilterState()
                            bindFilter?.invoke()
                            onHiddenTypesChange(hidden)
                        }
                    }
                }
            }
            row.addRow(chip, NativeGroupLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            column.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            row to chip
        }
        bindFilter = {
            val colors = style?.palette ?: initialPalette
            scroll.bindIndicator(colors, ReverbDesign.appearance.scrollIndicator)
            AllDocAppearance.bindGroup(group, colors)
            group.setPalette(ReverbDesign.appearance.modals.anchoredPanel.surfaceColor(menuScheme), colors.outline)
            scroll.bindIndicatorUnderlay(group.paintedTextSurface)
            rows.forEachIndexed { index, (row, chip) ->
                val selected = categories[index] !in hiddenTypes
                val joinsPrevious = index > 0 && categories[index - 1] !in hiddenTypes
                val joinsNext = index < categories.lastIndex && categories[index + 1] !in hiddenTypes
                row.setJoinedEdges(if (selected && (joinsPrevious || joinsNext))
                    NativeGroupEdges(first = !joinsPrevious, last = !joinsNext) else null)
                AllDocAppearance.bindGroup(row, colors)
                row.setPalette(if (selected) colors.selection else Color.TRANSPARENT,
                    if (selected) colors.accent else Color.TRANSPARENT)
                chip.applyPalette(colors)
                chip.bindChecked(selected)
            }
        }
        var restoreFocus = true
        dismissFilter = { restore -> restoreFocus = restore; popup.dismiss() }
        popup.setOnDismissListener {
            openingFocus = null
            if (currentFilterMenu === popup) {
                currentFilterMenu = null
                bindFilter = null
                dismissFilter = null
            }
            rows.forEach { (_, chip) -> chip.close() }
            if (restoreFocus) returnFocus(!filter.isInTouchMode)
        }
        if (keyboard) openingFocus = {
            if (currentFilterMenu !== popup || !popup.isShowing || !actionsAllowed()) {
                openingFocus = null
            } else if (popupLaidOut && content.isAttachedToWindow && content.hasWindowFocus()) {
                // Popup attachment can focus the still-unlaid-out ScrollView. Hand off once,
                // after both layout and window focus; never reset a user's later category focus.
                openingFocus = null
                val focused = content.findFocus()
                val first = rows.firstOrNull()?.second
                if (!content.isInTouchMode && (focused == null || focused === scroll) &&
                    first != null && first.isAttachedToWindow && first.isShown && first.isEnabled &&
                    first.width > 0 && first.height > 0) first.requestFocus()
            }
        }
        currentFilterMenu = popup
        bindFilter?.invoke()
        try {
            popup.showAsDropDown(filter, 0, 0, Gravity.END)
            openingFocus?.invoke()
        } catch (failure: Throwable) {
            openingFocus = null
            restoreFocus = false
            popup.dismiss()
            if (currentFilterMenu === popup) {
                currentFilterMenu = null
                bindFilter = null
                dismissFilter = null
                rows.forEach { (_, chip) -> chip.close() }
            }
            throw failure
        }
    }

    private fun bindSort(menu: NativePopupMenu<Int>) {
        menu.bindChoices(NativeMenuChoices(sort, LibrarySort.entries, LibrarySort::label)) { value ->
            if (sortMenu === menu && actionsAllowed()) {
                val close = finishSort
                try { if (value != sort) onSortChange(value) } finally { close?.invoke(true) }
            }
        }
    }

    private fun showSort() {
        if (!actionsAllowed() || sortMenu != null) return
        dismissMenus()
        preservingSearchSelection { dismissKeyboard(force = true) }
        val returnFocus = focusReturn(sorting)
        val runtime = NativeModalWindowRuntime(context)
        val icons = AllDocMenuIcons(R.drawable.ic_reader_check) { menuScheme.pageControls }
        lateinit var menu: NativePopupMenu<Int>
        fun finish(restore: Boolean) {
            if (sortMenu !== menu) return
            val keyboard = !menu.isInTouchMode
            sortMenu = null; finishSort = null
            try { menu.close() } finally { runtime.close() }
            if (restore) returnFocus(keyboard)
        }
        try {
            menu = NativePopupMenu(sorting, Density(context), ReverbDesign.appearance.typography,
                readerFontResolver(context), menuScheme, NativeVerticalScrollState(), runtime.frames,
                runtime.scope, icons, recipe = ReverbDesign.appearance.modals.anchoredPanel,
                onDismissRequest = { menu.expanded(false) }, onTerminal = { finish(true) })
            sortMenu = menu; finishSort = ::finish
            ViewCompat.setAccessibilityPaneTitle(menu, "Sort documents")
            bindSort(menu)
            runtime.setStarted(true)
            menu.show()
        } catch (failure: Throwable) {
            finishSort?.invoke(false) ?: runtime.close()
            throw failure
        }
    }

    private fun dismissMenus() {
        dismissFilter?.invoke(false)
        finishSort?.invoke(false)
    }

    fun retireSearchScope() {
        cancelSearchKeyboardRequest()
        dismissMenus()
        listOf(launcher, clear, filter, sorting).forEach { it.cancelInput() }
    }

    fun release() {
        inputEnabled = false
        typesEnabled = false
        cancelSearchKeyboardRequest()
        dismissMenus()
        listOf(launcher, clear, filter, sorting).forEach { it.close() }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelSearchKeyboardRequest()
    }

    override fun onDetachedFromWindow() {
        cancelSearchKeyboardRequest()
        dismissMenus()
        super.onDetachedFromWindow()
    }

    fun applyStyle(value: NativeControlStyle, scheme: NativeColorScheme? = null) {
        val next = scheme ?: initialTheme.colorScheme
        if (menuScheme != next) {
            menuScheme = next
            sortMenu?.bindTheme(next)
        }
        if (style == value) return
        style = value
        searchField.applyPalette(value.palette)
        searchField.applyStyle(searchFieldStyle.copy(containerColor = value.field))
        bindActionColors(value.palette)
        bindFilter?.invoke()
    }

    private inline fun preservingSearchSelection(action: () -> Unit) {
        val editable = input.text
        val revision = inputRevision
        val start = input.selectionStart
        val end = input.selectionEnd
        action()
        if (input.text === editable && inputRevision == revision &&
            start in 0..editable.length && end in 0..editable.length &&
            (input.selectionStart != start || input.selectionEnd != end)) {
            input.setSelection(start, end)
        }
    }

    private fun showSearchLauncher(shown: Boolean) {
        if (leadingShown == shown) return
        leadingShown = shown
        searchField.setLeadingContent(if (shown) launcher else null)
    }

    private fun updateSearchPresentation(): Unit = preservingSearchSelection {
        val hasQuery = input.text.isNotEmpty()
        showSearchLauncher(!editing && !hasQuery)
        val mode = if (hasQuery) 1 else if (editing) 2 else 0
        if (mode != trailingMode) {
            clear.cancelInput()
            trailingMode = mode
            val name = if (hasQuery) "Clear search" else "Close search"
            clear.contentDescription = name
            clear.tooltipText = name
            clear.visibility = if (mode == 0) GONE else VISIBLE
        }
    }

    fun dismissKeyboard(force: Boolean = false) {
        cancelSearchKeyboardRequest()
        if (!input.hasFocus() && !force && !editing) return
        editing = false
        if (input.hasFocus()) {
            // Native clearFocus can otherwise choose this retained editor again.
            // Suspend only our compound field during that synchronous fallback;
            // an unrelated callback-selected control remains eligible for focus.
            val previous = searchField.descendantFocusability
            searchField.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            try { input.clearFocus() }
            finally { searchField.descendantFocusability = previous }
        }
        input.windowToken?.let { token ->
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(token, 0)
        }
        updateSearchPresentation()
    }

    fun handleBack(): Boolean {
        if (!inputEnabled || !editing && !input.hasFocus()) return false
        preservingSearchSelection {
            val root = rootView
            val token = windowToken
            val owner = root.findFocus()?.takeIf { it === input || it === clear }
            val keyboardReturn = owner != null && !isInTouchMode
            editing = false
            // Publish the logical return target before retiring a focused X; never
            // schedule a later focus request over a newer header/dialog interaction.
            if (input.text.isEmpty()) showSearchLauncher(true)
            val target = if (input.text.isEmpty()) launcher else clear
            if (keyboardReturn && root.findFocus() === owner && inputEnabled && isAttachedToWindow &&
                rootView === root && windowToken == token && hasWindowFocus() &&
                target.isShown && target.isEnabled && target.isFocusable) target.requestFocus()
            dismissKeyboard(force = true)
        }
        return true
    }

    fun querySnapshot(): NativeLibraryQuerySnapshot? {
        val text = input.text.toString()
        val start = input.selectionStart
        val end = input.selectionEnd
        return if (start in 0..text.length && end in 0..text.length) NativeLibraryQuerySnapshot(text, start, end) else null
    }

    fun renderScope(query: String, hidden: Set<LibraryCategory>, enabled: Boolean, typesEnabled: Boolean,
        sort: LibrarySort, selection: NativeLibraryQuerySnapshot?) {
        render(query, hidden, enabled, typesEnabled, sort)
        if (selection != null && selection.query == query && TextUtils.equals(input.text, query) &&
            selection.start in 0..query.length && selection.end in 0..query.length) {
            input.setSelection(selection.start, selection.end)
        }
    }

    private fun cancelSearchKeyboardRequest() { removeCallbacks(showSearchKeyboard) }

    fun focusSearch(): Unit = preservingSearchSelection {
        cancelSearchKeyboardRequest()
        if (input.isEnabled && input.requestFocus() && hasWindowFocus()) post(showSearchKeyboard)
    }
}
