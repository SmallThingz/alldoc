package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeSegmentedChoice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderViewChoicesTest {
    @get:org.junit.Rule val deadline = ReaderNativePortDeadline()

    private fun state(text: Boolean, present: Boolean, continuous: Boolean = false,
        textMode: Boolean = false, horizontal: Boolean = false) = NativeDocumentChromeState(
        identity = 1, active = true, title = "Document", loading = false, hasDocument = true,
        searching = false, query = "", searchCount = "", searchCanStep = false,
        searchUnavailable = false, searchTextFallback = false, searchRetry = false,
        canSearch = true, canShare = true, canExport = true, canContents = true,
        canNotes = true, notesVisible = false, textMode = textMode, horizontal = horizontal,
        textAvailable = text, presentationAvailable = present, continuous = continuous,
        page = 0, pageCount = 3, sheets = emptyList(), selectedSheet = 0, working = null,
        palette = NativeReaderPalette(false, -1, -1, -1, -16777216, -16777216, -16777216))

    @Test fun continuousViewTogglesOnlyAvailableTextAndKeepsActionIdentity() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                var selected = -1
                val chrome = NativeDocumentChrome(activity, callbacks { selected = it })
                try {
                    activity.setContentView(chrome)
                    chrome.bind(state(text = true, present = false, continuous = true))
                    val mode = requireNotNull(nativeTestViews(chrome).firstOrNull { it.contentDescription == "Reading view" })
                    assertTrue(mode.performClick())
                    assertEquals("Text keeps its existing action identity", 2, selected)
                    assertNull("Continuous content does not open a redundant chooser", chrome.currentDialog)
                    chrome.bind(state(text = true, present = false, continuous = true, textMode = true))
                    assertTrue(mode.performClick())
                    assertEquals(0, selected)
                    chrome.bind(state(text = false, present = false, continuous = true))
                    selected = -1
                    mode.performClick()
                    assertEquals("Unavailable text cannot be selected", -1, selected)
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun unavailableTextIsOmittedAndAvailableModesKeepTheirActions() {
        launchReaderTestActivity().use { scenario ->
            var selected = 0
            var callbackCount = 0
            var chrome: NativeDocumentChrome? = null
            fun panel(): View = requireNotNull(chrome?.currentDialog as? NativeActionSheet).contentView
            fun choices(): List<NativeChip> = nativeTestViews(panel())
                .filterIsInstance<NativeChip>().filter { it.isShown }.toList()
            fun group(): NativeSegmentedChoice = nativeTestViews(panel())
                .filterIsInstance<NativeSegmentedChoice>().single()
            fun open() {
                scenario.onActivity { assertTrue(requireNotNull(nativeTestViews(requireNotNull(chrome)).firstOrNull {
                    it.contentDescription == "Reading view"
                }).performClick()) }
                await(scenario) {
                    chrome?.currentDialog?.isShowing == true && !group().isLayoutRequested &&
                        choices().isNotEmpty() && choices().all { it.layout != null && nativeTestBounds(it) != null }
                }
            }
            fun choose(label: String) {
                scenario.onActivity { assertTrue(choices().single { it.text.toString() == label }.performClick()) }
                await(scenario) { chrome?.currentDialog == null }
            }
            try {
                scenario.onActivity { activity ->
                    chrome = NativeDocumentChrome(activity, callbacks { selected = it; callbackCount++ }).also {
                        activity.setContentView(it)
                        it.bind(state(text = false, present = true))
                    }
                }
                open()
                scenario.onActivity {
                    val available = choices()
                    assertEquals(listOf("Normal", "Present"), available.map { it.text.toString() })
                    assertEquals("0", group().selectedId)
                    assertTrue(available[0].isChecked && available[0].isSelected)
                    assertFalse(available[1].isChecked || available[1].isSelected)
                    assertEquals("android.widget.RadioButton", available[0].accessibilityClassName.toString())
                }
                choose("Normal")
                assertEquals("Re-selecting the current view dismisses without a model mutation", 0, callbackCount)
                assertEquals(0, selected)
                open(); choose("Present")
                assertEquals(1, selected)
                scenario.onActivity { requireNotNull(chrome).bind(state(text = false, present = true, horizontal = true)) }
                open(); choose("Normal")
                assertEquals(0, selected)
                scenario.onActivity { requireNotNull(chrome).bind(state(text = true, present = true)) }
                open()
                scenario.onActivity { assertEquals(listOf("Normal", "Present", "Text"), choices().map { it.text.toString() }) }
                choose("Text")
                assertEquals(2, selected)
                scenario.onActivity { requireNotNull(chrome).bind(state(text = true, present = true, textMode = true)) }
                open(); choose("Present")
                assertEquals(1, selected)
                scenario.onActivity { requireNotNull(chrome).bind(state(text = false, present = true, horizontal = true)) }
                open()
                scenario.onActivity {
                    val available = choices()
                    assertEquals(listOf("Normal", "Present"), available.map { it.text.toString() })
                    assertEquals("1", group().selectedId)
                    assertTrue(available[1].isChecked && available[1].isSelected)
                    assertFalse(available[0].isChecked || available[0].isSelected)
                }
                choose("Normal")
                assertEquals(0, selected)
                scenario.onActivity { requireNotNull(chrome).bind(state(text = true, present = false)) }
                open()
                scenario.onActivity {
                    val available = choices()
                    assertEquals(listOf("Normal", "Text"), available.map { it.text.toString() })
                    assertNull("Unavailable Present has no retained choice", group().choiceView("1"))
                    val normal = requireNotNull(nativeTestBounds(available[0]))
                    val text = requireNotNull(nativeTestBounds(available[1]))
                    assertEquals("Available choices share a compact row", normal.top, text.top, 0f)
                    assertTrue(normal.right <= text.left)
                    assertTrue("Omitting Present leaves no empty column", text.left - normal.right < normal.width())
                }
                choose("Text")
                assertEquals(2, selected)
            } finally { scenario.onActivity { chrome?.dispose() } }
        }
    }

    @Test fun choiceFlowKeepsCompactRowsAndWrapsAtLargeFont() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val configuration = Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val scaled = activity.createConfigurationContext(configuration)
                val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                val density = context.resources.displayMetrics.density
                fun dp(value: Int) = (value * density + .5f).toInt()
                var selected = -1
                val chrome = NativeDocumentChrome(context, callbacks { selected = it })
                try {
                    activity.setContentView(chrome)
                    chrome.bind(state(text = true, present = false))
                    assertTrue(nativeTestViews(chrome).single { it.contentDescription == "Reading view" }.performClick())
                    // Exercise the shared group actually configured by production Chrome, including
                    // its icon-above style, minimum widths and filled wrapping behavior.
                    val flow = nativeTestViews(requireNotNull(chrome.currentDialog as? NativeActionSheet).contentView)
                        .filterIsInstance<NativeSegmentedChoice>().single()
                    val normal = requireNotNull(flow.choiceView("0"))
                    val text = requireNotNull(flow.choiceView("2"))
                    assertNull(flow.choiceView("1"))
                    fun layout(width: Int) {
                        flow.measure(View.MeasureSpec.makeMeasureSpec(dp(width), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        flow.layout(0, 0, flow.measuredWidth, flow.measuredHeight)
                    }
                    layout(400)
                    assertEquals("Both available choices share a compact row", normal.top, text.top)
                    assertTrue(normal.right <= text.left)
                    assertTrue("Omitting Present leaves no empty column", text.left - normal.right < normal.width)
                    layout(120)
                    assertTrue("Narrow large-font choices wrap without overlap", text.top >= normal.bottom)
                    assertTrue(normal.measuredHeight >= dp(48) && text.measuredHeight >= dp(48))
                    for (choice in listOf(normal, text)) {
                        val measured = requireNotNull(choice.layout)
                        assertTrue("Wrapped labels remain unellipsized", (0 until measured.lineCount).all { measured.getEllipsisCount(it) == 0 })
                        assertTrue("Wrapped choices keep their full label width", (0 until measured.lineCount).all {
                            measured.getLineWidth(it) <= choice.width - choice.compoundPaddingLeft - choice.compoundPaddingRight + 1
                        })
                    }
                    assertEquals("0", flow.selectedId)
                    assertTrue(normal.isChecked && normal.isSelected)
                    assertTrue(text.performClick())
                    assertEquals("The measured production control retains its model action", 2, selected)
                } finally { chrome.dispose() }
            }
        }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, ready: () -> Boolean) {
        val end = deadline.conditionDeadline()
        while (true) {
            deadline.check(end)
            var complete = false
            scenario.onActivity { complete = ready() }
            deadline.check(end)
            if (complete) return
            SystemClock.sleep(20)
        }
    }

    private fun callbacks(select: (Int) -> Unit) = NativeDocumentChromeCallbacks(
        allowed = { true }, home = {}, info = {}, share = {}, export = {}, cancelWork = {},
        openSearch = {}, query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {},
        contents = {}, notes = {}, appearance = {}, pageView = { _, horizontal -> select(if (horizontal) 1 else 0) },
        textView = { select(2) }, jump = { _, _ -> }, sheet = { _, _ -> })
}
