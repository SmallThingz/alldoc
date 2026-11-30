package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.os.SystemClock
import android.text.TextUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeMaterialButtonView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class NativeWorksheetChromeTest {
    @get:org.junit.Rule val caseDeadline = ReaderNativePortDeadline()
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (!condition()) {
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }

    @Test fun longSheetLabelsBoundWholeTabsAtLargeFontAndKeepAccessibleNamesAndActions() {
        val labels = listOf(
            "Quarterly revenue analysis for every regional subsidiary and consolidated reporting period",
            "Regional expense reconciliation with detailed adjustments and forecast comparison notes",
        )
        launchReaderTestActivity().use { scenario ->
            var chrome: NativeDocumentChrome? = null
            lateinit var state: NativeDocumentChromeState
            val calls = ArrayList<Pair<Long, Int>>()
            var maximumWidth = 0
            var minimumTarget = 0
            fun tab(label: String): NativeChip = descendants(requireNotNull(chrome))
                .filterIsInstance<NativeChip>().single { it.contentDescription?.toString() == label }
            fun verifyTab(label: String, selected: Boolean) {
                val item = tab(label)
                val layout = requireNotNull(item.layout)
                assertEquals("The fixture must exercise doubled font scale", 2f, item.resources.configuration.fontScale, .001f)
                assertTrue("The entire tab, including padding, stays within 240dp", item.width <= maximumWidth)
                assertTrue("The entire tab keeps a 48dp touch target", item.width >= minimumTarget && item.height >= minimumTarget)
                assertEquals("A long sheet name stays on one line", 1, layout.lineCount)
                assertEquals(TextUtils.TruncateAt.END, item.ellipsize)
                assertTrue("The measured long label must actually ellipsize", layout.getEllipsisCount(0) > 0)
                assertEquals("Visual truncation must not mutate the sheet name", label, item.text.toString())
                assertEquals(label, item.contentDescription?.toString())
                assertEquals(selected, item.isSelected)
                val node = item.createAccessibilityNodeInfo()
                try {
                    assertEquals("The full sheet name remains accessible", label, node.text?.toString())
                    assertEquals(label, node.contentDescription?.toString())
                    assertEquals("android.app.ActionBar\$Tab", node.className?.toString())
                    assertEquals("Accessibility keeps the current sheet state", selected, node.isSelected)
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
            try {
                scenario.onActivity { activity ->
                    val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                    val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                    val palette = NativeReaderTheme.palette(context, app.smallthingz.alldoc.state.AppTheme.LIGHT)
                    state = NativeDocumentChromeState(identity = 1, active = true, title = "Workbook", loading = false,
                        hasDocument = true, searching = false, query = "", searchCount = "", searchCanStep = false,
                        searchUnavailable = false, searchTextFallback = false, searchRetry = false,
                        canSearch = true, canShare = true, canExport = true, canContents = false, canNotes = false,
                        notesVisible = false, textMode = false, horizontal = false, textAvailable = false,
                        presentationAvailable = false, continuous = false, page = 0, pageCount = 1,
                        sheets = labels.mapIndexed { index, label -> NativeDocumentSheet(index, label) },
                        selectedSheet = 0, working = null, palette = palette)
                    val callbacks = NativeDocumentChromeCallbacks(allowed = { true }, home = {}, info = {}, share = {},
                        export = {}, cancelWork = {}, openSearch = {}, query = { _, _ -> }, step = { _, _ -> },
                        closeSearch = {}, searchFallback = {}, contents = {}, notes = {}, appearance = {},
                        pageView = { _, _ -> }, textView = {}, jump = { _, _ -> }, sheet = { identity, sheet ->
                            calls += identity to sheet
                            state = state.copy(selectedSheet = sheet)
                            requireNotNull(chrome).bind(state)
                        })
                    chrome = NativeDocumentChrome(context, callbacks)
                    val root = FrameLayout(activity)
                    root.addView(requireNotNull(chrome), FrameLayout.LayoutParams(context.readerDp(320), context.readerDp(400)))
                    activity.setContentView(root)
                    maximumWidth = context.readerDp(240)
                    minimumTarget = context.readerDp(48)
                    requireNotNull(chrome).bind(state)
                }
                awaitMounted(scenario) {
                    labels.all { label -> tab(label).let { it.isAttachedToWindow && !it.isLayoutRequested && it.width > 0 && it.layout != null } }
                }
                scenario.onActivity {
                    verifyTab(labels[0], selected = true)
                    verifyTab(labels[1], selected = false)
                    assertTrue(tab(labels[0]).performClick())
                    assertTrue("Selecting the current sheet must not restart its viewport", calls.isEmpty())
                }
                awaitMounted(scenario) {
                    val item = tab(labels[1])
                    item.requestRectangleOnScreen(Rect(0, 0, item.width, item.height), true)
                    val visible = Rect()
                    item.getGlobalVisibleRect(visible) && visible.width() >= item.width - 1 && visible.height() >= item.height - 1
                }
                scenario.onActivity {
                    assertTrue(tab(labels[1]).performClick())
                    assertEquals(listOf(1L to 1), calls)
                    assertEquals(1, state.selectedSheet)
                }
                awaitMounted(scenario) { labels.all { tab(it).let { item -> !item.isLayoutRequested && item.layout != null && item.width > 0 } } }
                scenario.onActivity {
                    verifyTab(labels[0], selected = false)
                    verifyTab(labels[1], selected = true)
                    assertTrue(tab(labels[1]).performClick())
                    assertEquals("Reselecting the new current sheet is also suppressed", listOf(1L to 1), calls)
                }
            } finally { scenario.onActivity { chrome?.dispose() } }
        }
    }

    private fun awaitMounted(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val end = caseDeadline.conditionDeadline()
        while (true) {
            caseDeadline.check(end)
            var ready = false
            scenario.onActivity { ready = condition() }
            caseDeadline.check(end)
            if (ready) return
            SystemClock.sleep(20)
        }
    }

    @Test fun sheetTabsFollowChromeVisibilityAndRestoreExternallySelectedSheet() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var state: NativeDocumentChromeState
            var calls = 0
            scenario.onActivity { activity ->
                val palette = NativeReaderTheme.palette(activity, app.smallthingz.alldoc.state.AppTheme.SYSTEM)
                state = NativeDocumentChromeState(identity = 1, active = true, title = "Workbook", loading = false,
                    hasDocument = true, searching = false, query = "", searchCount = "", searchCanStep = false,
                    searchUnavailable = false, searchTextFallback = false, searchRetry = false,
                    canSearch = true, canShare = true, canExport = true, canContents = false, canNotes = false,
                    notesVisible = false, textMode = false, horizontal = false, textAvailable = false,
                    presentationAvailable = false, continuous = false, page = 0, pageCount = 1,
                    sheets = (0 until 12).map { NativeDocumentSheet(it, "Sheet ${it + 1}") },
                    selectedSheet = 0, working = null, palette = palette)
                val callbacks = NativeDocumentChromeCallbacks(allowed = { true }, home = {}, info = {}, share = {},
                    export = {}, cancelWork = {}, openSearch = {}, query = { _, _ -> }, step = { _, _ -> },
                    closeSearch = {}, searchFallback = {}, contents = {}, notes = {}, appearance = {},
                    pageView = { _, _ -> }, textView = {}, jump = { _, _ -> }, sheet = { _, sheet ->
                        calls++
                        state = state.copy(selectedSheet = sheet)
                        chrome.bind(state)
                    })
                chrome = NativeDocumentChrome(activity, callbacks)
                val root = FrameLayout(activity)
                val density = activity.resources.displayMetrics.density
                root.addView(chrome, FrameLayout.LayoutParams((240 * density).toInt(), (320 * density).toInt()))
                activity.setContentView(root)
                val paged = state.copy(sheets = emptyList(), page = 2, pageCount = 5)
                chrome.bind(paged)
                val jump = descendants(chrome).filterIsInstance<NativeMaterialButtonView>()
                    .single { it.contentDescription == "Jump to page" }
                assertEquals("3 / 5", jump.label.getText())

                val onlySheet = state.sheets.first()
                val singleSheet = state.copy(sheets = listOf(onlySheet))
                repeat(2) {
                    chrome.bind(singleSheet)
                    assertTrue("A single sheet has no hidden tab to refresh",
                        descendants(chrome).filterIsInstance<NativeChip>().none { it.contentDescription == onlySheet.name })
                    assertEquals(View.GONE, jump.visibility)
                    assertEquals("Worksheet binds leave the hidden Jump caption alone", "3 / 5", jump.label.getText())
                    assertNull(ViewCompat.getStateDescription(jump))
                }

                chrome.bind(paged.copy(page = 3))
                assertEquals(View.VISIBLE, jump.visibility)
                assertEquals("4 / 5", jump.label.getText())
                assertEquals(activity.getString(R.string.reader_page_position, 4, 5),
                    ViewCompat.getStateDescription(jump)?.toString())
                chrome.bind(state)
            }
            fun tab(label: String): View? = descendants(chrome).firstOrNull { it.contentDescription == label }
            await("Sheet selector did not appear") {
                var visible = false
                scenario.onActivity { visible = tab("Sheet 2")?.isShown == true }
                visible
            }
            lateinit var focused: View
            scenario.onActivity {
                val second = requireNotNull(tab("Sheet 2"))
                assertTrue(second.requestFocusFromTouch())
                assertTrue(second.hasFocus())
                assertTrue(second.performClick())
                assertEquals(1, state.selectedSheet)
                assertEquals(1, calls)
                assertSame("Selecting a sheet must retain its tab instance", second, tab("Sheet 2"))
                assertTrue("Selecting a sheet must retain keyboard focus", second.hasFocus())
                assertTrue(second.isSelected)
                assertFalse(requireNotNull(tab("Sheet 1")).isSelected)
                assertEquals("Selected", androidx.core.view.ViewCompat.getStateDescription(second)?.toString())
                assertEquals("Not selected", androidx.core.view.ViewCompat.getStateDescription(requireNotNull(tab("Sheet 1")))?.toString())
                focused = second
                chrome.toggleFromDocumentTap(1)
                assertFalse("Hidden sheet controls must not be exposed", focused.isShown)
                it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                focused.performClick()
                state = state.copy(selectedSheet = 11)
                chrome.bind(state)
                chrome.toggleFromDocumentTap(1)
            }
            await("Revealed selected sheet is not visible") {
                var visible = false
                scenario.onActivity {
                    val last = tab("Sheet 12")
                    val rect = Rect()
                    visible = last?.isSelected == true && last.isShown && last.getGlobalVisibleRect(rect) && rect.width() > 0 && rect.height() > 0
                }
                visible
            }
            scenario.onActivity {
                assertEquals("Hidden input and restoration cannot change sheets", 1, calls)
                requireNotNull(tab("Sheet 12")).performClick()
                assertEquals("Reselecting the current sheet must not restart its viewport", 1, calls)
            }
            lateinit var tabScroll: HorizontalScrollView
            var suspendedX = 0
            scenario.onActivity {
                tabScroll = requireNotNull(tab("Sheet 12")).parent.parent as HorizontalScrollView
                assertTrue("The selected last sheet requires a scrolled strip", tabScroll.scrollX > 0)
                state = state.copy(active = false, selectedSheet = 0)
                chrome.bind(state)
                suspendedX = tabScroll.scrollX
            }
            SystemClock.sleep(400)
            scenario.onActivity {
                assertEquals("Covered controls must not continue scrolling", suspendedX, tabScroll.scrollX)
                state = state.copy(active = true)
                chrome.bind(state)
            }
            await("The selected sheet did not reveal after resuming") {
                var atStart = false
                scenario.onActivity { atStart = tabScroll.scrollX == 0 }
                atStart
            }
            var manuallyScrolledX = 0
            scenario.onActivity {
                state = state.copy(selectedSheet = 11)
                chrome.bind(state)
            }
            scenario.onActivity {
                val now = SystemClock.uptimeMillis()
                val y = tabScroll.height / 2f
                fun touch(action: Int, x: Float, time: Long) {
                    val event = MotionEvent.obtain(now, time, action, x, y, 0)
                    try { tabScroll.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, tabScroll.width * .8f, now)
                touch(MotionEvent.ACTION_MOVE, tabScroll.width * .3f, now + 80)
                touch(MotionEvent.ACTION_UP, tabScroll.width * .3f, now + 160)
            }
            SystemClock.sleep(400)
            scenario.onActivity {
                tabScroll.fling(0)
                manuallyScrolledX = tabScroll.scrollX
                tabScroll.scrollTo(manuallyScrolledX, tabScroll.scrollY)
                chrome.bind(state)
            }
            SystemClock.sleep(400)
            scenario.onActivity {
                assertEquals("A routine bind must not restart an interrupted reveal", manuallyScrolledX, tabScroll.scrollX)
                val retired = requireNotNull(tab("Sheet 12"))
                val priorCalls = calls
                chrome.bind(state.copy(sheets = state.sheets.take(1), selectedSheet = 0))
                assertNull("Returning to one sheet removes the tab presentation", tab("Sheet 1"))
                assertFalse("The retired tab no longer accepts activation", retired.performClick())
                assertEquals(priorCalls, calls)
                chrome.dispose()
            }
        }
    }
}
