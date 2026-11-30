package app.smallthingz.alldoc.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppTheme
import smallthingz.ui.reverb.ReverbDesign
import app.smallthingz.alldoc.ReaderTestActivity
import smallthingz.ui.components.NativeDarkSurfacePreset
import smallthingz.ui.components.NativeModalPaintedSurface
import smallthingz.ui.components.NativeTextField
import smallthingz.ui.controls.ControlStyle
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.text.view.ParagraphView
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.File

@RunWith(AndroidJUnit4::class)
/** Constrained component geometry; a wide fixture may exceed the owned display and is not viewport QA. */
class NativeReaderFindBarTest {
    @get:Rule val deadline = ReaderNativePortDeadline()

    @Test fun responsiveRowsRetainTheEditorFocusSelectionAndCompactActions() = withBar { fixture ->
        fixture.bind(query = "needle", count = "2 / 30", fallbackAvailable = true)
        fixture.resize(fixture.wideWidthDp())
        lateinit var original: EditText
        fixture.main {
            original = fixture.editor()
            assertTrue(original.requestFocus())
            original.setSelection(1, 4)
            fixture.assertLayout(stacked = false, count = "2 / 30")
        }
        fixture.resize(280)
        fixture.main {
            assertSame(original, fixture.editor())
            assertTrue("Resizing must retain editor focus", original.hasFocus())
            assertEquals(1, original.selectionStart)
            assertEquals(4, original.selectionEnd)
            fixture.assertLayout(stacked = true, count = "2 / 30")
            assertTrue("Layout changes must not resubmit the query", fixture.queries.isEmpty())
        }
        fixture.resize(fixture.wideWidthDp())
        fixture.main {
            assertSame(original, fixture.editor())
            assertTrue(original.hasFocus())
            assertEquals(1, original.selectionStart)
            assertEquals(4, original.selectionEnd)
            fixture.assertLayout(stacked = false, count = "2 / 30")
        }
        fixture.bind(query = "", count = "", enabled = false)
        fixture.await { fixture.bar.width > 0 && !fixture.bar.isLayoutRequested }
        fixture.main {
            assertNull(fixture.visible("Previous match"))
            assertNull(fixture.visible("Next match"))
            assertNotNull(fixture.visible("Close search"))
            val field = fixture.bounds(fixture.editor())
            val close = fixture.bounds(requireNotNull(fixture.visible("Close search")))
            assertTrue("Empty search stays on its field row", overlapsVertically(field, close))
        }
    }

