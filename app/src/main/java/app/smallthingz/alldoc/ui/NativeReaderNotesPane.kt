package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import app.smallthingz.alldoc.R
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.dsl.child
import smallthingz.ui.dsl.nativeView

internal data class NativeReaderNotesPosition(val identity: Long, val currentPageOnly: Boolean,
    val page: Int, val firstItem: Int, val offset: Int)

/** A retained notes pane; binding updates rows without replacing selectable text views. */
internal class NativeReaderNotesPane(context: Context) : NativeSurface(context,
    NativeSurfaceStyle(nativeSystemControlPalette(context).surface, cornerRadiusDp = 0f, outlineWidthDp = 0f)) {
    private sealed interface Row {
        data class Note(val note: DocumentNote) : Row
        data class Message(val text: String, val small: Boolean = false) : Row
        data object Retry : Row
        data object Loading : Row
    }
    private val content = nativeView(context, ::LinearLayout) { orientation = LinearLayout.HORIZONTAL }
    private val list = nativeView(context, ::RecyclerView)
    private val filter = nativeControlButton(context, "Show current page notes", R.drawable.ic_reader_filter_list,
        iconOnly = true, action = ::toggleFilter)
    private val adapter = NotesAdapter()
    private val progressScope = readerProgressScope(this)
    private var info: DocumentInfo? = null
    private var notes: DocumentNotes? = null
    private var loading = false
    private var currentPage = 0
    private var identity: Long? = null
    private var currentPageOnly = true
    private var active = true
    private var inputAllowed: () -> Boolean = { true }
    private var onPage: (Int) -> Unit = {}
    private var onRetry: (() -> Unit)? = null
    private var onSizingChange: () -> Unit = {}
    private var navigationRevision = 0
    private var bindingRevision = 0L
    private var palette: NativeReaderPalette? = null
    private var controls: ControlPalette = nativeSystemControlPalette(context)
    private var pendingPosition: NativeReaderNotesPosition? = null
    private var resetPending = false
    private var sizingPending = false
    private var configurationChanged = false

    init {
        filter.exposeReaderActionState()
        ViewCompat.setAccessibilityPaneTitle(this, "Notes and comments")
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter
        list.setPadding(dp(12), dp(8), dp(12), dp(8))
        list.clipToPadding = false
        list.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val position = parent.getChildAdapterPosition(view)
                outRect.bottom = if (position != RecyclerView.NO_POSITION && position < adapter.itemCount - 1) dp(12) else 0
            }
        })
        // Under an exact route height, the scroll viewport owns all available space.
        // desiredHeight still measures with AT_MOST and retains intrinsic short Notes.
        content.child(list, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        content.child(filter, LinearLayout.LayoutParams(dp(48), dp(48)))
        child(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun toggleFilter() {
        if (active && inputAllowed()) {
            currentPageOnly = !currentPageOnly
            bindingRevision++
            list.scrollToPosition(0)
            render()
            onSizingChange()
        }
    }

    fun bind(info: DocumentInfo, notes: DocumentNotes, loading: Boolean, currentPage: Int,
        identity: Long, active: Boolean, inputAllowed: () -> Boolean, onPage: (Int) -> Unit,
        onRetry: (() -> Unit)?, onSizingChange: () -> Unit, navigationRevision: Int) {
        val rowOwnerChanged = this.identity != identity || this.notes != notes ||
            this.currentPage != currentPage || this.active != active
        if (rowOwnerChanged) bindingRevision++
        val rowsChanged = rowOwnerChanged || this.loading != loading || this.info?.supportsNotes != info.supportsNotes ||
            this.info?.pageCount != info.pageCount || (this.onRetry == null) != (onRetry == null) || configurationChanged
        val reset = this.identity != identity || (currentPageOnly && this.currentPage != currentPage)
        if (this.identity != identity) {
            filter.cancelInput()
            currentPageOnly = pendingPosition?.takeIf { it.identity == identity }?.currentPageOnly ?: true
            sizingPending = false
        }
        if (this.identity == identity && this.navigationRevision != navigationRevision && currentPageOnly) sizingPending = true
        val wasLoading = this.loading
        this.info = info
        this.notes = notes
        this.loading = loading
        this.currentPage = currentPage
        this.identity = identity
        val progressActive = active && loading
        val changeProgressMotion = progressActive != (this.active && wasLoading)
        this.active = active
        this.inputAllowed = inputAllowed
        this.onPage = onPage
        this.onRetry = onRetry
        this.onSizingChange = onSizingChange
        this.navigationRevision = navigationRevision
        if (!active) list.stopScroll()
        if (rowsChanged) render()
        if (changeProgressMotion) for (index in 0 until list.childCount)
            (list.getChildAt(index) as? LoadingRow)?.setLoadingActive(progressActive)
        if (reset) resetPending = true
        if (active && !loading) {
            val restored = pendingPosition?.takeIf { it.identity == identity }
            if (restored != null) {
                if (!restored.currentPageOnly || restored.page == currentPage) {
                    (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(restored.firstItem.coerceAtLeast(0), restored.offset)
                    resetPending = false
                }
                pendingPosition = null
            }
            if (resetPending) { list.scrollToPosition(0); resetPending = false }
        }
        if (sizingPending && active && inputAllowed() && !loading) { sizingPending = false; onSizingChange() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Refresh only at an actual configuration boundary, before adapter notifications.
        controls = palette?.let { NativeControlStyle(it).palette } ?: nativeSystemControlPalette(context)
        configurationChanged = true
    }

    private fun render() {
        val info = info ?: return
        val notes = notes ?: return
        configurationChanged = false
        val hasOtherPages = notes.entries.any { !it.includesPage(currentPage) }
        filter.visibility = if (!loading && info.supportsNotes && hasOtherPages) View.VISIBLE else View.GONE
        filter.contentDescription = if (currentPageOnly) "Show all notes" else "Show current page notes"
        filter.tooltipText = filter.contentDescription
        filter.isSelected = !currentPageOnly
        filter.bindReaderAction(controls, enabled = active, container = controls.selection)
        val rows = mutableListOf<Row>()
        when {
            !info.supportsNotes -> rows += Row.Message("Notes and comments are not supported for this format.")
            loading -> rows += Row.Loading
            else -> {
                val entries = if (currentPageOnly) notes.entries.filter { it.includesPage(currentPage) } else notes.entries
                if (entries.isEmpty() && notes.warnings.isEmpty() && !notes.truncated)
                    rows += Row.Message(if (notes.entries.isEmpty()) "No notes." else "No notes on this page.")
                rows += entries.map(Row::Note)
                if (notes.truncated) rows += Row.Message("Some note content was omitted.", small = true)
                rows += notes.warnings.map { Row.Message(it, small = true) }
                if (onRetry != null) rows += Row.Retry
            }
        }
        adapter.submit(rows)
    }

    fun release() {
        active = false
        identity = null
        bindingRevision++
        list.stopScroll()
        list.adapter = null
        filter.close()
    }

    fun savePosition(): NativeReaderNotesPosition? {
        pendingPosition?.takeIf { identity == null || it.identity == identity }?.let { return it }
        val document = identity ?: return pendingPosition
        val manager = list.layoutManager as LinearLayoutManager
        val index = manager.findFirstVisibleItemPosition().coerceAtLeast(0)
        return NativeReaderNotesPosition(document, currentPageOnly, currentPage, index,
            manager.findViewByPosition(index)?.top?.minus(list.paddingTop) ?: 0)
    }

    fun restorePosition(position: NativeReaderNotesPosition) { pendingPosition = position }

    /** Measures only the visible viewport; the caller supplies its portrait height cap. */
    fun desiredHeight(width: Int, maxHeight: Int): Int {
        if (width <= 0 || maxHeight <= 0) return 0
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
        return measuredHeight.coerceAtMost(maxHeight)
    }

    fun applyPalette(value: NativeReaderPalette) {
        if (palette == value) return
        palette = value
        controls = NativeControlStyle(value).palette
        AllDocAppearance.bindSurface(this, controls,
            NativeSurfaceStyle(value.surface, cornerRadiusDp = 0f, outlineWidthDp = 0f))
        filter.bindReaderAction(controls, enabled = active, container = controls.selection)
        adapter.notifyItemRangeChanged(0, adapter.itemCount)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        active && inputAllowed() && super.dispatchTouchEvent(event)

    private inner class NotesAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Row> = emptyList()
        fun submit(next: List<Row>) {
            val previous = rows
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(old: Int, new: Int) = previous[old] == next[new]
                override fun areContentsTheSame(old: Int, new: Int) = previous[old] == next[new]
            })
            rows = next
            diff.dispatchUpdatesTo(this)
            // The current page and input state also affect row actions.
            notifyItemRangeChanged(0, rows.size, Unit)
        }
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Row.Note -> 0; is Row.Message -> 1; Row.Retry -> 2; Row.Loading -> 3
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = when (viewType) {
                0 -> nativeView(context, ::NativeReaderNoteView)
                1 -> NativeText(context, nativeSystemControlPalette(context), NativeTextStyle(14f, 20f))
                2 -> nativeControlButton(context, "Retry notes") { if (active && inputAllowed()) onRetry?.invoke() }
                else -> LoadingRow(context, progressScope)
            }
            view.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            return object : RecyclerView.ViewHolder(view) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Note -> {
                    val note = row.note
                    val boundIdentity = identity
                    val revision = bindingRevision
                    val page = note.navigationPage?.takeIf { it in 0 until (info?.pageCount ?: 0) }
                    val label = listOfNotNull(note.author.takeIf { it.isNotBlank() },
                        note.location.takeIf { it.isNotBlank() && (!currentPageOnly && page == currentPage || page == null ||
                            it != "Page ${page + 1}" && it != "Slide ${page + 1}") }).joinToString(" · ")
                    (holder.itemView as NativeReaderNoteView).bind(label, note.text, page?.takeUnless { note.includesPage(currentPage) },
                        active, { active && identity == boundIdentity && revision == bindingRevision && inputAllowed() },
                        { if (active && identity == boundIdentity && revision == bindingRevision && inputAllowed()) onPage(it) },
                        palette?.content ?: color(android.R.attr.textColorPrimary),
                        palette?.muted ?: color(android.R.attr.textColorSecondary), palette?.accent ?: color(android.R.attr.colorAccent),
                        palette?.raised ?: Color.GRAY,
                        boundIdentity, dividerPalette = controls)
                }
                is Row.Message -> (holder.itemView as NativeText).apply {
                    text = row.text
                    applyStyle(if (row.small) NativeTextStyle(12f, 16f, letterSpacingSp = .4f)
                        else NativeTextStyle(14f, 20f, letterSpacingSp = .25f))
                    palette?.let { applyPalette(NativeControlStyle(it).palette) }
                }
                Row.Retry -> {
                    (holder.itemView as NativeMaterialButtonView).bindReaderAction(controls, enabled = active, container = controls.selection)
                }
                Row.Loading -> (holder.itemView as LoadingRow).apply {
                    palette?.let { applyPalette(NativeControlStyle(it).palette) }
                    setLoadingActive(active && loading)
                }
            }
        }
        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            (holder.itemView as? LoadingRow)?.setLoadingActive(active && loading)
        }
        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            (holder.itemView as? NativeReaderNoteView)?.release()
            super.onViewRecycled(holder)
        }
    }
    private class LoadingRow(context: Context, scope: kotlinx.coroutines.CoroutineScope) : LinearLayout(context) {
        private val colors = nativeSystemControlPalette(context)
        private val progress = readerCircularProgress(context, colors.accent, scope)
        private val label = NativeText(context, colors,
            NativeTextStyle(16f, 24f, letterSpacingSp = .5f)).apply { text = context.getString(R.string.reader_loading) }
        init {
            orientation = HORIZONTAL
            addView(progress, LayoutParams(context.readerDp(20), context.readerDp(20)))
            addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = context.readerDp(12) })
        }
        fun setLoadingActive(active: Boolean) = progress.setPresentationActive(active)
        fun applyPalette(palette: ControlPalette) {
            progress.setColor(palette.accent)
            AllDocAppearance.bindProgress(progress, palette)
            label.applyPalette(palette)
        }
    }
    private fun color(attribute: Int): Int {
        val value = TypedValue()
        return if (context.theme.resolveAttribute(attribute, value, true)) {
            if (value.resourceId != 0) context.getColorStateList(value.resourceId)?.defaultColor ?: value.data else value.data
        } else Color.BLACK
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
