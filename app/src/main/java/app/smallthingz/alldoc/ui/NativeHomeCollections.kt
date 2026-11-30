package app.smallthingz.alldoc.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.os.Bundle
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.state.LibraryFolderPath
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.alldoc.AllDocHomeGridFocus
import smallthingz.ui.alldoc.AllDocHomeGroupGrain
import smallthingz.ui.components.NativeCornerRadii
import smallthingz.ui.components.NativeGroupEdges
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeDeterminateLinearProgress
import kotlinx.coroutines.CoroutineScope
import smallthingz.ui.components.NativeSurfaceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.dsl.child
import smallthingz.ui.dsl.nativeView
import smallthingz.ui.scroll.nativeIsAutomaticFocusRectangle
import smallthingz.ui.unit.Density
import smallthingz.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicInteger

private val nativeRecentFirstCorners = NativeCornerRadii(16f, 16f, 0f, 0f)
private val nativeRecentLastCorners = NativeCornerRadii(0f, 0f, 16f, 16f)
private val nativeRecentFirstEdges = NativeGroupEdges(first = true, last = false)
private val nativeRecentMiddleEdges = NativeGroupEdges(first = false, last = false)
private val nativeRecentLastEdges = NativeGroupEdges(first = false, last = true)

private val nextHomeAction = AtomicInteger(0x3f000000)
private fun nativeHomeActionId(): Int = nextHomeAction.getAndIncrement().also { check(it > 0) }

internal fun nativeLibraryColumns(width: Int, density: Float, step: Int, captionTextPixels: Float): Int {
    val available = (width - 2 * (10 * density).roundToInt()).coerceAtLeast(0)
    val gutters = 2 * (6 * density).roundToInt()
    // Match the actual converted 14sp caption, including nonlinear Android font scaling.
    val captionDensity = max(density, captionTextPixels / 14f)
    val minimumCell = ((96 + step.coerceIn(0, 2) * 48) * captionDensity).roundToInt()
    val columns = max(1, available / (minimumCell + gutters).coerceAtLeast(1))
    return if (width < 600 * density) columns.coerceAtMost(3) else columns
}
internal fun nativeLibraryCellWidth(width: Int, density: Float, step: Int, captionTextPixels: Float): Int {
    val columns = nativeLibraryColumns(width, density, step, captionTextPixels)
    return ((width - 2 * (10 * density).roundToInt()) / columns - 2 * (6 * density).roundToInt()).coerceAtLeast(1)
}

