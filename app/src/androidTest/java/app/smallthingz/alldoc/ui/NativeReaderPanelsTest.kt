package app.smallthingz.alldoc.ui

import android.net.Uri
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.EditText
import android.widget.TextView
import android.os.Bundle
import android.os.SystemClock
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.TextPosition
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.R
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeSlider
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeMaterialSwitchView
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeSwatchGrid
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeToggleRow

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class NativeReaderPanelsTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun documentModifier(root: View, label: String): NativeToggleRow = descendants(root).filterIsInstance<NativeToggleRow>()
        .single { row -> descendants(row).any { it.contentDescription == "Document $label" } }

    private fun modifierChecked(row: NativeToggleRow): Boolean {
        row.requestRectangleOnScreen(android.graphics.Rect(0, 0, row.width, row.height), true)
        val info = requireNotNull(row.createAccessibilityNodeInfo())
        return try {
            assertTrue("The row exposes the checked Switch state", info.isCheckable)
            info.isChecked
        } finally { @Suppress("DEPRECATION") info.recycle() }
    }

    @Test fun exportDismissesBeforeDispatchAndRetiredActionCannotRunAgain(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val file = File(fixture.context.root, "native-panel.md").apply { writeText("Panel export fixture\n") }
        fixture.launch()
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.info != null && !it.loading && it.canExport }
        launchReaderTestActivity().use { scenario ->
            val events = mutableListOf<String>()
            lateinit var panels: NativeReaderPanels
            scenario.onActivity { activity ->
                panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId,
                    { events.add("dismiss") }, {}, { events.add("export") }, { events.add("print") })
                panels.show("export")
            }
            val reader = fixture.reader
            fun rows() = descendants(requireNotNull(panels.currentDialog).contentRoot).filterIsInstance<NativeSettingsRow>().toList()
            fun labels() = rows().map { it.titleView.text.toString() }
            val allLabels = listOf("Print to PDF", "Text", "JSON", "Page image")
            // Drive the same model property that receives late page warnings, without scheduling a page render.
            val setInfo = ReaderModel::class.java.getDeclaredMethod("setInfo", DocumentInfo::class.java).apply { isAccessible = true }
            fun bindInfo(value: DocumentInfo?) {
                setInfo.invoke(reader, value)
                panels.bind(true)
            }
            lateinit var initial: DocumentInfo
            lateinit var panel: NativeReaderPanels.ReaderPanelDialog
            lateinit var window: android.view.Window
            lateinit var focusedText: NativeSettingsRow
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                initial = requireNotNull(reader.info)
                assertEquals(allLabels, labels())
                panel = requireNotNull(panels.currentDialog)
                window = requireNotNull(panel.window)
                focusedText = rows().single { it.titleView.text == "Text" }
                assertTrue(nativeTestRequestFocus(focusedText))
                assertSame(focusedText, window.decorView.findFocus())
                val warned = initial.copy(warnings = initial.warnings + "Late page warning")
                bindInfo(warned)
                assertEquals(warned, reader.info)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                assertSame(panel, panels.currentDialog)
                assertSame(window, panels.currentDialog?.window)
                assertSame(focusedText, rows().single { it.titleView.text == "Text" })
                assertSame(focusedText, window.decorView.findFocus())
                val noText = requireNotNull(reader.info).copy(textAvailable = false)
                try {
                    bindInfo(noText)
                    val withoutText = allLabels - "Text"
                    assertEquals(withoutText, labels())
                    bindInfo(null)
                    assertTrue(rows().isEmpty())
                    bindInfo(noText)
                    assertEquals(withoutText, labels())
                } finally { bindInfo(initial) }
                assertEquals(allLabels, labels())
                try {
                    assertNotNull(reader.prepareExport(ReaderModel.ExportKind.JSON))
                    assertFalse(reader.canExport)
                    panels.bind(true)
                    assertEquals(allLabels, labels())
                    assertTrue(rows().none { it.isEnabled })
                } finally { reader.discardPendingExport() }
                panels.bind(true)
                assertTrue(reader.canExport)
                assertEquals(allLabels, labels())
                assertTrue(rows().all { it.isEnabled })
            }
            scenario.onActivity {
                val text = WindowInspector.getGlobalWindowViews().asSequence().filter { it.isShown }
                    .flatMap(::descendants).filterIsInstance<NativeSettingsRow>().first { it.titleView.text == "Text" }
                assertTrue(text.performClick())
                text.performClick()
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var complete = false
            while (!complete && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { complete = events.size >= 2 }
                if (!complete) SystemClock.sleep(20)
            }
            scenario.onActivity {
                assertEquals("Dismiss precedes one export; retired action cannot run twice", listOf("dismiss", "export"), events)
                panels.dispose()
            }
        }
        Unit
    }

    @Test fun appearanceChoicesRemainReachableAndKeepEarlierSelections(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        var initialRoughness = 0
        fixture.act {
            initialRoughness = it.appearanceForControls.paperRoughness
            it.setAppearance(it.appearanceForControls.copy(paper = false, tint = false, imageTreatment = ImageTreatment.RECOLOR))
        }
        fixture.await { !it.appearanceForControls.paper && !it.appearanceForControls.tint &&
            it.appearanceForControls.imageTreatment == ImageTreatment.RECOLOR }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            var dismissals = 0
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                val context = object : ContextWrapper(activity) {
                    override fun getResources(): Resources = scaled.resources
                }
                panels = NativeReaderPanels(context, fixture.reader, fixture.reader.documentId, { dismissals++ }, {}, {}, {})
                panels.show("appearance")
                val density = activity.resources.displayMetrics.density
                requireNotNull(panels.currentDialog?.window).setLayout((320 * density).toInt(), (240 * density).toInt())
            }
            fun nodes(): List<View> = descendants(requireNotNull(panels.currentDialog?.window?.decorView)).toList()
            fun sharedScroll(): ScrollView {
                val scroll = requireNotNull(panels.currentDialog?.bodyScrollView)
                assertSame("Appearance has one platform scroll owner in the reader sheet",
                    scroll, nodes().filterIsInstance<ScrollView>().single())
                return scroll
            }
            fun choice(label: String): View? = nodes().firstOrNull { view ->
                if (!view.isShown) false else {
                    val info = view.createAccessibilityNodeInfo() ?: return@firstOrNull false
                    try {
                        info.isCheckable && (info.text?.toString() == label || info.contentDescription?.toString() == label)
                    } finally { @Suppress("DEPRECATION") info.recycle() }
                }
            }
            fun assertChecked(label: String) {
                val info = requireNotNull(choice(label)) { "Appearance choice $label is missing" }.createAccessibilityNodeInfo()
                try {
                    assertTrue("$label remains an accessible single choice", info.isCheckable)
                    assertEquals("android.widget.RadioButton", info.className.toString())
                    assertTrue("$label reports the selected state", info.isChecked)
                } finally { @Suppress("DEPRECATION") info.recycle() }
            }
            fun assertFocusNavigationOnly(choices: NativeSegmentedChoice, currentId: String, targetId: String, code: Int) {
                val before = fixture.reader.appearanceForControls
                assertTrue(requireNotNull(choices.choiceView(currentId)).requestFocus())
                assertTrue(choices.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertTrue(choices.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                assertTrue("Directional navigation moves focus to the requested choice", requireNotNull(choices.choiceView(targetId)).hasFocus())
                assertEquals("Moving choice focus must not alter document appearance", before, fixture.reader.appearanceForControls)
            }
            fun select(label: String) {
                val deadline = SystemClock.uptimeMillis() + 10000
                var selected = false
                while (!selected && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val button = choice(label)
                        if (button != null && button.isEnabled && button.width > 0 && button.height > 0) {
                            val visible = android.graphics.Rect()
                            val target = 48 * button.resources.displayMetrics.density
                            assertTrue("$label keeps a 48dp target", button.width >= target - 1 && button.height >= target - 1)
                            if (button.getGlobalVisibleRect(visible) && visible.width() >= button.width - 1 && visible.height() >= button.height - 1) {
                                selected = button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                                if (selected) assertChecked(label)
                            } else button.requestRectangleOnScreen(android.graphics.Rect(0, 0, button.width, button.height), false)
                        } else sharedScroll().performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
                    }
                    if (!selected) SystemClock.sleep(40)
                }
                assertTrue("Appearance choice $label is reachable", selected)
            }
            fun modifier(label: String): NativeToggleRow = documentModifier(
                requireNotNull(panels.currentDialog?.window).decorView, label.lowercase(java.util.Locale.ROOT))
            fun rebind(active: Boolean) = scenario.onActivity {
                panels.bind(active)
                val density = it.resources.displayMetrics.density
                requireNotNull(panels.currentDialog?.window).setLayout((320 * density).toInt(), (240 * density).toInt())
            }
            lateinit var assertRetainedControls: () -> Unit
            fun rebindSettings() = scenario.onActivity {
                panels.bind(true)
                assertRetainedControls()
            }
            fun toggleModifier(label: String, checked: Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10000
                var accepted = false
                while (!accepted && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val toggle = modifier(label)
                        val visible = android.graphics.Rect()
                        val target = 48 * toggle.resources.displayMetrics.density
                        if (toggle.width > 0 && toggle.height > 0 && !toggle.isLayoutRequested) {
                            assertTrue("$label keeps a 48dp target", toggle.width >= target - 1 && toggle.height >= target - 1)
                            if (toggle.getGlobalVisibleRect(visible) && visible.width() == toggle.width && visible.height() == toggle.height) {
                                assertNotEquals("Each request changes the independent modifier", checked, modifierChecked(toggle))
                                accepted = toggle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                                val appearance = fixture.reader.appearanceForControls
                                assertEquals(checked, if (label == "Paper") appearance.paper else appearance.tint)
                            } else toggle.requestRectangleOnScreen(android.graphics.Rect(0, 0, toggle.width, toggle.height), false)
                        }
                    }
                    if (!accepted) SystemClock.sleep(40)
                }
                assertTrue("$label is reachable in the bounded sheet", accepted)
                rebindSettings()
            }
            fun awaitScroll(expected: Int? = null) {
                val deadline = SystemClock.uptimeMillis() + 5000
                var settled = false
                while (!settled && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val scroll = sharedScroll()
                        settled = scroll.isAttachedToWindow && scroll.width > 0 && scroll.height > 0 &&
                            !scroll.isLayoutRequested && scroll.getChildAt(0)?.isLayoutRequested == false &&
                            (expected == null || scroll.scrollY == expected)
                    }
                    if (!settled) SystemClock.sleep(20)
                }
                assertTrue("Reader sheet layout settles with the retained scroll position $expected", settled)
            }
            try {
                awaitScroll()
                scenario.onActivity { activity ->
                    assertFalse("This fixture has no document-scoped appearance",
                        fixture.reader.readerVisible && fixture.reader.documentHash != null)
                    val header = requireNotNull(panels.currentDialog?.header)
                    assertTrue("The scope heading is text only", header is android.widget.TextView)
                    val heading = header as android.widget.TextView
                    assertEquals(activity.getString(app.smallthingz.alldoc.R.string.appearance_defaults), heading.text.toString())
                    assertTrue(heading.isShown && heading.isAccessibilityHeading)
                    assertTrue(heading.compoundDrawables.all { it == null } && heading.compoundDrawablesRelative.all { it == null })
                    val grid = nodes().filterIsInstance<NativeSwatchGrid>().single()
                    val sheet = requireNotNull(panels.currentDialog)
                    val window = requireNotNull(sheet.window)
                    val scroll = sharedScroll()
                    val original = requireNotNull(grid.choiceView(ReadingMode.ORIGINAL.name))
                    val paper = modifier("Paper")
                    val surface = sheet.contentRoot.paintedTextSurface
                    val chromeInk = NativeReaderTheme.palette(heading.context, fixture.reader.appAppearance).content
                    assertRetainedControls = {
                        assertSame(sheet, panels.currentDialog)
                        assertSame(window, panels.currentDialog?.window)
                        assertSame(scroll, sharedScroll())
                        val currentGrid = nodes().filterIsInstance<NativeSwatchGrid>().single()
                        assertSame(grid, currentGrid)
                        assertSame(original, currentGrid.choiceView(ReadingMode.ORIGINAL.name))
                        assertSame(paper, modifier("Paper"))
                        val settings = fixture.reader.appearanceForControls
                        assertEquals(settings.allowsModifiers, paper.isShown)
                        assertEquals(settings.allowsModifiers, modifier("Tint").isShown)
                        val checked = descendants(grid).filterIsInstance<NativeChip>().filter { it.isChecked }.single()
                        assertSame(grid.choiceView(settings.mode.name), checked)
                        assertEquals("Document settings preserve the sheet material", surface, sheet.contentRoot.paintedTextSurface)
                        assertEquals("The sheet heading uses app ink", chromeInk, heading.currentTextColor)
                    }
                    assertRetainedControls()
                    val expectedModes = listOf(ReadingMode.SYSTEM, ReadingMode.ADAPTIVE_LIGHT, ReadingMode.ADAPTIVE,
                        ReadingMode.ORIGINAL, ReadingMode.HIGH_CONTRAST, ReadingMode.INVERT)
                    assertEquals("Reader Appearance permits all six columns when space allows", 6, grid.maxColumns)
                    assertEquals(6, descendants(grid).filterIsInstance<smallthingz.ui.components.NativeChip>().count())
                    expectedModes.forEach { assertNotNull(grid.choiceView(it.name)) }
                    assertNull("Paper remains a modifier, not a seventh mode", grid.choiceView(ReadingMode.SEPIA.name))
                    val mode = fixture.reader.appearanceForControls.mode
                    val target = if (mode == ReadingMode.INVERT) ReadingMode.SYSTEM else ReadingMode.INVERT
                    assertFocusNavigationOnly(nodes().filterIsInstance<NativeSwatchGrid>().single(), mode.name, target.name,
                        if (target == ReadingMode.INVERT) KeyEvent.KEYCODE_MOVE_END else KeyEvent.KEYCODE_MOVE_HOME)
                }
                select("Dark")
                fixture.await { it.appearanceForControls.mode == ReadingMode.ADAPTIVE }
                rebindSettings()
                scenario.onActivity { assertChecked("Dark") }
                awaitScroll()
                scenario.onActivity {
                    assertTrue("The appearance sheet contains just the reading-mode choice group",
                        nodes().filterIsInstance<NativeSegmentedChoice>().single() is NativeSwatchGrid)
                    assertEquals("Opening and rebinding Appearance preserves the stored legacy treatment",
                        ImageTreatment.RECOLOR, fixture.reader.appearanceForControls.imageTreatment)
                }
                // These controls share one presentation: each accepted change must copy the current model.
                toggleModifier("Paper", true)
                fixture.act { assertEquals("Enabling Paper preserves the initial grain amount", initialRoughness, it.appearanceForControls.paperRoughness) }
                toggleModifier("Tint", true)
                toggleModifier("Paper", false)
                fixture.act {
                    assertTrue("Paper off preserves Tint", it.appearanceForControls.tint)
                    assertEquals("Paper off preserves the selected grain amount", initialRoughness, it.appearanceForControls.paperRoughness)
                }
                toggleModifier("Paper", true)
                fixture.act { assertEquals("Re-enabling Paper preserves the selected grain amount", initialRoughness, it.appearanceForControls.paperRoughness) }
                select("Light")
                fixture.await { it.appearanceForControls.mode == ReadingMode.ADAPTIVE_LIGHT }
                fixture.act {
                    assertTrue("Mode changes preserve Paper", it.appearanceForControls.paper)
                    assertTrue("Mode changes preserve Tint", it.appearanceForControls.tint)
                    assertEquals("Mode and modifier changes preserve the stored legacy treatment",
                        ImageTreatment.RECOLOR, it.appearanceForControls.imageTreatment)
                }
                rebindSettings()
                lateinit var modifierSettings: ThemeSettings
                scenario.onActivity { modifierSettings = fixture.reader.appearanceForControls }
                select("System")
                rebindSettings()
                for ((mode, value) in listOf("Original" to ReadingMode.ORIGINAL, "Invert" to ReadingMode.INVERT,
                    "Contrast" to ReadingMode.HIGH_CONTRAST)) {
                    select(mode)
                    rebindSettings()
                    scenario.onActivity {
                        assertChecked(mode)
                        assertEquals("$mode keeps all other appearance settings dormant", modifierSettings.copy(mode = value),
                            fixture.reader.appearanceForControls)
                        assertFalse("$mode offers no inactive modifier controls", nodes().filterIsInstance<NativeToggleRow>().any { it.isShown })
                        assertFalse("$mode offers no inactive roughness control", nodes().any { it.isShown && it.contentDescription == "Paper roughness" })
                    }
                }
                select("Dark")
                rebindSettings()
                awaitScroll()
                scenario.onActivity {
                    val paper = modifier("Paper")
                    val tint = modifier("Tint")
                    assertTrue(modifierChecked(paper))
                    assertTrue(modifierChecked(tint))
                    val appearance = fixture.reader.appearanceForControls
                    val group = paper.parent as ViewGroup
                    assertSame(group, tint.parent)
                    assertTrue(group.isAttachedToWindow)
                    assertEquals(2f, group.resources.configuration.fontScale, 0f)
                    assertTrue("The Paper row accepts keyboard focus", nativeTestRequestFocus(paper))
                    val bounds = android.graphics.Rect(group.left, group.top, group.right, group.bottom)
                    val direction = group.layoutDirection
                    fun assertRows(widthDp: Int, rtl: Boolean = false) {
                        group.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                        val density = group.resources.displayMetrics.density
                        val width = (widthDp * density + .5f).toInt()
                        group.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        group.layout(bounds.left, bounds.top, bounds.left + width, bounds.top + group.measuredHeight)
                        assertEquals(width, group.width)
                        assertTrue("Paper and Tint have separate vertically arranged targets", paper.bottom <= tint.top)
                        for ((label, row) in listOf("Paper" to paper, "Tint" to tint)) {
                            assertSame(row, modifier(label))
                            assertTrue("$label keeps a 48dp target",
                                row.width >= 48 * density - 1 && row.height >= 48 * density - 1)
                            assertTrue("$label stays within the appearance group",
                                row.left >= 0 && row.top >= 0 && row.right <= group.width && row.bottom <= group.height)
                            val text = descendants(row).filterIsInstance<TextView>().toList()
                            assertEquals("The row keeps its title and description", 2, text.size)
                            assertEquals(label, text[0].text.toString())
                            val mark = descendants(row).filterIsInstance<NativeMaterialSwitchView>().single()
                            for (caption in text) {
                                val layout = requireNotNull(caption.layout)
                                assertTrue(layout.lineCount > 0)
                                assertEquals(caption.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                                assertTrue(layout.height <= caption.height - caption.compoundPaddingTop - caption.compoundPaddingBottom + 1)
                                for (line in 0 until layout.lineCount) {
                                    assertEquals(0, layout.getEllipsisCount(line))
                                    assertTrue(layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <=
                                        caption.width - caption.compoundPaddingLeft - caption.compoundPaddingRight + 1f)
                                }
                                assertTrue("Caption and switch stay separate in both directions",
                                    if (rtl) mark.right <= caption.left else caption.right <= mark.left)
                            }
                        }
                        assertTrue("Resizing and RTL retain focus on the same Paper row", paper.isFocused)
                        assertEquals("Layout must not change the selected mode, modifiers or legacy value",
                            appearance, fixture.reader.appearanceForControls)
                    }
                    try {
                        assertRows(560)
                        assertRows(320)
                        assertRows(240)
                        assertRows(320, rtl = true)
                    } finally {
                        group.layoutDirection = direction
                        group.measure(View.MeasureSpec.makeMeasureSpec(bounds.width(), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(bounds.height(), View.MeasureSpec.EXACTLY))
                        group.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
                        group.requestLayout()
                    }
                }
                awaitScroll()
                scenario.onActivity {
                    val scroll = sharedScroll()
                    scroll.scrollTo(0, scroll.getChildAt(0).height)
                }
                awaitScroll()
                lateinit var focusedTint: NativeToggleRow
                scenario.onActivity {
                    focusedTint = modifier("Tint")
                    assertTrue("Tint accepts keyboard focus", nativeTestRequestFocus(focusedTint))
                }
                awaitScroll()
                var retainedScroll = 0
                scenario.onActivity {
                    assertSame(focusedTint, requireNotNull(panels.currentDialog?.window).decorView.findFocus())
                    retainedScroll = sharedScroll().scrollY
                    assertTrue("Focusing Tint leaves a positive scroll position to retain", retainedScroll > 0)
                }
                for ((mode, label) in listOf(ReadingMode.ADAPTIVE_LIGHT to "Light", ReadingMode.ADAPTIVE to "Dark")) {
                    scenario.onActivity {
                        val window = requireNotNull(panels.currentDialog?.window)
                        assertSame(focusedTint, window.decorView.findFocus())
                        fixture.reader.setAppearance(fixture.reader.appearanceForControls.copy(mode = mode))
                    }
                    rebindSettings()
                    awaitScroll(retainedScroll)
                    scenario.onActivity {
                        assertChecked(label)
                        assertSame(focusedTint, requireNotNull(panels.currentDialog?.window).decorView.findFocus())
                    }
                }
                var retiredModifiers = emptyList<NativeToggleRow>()
                scenario.onActivity {
                    retiredModifiers = listOf("Paper", "Tint").map(::modifier)
                }
                lateinit var modifierSnapshot: ThemeSettings
                scenario.onActivity { modifierSnapshot = fixture.reader.appearanceForControls }
                rebind(false)
                awaitScroll(retainedScroll)
                scenario.onActivity {
                    for (label in listOf("Paper", "Tint")) {
                        assertFalse(modifier(label).isEnabled)
                        assertFalse(modifier(label).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertFalse(modifier(label).performClick())
                    }
                    retiredModifiers.forEach {
                        assertFalse(it.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertFalse(it.performClick())
                    }
                    assertEquals("Disabled and retired callbacks cannot change appearance", modifierSnapshot, fixture.reader.appearanceForControls)
                }
                rebind(true)
                awaitScroll(retainedScroll)
                scenario.onActivity {
                    assertChecked("Dark")
                    assertTrue(modifierChecked(modifier("Paper")))
                    assertTrue(modifierChecked(modifier("Tint")))
                    assertEquals(ImageTreatment.RECOLOR, fixture.reader.appearanceForControls.imageTreatment)
                }
                lateinit var retiredHandle: View
                var closingModifiers = emptyList<NativeToggleRow>()
                scenario.onActivity {
                    closingModifiers = listOf("Paper", "Tint").map(::modifier)
                    val sheet = requireNotNull(panels.currentDialog)
                    assertTrue(sheet.sheet)
                    retiredHandle = nodes().single { it.contentDescription == "Sheet controls" }
                    val target = 48 * retiredHandle.resources.displayMetrics.density
                    assertTrue("The sheet handle retains a 48dp target", retiredHandle.width >= target - 1 && retiredHandle.height >= target - 1)
                    val visible = android.graphics.Rect()
                    assertTrue("The sheet handle is fully visible before activation", retiredHandle.isShown &&
                        retiredHandle.getGlobalVisibleRect(visible) && visible.width() == retiredHandle.width &&
                        visible.height() == retiredHandle.height)
                    assertTrue(retiredHandle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
                    assertTrue("The owned exit keeps its dialog until completion", sheet.isShowing)
                    assertFalse("The admitted app exit rejects a second handle dismissal",
                        retiredHandle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
                    assertEquals("The exit callback waits for completion", 0, dismissals)
                    assertTrue("An accepted exit rejects input immediately", requireNotNull(sheet.window).attributes.flags and
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                }
                val deadline = SystemClock.uptimeMillis() + 5000
                var dismissed = false
                while (!dismissed && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { dismissed = dismissals == 1 && panels.currentDialog == null }
                    if (!dismissed) SystemClock.sleep(20)
                }
                assertTrue("The sheet handle completes one owned dismissal", dismissed)
                scenario.onActivity {
                    retiredHandle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null)
                    assertEquals("The retired sheet handle cannot dismiss again", 1, dismissals)
                    closingModifiers.forEach {
                        assertFalse(it.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        assertFalse(it.performClick())
                    }
                    assertEquals("Dismissed modifier callbacks cannot change appearance", modifierSnapshot, fixture.reader.appearanceForControls)
                }
            } finally {
                scenario.onActivity { panels.dispose() }
            }
        }
        fixture.stateBarrier()
        assertEquals("Opening, editing and dismissing Appearance preserve the stored legacy value", "RECOLOR",
            fixture.context.getSharedPreferences("reader", 0).getString("imageTreatment", null))
        Unit
    }

    @SdkSuppress(minSdkVersion = 35)
    @Test fun pdfAppearanceGatesRoughnessOnlyInFixedLayout(): Unit =
        ReaderPersistenceTest().Fixture(pdfPaperGrainQualified = false).use { fixture ->
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("pdf-reader/mixed.pdf").use { it.readBytes() }
        val file = File(fixture.context.root, "appearance-mixed.pdf").apply { writeBytes(bytes) }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(file)) }
        fixture.await { it.readerVisible && !it.loading && it.info?.mimeType == "application/pdf" }
        val appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = true, tint = true, paperRoughness = 63)
        fixture.act {
            assertFalse(it.textMode)
            assertTrue(requireNotNull(it.info).textAvailable)
            it.setAppearance(appearance)
        }

        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val reader = fixture.reader
                val settings = NativeReaderSettings(activity, reader, null, {}, {}, {}, {}, {})
                val panels = NativeReaderPanels(activity, reader, reader.documentId, {}, {}, {}, {})
                try {
                    activity.setContentView(settings.view)
                    settings.bind(true)
                    panels.show("appearance")

                    fun assertControls(roughnessVisible: Boolean) {
                        val description = if (roughnessVisible) "Texture and softer page background" else "Softer page background"
                        for (root in listOf(settings.view, requireNotNull(panels.currentDialog).contentRoot)) {
                            val paper = documentModifier(root, "paper")
                            assertTrue(paper.isShown && paper.isEnabled)
                            assertEquals("Document paper\n$description", paper.contentDescription.toString())
                            assertTrue(descendants(paper).filterIsInstance<TextView>().any { it.text.toString() == description })
                            val slider = descendants(root).filterIsInstance<NativeSlider>()
                                .single { it.contentDescription == "Paper roughness" }
                            assertEquals(roughnessVisible, slider.isShown)
                            assertEquals(roughnessVisible, slider.isEnabled)
                            if (roughnessVisible) assertEquals(63f, slider.continuousValue, 0f)
                        }
                        assertEquals(appearance, reader.appearanceForControls)
                    }

                    assertControls(roughnessVisible = false)
                    reader.chooseTextView()
                    assertTrue(reader.textMode)
                    settings.bind(true)
                    panels.bind(true)
                    assertControls(roughnessVisible = true)
                    reader.choosePageView(horizontal = false)
                    assertFalse(reader.textMode)
                    settings.bind(true)
                    panels.bind(true)
                    assertControls(roughnessVisible = false)
                } finally {
                    try { panels.dispose() } finally { settings.dispose() }
                }
            }
        }
        assertArrayEquals(bytes, file.readBytes())
        Unit
    }

    @SdkSuppress(minSdkVersion = 35)
    @Test fun pdfPaperActivationTracksAppliedPageAndKeepsAuthoredScans() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val productionGate = app.smallthingz.alldoc.BuildConfig.PDF_PAPER_GRAIN_QUALIFIED
        // A gate-off build can check applied v2/scan behavior without a v3 worker. Activated
        // builds must actually return the selected nonzero amount from a paired v3 source.
        val saved = if (productionGate) 65 else 9
        val appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = true, tint = true, paperRoughness = saved)
        ReaderPersistenceTest().Fixture(pdfPaperGrainQualified = true).use { fixture ->
            fixture.launch()
            for ((name, applied) in listOf("mixed.pdf" to true, "scan.pdf" to false)) {
                val bytes = assets.open("pdf-reader/$name").use { it.readBytes() }
                val file = File(fixture.context.root, "paper-activation-$name").apply { writeBytes(bytes) }
                fixture.act { it.open(Uri.fromFile(file)) }
                fixture.await { it.readerVisible && !it.loading && it.source == Uri.fromFile(file) &&
                    it.info?.mimeType == "application/pdf" }
                fixture.act { it.setAppearance(appearance) }
                fixture.await { it.pageImages[it.page]?.pdfSource != null && !it.pageLoading }
                fixture.act { reader ->
                    val base = requireNotNull(reader.pageImages[reader.page]?.pdfSource)
                    assertEquals(name, applied, base.applied)
                    assertEquals(name, if (applied && productionGate) saved else 0, base.roughness)
                }
                launchReaderTestActivity().use { scenario ->
                    scenario.onActivity { activity ->
                        val reader = fixture.reader
                        val settings = NativeReaderSettings(activity, reader, null, {}, {}, {}, {}, {})
                        val panels = NativeReaderPanels(activity, reader, reader.documentId, {}, {}, {}, {})
                        try {
                            activity.setContentView(settings.view)
                            settings.bind(true)
                            panels.show("appearance")
                            val description = if (applied) "Texture and softer page background"
                                else "This PDF page keeps its original appearance"
                            for (root in listOf(settings.view, requireNotNull(panels.currentDialog).contentRoot)) {
                                val paper = documentModifier(root, "paper")
                                assertTrue(paper.isShown)
                                assertEquals(applied, paper.isEnabled)
                                assertEquals("Document paper\n$description", paper.contentDescription.toString())
                                assertTrue(descendants(paper).filterIsInstance<TextView>().any { it.text.toString() == description })
                                val slider = descendants(root).filterIsInstance<NativeSlider>()
                                    .single { it.contentDescription == "Paper roughness" }
                                assertEquals(applied, slider.isShown)
                                assertEquals(applied, slider.isEnabled)
                                assertEquals(applied, requireNotNull(slider.onContinuousValueRequest).invoke(saved.toFloat()))
                                if (applied) assertEquals(saved.toFloat(), slider.continuousValue, 0f)
                            }
                            assertEquals(appearance, reader.appearanceForControls)
                        } finally {
                            try { panels.dispose() } finally { settings.dispose() }
                        }
                    }
                }
                assertArrayEquals(bytes, file.readBytes())
            }
        }
    }

    @Test fun paperRoughnessReadoutUsesTheViewLocale(): Unit = launchReaderTestActivity().use { scenario ->
        scenario.onActivity { activity ->
            for (locale in listOf(Locale.US, Locale.forLanguageTag("ar-EG-u-nu-arab"))) {
                val configuration = Configuration(activity.resources.configuration).apply { setLocale(locale) }
                val localized = activity.createConfigurationContext(configuration)
                val context = object : ContextWrapper(activity) {
                    override fun getResources(): Resources = localized.resources
                }
                val appearance = ThemeSettings(paper = true, paperRoughness = 37)
                val palette = NativeReaderTheme.palette(context, AppTheme.SYSTEM)
                NativeDocumentAppearanceControls(context, palette, { appearance }, { true },
                    onAppearanceChanged = { fail("A bound readout must not commit a model change") }).use { controls ->
                    controls.bind(appearance, palette, enabled = true)
                    val amount = NumberFormat.getPercentInstance(locale).format(0.37)
                    if (locale == Locale.US) assertEquals("37%", amount)
                    else assertTrue("Arabic configuration must exercise localized digits", amount.contains("٣٧"))
                    val slider = descendants(controls.view).filterIsInstance<NativeSlider>()
                        .single { it.contentDescription == "Paper roughness" }
                    assertEquals(37f, slider.continuousValue, 0f)
                    assertEquals(amount, ViewCompat.getStateDescription(slider)?.toString())
                    val readout = descendants(slider.parent as View).filterIsInstance<TextView>().single()
                    assertEquals("Paper roughness: $amount", readout.text.toString())
                }
            }
        }
    }

    @Test fun paperRoughnessCommitsKeyboardAndAccessibilityChangesOnce() = ReaderPersistenceTest().Fixture().use { fixture ->
        val file = File(fixture.context.root, "native-text-size.md").apply {
            writeText("# Text size\n\n" + "A retained reading position. ".repeat(20))
        }
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        lateinit var rememberedDefaults: ThemeSettings
        fixture.act { rememberedDefaults = it.appearanceForControls; it.open(Uri.fromFile(file)) }
        fixture.await { it.info?.continuous == true && !it.loading }
        val originalPosition = TextPosition(23, .35f, 1.234567f, 37, -.25f)
        fixture.act { it.updateTextPosition(originalPosition) }
        fixture.act { it.setAppearance(it.appearanceForControls.copy(mode = ReadingMode.ADAPTIVE_LIGHT, imageTreatment = ImageTreatment.RECOLOR, paper = true, tint = true, paperRoughness = 20)) }
        fixture.await { it.appearanceForControls.mode == ReadingMode.ADAPTIVE_LIGHT && it.appearanceForControls.paper && it.appearanceForControls.paperRoughness == 20 }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            lateinit var slider: NativeSlider
            val revision = ReaderModel::class.java.getDeclaredField("appearanceRevision").apply { isAccessible = true }
            scenario.onActivity { activity ->
                panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId, {}, {}, {}, {})
                panels.show("appearance")
            }
            fun ready() {
                val deadline = SystemClock.uptimeMillis() + 5000
                var settled = false
                while (!settled && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val root = requireNotNull(panels.currentDialog?.window).decorView
                        slider = descendants(root).filterIsInstance<NativeSlider>().single { it.contentDescription == "Paper roughness" }
                        slider.requestRectangleOnScreen(android.graphics.Rect(0, 0, slider.width, slider.height), true)
                        val visible = android.graphics.Rect()
                        settled = slider.isEnabled && slider.isAttachedToWindow && !slider.isLayoutRequested &&
                            slider.width > 0 && slider.height > 0 && slider.getGlobalVisibleRect(visible) &&
                            visible.width() == slider.width && visible.height() == slider.height
                    }
                    if (!settled) SystemClock.sleep(20)
                }
                assertTrue("The actual shared paper slider becomes fully visible", settled)
            }
            fun assertRoughnessReadout(expected: Int) {
                val label = descendants(requireNotNull(panels.currentDialog?.window).decorView)
                    .filterIsInstance<android.widget.TextView>().single { it.text.toString().startsWith("Paper roughness: ") }
                assertEquals("The visible readout follows the native slider", "Paper roughness: $expected%", label.text.toString())
            }
            fun key(action: Int, cancelled: Boolean = false, code: Int = KeyEvent.KEYCODE_PLUS): Boolean {
                val event = KeyEvent(action, code)
                return slider.dispatchKeyEvent(if (cancelled) KeyEvent.changeFlags(event, KeyEvent.FLAG_CANCELED) else event)
            }
            try {
                ready()
                scenario.onActivity { activity ->
                    assertTrue(fixture.reader.readerVisible)
                    assertNotNull(fixture.reader.documentHash)
                    val header = requireNotNull(panels.currentDialog?.header)
                    assertTrue("The document scope uses the same text-only header", header is android.widget.TextView)
                    val heading = header as android.widget.TextView
                    assertEquals(activity.getString(app.smallthingz.alldoc.R.string.appearance_document), heading.text.toString())
                    assertTrue(heading.isShown && heading.isAccessibilityHeading)
                    assertTrue(heading.compoundDrawables.all { it == null } && heading.compoundDrawablesRelative.all { it == null })
                    assertRoughnessReadout(20)
                    assertTrue(slider.requestFocus())
                    val before = revision.getLong(fixture.reader)
                    assertTrue(key(KeyEvent.ACTION_DOWN))
                    assertEquals("Keyboard input edits the native draft", 21, slider.progress)
                    assertRoughnessReadout(21)
                    assertEquals("Held keyboard input does not commit", 20, fixture.reader.appearanceForControls.paperRoughness)
                    assertEquals(before, revision.getLong(fixture.reader))
                    assertTrue(key(KeyEvent.ACTION_UP))
                    assertEquals("Key release commits once", before + 1, revision.getLong(fixture.reader))
                }
                fixture.await { it.appearanceForControls.paperRoughness == 21 }
                scenario.onActivity {
                    assertTrue(slider.requestFocus())
                    val before = revision.getLong(fixture.reader)
                    assertTrue(key(KeyEvent.ACTION_DOWN, code = KeyEvent.KEYCODE_MINUS))
                    assertTrue(key(KeyEvent.ACTION_UP, code = KeyEvent.KEYCODE_MINUS))
                    assertEquals("A retained control can commit its original value again", 20, fixture.reader.appearanceForControls.paperRoughness)
                    assertEquals(before + 1, revision.getLong(fixture.reader))
                    assertTrue(key(KeyEvent.ACTION_DOWN))
                    assertTrue(key(KeyEvent.ACTION_UP))
                    assertEquals(21, fixture.reader.appearanceForControls.paperRoughness)
                    assertEquals(before + 2, revision.getLong(fixture.reader))
                    assertTrue(key(KeyEvent.ACTION_DOWN))
                    assertEquals(22, slider.progress)
                    assertTrue(key(KeyEvent.ACTION_UP, cancelled = true))
                    assertEquals("Cancelled input restores the latest accepted value without a rebind", 21, slider.progress)
                    assertRoughnessReadout(21)
                    assertEquals(21, fixture.reader.appearanceForControls.paperRoughness)
                    assertEquals("Cancellation cannot persist", before + 2, revision.getLong(fixture.reader))
                    assertTrue(key(KeyEvent.ACTION_DOWN))
                    assertTrue(key(KeyEvent.ACTION_UP))
                    assertEquals("Fresh keyboard input works after cancellation", before + 3, revision.getLong(fixture.reader))
                }
                fixture.await { it.appearanceForControls.paperRoughness == 22 }
                scenario.onActivity {
                    val sheet = requireNotNull(panels.currentDialog)
                    panels.bind(true)
                    assertSame("Document roughness rebind retains its dialog", sheet, panels.currentDialog)
                    assertSame(slider, descendants(sheet.contentRoot).filterIsInstance<NativeSlider>()
                        .single { it.contentDescription == "Paper roughness" })
                }
                ready()
                scenario.onActivity {
                    val before = revision.getLong(fixture.reader)
                    val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
                    val arguments = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 80f) }
                    assertTrue(slider.performAccessibilityAction(action, arguments))
                    assertEquals(80, slider.progress)
                    assertRoughnessReadout(80)
                    assertEquals("A changed accessibility value commits once", before + 1, revision.getLong(fixture.reader))
                    slider.performAccessibilityAction(action, arguments)
                    assertEquals("An unchanged accessibility value cannot commit twice", before + 1, revision.getLong(fixture.reader))
                }
                fixture.await { it.appearanceForControls.paperRoughness == 80 }
                fixture.act {
                    assertEquals("Roughness retains the color mode", ReadingMode.ADAPTIVE_LIGHT, it.appearanceForControls.mode)
                    assertTrue("Roughness retains Paper", it.appearanceForControls.paper)
                    assertTrue("Roughness retains Tint", it.appearanceForControls.tint)
                    assertEquals("Roughness retains image treatment", ImageTreatment.RECOLOR, it.appearanceForControls.imageTreatment)
                }
                scenario.onActivity {
                    val accepted = fixture.reader.appearanceForControls
                    val retainedCommit = requireNotNull(slider.onContinuousValueCommitted)
                    for (inactive in listOf(accepted.copy(paper = false), accepted.copy(mode = ReadingMode.ORIGINAL))) {
                        fixture.reader.setAppearance(inactive)
                        assertFalse("An inactive Paper slider cannot start an edit", requireNotNull(slider.onContinuousValueRequest).invoke(90f))
                        retainedCommit(90f)
                        assertEquals("Queued Paper commits cannot change inactive appearance", inactive, fixture.reader.appearanceForControls)
                    }
                    fixture.reader.setAppearance(accepted)
                    val zero = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 0f) }
                    assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, zero))
                    assertTrue("Deliberate zero keeps Paper enabled", fixture.reader.appearanceForControls.paper)
                    assertEquals(0, fixture.reader.appearanceForControls.paperRoughness)
                    assertRoughnessReadout(0)
                }
                lateinit var zeroAppearance: ThemeSettings
                scenario.onActivity { zeroAppearance = fixture.reader.appearanceForControls }
                fun togglePaperAtZero(checked: Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    var accepted = false
                    while (!accepted && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity {
                            val paper = documentModifier(requireNotNull(panels.currentDialog?.window).decorView, "paper")
                            val visible = android.graphics.Rect()
                            if (paper.width > 0 && paper.height > 0 && !paper.isLayoutRequested) {
                                if (paper.getGlobalVisibleRect(visible) && visible.width() == paper.width && visible.height() == paper.height) {
                                    assertNotEquals(checked, modifierChecked(paper))
                                    accepted = paper.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                                    assertEquals("Paper off/on preserves deliberate zero and other choices",
                                        zeroAppearance.copy(paper = checked), fixture.reader.appearanceForControls)
                                    if (accepted) panels.bind(true)
                                } else paper.requestRectangleOnScreen(android.graphics.Rect(0, 0, paper.width, paper.height), false)
                            }
                        }
                        if (!accepted) SystemClock.sleep(20)
                    }
                    assertTrue("The same Paper control remains reachable", accepted)
                }
                togglePaperAtZero(false)
                togglePaperAtZero(true)
                scenario.onActivity { panels.bind(true) }
                ready()
                scenario.onActivity {
                    assertEquals("Rebinding an enabled Paper setting preserves deliberate zero", 0, slider.progress)
                    assertRoughnessReadout(0)
                    assertTrue(fixture.reader.appearanceForControls.paper)
                }
                fun sizeAction(label: String): NativeMaterialButtonView = descendants(requireNotNull(panels.currentDialog?.window).decorView)
                    .filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription == label }
                fun revealTextSizeControl(label: String, focused: Boolean = false, scrollY: Int? = null) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    var visible = false
                    while (!visible && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity {
                            val button = descendants(requireNotNull(panels.currentDialog?.window).decorView).single {
                                it.contentDescription == label || (it as? android.widget.TextView)?.text == label
                            }
                            val bounds = android.graphics.Rect()
                            if (button.width > 0 && button.height > 0 && !button.isLayoutRequested) {
                                if (scrollY == null) button.requestRectangleOnScreen(
                                    android.graphics.Rect(0, 0, button.width, button.height), true)
                                visible = button.isAttachedToWindow && button.getGlobalVisibleRect(bounds) &&
                                    bounds.width() == button.width && bounds.height() == button.height &&
                                    (!focused || button.hasFocus()) &&
                                    (scrollY == null || panels.currentDialog?.bodyScrollView?.scrollY == scrollY)
                                if (visible) {
                                    if (button is NativeMaterialButtonView) assertTrue("Text-size actions retain a 48dp target",
                                        button.height >= 48 * button.resources.displayMetrics.density - 1)
                                    else {
                                        val text = button as android.widget.TextView
                                        val layout = requireNotNull(text.layout)
                                        assertTrue(layout.lineCount > 0)
                                        for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
                                        assertEquals("The visible readout lays out its complete value", text.text.length,
                                            layout.getLineEnd(layout.lineCount - 1))
                                    }
                                }
                            }
                        }
                        if (!visible) SystemClock.sleep(20)
                    }
                    assertTrue("The native $label action is visible with its retained focus/scroll", visible)
                }
                revealTextSizeControl("Text size 123%")
                lateinit var retiredLarger: NativeMaterialButtonView
                scenario.onActivity {
                    assertEquals(originalPosition, fixture.reader.textPosition)
                    assertEquals("Displaying a rounded percentage never rounds the stored Float",
                        originalPosition.zoom.toRawBits(), fixture.reader.textPosition.zoom.toRawBits())
                    retiredLarger = sizeAction("Larger text")
                    panels.bind(false)
                    assertFalse(sizeAction("Larger text").isEnabled)
                    sizeAction("Larger text").performClick()
                    retiredLarger.performClick()
                    assertEquals("Inactive and retired controls cannot change the stored position", originalPosition, fixture.reader.textPosition)
                    panels.bind(true)
                }
                revealTextSizeControl("Larger text")
                var retainedScroll = 0
                val enlarged = originalPosition.copy(zoom = originalPosition.zoom * 1.25f)
                scenario.onActivity {
                    val larger = sizeAction("Larger text")
                    assertTrue(larger.requestFocus())
                    retainedScroll = requireNotNull(panels.currentDialog?.bodyScrollView).scrollY
                    assertTrue(larger.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals("Changing size preserves every source anchor", enlarged, fixture.reader.textPosition)
                    panels.bind(true)
                    larger.performClick()
                    assertEquals("A replaced action cannot commit again", enlarged, fixture.reader.textPosition)
                }
                revealTextSizeControl("Larger text", focused = true, scrollY = retainedScroll)
                revealTextSizeControl("Text size 154%")
                revealTextSizeControl("Reset text size")
                scenario.onActivity {
                    assertTrue(sizeAction("Reset text size").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(originalPosition.copy(zoom = 1f), fixture.reader.textPosition)
                    panels.bind(true)
                    assertFalse("Reset is unavailable at the actual default", sizeAction("Reset text size").isEnabled)
                    fixture.reader.updateTextPosition(originalPosition.copy(zoom = TextPosition.MAX_ZOOM))
                    panels.bind(true)
                    assertFalse("The upper limit cannot grow further", sizeAction("Larger text").isEnabled)
                    sizeAction("Larger text").performClick()
                    assertEquals(originalPosition.copy(zoom = TextPosition.MAX_ZOOM), fixture.reader.textPosition)
                    val retiredReset = sizeAction("Reset text size")
                    panels.dispose()
                    retiredReset.performClick()
                    assertEquals("Disposed controls cannot reset another reading state",
                        originalPosition.copy(zoom = TextPosition.MAX_ZOOM), fixture.reader.textPosition)
                }
            } finally {
                scenario.onActivity { panels.dispose() }
            }
        }
        fixture.act { reader ->
            val documentAppearance = reader.appearanceForControls
            val wasVisible = reader.readerVisible
            try {
                assertTrue(reader.showReader(false))
                assertEquals("Document-only controls must leave remembered defaults unchanged", rememberedDefaults, reader.appearanceForControls)
            } finally { reader.showReader(wasVisible) }
            assertEquals("Returning to the document restores its distinct appearance scope", documentAppearance, reader.appearanceForControls)
        }
    }

    @Test fun storageSliderRemainsReachableWithLargeFontInShortViewport(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.storageBusy }
        launchReaderTestActivity().use { scenario ->
            lateinit var settings: NativeReaderSettings
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                val context = object : ContextWrapper(activity) {
                    override fun getResources(): Resources = scaled.resources
                }
                settings = NativeReaderSettings(context, fixture.reader, null, {}, {}, {}, {}, {})
                val container = FrameLayout(activity)
                val density = activity.resources.displayMetrics.density
                container.addView(settings.view, FrameLayout.LayoutParams((320 * density).toInt(), (180 * density).toInt()))
                activity.setContentView(container)
                settings.bind(true)
            }
            val deadline = SystemClock.uptimeMillis() + 10000
            var changed = false
            var scrolled = false
            while (!changed && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity {
                    val nodes = descendants(settings.view).toList()
                    val slider = nodes.filterIsInstance<SeekBar>().first { it.contentDescription == "Storage limit" }
                    val visible = android.graphics.Rect()
                    if (slider.isEnabled && slider.getGlobalVisibleRect(visible) && visible.height() >= slider.height) {
                        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 10f) }
                        changed = slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
                    }
                    if (!changed) scrolled = nodes.filterIsInstance<ScrollView>().first()
                        .performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) || scrolled
                }
                if (!changed) SystemClock.sleep(40)
            }
            assertTrue("Short settings viewport must scroll to storage", scrolled)
            assertTrue("Storage limit must remain reachable", changed)
            fixture.await { it.copySettings.enabled && it.copySettings.maxBytes == 512L * 1024 * 1024 }
            scenario.onActivity { settings.dispose() }
        }
        Unit
    }

    @Test fun storageSliderExposesDiscreteLimitsAndPreservesDestination(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val initial = CopySettings(enabled = false, maxCount = 37, treeUri = "content://storage/tree/docs")
        fixture.store.saveCopySettings(initial)
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady && !it.storageBusy && it.copySettings == initial }
        launchReaderTestActivity().use { scenario ->
            lateinit var settings: NativeReaderSettings
            lateinit var slider: SeekBar
            scenario.onActivity { activity ->
                settings = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
                activity.setContentView(settings.view)
                settings.bind(true)
                val nodes = descendants(settings.view).toList()
                assertTrue("Storage limits must not open a text editor", nodes.none { it is EditText })
                slider = nodes.filterIsInstance<SeekBar>().first { it.contentDescription == "Storage limit" }
                assertEquals(0, slider.min)
                assertEquals(21, slider.max)
            }
            for ((position, bytes) in listOf(10 to 512L * 1024 * 1024, 0 to 0L, 21 to Long.MAX_VALUE)) {
                scenario.onActivity {
                    val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, position.toFloat()) }
                    assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
                }
                val expected = initial.copy(enabled = bytes != 0L, maxBytes = bytes, maxCount = 1_000_000)
                fixture.await { !it.storageBusy && it.copySettings == expected }
                scenario.onActivity { settings.bind(true) }
                if (position == 10) scenario.onActivity { assertEquals("512 MB", ViewCompat.getStateDescription(slider)) }
            }
            fixture.stateBarrier()
            assertEquals(Long.MAX_VALUE, fixture.store.copySettings().maxBytes)
            scenario.onActivity { settings.dispose() }
        }
        Unit
    }

    @Test fun narrowSettingsKeepChoiceRowsAsUsableTargets(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        fixture.act {
            it.updateAppTheme(AppTheme.LIGHT)
            it.setAppearance(ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.DIM, paper = false, tint = true))
        }
        fixture.await { it.appTheme == AppTheme.LIGHT && it.appearanceForControls.imageTreatment == ImageTreatment.DIM }
        launchReaderTestActivity().use { scenario ->
            lateinit var settings: NativeReaderSettings
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                settings = NativeReaderSettings(context, fixture.reader, null, {}, {}, {}, {}, {})
                val host = FrameLayout(activity)
                val density = activity.resources.displayMetrics.density
                host.addView(settings.view, FrameLayout.LayoutParams((240 * density).toInt(), (360 * density).toInt()))
                activity.setContentView(host)
                settings.bind(true)
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val radios = descendants(settings.view).filterIsInstance<RadioButton>().toList()
                val theme = radios.filter { it.contentDescription?.toString()?.startsWith("App theme: ") == true }
                val paper = documentModifier(settings.view, "paper")
                val tint = documentModifier(settings.view, "tint")
                assertEquals(3, theme.size)
                assertTrue("Only theme and document mode groups are present",
                    descendants(settings.view).filterIsInstance<NativeSegmentedChoice>().count() == 2)
                val target = 48 * activity.resources.displayMetrics.density
                assertTrue("Every choice and modifier has a 48dp target", (theme + listOf(paper, tint)).all {
                    it.width >= target - 1 && it.height >= target - 1
                })
                assertEquals(listOf("Auto", "Light", "Dark"), theme.map { it.text.toString() })
                assertTrue("Theme labels wrap at large font instead of disappearing", theme.maxOf { it.top } > theme.minOf { it.top })
                assertTrue("Modifier targets do not overlap", paper.bottom <= tint.top)
                val modifierLabels = listOf(paper, tint).flatMap { descendants(it).filterIsInstance<TextView>().toList() }
                assertEquals(4, modifierLabels.size)
                assertTrue((theme + modifierLabels).all { label ->
                    val layout = requireNotNull(label.layout)
                    layout.lineCount > 0 && layout.getLineVisibleEnd(layout.lineCount - 1) == label.text.length &&
                        (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 }
                })
                assertTrue(theme[2].performClick())
                settings.bind(true)
                assertFalse(modifierChecked(paper))
                assertTrue(paper.performClick())
            }
            fixture.await { it.appTheme == AppTheme.DARK && it.appearanceForControls.paper }
            scenario.onActivity {
                settings.bind(true)
                val radios = descendants(settings.view).filterIsInstance<RadioButton>().toList()
                assertTrue(radios.first { it.contentDescription == "App theme: Dark" }.isChecked)
                assertTrue(modifierChecked(documentModifier(settings.view, "paper")))
                assertTrue(modifierChecked(documentModifier(settings.view, "tint")))
                assertEquals(ImageTreatment.DIM, fixture.reader.appearanceForControls.imageTreatment)
                settings.dispose()
            }
        }
        Unit
    }

    @Test fun compactAboutScrollsEveryActionAndLabelWithinItsShortWindowCap() = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        fixture.act { it.updateAppTheme(AppTheme.LIGHT) }
        fixture.await { it.appTheme == AppTheme.LIGHT }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    fontScale = 2f
                    setLayoutDirection(java.util.Locale.ENGLISH)
                })
                val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                panels = NativeReaderPanels(context, fixture.reader, fixture.reader.documentId, {}, {}, {}, {})
                panels.show("about")
                val opened = requireNotNull(panels.currentDialog)
                val root = opened.contentRoot
                if (root.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                    assertTrue("Only an animated entry can remain concealed", android.animation.ValueAnimator.areAnimatorsEnabled())
                    assertFalse("Existing content focus already completes entry", root.hasFocus())
                    assertNotNull("Concealed descendants belong to an actual pending reveal", root.clipBounds)
                } else {
                    assertEquals("Already-open entry keeps normal accessibility", View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,
                        root.importantForAccessibility)
                    assertNull("Focused or synchronous entry is already fully painted", root.clipBounds)
                }
                // A harmless real dialog key neither forces focus nor activates an app action.
                opened.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN))
                assertSame(opened, panels.currentDialog)
                assertTrue("Input completes entry without dismissing About", opened.isShowing)
                assertNull("The first key completes the reveal before returning", root.clipBounds)
                assertTrue("Input leaves the panel fully opaque", root.alpha == 1f)
                assertEquals("Input restores accessibility before returning", View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,
                    root.importantForAccessibility)
                opened.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN))
                assertSame(opened, panels.currentDialog)
                assertTrue(opened.isShowing)
                assertNull(root.clipBounds)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, root.importantForAccessibility)
            }
            fun closeAction(): View = descendants(requireNotNull(panels.currentDialog).contentRoot)
                .single { it.contentDescription == "Close About" }
            fun repositoryAction(): smallthingz.ui.components.NativeSettingsRow =
                descendants(requireNotNull(panels.currentDialog).contentRoot)
                    .filterIsInstance<smallthingz.ui.components.NativeSettingsRow>()
                    .single { it.contentDescription == "GitHub repository" }
            fun revealAction(action: View, wholeControl: Boolean = false): android.graphics.Rect {
                val target = (48 * action.resources.displayMetrics.density).toInt()
                assertTrue("Action retains a usable measured target", action.width >= target - 1 && action.height >= target - 1)
                assertTrue("Revealed action remains enabled and clickable", action.isEnabled && action.isClickable)
                action.requestRectangleOnScreen(android.graphics.Rect(0, 0,
                    if (wholeControl) action.width else minOf(target, action.width),
                    if (wholeControl) action.height else minOf(target, action.height)), true)
                val visible = android.graphics.Rect()
                assertTrue("Native scroll reveals the action", action.getGlobalVisibleRect(visible))
                assertTrue("The visible action has a usable hit area", visible.width() >= target - 1 && visible.height() >= target - 1)
                if (wholeControl) assertTrue("The whole Close target is visible",
                    visible.width() >= action.width - 1 && visible.height() >= action.height - 1)
                return visible
            }
            fun revealLabelLines(label: android.widget.TextView) {
                val layout = requireNotNull(label.layout)
                assertTrue("Repository label is not empty", label.text.isNotEmpty() && layout.lineCount > 0)
                assertEquals("All repository characters are laid out", label.text.length, layout.getLineEnd(layout.lineCount - 1))
                for (line in 0 until layout.lineCount) {
                    assertEquals("Repository labels must not be ellipsized", 0, layout.getEllipsisCount(line))
                    val localLine = android.graphics.Rect(
                        label.compoundPaddingLeft + kotlin.math.floor(layout.getLineLeft(line).toDouble()).toInt(),
                        label.totalPaddingTop + layout.getLineTop(line),
                        label.compoundPaddingLeft + kotlin.math.ceil(layout.getLineRight(line).toDouble()).toInt(),
                        label.totalPaddingTop + layout.getLineBottom(line))
                    assertTrue("Each label line has visible content", localLine.width() > 0 && localLine.height() > 0)
                    label.requestRectangleOnScreen(android.graphics.Rect(localLine), true)
                    val visible = android.graphics.Rect()
                    val globalOffset = android.graphics.Point()
                    assertTrue("Native scroll reveals each repository label line", label.getGlobalVisibleRect(visible, globalOffset))
                    val globalLine = android.graphics.Rect(localLine).apply { offset(globalOffset.x, globalOffset.y) }
                    assertTrue("The complete line is reachable without demanding the whole tall row fit", visible.contains(globalLine))
                }
            }
            // Apply the real About width margins and 85% height cap to the retained hierarchy.
            fun measureAvailable(widthDp: Int, heightDp: Int) {
                val root = requireNotNull(panels.currentDialog).contentRoot
                val density = root.resources.displayMetrics.density
                val width = (minOf(widthDp - 32, 480) * density).toInt()
                val height = (heightDp * density * .85f).toInt()
                root.forceLayout()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
                root.layout(root.left, root.top, root.left + root.measuredWidth, root.top + root.measuredHeight)
                assertTrue("About stays within the actual available-height cap", root.height <= height)
            }
            fun assertScrollReachability() {
                val dialog = requireNotNull(panels.currentDialog)
                val root = dialog.contentRoot
                val scroll = requireNotNull(dialog.bodyScrollView)
                val close = closeAction()
                val repository = repositoryAction()
                assertSame("Header and body share one native scroll owner", scroll,
                    descendants(root).filterIsInstance<ScrollView>().single())
                assertTrue("The custom header scrolls with the body", descendants(scroll).any { it === dialog.header })
                assertTrue("Close is reachable through that same owner", descendants(scroll).any { it === close })
                assertTrue("The repository uses that same owner", descendants(scroll).any { it === repository })
                val target = (48 * root.resources.displayMetrics.density).toInt()
                val brand = descendants(root).filterIsInstance<android.widget.ImageView>()
                    .single { it !== close && it.height > target }
                assertTrue("Decorative branding does not reserve a pinned body budget", descendants(scroll).any { it === brand })
                assertTrue("This short, large-font case actually requires scrolling", scroll.getChildAt(0).height > scroll.height)
                revealAction(close, wholeControl = true)
                revealAction(repository)
                assertTrue("Repository reveal moves through the body", scroll.scrollY > 0)
                revealLabelLines(repository.titleView)
                revealLabelLines(repository.detailView)
                revealAction(close, wholeControl = true)
            }
            try {
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val deadline = SystemClock.uptimeMillis() + 5000
                var revealed = false
                while (!revealed && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val dialog = panels.currentDialog
                        val root = dialog?.contentRoot
                        revealed = dialog?.isShowing == true && root != null && root.isAttachedToWindow &&
                            root.width > 0 && root.height > 0 && !root.isLayoutRequested && root.clipBounds == null &&
                            root.alpha == 1f && root.translationX == 0f && root.translationY == 0f
                    }
                    if (!revealed) SystemClock.sleep(20)
                }
                assertTrue("About's owned entry reveal reaches its terminal visible state", revealed)
                scenario.onActivity {
                    for ((width, height) in listOf(320 to 240, 240 to 240, 240 to 120)) {
                        measureAvailable(width, height)
                        assertScrollReachability()
                    }
                    val dialog = requireNotNull(panels.currentDialog)
                    val window = dialog.window
                    val header = dialog.header
                    val scroll = requireNotNull(dialog.bodyScrollView)
                    val close = closeAction()
                    val repository = repositoryAction()
                    assertTrue("Prepare native focus on the current Close control", close.requestFocusFromTouch())
                    val visibleClose = revealAction(close, wholeControl = true)
                    assertTrue(close.hasFocus())
                    val scrollY = scroll.scrollY
                    fixture.reader.updateAppTheme(AppTheme.DARK)
                    assertEquals(AppTheme.DARK, fixture.reader.appTheme)
                    panels.bind(true)
                    assertSame("Palette changes retain the dialog", dialog, panels.currentDialog)
                    assertSame(window, dialog.window)
                    assertSame(header, dialog.header)
                    assertSame(scroll, dialog.bodyScrollView)
                    assertSame(close, closeAction())
                    assertSame(repository, repositoryAction())
                    assertSame("Palette binding preserves the focused node", close, requireNotNull(window).decorView.findFocus())
                    assertEquals("Palette binding preserves the actual focused Close scroll pose", scrollY, scroll.scrollY)
                    val currentVisibleClose = android.graphics.Rect()
                    assertTrue(close.getGlobalVisibleRect(currentVisibleClose))
                    assertEquals("Palette binding retains the measured visible Close target", visibleClose, currentVisibleClose)
                    assertNull("Palette binding does not restart the entry clip", dialog.contentRoot.clipBounds)
                }
                fixture.await { it.appTheme == AppTheme.DARK }
            } finally {
                scenario.onActivity { panels.dispose() }
            }
        }
    }

    @Test fun aboutRepositoryFailuresStayInlineAndTheSameActionCanRetry(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        fixture.act { it.showError("Preserved owned model error") }
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val launches = mutableListOf<android.content.Intent>()
                var launchFailure: RuntimeException? = null
                val context = object : ContextWrapper(activity) {
                    override fun startActivity(intent: android.content.Intent) {
                        launches.add(android.content.Intent(intent))
                        launchFailure?.let { throw it }
                    }
                }
                val dismissed = mutableListOf<String>()
                val panels = NativeReaderPanels(context, fixture.reader, fixture.reader.documentId,
                    { dismissed.add(it) }, {}, {}, {})
                val source = fixture.reader.source
                val modelError = fixture.reader.errorPresentation
                try {
                    panels.show("about")
                    val opened = requireNotNull(panels.currentDialog)
                    opened.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_UNKNOWN))
                    opened.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN))
                    val root = opened.contentRoot
                    val scroll = requireNotNull(opened.bodyScrollView)
                    val repository = descendants(root).filterIsInstance<NativeSettingsRow>()
                        .single { it.contentDescription == "GitHub repository" }
                    val close = descendants(root).single { it.contentDescription == "Close About" }
                    // One controlled hierarchy turn checks retained scroll/focus, not window or IME geometry.
                    fun layoutContent() {
                        val density = context.resources.displayMetrics.density
                        root.measure(View.MeasureSpec.makeMeasureSpec((320 * density).toInt(), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec((240 * density).toInt(), View.MeasureSpec.EXACTLY))
                        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    }
                    layoutContent()
                    assertTrue(repository.requestFocusFromTouch())
                    repository.requestRectangleOnScreen(android.graphics.Rect(0, 0, repository.width, repository.height), true)
                    val retainedScroll = scroll.scrollY
                    assertTrue("Exercise a genuinely scrolled About body", retainedScroll > 0)
                    fun assertRetained() {
                        assertSame(opened, panels.currentDialog)
                        assertTrue(opened.isShowing)
                        assertSame(scroll, opened.bodyScrollView)
                        assertSame(repository, descendants(root).filterIsInstance<NativeSettingsRow>()
                            .single { it.contentDescription == "GitHub repository" })
                        assertSame(close, descendants(root).single { it.contentDescription == "Close About" })
                        assertTrue(repository.hasFocus())
                        assertEquals(retainedScroll, scroll.scrollY)
                        assertEquals(source, fixture.reader.source)
                        assertSame(modelError, fixture.reader.errorPresentation)
                        assertTrue(dismissed.isEmpty())
                    }
                    val failures = listOf(
                        android.content.ActivityNotFoundException("Owned missing browser") to
                            activity.getString(app.smallthingz.alldoc.R.string.about_repository_no_browser),
                        SecurityException("Owned launch denial") to
                            activity.getString(app.smallthingz.alldoc.R.string.about_repository_open_failed))
                    for ((failure, message) in failures) {
                        launchFailure = failure
                        assertTrue(repository.performClick())
                        layoutContent()
                        assertRetained()
                        val status = descendants(root).filterIsInstance<android.widget.TextView>()
                            .single { it.isShown && it.text.toString() == message }
                        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.accessibilityLiveRegion)
                        // Same-signature binding reapplies the palette without changing persisted appearance.
                        panels.bind(true)
                        layoutContent()
                        assertRetained()
                        assertTrue(status.isShown)
                        assertEquals(message, status.text.toString())
                        launchFailure = null
                        assertTrue(repository.performClick())
                        layoutContent()
                        assertRetained()
                        assertEquals(View.GONE, status.visibility)
                        assertEquals("", status.text.toString())
                    }
                    assertEquals(4, launches.size)
                    launches.forEach { intent ->
                        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
                        assertEquals("https://github.com/SmallThingz/alldoc", intent.dataString)
                    }
                } finally { panels.dispose() }
            }
        }
        Unit
    }

    @Test fun aboutRepositoryRetiredAndReentrantLaunchesCannotPublishToANewerPanel(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val launches = mutableListOf<android.content.Intent>()
                var launch: () -> Unit = { throw android.content.ActivityNotFoundException("Owned missing browser") }
                val context = object : ContextWrapper(activity) {
                    override fun startActivity(intent: android.content.Intent) {
                        launches.add(android.content.Intent(intent))
                        launch()
                    }
                }
                val dismissed = mutableListOf<String>()
                val panels = NativeReaderPanels(context, fixture.reader, fixture.reader.documentId,
                    { dismissed.add(it) }, {}, {}, {})
                val source = fixture.reader.source
                val modelError = fixture.reader.errorPresentation
                val missing = activity.getString(app.smallthingz.alldoc.R.string.about_repository_no_browser)
                val denied = activity.getString(app.smallthingz.alldoc.R.string.about_repository_open_failed)
                fun repository() = descendants(requireNotNull(panels.currentDialog).contentRoot)
                    .filterIsInstance<NativeSettingsRow>().single { it.contentDescription == "GitHub repository" }
                fun visibleMessages() = descendants(requireNotNull(panels.currentDialog).contentRoot)
                    .filterIsInstance<android.widget.TextView>().filter { it.isShown }.map { it.text.toString() }.toList()
                try {
                    panels.show("about")
                    val original = repository()
                    assertTrue(original.performClick())
                    assertEquals(1, launches.size)
                    assertTrue(missing in visibleMessages())
                    panels.bind(false)
                    val inactive = repository()
                    assertFalse(inactive.isEnabled)
                    assertTrue("Temporary deactivation retains the error", missing in visibleMessages())
                    original.performClick()
                    inactive.performClick()
                    assertEquals("Inactive and retired rows never launch", 1, launches.size)
                    panels.bind(true)
                    val active = repository()
                    assertTrue(active.isEnabled)
                    assertTrue(missing in visibleMessages())
                    original.performClick()
                    inactive.performClick()
                    assertEquals("Reactivation does not revive retired rows", 1, launches.size)
                    val oldDialog = requireNotNull(panels.currentDialog)
                    launch = {
                        panels.show("about")
                        throw SecurityException("Owned failure after replacement")
                    }
                    assertTrue(active.performClick())
                    assertEquals(2, launches.size)
                    assertNotSame(oldDialog, panels.currentDialog)
                    assertFalse(oldDialog.isShowing)
                    assertTrue(requireNotNull(panels.currentDialog).isShowing)
                    assertFalse("Old launch must not publish into a new About", denied in visibleMessages())
                    assertFalse("New About does not inherit an old incident", missing in visibleMessages())
                    // Rebuild from retained state: an old callback must not leave a hidden error to revive later.
                    panels.bind(false)
                    panels.bind(true)
                    assertFalse("Old failure cannot poison retained state for a later bind", denied in visibleMessages())
                    assertFalse(missing in visibleMessages())
                    active.performClick()
                    assertEquals(2, launches.size)
                    val fresh = repository()
                    launch = {}
                    assertTrue(fresh.performClick())
                    assertEquals(3, launches.size)
                    launch = { throw SecurityException("Owned current denial") }
                    assertTrue(fresh.performClick())
                    assertTrue(denied in visibleMessages())
                    panels.dispose()
                    panels.show("about")
                    assertFalse("Disposal and fresh admission clear old errors", denied in visibleMessages())
                    fresh.performClick()
                    assertEquals("Disposed actions remain retired", 4, launches.size)
                    launches.forEach { intent ->
                        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
                        assertEquals("https://github.com/SmallThingz/alldoc", intent.dataString)
                    }
                    assertEquals(source, fixture.reader.source)
                    assertSame(modelError, fixture.reader.errorPresentation)
                    assertTrue(dismissed.isEmpty())
                } finally { panels.dispose() }
            }
        }
        Unit
    }

    @Test fun openPanelUpdatesSystemBarContrastWithAppTheme(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        awaitReaderArtworkTexture()
        fixture.launch(width = 0)
        fixture.await { it.compoundSettingsReady }
        launchReaderTestActivity().use { scenario ->
            lateinit var panels: NativeReaderPanels
            val dismissed = mutableListOf<String>()
            scenario.onActivity { activity ->
                fixture.reader.updateAppTheme(AppTheme.LIGHT)
                panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId, { dismissed.add(it) }, {}, {}, {})
                panels.show("about")
            }
            fixture.await { it.appTheme == AppTheme.LIGHT }
            var firstWindow: android.view.Window? = null
            var repositoryGlyphs: List<Pair<ImageView, Drawable>>? = null
            var repositoryOwner: NativeSettingsRow? = null
            fun currentRepository(): NativeSettingsRow = descendants(requireNotNull(panels.currentDialog).contentRoot)
                .filterIsInstance<NativeSettingsRow>().single { it.contentDescription == "GitHub repository" }
            fun currentRepositoryGlyphs(row: NativeSettingsRow): List<Pair<ImageView, Drawable>> {
                val leading = (0 until row.childCount).map(row::getChildAt).filterIsInstance<ImageView>().single()
                val accessory = descendants(row).filterIsInstance<ImageView>().single { it !== leading }
                return listOf(leading, accessory).map { it to requireNotNull(it.drawable) }
            }
            fun assertSameRepositoryGlyphs(expected: List<Pair<ImageView, Drawable>>, actual: List<Pair<ImageView, Drawable>>) {
                expected.zip(actual).forEach { (before, after) ->
                    assertSame(before.first, after.first)
                    assertSame(before.second, after.second)
                }
            }
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK, AppTheme.LIGHT)) {
                fixture.act { it.updateAppTheme(theme) }
                fixture.await { it.appTheme == theme }
                var darkInk = 0
                scenario.onActivity { activity ->
                    panels.bind(true)
                    val window = requireNotNull(panels.currentDialog?.window)
                    if (firstWindow == null) firstWindow = window else assertSame(firstWindow, window)
                    assertEquals(activity.window.decorView.display?.displayId, window.decorView.display?.displayId)
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    assertEquals(theme == AppTheme.LIGHT, controller.isAppearanceLightStatusBars)
                    assertEquals(theme == AppTheme.LIGHT, controller.isAppearanceLightNavigationBars)
                    val row = currentRepository()
                    val actual = currentRepositoryGlyphs(row)
                    val first = repositoryGlyphs
                    if (first == null) {
                        repositoryOwner = row
                        repositoryGlyphs = actual
                    } else {
                        assertSame(repositoryOwner, row)
                        assertSameRepositoryGlyphs(first, actual)
                    }
                    if (theme == AppTheme.DARK)
                        darkInk = NativeControlStyle(NativeReaderTheme.palette(activity, fixture.reader.appAppearance)).palette.content
                }
                if (theme == AppTheme.DARK) {
                    // Attached rows can publish their terminal tint later than the system bar color.
                    val tintDeadline = SystemClock.uptimeMillis() + 5_000
                    var captured = false
                    while (!captured && SystemClock.uptimeMillis() < tintDeadline) {
                        scenario.onActivity {
                            assertSame(firstWindow, panels.currentDialog?.window)
                            val row = currentRepository()
                            assertSame(repositoryOwner, row)
                            val glyphs = currentRepositoryGlyphs(row)
                            assertSameRepositoryGlyphs(requireNotNull(repositoryGlyphs), glyphs)
                            val leading = glyphs[0].first
                            val accessory = glyphs[1].first
                            if (leading.imageTintList?.defaultColor == darkInk &&
                                accessory.imageTintList?.defaultColor == darkInk) {
                                assertReaderArtworkGrained(leading, R.drawable.ic_reader_github, darkInk, "About repository mark")
                                assertReaderArtworkGrained(accessory, R.drawable.ic_reader_open_in_new, darkInk, "About external-link glyph")
                                captured = true
                            }
                        }
                        if (!captured) SystemClock.sleep(16)
                    }
                    assertTrue("Retained About icons publish their Dark tint before paint capture", captured)
                }
            }
            scenario.onActivity {
                fun closeAction(): View = descendants(requireNotNull(panels.currentDialog?.window?.decorView))
                    .first { it.contentDescription == "Close About" }
                val originalClose = closeAction()
                assertTrue(originalClose.isEnabled)
                panels.bind(false)
                val inactiveClose = closeAction()
                assertFalse(inactiveClose.isEnabled)
                inactiveClose.performClick()
                originalClose.performClick()
                assertTrue("Inactive and retired actions cannot dismiss About", dismissed.isEmpty())
                panels.bind(true)
                val currentClose = closeAction()
                assertTrue(currentClose.isEnabled)
                assertNotSame(originalClose, currentClose)
                inactiveClose.performClick()
                assertTrue("A retired inactive action stays rejected after reactivation", dismissed.isEmpty())
                assertTrue(currentClose.performClick())
                currentClose.performClick()
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var complete = false
            while (!complete && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { complete = dismissed.isNotEmpty() }
                if (!complete) SystemClock.sleep(20)
            }
            scenario.onActivity {
                assertEquals("Current Close dismisses once; retired actions cannot repeat it", listOf("about"), dismissed)
                assertNull(panels.currentDialog)
                panels.dispose()
            }
        }
        Unit
    }
}
