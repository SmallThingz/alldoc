package app.smallthingz.alldoc.ui

import smallthingz.ui.alldoc.AllDocFieldOutlines

import smallthingz.ui.alldoc.AllDocFieldLabels

import smallthingz.ui.alldoc.AllDocEditableFields

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Parcelable
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.text.util.Linkify
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.core.LicenseEntry
import app.smallthingz.alldoc.core.NOTICE_ALIASES_ASSET
import app.smallthingz.alldoc.core.licenseAssetTexts
import app.smallthingz.alldoc.core.licenseCatalog
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.sources.ExampleDocument
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeCircularProgress
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.components.NativeBackdropStyle
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.reverb.ReverbDesign
import smallthingz.ui.MotionDurationScale
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale
import smallthingz.ui.geometry.Offset
import smallthingz.ui.geometry.Size
import smallthingz.ui.input.phase.NativeClickPhaseNode
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.input.phase.NativeWindowPointerCoordinates
import smallthingz.ui.input.phase.PhasePointerRoot
import smallthingz.ui.platform.AndroidUiDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.scroll.NativeVerticalNestedHost
import smallthingz.ui.scroll.NativeVerticalPhaseBinding
import smallthingz.ui.scroll.NativeVerticalScrollAccessibilityBinding
import smallthingz.ui.scroll.NativeVerticalScrollSource
import smallthingz.ui.scroll.NativeVerticalScrollState
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.scroll.NativeWindowScrollAccessibilityEvents
import smallthingz.ui.unit.Density
import java.util.Locale

private data class CatalogRow(val title: String, val detail: String = "", val heading: Boolean = false,
    val selectable: Boolean = false, val sourceOffset: Int = -1, val badge: String? = null, val caption: Boolean = false,
    val action: (() -> Unit)? = null)

private class CatalogList(context: Context) : RecyclerView(context) {
    val selection = NativeTextSelection(this)
    private var selecting = false
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) selecting = false
        val owns = selection.onTouchEvent(event)
        if (owns && !selecting) {
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            selecting = true
        }
        return if (selecting) true else super.dispatchTouchEvent(event)
    }
    override fun dispatchKeyEvent(event: KeyEvent?): Boolean =
        (event != null && selection.onKeyEvent(event)) || super.dispatchKeyEvent(event)
    override fun onDetachedFromWindow() { selection.dismissActions(); super.onDetachedFromWindow() }
}

