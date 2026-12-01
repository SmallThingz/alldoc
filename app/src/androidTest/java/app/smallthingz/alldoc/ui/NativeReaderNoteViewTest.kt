package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.widget.LinearLayout
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.animation.view.ViewColorTransition
import android.content.ClipboardManager
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.view.View
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeTextStyle
import smallthingz.ui.text.TextStyle
import smallthingz.ui.text.font.FontWeight
import smallthingz.ui.unit.Density
import smallthingz.ui.unit.sp
import android.text.Selection
import android.text.Spannable
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import smallthingz.ui.components.NativeMaterialButtonView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeReaderNoteViewTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun unchangedNoteKeepsSelectionAndInactiveOrChangedNoteClearsIt() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                activity.setContentView(row)
                bind(row, "A selectable note")
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val text = row.getChildAt(1) as TextView
                Selection.setSelection(text.text as Spannable, 2, 7)
                bind(row, "A selectable note")
                assertEquals(2, text.selectionStart)
                assertEquals(7, text.selectionEnd)
                bind(row, "A selectable note", active = false)
                assertEquals(-1, text.selectionStart)
                assertFalse(text.isEnabled)
                assertFalse(text.onTextContextMenuItem(android.R.id.copy))
                bind(row, "A different note")
                assertEquals("A different note", text.text.toString())
                assertEquals(-1, text.selectionStart)
            }
        }
    }

    @Test fun pageActionFollowsCurrentBindingAndCannotRunWhenBlockedDetachedOrReleased() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            lateinit var host: FrameLayout
            var allowed = true
            val pages = mutableListOf<Int>()
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                host = FrameLayout(activity).apply { addView(row) }
                activity.setContentView(host)
                bind(row, "First note", page = 1, allowed = { allowed }, onPage = pages::add)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val action = row.getChildAt(2) as NativeMaterialButtonView
                assertTrue(action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(listOf(1), pages)
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                bind(row, "Second note", page = 2, allowed = { allowed }, onPage = pages::add)
                action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                assertEquals(listOf(1), pages)
                assertEquals("Page 3", action.label.getText())
                allowed = false
                action.performClick()
                assertEquals(listOf(1), pages)
                allowed = true
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                bind(row, "Second note", page = 2, allowed = { allowed }, onPage = pages::add)
                assertTrue(action.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                assertEquals(listOf(1, 2), pages)
                host.removeView(row)
                action.performClick()
                assertEquals(listOf(1, 2), pages)
                host.addView(row)
                row.release()
                action.performClick()
                assertEquals(listOf(1, 2), pages)
            }
        }
    }

    @Test fun stoppedOwnerCannotCopyOrNavigateThroughRetainedViews() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            val pages = mutableListOf<Int>()
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                activity.setContentView(row)
                bind(row, "A selected note", page = 1, onPage = { pages.add(it) })
                Selection.setSelection((row.getChildAt(1) as TextView).text as Spannable, 0, 4)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity {
                assertFalse((row.getChildAt(1) as TextView).onTextContextMenuItem(android.R.id.copy))
                row.getChildAt(2).performClick()
                assertTrue(pages.isEmpty())
            }
        }
    }

    @Test fun retainedTypographyUsesSharedDensityAndKeepsSelectionCopyAndPageAction() {
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            lateinit var configured: MutableContextWrapper
            val pages = mutableListOf<Int>()
            val note = "Selectable note\nSecond line"
            scenario.onActivity { activity ->
                configured = MutableContextWrapper(activity.createConfigurationContext(
                    Configuration(activity.resources.configuration).apply { fontScale = 1f }))
                row = NativeReaderNoteView(configured)
                activity.setContentView(row)
                bind(row, note, page = 1, onPage = pages::add)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                val body = row.getChildAt(1) as TextView
                assertTrue(body.isTextSelectable)
                Selection.setSelection(body.text as Spannable, 0, 10)
            }
            // Same retained children, including a return to the original scale: no stale metrics.
            for (scale in listOf(1f, 1.5f, 2f, 1f)) {
                scenario.onActivity { activity ->
                    val configuration = Configuration(activity.resources.configuration).apply { fontScale = scale }
                    configured.setBaseContext(activity.createConfigurationContext(configuration))
                    row.dispatchConfigurationChanged(configuration)
                    bind(row, note, page = 1, onPage = pages::add)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val palette = nativeSystemControlPalette(configured)
                    fun assertText(actual: TextView, style: NativeTextStyle) {
                        val reference = NativeText(configured, palette, style).apply { text = actual.text.toString() }
                        reference.measure(View.MeasureSpec.makeMeasureSpec(actual.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        assertEquals("Shared text size at $scale", reference.textSize, actual.textSize, .01f)
                        assertEquals("Shared leading at $scale", reference.lineHeight, actual.lineHeight)
                        assertEquals("Shared spacing at $scale", reference.letterSpacing, actual.letterSpacing, .0001f)
                        assertEquals(reference.baseline, actual.baseline)
                    }
                    val label = row.getChildAt(0) as TextView
                    val body = row.getChildAt(1) as TextView
                    assertText(label, NativeTextStyle(12f, 16f, 500, letterSpacingSp = .5f))
                    assertText(body, NativeTextStyle(14f, 20f, letterSpacingSp = .25f))
                    assertEquals(with(Density(configured)) { 14.sp.toPx() }, body.textSize, .01f)
                    assertEquals(0, body.selectionStart)
                    assertEquals(10, body.selectionEnd)
                    val action = row.getChildAt(2) as NativeMaterialButtonView
                    val reference = readerAction(configured, "Page 2", palette,
                        typography = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)) {}
                    try {
                        val width = View.MeasureSpec.makeMeasureSpec(row.width, View.MeasureSpec.AT_MOST)
                        val height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                        reference.measure(width, height)
                        action.measure(width, height)
                        assertEquals("Shared action width at $scale", reference.measuredWidth, action.measuredWidth)
                        assertEquals("Shared action height at $scale", reference.measuredHeight, action.measuredHeight)
                        assertEquals(reference.label.baseline, action.label.baseline)
                    } finally { reference.close() }
                    val clipboard = it.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val previous = clipboard.primaryClip
                    try {
                        assertTrue(body.onTextContextMenuItem(android.R.id.copy))
                        assertEquals("Selectable", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    } finally {
                        if (previous == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previous)
                    }
                    // Copy may end platform selection mode; arm the next configuration transition explicitly.
                    Selection.setSelection(body.text as Spannable, 0, 10)
                    assertTrue(action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                }
            }
            assertEquals(listOf(1, 1, 1, 1), pages)
        }
    }

    @Test fun dividerOwnsSharedForegroundAndRebindsWithoutChangingSiblingOrSelection() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            lateinit var sibling: NativeReaderNoteView
            scenario.onActivity { activity ->
                row = NativeReaderNoteView(activity)
                sibling = NativeReaderNoteView(activity)
                activity.setContentView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(row); addView(sibling)
                })
                val controls = nativeSystemControlPalette(activity).copy(surfacePreset = NativeGrainPreset(0f, 0f))
                row.bind("Author", "Selectable note", null, true, { true }, {}, Color.BLACK, Color.DKGRAY,
                    Color.BLUE, Color.GRAY, dividerPalette = controls)
                sibling.bind("Sibling", "Other note", null, true, { true }, {}, Color.BLACK, Color.DKGRAY,
                    Color.BLUE, Color.CYAN, dividerPalette = controls)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val divider = row.getChildAt(3)
                val other = sibling.getChildAt(3)
                val originalBackground = divider.background
                val siblingBackground = other.background
                val geometry = listOf(divider.width, divider.height, divider.top, divider.left)
                val siblingPixels = noteDividerPixels(other)
                val body = row.getChildAt(1) as TextView
                Selection.setSelection(body.text as Spannable, 0, 10)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, divider.importantForAccessibility)
                assertFalse(divider.isClickable)
                for ((intensity, fill) in listOf(0f to Color.GRAY, .5f to Color.GRAY,
                    0f to Color.GRAY, .5f to Color.LTGRAY, .5f to Color.TRANSPARENT)) {
                    val controls = nativeSystemControlPalette(activity).copy(surfacePreset = NativeGrainPreset(0f, intensity))
                    row.bind("Author", "Selectable note", null, true, { true }, {}, Color.BLACK, Color.DKGRAY,
                        Color.BLUE, fill, dividerPalette = controls)
                    assertSame("Rebinding retains the shared drawable", originalBackground, divider.background)
                    assertTrue(divider.background is NoiseDrawable)
                    assertSame(siblingBackground, other.background)
                    assertArrayEquals("No shared-paint mutation of sibling", siblingPixels, noteDividerPixels(other))
                    assertEquals(geometry, listOf(divider.width, divider.height, divider.top, divider.left))
                    assertEquals(0, body.selectionStart)
                    assertEquals(10, body.selectionEnd)
                    val actual = noteDividerPixels(divider)
                    val reference = View(activity).apply {
                        background = AllDocAppearance.foregroundDrawable(fill, controls)
                        layout(0, 0, divider.width, divider.height)
                    }
                    assertArrayEquals("Exact common drawable output", noteDividerPixels(reference), actual)
                    if (intensity == 0f || fill == Color.TRANSPARENT) {
                        assertTrue("Flat/transparent policy keeps exact fill", actual.all { it == fill })
                    } else {
                        assertTrue("Opaque divider itself must paint grain without parent help", actual.toSet().size > 1)
                    }
                }
            }
        }
    }

    @Test fun metadataAndPageLabelRebindForegroundWhileNoteBodyStaysFlat() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario ->
            lateinit var row: NativeReaderNoteView
            lateinit var flat: ControlPalette
            lateinit var noisy: ControlPalette
            lateinit var expectedMetadata: IntArray
            lateinit var expectedPage: IntArray
            lateinit var bodyPixels: IntArray
            val metadata = "Metadata WWWMMM"
            val text = "Selectable note body"
            val labelInk = Color.rgb(61, 91, 121)
            val actionInk = Color.rgb(33, 83, 133)
            fun bindPolicy(policy: ControlPalette) {
                row.bind(metadata, text, 1, true, { true }, {}, Color.DKGRAY, labelInk,
                    actionInk, Color.GRAY, documentId = 7L, dividerPalette = policy)
            }
            fun settle(action: NativeMaterialButtonView): ViewColorTransition {
                val motion = NativeMaterialButtonView::class.java.getDeclaredField("colorMotion")
                    .apply { isAccessible = true }.get(action) as ViewColorTransition
                motion.doFrame(Long.MAX_VALUE)
                return motion
            }
            fun fit(reference: View, actual: View) {
                reference.measure(View.MeasureSpec.makeMeasureSpec(actual.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(actual.height, View.MeasureSpec.EXACTLY))
                reference.layout(0, 0, actual.width, actual.height)
            }
            scenario.onActivity { activity ->
                flat = nativeSystemControlPalette(activity).copy(surfacePreset = NativeGrainPreset(0f, 0f))
                noisy = flat.copy(surfacePreset = NativeGrainPreset(0f, .5f))
                row = NativeReaderNoteView(activity)
                activity.setContentView(row)
                bindPolicy(flat)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val label = row.getChildAt(0) as TextView
                val body = row.getChildAt(1) as TextView
                val action = row.getChildAt(2) as NativeMaterialButtonView
                settle(action)
                val referenceLabel = NativeText(activity, flat,
                    NativeTextStyle(12f, 16f, 500, letterSpacingSp = .5f)).apply {
                    this.text = metadata
                    setTextColor(labelInk)
                }
                fit(referenceLabel, label)
                expectedMetadata = noteDividerPixels(referenceLabel)
                val referenceAction = readerAction(activity, "Page 2", flat,
                    typography = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)) {}
                try {
                    referenceAction.bind("Page 2", true, Color.TRANSPARENT, actionInk)
                    settle(referenceAction)
                    fit(referenceAction, action)
                    expectedPage = noteDividerPixels(referenceAction.label)
                } finally { referenceAction.close() }
                assertTrue(body.isTextSelectable)
                Selection.setSelection(body.text as Spannable, 0, 10)
                bodyPixels = noteDividerPixels(body)
            }
            fun assertGrain(flatPixels: IntArray, actual: IntArray, ink: Int) {
                assertEquals(flatPixels.size, actual.size)
                val interior = flatPixels.indices.filter { flatPixels[it] == ink && Color.alpha(flatPixels[it]) == 255 }
                assertTrue("Independent flat glyph has opaque interior", interior.size >= 8)
                assertTrue("Retained control glyph itself paints foreground grain",
                    interior.count { actual[it] != ink } >= 2 && interior.map { actual[it] }.toSet().size > 1)
                for (index in flatPixels.indices) assertEquals("Grain preserves glyph coverage",
                    Color.alpha(flatPixels[index]), Color.alpha(actual[index]))
            }
            for ((policy, textured) in listOf(flat to false, noisy to true, flat to false)) {
                scenario.onActivity { bindPolicy(policy) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val label = row.getChildAt(0) as TextView
                    val body = row.getChildAt(1) as TextView
                    val action = row.getChildAt(2) as NativeMaterialButtonView
                    val motion = settle(action)
                    assertEquals("Caller metadata ink remains explicit", labelInk, label.currentTextColor)
                    assertEquals("Caller page ink remains the settled target", actionInk, motion.color(1))
                    assertEquals(Color.DKGRAY, body.currentTextColor)
                    assertEquals(0, body.selectionStart)
                    assertEquals(10, body.selectionEnd)
                    assertArrayEquals("Document-note pixels must not acquire control grain", bodyPixels, noteDividerPixels(body))
                    val actualLabel = noteDividerPixels(label)
                    val actualPage = noteDividerPixels(action.label)
                    if (textured) {
                        assertGrain(expectedMetadata, actualLabel, labelInk)
                        assertGrain(expectedPage, actualPage, actionInk)
                    } else {
                        assertArrayEquals("Metadata returns to exact independent flat glyphs", expectedMetadata, actualLabel)
                        assertArrayEquals("Page action returns to exact independent flat glyphs", expectedPage, actualPage)
                    }
                }
            }
        }
    }

    private fun bind(row: NativeReaderNoteView, text: String, page: Int? = null, active: Boolean = true,
        allowed: () -> Boolean = { true }, onPage: (Int) -> Unit = {}) {
        row.bind("Author", text, page, active, allowed, onPage, Color.BLACK, Color.DKGRAY,
            Color.BLUE, Color.GRAY)
    }
}

/** Draw only the existing divider, so parent background grain cannot satisfy the oracle. */
internal fun noteDividerPixels(view: View): IntArray {
    require(view.width > 0 && view.height > 0)
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    try {
        view.draw(Canvas(bitmap))
        return IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }
    } finally { bitmap.recycle() }
}
