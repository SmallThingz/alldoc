package app.smallthingz.alldoc.ui

import android.content.Context
import android.text.InputFilter
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import smallthingz.ui.alldoc.AllDocEditableFields
import smallthingz.ui.alldoc.AllDocFieldLabels
import smallthingz.ui.alldoc.AllDocFieldOutlines
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.controls.ControlPalette

internal const val LIBRARY_QUERY_LIMIT = 128

internal fun librarySearchStyle(palette: ControlPalette) = NativeLabeledTextFieldStyle(
    containerColor = palette.raised, errorColor = palette.accent, minimumEditorWidthDp = 128f,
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
internal fun NativeLabeledTextField.releaseLibraryEditorFocus() {
    if (!editor.hasFocus()) return
    val previous = descendantFocusability
    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    try { editor.clearFocus() }
    finally { descendantFocusability = previous }
}