    @Test fun scalarSafeQueryCapAndImeRespectInputOwnership() = withBar { fixture ->
        fixture.bind(query = "", count = "", enabled = true)
        fixture.resize(fixture.wideWidthDp())
        fixture.main {
            val editor = fixture.editor()
            assertTrue(editor.requestFocus())
            editor.setText("x".repeat(127) + "\uD83D\uDE00tail")
            assertEquals("x".repeat(127), editor.text.toString())
            assertEquals(listOf("x".repeat(127)), fixture.queries)
            fixture.queries.clear()
            val capped = "x".repeat(126) + "\uD83D\uDE00"
            editor.setText(capped + "tail")
            assertEquals("The UTF-16 cap retains a complete final supplementary scalar", capped, editor.text.toString())
            assertEquals(128, editor.length())
            assertEquals(listOf(capped), fixture.queries)
            fixture.bind(query = capped, count = "1 / 2")
            editor.setSelection(2, 5)
            fixture.queries.clear()
            fixture.bind(query = capped, count = "2 / 2")
            assertEquals(2, editor.selectionStart)
            assertEquals(5, editor.selectionEnd)
            assertTrue("A result update must not emit another query", fixture.queries.isEmpty())
            assertEquals(EditorInfo.IME_ACTION_SEARCH, editor.imeOptions and EditorInfo.IME_MASK_ACTION)
            editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            assertEquals(listOf(1), fixture.steps)
            val keyTime = SystemClock.uptimeMillis()
            editor.dispatchKeyEvent(KeyEvent(keyTime, keyTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
            editor.dispatchKeyEvent(KeyEvent(keyTime, keyTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 1))
            editor.dispatchKeyEvent(KeyEvent(keyTime, keyTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
            assertEquals("One physical Enter press steps once; held repeat and release do not", listOf(1, 1), fixture.steps)
            fixture.allowed = false
            editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            assertEquals("Input gate rejects an IME command", listOf(1, 1), fixture.steps)
            assertFalse(fixture.bar.requestSearchFocus())
            fixture.allowed = true
            fixture.bind(query = capped, count = "2 / 2", active = false)
            assertFalse(editor.isEnabled)
            editor.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            editor.setText("inactive")
            assertEquals("Inactive input cannot submit a query", emptyList<String>(), fixture.queries)
            assertEquals(listOf(1, 1), fixture.steps)
            assertFalse(fixture.bar.requestSearchFocus())
        }
        fun imeVisible() = ViewCompat.getRootWindowInsets(fixture.root)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        fun inputMethod() = fixture.bar.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        fixture.bind(query = "owned search", count = "1 / 2")
        fixture.await { fixture.editor().isAttachedToWindow && fixture.editor().width > 0 && fixture.editor().height > 0 &&
            !fixture.editor().isLayoutRequested && fixture.editor().hasWindowFocus() }
        fixture.main { assertTrue(fixture.bar.requestSearchFocus()) }
        fixture.await { fixture.editor().hasWindowFocus() && inputMethod().isActive(fixture.editor()) && imeVisible() }
        fixture.main {
            val close = requireNotNull(fixture.visible("Close search"))
            assertTrue(close.requestFocusFromTouch())
            assertTrue("The owned Close action can hide after focus leaves the search field", close.performClick())
        }
        fixture.await { !imeVisible() }

        lateinit var sibling: NativeTextField
        fixture.main { activity ->
            sibling = NativeTextField(activity, nativeSystemControlPalette(activity)).apply {
                contentDescription = "Sibling editor"
                setText("Retained sibling input")
            }
            fixture.root.addView(sibling, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        try {
            fixture.bind(query = "owned search", count = "1 / 2", active = false)
            fixture.await { sibling.isAttachedToWindow && sibling.width > 0 && sibling.height > 0 &&
                !sibling.isLayoutRequested && sibling.hasWindowFocus() }
            fixture.main {
                assertTrue(sibling.requestFocus())
                sibling.setSelection(2, 5)
                inputMethod().showSoftInput(sibling, InputMethodManager.SHOW_IMPLICIT)
            }
            fixture.await { sibling.hasWindowFocus() && sibling.hasFocus() && inputMethod().isActive(sibling) && imeVisible() }
            fixture.main {
                assertFalse(fixture.bar.hasFocus())
                assertFalse(inputMethod().isActive(fixture.editor()))
                assertTrue("The sibling IME must actually be visible before the regression action", imeVisible())
                fixture.bar.hideKeyboard()
                fixture.bar.release()
            }
            // Observe asynchronous IME hiding too: checking focus or the first frame alone would
            // pass the old shared-window hide even though it later dismissed the sibling keyboard.
            val settledUntil = SystemClock.uptimeMillis() + 1_000
            do {
                fixture.main {
                    assertTrue("Inactive Find must retain the sibling keyboard", imeVisible())
                    assertTrue(sibling.hasFocus())
                    assertTrue(inputMethod().isActive(sibling))
                    assertEquals("Retained sibling input", sibling.text.toString())
                    assertEquals(2, sibling.selectionStart); assertEquals(5, sibling.selectionEnd)
                    assertTrue(fixture.queries.isEmpty())
                }
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < settledUntil)
        } finally {
            fixture.main {
                if (inputMethod().isActive(sibling)) inputMethod().hideSoftInputFromWindow(sibling.windowToken, 0)
                sibling.clearFocus()
                fixture.root.removeView(sibling)
            }
        }
    }

    @Test fun retainedActionsAndFallbackMenusCannotOutliveTheirSearch() = withBar { fixture ->
        fixture.bind(query = "first", count = "1 / 2", fallbackAvailable = true)
        fixture.resize(280)
        fixture.main {
            val oldStep = fixture.bar.captureStep(1)
            val oldFallback = fixture.bar.captureFallback()
            assertTrue(requireNotNull(fixture.visible("Search options")).performClick())
            val oldMenu = requireNotNull(fixture.bar.currentOptionsMenu)
            val oldItem = searchTextFallbackRow(oldMenu)
            fixture.bind(query = "second", count = "1 / 3", fallbackAvailable = true)
            assertNull("Query replacement dismisses the previous menu", fixture.bar.currentOptionsMenu)
            oldStep(); oldFallback()
            oldItem.performClick()
            assertTrue(fixture.steps.isEmpty())
            assertEquals(0, fixture.fallbackCalls)
            assertTrue(requireNotNull(fixture.visible("Search options")).performClick())
            val menu = requireNotNull(fixture.bar.currentOptionsMenu)
            assertTrue(searchTextFallbackRow(menu).performClick())
            assertEquals(1, fixture.fallbackCalls)
            fixture.bind(query = "second", count = "Search unavailable", unavailable = true, retryAvailable = true)
            assertNull(fixture.visible("Search options"))
            assertTrue(requireNotNull(fixture.visible("Retry search")).performClick())
            assertEquals(2, fixture.fallbackCalls)
            fixture.bind(query = "second", count = "Search unavailable", unavailable = true)
            assertTrue(requireNotNull(fixture.visible("Search text instead")).performClick())
            assertEquals(3, fixture.fallbackCalls)
            val inactiveStep = fixture.bar.captureStep(1)
            val inactiveFallback = fixture.bar.captureFallback()
            fixture.bind(query = "second", count = "1 / 3", active = false, fallbackAvailable = true)
            fixture.bind(query = "second", count = "1 / 3", fallbackAvailable = true)
            inactiveStep(); inactiveFallback()
            assertTrue("Inactive actions cannot revive after reactivation", fixture.steps.isEmpty())
            assertEquals(3, fixture.fallbackCalls)
            fixture.bar.captureStep(-1)()
            assertEquals(listOf(-1), fixture.steps)
            val releasedStep = fixture.bar.captureStep(1)
            val releasedFallback = fixture.bar.captureFallback()
            fixture.bar.release()
            releasedStep(); releasedFallback()
            assertEquals(listOf(-1), fixture.steps)
            assertEquals(3, fixture.fallbackCalls)
            assertNull(fixture.bar.currentOptionsMenu)
        }
    }

    @Test fun fallbackAccessibilityWitnessRequiresTheOwnedExposedLabelNode() = withBar { fixture ->
        fixture.bind(query = "needle", count = "1 / 2", fallbackAvailable = true)
        fixture.resize(280)
        lateinit var menu: ViewGroup
        fixture.main {
            assertTrue(requireNotNull(fixture.visible("Search options")).performClick())
            menu = requireNotNull(fixture.bar.currentOptionsMenu)
        }
        fixture.await {
            val panel = menu.getChildAt(0)
            menu.isAttachedToWindow && menu.hasWindowFocus() && !menu.isLayoutRequested &&
                panel.alpha == 1f && panel.scaleX == 1f && panel.scaleY == 1f
        }
        fixture.main {
            val row = searchTextFallbackRow(menu)
            val label = all(row).filterIsInstance<ParagraphView>().single { it.getText() == "Search text instead" }
            fun valid() {
                val witness = searchTextFallbackAccessibility(row, label)
                assertEquals("Search text instead", witness.getString("label"))
                assertEquals("direct_accessibility_child_of_screen_reader_group", witness.getString("nameSource"))
                assertEquals(0, fixture.fallbackCalls)
            }
            valid()
            val changes: List<Pair<String, (AccessibilityNodeInfo, AccessibilityNodeInfo) -> Unit>> = listOf(
                "missing accessible text" to { _, caption -> caption.text = "" },
                "wrong accessible text despite correct drawn caption" to { _, caption -> caption.text = "Unrelated action" },
                "hidden accessible label" to { _, caption -> caption.isVisibleToUser = false },
                "independent child action" to { _, caption -> caption.isClickable = true },
                "ungrouped action row" to { node, _ -> node.isScreenReaderFocusable = false },
            )
            for ((reason, change) in changes) {
                val node = checkNotNull(row.createAccessibilityNodeInfo())
                try {
                    val caption = checkNotNull(label.createAccessibilityNodeInfo())
                    try {
                        // Mutate completed owned nodes; no delegate/hidden SDK creation hook.
                        change(node, caption)
                        val emittedText = checkNotNull(caption.text).toString()
                        val rejected = JSONObject()
                        val failure = runCatching {
                            searchTextFallbackNodeWitness(row.isEnabled, node, caption, rejected)
                        }.exceptionOrNull()
                        assertTrue(reason, failure is IllegalStateException)
                        assertEquals(emittedText, rejected.getString("labelNodeText"))
                    } finally { @Suppress("DEPRECATION") caption.recycle() }
                } finally { @Suppress("DEPRECATION") node.recycle() }
                valid()
            }
            val importance = label.importantForAccessibility
            label.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            try {
                assertTrue(runCatching { searchTextFallbackAccessibility(row, label) }.exceptionOrNull() is IllegalStateException)
            } finally { label.importantForAccessibility = importance }
            valid()
            assertTrue("A caption from another accessibility parent cannot label this row",
                runCatching { searchTextFallbackAccessibility(fixture.root, label) }.exceptionOrNull() is IllegalStateException)
            valid()
        }
    }

    @Test fun openSearchMenuRebindsItsTexturedSurfaceAcrossThemeChanges() = withBar { fixture ->
        fixture.bind(query = "needle", count = "1 / 2", fallbackAvailable = true)
        fixture.resize(280)
        lateinit var menu: ViewGroup
        lateinit var dark: NativeReaderPalette
        for (mode in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
            var expected = 0
            fixture.main { activity ->
                val theme = NativeReaderTheme.palette(activity, mode)
                fixture.bar.applyPalette(theme)
                expected = ReverbDesign.appearance.modals.anchoredPanel.surfaceColor(theme.colorScheme)
                if (mode == AppTheme.LIGHT) {
                    assertTrue(requireNotNull(fixture.visible("Search options")).performClick())
                    menu = requireNotNull(fixture.bar.currentOptionsMenu)
                } else {
                    dark = theme
                }
                assertSame(menu, fixture.bar.currentOptionsMenu)
            }
            fixture.await {
                val row = searchTextFallbackRow(menu)
                val bounds = Rect(0, 0, row.width, row.height)
                menu.offsetDescendantRectToMyCoords(row, bounds)
                // The center of the panel padding contains no glyph, icon, edge or ripple.
                val left = bounds.centerX() - 16
                val top = bounds.top - fixture.dp(4)
                if (left < 0 || left + 32 > menu.width || top < 0 || top + 2 > menu.height) return@await false
                val strip = Bitmap.createBitmap(32, 2, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(strip)
                    canvas.translate(-left.toFloat(), -top.toFloat())
                    menu.draw(canvas)
                    val pixels = IntArray(64)
                    strip.getPixels(pixels, 0, 32, 0, 0, 32, 2)
                    pixels.distinct().size > 1 && pixels.all { pixel ->
                        android.graphics.Color.alpha(pixel) == 255 && listOf(0, 8, 16).all { shift ->
                            kotlin.math.abs(((pixel ushr shift) and 255) - ((expected ushr shift) and 255)) <= 24
                        }
                    }
                } finally { strip.recycle() }
            }
        }
        assertMenuIconGrain(fixture, menu, dark)
    }

    private fun assertMenuIconGrain(fixture: Fixture, menu: ViewGroup, dark: NativeReaderPalette) {
        lateinit var image: ImageView
        lateinit var row: ViewGroup
        lateinit var bounds: Rect
        lateinit var artworkBounds: Rect
        lateinit var matrix: Matrix
        var focus: View? = null
        fixture.await { menu.hasWindowFocus() && !menu.isLayoutRequested }
        fixture.main {
            row = searchTextFallbackRow(menu) as ViewGroup
            image = (0 until row.childCount).map(row::getChildAt).filterIsInstance<ImageView>().single()
            bounds = screenBounds(image)
            artworkBounds = Rect(requireNotNull(image.drawable).bounds)
            matrix = Matrix(image.imageMatrix)
            focus = menu.findFocus()
        }
        val ink = dark.colorScheme.onSurface
        fun foreground(intensity: Float): NativeReaderPalette {
            val preset = NativeDarkSurfacePreset.Amoled.copy(foregroundGrain = intensity)
            return dark.copy(colorScheme = dark.colorScheme.copy(surfacePreset = preset))
        }
        val flat = foreground(0f)
        val noisy = foreground(.5f)

        fun pixels(view: View, crop: Rect): IntArray {
            val bitmap = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap).apply { translate(-crop.left.toFloat(), -crop.top.toFloat()) })
                return IntArray(bitmap.width * bitmap.height).also {
                    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                }
            } finally { bitmap.recycle() }
        }

        // Read the mounted popup and its retained image on transparent backing at the same pose.
        // The second draw isolates the silhouette even when the panel's own grain changes.
        fun capture(palette: NativeReaderPalette): Pair<IntArray, IntArray> {
            fixture.main { fixture.bar.applyPalette(palette) }
            fixture.await {
                val panel = menu.getChildAt(0)
                menu.isAttachedToWindow && menu.hasWindowFocus() && !menu.isLayoutRequested &&
                    panel.alpha == 1f && panel.scaleX == 1f && panel.scaleY == 1f &&
                    image.isShown && !row.isLayoutRequested && !image.isLayoutRequested &&
                    (palette === flat || NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null)
            }
            lateinit var popup: IntArray
            lateinit var glyph: IntArray
            fixture.main {
                assertSame(menu, fixture.bar.currentOptionsMenu)
                assertSame(row, searchTextFallbackRow(menu))
                assertSame(row, image.parent)
                assertSame(focus, menu.findFocus())
                assertEquals(bounds, screenBounds(image))
                assertEquals(artworkBounds, requireNotNull(image.drawable).bounds)
                assertEquals(matrix, image.imageMatrix)
                assertEquals(ink, requireNotNull(image.imageTintList).defaultColor)
                val local = Rect(0, 0, image.width, image.height)
                val visible = Rect()
                assertTrue(image.getLocalVisibleRect(visible) && visible == local)
                val area = Rect(local).also { menu.offsetDescendantRectToMyCoords(image, it) }
                assertTrue(Rect(0, 0, menu.width, menu.height).contains(area))
                glyph = pixels(image, local)
                popup = pixels(menu, area)
            }
            return glyph to popup
        }

        try {
            val (plain, flatPopup) = capture(flat)
            val (grained, noisyPopup) = capture(noisy)
            val (again, restoredPopup) = capture(flat)
            assertArrayEquals("Flat glyph must restore byte for byte", plain, again)
            // The 24-unit description vector has two solid horizontal rules at x=8..16,
            // y=12..14 and y=16..18. Admit only pixels entirely inside those authored fills.
            val width = bounds.width()
            val height = bounds.height()
            assertEquals("The popup icon must retain its square viewport", width, height)
            val interior = plain.indices.filter { i ->
                val x = i % width
                val y = i / width
                24 * x >= 8 * width && 24 * (x + 1) <= 16 * width &&
                    ((24 * y >= 12 * height && 24 * (y + 1) <= 14 * height) ||
                        (24 * y >= 16 * height && 24 * (y + 1) <= 18 * height)) &&
                    plain[i] == ink
            }
            assertTrue("Expected an opaque interior in the description icon", interior.size >= 4)
            assertTrue("The mounted glyph interior must vary with foreground grain",
                interior.map { noisyPopup[it] }.distinct().size >= 2)
            for (i in interior) {
                assertEquals(ink, flatPopup[i])
                assertEquals(ink, restoredPopup[i])
                assertEquals("Popup pixel must come from its opaque icon", grained[i], noisyPopup[i])
            }
            assertTrue("Expected clear space in the icon bounds", plain.any { it == Color.TRANSPARENT })
            for (i in plain.indices) {
                assertEquals("Popup icon silhouette changed", Color.alpha(plain[i]), Color.alpha(grained[i]))
                if (plain[i] == Color.TRANSPARENT) assertEquals(Color.TRANSPARENT, grained[i])
            }
        } finally {
            fixture.main { fixture.bar.applyPalette(dark) }
        }
    }

    @Test fun fallbackPopupOnlyActivatesOnAnUncancelledInitialKeyPress() = withBar { fixture ->
        fixture.bind(query = "needle", count = "1 / 2", fallbackAvailable = true)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var host: View
        lateinit var anchor: View
        lateinit var editor: EditText
        var originalTouchMode: Boolean? = null
        fun key(down: Long, code: Int, action: Int, repeat: Int = 0, flags: Int = 0) =
            KeyEvent(down, SystemClock.uptimeMillis(), action, code, repeat, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
        fun awaitHost(retired: View? = null) = fixture.await {
            fixture.bar.currentOptionsMenu == null && retired?.isAttachedToWindow != true &&
                host.hasWindowFocus() && host.findFocus() === editor &&
                editor.selectionStart == 1 && editor.selectionEnd == 4
        }
        fun assertOwnedPopup(menu: View) {
            assertSame(menu, fixture.bar.currentOptionsMenu)
            assertTrue(menu.isAttachedToWindow && menu.hasWindowFocus() && !host.hasWindowFocus())
            assertEquals(host.applicationWindowToken, menu.applicationWindowToken)
            assertEquals(host.display?.displayId, menu.display?.displayId)
        }
        fun send(menu: View, event: KeyEvent) {
            fixture.main { assertOwnedPopup(menu) }
            instrumentation.sendKeySync(event)
        }
        fun currentMenu(): View {
            lateinit var menu: View
            fixture.await {
                fixture.bar.currentOptionsMenu?.takeIf { it.isAttachedToWindow && it.hasWindowFocus() }
                    ?.also { menu = it } != null
            }
            return menu
        }
        fun reopen(): View {
            fixture.main {
                assertTrue(host.hasWindowFocus() && editor.isFocused)
                assertTrue(anchor.performClick())
            }
            return currentMenu().also { menu ->
                fixture.await {
                    assertOwnedPopup(menu)
                    val row = searchTextFallbackRow(menu)
                    row.isFocused && menu.findFocus() === row && row.isLaidOut && menu.drawingTime > 0
                }
            }
        }

        try {
            fixture.await { fixture.root.hasWindowFocus() && fixture.root.isLaidOut &&
                ViewCompat.getRootWindowInsets(fixture.root) != null }
            lateinit var safe: Rect
            var fittedWidth = 0
            fixture.main { activity ->
                host = activity.window.decorView
                assertEquals("Window-routed keyboard input requires the admitted default display",
                    Display.DEFAULT_DISPLAY, host.display?.displayId)
                originalTouchMode = host.isInTouchMode
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(host))
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                safe = screenBounds(host).apply {
                    set(left + insets.left, top + insets.top, right - insets.right, bottom - insets.bottom)
                }
                val rootBounds = screenBounds(fixture.root)
                assertTrue("Fixture intersects the actual usable window", safe.intersect(rootBounds))
                fittedWidth = minOf(fixture.dp(280), safe.width())
                fixture.bar.layoutParams = FrameLayout.LayoutParams(fittedWidth, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.LEFT).apply {
                    leftMargin = safe.left - rootBounds.left
                    topMargin = safe.top - rootBounds.top
                }
            }
            fixture.await { fixture.bar.width == fittedWidth && fixture.bar.height > 0 && !fixture.bar.isLayoutRequested }
            lateinit var touch: Rect
            fixture.main {
                assertTrue(host.hasWindowFocus())
                anchor = requireNotNull(fixture.visible("Search options"))
                editor = fixture.editor()
                assertTrue(editor.requestFocus())
                editor.setSelection(1, 4)
                val exposed = Rect()
                assertTrue(anchor.getLocalVisibleRect(exposed))
                assertEquals(Rect(0, 0, anchor.width, anchor.height), exposed)
                touch = screenBounds(anchor)
                assertTrue("Options tap belongs to the owned host content", safe.contains(touch))
            }
            val tap = SystemClock.uptimeMillis()
            fun tapAnchor(action: Int) {
                val event = MotionEvent.obtain(tap, SystemClock.uptimeMillis(), action,
                    touch.exactCenterX(), touch.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            try { tapAnchor(MotionEvent.ACTION_DOWN) } finally { tapAnchor(MotionEvent.ACTION_UP) }

            val first = currentMenu()
            fixture.await {
                assertOwnedPopup(first)
                val row = searchTextFallbackRow(first)
                first.isLaidOut && !first.isLayoutRequested && first.width > 0 && first.height > 0 &&
                    row.isLaidOut && !row.isLayoutRequested && row.width > 0 && row.height > 0
            }
            var beforeParkingDraw = 0L
            fixture.main {
                assertOwnedPopup(first)
                assertTrue(first.isInTouchMode && first.isFocusableInTouchMode)
                val naturalFocus = first.findFocus()
                val owner = when {
                    naturalFocus == null -> "none"
                    naturalFocus === first -> "root"
                    else -> "descendant"
                }
                beforeParkingDraw = first.drawingTime
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_FIND_TOUCH_ENTRY focusOwner=$owner beforeParkingDraw=$beforeParkingDraw\n")
                })
                assertTrue("A touched popup must start neutral or focused on its own root: $owner",
                    naturalFocus == null || naturalFocus === first)
                // Android may leave a new touch-mode window without view focus. Deliberately
                // park the popup for the root-focused paint witness, without focusing its row.
                if (naturalFocus == null) assertTrue("The popup must support root parking", first.requestFocus())
                assertSame(first, first.findFocus())
                assertTrue(first.isFocused && first.isInTouchMode)
            }
            val parked = awaitPopupPaint(fixture, first, beforeParkingDraw, focusedRow = false)
            fixture.main {
                assertOwnedPopup(first)
                assertTrue(first.isInTouchMode && first.isFocusableInTouchMode)
                assertFalse("The parked structural root must disable its platform focus overlay",
                    first.defaultFocusHighlightEnabled)
                assertEquals(ViewGroup.FOCUS_AFTER_DESCENDANTS, (first as ViewGroup).descendantFocusability)
            }
            val navigate = SystemClock.uptimeMillis()
            send(first, key(navigate, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN))
            send(first, key(navigate, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_UP))
            awaitPopupPaint(fixture, first, parked.drawingTime, focusedRow = true, parked = parked)

            val heldBack = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
            fixture.main {
                assertOwnedPopup(first)
                val retiredDown = SystemClock.uptimeMillis()
                first.dispatchKeyEvent(key(retiredDown, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, repeat = 1))
                first.dispatchKeyEvent(key(retiredDown, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP))
                assertEquals("A repeat-only event cannot open the fallback", 0, fixture.fallbackCalls)
                assertSame(first, fixture.bar.currentOptionsMenu)
                assertTrue(first.dispatchKeyEvent(heldBack))
                val cancelledDown = SystemClock.uptimeMillis()
                first.dispatchKeyEvent(key(cancelledDown, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN))
                first.dispatchKeyEvent(key(cancelledDown, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP,
                    flags = KeyEvent.FLAG_CANCELED))
                assertEquals("A cancelled activation cannot open the fallback", 0, fixture.fallbackCalls)
            }
            awaitHost(first)

            val second = reopen()
            assertNotSame(first, second)
            fixture.main {
                assertOwnedPopup(second)
                assertFalse("A new popup must not handle the old Back release",
                    second.dispatchKeyEvent(KeyEvent.changeAction(heldBack, KeyEvent.ACTION_UP)))
            }
            // A live row must still accept a fresh key sequence after the old Back release.
            val escapeAt = SystemClock.uptimeMillis()
            send(second, key(escapeAt, KeyEvent.KEYCODE_ESCAPE, KeyEvent.ACTION_DOWN))
            val escapeUp = key(escapeAt, KeyEvent.KEYCODE_ESCAPE, KeyEvent.ACTION_UP)
            send(second, escapeUp)
            awaitHost(second)
            fixture.main { assertEquals(0, fixture.fallbackCalls) }

            val third = reopen()
            assertNotSame(second, third)
            fixture.main {
                assertOwnedPopup(third)
                assertFalse("A new popup must not handle the old Escape release", third.dispatchKeyEvent(escapeUp))
            }
            val down = SystemClock.uptimeMillis()
            send(third, key(down, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN))
            send(third, key(down, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, repeat = 1))
            fixture.main { assertEquals(0, fixture.fallbackCalls) }
            send(third, key(down, KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP))
            awaitHost(third)
            fixture.main { assertEquals(1, fixture.fallbackCalls) }
        } finally {
            originalTouchMode?.let { instrumentation.setInTouchMode(it) }
        }
    }

    private data class PopupPaint(
        val popup: Rect, val padding: Rect, val rowSample: Rect, val drawingTime: Long,
        val paddingPixels: IntArray, val rowPixels: IntArray,
    )

    private fun awaitPopupPaint(fixture: Fixture, menu: View, afterDraw: Long, focusedRow: Boolean,
        parked: PopupPaint? = null): PopupPaint {
        lateinit var paint: PopupPaint
        val phase = if (focusedRow) "keyboard-row" else "parked-root"
        val blocked = linkedMapOf<String, Int>()
        var polls = 0
        var first = "no poll"
        var last = "no poll"
        fun record(reasons: List<String>, state: String) {
            reasons.forEach { blocked[it] = (blocked[it] ?: 0) + 1 }
            last = "$reasons $state"
            if (polls == 1) first = last
        }
        val ready = poll@{
            polls++
            val currentMenu = fixture.bar.currentOptionsMenu
            if (currentMenu !== menu) {
                val slot = if (currentMenu == null) "empty" else "replacement"
                record(listOf("popupOwner"), "optionsSlot=$slot expectedAttached=${menu.isAttachedToWindow} " +
                    "expectedWindowFocus=${menu.hasWindowFocus()}")
            }
            assertSame(menu, currentMenu)
            val attached = menu.isAttachedToWindow
            val windowFocused = menu.hasWindowFocus()
            val windowState = "attach=$attached windowFocus=$windowFocused touchMode=${menu.isInTouchMode} " +
                "rootFocused=${menu.isFocused} rootFocusableInTouchMode=${menu.isFocusableInTouchMode} " +
                "draw=${menu.drawingTime} after=$afterDraw size=${menu.width}x${menu.height}"
            if (!attached || !windowFocused) {
                record(listOfNotNull("attachment".takeUnless { attached }, "windowFocus".takeUnless { windowFocused }),
                    windowState)
                return@poll false
            }
            val panel = (menu as ViewGroup).getChildAt(0) as ViewGroup
            val row = searchTextFallbackRow(menu)
            val focus = if (focusedRow) row else menu
            val currentFocus = menu.findFocus()
            val focusOwner = when (currentFocus) {
                menu -> "root"
                row -> "row"
                null -> "none"
                else -> currentFocus.javaClass.simpleName
            }
            val state = "$windowState focusOwner=$focusOwner alpha=${panel.alpha} " +
                "scale=${panel.scaleX}/${panel.scaleY} row=${row.width}x${row.height}"
            val notReady = buildList {
                if (!focus.isFocused) add("expectedFocus")
                if (currentFocus !== focus) add("focusOwner")
                if (row.isPressed) add("rowPressed")
                if (row.isHovered) add("rowHovered")
                if (menu.isLayoutRequested) add("rootLayout")
                if (row.isLayoutRequested) add("rowLayout")
                if (panel.alpha != 1f) add("panelAlpha")
                if (panel.scaleX != 1f) add("panelScaleX")
                if (panel.scaleY != 1f) add("panelScaleY")
                if (menu.drawingTime <= afterDraw) add("drawTime")
            }
            if (notReady.isNotEmpty()) {
                record(notReady, state)
                menu.postInvalidateOnAnimation()
                return@poll false
            }
            val surface = (panel.getChildAt(0) as NativeModalPaintedSurface).paintedTextSurface
            assertTrue("Popup must declare an opaque panel fill", Color.alpha((surface ushr 32).toInt()) == 255)
            // Equal range endpoints describe a flat fill. For grain, wait for the exact seed
            // before comparing pixels from the root, panel or a later keyboard-focused draw.
            if ((surface ushr 32).toInt() != surface.toInt() &&
                NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) == null) {
                record(listOf("backgroundShader"), state)
                menu.postInvalidateOnAnimation()
                return@poll false
            }
            record(emptyList(), state)
            val exposed = Rect()
            assertTrue(row.getLocalVisibleRect(exposed))
            assertEquals(Rect(0, 0, row.width, row.height), exposed)
            val bounds = Rect(0, 0, row.width, row.height)
            menu.offsetDescendantRectToMyCoords(row, bounds)
            // The center strip is outside the row, so keyboard focus and ripple cannot paint it.
            val cx = bounds.centerX()
            val py = bounds.top - fixture.dp(4)
            val padding = Rect(cx - 16, py, cx + 16, py + 2)
            // The leading-icon action reserves a 12dp trailing inset. Sample inside it, away from text and icon.
            val rx = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.left + fixture.dp(8)
                else bounds.right - fixture.dp(8)
            val ry = bounds.centerY()
            val rowSample = Rect(rx - 2, ry - 2, rx + 2, ry + 2)
            assertTrue(Rect(0, 0, menu.width, menu.height).contains(padding) && padding.bottom < bounds.top)
            assertTrue(bounds.contains(rowSample))
            fun pixels(rect: Rect, content: View = menu): IntArray {
                val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
                try {
                    val left = if (content === panel) panel.left else 0
                    val top = if (content === panel) panel.top else 0
                    content.draw(Canvas(bitmap).apply { translate((left - rect.left).toFloat(), (top - rect.top).toFloat()) })
                    return IntArray(rect.width() * rect.height()).also {
                        bitmap.getPixels(it, 0, rect.width(), 0, 0, rect.width(), rect.height())
                    }
                } finally { bitmap.recycle() }
            }
            val shot = PopupPaint(screenBounds(menu), padding, rowSample, menu.drawingTime, pixels(padding), pixels(rowSample))
            assertTrue(shot.paddingPixels.all { Color.alpha(it) == 255 })
            assertTrue(shot.rowPixels.all { Color.alpha(it) == 255 })
            if (!focusedRow) {
                // The same positioned panel alone excludes the window root's default overlay.
                val panelOnly = pixels(padding, panel)
                assertTrue(panelOnly.all { Color.alpha(it) == 255 })
                assertTrue("A focused window root must not tint the authored panel padding",
                    shot.paddingPixels.indices.all { pixelDelta(shot.paddingPixels[it], panelOnly[it]) <= 1 })
            }
            if (parked != null) {
                assertEquals(parked.popup, shot.popup)
                assertEquals(parked.padding, shot.padding)
                assertEquals(parked.rowSample, shot.rowSample)
                assertTrue("Focus parking must leave panel padding unchanged",
                    shot.paddingPixels.indices.all { pixelDelta(shot.paddingPixels[it], parked.paddingPixels[it]) <= 1 })
                val changed = shot.rowPixels.indices.count { pixelDelta(shot.rowPixels[it], parked.rowPixels[it]) > 2 }
                if (changed < shot.rowPixels.size / 2) {
                    record(listOf("focusedRowPixels"), "$state changed=$changed/${shot.rowPixels.size}")
                    menu.postInvalidateOnAnimation()
                    return@poll false
                }
            }
            paint = shot
            true
        }
        try {
            fixture.await(ready)
        } catch (failure: AssertionError) {
            val crop = try { captureFailedPopup(fixture, menu, phase) }
                catch (error: Exception) { "unavailable (${error.javaClass.simpleName})" }
                catch (error: AssertionError) { "unavailable (${error.javaClass.simpleName})" }
                catch (_: OutOfMemoryError) { "unavailable (OutOfMemoryError)" }
            failure.addSuppressed(AssertionError(
                "Find popup paint phase=$phase polls=$polls blocked=$blocked first=[$first] last=[$last] crop=$crop"))
            throw failure
        }
        return paint
    }

    /** Best-effort app-owned software crop after a failed wait. Never captures other windows. */
    private fun captureFailedPopup(fixture: Fixture, menu: View, phase: String): String {
        var bitmap: Bitmap? = null
        lateinit var cache: File
        val maxEdge = 640
        return try {
            fixture.main { activity ->
                val host = activity.window.decorView
                val token = host.applicationWindowToken
                if (fixture.bar.currentOptionsMenu !== menu || !menu.isAttachedToWindow ||
                    menu.rootView !== menu || token == null || menu.applicationWindowToken != token ||
                    host.display?.displayId != Display.DEFAULT_DISPLAY || menu.display?.displayId != Display.DEFAULT_DISPLAY ||
                    menu.width <= 0 || menu.height <= 0) return@main
                val ratio = minOf(1f, maxEdge.toFloat() / maxOf(menu.width, menu.height))
                cache = activity.cacheDir
                bitmap = Bitmap.createBitmap((menu.width * ratio).toInt().coerceAtLeast(1),
                    (menu.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                menu.draw(Canvas(requireNotNull(bitmap)).apply { scale(ratio, ratio) })
            }
            val image = bitmap ?: return "unavailable (no attached owned popup with bounds)"
            val png = File.createTempFile("find-popup-$phase-", ".png", cache)
            try {
                png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } catch (failure: Throwable) {
                png.delete()
                throw failure
            }
            "owned-software-popup ${image.width}x${image.height} ${png.absolutePath}"
        } finally { bitmap?.recycle() }
    }

    private fun screenBounds(view: View): Rect {
        val origin = IntArray(2).also(view::getLocationOnScreen)
        return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
    }

    private fun pixelDelta(first: Int, second: Int): Int = maxOf(
        kotlin.math.abs(Color.red(first) - Color.red(second)),
        kotlin.math.abs(Color.green(first) - Color.green(second)),
        kotlin.math.abs(Color.blue(first) - Color.blue(second)),
    )

    @Test fun failureStatusKeepsItsSlotAndRetiresOldDetailActionsAtLargeFont() = withBar(fontScale = 2f) { fixture ->
        fixture.bind("Notebook entry", "Unavailable", enabled = false, unavailable = true, retryAvailable = true)
        fixture.resize(280)
        var fieldWidth = 0
        lateinit var editor: EditText
        fixture.main {
            editor = fixture.editor()
            editor.setSelection(2, 8)
            fieldWidth = editor.width
        }
        fixture.bind("Notebook entry", "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
            failureDetails = "Index failure\nCaused by: retained reason")
        fixture.await { !fixture.bar.isLayoutRequested }
        fixture.main {
            fixture.assertLayout(stacked = true, count = "Unavailable")
            assertSame(editor, fixture.editor())
            assertEquals(fieldWidth, editor.width)
            assertEquals(2, editor.selectionStart); assertEquals(8, editor.selectionEnd)
            val status = requireNotNull(fixture.visible("Search failure details")) as TextView
            assertTrue(status.width >= fixture.dp(48) && status.height >= fixture.dp(48))
            assertTrue(status.isClickable && status.isFocusable)
            assertEquals("android.widget.Button", status.accessibilityClassName.toString())
            assertTrue("Wrapped failure status must not lose text", (0 until status.lineCount).all {
                status.layout.getEllipsisCount(it) == 0
            })
            assertTrue("The large-font two-row header fits a short component viewport", fixture.bar.height <= fixture.dp(240))
            assertFalse(requireNotNull(fixture.visible("Next match")).isEnabled)
            assertFalse(requireNotNull(fixture.visible("Previous match")).isEnabled)
            val stale = fixture.bar.captureFailureDetails()
            assertTrue(status.performClick())
            assertEquals(1, fixture.detailCalls)
            assertEquals(0, fixture.fallbackCalls)
            fixture.bind("Notebook entry", "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
                failureDetails = "Replacement reason")
            stale()
            assertEquals("An old status action cannot disclose a replacement failure", 1, fixture.detailCalls)
            val current = fixture.bar.captureFailureDetails()
            fixture.bind("other", "No matches", enabled = false)
            current()
            assertEquals(1, fixture.detailCalls)
            assertNull(fixture.visible("Search failure details"))
            assertTrue("Binding failure details must not submit a query", fixture.queries.isEmpty())
        }
    }

    @Test fun compactFailureControlsStayReachableInShortWindowsAtDoubleFontSize() = withBar(fontScale = 2f) { fixture ->
        fixture.bind("needle", "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
            failureDetails = "Index failed")
        lateinit var editor: EditText
        lateinit var parent: android.view.ViewParent
        fixture.main {
            editor = fixture.editor()
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
            parent = editor.parent
        }
        for (widthDp in listOf(160, 200)) for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            fixture.main {
                fixture.bar.layoutDirection = direction
                fixture.bar.layoutParams = (fixture.bar.layoutParams as FrameLayout.LayoutParams).apply {
                    this.width = fixture.dp(widthDp)
                    height = fixture.dp(120)
                }
            }
            fixture.await { fixture.bar.width == fixture.dp(widthDp) && fixture.bar.height == fixture.dp(120) &&
                !fixture.bar.isLayoutRequested }
            val bar = fixture.bar
            fun reveal(label: String): View {
                lateinit var target: View
                var lastDraw = 0L
                fixture.main {
                    assertTrue("Tall rows need a scrollable viewport", bar.canScrollVertically(1) || bar.canScrollVertically(-1))
                    target = requireNotNull(fixture.visible(label))
                    lastDraw = bar.drawingTime
                    target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
                    bar.postInvalidateOnAnimation()
                }
                var draws = 0
                fixture.await {
                    if (bar.drawingTime > lastDraw && !bar.isLayoutRequested) {
                        lastDraw = bar.drawingTime
                        assertSame(target, fixture.visible(label))
                        val exposed = Rect()
                        assertTrue("$label missing", target.getLocalVisibleRect(exposed))
                        assertEquals("$label clipped after reveal", Rect(0, 0, target.width, target.height), exposed)
                        assertTrue(target.width >= fixture.dp(48) && target.height >= fixture.dp(48))
                        assertTrue("Reveal stole editor focus", editor.hasFocus())
                        draws++
                    }
                    if (draws < 2) bar.postInvalidateOnAnimation()
                    draws >= 2
                }
                return target
            }
            val status = reveal("Search failure details")
            val beforeDetails = fixture.detailCalls
            val beforeRetry = fixture.fallbackCalls
            fixture.main {
                assertTrue(status.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(beforeDetails + 1, fixture.detailCalls)
                assertEquals(beforeRetry, fixture.fallbackCalls)
            }
            for (label in listOf("Previous match", "Next match")) {
                val action = reveal(label)
                fixture.main { assertTrue(fixture.bounds(action).top >= fixture.bounds(status).bottom) }
            }
            val retry = reveal("Retry search")
            fixture.main {
                assertTrue(fixture.bounds(retry).top >= fixture.bounds(status).bottom)
                assertTrue(retry.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(beforeRetry + 1, fixture.fallbackCalls)
                assertEquals(beforeDetails + 1, fixture.detailCalls)
                editor.requestRectangleOnScreen(Rect(0, 0, editor.width, editor.height), true)
                assertSame(editor, fixture.editor())
                assertSame(parent, editor.parent)
                assertTrue(editor.hasFocus())
                assertEquals(1, editor.selectionStart)
                assertEquals(4, editor.selectionEnd)
                assertTrue(fixture.queries.isEmpty())
            }
        }
        assertFailureFeedbackAcrossPalettes(fixture)
    }

    private fun assertFailureFeedbackAcrossPalettes(fixture: Fixture) {
        val query = "needle"
        val failure = "Index failed"
        val backdrop = 0xff808080.toInt()
        lateinit var initial: NativeReaderPalette
        fixture.main { activity ->
            initial = NativeReaderTheme.palette(activity, AppTheme.LIGHT).copy(accent = 0xffb00020.toInt())
            fixture.bar.layoutDirection = View.LAYOUT_DIRECTION_LTR
            fixture.bar.layoutParams = (fixture.bar.layoutParams as FrameLayout.LayoutParams).apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }
        val rebound = initial.copy(accent = 0xff008060.toInt())
        for (stacked in listOf(true, false)) {
            fixture.resize(if (stacked) 280 else fixture.wideWidthDp())
            fixture.main { fixture.bar.applyPalette(initial) }
            fixture.bind(query, "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
                failureDetails = failure)
            fixture.await { fixture.root.hasWindowFocus() && !fixture.bar.isLayoutRequested }
            lateinit var status: View
            lateinit var ripple: RippleDrawable
            lateinit var focusedState: IntArray
            lateinit var references: List<RippleDrawable>
            lateinit var copies: List<RippleDrawable>
            lateinit var activeDetails: () -> Unit
            var detailCalls = 0
            var fallbackCalls = 0
            fixture.main {
                status = requireNotNull(fixture.visible("Search failure details"))
                val bounds = fixture.bounds(status)
                val editorBounds = fixture.bounds(fixture.editor())
                if (stacked) assertTrue(bounds.top >= editorBounds.bottom)
                else assertTrue(overlapsVertically(bounds, editorBounds))
                assertTrue(status.width >= fixture.dp(48) && status.height >= fixture.dp(48))
                // The wide fixture can extend past the display at 2x font. Bring the inline slot onscreen.
                fixture.bar.translationX = minOf(0, fixture.root.width - bounds.right).toFloat()
                assertTrue(status.isAttachedToWindow)
                val visible = Rect()
                assertTrue(status.getLocalVisibleRect(visible))
                assertEquals(Rect(0, 0, status.width, status.height), visible)
                assertTrue(status.requestFocusFromTouch())
                ripple = status.foreground as RippleDrawable
                focusedState = ripple.state.copyOf()
                assertTrue(focusedState.contains(android.R.attr.state_focused))
                detailCalls = fixture.detailCalls
                fallbackCalls = fixture.fallbackCalls

                fun mountedCopy() =
                    requireNotNull(ripple.constantState).newDrawable(status.resources).mutate() as RippleDrawable
                val staleCopy = mountedCopy()
                fixture.bar.applyPalette(rebound)
                assertSame(status, fixture.visible("Search failure details"))
                assertSame(ripple, status.foreground)
                assertTrue(status.isFocused)
                assertArrayEquals(focusedState, ripple.state)
                copies = listOf(staleCopy, mountedCopy())
                references = listOf(initial, rebound).map { palette ->
                    val style = ControlStyle(status.context, NativeControlStyle(palette).palette)
                    RippleDrawable(style.rippleColors(), null, style.shape(Color.WHITE))
                }
            }
            val (initialReference, reboundReference, staleFeedback, reboundFeedback) =
                awaitFindFeedback(fixture, references, copies, focusedState, backdrop)
            assertNotEquals("Initial focused reference must paint visible feedback", backdrop, initialReference)
            assertNotEquals("Rebound focused reference must paint visible feedback", backdrop, reboundReference)
            assertNotEquals("The two app palettes must paint different feedback", initialReference, reboundReference)
            assertEquals("The initial mounted ripple must paint the initial app feedback", initialReference, staleFeedback)
            assertNotEquals("The stale ripple must fail the rebound color check", reboundReference, staleFeedback)
            assertEquals("The retained ripple must paint the rebound app feedback", reboundReference, reboundFeedback)
            fixture.main {
                assertSame(status, fixture.visible("Search failure details"))
                assertSame(ripple, status.foreground)
                assertTrue(status.isFocused)
                assertArrayEquals(focusedState, ripple.state)
                assertEquals("Rebinding a focused action must not activate it", detailCalls, fixture.detailCalls)
                assertTrue(status.performClick())
                assertEquals(++detailCalls, fixture.detailCalls)
                activeDetails = fixture.bar.captureFailureDetails()
            }
            fixture.bind(query, "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
                active = false, failureDetails = failure)
            fixture.main {
                assertSame(status, fixture.visible("Search failure details"))
                assertNull("Inactive details must discard feedback", status.foreground)
                assertFalse(status.isClickable || status.isFocusable)
                activeDetails()
                assertEquals(detailCalls, fixture.detailCalls)
            }
            fixture.bind(query, "Unavailable", enabled = false, unavailable = true, retryAvailable = true,
                failureDetails = failure)
            fixture.main {
                assertSame(status, fixture.visible("Search failure details"))
                assertNotNull(status.foreground)
                activeDetails()
                assertEquals("Reactivation must not revive the retired action", detailCalls, fixture.detailCalls)
                activeDetails = fixture.bar.captureFailureDetails()
            }
            fixture.bind(query, "1 / 1")
            fixture.main {
                assertTrue(status.isShown)
                assertNull("Ordinary results must discard failure feedback", status.foreground)
                assertFalse(status.isClickable || status.isFocusable)
                assertNull(fixture.visible("Search failure details"))
                activeDetails()
                assertEquals(detailCalls, fixture.detailCalls)
                assertEquals(fallbackCalls, fixture.fallbackCalls)
                assertTrue(fixture.queries.isEmpty())
            }
        }
    }

    /** Sample only test-owned drawables over the same fixed backing. */
    private fun awaitFindFeedback(fixture: Fixture, references: List<RippleDrawable>, copies: List<RippleDrawable>,
        state: IntArray, backdrop: Int): List<Int> {
        val ripples = references + copies
        val bitmap = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val centerX = bitmap.width / 2
        val centerY = bitmap.height / 2
        var previous = emptyList<Int>()
        var stableSince = 0L
        var stableReads = 0
        try {
            fixture.main {
                for (ripple in ripples) {
                    ripple.setBounds(0, 0, bitmap.width, bitmap.height)
                    ripple.setHotspotBounds(0, 0, bitmap.width, bitmap.height)
                    ripple.setHotspot(centerX.toFloat(), centerY.toFloat())
                    ripple.state = state
                }
            }
            // A patterned focus animation starts during the first draw. Reuse each drawable
            // and let the main loop advance its animation between polls.
            fixture.await {
                val pixels = ripples.map { ripple ->
                    bitmap.eraseColor(backdrop)
                    ripple.draw(canvas)
                    bitmap.getPixel(centerX, centerY)
                }
                val now = SystemClock.uptimeMillis()
                if (pixels == previous) {
                    stableReads++
                } else {
                    previous = pixels
                    stableSince = now
                    stableReads = 1
                }
                stableReads >= 3 && now - stableSince >= 120L &&
                    pixels.take(references.size).all { it != backdrop }
            }
            return previous
        } finally {
            try {
                fixture.scenario.onActivity {
                    ripples.forEach { it.setVisible(false, false) }
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun withBar(fontScale: Float? = null, block: (Fixture) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            val fixture = Fixture(scenario)
            try {
                fixture.main { activity ->
                    fixture.root = FrameLayout(activity)
                    val context = if (fontScale == null) activity else {
                        val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                            this.fontScale = fontScale
                        })
                        object : ContextWrapper(activity) { override fun getResources(): Resources = configured.resources }
                    }
                    fixture.bar = NativeReaderFindBar(context)
                    fixture.root.addView(fixture.bar, FrameLayout.LayoutParams(fixture.dp(560), ViewGroup.LayoutParams.WRAP_CONTENT))
                    activity.setContentView(fixture.root)
                }
                block(fixture)
            } finally {
                // Teardown must still release focus and popup ownership after an assertion/deadline failure.
                scenario.onActivity { fixture.cleanup() }
            }
        }
    }

    private inner class Fixture(val scenario: ActivityScenario<ReaderTestActivity>) {
        lateinit var root: FrameLayout
        lateinit var bar: NativeReaderFindBar
        var allowed = true
        val queries = mutableListOf<String>()
        val steps = mutableListOf<Int>()
        var fallbackCalls = 0
        var detailCalls = 0
        fun cleanup() {
            if (::bar.isInitialized) bar.release()
            if (::root.isInitialized) root.removeAllViews()
        }
        fun main(action: (ReaderTestActivity) -> Unit) {
            deadline.check()
            scenario.onActivity { activity -> activity.verifyTestDisplay(); action(activity) }
        }
        fun bind(query: String, count: String, enabled: Boolean = true, unavailable: Boolean = false,
            fallbackAvailable: Boolean = false, retryAvailable: Boolean = false, active: Boolean = true,
            failureDetails: String? = null) = main {
            bar.bind(query, count, enabled, unavailable, fallbackAvailable, retryAvailable, active,
                { allowed }, { queries.add(it) }, { steps.add(it) }, {}, { fallbackCalls++ },
                failureDetails = failureDetails, onDetails = { detailCalls++ })
        }
        fun resize(widthDp: Int) {
            main { bar.layoutParams = (bar.layoutParams as FrameLayout.LayoutParams).apply { width = dp(widthDp) } }
            await { bar.width == dp(widthDp) && bar.height > 0 && !bar.isLayoutRequested }
        }
        fun await(condition: () -> Boolean) {
            val end = deadline.conditionDeadline()
            while (true) {
                deadline.check(end)
                var ready = false
                main { ready = condition() }
                if (ready) return
                SystemClock.sleep(20)
            }
        }
        fun editor(): EditText = all(bar).filterIsInstance<EditText>().single { it.contentDescription == "Find in document" }
        fun visible(label: String): View? = all(bar).singleOrNull { it.isShown && it.contentDescription == label }
        fun bounds(view: View): Rect = Rect(0, 0, view.width, view.height).also { bar.offsetDescendantRectToMyCoords(view, it) }
        fun dp(value: Int): Int = (value * bar.resources.displayMetrics.density + .5f).toInt()
        fun wideWidthDp(): Int = maxOf(560, kotlin.math.ceil(480 * bar.resources.configuration.fontScale.coerceAtLeast(1f)).toInt())
        fun assertLayout(stacked: Boolean, count: String) {
            val editor = bounds(editor())
            val resultView = all(bar).filterIsInstance<TextView>().single { it.isShown && it.text.toString() == count }
            val result = bounds(resultView)
            assertTrue("The result count has real painted space", result.width() > 0 && result.height() > 0)
            assertTrue("The result count is inside the constrained bar", result.left >= 0 && result.top >= 0 &&
                result.right <= bar.width && result.bottom <= bar.height)
            val readableWidth = kotlin.math.ceil(resultView.paint.measureText(count)).toInt() +
                resultView.compoundPaddingLeft + resultView.compoundPaddingRight
            assertTrue("The short count has readable width before the deliberate ellipsis limit", result.width() >= minOf(dp(80), readableWidth))
            val previous = bounds(requireNotNull(visible("Previous match")))
            val next = bounds(requireNotNull(visible("Next match")))
            val close = bounds(requireNotNull(visible("Close search")))
            assertTrue("Close remains with the editor", overlapsVertically(editor, close))
            if (stacked) {
                assertTrue("Narrow result count moves below the field", result.top >= editor.bottom)
                assertTrue("Narrow navigation moves with the result count", previous.top >= editor.bottom)
                assertTrue(overlapsVertically(result, previous))
            } else {
                assertTrue("Wide result count remains inside the field row", overlapsVertically(editor, result))
                assertTrue(overlapsVertically(editor, previous))
                assertTrue("Inline count is before navigation", beforeInReadingOrder(result, previous))
                assertTrue("Inline count is bounded", result.width() <= dp(80))
                var field: View = editor()
                while (field !== bar && resultView !in all(field)) field = field.parent as View
                assertNotSame("The inline count belongs to the editor's field container", bar, field)
                assertTrue("The enclosing field must not clip the count", bounds(field).contains(result))
            }
            assertTrue(overlapsVertically(previous, next))
            assertTrue(beforeInReadingOrder(previous, next))
            (listOf("Previous match", "Next match", "Close search") +
                listOf("Search options", "Retry search", "Search text instead").filter { visible(it) != null }).forEach { label ->
                val action = requireNotNull(visible(label))
                val rect = bounds(action)
                assertTrue("$label keeps a 48dp target", action.width >= dp(48) && action.height >= dp(48))
                assertTrue("$label is contained in the constrained bar", rect.left >= 0 && rect.top >= 0 && rect.right <= bar.width && rect.bottom <= bar.height)
                assertTrue("$label remains keyboard-focusable", action.isFocusable)
                assertTrue("$label uses an icon rather than a full text label", all(action).filterIsInstance<TextView>().all { it.text.isNullOrEmpty() })
                val image = Bitmap.createBitmap(action.width, action.height, Bitmap.Config.ARGB_8888)
                try {
                    action.draw(Canvas(image))
                    val cx = image.width / 2
                    val cy = image.height / 2
                    assertTrue("$label paints an icon inside its touch target", (cy - dp(10)..cy + dp(10)).any { y ->
                        (cx - dp(10)..cx + dp(10)).any { x -> image.getPixel(x, y) ushr 24 != 0 }
                    })
                } finally { image.recycle() }
            }
        }
        private fun beforeInReadingOrder(first: Rect, second: Rect): Boolean =
            if (bar.layoutDirection == View.LAYOUT_DIRECTION_RTL) first.left >= second.right else first.right <= second.left
    }

    private fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
    private fun overlapsVertically(first: Rect, second: Rect) = first.top < second.bottom && second.top < first.bottom
}

internal fun searchTextFallbackRow(root: View): View {
    fun paragraph(view: View): ParagraphView? {
        if (view is ParagraphView && view.getText() == "Search text instead") return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            paragraph(view.getChildAt(index))?.let { return it }
        }
        return null
    }
    return requireNotNull(paragraph(root)) { "Search text instead menu item" }.parent as View
}

/** NativeMenuRowView groups its exposed ParagraphView; its own node need not repeat the caption. */
internal fun searchTextFallbackAccessibility(row: View, label: ParagraphView, observation: JSONObject = JSONObject()): JSONObject {
    val expected = "Search text instead"
    observation.put("status", "pending_node_contract").put("directPhysicalParent", label.parent === row)
        .put("directAccessibilityParent", label.parentForAccessibility === row)
        .put("rowImportant", row.isImportantForAccessibility).put("labelImportant", label.isImportantForAccessibility)
    check(row.isAttachedToWindow && label.isAttachedToWindow && row.isShown && label.isShown)
    check(label.parent === row && label.parentForAccessibility === row)
    check(row.rootView === label.rootView && row.windowToken === label.windowToken)
    check(row.isImportantForAccessibility && label.isImportantForAccessibility)
    // This fixture uses native direct-child semantics. Do not infer a virtual provider's name.
    check(row.accessibilityNodeProvider == null && label.accessibilityNodeProvider == null)
    check(label.getText() == expected)
    val node = checkNotNull(row.createAccessibilityNodeInfo())
    try {
        val caption = checkNotNull(label.createAccessibilityNodeInfo())
        try {
            return searchTextFallbackNodeWitness(row.isEnabled, node, caption, observation)
        } finally { @Suppress("DEPRECATION") caption.recycle() }
    } finally { @Suppress("DEPRECATION") node.recycle() }
}

/** Borrows completed nodes; the normal witness and negative cases each own their recycling. */
private fun searchTextFallbackNodeWitness(rowEnabled: Boolean, node: AccessibilityNodeInfo,
    caption: AccessibilityNodeInfo, observation: JSONObject): JSONObject {
    val expected = "Search text instead"
    val rowBounds = Rect().also(node::getBoundsInScreen)
    val labelBounds = Rect().also(caption::getBoundsInScreen)
    observation.put("status", "pending_node_contract").put("enabled", node.isEnabled)
        .put("rowNodeVisible", node.isVisibleToUser).put("rowNodeClickable", node.isClickable)
        .put("class", node.className?.toString()).put("screenReaderFocusable", node.isScreenReaderFocusable)
        .put("accessibleChildCount", node.childCount).put("rowOwnText", node.text?.toString() ?: JSONObject.NULL)
        .put("rowOwnDescription", node.contentDescription?.toString() ?: JSONObject.NULL)
        .put("labelNodeText", caption.text?.toString() ?: JSONObject.NULL)
        .put("labelNodeDescription", caption.contentDescription?.toString() ?: JSONObject.NULL)
        .put("labelNodeVisible", caption.isVisibleToUser).put("labelNodeEnabled", caption.isEnabled)
        .put("labelNodeScreenReaderFocusable", caption.isScreenReaderFocusable)
        .put("labelNodeFocusable", caption.isFocusable).put("labelNodeClickable", caption.isClickable)
        .put("labelClass", caption.className?.toString()).put("rowNodeBounds", rowBounds.toShortString())
        .put("labelNodeBounds", labelBounds.toShortString())
    check(node.isVisibleToUser && node.isEnabled == rowEnabled && rowEnabled && node.isClickable)
    check(node.isScreenReaderFocusable && node.childCount > 0)
    check(node.contentDescription.isNullOrBlank() || node.contentDescription.toString() == expected)
    check(node.text.isNullOrBlank() || node.text.toString() == expected)
    check(caption.isVisibleToUser && caption.isEnabled && caption.text?.toString() == expected)
    check(caption.contentDescription.isNullOrBlank() || caption.contentDescription.toString() == expected)
    check(!caption.isScreenReaderFocusable && !caption.isFocusable && !caption.isClickable)
    check(!labelBounds.isEmpty && rowBounds.contains(labelBounds))
    return observation.put("status", "node_contract_passed").put("label", caption.text.toString())
        .put("nameSource", "direct_accessibility_child_of_screen_reader_group")
}