private class CatalogLayout(context: Context, title: String, private val scope: CoroutineScope,
    private val examples: Boolean = false,
    onBack: () -> Unit) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(n: Int) = (n * density + .5f).toInt()
    private val initialTheme = NativeReaderTheme.palette(context, AppTheme.SYSTEM)
    private val initialPalette = NativeControlStyle(initialTheme).palette
    private fun searchStyle(value: NativeReaderPalette) = NativeLabeledTextFieldStyle(
        containerColor = value.field,
        errorColor = value.error,
        editorStyle = NativeTextFieldStyle(radiusDp = if (examples) 4f else 16f, minHeightDp = 56f, verticalPaddingDp = 16f,
            textStyle = NativeTextStyle(16f, 24f, letterSpacingSp = .5f)),
    )
    val searchRow = NativeLabeledTextField(context, initialPalette,
        if (examples) "Find a format" else "Search licenses", searchStyle(initialTheme))
        .also { AllDocFieldLabels.enable(it); AllDocFieldOutlines.enable(it) }
    val search get() = searchRow.editor
    private val searchIcon = ImageView(context).apply {
        layoutParams = FrameLayout.LayoutParams(dp(48), dp(48))
        scaleType = ImageView.ScaleType.FIT_CENTER
        val inset = dp(12)
        setPadding(inset, inset, inset, inset)
        setImageDrawable(AllDocAppearance.foregroundIcon(this,
            context.getDrawable(R.drawable.ic_reader_search)?.mutate(), initialPalette))
        setColorFilter(initialPalette.muted)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val clear: NativeMaterialButtonView = nativeControlButton(context, "Clear search", R.drawable.ic_reader_close, iconOnly = true) {
        if (enabledForInput && clearAvailable()) {
            if (!search.text.isNullOrEmpty()) search.setText("")
            else if (searchEditing) hideKeyboard()
        }
    }.apply { AllDocAppearance.bindButtonIconGrain(this, initialPalette) }
    private fun clearAvailable() = clear.isEnabled && clear.isAttachedToWindow && clear.isShown
    private val back = nativeControlButton(context, "Back", R.drawable.ic_reader_back, iconOnly = true) {
        if (enabledForInput) { hideKeyboard(); onBack() }
    }.apply { AllDocAppearance.bindButtonIconGrain(this, initialPalette) }
    val list = nativeView(context, ::CatalogList) {
        layoutManager = LinearLayoutManager(context)
        clipToPadding = false
    }
    val titleView = NativeText(context, initialPalette, NativeTextStyle(16f, 24f, weight = 500, letterSpacingSp = .2f)).apply {
        text = title; isAccessibilityHeading = true
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        minimumHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
    }
    private val status = nativeView(context, ::LinearLayout) { orientation = VERTICAL; gravity = Gravity.CENTER }
    private val statusViewport = NativeVerticalViewport(context, NativeVerticalScrollState(),
        Density(density, resources.configuration.fontScale),
        requireNotNull(AndroidUiDispatcher.Main[MonotonicFrameClock]),
        CoroutineScope(scope.coroutineContext + object : MotionDurationScale {
            override val scaleFactor get() = readCachedAnimatorDurationScale(context)
        }),
        object : NativeVerticalNestedHost {
            override fun preScroll(availableY: Float, source: NativeVerticalScrollSource) = 0f
            override fun postScroll(consumedY: Float, availableY: Float, source: NativeVerticalScrollSource) = 0f
            override suspend fun preFling(availableY: Float) = 0f
            override suspend fun postFling(consumedY: Float, availableY: Float) = 0f
        })
    private val statusScroll = NativeVerticalPhaseBinding(statusViewport,
        { ViewConfiguration.get(context).scaledTouchSlop.toFloat() },
        { ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat() }, { false })
    private val statusCoordinates: NativeWindowPointerCoordinates = NativeWindowPointerCoordinates { statusRoot }
    private var statusButtonHits = emptyList<NativeViewPointerHitLayout>()
    private fun statusHit(view: View, nodes: List<NativeViewPhasePointerNode>,
        children: () -> List<NativeViewPointerHitLayout> = { emptyList() }) = object : NativeViewPointerHitLayout {
        override val placed get() = view.isAttachedToWindow && view.isShown
        override val size get() = Size(view.width.toFloat(), view.height.toFloat())
        override val minimumTouchTarget get() = Size.Zero
        override val nodes = nodes
        override val childrenInHitOrder get() = children()
        override fun screenToLocal(screen: Offset) = statusCoordinates.coordinates(view).local(screen)
        override fun withinLayerBounds(local: Offset) = local.x >= 0f && local.x < view.width && local.y >= 0f && local.y < view.height
    }
    // A status-only phase root lets the existing shared drag and button controllers arbitrate
    // one touch stream. The catalog list/search remain on their ordinary dispatch paths.
    private val statusRoot: PhasePointerRoot = PhasePointerRoot(context, statusCoordinates::rootToScreen,
        statusCoordinates::coordinates, statusHit(statusViewport, statusScroll.nodes) { statusButtonHits },
        statusCoordinates::begin)
    private var statusScrollEvents: NativeWindowScrollAccessibilityEvents? = null
    private var statusAccessibility: NativeVerticalScrollAccessibilityBinding? = null
    private var statusSpinner: NativeCircularProgress? = null
    private val adapter = Rows()
    private var palette: NativeReaderPalette? = null
    private var pageBackdrops: NativeBackdropStyle? = null
    private var searchEditing = false
    private var searchFocusTree: ViewTreeObserver? = null
    private val searchFocusObserver = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ ->
        synchronizeSearchFocus()
    }
    private val controlPalette get() = palette?.let { NativeControlStyle(it).palette } ?: initialPalette
    private val badgeColor get() = palette?.secondaryContainer ?: initialTheme.secondaryContainer
    var enabledForInput = true
        set(value) {
            field = value
            back.isEnabled = value
            searchRow.isEnabled = value
            statusViewport.interactionEnabled = value
            if (!value) statusRoot.cancelPointerInput()
            statusSpinner?.setPresentationActive(value)
            for (index in 0 until status.childCount) (status.getChildAt(index) as? NativeMaterialButtonView)?.bindReaderAction(controlPalette, enabled = value,
                ink = if (value) controlPalette.accent else controlPalette.muted)
        }
    init {
        orientation = VERTICAL
        background = ColorDrawable(initialTheme.surface)
        val header = nativeView(context, ::LinearLayout) {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(4), 0, dp(4), 0)
        }
        header.addView(back, LayoutParams(dp(48), dp(48)))
        header.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        AllDocEditableFields.enable(search)
        search.isSingleLine = true
        search.imeOptions = EditorInfo.IME_ACTION_SEARCH
        updateSearchPresentation()
        search.setOnFocusChangeListener { _, focused ->
            if (focused) updateSearchEditing(true)
        }
        search.observeText {
            if (it.isEmpty() && clear.hasFocus()) search.requestFocus()
            updateSearchPresentation()
        }
        addView(searchRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), if (examples) 0 else dp(4), dp(16), if (examples) 0 else dp(4))
        })
        val body = nativeView(context, ::FrameLayout)
        body.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
        statusViewport.setContent(status)
        statusRoot.addView(statusViewport, FrameLayout.LayoutParams(-1, -1))
        body.addView(statusRoot, FrameLayout.LayoutParams(-1, -1))
        addView(body, LayoutParams(-1, 0, 1f))
        list.adapter = adapter
        search.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(); true } else false }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        searchFocusTree = viewTreeObserver.also { it.addOnGlobalFocusChangeListener(searchFocusObserver) }
        val events = NativeWindowScrollAccessibilityEvents(statusRoot, scope,
            { statusRoot.invalidate() }, { statusRoot.invalidate() }, {})
        statusScrollEvents = events
        statusAccessibility = NativeVerticalScrollAccessibilityBinding(statusViewport, events) { statusRoot.isShown }
        synchronizeSearchFocus()
    }
    override fun onDetachedFromWindow() {
        searchFocusTree?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(searchFocusObserver)
        searchFocusTree = null
        statusAccessibility?.close(); statusAccessibility = null
        statusScrollEvents?.close(); statusScrollEvents = null
        super.onDetachedFromWindow()
    }
    private fun synchronizeSearchFocus() {
        // Use current ownership: an earlier listener may already have redirected focus.
        val focused = rootView.findFocus()
        // Entering touch mode can clear keyboard focus before pointer hit testing.
        // Keep X available in that gap; actual outside focus or explicit Close still ends editing.
        if (searchEditing && focused == null && isInTouchMode && enabledForInput && searchRow.isShown) return
        updateSearchEditing(focused === search || focused === clear)
    }
    private fun updateSearchEditing(editing: Boolean) {
        if (searchEditing == editing) return
        searchEditing = editing
        if (editing && search.hasFocus() && search.text.isNullOrEmpty() && search.isInTouchMode && search.isAttachedToWindow) {
            // Replacing the slots changes editor padding and clears TextView's layout mid-tap.
            val window = search.windowToken
            search.post {
                if (searchEditing && enabledForInput && search.isAttachedToWindow && search.windowToken == window &&
                    search.isShown && search.hasFocus()) updateSearchPresentation()
            }
        } else updateSearchPresentation()
    }
    private fun updateSearchPresentation() {
        val hasQuery = !search.text.isNullOrEmpty()
        val closingSearch = searchEditing && !hasQuery
        searchRow.setLeadingContent(if (searchEditing || hasQuery) null else searchIcon)
        val description = if (closingSearch) "Close search" else "Clear search"
        if (clear.contentDescription != description) {
            clear.contentDescription = description
            clear.tooltipText = description
        }
        searchRow.setTrailingContent(if (hasQuery || closingSearch) clear else null)
    }
    fun hideKeyboard() {
        searchEditing = false
        val ownedFocus = searchRow.findFocus()?.takeIf { it === search || it === clear }
        // Native fallback must not reselect our editor while retiring a focused X.
        // A callback-selected control outside this field remains eligible for focus.
        val previous = searchRow.descendantFocusability
        searchRow.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        try {
            ownedFocus?.clearFocus()
            updateSearchPresentation()
        } finally {
            searchRow.descendantFocusability = previous
        }
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0)
    }
    fun status(message: String?, retry: (() -> Unit)? = null, loading: Boolean = false) {
        statusRoot.cancelPointerInput()
        statusButtonHits = emptyList()
        status.removeAllViews(); statusRoot.visibility = if (message != null || loading) VISIBLE else GONE
        list.visibility = if (statusRoot.visibility == VISIBLE) GONE else VISIBLE
        statusSpinner = if (loading) readerCircularProgress(context, controlPalette.accent, scope).apply {
            AllDocAppearance.bindProgress(this, controlPalette)
            contentDescription = message ?: "Loading"
            setPresentationActive(enabledForInput)
        } else null
        statusSpinner?.let { spinner ->
            val slot = FrameLayout(context).apply {
                addView(spinner, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            }
            status.addView(slot, LayoutParams(dp(28), dp(28)))
        }
        if (message != null) status.addView(NativeText(context, controlPalette, NativeTextStyle(14f, 20f, letterSpacingSp = .2f)).apply {
            text = message; gravity = Gravity.CENTER
            if (loading) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        if (retry != null) status.addView(readerAction(context, "Retry", controlPalette) {
            if (enabledForInput) retry()
        }.apply {
            contentDescription = "Retry"
            bindReaderAction(controlPalette, enabled = enabledForInput,
                ink = if (enabledForInput) controlPalette.accent else controlPalette.muted)
            statusButtonHits = listOf(statusHit(this,
                listOf(NativeClickPhaseNode(this, nativeClickEndpoint, statusScroll::interested))))
        })
    }
    fun rows(rows: List<CatalogRow>) {
        val details = rows.any { it.sourceOffset >= 0 }
        list.setPadding(if (examples || details) dp(16) else 0,
            if (examples) dp(16) else if (details) dp(8) else 0,
            if (examples || details) dp(16) else 0,
            if (details) dp(8) else dp(16))
        adapter.items = rows; adapter.notifyDataSetChanged()
    }
    fun applyPalette(value: NativeReaderPalette, appearance: NativeUiAppearance = ReverbDesign.appearance) {
        if (palette == value && pageBackdrops == appearance.backdrops) return
        palette = value
        pageBackdrops = appearance.backdrops
        background = NativeReaderTheme.background(context, value, appearance = appearance)
        val controls = controlPalette
        back.bindReaderAction(controls, enabled = enabledForInput, container = if (examples) Color.TRANSPARENT else controls.selection)
        titleView.applyPalette(controls)
        searchRow.applyPalette(controls)
        searchRow.applyStyle(searchStyle(value))
        AllDocAppearance.bindForegroundIcon(searchIcon.drawable, controls)
        searchIcon.setColorFilter(controls.muted)
        clear.bindReaderAction(controls, enabled = enabledForInput, ink = controls.muted)
        for (index in 0 until status.childCount) {
            when (val child = status.getChildAt(index)) {
                is NativeText -> child.applyPalette(controls)
                is NativeMaterialButtonView -> child.bindReaderAction(controls, enabled = enabledForInput,
                    ink = if (enabledForInput) controls.accent else controls.muted)
            }
        }
        statusSpinner?.let {
            it.setColor(controls.accent)
            AllDocAppearance.bindProgress(it, controls)
        }
        adapter.notifyDataSetChanged()
    }
    private inner class Rows : RecyclerView.Adapter<RowHolder>() {
        var items = emptyList<CatalogRow>()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val surface = NativeSurface(context, NativeSurfaceStyle(Color.TRANSPARENT, cornerRadiusDp = 0f))
            surface.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            val row = nativeView(context, ::LinearLayout) { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val badgeSurface = NativeSurface(context, NativeSurfaceStyle(badgeColor, cornerRadiusDp = 6f))
            val badge = NativeText(context, controlPalette, NativeTextStyle(12f, 16f, weight = 500, letterSpacingSp = .5f)).apply {
                gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                minimumHeight = dp(44); setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            badgeSurface.addView(badge, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            row.addView(badgeSurface, LayoutParams(dp(64), LayoutParams.WRAP_CONTENT))
            val column = nativeView(context, ::LinearLayout) { orientation = VERTICAL }
            val title = NativeText(context, controlPalette, NativeTextStyle(16f, 24f))
            val detail = NativeText(context, controlPalette, NativeTextStyle(14f, 20f), NativeTextRole.MUTED)
            column.addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            column.addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            row.addView(column, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            val chevron = nativeView(context, ::ImageView) {
                setImageDrawable(AllDocAppearance.foregroundIcon(this,
                    context.getDrawable(R.drawable.ic_reader_arrow_forward_ios)?.mutate(), controlPalette))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(chevron, LayoutParams(dp(16), dp(16)).apply { marginStart = dp(16) })
            surface.addView(row, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            surface.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (host.isClickable) info.className = android.widget.Button::class.java.name
                }
            }
            return RowHolder(surface, row, column, badgeSurface, badge, title, detail, chevron)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val row = items[position]
            list.selection.unbindRow(holder.title)
            val example = row.badge != null
            val action = row.action != null
            val details = row.sourceOffset >= 0
            val colors = controlPalette
            AllDocAppearance.bindSurface(holder.surface, colors, NativeSurfaceStyle(
                fillColor = if (example) colors.raised else Color.TRANSPARENT,
                cornerRadiusDp = if (example) 8f else 0f,
                rippleColor = if (action) (colors.accent and 0x00ffffff) or 0x1f000000 else null,
                focusOutlineColor = if (action) colors.accent else null,
            ))
            holder.row.minimumHeight = if (action) dp(72) else 0
            if (example) holder.row.setPadding(dp(12), dp(12), dp(12), dp(12))
            else if (action) holder.row.setPadding(dp(16), dp(8), dp(16), dp(8))
            else if (row.heading && !details) holder.row.setPaddingRelative(dp(12), dp(12), 0, dp(4))
            else holder.row.setPadding(0, 0, 0, 0)
            (holder.surface.layoutParams as RecyclerView.LayoutParams).bottomMargin =
                if (position == items.lastIndex) 0 else if (examples) dp(4) else if (details) dp(12) else 0
            holder.badgeSurface.visibility = if (example) VISIBLE else GONE
            AllDocAppearance.bindSurface(holder.badgeSurface, colors, NativeSurfaceStyle(badgeColor, cornerRadiusDp = 6f))
            holder.badge.text = row.badge.orEmpty(); holder.badge.applyPalette(colors)
            (holder.column.layoutParams as LayoutParams).marginStart = if (example) dp(12) else 0
            holder.chevron.visibility = if (action && !example) VISIBLE else GONE
            AllDocAppearance.bindForegroundIcon(holder.chevron.drawable, colors)
            holder.chevron.imageTintList = android.content.res.ColorStateList.valueOf(colors.muted)
            holder.title.applyPalette(colors)
            holder.title.applyStyle(if (row.heading || row.caption) NativeTextStyle(14f, 20f, weight = 500, letterSpacingSp = .1f)
                else if (details) NativeTextStyle(14f, 20f, letterSpacingSp = .2f)
                else NativeTextStyle(16f, 24f, letterSpacingSp = .5f))
            holder.title.setRole(if (row.caption || row.heading && !details) NativeTextRole.MUTED else NativeTextRole.CONTENT)
            holder.title.maxLines = if (example) 2 else if (action) 1 else Int.MAX_VALUE
            holder.title.ellipsize = if (action) TextUtils.TruncateAt.END else null
            holder.detail.applyPalette(colors)
            holder.detail.applyStyle(if (example) NativeTextStyle(12f, 16f, letterSpacingSp = .4f)
                else NativeTextStyle(14f, 20f, letterSpacingSp = .2f))
            holder.detail.maxLines = if (action) 2 else Int.MAX_VALUE
            holder.detail.ellipsize = if (action) TextUtils.TruncateAt.END else null
            (holder.detail.layoutParams as LayoutParams).topMargin = if (example) dp(2) else 0
            holder.title.text = row.title; holder.title.isAccessibilityHeading = row.heading
            holder.title.setLinkTextColor(colors.accent)
            holder.title.setTextIsSelectable(false)
            if (row.selectable) Linkify.addLinks(holder.title, Linkify.WEB_URLS)
            else holder.title.movementMethod = null
            if (row.sourceOffset >= 0) list.selection.bindRow(holder.title, row.sourceOffset, row.title.length)
            holder.detail.text = row.detail; holder.detail.visibility = if (row.detail.isEmpty()) GONE else VISIBLE
            holder.itemView.setOnClickListener(if (row.action == null) null else View.OnClickListener { if (enabledForInput) row.action.invoke() })
            holder.itemView.isClickable = action; holder.itemView.isFocusable = action
        }
        override fun onViewRecycled(holder: RowHolder) {
            list.selection.unbindRow(holder.title)
            super.onViewRecycled(holder)
        }
    }
    private class RowHolder(val surface: NativeSurface, val row: LinearLayout, val column: LinearLayout,
        val badgeSurface: NativeSurface, val badge: NativeText, val title: NativeText, val detail: NativeText,
        val chevron: ImageView) : RecyclerView.ViewHolder(surface)
}

private fun EditText.observeText(change: (String) -> Unit) = addTextChangedListener(object : TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { change(s?.toString().orEmpty()) }
    override fun afterTextChanged(s: Editable?) = Unit
})

internal class NativeExamplesRoute(context: Context, owner: LifecycleOwner,
    private val onBack: () -> Unit, private val onOpen: (ExampleDocument) -> Unit,
    private val appTheme: () -> AppTheme = { AppTheme.SYSTEM },
    private val appAppearance: () -> AppAppearance = { AppAppearance(appTheme()) }) : NativeReaderRoute {
    private val scope = owner.lifecycleScope
    private val layout = CatalogLayout(context, "Examples", scope, examples = true, onBack = onBack)
    override val view: View get() = layout
    private var active = false
    private var disposed = false
    private var load: Job? = null
    private var entries: List<ExampleDocument>? = null
    private var failed = false
    private var savedScroll: Parcelable? = null
    init {
        layout.search.hint = "Find a format"
        layout.search.observeText { value ->
            val bounded = value.takeScalarSafe(128)
            if (value != bounded) { layout.search.setText(bounded); layout.search.setSelection(bounded.length) }
            savedScroll = null; layout.list.scrollToPosition(0); render()
        }
        reload()
    }
    private fun reload() {
        load?.cancel(); failed = false; entries = null; render()
        load = scope.launch {
            try { entries = withContext(Dispatchers.IO) { ExampleDocuments.list(view.context.applicationContext) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            if (!disposed) render()
        }
    }
    private fun render() {
        if (disposed) return
        if (failed) { layout.status("Examples unavailable", ::reload); return }
        val all = entries ?: run { layout.status(null, loading = true); return }
        val term = layout.search.text.toString().trim()
        val filtered = all.filter { term.isEmpty() || it.title.contains(term, true) || it.name.contains(term, true) ||
            it.extension.contains(term, true) || it.description.contains(term, true) || it.category.contains(term, true) }
        if (filtered.isEmpty()) { layout.status("No matches"); return }
        val rows = ArrayList<CatalogRow>()
        filtered.groupBy { it.category }.forEach { (category, examples) ->
            rows.add(CatalogRow(category, heading = true))
            examples.forEach { example -> rows.add(CatalogRow(example.title, example.description,
                badge = example.extension.uppercase(Locale.ROOT),
                action = { if (active && !disposed) { layout.hideKeyboard(); onOpen(example) } })) }
        }
        layout.rows(rows); layout.status(null)
        savedScroll?.let { layout.list.layoutManager?.onRestoreInstanceState(it); savedScroll = null }
    }
    override fun saveState(out: Bundle) {
        out.putString("query", layout.search.text.toString())
        out.putParcelable("scroll", savedScroll ?: layout.list.layoutManager?.onSaveInstanceState())
    }
    override fun restoreState(saved: Bundle) {
        layout.search.setText(saved.getString("query").orEmpty()); savedScroll = saved.getParcelable("scroll"); render()
    }
    fun applyPalette(palette: NativeReaderPalette, appearance: NativeUiAppearance = ReverbDesign.appearance) =
        layout.applyPalette(palette, appearance)
    override fun canPredictBack() = true
    override fun bind(active: Boolean) {
        layout.applyPalette(NativeReaderTheme.palette(view.context, appAppearance()))
        this.active = active; layout.enabledForInput = active; layout.search.isEnabled = active
        if (!active) { layout.list.stopScroll(); layout.list.selection.dismissActions() }
    }
    override fun dispose() { disposed = true; active = false; layout.enabledForInput = false; load?.cancel(); layout.list.stopScroll(); layout.list.selection.close() }
}

internal class NativeLicensesRoute(context: Context, owner: LifecycleOwner,
    private val onBack: () -> Unit, private val appTheme: () -> AppTheme = { AppTheme.SYSTEM },
    private val appAppearance: () -> AppAppearance = { AppAppearance(appTheme()) }) : NativeReaderRoute {
    private val scope = owner.lifecycleScope
    private val layout = CatalogLayout(context, "Licenses", scope) { if (!handleBack()) onBack() }
    override val view: View get() = layout
    private var active = false
    private var disposed = false
    private var load: Job? = null
    private var entries: List<LicenseEntry>? = null
    private var failed = false
    private var selected: String? = null
    private var savedScroll: Parcelable? = null
    private var listScroll: Parcelable? = null
    private var detailRows: List<CatalogRow>? = null
    init {
        layout.search.hint = "Search licenses"
        layout.search.observeText { value ->
            val bounded = value.takeScalarSafe(128)
            if (value != bounded) { layout.search.setText(bounded); layout.search.setSelection(bounded.length) }
            savedScroll = null; layout.list.scrollToPosition(0); render()
        }
        reload()
    }
    private fun retryLoad() {
        if (active && !disposed) reload()
    }
    private fun reload() {
        if (disposed) return
        load?.cancel(); failed = false; entries = null; render()
        load = scope.launch {
            try {
                entries = withContext(Dispatchers.IO) {
                    val assets = view.context.assets
                    val rootNames = assets.list("").orEmpty()
                    val paths = rootNames.filter { it.endsWith("notices.txt") || it.endsWith("license.txt") } +
                        assets.list("diagrams/licenses").orEmpty().filter { it.endsWith(".txt") }.map { "diagrams/licenses/$it" } +
                        assets.list("fonts/catalog").orEmpty().filter { it.endsWith("-OFL.txt") }.map { "fonts/catalog/$it" }
                    val aliases = if (NOTICE_ALIASES_ASSET in rootNames)
                        assets.open(NOTICE_ALIASES_ASSET).bufferedReader().use { it.readText() } else null
                    licenseCatalog(licenseAssetTexts(paths, aliases) { path -> assets.open(path).use { it.readBytes() } })
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            if (!disposed) { if (!failed && selected != null) prepareDetail() else render() }
        }
    }
    private fun prepareDetail() {
        val entry = entries?.firstOrNull { it.id == selected }
        if (entry == null) { selected = null; detailRows = null; render(); return }
        detailRows = null; render(); load?.cancel()
        load = scope.launch {
            val (rows, source) = withContext(Dispatchers.Default) {
                val text = StringBuilder()
                val result = ArrayList<CatalogRow>()
                fun append(value: String, heading: Boolean = false, links: Boolean = false, caption: Boolean = false) {
                    if (text.isNotEmpty()) text.append('\n')
                    val offset = text.length
                    text.append(value)
                    result.add(CatalogRow(value, heading = heading, selectable = links, sourceOffset = offset, caption = caption))
                }
                if (entry.version.isNotEmpty()) append(entry.version, caption = true)
                entry.notices.forEach { notice ->
                    append(notice.title, heading = true)
                    text.append('\n')
                    val chunks = splitText(notice.text)
                    chunks.forEachIndexed { index, value ->
                        val offset = text.length
                        text.append(value)
                        result.add(CatalogRow(visibleTextChunk(value, index == chunks.lastIndex),
                            selectable = true, sourceOffset = offset))
                    }
                }
                result to text.toString()
            }
            if (!disposed && selected == entry.id) {
                layout.list.selection.updateSource(entry.id.hashCode().toLong(), source)
                detailRows = rows; render()
            }
        }
    }
    private fun render() {
        if (disposed) return
        layout.searchRow.visibility = if (selected == null) View.VISIBLE else View.GONE
        if (failed) { layout.status("Couldn’t load licenses", ::retryLoad); return }
        val all = entries ?: run { layout.status("Loading licenses…", loading = true); return }
        layout.titleView.text = all.firstOrNull { it.id == selected }?.name ?: "Licenses"
        if (all.isEmpty()) { layout.status("No licenses available", ::retryLoad); return }
        if (selected != null) {
            val rows = detailRows ?: run { layout.status("Loading license…", loading = true); return }
            layout.rows(rows); layout.status(null)
        } else {
            val term = layout.search.text.toString().trim()
            val filtered = all.filter { term.isEmpty() || it.name.contains(term, true) || it.id.contains(term, true) || it.summary.contains(term, true) }
            if (filtered.isEmpty()) { layout.status("No matching licenses"); return }
            layout.rows(filtered.map { entry -> CatalogRow(entry.name, entry.displaySummary, action = {
                if (active && !disposed) {
                    layout.hideKeyboard(); listScroll = layout.list.layoutManager?.onSaveInstanceState()
                    selected = entry.id; savedScroll = null; prepareDetail()
                }
            }) }); layout.status(null)
        }
        savedScroll?.let { layout.list.layoutManager?.onRestoreInstanceState(it); savedScroll = null }
    }
    override fun handleBack(): Boolean {
        if (selected == null) return false
        load?.cancel(); layout.list.selection.updateSource(0L, "")
        selected = null; detailRows = null; savedScroll = listScroll; listScroll = null; render(); return true
    }
    override fun saveState(out: Bundle) {
        out.putString("query", layout.search.text.toString().takeScalarSafe(128)); out.putString("selected", selected)
        out.putParcelable("scroll", savedScroll ?: layout.list.layoutManager?.onSaveInstanceState())
        out.putParcelable("listScroll", listScroll)
    }
    override fun restoreState(saved: Bundle) {
        layout.search.setText(saved.getString("query").orEmpty().takeScalarSafe(128)); selected = saved.getString("selected")
        savedScroll = saved.getParcelable("scroll"); listScroll = saved.getParcelable("listScroll")
        if (selected != null && entries != null) prepareDetail() else render()
    }
    fun applyPalette(palette: NativeReaderPalette, appearance: NativeUiAppearance = ReverbDesign.appearance) =
        layout.applyPalette(palette, appearance)
    override fun canPredictBack() = selected == null
    override fun bind(active: Boolean) {
        layout.applyPalette(NativeReaderTheme.palette(view.context, appAppearance()))
        this.active = active; layout.enabledForInput = active; layout.search.isEnabled = active
        if (!active) { layout.list.stopScroll(); layout.list.selection.dismissActions() }
    }
    override fun dispose() {
        disposed = true; active = false
        layout.enabledForInput = false; layout.search.isEnabled = false
        load?.cancel(); layout.list.stopScroll(); layout.list.selection.close()
    }
}