internal enum class NativeHomeKind { RECENT, COVER, HEADER, MESSAGE, LOADING, ACTION }
internal enum class NativeRecentGroup { SINGLE, FIRST, MIDDLE, LAST }
internal enum class NativeHomeFormat(val glyph: String, val spoken: String, val lightTint: Int, val darkTint: Int) {
    PDF("PDF", "PDF document", 0xff9d514d.toInt(), 0xffe3a09a.toInt()),
    WORD("DOC", "Word processing document", 0xff376d99.toInt(), 0xff91b8da.toInt()),
    SHEET("XLS", "Spreadsheet", 0xff34765b.toInt(), 0xff94c9a9.toInt()),
    SLIDE("PPT", "Presentation", 0xff99663d.toInt(), 0xffdfb489.toInt()),
    TEXT("TXT", "Plain text document", 0xff625f91.toInt(), 0xffb8b0dc.toInt()),
    MARKDOWN("MD", "Markdown document", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    TEX("TEX", "TeX source", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    GRAPHVIZ("DOT", "Graphviz diagram", 0xff356a70.toInt(), 0xff9acbd0.toInt()),
    MERMAID("MMD", "Mermaid diagram", 0xff75517c.toInt(), 0xffd3afd9.toInt()),
    BOOK("BOOK", "Ebook", 0xff8d6845.toInt(), 0xffd4b48c.toInt()),
    DRAWING("ODG", "OpenDocument drawing", 0xff5b7488.toInt(), 0xffa8c1d2.toInt()),
    OTHER("FILE", "Document", 0xff626e76.toInt(), 0xffaeb9bd.toInt());

    fun tint(surface: Int): Int = if (Color.luminance(surface) < .45f) darkTint else lightTint
}

/** Cheap metadata-only fallback; a verified explicit raw view is a text document. */
internal fun nativeHomeFormat(title: String, mimeType: String?, sourceHash: String?): NativeHomeFormat {
    if (DocumentFormats.excludedName(title) || DocumentFormats.excludedMime(mimeType)) return NativeHomeFormat.OTHER
    if (sourceHash != null && mimeType?.substringBefore(';')?.trim()?.equals("text/plain", ignoreCase = true) == true)
        return NativeHomeFormat.TEXT
    val routed = DocumentFormats.routingName(title, mimeType)
    return when (DocumentFormats.find(routed)?.id) {
        "pdf" -> NativeHomeFormat.PDF
        "word", "rtf" -> NativeHomeFormat.WORD
        "spreadsheet" -> NativeHomeFormat.SHEET
        "presentation" -> NativeHomeFormat.SLIDE
        "plain_text" -> NativeHomeFormat.TEXT
        "markdown" -> NativeHomeFormat.MARKDOWN
        "tex" -> NativeHomeFormat.TEX
        "graphviz" -> NativeHomeFormat.GRAPHVIZ
        "mermaid" -> NativeHomeFormat.MERMAID
        "epub", "fictionbook" -> NativeHomeFormat.BOOK
        "opendocument" -> when (DocumentFormats.extension(routed)) {
            "ods", "ots", "fods" -> NativeHomeFormat.SHEET
            "odp", "otp", "fodp" -> NativeHomeFormat.SLIDE
            "odt", "ott", "odm", "oth", "fodt" -> NativeHomeFormat.WORD
            "odg", "otg", "fodg" -> NativeHomeFormat.DRAWING
            else -> NativeHomeFormat.OTHER
        }
        "iwork" -> when (DocumentFormats.extension(routed)) {
            "numbers" -> NativeHomeFormat.SHEET
            "key" -> NativeHomeFormat.SLIDE
            else -> NativeHomeFormat.WORD
        }
        else -> NativeHomeFormat.OTHER
    }
}

internal data class NativeHomeItem(
    val key: String, val title: String, val kind: NativeHomeKind, val revision: Long = 0,
    val subtitle: String = "", val bitmap: Bitmap? = null, val aspect: Float = .75f,
    val featured: Boolean = false, val progress: Float? = null, val progressLabel: String? = null, val enabled: Boolean = true,
    val removable: Boolean = false, val actionLabel: String? = null, val secondActionLabel: String? = null,
    val secondaryEnabled: Boolean = true, val actionDescription: String? = null,
    val pagingIndex: Int = -1,
    val mimeType: String? = null, val sourceHash: String? = null,
    val recentGroup: NativeRecentGroup = NativeRecentGroup.SINGLE,
    val folder: Boolean = false,
    val folderPath: LibraryFolderPath? = null,
    val folderChildIndex: Int = -1,
)

/** Group position belongs to each row so surviving neighbors rebind after membership changes. */
internal fun nativeHomeItemsWithRecentGroups(items: List<NativeHomeItem>): List<NativeHomeItem> {
    var changed: MutableList<NativeHomeItem>? = null
    items.forEachIndexed { index, item ->
        if (item.kind == NativeHomeKind.RECENT) {
            val previous = items.getOrNull(index - 1)?.kind == NativeHomeKind.RECENT
            val next = items.getOrNull(index + 1)?.kind == NativeHomeKind.RECENT
            val group = when {
                previous && next -> NativeRecentGroup.MIDDLE
                previous -> NativeRecentGroup.LAST
                next -> NativeRecentGroup.FIRST
                else -> NativeRecentGroup.SINGLE
            }
            if (item.recentGroup != group) {
                val result = changed ?: items.toMutableList().also { changed = it }
                result[index] = item.copy(recentGroup = group)
            }
        }
    }
    return changed ?: items
}

/** Preserve unchanged item and list identities; geometry and semantics never come from a bitmap. */
internal fun nativeHomeItemsWithPreviews(items: List<NativeHomeItem>, preview: (NativeHomeItem) -> Bitmap?): List<NativeHomeItem> {
    var changed: MutableList<NativeHomeItem>? = null
    items.forEachIndexed { index, item ->
        if (!item.folder && (item.kind == NativeHomeKind.RECENT || item.kind == NativeHomeKind.COVER)) {
            val bitmap = preview(item)
            if (item.bitmap !== bitmap) {
                val result = changed ?: items.toMutableList().also { changed = it }
                result[index] = item.copy(bitmap = bitmap)
            }
        }
    }
    return changed ?: items
}

internal data class NativeHomeColors(val text: Int, val secondary: Int, val accent: Int,
    val surface: Int, val placeholder: Int, val outline: Int, val paper: Int,
    val field: Int = placeholder, val onAccent: Int? = null, val paperTexture: Boolean = false,
    val basePalette: ControlPalette? = null, val colorScheme: smallthingz.ui.components.NativeColorScheme? = null)
internal data class NativeHomeMetrics(val body: Float, val title: Float, val small: Float, val badge: Float,
    val bodyLine: Int, val titleLine: Int)

internal fun nativeHomeMetrics(context: Context): NativeHomeMetrics = with(Density(context)) {
    val body = 14.sp.toPx()
    val title = 16.sp.toPx()
    // Match shared NativeText's proportional leading, retaining this pixel contract's rounding.
    fun lineHeight(heightSp: Float, textSp: Float, textPx: Float): Int =
        (if (fontScale > 1.05f) heightSp / textSp * textPx else heightSp.sp.toPx()).roundToInt()
    NativeHomeMetrics(body, title, 12.sp.toPx(), 11.sp.toPx(),
        lineHeight(20f, 14f, body), lineHeight(24f, 16f, title))
}

/** One native recycler owns measurement, focus, kinetic scroll and reusable card Views. */
internal class NativeHomeCollectionView(context: Context, private val grid: Boolean, private val pagedList: Boolean = false) : RecyclerView(context) {
    internal val isLibraryCollection: Boolean get() = grid
    // Every collection uses the shared rim; only Library owns compact-grid DPAD navigation.
    private val collectionFocus = AllDocHomeGridFocus(this, nativeSystemControlPalette(context))
    private val libraryDpad = if (grid) collectionFocus.compactDpadNavigation(
        canNavigate = { compactLibraryRows && !pointerActive && canInput() },
        documentKeyAt = { position ->
            rows.currentList.getOrNull(position)
                ?.takeIf { it.kind == NativeHomeKind.COVER && it.enabled && !it.folder }?.key
        },
        boundDocumentKey = { row -> (row as? NativeHomeRow)?.tag as? String },
        ownerRevision = { focusOwnerRevision },
        nativeFocusSearch = ::nativeFocusSearch,
        parkedDocumentKey = ::parkedLibraryDocumentKey,
    ) else null
    private val pagedPreviews = grid || pagedList
    /** The adapter's immutable committed list, which may lag the owner's requested state. */
    internal val committedItems: List<NativeHomeItem> get() = rows.currentList
    private var recentState: NativeRecentScrollState? = null
    private var libraryState: NativeLibraryScrollState? = null
    private var ownerActive = false
    private var allowed: () -> Boolean = { false }
    private var action: (NativeHomeItem, Int) -> Boolean = { _, _ -> false }
    private var access: (NativeHomeItem) -> Unit = {}
    private var resize: (Int) -> Boolean = { false }
    private var densityStep = 0
    private var compactRecentRows = false
    private var inlineRecentHeading = false
    private var compactLibraryRows = false
    private var requestedLibraryColumns = 1
    internal var gridPreview: (NativeHomeItem) -> Bitmap? = { it.bitmap }
    internal var compactLibraryLayoutAllowed: () -> Boolean = { true }
    internal val hasPendingCompactLibraryColumns: Boolean
        get() = grid && compactLibraryRows && requestedLibraryColumns !=
            (layoutManager as? StaggeredGridLayoutManager)?.spanCount
    private val recentColumns: Int get() = (layoutManager as? GridLayoutManager)?.spanCount ?: 1
    private var retired = false
    private var pointerActive = false
    internal val isPointerSequenceActive: Boolean get() = pointerActive
    internal val isPointerInputAdmitted: Boolean get() = canInput()
    internal var pointerSequenceEndAction: Int? = null
        private set
    private var focusDiagnosticCount = 0
    private data class OwnedFocus(val key: String, val position: Int, val control: String?, val owner: Long)
    private var focusOwnerRevision = 0L
    private var focusTransactionDepth = 0
    private var restoringOwnedFocusRow: View? = null
    private data class OwnedPageKey(val code: Int, val device: Int, val downTime: Long) {
        fun matches(event: KeyEvent) = code == event.keyCode && device == event.deviceId && downTime == event.downTime
    }
    private var ownedPageKey: OwnedPageKey? = null
    private var pendingOwnedFocus: OwnedFocus? = null
    private val rows = Rows()
    private val progressScope by lazy { readerProgressScope(this) }
    private var bindingRevision = 0L
    // AsyncListDiffer's committed list may still belong to an older structural submission.
    private var submittedItems: List<NativeHomeItem> = emptyList()
    private val joinedGroups by lazy {
        NativeHomeGroupDecoration(context, { rows.currentList }, { recentColumns > 1 }, { recentColumns }, addOuterInset = true)
    }
    private var scale = 1f
    private var ownsPinch = false
    private var resizedPinch = false
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = grid && !compactLibraryRows && canInput()
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (!canInput() || compactLibraryRows) return false
            scale *= detector.scaleFactor
            if (!resizedPinch) {
                val step = when { scale >= 1.25f -> 1; scale <= .8f -> -1; else -> 0 }
                if (step != 0) resizedPinch = resize(step)
            }
            return true
        }
    }).apply {
        // A tap to stop a fling followed by a one-finger drag should keep scrolling the list.
        isQuickScaleEnabled = false
    }
    private val swipe = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.START) {
        override fun onMove(recycler: RecyclerView, from: ViewHolder, to: ViewHolder) = false
        override fun getSwipeDirs(recycler: RecyclerView, holder: ViewHolder): Int {
            val item = rows.currentList.getOrNull(holder.bindingAdapterPosition)
            return if (canInput() && item?.removable == true && item.enabled) super.getSwipeDirs(recycler, holder) else 0
        }
        override fun onSwiped(holder: ViewHolder, direction: Int) {
            val position = holder.bindingAdapterPosition
            val item = rows.currentList.getOrNull(position)
            if (item != null && canInput() && item.enabled && item.removable) (holder as? RowHolder)?.row?.performRemoval()
            if (position in rows.currentList.indices) rows.notifyItemChanged(position)
        }
    })

    init {
        layoutManager = if (grid) object : StaggeredGridLayoutManager(1, VERTICAL) {
            override fun onRequestChildFocus(parent: RecyclerView, state: State, child: View, focused: View?): Boolean {
                if (restoringOwnedFocusRow === child || super.onRequestChildFocus(parent, state, child, focused)) return true
                if (focused !== child) return false
                // Resolve a whole-row keyboard landing before RecyclerView's stock
                // focus-reveal request. Explicit descendant
                // rectangle requests still keep their own reveal target below.
                val whole = android.graphics.Rect(0, 0, child.width, child.height)
                val caption = compactCaptionFocusRectangle(child, whole)
                return caption !== whole && requestChildRectangleOnScreen(parent, child, caption,
                    !parent.isLaidOut, false)
            }

            override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View,
                rect: android.graphics.Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean =
                super.requestChildRectangleOnScreen(parent, child, compactCaptionFocusRectangle(child, rect),
                    immediate, focusedChildVisible)

        } else object : GridLayoutManager(context, 1) {
            override fun onRequestChildFocus(parent: RecyclerView, state: State, child: View, focused: View?): Boolean =
                restoringOwnedFocusRow === child || super.onRequestChildFocus(parent, state, child, focused)

        }
        if (!grid) (layoutManager as GridLayoutManager).spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val item = rows.currentList.getOrNull(position)
                return if (item?.kind == NativeHomeKind.RECENT && !item.featured) 1 else recentColumns
            }
        }
        adapter = rows
        itemAnimator = null // Pending/durable membership belongs to the model, never an animation timer.
        clipToPadding = false
        isNestedScrollingEnabled = true
        setPadding(dp(if (grid) 10 else 16), dp(12), dp(if (grid) 10 else 16), dp(12))
        if (grid) addItemDecoration(object : ItemDecoration() {
            override fun getItemOffsets(out: android.graphics.Rect, view: View, parent: RecyclerView, state: State) {
                val header = parent.getChildViewHolder(view).itemViewType == NativeHomeKind.HEADER.ordinal
                out.set(dp(6), 0, dp(6), dp(if (header && compactLibraryRows) 0 else if (header) 8 else 16))
            }
        }) else {
            addItemDecoration(object : ItemDecoration() {
                override fun getItemOffsets(out: android.graphics.Rect, view: View, parent: RecyclerView, state: State) {
                    if (view is NativeHomeRow && view.isInlineHeadingHidden) {
                        out.setEmpty()
                        return
                    }
                    val position = parent.getChildAdapterPosition(view)
                    val joined = view is NativeHomeRow && view.joinsNextRecent
                    val spans = view.layoutParams as? GridLayoutManager.LayoutParams
                    val paired = recentColumns > 1 && spans?.spanSize == 1
                    val halfGap = if (paired) dp(6) else 0
                    val start = if (paired && spans?.spanIndex == 1) halfGap else 0
                    val end = if (paired && spans?.spanIndex == 0) halfGap else 0
                    val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    out.set(if (rtl) end else start, 0, if (rtl) start else end,
                        if (paired) dp(8) else if (!joined && position != NO_POSITION && position < state.itemCount - 1) dp(4) else 0)
                }
            })
            swipe.attachToRecyclerView(this)
        }
        if (!grid) addItemDecoration(joinedGroups)
        ViewCompat.setAccessibilityDelegate(this, object : androidx.recyclerview.widget.RecyclerViewAccessibilityDelegate(this) {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (grid && compactLibraryRows) info.stateDescription = "Document list"
                else if (grid) {
                    info.stateDescription = when (densityStep) { 0 -> "Small document covers"; 1 -> "Medium document covers"; else -> "Large document covers" }
                    if (canInput()) {
                        if (densityStep < 2) info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(LARGER, "Larger covers"))
                        if (densityStep > 0) info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(SMALLER, "Smaller covers"))
                    }
                }
            }
            override fun performAccessibilityAction(host: View, actionId: Int, args: Bundle?): Boolean =
                if (!canInput()) false else when (actionId) {
                    LARGER -> grid && !compactLibraryRows && resize(1)
                    SMALLER -> grid && !compactLibraryRows && resize(-1)
                    else -> super.performAccessibilityAction(host, actionId, args)
                }
        })
    }

    fun setCompactLibraryRows(compact: Boolean) {
        if (!grid || compactLibraryRows == compact) return
        withCollectionFocus {
            clearLibraryDpad()
            compactLibraryRows = compact
            updateSpans()
            setPadding(paddingLeft, dp(if (compact) 0 else 12), paddingRight, paddingBottom)
            // Reuse the horizontal document row without changing Library items, paging
            // indices, sort groups, activation ownership or the saved cover density.
            if (rows.itemCount > 0) rows.notifyItemRangeChanged(0, rows.itemCount, ACTIVE)
            invalidateItemDecorations()
            requestLayout()
        }
    }

    fun setCompactRecentRows(compact: Boolean) {
        if (grid || compactRecentRows == compact) return
        compactRecentRows = compact
        setPadding(paddingLeft, dp(if (compact) 4 else 12), paddingRight, paddingBottom)
        // Retain the visible rows and their focus/viewport ownership. Cached rows
        // receive the same geometry on attach, even when Recycler skips a bind.
        for (index in 0 until childCount) (getChildAt(index) as? NativeHomeRow)?.setCompactRecent(compact)
    }

    fun setInlineRecentHeading(inline: Boolean, preserveAnchor: Boolean = true) {
        if (grid || inlineRecentHeading == inline) return
        check(!isComputingLayout) { "Inline heading geometry must change outside collection layout" }
        // Home admits this geometry change at its idle layout/input boundary.
        // Keep the adapter member and keyed focus owner; only its presentation changes.
        withCollectionFocus {
            val manager = layoutManager as LinearLayoutManager
            val owner = focusOwnerRevision
            val anchor = if (preserveAnchor && scrollState == SCROLL_STATE_IDLE && !isComputingLayout &&
                !isLayoutRequested && !hasPendingAdapterUpdates()) {
                val visible = (0 until childCount).mapNotNull { childIndex ->
                    val child = getChildAt(childIndex)
                    val index = getChildAdapterPosition(child)
                    val item = rows.currentList.getOrNull(index) ?: return@mapNotNull null
                    if (child.height <= 0 || !child.isShown) return@mapNotNull null
                    val bounds = android.graphics.Rect()
                    manager.getDecoratedBoundsWithMargins(child, bounds)
                    if (bounds.bottom <= paddingTop || bounds.top >= height - paddingBottom) return@mapNotNull null
                    Triple(index, item.key, bounds.top - paddingTop)
                }
                val first = visible.minByOrNull { it.first }
                val start = if (inlineRecentHeading && rows.currentList.firstOrNull()?.kind == NativeHomeKind.HEADER) 1 else 0
                val scrolled = first != null && (first.first > start || first.third < 0)
                if (scrolled) visible.filter { it.first > 0 }.minByOrNull { it.first } else null
            } else null
            inlineRecentHeading = inline
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val position = getChildAdapterPosition(child).takeIf { it != NO_POSITION } ?: getChildLayoutPosition(child)
                val item = rows.currentList.getOrNull(position)
                (child as? NativeHomeRow)?.setInlineHeading(inline && position == 0 && item?.kind == NativeHomeKind.HEADER,
                    ownerActive && item?.enabled == true)
            }
            invalidateItemDecorations()
            if (anchor != null && owner == focusOwnerRevision && rows.currentList.getOrNull(anchor.first)?.key == anchor.second) {
                manager.scrollToPositionWithOffset(anchor.first, anchor.third)
            }
            requestLayout()
        }
    }

    fun bindRecent(state: NativeRecentScrollState) = withCollectionFocus {
        if (recentState !== state) { focusOwnerRevision++; pendingOwnedFocus = null; recentState?.detach(this); recentState = state }
        state.attach(this) { rows.currentList.getOrNull(it)?.key }
    }
    fun bindLibrary(state: NativeLibraryScrollState) = withCollectionFocus {
        if (libraryState !== state) {
            clearLibraryDpad()
            focusOwnerRevision++
            pendingOwnedFocus = null
            libraryState?.detach(this)
            libraryState = state
        }
        state.attach(this) { rows.currentList.getOrNull(it)?.key }
    }
    fun bind(items: List<NativeHomeItem>, active: Boolean, allowed: () -> Boolean, colors: NativeHomeColors,
        densityStep: Int, action: (NativeHomeItem, Int) -> Boolean, access: (NativeHomeItem) -> Unit, resize: (Int) -> Boolean,
        metrics: NativeHomeMetrics = nativeHomeMetrics(context),
    ) {
        withCollectionFocus {
            val stateChanged = ownerActive != active || rows.colors != colors || rows.metrics != metrics
            if (stateChanged) bindingRevision++
            if (ownerActive != active) { focusOwnerRevision++; pendingOwnedFocus = null }
            if (ownerActive && !active) cancelOwnedInput()
            ownerActive = active
            this.allowed = allowed
            this.action = action
            this.access = access
            this.resize = resize
            this.densityStep = densityStep
            rows.colors = colors
            if (stateChanged) collectionFocus.bind(NativeControlStyle(colors).palette)
            if (!grid) {
                val controls = NativeControlStyle(colors, colors.basePalette).palette
                joinedGroups.setColors(colors.field, controls.outline, controls)
                if (stateChanged) invalidate()
            }
            rows.metrics = metrics
            if (!active) stopScroll()
            updateSpans()
            // An unchanged projection needs no submission or commit callback, even while its diff is running.
            if (submittedItems !== items) submitItems(if (grid) items else nativeHomeItemsWithRecentGroups(items))
            if (stateChanged && rows.itemCount > 0) rows.notifyItemRangeChanged(0, rows.itemCount, ACTIVE)
        }
    }
    private fun submitItems(items: List<NativeHomeItem>) {
        submittedItems = items
        rows.submitList(items) {
            recentState?.refresh(); libraryState?.refresh()
            if (!grid && joinedGroups.itemsCommitted()) invalidateItemDecorations() else invalidate()
        }
    }
    /** Update the latest submission, which can be ahead of the adapter's committed rows. */
    fun updatePreviews(preview: (NativeHomeItem) -> Bitmap?): List<NativeHomeItem> {
        if (!retired) {
            val next = nativeHomeItemsWithPreviews(submittedItems, preview)
            if (next !== submittedItems) submitItems(next)
        }
        return submittedItems
    }
    // Bitmap delivery cannot change adapter membership, focus, or row geometry.
    fun refreshGridPreviews() {
        if (!pagedPreviews || retired) return
        for (index in 0 until childCount) (getChildAt(index) as? NativeHomeRow)?.refreshGridPreview(gridPreview)
    }
    fun release() = withCollectionFocus {
        focusOwnerRevision++; pendingOwnedFocus = null
        cancelOwnedInput()
        retired = true
        stopScroll()
        recentState?.detach(this); libraryState?.detach(this)
        recentState = null; libraryState = null
        action = { _, _ -> false }; access = {}; resize = { false }; allowed = { false }
        compactLibraryLayoutAllowed = { false }
        gridPreview = { null }
        swipe.attachToRecyclerView(null)
        adapter = null
        submittedItems = emptyList()
    }
    private fun canInput() = !retired && ownerActive && isAttachedToWindow && isShown && allowed() &&
        findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
    // Retained collections must not advertise default-focus candidates while
    // their owner cannot accept input. Queries do not mutate focus during layout.
    override fun hasFocusable(): Boolean = canInput() && super.hasFocusable()
    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (canInput()) super.addFocusables(views, direction, focusableMode)
    }
    private fun updateSpans(width: Int = this.width, bounded: Boolean = true) {
        if (!grid || width == 0) return
        val manager = layoutManager as StaggeredGridLayoutManager
        val columns = if (compactLibraryRows) compactRowColumns(
            (width - paddingLeft - paddingRight - 4 * dp(6)).coerceAtLeast(0), bounded)
        else nativeLibraryColumns(width, resources.displayMetrics.density, densityStep, rows.metrics.body)
        requestedLibraryColumns = columns
        if (manager.spanCount != columns && (!compactLibraryRows || compactLibraryLayoutAllowed()))
            manager.spanCount = columns
    }
    private fun compactRowColumns(available: Int, bounded: Boolean): Int {
        // Same horizontal cover, padding and actual nonlinear title metrics in both lists.
        val minimumCell = max(dp(320), dp(60 + 12 + 24) + (rows.metrics.title * 14f).roundToInt())
        return if (bounded && available / 2 >= minimumCell) 2 else 1
    }
    private fun updateRecentSpans(widthSpec: Int) {
        if (grid) return
        val bounded = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
        val available = (MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight - dp(12)).coerceAtLeast(0)
        val columns = if (compactRecentRows && !pagedList) compactRowColumns(available, bounded) else 1
        val manager = layoutManager as GridLayoutManager
        if (manager.spanCount == columns) return
        // Retain the native layout manager and its viewport anchor. The surrounding
        // collection-focus transaction restores only the existing keyed focus owner;
        // no competing scroll request replaces pending model/user navigation.
        manager.spanCount = columns
        for (index in 0 until childCount) (getChildAt(index) as? NativeHomeRow)?.apply {
            setStandaloneRecent(columns > 1)
            setGroupEnclosure(columns > 1)
        }
        invalidateItemDecorations()
    }

    /** Park only existing collection-owned focus while native rows can change.
     * The outer transaction also prevents a newly bound child taking focus halfway
     * through measurement. Restoration never crosses an owner or external focus change.
     */
    private fun <T> withCollectionFocus(operation: () -> T): T {
        if (focusTransactionDepth > 0) {
            focusTransactionDepth++
            try { return operation() } finally { focusTransactionDepth-- }
        }
        val row = focusedChild
        val focused = findFocus()
        val owned = if (row != null && focused != null && focused !== this) {
            (row.tag as? String)?.let { key ->
                OwnedFocus(key, getChildLayoutPosition(row),
                    (focused.tag as? String)?.takeIf { focused !== row }, focusOwnerRevision)
            }
        } else if (isFocused) pendingOwnedFocus else null
        if (!hasFocus()) pendingOwnedFocus = null
        val previousPolicy = descendantFocusability
        var parked = isFocused && owned != null
        var completed = false
        focusTransactionDepth = 1
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        try {
            if (owned != null && focused !== this) parked = requestFocus()
            if (parked) pendingOwnedFocus = owned
            if (owned != null && app.smallthingz.alldoc.BuildConfig.DEBUG && focusDiagnosticCount < 8) {
                focusDiagnosticCount++
                android.util.Log.w("AllDocHomeFocus", "parkOwnedFocus transfer=$parked " +
                    "rowFocusAfter=${row?.hasFocus()} selfFocused=$isFocused computing=$isComputingLayout " +
                    "attachedRow=${row?.parent === this} previousPolicy=$previousPolicy depth=$focusTransactionDepth")
            }
            val result = operation()
            completed = true
            return result
        } finally {
            descendantFocusability = previousPolicy
            focusTransactionDepth = 0
            if (completed && parked) restoreOwnedFocus()
        }
    }
    private fun restoreOwnedFocus() {
        val owned = pendingOwnedFocus ?: return
        // A bind during scrolling can end before RecyclerView's enclosing update.
        // Keep the token until its normal synchronous layout/scroll completion.
        if (focusTransactionDepth > 0 || isComputingLayout) return
        if (owned.owner != focusOwnerRevision || !ownerActive || retired || !isAttachedToWindow ||
            !isShown || !isFocused) {
            pendingOwnedFocus = null
            return
        }
        // Pager motion and modal admission can temporarily suspend input without
        // changing this collection's focus owner. Resume through its normal bind.
        if (!allowed()) {
            if (app.smallthingz.alldoc.BuildConfig.DEBUG && focusDiagnosticCount < 8) {
                focusDiagnosticCount++
                android.util.Log.w("AllDocHomeFocus", "deferOwnedFocus reason=inputGate selfFocused=$isFocused " +
                    "active=$ownerActive attached=$isAttachedToWindow computing=$isComputingLayout")
            }
            return
        }
        val keyed = rows.currentList.indexOfFirst { it.key == owned.key }
        val position = if (keyed >= 0) keyed else owned.position
        val target = (0 until childCount).map(::getChildAt).filter { child ->
            val holder = getChildViewHolder(child)
            val index = holder.bindingAdapterPosition
            index in rows.currentList.indices && child.tag == rows.currentList[index].key &&
                child.isShown && child.isEnabled && child.hasFocusable()
        }.minByOrNull { child ->
            val index = getChildAdapterPosition(child)
            if (index == position) 0L else kotlin.math.abs(index.toLong() - position.toLong()) + 1L
        } ?: return // A later native measure/layout may attach the still-owned target.
        if (keyed >= 0 && target.tag != owned.key) return
        val control = owned.control?.let { target.findViewWithTag<View>(it) }
            ?.takeIf { it.isShown && it.isEnabled && it.isFocusable }
        pendingOwnedFocus = null
        // Restoring the same owner must not start a competing scroll-to-focus animation.
        requestRestoredFocus(target, control ?: target, keepViewport = keyed >= 0)
    }

    internal fun restoreVisibleRowFocus(key: String, position: Int) {
        if (!canInput() || !hasFocus() || isComputingLayout || rows.currentList.getOrNull(position)?.key != key) return
        val target = layoutManager?.findViewByPosition(position)?.takeIf {
            getChildAdapterPosition(it) == position && it.tag == key && it.isShown && it.isEnabled && it.isFocusable
        } ?: return
        requestRestoredFocus(target, target, keepViewport = true)
    }

    private fun requestRestoredFocus(row: View, target: View, keepViewport: Boolean) {
        val previousRestoringRow = restoringOwnedFocusRow
        restoringOwnedFocusRow = row.takeIf { keepViewport }
        try { target.requestFocus() }
        finally { restoringOwnedFocusRow = previousRestoringRow }
    }
    private fun compactCaptionFocusRectangle(child: View, requested: android.graphics.Rect): android.graphics.Rect {
        val availableHeight = height - paddingTop - paddingBottom
        if (!compactLibraryRows || !canInput() || pointerActive || isInTouchMode || !child.isFocused ||
            child.parent !== this || restoringOwnedFocusRow === child || availableHeight <= 0 ||
            requested.left > 0 || requested.top > 0 ||
            requested.right < child.width || requested.bottom < child.height) return requested
        val row = child as? NativeHomeRow ?: return requested
        val caption = row.keyboardCaptionRectangle() ?: return requested
        if (caption.height() > availableHeight || caption.width() > width - paddingLeft - paddingRight) return requested
        val captionTop = child.top - child.scrollY + caption.top
        val captionBottom = child.top - child.scrollY + caption.bottom
        if (child.height <= availableHeight && captionTop >= paddingTop &&
            captionBottom <= height - paddingBottom) return requested
        // A normal-height row can still have a clipped title at the viewport edge.
        // Keep ordinary full-row reveal when that title is already wholly exposed.
        return caption
    }

    override fun requestChildRectangleOnScreen(child: View, rectangle: android.graphics.Rect, immediate: Boolean): Boolean {
        // View focus gain independently asks ancestors to reveal its rectangle.
        // Suppress only the synchronous restoration of an already-owned row.
        if (restoringOwnedFocusRow === child) return false
        return super.requestChildRectangleOnScreen(child, rectangle, immediate)
    }
    override fun requestChildRectangleOnScreen(child: View, rectangle: android.graphics.Rect,
        immediate: Boolean, source: Int): Boolean {
        if (source == View.RECTANGLE_ON_SCREEN_REQUEST_SOURCE_INPUT_FOCUS && nativeIsAutomaticFocusRectangle(this)) {
            // The direct framework focus callback can follow onRequestChildFocus with
            // only the row's visible rectangle. Keep the same fitted caption target
            // rather than replacing its pending reveal with a shorter viewport delta.
            // The existing eligibility check also preserves touch/input/restoration guards.
            val whole = android.graphics.Rect(0, 0, child.width, child.height)
            val caption = compactCaptionFocusRectangle(child, whole)
            if (caption !== whole) return super.requestChildRectangleOnScreen(child, caption, immediate)
        }
        // Explicit partial rectangles (including typed/nested focus requests) retain
        // their supplied target; synchronous owned restoration remains suppressed.
        return requestChildRectangleOnScreen(child, rectangle, immediate)
    }

    override fun onScrolled(dx: Int, dy: Int) {
        super.onScrolled(dx, dy)
        restoreOwnedFocus()
    }
    override fun onScrollStateChanged(state: Int) {
        super.onScrollStateChanged(state)
        // RecyclerView's normal fling completion stops this parent, but stopScroll()
        // can abort its runnable first when our collection is covered or retired.
        if (state == SCROLL_STATE_IDLE) stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
        if (state == SCROLL_STATE_DRAGGING) clearLibraryDpad()
        restoreOwnedFocus()
        libraryDpad?.onLayoutOrScrollChanged()
    }
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        if (!gainFocus && focusTransactionDepth == 0) pendingOwnedFocus = null
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) = withCollectionFocus {
        if (grid) updateSpans(MeasureSpec.getSize(widthSpec), MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED)
        else updateRecentSpans(widthSpec)
        super.onMeasure(widthSpec, heightSpec)
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        withCollectionFocus { super.onLayout(changed, left, top, right, bottom) }
        libraryDpad?.onLayoutOrScrollChanged()
    }
    override fun removeDetachedView(child: View, animate: Boolean) = withCollectionFocus {
        super.removeDetachedView(child, animate)
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (compactLibraryRows) withCollectionFocus { updateSpans() } else updateSpans()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!canInput()) { cancelOwnedInput(); stopScroll(); return false }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            clearLibraryDpad()
            pointerActive = true; pointerSequenceEndAction = null
            scale = 1f; ownsPinch = false; resizedPinch = false
        }
        if (grid && !compactLibraryRows) scaleDetector.onTouchEvent(event)
        if (grid && !compactLibraryRows && scaleDetector.isInProgress && !ownsPinch) {
            ownsPinch = true
            stopScroll()
            MotionEvent.obtain(event).also { cancel -> cancel.action = MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel); cancel.recycle() }
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        val consume = ownsPinch
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pointerActive = false
            pointerSequenceEndAction = event.actionMasked
            ownsPinch = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return consume || super.dispatchTouchEvent(event)
    }
    private fun cancelOwnedInput() {
        ownedPageKey = null
        clearLibraryDpad()
        if (!pointerActive) return
        pointerActive = false
        pointerSequenceEndAction = MotionEvent.ACTION_CANCEL
        ownsPinch = false
        val now = SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0).also { cancel ->
            scaleDetector.onTouchEvent(cancel)
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        parent?.requestDisallowInterceptTouchEvent(false)
    }
    override fun onDetachedFromWindow() {
        cancelOwnedInput()
        stopScroll()
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (!hasWindowFocus) {
            ownedPageKey = null
            clearLibraryDpad()
        }
        super.onWindowFocusChanged(hasWindowFocus)
    }

    private fun parkedLibraryDocumentKey(): String? = pendingOwnedFocus?.takeIf {
        isFocused && it.owner == focusOwnerRevision && it.control == null
    }?.key

    internal fun onLibraryInputFocusChanged(focused: View?) {
        libraryDpad?.onInputFocusChanged(focused, parking = focusTransactionDepth > 0)
    }

    internal fun clearLibraryDpad() {
        libraryDpad?.clear()
    }

    private fun nativeFocusSearch(focused: View?, direction: Int): View? = super.focusSearch(focused, direction)

    override fun focusSearch(focused: View?, direction: Int): View? {
        val navigation = libraryDpad ?: return nativeFocusSearch(focused, direction)
        return navigation.focusSearch(focused, direction)
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (libraryDpad?.beforeKeyDispatch(event) == true) return true
        if (event.action == KeyEvent.ACTION_UP && ownedPageKey?.matches(event) == true) {
            ownedPageKey = null
            return true // RecyclerView otherwise starts another page animation on UP.
        }
        if (!canInput()) { ownedPageKey = null; return false }
        if (grid && event.action == KeyEvent.ACTION_UP && event.hasNoModifiers() &&
            (event.keyCode == KeyEvent.KEYCODE_PAGE_UP || event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN)) {
            // Preserve a child's release handling, but an unmatched/cancelled page
            // release must not create a new RecyclerView viewport command.
            return focusedChild?.dispatchKeyEvent(event) == true
        }
        if (grid && hasFocus() && event.action == KeyEvent.ACTION_DOWN && event.hasNoModifiers() &&
            (event.keyCode == KeyEvent.KEYCODE_PAGE_UP || event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN) &&
            layoutManager?.canScrollVertically() == true && !isLayoutSuppressed && measuredHeight > 0) {
            // Match RecyclerView's child-first keyboard dispatch and page animation. Its
            // public smoothScrollBy overload does not start non-touch nested scrolling,
            // so explicitly register the parent before the existing ViewFlinger runs.
            if (focusedChild?.dispatchKeyEvent(event) == true) return true
            recentState?.claimKeyboardViewport(this)
            libraryState?.claimKeyboardViewport(this)
            stopScroll()
            // Child/scroll callbacks may have retired this owner or changed its layout.
            if (!canInput() || !hasFocus() || layoutManager?.canScrollVertically() != true ||
                isLayoutSuppressed || measuredHeight <= 0) return false
            ownedPageKey = OwnedPageKey(event.keyCode, event.deviceId, event.downTime)
            startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_NON_TOUCH)
            val distance = if (event.keyCode == KeyEvent.KEYCODE_PAGE_UP) -measuredHeight else measuredHeight
            smoothScrollBy(0, distance, null, UNDEFINED_DURATION)
            // A parent/child callback may have suppressed layout before animation starts.
            if (scrollState == SCROLL_STATE_IDLE) stopNestedScroll(ViewCompat.TYPE_NON_TOUCH)
            return true
        }
        if (grid && !compactLibraryRows && event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
            val step = when (event.keyCode) { KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS -> 1; KeyEvent.KEYCODE_MINUS -> -1; KeyEvent.KEYCODE_0 -> -densityStep; else -> 0 }
            if (step != 0 && resize(step)) return true
        }
        return super.dispatchKeyEvent(event) || libraryDpad?.offerUnhandledKey(event) == true
    }
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) clearLibraryDpad()
        return canInput() && super.onGenericMotionEvent(event)
    }

    private inner class Rows : ListAdapter<NativeHomeItem, RowHolder>(object : DiffUtil.ItemCallback<NativeHomeItem>() {
        override fun areItemsTheSame(old: NativeHomeItem, new: NativeHomeItem) = old.key == new.key
        override fun areContentsTheSame(old: NativeHomeItem, new: NativeHomeItem) = old == new
        override fun getChangePayload(old: NativeHomeItem, new: NativeHomeItem): Any? = when {
            old.pagingIndex != new.pagingIndex -> if (!old.folder &&
                old.pagingIndex >= 0 && new.pagingIndex >= 0 && old.copy(pagingIndex = new.pagingIndex) == new) PAGING_INDEX else null
            old.bitmap !== new.bitmap && old.copy(bitmap = new.bitmap) == new -> PREVIEW
            else -> null
        }
    }) {
        var colors = NativeHomeColors(0, 0, 0, 0, 0, 0, 0)
        var metrics = NativeHomeMetrics(14f, 16f, 12f, 11f, 20, 24)
        override fun getItemViewType(position: Int): Int {
            val kind = getItem(position).kind
            return if (compactLibraryRows && kind == NativeHomeKind.COVER) NativeHomeKind.RECENT.ordinal else kind.ordinal
        }
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): RowHolder {
            val kind = NativeHomeKind.entries[type]
            return RowHolder(NativeHomeRow(parent.context, kind, progressScope, compactHeaderMinimumDp = if (grid) 24 else 28).apply {
                setCompactRecent(compactRecentRows || compactLibraryRows)
                setLibraryRowWrapping(pagedList || grid && compactLibraryRows)
                setStandaloneRecent(recentColumns > 1)
                setGroupEnclosure(!grid && recentColumns > 1)
                // Library headings use the collection's current inset and decoration policy.
                if (grid && kind == NativeHomeKind.HEADER) setPadding(0, 0, 0, 0)
                if (grid) layoutParams = StaggeredGridLayoutManager.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    isFullSpan = kind != NativeHomeKind.COVER && !(compactLibraryRows && kind == NativeHomeKind.RECENT)
                }
            })
        }
        private fun rowAction(holder: RowHolder, item: NativeHomeItem): (Int) -> Boolean = { requested ->
            val current = currentList.getOrNull(holder.bindingAdapterPosition)
            canInput() && holder.row.isAttachedToWindow && holder.row.isShown && current == item && item.enabled &&
                (requested != SECONDARY || item.secondaryEnabled) && action(item, requested)
        }
        override fun onBindViewHolder(holder: RowHolder, position: Int, payloads: MutableList<Any>) {
            val item = getItem(position)
            val payload = payloads.firstOrNull()
            val paging = payload == PAGING_INDEX
            if ((paging || payload == PREVIEW) && payloads.all { it == payload } &&
                holder.row.bindCoverUpdate(item, colors, metrics, ownerActive && item.enabled, bindingRevision,
                    rowAction(holder, item), paging, if (paging) gridPreview(item) else item.bitmap)) {
                if (paging && canInput()) access(item)
                return
            }
            onBindViewHolder(holder, position)
        }
        override fun onBindViewHolder(holder: RowHolder, position: Int) = withCollectionFocus {
            val item = getItem(position)
            holder.row.setCompactRecent(compactRecentRows || compactLibraryRows)
            holder.row.setLibraryRowWrapping(pagedList || grid && compactLibraryRows)
            holder.row.setStandaloneRecent(recentColumns > 1)
            holder.row.setGroupEnclosure(!grid && recentColumns > 1)
            holder.row.setInlineHeading(!grid && inlineRecentHeading && position == 0 && item.kind == NativeHomeKind.HEADER,
                ownerActive && item.enabled)
            (holder.itemView.layoutParams as? StaggeredGridLayoutManager.LayoutParams)?.isFullSpan = item.kind != NativeHomeKind.COVER
            holder.row.bind(item, colors, metrics, ownerActive && item.enabled, bindingRevision, rowAction(holder, item),
                preview = if (pagedPreviews) gridPreview(item) else item.bitmap)
            if (canInput() && (item.pagingIndex >= 0 || item.folderChildIndex >= 0)) access(item)
        }
        override fun onViewAttachedToWindow(holder: RowHolder) {
            super.onViewAttachedToWindow(holder)
            if (pagedPreviews) holder.row.refreshGridPreview(gridPreview)
            holder.row.setCompactRecent(compactRecentRows || compactLibraryRows)
            holder.row.setLibraryRowWrapping(pagedList || grid && compactLibraryRows)
            holder.row.setStandaloneRecent(recentColumns > 1)
            holder.row.setGroupEnclosure(!grid && recentColumns > 1)
            val position = holder.bindingAdapterPosition
            val item = currentList.getOrNull(position) ?: return
            holder.row.setInlineHeading(!grid && inlineRecentHeading && position == 0 && item.kind == NativeHomeKind.HEADER,
                ownerActive && item.enabled)
            (holder.itemView.layoutParams as? StaggeredGridLayoutManager.LayoutParams)?.isFullSpan = item.kind != NativeHomeKind.COVER
            if (canInput() && (item.pagingIndex >= 0 || item.folderChildIndex >= 0)) access(item)
        }
        override fun onViewRecycled(holder: RowHolder) = withCollectionFocus { holder.row.release(); super.onViewRecycled(holder) }
    }
    private class RowHolder(val row: NativeHomeRow) : ViewHolder(row)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    companion object {
        const val OPEN = 0; const val SECONDARY = 1; const val REMOVE = 2
        const val FOLDER_ANCESTOR = 3
        private const val ACTIVE = "active"
        private const val PREVIEW = "preview"
        private const val PAGING_INDEX = "pagingIndex"
        private val LARGER = nativeHomeActionId(); private val SMALLER = nativeHomeActionId()
    }
}

