package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.scroll.NativeVerticalViewport
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReadingViewLayoutTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun choicesFitLargeTextAndRemainSelectableInShortViewport() {
        launchReaderTestActivity().use { scenario ->
            var chrome: NativeDocumentChrome? = null
            var mode = 0
            lateinit var state: NativeDocumentChromeState
            var viewportWidth = 0
            var viewportHeight = 0
            try {
                scenario.onActivity { activity ->
                    val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 3f })
                    val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                    val palette = NativeReaderTheme.palette(context, app.smallthingz.alldoc.state.AppTheme.LIGHT)
                    state = NativeDocumentChromeState(1, true, "Document", false, true,
                        false, "", "", false, false, false, false,
                        true, true, true, true, false, false, false, false,
                        true, true, false, 0, 3, emptyList(), 0, null, palette)
                    val callbacks = NativeDocumentChromeCallbacks(
                        allowed = { true }, home = {}, info = {}, share = {}, export = {}, cancelWork = {},
                        openSearch = {}, query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {},
                        contents = {}, notes = {}, appearance = {}, pageView = { _, horizontal -> mode = if (horizontal) 1 else 0 },
                        textView = { mode = 2 }, jump = { _, _ -> }, sheet = { _, _ -> },
                    )
                    chrome = NativeDocumentChrome(context, callbacks).also {
                        activity.setContentView(it)
                        it.bind(state)
                    }
                    viewportWidth = context.readerDp(320)
                    viewportHeight = context.readerDp(240)
                }
                for ((index, label) in listOf("Present", "Text", "Normal").withIndex()) {
                    val expected = listOf(1, 2, 0)[index]
                    scenario.onActivity {
                        val owner = requireNotNull(chrome)
                        state = state.copy(textMode = mode == 2, horizontal = mode == 1)
                        owner.bind(state)
                        assertTrue(descendants(owner).first { it.contentDescription == "Reading view" }.performClick())
                        requireNotNull(owner.currentDialog?.window).setLayout(viewportWidth, viewportHeight)
                    }
                    val end = deadline.conditionDeadline()
                    var clicked = false
                    while (!clicked) {
                        deadline.check(end)
                        scenario.onActivity { activity ->
                            val dialog = requireNotNull(chrome?.currentDialog as? NativeActionSheet)
                            val decor = requireNotNull(dialog.window).decorView
                            val group = descendants(dialog.contentView).filterIsInstance<NativeSegmentedChoice>().single()
                            assertEquals("Current view remains selected", mode.toString(), group.selectedId)
                            assertEquals("Only the current view is checked", listOf(mode.toString()),
                                listOf("0", "1", "2").filter { group.choiceView(it)?.isChecked == true })
                            val item = requireNotNull(group.choiceView(expected.toString()))
                            assertEquals(label, item.text.toString())
                            assertEquals("Selected styling matches checked state", item.isChecked, item.isSelected)
                            val scroll = descendants(dialog.contentView).filterIsInstance<NativeVerticalViewport>().single()
                            assertTrue("The choice group remains in the actual sheet viewport", group in descendants(scroll))
                            if (decor.width != viewportWidth || decor.height != viewportHeight || group.isLayoutRequested || item.layout == null)
                                return@onActivity
                            item.requestRectangleOnScreen(Rect(0, 0, item.width, item.height), true)
                            val visible = Rect()
                            if (item.getGlobalVisibleRect(visible) && visible.width() >= item.width - 1 && visible.height() >= item.height - 1) {
                                assertTrue("$label has a 48dp target", item.height >= 48 * activity.resources.displayMetrics.density - 1)
                                val layout = requireNotNull(item.layout)
                                assertTrue("$label must not be ellipsized", (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                                val available = item.width - item.compoundPaddingLeft - item.compoundPaddingRight
                                assertTrue("$label must fit without horizontally hidden glyphs", (0 until layout.lineCount).all { layout.getLineWidth(it) <= available + 1 })
                                clicked = item.performClick()
                            } else if (!scroll.canScrollVertically(1) && !scroll.canScrollVertically(-1)) {
                                fail("$label is clipped without a reachable scroll range")
                            }
                        }
                        deadline.check(end)
                        if (!clicked) SystemClock.sleep(40)
                    }
                    assertEquals("$label keeps its model action", expected, mode)
                    scenario.onActivity { assertNull("Choosing a mode dismisses the native sheet", chrome?.currentDialog) }
                }
            } finally { scenario.onActivity { chrome?.dispose() } }
        }
    }
}
