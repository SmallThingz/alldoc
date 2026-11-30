package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.Context
import android.content.ClipboardManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import smallthingz.ui.components.NativeMaterialButtonView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeTextFieldStyle
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.scroll.NativeVerticalViewport
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCatalogRoutesTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun await(message: String, check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        while (!check()) {
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }

    @Test fun licenseSearchAndSelectedDetailSurviveRestoration() {
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeLicensesRoute
            scenario.onActivity { activity ->
                route = NativeLicensesRoute(activity, activity, {})
                activity.setContentView(route.view)
                route.bind(true)
            }
            fun listReady(): Boolean {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().first().let { it.visibility == View.VISIBLE && it.childCount > 0 } }
                return ready
            }
            await("License list did not load", ::listReady)
            scenario.onActivity {
                val search = descendants(route.view).filterIsInstance<EditText>().single()
                search.setText("no-such-license-0f6c32")
                assertTrue(descendants(route.view).filterIsInstance<TextView>().any { it.text == "No matching licenses" })
                search.setText("")
            }
            await("License rows did not return", ::listReady)
            lateinit var saved: Bundle
            scenario.onActivity { activity ->
                val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                assertTrue(list.getChildAt(0).performClick())
                saved = Bundle().also(route::saveState)
                assertNotNull(saved.getString("selected"))
                route.dispose()
                route = NativeLicensesRoute(activity, activity, {})
                activity.setContentView(route.view)
                route.restoreState(saved)
                route.bind(true)
            }
            await("Selected license did not restore", ::listReady)
            scenario.onActivity {
                assertEquals(saved.getString("selected"), Bundle().also(route::saveState).getString("selected"))
                val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                for (index in 0 until list.childCount) {
                    val row = list.getChildAt(index)
                    assertFalse("Legal detail rows must not retain catalog activation", row.isClickable)
                    assertNotEquals(Button::class.java.name, row.createAccessibilityNodeInfo().className.toString())
                }
                val rows = descendants(list).filterIsInstance<TextView>().filter { text ->
                    text.createAccessibilityNodeInfo().actionList.any { it.label == "Start selection here" }
                }.toList()
                assertTrue("Detail must expose at least two selectable rows", rows.size >= 2)
                fun custom(view: TextView, label: String): Boolean {
                    val action = view.createAccessibilityNodeInfo().actionList.first { it.label == label }
                    return view.performAccessibilityAction(action.id, null)
                }
                val clipboard = it.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val oldClip = clipboard.primaryClip
                try {
                    assertTrue(custom(rows[0], "Start selection here"))
                    assertTrue(custom(rows[1], "Extend selection to end of this text"))
                    assertTrue(rows[1].performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                    val copied = requireNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
                    assertTrue(copied.startsWith(rows[0].text.toString()))
                    assertTrue(copied.endsWith(rows[1].text.toString()))
                } finally {
                    if (oldClip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(oldClip)
                }
                assertTrue(route.handleBack())
                assertNull(Bundle().also(route::saveState).getString("selected"))
                route.dispose()
            }
        }
    }

    @Test fun licenseQueryBoundsPasteAndRestoredStateWithoutSplittingUnicode() {
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeLicensesRoute
            scenario.onActivity { activity ->
                route = NativeLicensesRoute(activity, activity, {})
                activity.setContentView(route.view)
                route.bind(true)
                val search = descendants(route.view).filterIsInstance<EditText>().single()
                val prefix = "x".repeat(127)
                val oversized = prefix + "\uD83D\uDE00" + "z".repeat(10_000)
                try {
                    // Exercise the retained editor's ordinary replacement callback, not a
                    // pre-bounded route setter. A scalar crossing the budget is excluded.
                    search.text.replace(0, search.length(), oversized)
                    assertEquals(prefix, search.text.toString())
                    assertEquals(prefix, Bundle().also(route::saveState).getString("query"))

                    val exact = "x".repeat(126) + "\uD83D\uDE00"
                    search.text.replace(0, search.length(), exact)
                    assertEquals(exact, search.text.toString())
                    val saved = Bundle().also(route::saveState)
                    assertEquals(exact, saved.getString("query"))
                    route.dispose()
                    route = NativeLicensesRoute(activity, activity, {})
                    activity.setContentView(route.view)
                    route.restoreState(saved)
                    route.bind(true)
                    assertEquals(exact, descendants(route.view).filterIsInstance<EditText>().single().text.toString())

                    // Pre-cap activity state from an older version is normalized before
                    // it enters the editor, and cannot be emitted oversized again.
                    route.restoreState(Bundle().apply { putString("query", oversized) })
                    val restored = descendants(route.view).filterIsInstance<EditText>().single()
                    assertEquals(prefix, restored.text.toString())
                    assertEquals(prefix, Bundle().also(route::saveState).getString("query"))
                    restored.text.clear()
                    assertEquals("", Bundle().also(route::saveState).getString("query"))
                    assertSame(restored, descendants(route.view).filterIsInstance<EditText>().single())
                } finally {
                    route.dispose()
                }
            }
        }
    }

    @Test fun licenseSearchDecorationPreservesInputThroughFocusClearAndDetailReturn() {
        awaitReaderArtworkTexture()
        val dark = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeLicensesRoute
            lateinit var field: NativeLabeledTextField
            lateinit var search: EditText
            lateinit var back: View
            lateinit var magnifier: ImageView
            lateinit var magnifierArtwork: Drawable
            var iconInk = 0
            var routeBackCalls = 0
            var emptyStartInset = 0
            scenario.onActivity { activity ->
                route = NativeLicensesRoute(activity, activity, { routeBackCalls++ }, appAppearance = { dark })
                activity.setContentView(route.view)
                route.bind(true)
                field = descendants(route.view).filterIsInstance<NativeLabeledTextField>().single()
                search = field.editor
                back = descendants(route.view).single { it.contentDescription == "Back" }
                // A clean shared field supplies the text inset, independent of icon-slot geometry.
                val theme = NativeReaderTheme.palette(activity, dark)
                iconInk = NativeControlStyle(theme).palette.muted
                val plain = NativeLabeledTextField(activity, NativeControlStyle(theme).palette, "Search licenses",
                    NativeLabeledTextFieldStyle(errorColor = theme.error,
                        editorStyle = NativeTextFieldStyle(radiusDp = 16f, minHeightDp = 56f,
                            verticalPaddingDp = 16f,
                            textStyle = NativeTextStyle(16f, 24f, letterSpacingSp = .5f))))
                emptyStartInset = plain.editor.paddingStart
            }
            fun awaitRows(message: String, expectedText: String) = await(message) {
                var ready = false
                scenario.onActivity {
                    val list = descendants(route.view).filterIsInstance<RecyclerView>().single()
                    ready = list.isShown && descendants(list).filterIsInstance<TextView>()
                        .any { it.text.toString().contains(expectedText) }
                }
                ready
            }
            await("Licenses did not load") {
                var ready = false
                scenario.onActivity {
                    val list = descendants(route.view).filterIsInstance<RecyclerView>().single()
                    ready = list.isShown && list.childCount > 0
                }
                ready
            }
            lateinit var queryEditable: Editable
            scenario.onActivity {
                assertTrue("Back must provide an ordinary focus owner", back.requestFocusFromTouch())
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                magnifier = field.leadingHost.getChildAt(0) as ImageView
                magnifierArtwork = requireNotNull(magnifier.drawable)
                assertReaderArtworkGrained(magnifier, R.drawable.ic_reader_search, iconInk, "Idle search magnifier",
                    useColorFilter = true)
                val emptyEditable = search.text
                assertTrue(search.requestFocus())
                assertSame("Decorating focus must retain the editor", search, field.editor)
                assertSame("Decorating focus must retain its Editable", emptyEditable, search.text)
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertEquals(0, field.leadingHost.childCount)
                assertEquals("Hidden leading content must restore the clean field inset", emptyStartInset, search.paddingStart)
                assertTrue("Focused empty search must offer its own Close action",
                    descendants(field).any { it.contentDescription == "Close search" && it.isShown })
                search.setText("GitHub Octicons")
                search.setSelection(5)
                queryEditable = search.text
                assertTrue(back.requestFocus())
                assertSame(queryEditable, search.text)
                assertEquals(5, search.selectionStart)
                assertEquals(5, search.selectionEnd)
                assertEquals("A nonempty query must keep the magnifier absent after blur", View.GONE, field.leadingHost.visibility)
                assertTrue(search.requestFocus())
                assertSame(queryEditable, search.text)
                assertEquals(5, search.selectionStart)
                assertEquals(5, search.selectionEnd)
                assertEquals(emptyStartInset, search.paddingStart)
                assertEquals(View.VISIBLE, field.trailingHost.visibility)
            }
            awaitRows("Octicons result did not load", "GitHub Octicons")
            scenario.onActivity {
                val list = descendants(route.view).filterIsInstance<RecyclerView>().single()
                assertEquals("The exact name must select one catalog entry", 1, list.adapter?.itemCount)
                val result = list.getChildAt(0)
                val chevron = descendants(result).filterIsInstance<ImageView>().single { it.isShown }
                assertReaderArtworkGrained(chevron, R.drawable.ic_reader_arrow_forward_ios, iconInk, "License detail chevron")
                assertTrue(result.performClick())
            }
            awaitRows("Octicons legal detail did not load", "Copyright (c) 2026 GitHub Inc.")
            scenario.onActivity {
                assertFalse("Detail must hide the retained search field", field.isShown)
                assertTrue(route.handleBack())
            }
            awaitRows("Filtered list did not return", "GitHub Octicons")
            lateinit var close: View
            lateinit var clearedEditable: Editable
            scenario.onActivity {
                assertSame(field, descendants(route.view).filterIsInstance<NativeLabeledTextField>().single())
                assertSame(search, field.editor)
                assertSame("Detail return must not replace the query Editable", queryEditable, search.text)
                assertEquals("GitHub Octicons", search.text.toString())
                assertTrue(field.isShown)
                // Back's actual focus destination is not prescribed by this fixture.
                assertTrue(search.requestFocus())
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertEquals(emptyStartInset, search.paddingStart)
                val clear = descendants(field).single { it.contentDescription == "Clear search" }
                assertTrue(clear.requestFocus())
                assertEquals("A query still suppresses the icon when Clear owns focus", View.GONE, field.leadingHost.visibility)
                assertTrue(clear.performClick())
                assertSame(search, field.editor)
                assertEquals("", search.text.toString())
                assertTrue("Clearing from X must return to the retained editor", search.hasFocus())
                close = descendants(field).single { it.contentDescription == "Close search" }
                assertSame("Clear must become Close without replacing the focused-session control", clear, close)
                assertTrue(close.isAttachedToWindow)
                assertEquals(View.VISIBLE, field.trailingHost.visibility)
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertEquals(emptyStartInset, search.paddingStart)
                clearedEditable = search.text
                assertTrue(back.requestFocus())
                assertSame(clearedEditable, search.text)
                assertTrue("Leaving the empty compound field must preserve Back focus", back.hasFocus())
                assertFalse("Empty editor-to-Back departure must retire Close", close.isAttachedToWindow)
                assertEquals(View.GONE, field.trailingHost.visibility)
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                assertSame(magnifier, field.leadingHost.getChildAt(0))
                assertSame(magnifierArtwork, magnifier.drawable)
                assertTrue(search.requestFocus())
                assertSame("Re-entering must reuse the same X", close,
                    descendants(field).single { it.contentDescription == "Close search" })
            }
            fun tabToClose() {
                // Queue through this owned Window's ViewRoot, never a global/default-display injector.
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val decor = activity.window.decorView
                    assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                    assertSame(decor, route.view.rootView)
                    assertTrue(route.view.isAttachedToWindow)
                    assertSame("Only the owned retained editor may originate this Tab", search, decor.findFocus())
                    val downTime = SystemClock.uptimeMillis()
                    fun key(action: Int) = KeyEvent(downTime, SystemClock.uptimeMillis(), action,
                        KeyEvent.KEYCODE_TAB, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                        InputDevice.SOURCE_KEYBOARD)
                    try { activity.window.injectInputEvent(key(KeyEvent.ACTION_DOWN)) }
                    finally { activity.window.injectInputEvent(key(KeyEvent.ACTION_UP)) }
                }
                await("Tab from empty search did not reach Close") {
                    var focused = false
                    scenario.onActivity { focused = close.hasFocus() }
                    focused
                }
            }
            tabToClose()
            scenario.onActivity {
                assertSame(clearedEditable, search.text)
                assertTrue("Editor-to-X traversal must keep Close attached", close.isAttachedToWindow)
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertTrue(back.requestFocus())
                assertTrue("Leaving empty X must preserve the external target", back.hasFocus())
                assertFalse("Empty X-to-Back departure must retire Close", close.isAttachedToWindow)
                assertEquals(View.GONE, field.trailingHost.visibility)
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                assertSame(clearedEditable, search.text)
                assertTrue(search.requestFocus())
                assertSame(close, descendants(field).single { it.contentDescription == "Close search" })
            }
            tabToClose()
            var closeDowns = 0
            var closeUps = 0
            var closeCancels = 0
            var touchModeAtDown = false
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val decor = activity.window.decorView
                    assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                    assertSame(decor, route.view.rootView)
                    assertTrue(route.view.isAttachedToWindow)
                    assertSame("The real tap starts on the currently focused X", close, decor.findFocus())
                    assertFalse("The X tap must begin in keyboard mode", decor.isInTouchMode)
                    assertTrue(close.isShown && close.isEnabled)
                    val visible = Rect()
                    assertTrue(close.getLocalVisibleRect(visible))
                    assertTrue(visible.width() > 0 && visible.height() > 0)
                    val location = IntArray(2)
                    close.getLocationInWindow(location)
                    visible.offset(location[0], location[1])
                    val x = visible.exactCenterX()
                    val y = visible.exactCenterY()
                    // Observe delivery without consuming touch, changing focus, or replacing Click.
                    close.setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> { closeDowns++; touchModeAtDown = view.isInTouchMode }
                            MotionEvent.ACTION_UP -> closeUps++
                            MotionEvent.ACTION_CANCEL -> closeCancels++
                        }
                        false
                    }
                    val downTime = SystemClock.uptimeMillis()
                    fun touch(action: Int) = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                        action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    // Capture the visible X once before DOWN; never retarget after touch-mode focus loss.
                    // This owned Window's ViewRoot owns and recycles the queued events.
                    try { activity.window.injectInputEvent(touch(MotionEvent.ACTION_DOWN)) }
                    finally { activity.window.injectInputEvent(touch(MotionEvent.ACTION_UP)) }
                }
                await("Fixed-coordinate touch Close did not reach X and leave idle Licenses") {
                    var closed = false
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        closed = closeDowns == 1 && closeUps == 1 && closeCancels == 0 && touchModeAtDown &&
                            !close.isAttachedToWindow && !field.hasFocus() && field.isShown &&
                            field.trailingHost.visibility == View.GONE && field.leadingHost.visibility == View.VISIBLE &&
                            field.editor === search && search.text === clearedEditable &&
                            search.text.isEmpty() && routeBackCalls == 0
                    }
                    closed
                }
                scenario.onActivity {
                    assertEquals("X must receive the original DOWN", 1, closeDowns)
                    assertTrue("ViewRoot must enter touch mode before X receives DOWN", touchModeAtDown)
                    assertEquals("X must receive UP at the same fixed location", 1, closeUps)
                    assertEquals("The tap must not be cancelled", 0, closeCancels)
                    assertFalse("Ordinary Close must not fall back inside the retiring field", field.hasFocus())
                    assertFalse(close.isAttachedToWindow)
                    assertEquals(View.GONE, field.trailingHost.visibility)
                    assertEquals(View.VISIBLE, field.leadingHost.visibility)
                    assertEquals("Closing search must not leave Licenses", 0, routeBackCalls)
                    assertSame(search, field.editor)
                    assertSame(clearedEditable, search.text)
                    assertEquals("", search.text.toString())
                    assertTrue(field.isShown)
                }
            } finally {
                scenario.onActivity { close.setOnTouchListener(null) }
            }
            await("Idle search editor did not regain its layout") {
                var laidOut = false
                scenario.onActivity { laidOut = search.layout != null && !search.isLayoutRequested }
                laidOut
            }
            scenario.onActivity {
                // The platform's external recipient is intentionally not prescribed.
                assertTrue(search.isInTouchMode)
                val originalInset = search.paddingStart
                assertTrue(search.requestFocus())
                assertTrue(search.hasFocus())
                assertNotNull("Stock TextView needs its layout during touch focus", search.layout)
                assertEquals(originalInset, search.paddingStart)
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                assertFalse(close.isAttachedToWindow)
            }
            await("Focused editor did not publish its Close action after the touch turn") {
                var ready = false
                scenario.onActivity {
                    ready = search.hasFocus() && field.leadingHost.visibility == View.GONE &&
                        descendants(field).singleOrNull { it.contentDescription == "Close search" } === close
                }
                ready
            }
            tabToClose()
            scenario.onActivity {
                assertSame(clearedEditable, search.text)
                assertEquals("", search.text.toString())
                assertEquals(View.GONE, field.leadingHost.visibility)
                var callbackRan = false
                var externalFocusChosen = false
                val priorFocusListener = close.onFocusChangeListener
                close.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                    priorFocusListener?.onFocusChange(view, focused)
                    if (!focused) {
                        callbackRan = true
                        externalFocusChosen = back.requestFocus()
                    }
                }
                try {
                    assertTrue(close.performClick())
                } finally {
                    close.onFocusChangeListener = priorFocusListener
                }
                assertTrue("Closing X must release its own focus", callbackRan)
                assertTrue("The ordinary callback must choose an external control", externalFocusChosen)
                assertTrue("Search teardown must preserve the newer external focus", back.hasFocus())
                assertEquals("Closing search must not leave Licenses", 0, routeBackCalls)
                assertSame(search, field.editor)
                assertSame("Closing empty search must not replace its Editable", clearedEditable, search.text)
                assertEquals("", search.text.toString())
                assertTrue(field.isShown)
                assertFalse(close.isAttachedToWindow)
                assertEquals(View.GONE, field.trailingHost.visibility)
                assertEquals("Explicit Close restores the decorative icon", View.VISIBLE, field.leadingHost.visibility)
                assertEquals(1, field.leadingHost.childCount)
                assertTrue("Closing must restore the field's ability to admit focus", search.requestFocus())
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertTrue(descendants(field).any { it.contentDescription == "Close search" && it.isShown })
                route.dispose()
            }
        }
    }

    @Test fun licenseLoadFailureOffersRetry() {
        launchReaderTestActivity().use { scenario ->
            val failing = AtomicBoolean(true)
            lateinit var route: NativeLicensesRoute
            scenario.onActivity { activity ->
                val context = object : ContextWrapper(activity) {
                    override fun getAssets(): AssetManager {
                        if (failing.get() && Looper.myLooper() != Looper.getMainLooper()) throw IllegalStateException("fixture unavailable")
                        return super.getAssets()
                    }
                }
                route = NativeLicensesRoute(context, activity, {})
                activity.setContentView(route.view)
                route.bind(true)
            }
            await("Retry action did not appear") {
                var found = false
                scenario.onActivity { found = descendants(route.view).filterIsInstance<NativeMaterialButtonView>().any { it.label.getText() == "Retry" } }
                found
            }
            scenario.onActivity {
                failing.set(false)
                assertTrue(descendants(route.view).filterIsInstance<NativeMaterialButtonView>().first { it.label.getText() == "Retry" }.performClick())
            }
            await("License list did not recover") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().first().let { it.visibility == View.VISIBLE && it.childCount > 0 } }
                ready
            }
            scenario.onActivity { route.dispose() }
        }
    }

    @Test fun largeTextShortCatalogStatusKeepsRetryReachableAndRestoresListInput() {
        launchReaderTestActivity().use { scenario ->
            val failing = AtomicBoolean(true)
            lateinit var route: NativeLicensesRoute
            lateinit var viewport: NativeVerticalViewport
            lateinit var retry: NativeMaterialButtonView
            var naturalRetryHeight = 0
            var density = 1f
            scenario.onActivity { activity ->
                val largeText = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                val context = object : ContextWrapper(largeText) {
                    override fun getAssets(): AssetManager {
                        if (failing.get() && Looper.myLooper() != Looper.getMainLooper()) throw IllegalStateException("fixture unavailable")
                        return super.getAssets()
                    }
                }
                density = context.resources.displayMetrics.density
                route = NativeLicensesRoute(context, activity, {})
                val host = FrameLayout(activity).apply {
                    addView(route.view, FrameLayout.LayoutParams((240 * density).toInt(), (400 * density).toInt()))
                }
                activity.setContentView(host)
                route.bind(true)
            }
            await("Large-text error did not lay out") {
                var ready = false
                scenario.onActivity {
                    val button = descendants(route.view).filterIsInstance<NativeMaterialButtonView>().firstOrNull { it.label.getText() == "Retry" }
                    ready = button != null && button.height > 0 && !route.view.isLayoutRequested
                    if (ready) retry = requireNotNull(button)
                }
                ready
            }
            scenario.onActivity {
                viewport = descendants(route.view).filterIsInstance<NativeVerticalViewport>().single()
                val content = viewport.getChildAt(0) as ViewGroup
                assertFalse("Ordinary-height status must not need scrolling", viewport.canScrollVertically(1))
                val first = content.getChildAt(0)
                val last = content.getChildAt(content.childCount - 1)
                assertTrue("Fitting status stays vertically centered", kotlin.math.abs(first.top - (content.height - last.bottom)) <= 1)
                naturalRetryHeight = retry.height
                assertTrue("Retry keeps a full touch target", naturalRetryHeight >= (48 * density).toInt())
                val overhead = route.view.height - viewport.height
                route.view.layoutParams = route.view.layoutParams.apply { height = overhead + naturalRetryHeight + (8 * density).toInt() }
            }
            await("Short error status did not expose a scroll range") {
                var ready = false
                scenario.onActivity { ready = !route.view.isLayoutRequested && viewport.canScrollVertically(1) }
                ready
            }
            scenario.onActivity {
                assertEquals("Message must not consume Retry's measured height", naturalRetryHeight, retry.height)
                assertEquals("Retry", requireNotNull(retry.createAccessibilityNodeInfo()).contentDescription.toString())
                assertTrue(viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            }
            await("Accessibility scroll did not reveal the full Retry target") {
                var visible = false
                scenario.onActivity {
                    val bounds = Rect()
                    visible = !viewport.state.isScrollInProgress && retry.getLocalVisibleRect(bounds) && bounds.height() == retry.height
                }
                visible
            }
            scenario.onActivity {
                val host = route.view.parent as ViewGroup
                val params = route.view.layoutParams
                host.removeView(route.view)
                assertFalse(viewport.isAttachedToWindow)
                host.addView(route.view, params)
            }
            await("Retained status did not reattach with its complete Retry target") {
                var ready = false
                scenario.onActivity {
                    val bounds = Rect()
                    ready = viewport.isAttachedToWindow && !route.view.isLayoutRequested &&
                        retry.getLocalVisibleRect(bounds) && bounds.height() == retry.height
                }
                ready
            }
            // Dispatch at the actual route root: a bare viewport with no phase binding cannot pass.
            scenario.onActivity {
                val root = route.view as ViewGroup
                val bounds = Rect(0, 0, retry.width, retry.height)
                root.offsetDescendantRectToMyCoords(retry, bounds)
                val start = SystemClock.uptimeMillis()
                fun send(action: Int, y: Float, elapsed: Long) {
                    val event = MotionEvent.obtain(start, start + elapsed, action, bounds.exactCenterX(), y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, bounds.exactCenterY(), 0)
                send(MotionEvent.ACTION_MOVE, bounds.exactCenterY() + 32 * density, 20)
                send(MotionEvent.ACTION_MOVE, bounds.exactCenterY() + 160 * density, 40)
                send(MotionEvent.ACTION_UP, bounds.exactCenterY() + 160 * density, 80)
            }
            await("Dragging on Retry did not scroll back through the shared pointer path") {
                var ready = false
                scenario.onActivity { ready = viewport.state.value == 0 && !viewport.state.isScrollInProgress }
                ready
            }
            scenario.onActivity {
                assertTrue("Drag must not activate Retry or replace its error status", retry.isAttachedToWindow)
                assertTrue(retry.requestFocusFromTouch())
            }
            await("Keyboard focus did not bring the complete Retry target into view") {
                var visible = false
                scenario.onActivity {
                    val bounds = Rect()
                    visible = retry.hasFocus() && retry.getLocalVisibleRect(bounds) && bounds.height() == retry.height
                }
                visible
            }
            scenario.onActivity {
                route.bind(false)
                assertFalse(retry.isEnabled)
                assertFalse(viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                route.bind(true)
                failing.set(false)
                assertTrue(retry.performClick())
            }
            await("Successful Retry did not restore catalog results") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().single().let { it.isShown && it.childCount > 0 } }
                ready
            }
            scenario.onActivity {
                assertFalse("Hidden status wrapper must leave the list input path", viewport.isShown)
                descendants(route.view).filterIsInstance<EditText>().single().setText("no-such-license-0f6c32")
            }
            await("Empty-result status did not settle") {
                var ready = false
                scenario.onActivity { ready = viewport.isShown && !route.view.isLayoutRequested && descendants(viewport).filterIsInstance<TextView>().any { it.text == "No matching licenses" } }
                ready
            }
            scenario.onActivity {
                val message = descendants(viewport).filterIsInstance<TextView>().single()
                assertEquals("No matching licenses", message.createAccessibilityNodeInfo().text.toString())
                assertEquals(message.text.length, message.layout.getLineEnd(message.lineCount - 1))
                assertEquals(0, message.layout.getEllipsisCount(message.lineCount - 1))
                assertTrue("Empty status text retains its full line height", message.height >= message.layout.height)
                descendants(route.view).filterIsInstance<EditText>().single().setText("")
            }
            await("Clearing the empty filter did not restore results") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().single().let { it.isShown && it.childCount > 0 } }
                ready
            }
            scenario.onActivity {
                assertFalse(viewport.isShown)
                val list = descendants(route.view).filterIsInstance<RecyclerView>().single()
                val row = list.getChildAt(0)
                val bounds = Rect()
                assertTrue(row.getLocalVisibleRect(bounds))
                val root = route.view as ViewGroup
                root.offsetDescendantRectToMyCoords(row, bounds)
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                        bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
            }
            await("Hidden status wrapper intercepted the restored list's touch input") {
                var opened = false
                scenario.onActivity { opened = Bundle().also(route::saveState).getString("selected") != null }
                opened
            }
            scenario.onActivity { route.dispose() }
        }
    }

    @Test fun examplesSearchRestoresItsQuery() {
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeExamplesRoute
            scenario.onActivity { activity ->
                route = NativeExamplesRoute(activity, activity, {}, {})
                activity.setContentView(route.view)
                route.bind(true)
            }
            await("Examples did not load") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().first().visibility == View.VISIBLE }
                ready
            }
            scenario.onActivity { activity ->
                val query = "no-such-format-0f6c32"
                descendants(route.view).filterIsInstance<EditText>().single().setText(query)
                assertTrue(descendants(route.view).filterIsInstance<TextView>().any { it.text == "No matches" })
                val saved = Bundle().also(route::saveState)
                route.dispose()
                route = NativeExamplesRoute(activity, activity, {}, {})
                activity.setContentView(route.view)
                route.restoreState(saved)
                route.bind(true)
                assertEquals(query, descendants(route.view).filterIsInstance<EditText>().single().text.toString())
            }
            await("Restored examples search did not settle") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<TextView>().any { it.text == "No matches" } }
                ready
            }
            scenario.onActivity { route.dispose() }
        }
    }

    @Test fun changingAndClearingFilterReturnsExamplesToFirstResults() {
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeExamplesRoute
            lateinit var field: NativeLabeledTextField
            lateinit var search: EditText
            lateinit var back: View
            var backCalls = 0
            var openCalls = 0
            scenario.onActivity { activity ->
                route = NativeExamplesRoute(activity, activity, { backCalls++ }, { openCalls++ })
                activity.setContentView(route.view)
                route.bind(true)
                field = descendants(route.view).filterIsInstance<NativeLabeledTextField>().single()
                search = field.editor
                back = descendants(route.view).single { it.contentDescription == "Back" }
            }
            await("Examples did not load") {
                var ready = false
                scenario.onActivity { ready = descendants(route.view).filterIsInstance<RecyclerView>().first().let { it.visibility == View.VISIBLE && (it.adapter?.itemCount ?: 0) > 3 } }
                ready
            }
            scenario.onActivity {
                assertTrue(back.requestFocusFromTouch())
                assertTrue(search.requestFocus())
                assertEquals("", search.text.toString())
                assertEquals("Focused empty Examples search hides its magnifier", View.GONE, field.leadingHost.visibility)
                assertTrue(descendants(field).any { it.contentDescription == "Close search" && it.isShown })
                val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                list.scrollToPosition(requireNotNull(list.adapter).itemCount - 1)
            }
            await("Examples did not scroll") {
                var scrolled = false
                scenario.onActivity {
                    val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                    scrolled = (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() > 0
                }
                scrolled
            }
            scenario.onActivity { search.setText("ppt") }
            await("Filtered examples did not start at the first result") {
                var first = false
                scenario.onActivity {
                    val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                    first = list.visibility == View.VISIBLE && (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 0 &&
                        descendants(list).filterIsInstance<TextView>().any { it.text.contains("Presentations") } &&
                        descendants(list).filterIsInstance<TextView>().any { it.text.contains("PPT") }
                }
                first
            }
            scenario.onActivity {
                assertTrue(search.requestFocus())
                val clear = descendants(field).single { it.contentDescription == "Clear search" }
                assertTrue(clear.requestFocus())
                assertEquals(View.GONE, field.leadingHost.visibility)
                assertTrue(clear.performClick())
                assertEquals("", search.text.toString())
                assertSame(search, field.editor)
                assertTrue("Clearing from X returns focus to the Examples editor", search.hasFocus())
                assertSame("Clear becomes the same empty Close control", clear,
                    descendants(field).single { it.contentDescription == "Close search" })
                assertTrue(clear.isAttachedToWindow)
                assertEquals(View.VISIBLE, field.trailingHost.visibility)
                assertEquals(View.GONE, field.leadingHost.visibility)
                val emptyEditable = search.text
                assertTrue(back.requestFocus())
                assertTrue("Genuine departure must preserve the external focus", back.hasFocus())
                assertFalse("Leaving the empty compound field retires X", clear.isAttachedToWindow)
                assertEquals(View.GONE, field.trailingHost.visibility)
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                assertSame(emptyEditable, search.text)
                assertTrue(search.requestFocus())
                assertSame(clear, descendants(field).single { it.contentDescription == "Close search" })
                assertTrue(clear.requestFocus())
                assertTrue("Empty X closes search without opening a document or leaving Examples", clear.performClick())
                assertFalse(field.hasFocus())
                assertFalse(clear.isAttachedToWindow)
                assertEquals(View.GONE, field.trailingHost.visibility)
                assertEquals(View.VISIBLE, field.leadingHost.visibility)
                assertSame(search, field.editor)
                assertSame(emptyEditable, search.text)
                assertEquals(0, backCalls)
                assertEquals(0, openCalls)
                assertTrue(back.requestFocus())
                var changes = 0
                val watcher = object : TextWatcher {
                    override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) { changes++ }
                    override fun afterTextChanged(text: Editable?) = Unit
                }
                search.addTextChangedListener(watcher)
                try {
                    clear.performClick()
                    assertEquals("A detached search action must not re-enter query/scroll updates", 0, changes)
                    assertTrue("The detached action must not steal newer focus", back.hasFocus())
                    assertEquals(0, backCalls)
                    assertEquals(0, openCalls)
                } finally {
                    search.removeTextChangedListener(watcher)
                }
            }
            await("Cleared examples did not start at the first result") {
                var first = false
                scenario.onActivity {
                    val list = descendants(route.view).filterIsInstance<RecyclerView>().first()
                    first = list.visibility == View.VISIBLE && (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 0
                }
                first
            }
            scenario.onActivity { route.dispose() }
        }
    }
}
