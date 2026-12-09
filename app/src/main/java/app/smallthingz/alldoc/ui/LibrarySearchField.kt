package app.smallthingz.alldoc.ui

import android.content.Context
import android.text.InputFilter
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import smallthingz.ui.alldoc.AllDocEditableFields
import smallthingz.ui.alldoc.AllDocFieldLabels
import smallthingz.ui.alldoc.AllDocFieldOutlines
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeMaterialButtonStyle
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette

internal const val LIBRARY_QUERY_LIMIT = 128

internal const val LIBRARY_ACTION_DP = 48
internal const val LIBRARY_EDITOR_DP = 128

// Keep room for an immediate keyboard return on wide fields. In a narrow slot
// only an idle, empty field needs the shared widget to measure its wrapped action.
internal fun measureLibraryFind(available: Int, action: Int, minEditor: Int, idle: Boolean) =
    available >= action && (idle || available - action >= minEditor)

internal fun libraryIconAction(context: Context, palette: ControlPalette, name: String, icon: Int,
    action: () -> Unit) = readerAction(context, name, palette, style = NativeMaterialButtonStyle(
        horizontalPaddingDp = 4, minimumWidthDp = LIBRARY_ACTION_DP, minimumHeightDp = LIBRARY_ACTION_DP,
        iconSizeDp = 24, iconGapDp = 0, radiusDp = 12f, showLabel = false), onClick = action).apply {
        contentDescription = name
        tooltipText = name
        setLeadingIcon(requireNotNull(context.getDrawable(icon)).mutate())
    }

internal fun librarySearchLauncher(context: Context, palette: ControlPalette, action: () -> Unit) =
    libraryIconAction(context, palette, "Find documents", app.smallthingz.alldoc.R.drawable.ic_reader_search, action)

internal fun librarySearchStyle(palette: ControlPalette) = NativeLabeledTextFieldStyle(
    containerColor = palette.raised, errorColor = palette.accent, minimumEditorWidthDp = LIBRARY_EDITOR_DP.toFloat(),
    minimumWidthDp = 0f, editorStyle = NativeTextFieldStyle(radiusDp = 16f, horizontalPaddingDp = 8f,
        verticalPaddingDp = 8f, textStyle = NativeTextStyle(16f, 24f)))

internal fun librarySearchField(context: Context, palette: ControlPalette, style: NativeLabeledTextFieldStyle) =
    NativeLabeledTextField(context, palette, "Find documents", style).apply {
        AllDocFieldLabels.enable(this)
        AllDocFieldOutlines.enable(this)
        AllDocEditableFields.enable(editor)
        editor.contentDescription = "Find documents"
        editor.setSingleLine(true)
        editor.imeOptions = EditorInfo.IME_ACTION_SEARCH
        editor.filters += InputFilter.LengthFilter(LIBRARY_QUERY_LIMIT)
    }

/** Don't let synchronous focus fallback reselect the editor we are leaving. */
internal inline fun NativeLabeledTextField.withoutLibraryFocusFallback(change: () -> Unit) {
    val previous = descendantFocusability
    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    try { change() }
    finally { descendantFocusability = previous }
}

internal fun NativeLabeledTextField.releaseLibraryEditorFocus() {
    if (editor.hasFocus()) withoutLibraryFocusFallback { editor.clearFocus() }
}
