package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSegmentedChoice

@RunWith(AndroidJUnit4::class)
class NativeReaderJumpInputTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun field(dialog: ComponentDialog) = descendants(requireNotNull(dialog.window).decorView)
        .filterIsInstance<EditText>().single { it.contentDescription == "Page number" }
    private fun action(dialog: ComponentDialog, label: String) = descendants(requireNotNull(dialog.window).decorView)
        .filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == label }
    private fun choices(dialog: ComponentDialog) = descendants(requireNotNull(dialog.window).decorView)
        .filterIsInstance<NativeSegmentedChoice>().single()

    private fun assertCompleteAction(button: NativeMaterialButtonView, container: ViewGroup) {
        val minimum = (48 * button.resources.displayMetrics.density + .5f).toInt()
        assertTrue(button.width >= minimum && button.height >= minimum)
        assertTrue(button.left >= container.paddingLeft && button.right <= container.width - container.paddingRight)
        assertTrue(button.top >= container.paddingTop && button.bottom <= container.height - container.paddingBottom)
        val bounds = Rect()
        assertTrue(button.getGlobalVisibleRect(bounds))
        assertEquals(button.width, bounds.width()); assertEquals(button.height, bounds.height())
        val paragraph = button.label
        val labelWidth = paragraph.width - paragraph.paddingLeft - paragraph.paddingRight
        val labelHeight = paragraph.height - paragraph.paddingTop - paragraph.paddingBottom
        assertTrue("The complete paragraph fits without clipping or ellipsis", paragraph.maxIntrinsicTextWidth() <= labelWidth)
        assertTrue(paragraph.intrinsicTextHeight(labelWidth) <= labelHeight)
        val visibleLabel = Rect()
        assertTrue(paragraph.getGlobalVisibleRect(visibleLabel))
        assertEquals(paragraph.width, visibleLabel.width())
        assertEquals(paragraph.height, visibleLabel.height())
    }

    private fun assertValidation(dialog: ComponentDialog, message: String) {
        val node = field(dialog).createAccessibilityNodeInfo()
        try { assertEquals(message, node.error?.toString()) }
        finally { @Suppress("DEPRECATION") node.recycle() }
        assertTrue(descendants(requireNotNull(dialog.window).decorView).filterIsInstance<TextView>()
            .any { it.isShown && it.text.toString() == message })
    }

    @Test fun cancelledJumpRejectsRetainedImeAndButtonWhileReopenedDialogWorks() {
        val pages = mutableListOf<Int>()
        val views = mutableListOf<Boolean>()
        val callbacks = NativeDocumentChromeCallbacks(
            allowed = { true }, home = {}, info = {}, share = {}, export = {}, cancelWork = {},
            openSearch = {}, query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {},
            contents = {}, notes = {}, appearance = {}, pageView = { _, horizontal -> views.add(horizontal) }, textView = {},
            jump = { _, page -> pages.add(page) }, sheet = { _, _ -> },
        )
        val state = NativeDocumentChromeState(
            identity = 1, active = true, title = "Document", loading = false, hasDocument = true,
            searching = false, query = "", searchCount = "", searchCanStep = false,
            searchUnavailable = false, searchTextFallback = false, searchRetry = false,
            canSearch = true, canShare = true, canExport = true, canContents = true,
            canNotes = true, notesVisible = false, textMode = false, horizontal = false,
            textAvailable = true, presentationAvailable = true, continuous = false,
            page = 0, pageCount = 9, sheets = emptyList(), selectedSheet = 0, working = null,
            palette = NativeReaderPalette(false, -1, -1, -1, -16777216, -16777216, -16777216),
        )
        launchReaderTestActivity().use { scenario ->
            var chrome: NativeDocumentChrome? = null
            lateinit var oldField: EditText
            lateinit var oldGo: View
            lateinit var displacedField: EditText
            fun dialog(): ComponentDialog = requireNotNull(requireNotNull(chrome).currentDialog)
            fun panel(): ViewGroup = requireNotNull(requireNotNull(chrome).currentDialogContent)
            fun actions(): ViewGroup = descendants(panel()).filterIsInstance<NativeChoiceFlow>().single()
            try {
                scenario.onActivity { activity ->
                    val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                        fontScale = 2f
                        densityDpi = 160
                    })
                    val context = object : ContextWrapper(activity) {
                        override fun getResources(): Resources = scaled.resources
                    }
                    val current = NativeDocumentChrome(context, callbacks).also { chrome = it }
                    activity.setContentView(current)
                    current.bind(state)
                    val jump = descendants(current).first { it.contentDescription == "Jump to page" }
                    current.toggleFromDocumentTap(1)
                    jump.performClick()
                    assertNull("Hidden controls reject retained click actions", current.currentDialog)
                    current.toggleFromDocumentTap(1)
                    jump.performClick()
                    val accepted = dialog()
                    field(accepted).setText("3")
                    field(accepted).onEditorAction(EditorInfo.IME_ACTION_GO)
                    assertEquals(listOf(2), pages)
                    jump.performClick()
                    val first = dialog()
                    oldField = field(first)
                    oldGo = action(first, "Go")
                    oldField.setText("3")
                    oldField.requestFocus()
                    first.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
                    first.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
                    assertFalse("Escape dismisses the focused dialog", first.isShowing)
                    oldField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    oldGo.performClick()
                    assertEquals("Dismissed dialog must reject queued actions", listOf(2), pages)
                    jump.performClick()
                    val cancelled = dialog()
                    val cancelledField = field(cancelled)
                    cancelledField.setText("4")
                    action(cancelled, "Cancel").performClick()
                    cancelledField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    assertEquals("Cancel must reject queued IME input", listOf(2), pages)
                    jump.performClick()
                    val next = dialog()
                    val newField = field(next)
                    newField.setText("0")
                    newField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    assertEquals("Zero cannot navigate", listOf(2), pages)
                    assertValidation(next, "Enter a page from 1 to 9")
                    assertTrue("Invalid input keeps the native dialog open for correction", next.isShowing)
                    newField.setText("10")
                    newField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    assertEquals("Out-of-range input cannot navigate", listOf(2), pages)
                    assertValidation(next, "Enter a page from 1 to 9")
                    assertTrue(next.isShowing)
                    newField.setText("5")
                    newField.setSelection(1)
                    current.bind(state.copy(pageCount = 4))
                    assertTrue(action(next, "Go").performClick())
                    assertEquals("A removed page cannot navigate", listOf(2), pages)
                    assertSame(next, current.currentDialog)
                    assertTrue(next.isShowing)
                    assertSame(newField, field(next))
                    assertEquals("5", newField.text.toString())
                    assertEquals(1, newField.selectionStart)
                    assertEquals(1, newField.selectionEnd)
                    assertValidation(next, "Enter a page from 1 to 4")
                    oldField.setText("8")
                    val saved = Bundle().also(current::saveState)
                    assertEquals("A retired editor must not replace the current jump draft", "5", saved.getString("readerChromeJumpDraft"))
                    displacedField = newField
                    current.dispose()
                    chrome = NativeDocumentChrome(context, callbacks, saved).also {
                        activity.setContentView(it)
                        it.bind(state)
                    }
                }
                // Restoring the saved dialog is posted by native chrome; allow that real callback to run.
                val explicit = InstrumentationRegistry.getArguments().getString("alldocDeadlineElapsedMs")?.let {
                    requireNotNull(it.toLongOrNull()) { "alldocDeadlineElapsedMs must be an elapsed-time deadline" }
                }
                val restoreDeadline = minOf(SystemClock.elapsedRealtime() + 5_000L, explicit ?: Long.MAX_VALUE)
                while (true) {
                    assertTrue("Restored jump dialog did not appear", SystemClock.elapsedRealtime() < restoreDeadline)
                    var restored = false
                    scenario.onActivity {
                        val shown = chrome?.currentDialog
                        if (shown?.isShowing == true) {
                            val flow = actions()
                            restored = flow.width > 0 && !flow.isLayoutRequested
                        }
                    }
                    assertTrue("Restored jump dialog missed its condition deadline", SystemClock.elapsedRealtime() < restoreDeadline)
                    if (restored) break
                    SystemClock.sleep(20)
                }
                lateinit var retainedEditor: EditText
                lateinit var retainedEditable: android.text.Editable
                lateinit var retainedCancel: NativeMaterialButtonView
                lateinit var retainedGo: NativeMaterialButtonView
                lateinit var retainedActions: ViewGroup
                var narrowWidth = 0
                var requiredActionsWidth = 0
                scenario.onActivity {
                    val restored = dialog()
                    retainedEditor = field(restored)
                    retainedEditor.setSelection(0, 1)
                    retainedEditor.requestFocus()
                    retainedEditable = retainedEditor.text
                    retainedCancel = action(restored, "Cancel")
                    retainedGo = action(restored, "Go")
                    retainedActions = actions()
                    val scroller = descendants(panel()).filterIsInstance<ScrollView>().single()
                    assertTrue(descendants(scroller).any { it === retainedEditor })
                    assertFalse(descendants(scroller).any { it === retainedActions })
                    val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    listOf(retainedCancel, retainedGo).forEach { it.measure(free, free) }
                    val individualWidth = maxOf(retainedCancel.measuredWidth, retainedGo.measuredWidth)
                    // The real action labels determine the constraint; no production width cap is introduced.
                    requiredActionsWidth = individualWidth + retainedActions.paddingLeft + retainedActions.paddingRight
                    val content = panel()
                    val insetsHost = content.parent as View
                    val margins = (32 * content.resources.displayMetrics.density + .5f).toInt()
                    narrowWidth = requiredActionsWidth + content.width - retainedActions.width + margins +
                        insetsHost.paddingLeft + insetsHost.paddingRight
                }
                for (direction in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    val reflowDeadline = minOf(SystemClock.elapsedRealtime() + 5_000L, explicit ?: Long.MAX_VALUE)
                    scenario.onActivity {
                        panel().layoutDirection = direction
                        retainedActions.requestLayout()
                        requireNotNull(dialog().window).setLayout(narrowWidth, ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                    while (true) {
                        assertTrue("Constrained jump actions did not settle", SystemClock.elapsedRealtime() < reflowDeadline)
                        var settled = false
                        scenario.onActivity {
                            settled = retainedActions.isAttachedToWindow && !retainedActions.isLayoutRequested &&
                                !retainedCancel.isLayoutRequested && !retainedGo.isLayoutRequested &&
                                retainedActions.layoutDirection == direction && retainedActions.width == requiredActionsWidth
                        }
                        assertTrue("Constrained jump actions missed their deadline", SystemClock.elapsedRealtime() < reflowDeadline)
                        if (settled) break
                        SystemClock.sleep(20)
                    }
                    scenario.onActivity {
                        assertSame(retainedActions, actions())
                        assertSame(retainedEditor, field(dialog()))
                        assertSame(retainedEditable, field(dialog()).text)
                        assertEquals(0, retainedEditor.selectionStart); assertEquals(1, retainedEditor.selectionEnd)
                        assertTrue(retainedEditor.hasFocus())
                        assertSame(retainedCancel, action(dialog(), "Cancel")); assertSame(retainedGo, action(dialog(), "Go"))
                        assertTrue("Go remains above Cancel in the constrained stack", retainedGo.bottom <= retainedCancel.top)
                        for (button in listOf(retainedCancel, retainedGo)) {
                            assertCompleteAction(button, retainedActions)
                            if (direction == View.LAYOUT_DIRECTION_RTL) assertEquals(retainedActions.paddingLeft, button.left)
                            else assertEquals(retainedActions.width - retainedActions.paddingRight, button.right)
                        }
                    }
                }
                scenario.onActivity {
                    val restored = dialog()
                    val restoredField = field(restored)
                    assertEquals("Recreation preserves the current draft", "5", restoredField.text.toString())
                    displacedField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    oldGo.performClick()
                    assertEquals("Recreated chrome rejects old dialog actions", listOf(2), pages)
                    assertTrue("The fully visible Go action still owns the current jump",
                        retainedGo.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertFalse(restored.isShowing)
                    assertEquals(listOf(2, 4), pages)
                    oldField.onEditorAction(EditorInfo.IME_ACTION_GO)
                    assertEquals("Old field cannot affect a reopened dialog", listOf(2, 4), pages)
                    val choice = descendants(requireNotNull(chrome)).first { it.contentDescription == "Reading view" }
                    choice.performClick()
                    val selectedDialog = dialog()
                    val normal = requireNotNull(choices(selectedDialog).choiceView("0"))
                    assertEquals("Normal view", normal.contentDescription)
                    normal.performClick()
                    assertFalse("Choosing the selected view dismisses its native sheet", selectedDialog.isShowing)
                    assertTrue("An unchanged reading view does not dispatch a mode change", views.isEmpty())
                    choice.performClick()
                    val viewDialog = dialog()
                    normal.performClick()
                    assertTrue("Retired choice cannot dismiss a newer dialog", viewDialog.isShowing)
                    assertTrue(views.isEmpty())
                    val present = requireNotNull(choices(viewDialog).choiceView("1"))
                    assertEquals("Present view", present.contentDescription)
                    present.performClick()
                    assertEquals("Open choice accepts selection", listOf(true), views)
                    assertFalse(viewDialog.isShowing)
                    present.performClick()
                    assertEquals("Dismissed view choices reject retained activation", listOf(true), views)
                }
            } finally { scenario.onActivity { chrome?.dispose() } }
        }
    }
}