private class NativeHomeRow(
    context: Context, private val kind: NativeHomeKind, progressScope: CoroutineScope, private val compactHeaderMinimumDp: Int = 28,
) : NativeSurface(
    context, NativeSurfaceStyle(Color.TRANSPARENT, cornerRadiusDp = 0f),
) {
    private val initialPalette = nativeSystemControlPalette(context)
    private val content = LinearLayout(context)
    private val recentTextColumn = if (kind == NativeHomeKind.RECENT) nativeView(context, ::LinearLayout) {} else null
    private val dividerGrain = if (kind == NativeHomeKind.RECENT) AllDocHomeGroupGrain() else null
    private val recentDivider = if (kind == NativeHomeKind.RECENT) Paint() else null
    // SDK 37 requires this IntDef name; its inlined value is also API 28's Layout value.
    @field:SuppressLint("InlinedApi")
    private val title: NativeText = (if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER)
        NativeHomeTitle(context, initialPalette, allowEllipsizedSuffix = kind == NativeHomeKind.COVER) else NativeText(context, initialPalette)).apply {
        tag = "document-title"; includeFontPadding = false; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        if (kind == NativeHomeKind.HEADER) { maxLines = Int.MAX_VALUE; ellipsize = null }
        if (kind == NativeHomeKind.COVER || kind == NativeHomeKind.RECENT) {
            breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        }
    }
    private val subtitle = if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.MESSAGE || kind == NativeHomeKind.COVER)
        NativeText(context, initialPalette, NativeTextStyle(12f), NativeTextRole.MUTED).apply {
            tag = "document-subtitle"
            // The measured metadata pair stays on one line when it fits; narrow
            // rows may grow instead of dropping the detected type or reading progress.
            if (kind == NativeHomeKind.RECENT) { maxLines = Int.MAX_VALUE; ellipsize = null }
            if (kind == NativeHomeKind.COVER) { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        } else null
    private val progressLabel = if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER)
        NativeText(context, initialPalette, NativeTextStyle(11f), NativeTextRole.MUTED).apply { tag = "document-progress"; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO } else null
    private val cover = if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER)
        nativeView(context, ::NativeHomeCover) { tag = "document-cover" } else null
    private val readingProgress = if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER)
        NativeDeterminateLinearProgress(context, initialPalette.accent, initialPalette.raised,
            resources.displayMetrics.density).apply {
            tag = "document-reading-progress"
            id = View.generateViewId()
            visibility = View.GONE
        } else null
    private val status = if (kind == NativeHomeKind.LOADING)
        readerCircularProgress(context, initialPalette.accent, progressScope).apply { setPresentationActive(false) } else null
    private val breadcrumbs = if (kind == NativeHomeKind.HEADER) NativeFolderBreadcrumbs(context).apply { visibility = GONE } else null
    private val first = if (kind == NativeHomeKind.LOADING || kind == NativeHomeKind.MESSAGE || kind == NativeHomeKind.ACTION || kind == NativeHomeKind.HEADER)
        readerAction(context, "", initialPalette) { onAction?.invoke(NativeHomeCollectionView.OPEN) }
            .apply { tag = "document-primary-action" } else null
    private val second = if (kind == NativeHomeKind.MESSAGE)
        readerAction(context, "", initialPalette) { onAction?.invoke(NativeHomeCollectionView.SECONDARY) }
            .apply { tag = "document-secondary-action" } else null
    private var onAction: ((Int) -> Boolean)? = null
    private var bound: NativeHomeItem? = null
    private var boundMetrics: NativeHomeMetrics? = null
    private var boundBindingRevision = -1L
    private var boundActive = false
    private var removeAction = nativeHomeActionId()
    private data class RemovalPress(val device: Int, val downTime: Long, val owner: Int) {
        fun matches(event: KeyEvent, action: Int) =
            device == event.deviceId && downTime == event.downTime && owner == action
    }
    private var removalPress: RemovalPress? = null
    private var palette: NativeHomeColors? = null
    private var controlPalette = initialPalette
    private var compactRecent = false
    private var inlineHeading = false
    val isInlineHeadingHidden: Boolean get() = inlineHeading
    private var groupEnclosure = false
    private var standaloneRecent = false
    private var joinedBorder: NativeGroupLayout? = null
    private var joinedBorderAttached = false
    private fun recentGroup(item: NativeHomeItem): NativeRecentGroup =
        if (standaloneRecent && !item.featured) NativeRecentGroup.SINGLE else item.recentGroup
    val joinsNextRecent: Boolean
        get() = kind == NativeHomeKind.RECENT && bound?.let {
            recentGroup(it) == NativeRecentGroup.FIRST || recentGroup(it) == NativeRecentGroup.MIDDLE
        } == true
    init {
        content.orientation = if (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.LOADING || kind == NativeHomeKind.HEADER) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        content.gravity = Gravity.CENTER_VERTICAL
        layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        child(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        if (kind == NativeHomeKind.RECENT) {
            minimumHeight = dp(116); setPadding(dp(12), dp(10), dp(12), dp(10))
            content.child(requireNotNull(cover), LinearLayout.LayoutParams(dp(72), dp(96)).apply { marginEnd = dp(12) })
            content.child(requireNotNull(recentTextColumn).apply {
                orientation = LinearLayout.VERTICAL
                child(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                child(NativeRecentMetadataLayout(context, requireNotNull(subtitle), requireNotNull(progressLabel)),
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
                child(requireNotNull(readingProgress), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(4) })
            }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        } else if (kind == NativeHomeKind.HEADER) {
            minimumHeight = dp(32)
            content.child(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            content.child(requireNotNull(breadcrumbs), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            content.child(requireNotNull(first), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        } else if (kind == NativeHomeKind.LOADING) {
            minimumHeight = dp(64)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            content.child(requireNotNull(status), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
            content.child(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            content.child(requireNotNull(first), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        } else {
            if (kind == NativeHomeKind.COVER) {
                setPadding(0, 0, 0, dp(4))
                content.child(requireNotNull(cover), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                title.minLines = 1
            } else if (kind != NativeHomeKind.ACTION) setPadding(0, dp(8), 0, dp(8))
            content.child(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = if (kind == NativeHomeKind.COVER) dp(8) else 0 })
            if (kind == NativeHomeKind.COVER) subtitle?.let {
                content.child(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            }
            if (kind == NativeHomeKind.COVER) progressLabel?.let {
                content.child(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            }
            if (kind == NativeHomeKind.COVER) readingProgress?.let {
                content.child(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(4) })
            }
            if (kind != NativeHomeKind.HEADER && kind != NativeHomeKind.COVER) {
                subtitle?.let { content.child(it, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }) }
                content.child(requireNotNull(first), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                second?.let { content.child(it, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)) }
            }
        }
        setOnClickListener { onAction?.invoke(NativeHomeCollectionView.OPEN) }
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val item = bound ?: return
                if (item.kind == NativeHomeKind.RECENT || item.kind == NativeHomeKind.COVER) {
                    info.className = "android.widget.Button"
                    info.stateDescription = listOfNotNull(item.subtitle.takeIf { it.isNotEmpty() }, item.progressLabel,
                        "Continue reading".takeIf { item.featured }).joinToString(", ")
                }
                if (item.removable && isEnabled) info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(removeAction, "Remove from Recents"))
            }
            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
                if (action == removeAction) performRemoval()
                else super.performAccessibilityAction(host, action, args)
        })
        setOnKeyListener { _, key, event -> key == KeyEvent.KEYCODE_FORWARD_DEL && handleRemovalKey(event) }
    }
    fun setInlineHeading(inline: Boolean, active: Boolean) {
        if (kind != NativeHomeKind.HEADER) return
        inlineHeading = inline
        visibility = if (inline) GONE else VISIBLE
        importantForAccessibility = if (inline) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        descendantFocusability = if (inline) FOCUS_BLOCK_DESCENDANTS else FOCUS_AFTER_DESCENDANTS
        isEnabled = active && !inline
        isClickable = false
        isFocusable = false
        first?.visibility = if (inline || bound?.actionLabel == null) GONE else VISIBLE
        first?.isEnabled = active && !inline
        first?.isClickable = !inline
        first?.isFocusable = active && !inline
        minimumHeight = if (inline) 0 else dp(if (bound?.actionLabel != null) 48 else if (compactRecent) compactHeaderMinimumDp else 32)
        val height = if (inline) 0 else LayoutParams.WRAP_CONTENT
        if (layoutParams.height != height) layoutParams = layoutParams.apply { this.height = height }
    }

    fun setCompactRecent(compact: Boolean) {
        if ((kind != NativeHomeKind.RECENT && kind != NativeHomeKind.HEADER) || compactRecent == compact) return
        compactRecent = compact
        if (kind == NativeHomeKind.HEADER) {
            minimumHeight = if (inlineHeading) 0 else dp(if (bound?.actionLabel != null) 48 else if (compact) compactHeaderMinimumDp else 32)
            return
        }
        applyRecentGeometry()
    }

    private fun applyRecentGeometry() {
        if (kind != NativeHomeKind.RECENT) return
        val folder = bound?.folder == true
        minimumHeight = dp(if (folder) 64 else if (compactRecent) 96 else 116)
        val verticalPadding = dp(if (folder || compactRecent) 8 else 10)
        if (paddingTop != verticalPadding || paddingBottom != verticalPadding)
            setPadding(paddingLeft, verticalPadding, paddingRight, verticalPadding)
        val retainedCover = requireNotNull(cover)
        val coverWidth = dp(if (folder) 48 else if (compactRecent) 60 else 72)
        val coverHeight = dp(if (folder) 48 else if (compactRecent) 80 else 96)
        if (retainedCover.layoutParams.width != coverWidth || retainedCover.layoutParams.height != coverHeight) {
            retainedCover.layoutParams = retainedCover.layoutParams.apply {
                width = coverWidth
                height = coverHeight
            }
        }
    }

    fun setLibraryRowWrapping(wrap: Boolean) {
        if (kind != NativeHomeKind.RECENT) return
        val lines = if (wrap) Int.MAX_VALUE else 2
        if (title.maxLines == lines) return
        title.maxLines = lines
        title.ellipsize = if (wrap) null else TextUtils.TruncateAt.END
    }

    fun setStandaloneRecent(standalone: Boolean) {
        if (kind != NativeHomeKind.RECENT || standaloneRecent == standalone) return
        standaloneRecent = standalone
        val item = bound ?: return
        val colors = palette ?: return
        applyRowSurface(item, colors)
        invalidate()
    }

    fun setGroupEnclosure(grouped: Boolean) {
        if ((kind != NativeHomeKind.RECENT && kind != NativeHomeKind.COVER) || groupEnclosure == grouped) return
        groupEnclosure = grouped
        val item = bound ?: return
        val colors = palette ?: return
        applyRowSurface(item, colors)
        invalidate()
    }

    fun bindCoverUpdate(item: NativeHomeItem, colors: NativeHomeColors, metrics: NativeHomeMetrics,
        active: Boolean, bindingRevision: Long, action: (Int) -> Boolean, paging: Boolean, preview: Bitmap?): Boolean {
        val previous = bound ?: return false
        val retainedCover = cover ?: return false
        val updated = if (paging) previous.copy(pagingIndex = item.pagingIndex) else previous.copy(bitmap = item.bitmap)
        if (item.folder || updated != item || palette != colors ||
            boundMetrics != metrics || boundActive != active || boundBindingRevision != bindingRevision) return false
        bound = item
        onAction = action
        retainedCover.updateBitmap(preview)
        return true
    }

    fun refreshGridPreview(preview: (NativeHomeItem) -> Bitmap?) {
        val item = bound ?: return
        if ((item.kind == NativeHomeKind.COVER || item.pagingIndex >= 0) && !item.folder) cover?.updateBitmap(preview(item))
    }

    fun bind(item: NativeHomeItem, colors: NativeHomeColors, metrics: NativeHomeMetrics, active: Boolean,
        bindingRevision: Long, action: (Int) -> Boolean, preview: Bitmap?) {
        val previous = bound
        val actionOwnerChanged = previous?.key != item.key || previous?.revision != item.revision ||
            previous?.folderPath != item.folderPath || previous?.actionDescription != item.actionDescription ||
            previous?.sourceHash != item.sourceHash
        if (actionOwnerChanged || previous?.actionLabel != item.actionLabel) first?.cancelPendingInputEvents()
        if (actionOwnerChanged || previous?.secondActionLabel != item.secondActionLabel) second?.cancelPendingInputEvents()
        if (bound?.key != item.key || bound?.revision != item.revision) {
            removeAction = nativeHomeActionId()
            removalPress = null
        }
        if (!active || !item.removable) removalPress = null
        val groupChanged = kind == NativeHomeKind.RECENT && bound?.recentGroup != item.recentGroup
        val featuredChanged = (kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER) &&
            bound?.featured != item.featured
        val activeChanged = boundActive != active
        bound = item; onAction = action; tag = item.key
        boundMetrics = metrics; boundActive = active; boundBindingRevision = bindingRevision
        if (palette != colors) controlPalette = NativeControlStyle(colors, colors.basePalette).palette
        val controls = controlPalette
        applyRecentGeometry()
        if (groupChanged) invalidate()
        val card = kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER
        isEnabled = active && !inlineHeading
        isClickable = card
        isFocusable = card && active
        descendantFocusability = if (card || inlineHeading) FOCUS_BLOCK_DESCENDANTS else FOCUS_AFTER_DESCENDANTS
        val format = nativeHomeFormat(item.title, item.mimeType, item.sourceHash)
        contentDescription = if (card) "${item.title}, ${if (item.folder) "Folder" else format.spoken}" else null
        tooltipText = if (card) item.title else null
        val extension = item.title.lastIndexOf('.').takeIf { it > 0 && DocumentFormats.supportedName(item.title) }?.let(item.title::substring).orEmpty()
        val shownTitle = if (kind == NativeHomeKind.COVER) item.title.removeSuffix(extension) else item.title
        (title as? NativeHomeTitle)?.preferWholeFilenameParts = !item.folder &&
            (item.kind == NativeHomeKind.RECENT || item.kind == NativeHomeKind.COVER)
        if (title.text.toString() != shownTitle) {
            title.text = shownTitle
            // Fixed-width TextView can replace a same-height layout without measuring again.
            if (kind == NativeHomeKind.COVER && !title.isLayoutRequested && title.layout?.lineCount == 2)
                title.requestLayout()
        }
        title.visibility = if (shownTitle.isEmpty() && !card) GONE else VISIBLE
        if (kind == NativeHomeKind.LOADING) content.gravity = if (shownTitle.isEmpty()) Gravity.CENTER else Gravity.CENTER_VERTICAL
        if (kind == NativeHomeKind.RECENT) {
            title.applyStyle(NativeTextStyle(16f, 24f, weight = if (item.featured) 600 else 500))
        } else if (kind == NativeHomeKind.HEADER) {
            minimumHeight = if (inlineHeading) 0 else dp(if (item.actionLabel != null) 48 else if (compactRecent) compactHeaderMinimumDp else 32)
            title.applyStyle(NativeTextStyle(18f, 24f, weight = 600))
        } else if (kind == NativeHomeKind.COVER) {
            title.applyStyle(NativeTextStyle(14f, 20f, weight = 500))
        } else {
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.body)
            title.setLineHeight(metrics.bodyLine)
            title.setTypeface(Typeface.DEFAULT, if (kind == NativeHomeKind.HEADER) Typeface.BOLD else Typeface.NORMAL)
        }
        title.setPaddingRelative(if (kind == NativeHomeKind.COVER) dp(2) else 0, 0, if (kind == NativeHomeKind.COVER) dp(2) else 0, 0)
        if (kind == NativeHomeKind.RECENT) subtitle?.apply {
            applyStyle(NativeTextStyle(12f, 17f))
            // Keep the hero's resume context in its existing metadata line; accessibility retains the full text.
            maxLines = if (item.featured) 1 else Int.MAX_VALUE
            ellipsize = if (item.featured) TextUtils.TruncateAt.END else null
        } else subtitle?.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.small)
        progressLabel?.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.badge)
        title.importantForAccessibility = if (card) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        ViewCompat.setAccessibilityHeading(title, kind == NativeHomeKind.HEADER)
        breadcrumbs?.let { trail ->
            val path = item.folderPath?.takeIf { it.segments.size > 1 }
            trail.bind(path, active && !inlineHeading && item.secondaryEnabled, controls) { captured, index ->
                if (bound == item && item.folderPath == captured && isEnabled)
                    onAction?.invoke(NativeHomeCollectionView.FOLDER_ANCESTOR + index)
            }
            trail.visibility = if (path == null || inlineHeading) GONE else VISIBLE
            if (path != null) title.visibility = GONE
        }
        val showDetectedType = !item.folder && kind == NativeHomeKind.RECENT && format != NativeHomeFormat.OTHER &&
            (DocumentFormats.extension(item.title).isEmpty() || nativeHomeFormat(item.title, null, null) != format)
        val shownSubtitle = if (showDetectedType) listOf(item.subtitle, format.glyph).filter { it.isNotEmpty() }.joinToString(" · ")
            else item.subtitle
        if (subtitle?.text?.toString() != shownSubtitle) subtitle?.text = shownSubtitle
        subtitle?.visibility = if (shownSubtitle.isEmpty()) GONE else VISIBLE
        if (progressLabel?.text?.toString() != item.progressLabel.orEmpty()) progressLabel?.text = item.progressLabel.orEmpty()
        progressLabel?.visibility = if (item.progressLabel == null) GONE else VISIBLE
        readingProgress?.apply {
            AllDocAppearance.bindProgress(this, controls)
            val fraction = item.progress?.takeIf { it.isFinite() && it in 0f..1f }
            visibility = if (fraction == null) View.GONE else View.VISIBLE
            this@NativeHomeRow.labelFor = if (fraction != null) id else View.NO_ID
            if (fraction != null) {
                (item.progressLabel ?: item.subtitle.takeIf { it.isNotBlank() })?.let { description ->
                    this@NativeHomeRow.contentDescription = "${this@NativeHomeRow.contentDescription}, $description"
                }
                bind(fraction, controls.accent, controls.raised, resources.displayMetrics.density,
                    operationId = 0L, terminal = true)
            }
        }
        subtitle?.importantForAccessibility = if (card) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        first?.visibility = if (inlineHeading || item.actionLabel == null) GONE else VISIBLE
        second?.visibility = if (item.secondActionLabel == null) GONE else VISIBLE
        first?.bindReaderAction(controls, text = item.actionLabel.orEmpty(), enabled = active && !inlineHeading,
            ink = if (active && !inlineHeading) colors.accent else controls.muted)
        second?.bindReaderAction(controls, text = item.secondActionLabel.orEmpty(), enabled = active && item.secondaryEnabled,
            ink = if (active && item.secondaryEnabled) colors.accent else controls.muted)
        first?.contentDescription = item.actionDescription
        first?.isClickable = !inlineHeading
        first?.isFocusable = active && !inlineHeading
        status?.setPresentationActive(active)
        status?.visibility = if (kind == NativeHomeKind.LOADING && active) VISIBLE else GONE
        if (palette != colors || groupChanged || featuredChanged || activeChanged) {
            palette = colors
            title.applyPalette(controls); subtitle?.applyPalette(controls); progressLabel?.applyPalette(controls)
            status?.let {
                AllDocAppearance.bindProgress(it, controls)
                it.setColor(colors.accent)
            }
            recentDivider?.color = controls.outline
            dividerGrain?.bind(controls)
            applyRowSurface(item, colors, controls.outline)
        }
        val titleColor = if (kind == NativeHomeKind.COVER && item.featured) colors.accent else colors.text
        if (title.currentTextColor != titleColor) title.setTextColor(titleColor)
        if (kind == NativeHomeKind.COVER || kind == NativeHomeKind.RECENT) cover?.bind(preview,
            if (kind == NativeHomeKind.COVER) item.aspect else .75f, colors,
            format, if (kind == NativeHomeKind.COVER) extension.ifEmpty { format.glyph } else "", metrics, controls, item.folder)
    }
    private fun applyRowSurface(item: NativeHomeItem, colors: NativeHomeColors,
        borderColor: Int = controlPalette.outline,
    ) {
        val card = kind == NativeHomeKind.RECENT || kind == NativeHomeKind.COVER
        val group = recentGroup(item)
        val border = when {
            item.kind == NativeHomeKind.COVER || card && groupEnclosure -> null
            card && item.featured -> ColorUtils.blendARGB(borderColor, colors.accent, .35f)
            card -> borderColor
            else -> null
        }
        val edges = if (kind == NativeHomeKind.RECENT && !groupEnclosure) when (group) {
            NativeRecentGroup.FIRST -> nativeRecentFirstEdges
            NativeRecentGroup.MIDDLE -> nativeRecentMiddleEdges
            NativeRecentGroup.LAST -> nativeRecentLastEdges
            NativeRecentGroup.SINGLE -> null
        } else null
        if (edges == null) removeJoinedBorder() else {
            val decoration = joinedBorder ?: NativeGroupLayout(context).also {
                it.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                it.setJoinedSeparatorColor(Color.TRANSPARENT)
                joinedBorder = it
            }
            decoration.setJoinedEdges(edges)
            AllDocAppearance.bindGroup(decoration, controlPalette)
            decoration.setPalette(Color.TRANSPARENT, if (isFocused && isEnabled) Color.TRANSPARENT else border ?: Color.TRANSPARENT)
            if (!joinedBorderAttached) {
                // A visual-only overlay preserves the row's own ripple, swipe and input ownership.
                overlay.add(decoration)
                joinedBorderAttached = true
                layoutJoinedBorder()
            }
        }
        AllDocAppearance.bindSurface(this, controlPalette, NativeSurfaceStyle(
            fillColor = if (kind == NativeHomeKind.RECENT && item.kind != NativeHomeKind.COVER) {
                if (item.featured) ColorUtils.blendARGB(colors.field, colors.accent, .08f) else colors.field
            } else Color.TRANSPARENT,
            cornerRadiusDp = when {
                card && groupEnclosure -> 0f
                kind == NativeHomeKind.COVER -> 12f
                kind == NativeHomeKind.RECENT && group == NativeRecentGroup.SINGLE -> 16f
                else -> 0f
            },
            cornerRadii = if (kind == NativeHomeKind.RECENT && !groupEnclosure) when (group) {
                NativeRecentGroup.FIRST -> nativeRecentFirstCorners
                NativeRecentGroup.LAST -> nativeRecentLastCorners
                else -> null
            } else null,
            outlineColor = if (edges == null) border else null,
            rippleColor = if (card) (colors.accent and 0xffffff) or 0x26000000 else null,
            focusOutlineColor = if (card) colors.accent else null,
        ))
    }

    private fun layoutJoinedBorder() {
        if (!joinedBorderAttached) return
        joinedBorder?.apply {
            measure(MeasureSpec.makeMeasureSpec(this@NativeHomeRow.width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(this@NativeHomeRow.height, MeasureSpec.EXACTLY))
            layout(0, 0, this@NativeHomeRow.width, this@NativeHomeRow.height)
        }
    }

    private fun removeJoinedBorder() {
        if (!joinedBorderAttached) return
        joinedBorder?.let(overlay::remove)
        joinedBorderAttached = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutJoinedBorder()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val column = recentTextColumn ?: return
        val divider = recentDivider ?: return
        if (joinsNextRecent && column.width > 0 && height > 0) {
            requireNotNull(dividerGrain).drawDivider(canvas, this,
                (content.left + column.left).toFloat(), (height - dp(1)).toFloat(),
                (content.left + column.right).toFloat(), height.toFloat(), divider)
        }
    }
    fun keyboardCaptionRectangle(): android.graphics.Rect? {
        if (kind != NativeHomeKind.RECENT || !compactRecent || bound?.kind != NativeHomeKind.COVER ||
            bound?.enabled != true || bound?.folder != false ||
            !title.isShown || title.width <= 0 || title.height <= 0) return null
        return android.graphics.Rect(0, 0, title.width, title.height).also {
            offsetDescendantRectToMyCoords(title, it)
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        if (!gainFocus) removalPress = null
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        bound?.let { item -> palette?.let { colors -> applyRowSurface(item, colors) } }
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (!hasWindowFocus) removalPress = null
        super.onWindowFocusChanged(hasWindowFocus)
    }
    override fun onDetachedFromWindow() {
        removalPress = null
        super.onDetachedFromWindow()
    }
    private fun handleRemovalKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            val press = removalPress
            removalPress = null
            return press?.matches(event, removeAction) == true && !event.isCanceled &&
                event.hasNoModifiers() && hasFocus() && performRemoval()
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.isCanceled || !event.hasNoModifiers() ||
            !isEnabled || !hasFocus() || bound?.removable != true) {
            removalPress = null
            return false
        }
        if (event.repeatCount == 0) removalPress = RemovalPress(event.deviceId, event.downTime, removeAction)
        return removalPress?.matches(event, removeAction) == true
    }
    fun release() {
        removalPress = null; onAction = null; bound = null; removeAction = nativeHomeActionId(); cover?.release()
        removeJoinedBorder()
        breadcrumbs?.release()
        status?.setPresentationActive(false)
        readingProgress?.visibility = View.GONE
        labelFor = View.NO_ID
        invalidate()
    }
    fun performRemoval(): Boolean {
        if (!isEnabled || bound?.removable != true) return false
        if (onAction?.invoke(NativeHomeCollectionView.REMOVE) != true) return false
        // Retire the advertised action as soon as its mutation is accepted, even if
        // a fast Undo coalesces the removed/reinserted lists before the next diff.
        removeAction = nativeHomeActionId()
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        return true
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}

/** An optional display layout leaves the TextView's original filename and measurement intact. */
internal class NativeHomeTitle(context: Context, palette: ControlPalette,
    private val allowEllipsizedSuffix: Boolean,
) : NativeText(context, palette) {
    var preferWholeFilenameParts = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }
    private var measuredLayout: Layout? = null
    private var measuredWidth = -1
    private var measuredText: CharSequence? = null
    // Keep this with the native TextView layout when a recycled row is rebound at the same size.
    private var placedLayout: Layout? = null
    internal val displayFilenameLayout: Layout?
        get() = placedLayout?.takeIf { preferWholeFilenameParts && measuredText === text && measuredLayout === layout &&
            measuredWidth == layout?.width && !isTextSelectable && transformationMethod == null }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val native = layout
        if (!preferWholeFilenameParts || isTextSelectable || transformationMethod != null || native == null) {
            clearFilenameLayout()
            return
        }
        if (native === measuredLayout && native.width == measuredWidth && text === measuredText) return
        measuredLayout = native
        measuredWidth = native.width
        measuredText = text
        placedLayout = placeFilename(native, text.toString())
    }

    private fun clearFilenameLayout() {
        measuredLayout = null
        measuredWidth = -1
        measuredText = null
        placedLayout = null
    }

    private fun placeFilename(native: Layout, source: String): Layout? {
        if (native.lineCount != 2 || native.width <= 0 || native.getParagraphDirection(0) != 1) return null
        val end = native.getLineEnd(0)
        if (end !in 1 until source.length || !source[end - 1].isLetterOrDigit() || !source[end].isLetterOrDigit() ||
            '-' !in source || source.any { it !in '!'..'~' }) return null
        // Test only the nearest existing separators. Shaping and drawing stay native.
        val leftBreak = source.lastIndexOf('-', end - 1) + 1
        val rightBreak = source.indexOf('-', end) + 1
        var split = -1
        var fittingPrefix = -1
        var imbalance = Float.POSITIVE_INFINITY
        for (candidate in intArrayOf(leftBreak, rightBreak)) {
            if (candidate <= 1 || candidate >= source.length) continue
            val left = Layout.getDesiredWidth(source, 0, candidate, paint)
            if (left > native.width) continue
            fittingPrefix = maxOf(fittingPrefix, candidate)
            val right = Layout.getDesiredWidth(source, candidate, source.length, paint)
            val difference = kotlin.math.abs(left - right)
            if (right <= native.width && difference < imbalance) {
                split = candidate
                imbalance = difference
            }
        }
        val abbreviate = split < 0 && allowEllipsizedSuffix && native.getEllipsisCount(1) > 0
        if (abbreviate) split = fittingPrefix
        if (split < 0) return null
        val display = source.substring(0, split) + "\n" + source.substring(split)
        val result = StaticLayout.Builder.obtain(display, 0, display.length, paint, native.width)
            .setAlignment(native.alignment)
            .setTextDirection(textMetricsParams.textDirection)
            .setIncludePad(includeFontPadding)
            .setLineSpacing(lineSpacingExtra, lineSpacingMultiplier)
            .apply {
                if (abbreviate) setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END)
            }
            .build()
        return result.takeIf {
            it.lineCount == 2 && it.getLineEnd(0) == split + 1 && it.getLineEnd(1) == display.length &&
                (!abbreviate || it.getEllipsisCount(1) > 0 && it.getEllipsisStart(1) > 0) &&
                it.getParagraphDirection(1) == 1 && (0..1).all { line -> it.getLineWidth(line) <= native.width } &&
                it.getLineBaseline(0) <= native.getLineBaseline(0) &&
                it.height - it.getLineBaseline(0) <= native.height - native.getLineBaseline(0)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val display = displayFilenameLayout ?: return super.onDraw(canvas)
        drawControlLabel(canvas, display) {
            val save = canvas.save()
            try {
                canvas.clipRect(compoundPaddingLeft, 0, width - compoundPaddingRight, height)
                canvas.translate(compoundPaddingLeft.toFloat(), (baseline - display.getLineBaseline(0)).toFloat())
                display.paint.color = currentTextColor
                display.paint.drawableState = drawableState
                display.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }
}

/** Layout policy only: the same shared NativeText nodes retain their data, styling and ownership. */
private class NativeRecentMetadataLayout(
    context: Context,
    private val metadata: NativeText,
    private val progress: NativeText,
) : LinearLayout(context) {
    init {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        child(metadata, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        child(progress, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val hasMetadata = metadata.visibility != GONE
        val hasProgress = progress.visibility != GONE
        val gap = if (hasMetadata && hasProgress) dp(8) else 0
        // The subtitle can fill an exact-width row directly when there is no progress label.
        val subtitleFillsRow = widthMode == MeasureSpec.EXACTLY && available > 0 && hasMetadata && !hasProgress
        val stacked = if (subtitleFillsRow || widthMode == MeasureSpec.UNSPECIFIED) false else {
            val remaining = available - gap - naturalWidth(metadata)
            remaining < 0 || naturalWidth(progress) > remaining
        }
        val nextOrientation = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != nextOrientation) orientation = nextOrientation
        // No reparenting or model/style binding during measurement. Reset every
        // direction-dependent parameter on each pass, including RTL and GONE states.
        (metadata.layoutParams as LayoutParams).apply {
            val fullWidth = stacked || subtitleFillsRow
            width = if (fullWidth) LayoutParams.MATCH_PARENT else 0
            weight = if (fullWidth) 0f else 1f
        }
        (progress.layoutParams as LayoutParams).apply {
            marginStart = if (stacked) 0 else gap
            marginEnd = 0
            topMargin = if (stacked && hasMetadata && hasProgress) dp(2) else 0
            bottomMargin = 0
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            resolveLayoutDirection(this@NativeRecentMetadataLayout.layoutDirection)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun naturalWidth(label: NativeText): Int {
        if (label.visibility == GONE) return 0
        val spec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        label.measure(spec, spec)
        return label.measuredWidth
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}

private class NativeHomeCover(context: Context) : FrameLayout(context) {
    private val drawing = nativeView(context, { CoverDrawing(it) })
    private val badgeBackground = AllDocAppearance.foregroundBackground(nativeSystemControlPalette(context))
    private val badge = NativeText(context, nativeSystemControlPalette(context)).apply {
        tag = "document-type"
        includeFontPadding = false
        maxLines = 1
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isClickable = false
        background = badgeBackground
        setPadding(dp(4), dp(1), dp(4), dp(1))
    }
    private var aspect = .75f
    private var preferredLabel = ""
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        child(drawing, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        child(badge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = dp(4); bottomMargin = dp(4)
        })
    }
    fun bind(bitmap: Bitmap?, ratio: Float, colors: NativeHomeColors,
        format: NativeHomeFormat, label: String, metrics: NativeHomeMetrics, controls: ControlPalette,
        folder: Boolean = false) {
        val nextAspect = ratio.coerceIn(.1f, 10f)
        if (aspect != nextAspect) { aspect = nextAspect; requestLayout() }
        if (preferredLabel != label) { preferredLabel = label; requestLayout() }
        badge.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.badge)
        badge.applyPalette(controls)
        badge.setTextColor(format.tint(colors.surface))
        AllDocAppearance.bindForegroundBackground(badgeBackground, controls, colors.surface)
        drawing.bind(bitmap, colors, controls, format, metrics.body, folder)
    }
    fun updateBitmap(bitmap: Bitmap?) { drawing.setImage(bitmap) }
    fun release() { drawing.clearImage() }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightSpec) else (width / aspect).roundToInt()
        val available = (width - dp(16)).coerceAtLeast(0)
        val displayed = when {
            preferredLabel.isEmpty() -> ""
            badge.paint.measureText(preferredLabel) <= available -> preferredLabel
            badge.paint.measureText("File") <= available -> "File"
            else -> ""
        }
        if (badge.text.toString() != displayed) badge.text = displayed
        badge.visibility = if (displayed.isEmpty()) GONE else VISIBLE
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(resolveSize(height, heightSpec), MeasureSpec.EXACTLY))
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private class CoverDrawing(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val grain = AllDocHomeGroupGrain()
        private val imageBounds = RectF()
        private var image: Bitmap? = null
        private var colors = NativeHomeColors(0, 0, 0, 0, 0, 0, 0)
        private var format = NativeHomeFormat.OTHER
        private var folder = false
        private val folderIcon by lazy { context.getDrawable(app.smallthingz.alldoc.R.drawable.ic_reader_folder_open)?.mutate() }
        private var labelSize = 14f
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun setImage(bitmap: Bitmap?) { if (image !== bitmap) { image = bitmap; invalidate() } }
        fun clearImage() { setImage(null) }
        fun bind(bitmap: Bitmap?, colors: NativeHomeColors, controls: ControlPalette,
            format: NativeHomeFormat, labelSize: Float, folder: Boolean) {
            grain.bind(controls)
            if (image === bitmap && this.colors == colors && this.format == format &&
                this.folder == folder && this.labelSize == labelSize) return
            image = bitmap; this.colors = colors; this.format = format; this.folder = folder; this.labelSize = labelSize
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            if (folder) {
                paint.color = colors.field
                imageBounds.set(0f, 0f, width.toFloat(), height.toFloat())
                canvas.drawRect(imageBounds, paint)
                grain.draw(canvas, this, imageBounds, 0f, paint.color)
                folderIcon?.let { drawable ->
                    val side = minOf(width, height)
                    val left = (width - side) / 2
                    val top = (height - side) / 2
                    drawable.setTint(colors.accent)
                    drawable.setBounds(left, top, left + side, top + side)
                    grain.drawArtwork(canvas, this, drawable)
                }
                return
            }
            val bitmap = image?.takeUnless { it.isRecycled }
            if (bitmap != null) {
                val scale = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
                val w = bitmap.width * scale; val h = bitmap.height * scale
                imageBounds.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
                canvas.drawBitmap(bitmap, null, imageBounds, paint)
            } else {
                val tint = format.tint(colors.surface)
                paint.color = ColorUtils.blendARGB(colors.placeholder, tint, .12f)
                imageBounds.set(0f, 0f, width.toFloat(), height.toFloat())
                canvas.drawRect(imageBounds, paint)
                grain.draw(canvas, this, imageBounds, 0f, paint.color)
                paint.color = tint
                imageBounds.set(0f, 0f, width.toFloat(), 3f * resources.displayMetrics.density)
                canvas.drawRect(imageBounds, paint)
                grain.draw(canvas, this, imageBounds, 0f, paint.color)
                val placeholder = format.glyph
                paint.textSize = min(labelSize, width / 3f)
                val textWidth = paint.measureText(placeholder)
                if (textWidth < width - 4f * resources.displayMetrics.density)
                    grain.drawText(canvas, this, placeholder, (width - textWidth) / 2,
                        (height - paint.ascent() - paint.descent()) / 2, paint)
            }
        }
    }
}
