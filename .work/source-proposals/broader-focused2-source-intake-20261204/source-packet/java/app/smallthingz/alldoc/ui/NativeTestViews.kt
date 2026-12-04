package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo

/** Traverse only the Activity-owned tree, with limits to expose accidental unbounded fixtures. */
internal fun nativeTestViews(root: View): Sequence<View> = sequence {
    val queue = java.util.ArrayDeque<Pair<View, Int>>()
    queue.add(root to 0)
    var count = 0
    while (queue.isNotEmpty()) {
        check(++count <= 4096) { "Test View tree exceeded its bound" }
        val (view, depth) = queue.removeFirst()
        yield(view)
        if (view is ViewGroup && depth < 24) {
            for (index in 0 until view.childCount) queue.add(view.getChildAt(index) to depth + 1)
        }
    }
}

/** Look up the dedicated virtual host beside the page's physical children. */
internal fun nativeTestSelectionHandleProvider(page: View): android.view.accessibility.AccessibilityNodeProvider? {
    val group = page as? ViewGroup ?: return null
    return (0 until group.childCount).firstNotNullOfOrNull { group.getChildAt(it).accessibilityNodeProvider }
}

internal fun nativeTestBounds(view: View): RectF? {
    if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return null
    val local = Rect()
    if (!view.getLocalVisibleRect(local)) return null
    val location = IntArray(2)
    view.getLocationInWindow(location)
    local.offset(location[0], location[1])
    return RectF(local)
}

internal fun nativeTestDescription(view: View): String? {
    val node = view.createAccessibilityNodeInfo()
    return try { node.contentDescription?.toString() } finally { @Suppress("DEPRECATION") node.recycle() }
}

internal fun nativeTestStateDescription(view: View): String? {
    val node = view.createAccessibilityNodeInfo()
    return try {
        if (android.os.Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString() else node.text?.toString()
    } finally { @Suppress("DEPRECATION") node.recycle() }
}

/** Capture the original action ID so invoking it after a rebind tests stale-owner handling. */
internal fun nativeTestAction(view: View, label: String): (() -> Boolean)? {
    val node = view.createAccessibilityNodeInfo()
    val id = try { node.actionList.firstOrNull { it.label?.toString() == label }?.id }
        finally { @Suppress("DEPRECATION") node.recycle() }
    return id?.let { action -> { view.performAccessibilityAction(action, null) } }
}

internal fun nativeTestTextAction(root: View, text: String): View? = nativeTestViews(root).singleOrNull { view ->
    val label = when (view) {
        is TextView -> view.text?.toString()
        is smallthingz.ui.components.NativeMaterialButtonView -> view.label.getText()
        else -> null
    }
    label == text && nativeTestBounds(view) != null
}

internal fun nativeTestWorksheet(root: View): NativeWorksheetView? = nativeTestViews(root)
    .filterIsInstance<NativeWorksheetView>()
    .singleOrNull { nativeTestBounds(it) != null }

internal fun nativeTestRequestFocus(view: View): Boolean = view.isAttachedToWindow && view.isEnabled &&
    (view.hasFocus() || view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))

/** Inspect the real accessibility subtree, including virtual descendants, while nodes are live. */
internal fun nativeTestInspectAccessibility(view: View, inspect: (AccessibilityNodeInfo) -> Unit) {
    val root = view.createAccessibilityNodeInfo()
    var count = 0
    fun visit(node: AccessibilityNodeInfo, depth: Int) {
        check(++count <= 4096) { "Accessibility tree exceeded its bound" }
        inspect(node)
        if (depth >= 24) return
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { visit(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
        }
    }
    try { visit(root, 0) } finally { @Suppress("DEPRECATION") root.recycle() }
}
