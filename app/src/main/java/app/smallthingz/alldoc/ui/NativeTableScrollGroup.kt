package app.smallthingz.alldoc.ui

import android.widget.HorizontalScrollView
import androidx.core.view.doOnPreDraw
import java.lang.ref.WeakReference

/** Shares a horizontal position among mounted fragments of one authored table. */
internal class NativeTableScrollGroup(initialOffset: Int = 0, private val onOffset: (HorizontalScrollView, Int) -> Unit) {
    private val views = mutableListOf<WeakReference<HorizontalScrollView>>()
    private var offset = initialOffset.coerceAtLeast(0)
    private var applying = false
    private var contentWidth = 0

    fun attach(view: HorizontalScrollView) {
        detach(view)
        views.add(WeakReference(view))
        updateWidth(view)
        view.setOnScrollChangeListener { _, x, _, _, _ ->
            // Framework layout clamps and RTL initialization are not a reader pan. A real
            // scroll between requestLayout and layout still wins and updates the retained offset.
            if (!applying && !view.isInLayout) {
                offset = x.coerceAtLeast(0)
                sync(view)
                onOffset(view, offset)
            }
        }
        view.doOnPreDraw { if (views.any { it.get() === view }) apply(view) }
    }

    fun detach(view: HorizontalScrollView) {
        view.setOnScrollChangeListener(null)
        views.removeAll { it.get() == null || it.get() === view }
    }

    fun restore(value: Int) {
        offset = value.coerceAtLeast(0)
        sync(null)
    }

    fun currentOffset(): Int = offset

    fun expandWidth(width: Int) {
        val wanted = width.coerceIn(0, 8192)
        if (wanted <= contentWidth) return
        contentWidth = wanted
        views.forEach { reference -> reference.get()?.let { view ->
            updateWidth(view)
            view.doOnPreDraw { if (views.any { it.get() === view }) apply(view) }
        } }
    }

    private fun updateWidth(view: HorizontalScrollView) {
        val child = view.getChildAt(0) ?: return
        if (child.layoutParams.width != contentWidth && contentWidth > 0) {
            child.layoutParams = child.layoutParams.apply { width = contentWidth }
        }
    }

    fun isMounted(): Boolean {
        views.removeAll { it.get() == null }
        return views.isNotEmpty()
    }

    fun clear() {
        views.forEach { it.get()?.setOnScrollChangeListener(null) }
        views.clear()
    }

    private fun sync(except: HorizontalScrollView?) {
        views.removeAll { it.get() == null }
        views.forEach { it.get()?.let { view -> if (view !== except) apply(view) } }
    }

    private fun apply(view: HorizontalScrollView) {
        applying = true
        try { view.scrollTo(offset, 0) } finally { applying = false }
    }
}
