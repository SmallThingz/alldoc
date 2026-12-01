package app.smallthingz.alldoc.ui

import android.content.Context
import android.text.Selection
import android.text.Spannable
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.unit.Density
import smallthingz.ui.unit.sp
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontWeight
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.dsl.child
import smallthingz.ui.dsl.nativeView
import kotlin.math.roundToInt

/** The row owns ordinary Views; note text is selectable without a second text layout tree. */
internal class NativeReaderNoteView(context: Context) : LinearLayout(context) {
    private var binding: Any? = null
    private var pageOwner: Long? = null
    private var pageTarget: Int? = null
    private var pagePalette: ControlPalette? = null
    private val label = NativeText(context, nativeSystemControlPalette(context),
        NativeTextStyle(12f, 16f, 500, letterSpacingSp = .5f)).apply { includeFontPadding = false }
    private val body = nativeView(context, ::NoteTextView) { includeFontPadding = false }
    private val pageAction = readerAction(context, "", nativeSystemControlPalette(context)) {}
    private val divider = nativeView(context, ::View) { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    init {
        orientation = VERTICAL
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        child(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        child(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        child(pageAction, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        child(divider, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(6) })
    }

    fun bind(
        metadata: String, text: String, targetPage: Int?, active: Boolean, inputAllowed: () -> Boolean,
        onPage: (Int) -> Unit, textColor: Int, labelColor: Int, actionColor: Int, dividerColor: Int,
        documentId: Long? = null, dividerPalette: ControlPalette = nativeSystemControlPalette(context),
    ) {
        if (pageOwner != documentId || pageTarget != targetPage) pageAction.cancelInput()
        pageOwner = documentId
        pageTarget = targetPage
        val token = Any()
        binding = token
        label.visibility = if (metadata.isEmpty()) GONE else VISIBLE
        if (label.text.toString() != metadata) label.text = metadata
        label.applyPalette(dividerPalette)
        label.setTextColor(labelColor)
        val gap = if (metadata.isEmpty()) 0 else dp(6)
        (body.layoutParams as LayoutParams).let { params ->
            if (params.topMargin != gap) { params.topMargin = gap; body.layoutParams = params }
        }
        body.bind(text, active, inputAllowed)
        body.setTextColor(textColor)
        pageAction.visibility = if (targetPage == null) GONE else VISIBLE
        val pageLabel = targetPage?.let { "Page ${it + 1}" }.orEmpty()
        val density = Density(context)
        // Keep size and leading in SP; shared Density owns nonlinear scaling.
        val typography = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        pageAction.bindTypography(typography, density, readerFontResolver(context))
        pageAction.bind(pageLabel, active, android.graphics.Color.TRANSPARENT, if (active) actionColor else labelColor, onClick = {
            if (binding === token && isAttachedToWindow && started() && active && inputAllowed() && targetPage != null) onPage(targetPage)
        })
        // Keep the fresh callback above; refresh shared paint policy only when it changes.
        if (pagePalette != dividerPalette) {
            AllDocAppearance.bindButton(pageAction, dividerPalette, pageLabel, active,
                android.graphics.Color.TRANSPARENT, if (active) actionColor else labelColor)
            pagePalette = dividerPalette
        }
        val background = divider.background as? NoiseDrawable
        if (background == null) divider.background = AllDocAppearance.foregroundDrawable(dividerColor, dividerPalette)
        else AllDocAppearance.bindForegroundBackground(background, dividerPalette, dividerColor)
    }

    fun release() {
        binding = null
        pageOwner = null
        pageTarget = null
        pageAction.bind("", false, 0, 0, onClick = {})
        body.bind("", false) { false }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
    private fun started() = findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true

    private class NoteTextView(context: Context) : NativeText(context, nativeSystemControlPalette(context),
        NativeTextStyle(14f, 20f, letterSpacingSp = .25f)) {
        private var inputAllowed: () -> Boolean = { false }
        private var selectionMode: ActionMode? = null
        private var content = ""

        init {
            setTextIsSelectable(true)
            customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    if (!canInput()) return false
                    selectionMode = mode
                    return true
                }
                override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                    if (!canInput()) { mode.finish(); return false }
                    for (index in menu.size() - 1 downTo 0) {
                        val id = menu.getItem(index).itemId
                        if (id != android.R.id.copy && id != android.R.id.selectAll) menu.removeItem(id)
                    }
                    return true
                }
                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = !canInput()
                override fun onDestroyActionMode(mode: ActionMode) { if (selectionMode === mode) selectionMode = null }
            }
        }

        fun bind(value: String, active: Boolean, allowed: () -> Boolean) {
            inputAllowed = allowed
            if (!active || content != value) clearSelection()
            if (content != value) { content = value; text = value }
            isEnabled = active
            isFocusable = active
            isFocusableInTouchMode = active
            isLongClickable = active
        }

        private fun canInput() = isEnabled && isAttachedToWindow &&
            findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true && inputAllowed()
        private fun clearSelection() {
            selectionMode?.finish()
            (text as? Spannable)?.let(Selection::removeSelection)
            clearFocus()
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = canInput() && super.dispatchTouchEvent(event)
        override fun onTextContextMenuItem(id: Int): Boolean = canInput() && super.onTextContextMenuItem(id)
        override fun onDetachedFromWindow() { clearSelection(); super.onDetachedFromWindow() }
    }
}
