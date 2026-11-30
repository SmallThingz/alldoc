package app.smallthingz.alldoc.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import app.smallthingz.alldoc.state.LibraryFolderPath
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeChoiceSemantics
import smallthingz.ui.components.NativeChoiceStyle
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextRole
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette

/** The path is an observed edge sequence, never a hierarchy parsed from document URIs. */
internal class NativeFolderBreadcrumbs(context: Context) : HorizontalScrollView(context) {
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val labels = ArrayList<TextView>()
    private val separators = ArrayList<NativeText>()
    private var path: LibraryFolderPath? = null
    private var admitted = false
    private var revealCurrent = false
    private var renamedAtEnd: Int? = null
    private var touching = false
    private var navigate: (LibraryFolderPath, Int) -> Unit = { _, _ -> }

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(value: LibraryFolderPath?, active: Boolean, palette: ControlPalette,
        onNavigate: (LibraryFolderPath, Int) -> Unit) {
        val previous = path
        val oldSegments = previous?.segments
        val newSegments = value?.segments
        val changed = previous?.snapshot?.rootUri != value?.snapshot?.rootUri ||
            oldSegments?.size != newSegments?.size ||
            newSegments?.indices?.any { oldSegments?.getOrNull(it)?.uri != newSegments[it].uri } == true
        path = value
        admitted = active
        navigate = onNavigate
        if (changed) {
            labels.filterIsInstance<NativeChip>().forEach { it.close() }
            row.removeAllViews()
            labels.clear()
            separators.clear()
            value?.segments?.forEachIndexed { index, segment ->
                if (index > 0) {
                    val separator = NativeText(context, palette, NativeTextStyle(14f, 20f), NativeTextRole.MUTED).apply {
                        // This is a directional symbol, not bidirectional folder-name content.
                        textDirection = View.TEXT_DIRECTION_LTR
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        setPadding(context.readerDp(2), 0, context.readerDp(2), 0)
                    }
                    separators += separator
                    row.addView(separator, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                }
                val label: TextView = if (index == value.segments.lastIndex) {
                    NativeText(context, palette, NativeTextStyle(14f, 20f, weight = 500)).apply {
                        tag = "folder-current:${segment.uri}"
                        androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                        gravity = Gravity.CENTER_VERTICAL
                        minHeight = context.readerDp(48)
                        setPadding(context.readerDp(12), 0, context.readerDp(12), 0)
                    }
                } else {
                    NativeChip(context, palette, NativeChoiceStyle(outlined = false,
                        horizontalPaddingDp = 12f, textStyle = NativeTextStyle(14f, 20f, weight = 500)),
                        NativeChoiceSemantics.BUTTON).apply {
                        tag = "folder-ancestor:$index:${segment.uri}"
                        setOnClickListener {
                            val current = path
                            if (admitted && isEnabled && isShown && isAttachedToWindow && current != null &&
                                current.segments.getOrNull(index)?.uri == segment.uri && index < current.segments.lastIndex) {
                                navigate(current, index)
                            }
                        }
                    }
                }
                label.maxLines = 1
                label.ellipsize = TextUtils.TruncateAt.END
                label.maxWidth = context.readerDp(240)
                labels += label
                row.addView(label, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
            revealCurrent = value != null
        }
        var relabeled = false
        labels.forEachIndexed { index, label ->
            val segment = requireNotNull(value).segments[index]
            val name = segment.displayName?.takeIf { it.isNotBlank() } ?: segment.uri
            if (label.text.toString() != name) {
                label.text = name
                relabeled = true
            }
            label.tooltipText = name
            label.contentDescription = if (index == value.segments.lastIndex) "Current folder: $name" else "Open folder: $name"
            when (label) {
                is NativeChip -> { label.applyPalette(palette); label.bindButton(name, enabled = active) }
                is NativeText -> label.applyPalette(palette)
            }
        }
        if (changed) renamedAtEnd = null
        else if (relabeled) {
            // Text changes request a layout; the labels still have their old bounds here.
            renamedAtEnd = scrollX.takeIf { isLaidOut && !touching && it == currentEnd() && !ancestorHasFocus() }
        }
        separators.forEach {
            it.applyPalette(palette)
        }
        refreshSeparatorDirection()
    }

    private fun refreshSeparatorDirection() {
        val arrow = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) "\u2039" else "\u203a"
        separators.forEach { if (it.text.toString() != arrow) it.text = arrow }
    }

    private fun currentEnd(): Int? = labels.lastOrNull()?.let { current ->
        val end = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) current.left else current.right - width
        end.coerceIn(0, (row.width - width).coerceAtLeast(0))
    }

    private fun ancestorHasFocus() = row.hasFocus() || labels.any { it !== labels.lastOrNull() && it.isAccessibilityFocused }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            renamedAtEnd = null
        }
        val handled = super.dispatchTouchEvent(event)
        if (!handled || event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) touching = false
        return handled
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // Inherited direction can resolve after a recycled row was bound offscreen.
        refreshSeparatorDirection()
        val previous = renamedAtEnd
        renamedAtEnd = null
        val pinned = previous == scrollX && !ancestorHasFocus()
        super.onLayout(changed, left, top, right, bottom)
        if (!revealCurrent && (!pinned || previous != scrollX || touching || ancestorHasFocus())) return
        revealCurrent = false
        currentEnd()?.let { if (it != scrollX) scrollTo(it, 0) }
    }

    fun release() {
        renamedAtEnd = null
        touching = false
        revealCurrent = false
        admitted = false
        navigate = { _, _ -> }
        path = null
        labels.filterIsInstance<NativeChip>().forEach { it.close() }
        labels.clear()
        separators.clear()
        row.removeAllViews()
    }
}
