package app.smallthingz.alldoc.ui

import android.graphics.Rect as AndroidRect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.smallthingz.alldoc.ReaderTestActivity

/** Inspect only the owned Activity's real View tree; no synthetic Compose semantics. */
internal fun ReaderTestActivity.nativeHomeCollection(library: Boolean, visibleOnly: Boolean = true): NativeHomeCollectionView? {
    val homes = nativeHomeViews(window.decorView).filterIsInstance<NativeReaderHome>().toList()
    val candidates = if (homes.isEmpty()) {
        nativeHomeViews(window.decorView).filterIsInstance<NativeHomeCollectionView>()
            .filter { it.isLibraryCollection == library }
    } else homes.asSequence().map { it.nativeHomeSection(if (library) 1 else 0) }
    return candidates.singleOrNull { !visibleOnly || nativeHomeBounds(it) != null }
}

/** Retained construction order: Recents, global Library, then Folders. */
internal fun NativeReaderHome.nativeHomeSection(index: Int): NativeHomeCollectionView {
    require(index in 0..2)
    val panes = nativeHomeViews(this).filterIsInstance<NativeHomeCollectionView>().toList()
    check(panes.size == 3) { "Expected three retained Home section panes, found ${panes.size}" }
    return panes[index]
}

/** Failure diagnostics only: retain duplicates hidden by the single-owner lookup. */
internal fun ReaderTestActivity.nativeHomeCollectionCandidates(library: Boolean? = null): List<NativeHomeCollectionView> =
    nativeHomeViews(window.decorView).filterIsInstance<NativeHomeCollectionView>()
        .filter { library == null || it.isLibraryCollection == library }.toList()

internal fun ReaderTestActivity.nativeHomeRow(title: String, library: Boolean? = null): View? =
    nativeHomeViews(window.decorView).filterIsInstance<NativeHomeCollectionView>()
        .filter { library == null || it.isLibraryCollection == library }
        .flatMap { recycler -> (0 until recycler.childCount).asSequence().map(recycler::getChildAt) }
        // The row's spoken description includes its document kind. The tooltip
        // retains the exact full filename independently of that accessible label.
        .singleOrNull { it.tooltipText?.toString() == title && nativeHomeBounds(it) != null }

internal fun nativeHomeBounds(view: View, clipped: Boolean = true): RectF? {
    if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return null
    val bounds = AndroidRect(0, 0, view.width, view.height)
    if (clipped && !view.getLocalVisibleRect(bounds)) return null
    val location = IntArray(2)
    view.getLocationInWindow(location)
    bounds.offset(location[0], location[1])
    return RectF(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
}

/** One failure snapshot: the view plus at most eight clipping ancestors. */
internal fun nativeHomeGeometryDiagnostic(view: View): String {
    val chain = ArrayList<String>(9)
    var current: View? = view
    repeat(9) { depth ->
        val node = current ?: return@repeat
        val location = IntArray(2)
        node.getLocationInWindow(location)
        val local = AndroidRect(0, 0, node.width, node.height)
        val localVisible = node.getLocalVisibleRect(local)
        val global = AndroidRect()
        val globalVisible = node.getGlobalVisibleRect(global)
        val group = node as? ViewGroup
        chain.add("$depth:${node.javaClass.simpleName}@${System.identityHashCode(node)} " +
            "frame=${node.left},${node.top},${node.right},${node.bottom} measured=${node.measuredWidth}x${node.measuredHeight} " +
            "window=${location[0]},${location[1]},${location[0] + node.width},${location[1] + node.height} " +
            "local=$localVisible:$local global=$globalVisible:$global " +
            "scroll=${node.scrollX},${node.scrollY} translation=${node.translationX},${node.translationY} " +
            "scale=${node.scaleX},${node.scaleY} alpha=${node.alpha} visibility=${node.visibility} shown=${node.isShown} " +
            "focused=${node.isFocused}/${node.hasFocus()} focusable=${node.isFocusable}/${node.isFocusableInTouchMode} " +
            "clip=${group?.clipChildren}/${group?.clipToPadding}/${node.clipBounds}")
        current = node.parent as? View
    }
    return chain.joinToString(" | ")
}

internal fun nativeHomeTextViews(view: View): List<TextView> =
    nativeHomeViews(view).filterIsInstance<TextView>().filter { nativeHomeBounds(it) != null }.toList()

internal fun nativeHomeAction(view: View, label: String): (() -> Boolean)? {
    val node = view.createAccessibilityNodeInfo()
    val id = try { node.actionList.firstOrNull { it.label?.toString() == label }?.id }
        finally { @Suppress("DEPRECATION") node.recycle() }
    return id?.let { action -> { view.performAccessibilityAction(action, null) } }
}

internal fun nativeHomeScrollPosition(view: NativeHomeCollectionView): Int = view.computeVerticalScrollOffset()

private fun nativeHomeViews(root: View): Sequence<View> = sequence {
    val queue = java.util.ArrayDeque<Pair<View, Int>>()
    queue.add(root to 0)
    var count = 0
    while (queue.isNotEmpty()) {
        check(++count <= 4096) { "Owned fixture View tree exceeded its bound" }
        val (view, depth) = queue.removeFirst()
        yield(view)
        if (view is ViewGroup && depth < 24) for (index in 0 until view.childCount) queue.add(view.getChildAt(index) to depth + 1)
    }
}
