package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.Rect
import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import smallthingz.ui.components.NativeMaterialButtonView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class NativeReaderTextRestorationTest {
    @Test fun ctrlZoomRepeatsUseExactPressIdentityAndMatchingReleaseRetires() = withZoomKeyboard { fixture ->
        val plus = fixture.press(KeyEvent.KEYCODE_PLUS)
        fixture.unchanged("An unowned positive repeat cannot start zoom") { fixture.key(plus, repeat = 1) }
        assertTrue(fixture.key(plus))
        fixture.settled(1.25f)
        assertTrue(fixture.key(plus, repeat = 1))
        fixture.settled(1.5625f)
        assertTrue("The exact terminal retires its press even after Ctrl is released",
            fixture.key(plus, action = KeyEvent.ACTION_UP, modifiers = 0))
        fixture.unchanged("A released positive repeat cannot rearm zoom") { fixture.key(plus, repeat = 2) }
        val minus = fixture.press(KeyEvent.KEYCODE_MINUS)
        assertTrue("A fresh press works after release", fixture.key(minus))
        fixture.settled(1.25f)
        fixture.unchanged("A duplicate initial DOWN is consumed without another step") { assertTrue(fixture.key(minus)) }
        fixture.unchanged("A different downTime cannot repeat this press") { fixture.key(minus.copy(downTime = minus.downTime + 1), repeat = 1) }
        fixture.unchanged("A different device cannot repeat this press") { fixture.key(minus.copy(device = minus.device + 1), repeat = 1) }
        fixture.unchanged("A different zoom key cannot repeat this press") { fixture.key(minus.copy(code = KeyEvent.KEYCODE_PLUS), repeat = 1) }
        fixture.unchanged("A different device's UP cannot retire this press") {
            fixture.key(minus.copy(device = minus.device + 1), action = KeyEvent.ACTION_UP)
        }
        assertTrue(fixture.key(minus, repeat = 1))
        fixture.settled(1f)
        assertTrue(fixture.key(minus, action = KeyEvent.ACTION_UP))
        fixture.unchanged("Minus repeats also retire on matching UP") { fixture.key(minus, repeat = 2) }
    }

    @Test fun ctrlZoomRepeatsCannotRearmAfterOwnerInvalidationAndFreshPressWorks() = withZoomKeyboard { fixture ->
        for (boundary in listOf("focus", "window-focus callback", "document", "inactive", "search", "Ctrl release", "Alt repeat", "Meta repeat")) {
            fixture.reset()
            val held = fixture.press(KeyEvent.KEYCODE_PLUS)
            assertTrue(fixture.key(held))
            fixture.settled(1.25f)
            when (boundary) {
                "focus" -> fixture.onMain {
                    assertTrue(fixture.focusTarget.requestFocus())
                    assertFalse("Focus must leave the entire reader", fixture.view.hasFocus())
                    assertTrue(fixture.view.requestFocus())
                }
                "window-focus callback" -> fixture.onMain {
                    // Callback retirement only; this does not claim an OS window transition.
                    fixture.view.onWindowFocusChanged(false)
                    fixture.view.onWindowFocusChanged(true)
                }
                "document" -> fixture.onMain { fixture.documentKey++; fixture.bind() }
                "inactive" -> fixture.onMain { fixture.bind(active = false); fixture.bind() }
                "search" -> fixture.onMain { fixture.bind(searching = true); fixture.bind() }
                "Ctrl release" -> fixture.unchanged("Modifier-key release retires the held zoom press") {
                    fixture.key(held.copy(code = KeyEvent.KEYCODE_CTRL_LEFT), action = KeyEvent.ACTION_UP, modifiers = 0)
                }
                "Alt repeat", "Meta repeat" -> fixture.unchanged("Disallowed modifiers retire the owned repeat without zoom") {
                    val invalid = KeyEvent.META_CTRL_ON or (if (boundary == "Alt repeat") KeyEvent.META_ALT_ON else KeyEvent.META_META_ON)
                    assertTrue("The owned invalid repeat is consumed while retiring",
                        fixture.key(held, repeat = 1, modifiers = invalid))
                }
            }
            fixture.ready()
            fixture.unchanged("$boundary must require a fresh press after normal admission returns") { fixture.key(held, repeat = 2) }
            val fresh = fixture.press(KeyEvent.KEYCODE_PLUS)
            assertTrue("A fresh initial press must recover after $boundary", fixture.key(fresh))
            fixture.settled(1.5625f)
            assertTrue(fixture.key(fresh, action = KeyEvent.ACTION_UP))
        }
    }

    @Test fun ctrlZoomRepeatRetiresWhenDiagramControlLeavesAndRegainsReaderFocus() =
        withZoomKeyboard(MarkdownDocument.parse("```mermaid\n\n```")) { fixture ->
            lateinit var control: NativeMaterialButtonView
            fixture.onMain {
                control = fixture.sourceAction()
                assertFalse("The source action must not create a text input connection", control.onCheckIsTextEditor())
                assertTrue("The source action must not own an editable or selectable descendant",
                    nativeTestViews(control).filterIsInstance<TextView>().none {
                        it.onCheckIsTextEditor() || it.keyListener != null || it.movementMethod != null || it.isTextSelectable
                    })
                val node = requireNotNull(control.createAccessibilityNodeInfo())
                try {
                    assertFalse(node.isEditable)
                    val actions = node.actionList
                    assertFalse(actions.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION })
                    assertTrue(actions.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK })
                } finally { @Suppress("DEPRECATION") node.recycle() }
                assertTrue(control.requestFocusFromTouch())
                assertSame(control, fixture.view.findFocus())
                assertTrue(fixture.view.hasFocus())
                assertFalse("The real diagram control owns focus, not the reader itself", fixture.view.isFocused)
            }
            // At 1f Ctrl+0 owns a press without animating or rebuilding the diagram row.
            // A handled positive repeat proves that ownership exists before focus leaves.
            val held = fixture.press(KeyEvent.KEYCODE_0)
            fixture.unchanged("The reset press keeps this exact focused diagram control") {
                assertTrue(fixture.key(held))
                assertTrue(fixture.key(held, repeat = 1))
            }
            fixture.onMain {
                assertSame(control, fixture.sourceAction())
                assertTrue(control.isAttachedToWindow && control.isFocused)
                assertSame(control, fixture.view.findFocus())
                assertTrue(fixture.focusTarget.requestFocus())
                assertSame(fixture.focusTarget, fixture.view.rootView.findFocus())
                assertFalse("Focus leaves the entire reader without a key event", fixture.view.hasFocus())
                assertFalse(control.isFocused)
                assertTrue(control.requestFocusFromTouch())
                assertSame("The same real control returns without a bind or zoom reflow", control, fixture.sourceAction())
                assertSame(control, fixture.view.findFocus())
                assertTrue(fixture.view.hasFocus())
                assertFalse(fixture.view.isFocused)
            }
            fixture.unchanged("Returning to the same descendant cannot revive the old reset press") {
                // Neither selection shortcuts nor a NativeButton own Ctrl+0. Consumption
                // would disclose a stale zoom owner even though reset at 1f cannot zoom.
                assertFalse(fixture.key(held, repeat = 2))
            }
            fixture.onMain {
                assertSame(control, fixture.sourceAction())
                assertTrue(control.isAttachedToWindow && control.isFocused)
            }
            val fresh = fixture.press(KeyEvent.KEYCODE_PLUS)
            assertTrue("A fresh press works from the returned diagram control", fixture.key(fresh))
            assertTrue(fixture.key(fresh, action = KeyEvent.ACTION_UP))
            fixture.settled(1.25f)
        }

    @Test fun focusedDiagramToggleKeepsItsScreenAnchorForShortAndSplitSource() {
        for (splitSource in listOf(false, true)) {
            val diagramSource = "flowchart LR\n    A[Owned Alpha] --> B[Owned Beta]" +
                if (splitSource) "\n" + (0 until 240).joinToString("\n") { "%% Owned comment $it for bounded source chunks" } else ""
            val markdown = MarkdownDocument.parse("Owned introduction.\n\nA second paragraph before the diagram.\n\n" +
                "```mermaid\n$diagramSource\n```\n\n" + "Following owned prose keeps the diagram away from the document end.\n\n".repeat(60))
            val diagram = markdown.diagrams().single()
            val canonical = markdown.plainText.substring(diagram.start, diagram.end)
            assertEquals(splitSource, canonical.length > 8192)
            withZoomKeyboard(markdown) { fixture ->
                fun row(): NativeMarkdownDiagramRow? = nativeTestViews(fixture.view)
                    .filterIsInstance<NativeMarkdownDiagramRow>().singleOrNull()
                fun imageReady(): Boolean = row()?.let { target ->
                    target.showsImage && nativeTestViews(target).filterIsInstance<android.widget.ImageView>().any {
                        val bitmap = (it.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                        it.isShown && !it.isLayoutRequested && it.width > 0 && it.height > 0 &&
                            it.width == it.layoutParams.width && it.height == it.layoutParams.height &&
                            bitmap != null && !bitmap.isRecycled
                    }
                } == true
                fun settleLayout() {
                    val frames = AtomicInteger()
                    val probe = object : Runnable {
                        override fun run() { if (frames.incrementAndGet() < 2) fixture.view.postOnAnimation(this) }
                    }
                    fixture.onMain { fixture.view.postOnAnimation(probe) }
                    try {
                        await(fixture.scenario) { frames.get() >= 2 && !fixture.view.isLayoutRequested &&
                            !fixture.view.isComputingLayout && !fixture.view.hasPendingAdapterUpdates() }
                    } finally { fixture.onMain { fixture.view.removeCallbacks(probe) } }
                }
                fun screenBounds(view: View): Rect {
                    val origin = IntArray(2).also(view::getLocationOnScreen)
                    return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
                }
                lateinit var originalRow: NativeMarkdownDiagramRow
                lateinit var control: NativeMaterialButtonView
                var rowTop = 0
                var controlTop = 0
                var initialRows = 0
                fun assertAnchor() {
                    assertSame("The toggle must retain its diagram row, split=$splitSource", originalRow, row())
                    assertTrue(control.isAttachedToWindow && control.isFocused)
                    assertSame("Keyboard focus must stay on the same toggle", control, fixture.view.findFocus())
                    assertEquals("Toggling must not navigate the row to the reading top", rowTop, screenBounds(originalRow).top)
                    val bounds = screenBounds(control)
                    assertEquals("The focused control must retain its screen Y", controlTop, bounds.top)
                    val visible = Rect()
                    assertTrue(control.getGlobalVisibleRect(visible))
                    assertEquals("The complete control must remain visible", bounds, visible)
                    val reading = screenBounds(fixture.view)
                    assertTrue("The control must clear the header runway", bounds.top >= reading.top + fixture.view.paddingTop)
                    assertTrue("The control must clear the dock runway", bounds.bottom <= reading.bottom - fixture.view.paddingBottom)
                }
                fun enter() {
                    val press = fixture.press(KeyEvent.KEYCODE_ENTER)
                    assertTrue(fixture.key(press, modifiers = 0))
                    assertTrue(fixture.key(press, action = KeyEvent.ACTION_UP, modifiers = 0))
                }
                fixture.onMain { activity -> fixture.view.setContentRunway(0, activity.readerDp(72), 0, activity.readerDp(80)) }
                await(fixture.scenario) { imageReady() }
                settleLayout()
                fixture.onMain { activity ->
                    originalRow = requireNotNull(row())
                    control = fixture.sourceAction()
                    assertTrue(control.requestFocusFromTouch())
                    initialRows = requireNotNull(fixture.view.adapter).itemCount
                    val manager = fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
                    val index = requireNotNull(fixture.view.findContainingViewHolder(originalRow)).bindingAdapterPosition
                    assertTrue("Leading prose must precede the diagram", index > 0)
                    val usableHeight = fixture.view.height - fixture.view.paddingTop - fixture.view.paddingBottom
                    assertTrue("The owned viewport must fit the control below its header", usableHeight > activity.readerDp(96))
                    manager.scrollToPositionWithOffset(index, usableHeight / 3)
                }
                settleLayout()
                fixture.onMain { activity ->
                    rowTop = screenBounds(originalRow).top
                    controlTop = screenBounds(control).top
                    assertTrue("The test must begin away from the reading top",
                        controlTop > screenBounds(fixture.view).top + fixture.view.paddingTop + activity.readerDp(16))
                    assertAnchor()
                }
                enter()
                await(fixture.scenario) {
                    val text = originalRow.sourceScroll.getChildAt(0) as? TextView
                    control.contentDescription?.toString() == "Show diagram" && originalRow.sourceScroll.isShown &&
                        text?.text?.isNotEmpty() == true && text.layout != null && !text.isLayoutRequested &&
                        !originalRow.sourceScroll.isLayoutRequested && !originalRow.isLayoutRequested
                }
                settleLayout()
                fixture.onMain {
                    assertAnchor()
                    val shown = (originalRow.sourceScroll.getChildAt(0) as TextView).text.toString()
                    assertTrue("The source head must contain authored graph text", shown.contains("Owned Alpha") && shown.contains("Owned Beta"))
                    if (splitSource) {
                        assertTrue("Split source must retain the exact canonical head", shown.isNotEmpty() && canonical.startsWith(shown))
                        assertTrue("Long source must expose continuation rows", requireNotNull(fixture.view.adapter).itemCount > initialRows)
                    } else {
                        // A following Markdown block contributes one displayed separator newline.
                        assertEquals("Short source must expose all canonical code units and its boundary", canonical + "\n", shown)
                        assertEquals(initialRows, requireNotNull(fixture.view.adapter).itemCount)
                    }
                    assertFalse(originalRow.showsImage)
                }
                enter()
                await(fixture.scenario) { control.contentDescription?.toString() == "Show source" && imageReady() }
                settleLayout()
                fixture.settled(1f)
                fixture.onMain {
                    assertAnchor()
                    assertSame(control, fixture.sourceAction())
                    assertEquals("Returning to Diagram must retire source continuation rows", initialRows, requireNotNull(fixture.view.adapter).itemCount)
                    assertFalse("Hidden source cannot own keyboard focus", originalRow.sourceScroll.hasFocus())
                }
            }
        }
    }

    @Test fun plainAndMarkdownGlyphReturnsToSamePositionAfterHeightRoundTrip() {
        for (rich in listOf(false, true)) {
            val marker = "TARGET final line."
            val authored = (0 until 160).joinToString("\n\n", postfix = "\n\n$marker") { "Paragraph $it with words to wrap." }
            val markdown = if (rich) MarkdownDocument.parse(authored) else null
            val text = markdown?.plainText ?: authored
            assertTrue(text.contains(marker))
            val anchor = TextPosition(text.indexOf(marker), .25f)
            val writes = AtomicInteger()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            lateinit var view: NativeReaderTextView
            launchReaderTestActivity().use { scenario ->
                try {
                    scenario.onActivity { activity ->
                        view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                            onPosition = { _, _ -> writes.incrementAndGet() }, onScrollEnd = {},
                            onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                        ))
                        val root = FrameLayout(activity)
                        root.addView(view, FrameLayout.LayoutParams(500, 500))
                        activity.setContentView(root)
                        view.bind(NativeReaderTextState(1, text, markdown, false, anchor, Color.BLACK, Color.WHITE, "", true))
                    }
                    await(scenario) { markerVisible(view, marker) }
                    var before = Rect()
                    scenario.onActivity { before = requireNotNull(markerBounds(view, marker)) }
                    scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(500, 700) }
                    await(scenario) { view.height == 700 && markerVisible(view, marker) }
                    scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(500, 500) }
                    await(scenario) { view.height == 500 && markerVisible(view, marker) }
                    scenario.onActivity {
                        val after = requireNotNull(markerBounds(view, marker))
                        assertEquals("Source glyph top must return after height change, rich=$rich", before.top.toDouble(), after.top.toDouble(), 1.0)
                        assertEquals("Source glyph bottom must return after height change, rich=$rich", before.bottom.toDouble(), after.bottom.toDouble(), 1.0)
                        assertEquals("Layout clamps must not replace the saved source anchor", 0, writes.get())
                    }
                    scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(500, 0) }
                    await(scenario) { view.height == 0 }
                    scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(500, 500) }
                    await(scenario) { view.height == 500 && markerVisible(view, marker) }
                    scenario.onActivity {
                        val after = requireNotNull(markerBounds(view, marker))
                        assertEquals("Source glyph top must return after zero height, rich=$rich", before.top.toDouble(), after.top.toDouble(), 1.0)
                        assertEquals("Source glyph bottom must return after zero height, rich=$rich", before.bottom.toDouble(), after.bottom.toDouble(), 1.0)
                        assertEquals("Zero-height layout must not replace the saved source anchor", 0, writes.get())
                    }
                } finally {
                    scenario.onActivity { view.dispose() }
                    scope.cancel()
                }
            }
        }
    }

    @Test fun inactiveReaderStopsIntermediateZoomAndFreshZoomWorksAfterResume() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val source = "Owned text and zoom anchor.\n".repeat(150)
        val position = AtomicReference(TextPosition())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        fun state(active: Boolean) = NativeReaderTextState(1, source, null, false, position.get(), Color.BLACK, Color.WHITE, "", active)
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {},
                        onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(state(true))
                }
                await(scenario) { view.adapter?.itemCount?.let { it > 0 } == true }
                scenario.onActivity {
                    val action = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                    assertTrue(view.performAccessibilityAction(action.id, null))
                }
                await(scenario) { position.get().zoom > 1f && position.get().zoom < 1.25f }
                scenario.onActivity { view.bind(state(false)) }
                val stopped = position.get()
                assertTrue(stopped.zoom > 1f && stopped.zoom < 1.25f)
                SystemClock.sleep(300)
                assertEquals("Covered zoom must not finish in the background", stopped, position.get())
                scenario.onActivity {
                    view.bind(state(true))
                    val action = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                    assertTrue(view.performAccessibilityAction(action.id, null))
                }
                await(scenario) { position.get().zoom >= stopped.zoom * 1.25f - .001f }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun retainedMatchNavigationCannotChangeCoveredText() {
        val source = "Needle first\nNeedle second\nNeedle third"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        val results = AtomicReference<Pair<Int, Int>>()
        val state = NativeReaderTextState(1, source, null, false, TextPosition(), Color.BLACK, Color.WHITE, "Needle", true)
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { _, index, total -> results.set(index to total) },
                    ))
                    activity.setContentView(view)
                    view.bind(state)
                }
                await(scenario) { results.get() == (1 to 3) }
                scenario.onActivity {
                    val before = view.selectedSearchOffset()
                    view.bind(state.copy(active = false))
                    view.stepMatch(1)
                    assertEquals("Covered text must reject retained match navigation", before, view.selectedSearchOffset())
                    assertEquals(1 to 3, results.get())
                    view.bind(state)
                    view.stepMatch(1)
                    assertEquals(2 to 3, results.get())
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun runwayKeepsFirstAndLastLinesClearWithoutMovingTheViewport() {
        val first = "FIRST readable line"
        val last = "LAST readable line"
        val source = first + "\n" + (0 until 100).joinToString("\n") { "Body paragraph $it" } + "\n" + last
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, _ -> }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    val root = FrameLayout(activity)
                    root.addView(view, FrameLayout.LayoutParams(600, 900))
                    activity.setContentView(root)
                    view.setContentRunway(0, 72, 0, 80)
                    view.bind(NativeReaderTextState(1, source, null, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { markerVisible(view, first) }
                scenario.onActivity {
                    val bounds = requireNotNull(markerBounds(view, first))
                    val visible = Rect().also { view.getGlobalVisibleRect(it) }
                    assertTrue("First line must clear the header", bounds.top >= visible.top + 72)
                    view.scrollToPosition(view.adapter!!.itemCount - 1)
                }
                await(scenario) { markerVisible(view, last) }
                scenario.onActivity {
                    val before = requireNotNull(markerBounds(view, last))
                    val visible = Rect().also { view.getGlobalVisibleRect(it) }
                    assertTrue("Last line must clear the dock", before.bottom <= visible.bottom - 80)
                    val offset = view.computeVerticalScrollOffset()
                    view.setContentRunway(0, 72, 0, 80)
                    assertEquals(offset, view.computeVerticalScrollOffset())
                    assertEquals(before, markerBounds(view, last))
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun accessibleZoomRetainsAnchorAndInactiveReaderRejectsResetKey() {
        val marker = "TARGET zoom anchor"
        val source = "Before paragraph.\n".repeat(200) + marker + "\n" + "After paragraph.\n".repeat(200)
        val position = AtomicReference(TextPosition(source.indexOf(marker)))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var view: NativeReaderTextView
        fun state(active: Boolean) = NativeReaderTextState(1, source, null, false, position.get(),
            Color.BLACK, Color.WHITE, "", active)
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {},
                        onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(state(true))
                }
                await(scenario) { markerVisible(view, marker) }
                scenario.onActivity {
                    val action = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                    assertTrue(view.performAccessibilityAction(action.id, null))
                }
                await(scenario) { position.get().zoom == 1.25f && markerVisible(view, marker) }
                assertEquals("Zoom must retain the source character", source.indexOf(marker), position.get().offset)
                scenario.onActivity {
                    view.isFocusableInTouchMode = true
                    view.requestFocus()
                    val now = SystemClock.uptimeMillis()
                    assertTrue(view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_0, 0, KeyEvent.META_CTRL_ON)))
                    assertTrue(view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_0, 0, KeyEvent.META_CTRL_ON)))
                }
                await(scenario) { position.get().zoom == 1f && markerVisible(view, marker) }
                scenario.onActivity {
                    val action = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }
                    assertTrue(view.performAccessibilityAction(action.id, null))
                }
                await(scenario) { position.get().zoom == 1.25f }
                scenario.onActivity {
                    view.bind(state(false))
                    assertTrue(view.createAccessibilityNodeInfo().actionList.none { it.label == "Zoom in" })
                    val now = SystemClock.uptimeMillis()
                    view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_0, 0, KeyEvent.META_CTRL_ON))
                    view.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_0, 0, KeyEvent.META_CTRL_ON))
                    assertEquals(1.25f, position.get().zoom, 0f)
                }
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun nearEndAnchorSurvivesReflowAndRecreationWithoutPublishingLayoutClamps() {
        val marker = "TARGET final line."
        val source = (0 until 599).joinToString("\n", postfix = "\n$marker") {
            "Line $it has enough text to wrap differently when the viewport changes."
        }
        val saved = TextPosition(source.indexOf(marker), .35f)
        val writes = AtomicInteger()
        val flushes = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var root: FrameLayout
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            fun attach(activity: ReaderTestActivity, width: Int, height: Int) {
                view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                    onPosition = { _, _ -> writes.incrementAndGet() }, onScrollEnd = { flushes.incrementAndGet() },
                    onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                ))
                root.addView(view, FrameLayout.LayoutParams(width, height))
                view.bind(NativeReaderTextState(1, source, null, false, saved, Color.BLACK, Color.WHITE, "", true))
            }
            try {
                scenario.onActivity { activity ->
                    root = FrameLayout(activity)
                    activity.setContentView(root)
                    attach(activity, 420, 540)
                }
                await(scenario) { markerVisible(view, marker) }
                scenario.onActivity {
                    view.layoutParams = FrameLayout.LayoutParams(640, 540)
                }
                await(scenario) { markerVisible(view, marker) }
                var beforeZero = Rect()
                scenario.onActivity { beforeZero = requireNotNull(markerBounds(view, marker)) }
                scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(640, 0) }
                await(scenario) { view.height == 0 }
                scenario.onActivity { view.layoutParams = FrameLayout.LayoutParams(640, 540) }
                await(scenario) { markerVisible(view, marker) }
                scenario.onActivity {
                    val restored = requireNotNull(markerBounds(view, marker))
                    assertEquals("Height round trip keeps the glyph top", beforeZero.top.toDouble(), restored.top.toDouble(), 1.0)
                    assertEquals("Height round trip keeps the glyph bottom", beforeZero.bottom.toDouble(), restored.bottom.toDouble(), 1.0)
                }
                scenario.onActivity { activity ->
                    root.removeView(view)
                    view.dispose()
                    attach(activity, 640, 540)
                }
                await(scenario) { markerVisible(view, marker) }
                assertEquals("Layout restoration must not overwrite the saved source anchor", 0, writes.get())
                assertEquals("Restoration is not a user scroll", 0, flushes.get())
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    @Test fun savedHeadingSurvivesMountedDiagramGrowthAndTerminalGeometry() {
        // An earlier growing row can displace the target; a trailing one can release its end clamp.
        for (trailing in listOf(false, true)) withDiagramRestore(2, trailing) { fixture ->
            val saved = fixture.saved.copy(fraction = .37f)
            fixture.onMain { fixture.bind(saved) }
            fixture.settle()
            fixture.onMain {
                assertTrue("Both old-bind producers and saved heading must share a mounted viewport",
                    fixture.rows.all { it.isAttachedToWindow } && markerVisible(fixture.view, fixture.target))
            }
            // These callbacks were bound before this newer saved-position request.
            fixture.release[0].countDown()
            await(fixture.scenario) {
                val texts = nativeTestViews(fixture.rows[0]).filterIsInstance<TextView>()
                texts.any { it.isShown && it.text.toString() == "Diagram could not be rendered." } &&
                    texts.any { it.isShown && it.text.toString() == "Details" } &&
                    texts.none { it.isShown && it.text.toString() == "Rendering diagram…" }
            }
            fixture.settle()
            fixture.release[1].countDown()
            await(fixture.scenario) { fixture.imageReady(1) }
            fixture.settle()
            var delayed: Rect? = null
            fixture.onMain {
                assertTrue("The controlled row must really grow", fixture.rows[1].height > fixture.initialHeights[1])
                delayed = markerBounds(fixture.view, fixture.target)
            }
            // Obtain the control pose only after all row geometry is complete. These new
            // requests also exercise already-complete content at the participant snapshot.
            // Old code may detach the displaced target: do not await its failed visibility.
            fixture.onMain { fixture.bind(saved.copy(fraction = .05f)) }
            await(fixture.scenario) { markerVisible(fixture.view, fixture.target) }
            fixture.settle()
            fixture.onMain { fixture.bind(saved) }
            await(fixture.scenario) { markerVisible(fixture.view, fixture.target) }
            fixture.settle()
            fixture.onMain {
                val expected = requireNotNull(markerBounds(fixture.view, fixture.target))
                assertNotNull("Geometry completion must retain the saved non-diagram target, trailing=$trailing", delayed)
                assertEquals("Delayed and settled restoration must place the same source line, trailing=$trailing",
                    expected.top.toDouble(), requireNotNull(delayed).top.toDouble(), 1.0)
                assertEquals(expected.bottom.toDouble(), requireNotNull(delayed).bottom.toDouble(), 1.0)
                assertEquals("No-input geometry settlement must not replace the saved position", 0, fixture.writes.get())
                assertEquals("Restoration is not a user scroll", 0, fixture.flushes.get())
            }
        }
    }

    @Test fun emptySearchActivationKeepsSavedHeadingThroughLateDiagramGrowth() =
        withDiagramRestore(1, preparedInactive = true) { fixture ->
            // mount activates the prepared reader with the original saved position and empty
            // query. Do not create a replacement restore before the delayed row completes.
            fixture.release[0].countDown()
            await(fixture.scenario) { fixture.imageReady(0) }
            fixture.settle()
            var activated: Rect? = null
            fixture.onMain {
                assertTrue("The deferred real row must change geometry", fixture.rows[0].height > fixture.initialHeights[0])
                activated = markerBounds(fixture.view, fixture.target)
            }
            // Compare the initial lifecycle restore with the same request after geometry is
            // already complete. A lost target is recorded, not awaited indefinitely.
            fixture.onMain { fixture.bind(fixture.saved.copy(fraction = .05f)) }
            await(fixture.scenario) { markerVisible(fixture.view, fixture.target) }
            fixture.settle()
            fixture.onMain { fixture.bind(fixture.saved) }
            await(fixture.scenario) { markerVisible(fixture.view, fixture.target) }
            fixture.settle()
            fixture.onMain {
                val expected = requireNotNull(markerBounds(fixture.view, fixture.target))
                assertNotNull("Replaying unchanged empty search must not retire the activation restore", activated)
                assertEquals(expected.top.toDouble(), requireNotNull(activated).top.toDouble(), 1.0)
                assertEquals(expected.bottom.toDouble(), requireNotNull(activated).bottom.toDouble(), 1.0)
                assertEquals("Activation and passive geometry must not overwrite the saved anchor", 0, fixture.writes.get())
                assertEquals("Empty-search replay is not a user scroll", 0, fixture.flushes.get())
            }
        }

    @Test fun predecessorGrowthKeepsTheReadyFollowingDiagramAtLayoutAndDrawBoundaries() {
        for (wrapHeight in listOf(false, true)) withDiagramRestore(2, trailing = true,
            retainedFollowing = true, wrapHeight = wrapHeight) { fixture ->
            // B remains pending before the saved heading; A2 after it is already readable.
            fixture.release[1].countDown()
            await(fixture.scenario) { fixture.imageReady(1) }
            fixture.settle()
            val layoutSamples = AtomicInteger()
            val preDrawSamples = AtomicInteger()
            val drawnGrowth = AtomicInteger()
            val layoutFailure = AtomicReference<String?>()
            val drawFailure = AtomicReference<String?>()
            lateinit var accepted: android.graphics.Bitmap
            lateinit var image: android.widget.ImageView
            lateinit var tree: android.view.ViewTreeObserver
            var anchor = Rect()
            var viewportWidth = 0
            var viewportHeight = 0
            var imageWidth = 0
            var imageHeight = 0
            var rowHeight = 0
            fixture.onMain {
                anchor = requireNotNull(markerBounds(fixture.view, fixture.target))
                assertTrue(markerVisible(fixture.view, fixture.target))
                image = nativeTestViews(fixture.rows[1]).filterIsInstance<android.widget.ImageView>().single()
                accepted = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                viewportWidth = fixture.view.width
                viewportHeight = fixture.view.height
                imageWidth = image.width
                imageHeight = image.height
                rowHeight = fixture.rows[1].height
                val visibleImage = Rect()
                assertTrue("The accepted A2 image is actually visible", image.getGlobalVisibleRect(visibleImage))
                assertEquals(imageWidth, visibleImage.width())
                assertEquals(imageHeight, visibleImage.height())
                assertEquals("Both measurement modes use the actual bounded viewport",
                    (fixture.view.parent as View).height, viewportHeight)
                assertEquals(1, fixture.productions[1].get())
                assertEquals(1, fixture.firstRasters[1].get())
                tree = fixture.view.viewTreeObserver
                assertTrue(tree.isAlive)
            }
            fun observe(stage: String, failure: AtomicReference<String?>) {
                val bounds = markerBounds(fixture.view, fixture.target)
                val bitmap = (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                val visibleImage = Rect()
                val imageVisible = image.getGlobalVisibleRect(visibleImage)
                val issue = when {
                    fixture.view.width != viewportWidth || fixture.view.height != viewportHeight ||
                        fixture.view.scaleX != 1f || fixture.view.scaleY != 1f -> "viewport or zoom changed"
                    bounds == null || !markerVisible(fixture.view, fixture.target) -> "saved heading is absent"
                    bounds.top != anchor.top || bounds.bottom != anchor.bottom ->
                        "saved heading moved from $anchor to $bounds"
                    !fixture.rows[1].isAttachedToWindow || !image.isShown || !imageVisible ||
                        visibleImage.width() != imageWidth || visibleImage.height() != imageHeight ->
                        "accepted A2 left its fully visible image bounds"
                    bitmap !== accepted || accepted.isRecycled -> "accepted A2 raster was retired or replaced"
                    image.width != imageWidth || image.height != imageHeight || fixture.rows[1].height != rowHeight ->
                        "unchanged A2 geometry changed"
                    nativeTestViews(fixture.rows[1]).filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString() == "Rendering diagram…"
                    } -> "accepted A2 returned to Rendering"
                    fixture.productions[1].get() != 1 -> "A2 producer restarted"
                    else -> null
                }
                if (issue != null) failure.compareAndSet(null, "$stage, wrapHeight=$wrapHeight: $issue")
            }
            val layoutObserver = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                layoutSamples.incrementAndGet()
                observe("completed layout", layoutFailure)
            }
            val preDrawObserver = android.view.ViewTreeObserver.OnPreDrawListener {
                preDrawSamples.incrementAndGet()
                observe("pre-draw", layoutFailure)
                true
            }
            val drawObserver = android.view.ViewTreeObserver.OnDrawListener {
                // A cancelled pre-draw is not visual evidence. This samples actual drawing too.
                observe("draw", drawFailure)
                if (fixture.rows[0].height > fixture.initialHeights[0]) drawnGrowth.incrementAndGet()
            }
            fixture.onMain {
                tree.addOnGlobalLayoutListener(layoutObserver)
                tree.addOnPreDrawListener(preDrawObserver)
                tree.addOnDrawListener(drawObserver)
            }
            try {
                fixture.release[0].countDown()
                await(fixture.scenario) { fixture.firstRasters[0].get() > 0 && drawnGrowth.get() > 0 }
                fixture.settle()
                fixture.onMain {
                    assertTrue("Observe the completed native layout", layoutSamples.get() > 0)
                    assertTrue("Observe draw preparation", preDrawSamples.get() > 0)
                    assertTrue("Observe actual drawing after B grows", drawnGrowth.get() > 0)
                    assertNull("No completed layout/pre-draw may expose a different target", layoutFailure.get())
                    assertNull("No drawn frame may replace the ready A2 with B or a placeholder", drawFailure.get())
                    assertTrue(fixture.imageReady(1))
                    assertSame(accepted, (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                    assertEquals("No additional A2 producer", 1, fixture.productions[1].get())
                    // onRasterReady is once per supplied graphic; bitmap identity above also
                    // detects accepted reraster replacement from a retained graphic.
                    assertEquals(1, fixture.firstRasters[1].get())
                    assertEquals(0, fixture.writes.get())
                    assertEquals(0, fixture.flushes.get())
                }
            } finally {
                fixture.onMain {
                    if (tree.isAlive) {
                        tree.removeOnGlobalLayoutListener(layoutObserver)
                        tree.removeOnPreDrawListener(preDrawObserver)
                        tree.removeOnDrawListener(drawObserver)
                    }
                }
            }
        }
    }

    @Test fun ordinaryPauseKeepsCompletedRowAndFollowingHeadingAtActualDraw() =
        withDiagramRestore(1, graphicSize = 4096 to 256, isolatedConfiguration = true) { fixture ->
            fixture.release[0].countDown()
            await(fixture.scenario) { fixture.imageReady(0) }
            fixture.settle()
            lateinit var row: NativeMarkdownDiagramRow
            lateinit var image: android.widget.ImageView
            lateinit var accepted: android.graphics.Bitmap
            lateinit var tree: android.view.ViewTreeObserver
            var rowBounds = Rect()
            var heading = Rect()
            val phase = AtomicInteger()
            val draws = List(2) { AtomicInteger() }
            val failure = AtomicReference<String?>()
            fun screenBounds(view: View): Rect {
                val origin = IntArray(2)
                view.getLocationOnScreen(origin)
                return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
            }
            fixture.onMain {
                row = fixture.rows.single()
                image = nativeTestViews(row).filterIsInstance<android.widget.ImageView>().single()
                accepted = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                rowBounds = screenBounds(row)
                heading = requireNotNull(markerBounds(fixture.view, fixture.target))
                val visible = Rect()
                assertTrue(row.getGlobalVisibleRect(visible))
                assertEquals("The complete accepted row is initially visible", rowBounds, visible)
                assertTrue(markerVisible(fixture.view, fixture.target))
                assertEquals(1, fixture.productions.single().get())
                assertEquals(1, fixture.firstRasters.single().get())
                tree = fixture.view.viewTreeObserver
            }
            val draw = android.view.ViewTreeObserver.OnDrawListener {
                val current = (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                val issue = when {
                    current !== accepted || accepted.isRecycled -> "accepted bitmap was replaced"
                    screenBounds(row) != rowBounds -> "whole row moved or changed height"
                    markerBounds(fixture.view, fixture.target) != heading -> "following heading moved"
                    nativeTestViews(row).filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString() == "Rendering diagram…"
                    } -> "completed row added loading feedback"
                    fixture.productions.single().get() != 1 || fixture.firstRasters.single().get() != 1 ->
                        "completed presentation restarted production or raster"
                    else -> null
                }
                if (issue != null) failure.compareAndSet(null, issue)
                draws[phase.get()].incrementAndGet()
            }
            fixture.onMain { tree.addOnDrawListener(draw) }
            try {
                fixture.onMain {
                    draws[0].set(0)
                    fixture.bind(fixture.saved, active = false, retainPaused = true)
                    fixture.bind(fixture.saved, active = false, retainPaused = true)
                    fixture.view.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                    val actual = android.content.res.Configuration(row.resources.configuration)
                    val unrelated = android.content.res.Configuration(actual).apply {
                        orientation = if (orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
                            android.content.res.Configuration.ORIENTATION_LANDSCAPE
                        else android.content.res.Configuration.ORIENTATION_PORTRAIT
                    }
                    fixture.view.onConfigurationChanged(unrelated)
                    assertEquals("A callback argument need not change this row's effective resources", actual, row.resources.configuration)
                    assertSame("An unrelated callback preserves the accepted presentation", accepted,
                        (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                    fixture.view.invalidate()
                }
                await(fixture.scenario) { draws[0].get() > 0 }
                fixture.onMain {
                    assertSame(accepted, (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                    phase.set(1)
                    fixture.bind(fixture.saved)
                    fixture.view.invalidate()
                }
                await(fixture.scenario) { draws[1].get() > 0 }
                fixture.settle()
                fixture.onMain {
                    assertNull("Pause and resume must preserve actual drawn content and geometry", failure.get())
                    assertEquals(0, fixture.writes.get())
                    assertEquals(0, fixture.flushes.get())
                }
            } finally { fixture.onMain { if (tree.isAlive) tree.removeOnDrawListener(draw) } }

            // These are the owned view's public callbacks, not simulated process delivery.
            for (boundary in listOf("pressure", "low memory", "configuration", "nonvisible", "navigation")) {
                lateinit var retired: android.graphics.Bitmap
                fixture.onMain {
                    retired = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                    if (boundary == "nonvisible") row.visibility = View.INVISIBLE
                    fixture.bind(fixture.saved, active = false, retainPaused = true)
                    if (boundary != "nonvisible") assertSame(retired,
                        (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                    when (boundary) {
                        "pressure" -> fixture.view.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                        "low memory" -> fixture.view.onLowMemory()
                        "configuration" -> {
                            val prior = android.content.res.Configuration(row.resources.configuration)
                            fixture.updateOwnedConfiguration(android.content.res.Configuration(prior).apply {
                                orientation = if (orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
                                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                                else android.content.res.Configuration.ORIENTATION_PORTRAIT
                            })
                            assertNotEquals(prior, row.resources.configuration)
                            // Revocation follows actual Resources, even if the callback's
                            // application-level argument still describes the earlier configuration.
                            fixture.view.onConfigurationChanged(prior)
                        }
                        "navigation" -> fixture.bind(fixture.saved, active = false)
                    }
                    assertTrue("$boundary revokes accepted pixels", retired.isRecycled)
                    assertNull(image.drawable)
                    fixture.bind(fixture.saved, active = false, retainPaused = true)
                    assertNull("An inactive rebind cannot replenish $boundary", image.drawable)
                    row.visibility = View.VISIBLE
                    fixture.bind(fixture.saved)
                }
                await(fixture.scenario) { fixture.imageReady(0) }
                fixture.settle()
                fixture.onMain {
                    assertNotSame("Active presentation recovers after $boundary", retired,
                        (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                }
            }
        }

    @Test fun resumingMountedDiagramNearItsEndKeepsFollowingPresentationAttached() =
        withDiagramRestore(2, trailing = true, graphicSize = 4096 to 6144) { fixture ->
            var firstIndex = -1
            var side = 0
            fixture.onMain {
                firstIndex = requireNotNull(fixture.view.findContainingViewHolder(fixture.rows[0])).bindingAdapterPosition
                side = minOf(fixture.view.width, fixture.view.height, 640)
                assertTrue(firstIndex >= 0 && side > 0)
                fixture.view.layoutParams = fixture.view.layoutParams.apply { width = side; height = side }
            }
            fixture.settle()
            fixture.onMain {
                assertEquals(side, fixture.view.width)
                assertEquals(side, fixture.view.height)
                assertTrue(fixture.view.canScrollVertically(-1))
                // Baseline preparation only: accept the first tall row before restoring
                // its near-bottom position and admitting the following row.
                fixture.view.scrollBy(0, -1)
                (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                    .scrollToPositionWithOffset(firstIndex, 0)
            }
            fixture.release[0].countDown()
            await(fixture.scenario) {
                val row = fixture.view.findViewHolderForAdapterPosition(firstIndex)?.itemView as? NativeMarkdownDiagramRow
                row != null && fixture.imageReady(row)
            }
            fixture.settle()
            var saved = TextPosition()
            fixture.onMain {
                val row = fixture.view.findViewHolderForAdapterPosition(firstIndex)?.itemView as NativeMarkdownDiagramRow
                val image = nativeTestViews(row).filterIsInstance<android.widget.ImageView>().single()
                val bounds = Rect().also(image::getDrawingRect)
                row.offsetDescendantRectToMyCoords(image, bounds)
                // Leave real image pixels visible, rather than merely the row's bottom padding.
                val fraction = (bounds.bottom - 8).toFloat() / row.height
                assertTrue(fraction in .8f..1f)
                saved = TextPosition(fixture.firstDiagramStart, fraction)
                fixture.bind(saved)
            }
            fixture.release[1].countDown()
            await(fixture.scenario) {
                val current = nativeTestViews(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>()
                    .sortedBy { requireNotNull(fixture.view.findContainingViewHolder(it)).bindingAdapterPosition }.toList()
                if (current.size != 2) false else {
                    fixture.rows = current
                    fixture.imageReady(0) && fixture.imageReady(1)
                }
            }
            fixture.settle()
            lateinit var rows: List<NativeMarkdownDiagramRow>
            lateinit var holders: List<androidx.recyclerview.widget.RecyclerView.ViewHolder>
            lateinit var images: List<android.widget.ImageView>
            lateinit var accepted: List<android.graphics.Bitmap>
            lateinit var rowBounds: List<Rect>
            lateinit var visibleImages: List<Rect>
            lateinit var productions: List<Int>
            lateinit var rasters: List<Int>
            lateinit var tree: android.view.ViewTreeObserver
            var initialWrites = 0
            var initialFlushes = 0
            val detached = AtomicInteger()
            val layouts = AtomicInteger()
            val phase = AtomicInteger()
            val draws = List(2) { AtomicInteger() }
            val failure = AtomicReference<String?>()
            fixture.onMain {
                rows = fixture.rows.toList()
                holders = rows.map { requireNotNull(fixture.view.findContainingViewHolder(it)) }
                images = rows.map { nativeTestViews(it).filterIsInstance<android.widget.ImageView>().single() }
                accepted = images.map { (it.drawable as android.graphics.drawable.BitmapDrawable).bitmap }
                rowBounds = rows.map { Rect(it.left, it.top, it.right, it.bottom) }
                visibleImages = images.map { image ->
                    Rect().also { assertTrue("Both accepted images must actually intersect the viewport", image.getGlobalVisibleRect(it)) }
                }
                assertTrue("Coarse zero would put the following row beyond this viewport", rows[0].height > fixture.view.height)
                assertEquals("The baseline is the requested fraction, not an end clamp",
                    fixture.view.paddingTop - (saved.fraction * rows[0].height).toInt(), rows[0].top)
                assertTrue("There is real trailing content", fixture.view.canScrollVertically(1))
                assertTrue(accepted.sumOf { it.allocationByteCount.toLong() } <= 8_000_000L)
                productions = fixture.productions.map { it.get() }
                rasters = fixture.firstRasters.map { it.get() }
                initialWrites = fixture.writes.get()
                initialFlushes = fixture.flushes.get()
                tree = fixture.view.viewTreeObserver
            }
            fun observe(stage: String) {
                rows.forEachIndexed { index, row ->
                    val image = images[index]
                    val visible = Rect()
                    val issue = when {
                        !row.isAttachedToWindow || row.parent !== fixture.view ||
                            fixture.view.findContainingViewHolder(row) !== holders[index] -> "accepted holder left the reader"
                        (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap !== accepted[index] ||
                            accepted[index].isRecycled -> "accepted bitmap was retired or replaced"
                        Rect(row.left, row.top, row.right, row.bottom) != rowBounds[index] -> "row moved during restoration"
                        !image.getGlobalVisibleRect(visible) || visible != visibleImages[index] -> "accepted image left its visible bounds"
                        nativeTestViews(row).filterIsInstance<TextView>().any {
                            it.isShown && it.text.toString() == "Rendering diagram…"
                        } -> "accepted row returned to loading"
                        fixture.productions[index].get() != productions[index] || fixture.firstRasters[index].get() != rasters[index] ->
                            "accepted row restarted work"
                        else -> null
                    }
                    if (issue != null) failure.compareAndSet(null, "$stage row $index: $issue")
                }
            }
            val attachment = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) { detached.incrementAndGet() }
            }
            val layoutObserver = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                layouts.incrementAndGet()
                observe("completed native layout")
            }
            val drawObserver = android.view.ViewTreeObserver.OnDrawListener {
                observe("actual draw")
                draws[phase.get()].incrementAndGet()
            }
            fixture.onMain {
                rows.forEach { it.addOnAttachStateChangeListener(attachment) }
                tree.addOnGlobalLayoutListener(layoutObserver)
                tree.addOnDrawListener(drawObserver)
            }
            try {
                fixture.onMain {
                    draws[0].set(0)
                    fixture.bind(saved, active = false, retainPaused = true)
                    fixture.view.invalidate()
                }
                await(fixture.scenario) { draws[0].get() > 0 }
                fixture.settle()
                fixture.onMain {
                    rows.forEachIndexed { index, row ->
                        assertTrue(row.isAttachedToWindow && row.parent === fixture.view)
                        assertFalse(row.isLayoutRequested)
                        assertTrue("The settled accepted-image fast path is reachable", row.completedPresentationBounds(Rect()))
                        assertSame(accepted[index], (images[index].drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                    }
                    phase.set(1)
                    fixture.bind(saved)
                }
                await(fixture.scenario) { draws[1].get() > 0 }
                fixture.settle()
                fixture.onMain {
                    assertTrue("Observe real native layout as well as drawing", layouts.get() > 0)
                    assertNull("No coarse excursion may retire or move either accepted presentation", failure.get())
                    assertEquals("The following presentation never detaches", 0, detached.get())
                    assertEquals(initialWrites, fixture.writes.get())
                    assertEquals(initialFlushes, fixture.flushes.get())
                }
            } finally {
                fixture.onMain {
                    rows.forEach { it.removeOnAttachStateChangeListener(attachment) }
                    if (tree.isAlive) {
                        tree.removeOnGlobalLayoutListener(layoutObserver)
                        tree.removeOnDrawListener(drawObserver)
                    }
                }
            }

            // Pause while a newer fine placement is still pending. The already visible
            // image must not let a silent checkpoint replace that accepted new intent.
            val pending = saved.copy(fraction = saved.fraction - .2f)
            fixture.onMain {
                assertTrue(rows[0].completedPresentationBounds(Rect()))
                fixture.bind(pending)
                fixture.bind(pending, active = false, retainPaused = true)
                fixture.bind(pending)
            }
            fixture.settle()
            fixture.onMain {
                val target = fixture.view.findViewHolderForAdapterPosition(firstIndex)?.itemView as NativeMarkdownDiagramRow
                assertEquals("Pending fine placement wins over the old visible pose",
                    fixture.view.paddingTop - (pending.fraction * target.height).toInt(), target.top)
                assertEquals(initialWrites, fixture.writes.get())
                assertEquals(initialFlushes, fixture.flushes.get())
                fixture.bind(saved)
            }
            await(fixture.scenario) {
                val current = nativeTestViews(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().toList()
                current.size == 2 && current.all { fixture.imageReady(it) }
            }
            fixture.settle()

            // A queued native offset outlives Kotlin request retirement. This rapid
            // pause must replace the earlier command before the FIRST native layout;
            // eventual remount alone would hide the regression. Following-row
            // recycling is permitted on this required coarse-fallback path.
            val firstLayout = AtomicInteger()
            val fallbackFailure = AtomicReference<String?>()
            val fallbackObserver = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                if (firstLayout.compareAndSet(0, 1)) {
                    val holder = fixture.view.findViewHolderForAdapterPosition(firstIndex)
                    val bitmap = (images[0].drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    if (holder !== holders[0] || !rows[0].isAttachedToWindow || rows[0].parent !== fixture.view ||
                        bitmap !== accepted[0] || accepted[0].isRecycled)
                        fallbackFailure.set("The retired earlier offset displaced the latest mounted target")
                }
            }
            try {
                fixture.onMain {
                    assertNull("The earlier paragraph really is outside the mounted window",
                        fixture.view.findViewHolderForAdapterPosition(0))
                    tree.addOnGlobalLayoutListener(fallbackObserver)
                    val earlier = TextPosition(0)
                    fixture.bind(earlier)
                    fixture.bind(earlier, active = false, retainPaused = true)
                    fixture.bind(saved)
                }
                await(fixture.scenario) { firstLayout.get() > 0 }
                fixture.onMain { assertNull(fallbackFailure.get()) }
                await(fixture.scenario) {
                    val current = nativeTestViews(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().toList()
                    current.size == 2 && current.all { fixture.imageReady(it) }
                }
                fixture.settle()
                fixture.onMain {
                    val target = fixture.view.findViewHolderForAdapterPosition(firstIndex)?.itemView as NativeMarkdownDiagramRow
                    assertEquals("Fallback settles the latest requested fraction",
                        fixture.view.paddingTop - (saved.fraction * target.height).toInt(), target.top)
                    assertTrue(target.completedPresentationBounds(Rect()))
                    assertEquals(initialWrites, fixture.writes.get())
                    assertEquals(initialFlushes, fixture.flushes.get())
                }
            } finally {
                fixture.onMain { if (tree.isAlive) tree.removeOnGlobalLayoutListener(fallbackObserver) }
            }
        }

    @Test fun taskPauseCheckpointsVisibleBottomClampWithoutChangingGenericCoverIntent() {
        for (taskPause in listOf(true, false)) withDiagramRestore(1, graphicSize = 4096 to 6144) { fixture ->
            var index = -1
            var side = 0
            fixture.onMain {
                index = requireNotNull(fixture.view.findContainingViewHolder(fixture.rows[0])).bindingAdapterPosition
                side = minOf(fixture.view.width, fixture.view.height, 640)
                assertTrue(index >= 0 && side > 0)
                fixture.view.layoutParams = fixture.view.layoutParams.apply { width = side; height = side }
            }
            fixture.settle()
            fixture.onMain {
                // Preparation only: accept the tall target before requesting its end.
                fixture.view.scrollBy(0, -1)
                (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                    .scrollToPositionWithOffset(index, 0)
            }
            fixture.release[0].countDown()
            await(fixture.scenario) {
                val row = fixture.view.findViewHolderForAdapterPosition(index)?.itemView as? NativeMarkdownDiagramRow
                row != null && fixture.imageReady(row)
            }
            fixture.settle()
            val requested = TextPosition(fixture.firstDiagramStart, .95f)
            fixture.onMain { fixture.bind(requested) }
            fixture.settle()
            lateinit var row: NativeMarkdownDiagramRow
            lateinit var image: android.widget.ImageView
            lateinit var bitmap: android.graphics.Bitmap
            var visibleTop = 0
            var rowHeight = 0
            var imageWidth = 0
            var imageHeight = 0
            var productions = 0
            var rasters = 0
            var writes = 0
            var flushes = 0
            fixture.onMain {
                row = fixture.view.findViewHolderForAdapterPosition(index)?.itemView as NativeMarkdownDiagramRow
                image = nativeTestViews(row).filterIsInstance<android.widget.ImageView>().single()
                bitmap = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                visibleTop = row.top
                rowHeight = row.height
                imageWidth = image.width
                imageHeight = image.height
                val reading = fixture.view.paddingTop
                assertEquals(index, (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                    .findFirstVisibleItemPosition())
                assertTrue("The request really is deeper than the visible bottom clamp",
                    visibleTop - (reading - (requested.fraction * rowHeight).toInt()) > side / 4)
                assertFalse(fixture.view.canScrollVertically(1))
                assertTrue(image.getGlobalVisibleRect(Rect()))
                assertTrue(row.completedPresentationBounds(Rect()))
                assertTrue(bitmap.allocationByteCount in 1..8_000_000)
                assertFalse(row.isLayoutRequested)
                productions = fixture.productions[0].get()
                rasters = fixture.firstRasters[0].get()
                writes = fixture.writes.get()
                flushes = fixture.flushes.get()
                fixture.bind(requested, active = false, retainPaused = taskPause)
                assertEquals("Idle pause does not publish a model position", writes, fixture.writes.get())
                assertEquals(flushes, fixture.flushes.get())
                // An owned, width-constant viewport transition makes the two policies
                // distinguishable. This is not a reproduction of an OS task animation.
                fixture.view.layoutParams = fixture.view.layoutParams.apply { height = side / 2 }
            }
            fixture.settle()
            val draws = AtomicInteger()
            val failure = AtomicReference<String?>()
            lateinit var tree: android.view.ViewTreeObserver
            val observer = android.view.ViewTreeObserver.OnDrawListener {
                draws.incrementAndGet()
                if (taskPause) {
                    val current = fixture.view.findViewHolderForAdapterPosition(index)?.itemView
                    val issue = when {
                        current !== row || !row.isAttachedToWindow -> "checkpoint target detached"
                        (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap !== bitmap || bitmap.isRecycled ->
                            "completed presentation was replaced"
                        kotlin.math.abs(row.top - visibleTop) > 1 || row.height != rowHeight ||
                            image.width != imageWidth || image.height != imageHeight -> "visible source pose or geometry changed"
                        !image.getGlobalVisibleRect(Rect()) -> "checkpoint image is no longer visible"
                        fixture.productions[0].get() != productions || fixture.firstRasters[0].get() != rasters ->
                            "same-size presentation restarted work"
                        else -> null
                    }
                    if (issue != null) failure.compareAndSet(null, issue)
                }
            }
            try {
                fixture.onMain {
                    tree = fixture.view.viewTreeObserver
                    assertEquals(side, fixture.view.width)
                    assertEquals(side / 2, fixture.view.height)
                    tree.addOnDrawListener(observer)
                    fixture.bind(requested)
                }
                await(fixture.scenario) {
                    val current = fixture.view.findViewHolderForAdapterPosition(index)?.itemView as? NativeMarkdownDiagramRow
                    draws.get() > 0 && current != null && fixture.imageReady(current)
                }
                fixture.settle()
                fixture.onMain {
                    assertNull("Actual resume draws preserve the checkpoint", failure.get())
                    val current = fixture.view.findViewHolderForAdapterPosition(index)?.itemView as NativeMarkdownDiagramRow
                    if (taskPause) {
                        assertEquals(visibleTop.toDouble(), current.top.toDouble(), 1.0)
                        assertTrue("The checkpoint is attainable without the new end clamp", fixture.view.canScrollVertically(1))
                        assertSame(bitmap, (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                        assertEquals(productions, fixture.productions[0].get())
                        assertEquals(rasters, fixture.firstRasters[0].get())
                    } else {
                        assertTrue("A generic cover keeps the deeper requested intent", current.top < visibleTop - side / 4)
                        val requestedTop = fixture.view.paddingTop - (requested.fraction * current.height).toInt()
                        if (current.top != requestedTop) {
                            assertTrue("An end clamp is shallower than the requested fraction", current.top > requestedTop)
                            val manager = requireNotNull(fixture.view.layoutManager)
                            val last = requireNotNull(manager.findViewByPosition(requireNotNull(fixture.view.adapter).itemCount - 1))
                            val end = Rect().also { manager.getDecoratedBoundsWithMargins(last, it) }
                            assertEquals("The measured final content edge explains the native clamp",
                                (fixture.view.height - fixture.view.paddingBottom).toDouble(), end.bottom.toDouble(), 1.0)
                            assertFalse(fixture.view.canScrollVertically(1))
                        }
                    }
                    assertEquals(writes, fixture.writes.get())
                    assertEquals(flushes, fixture.flushes.get())
                }
            } finally { fixture.onMain { if (tree.isAlive) tree.removeOnDrawListener(observer) } }
            if (taskPause) {
                val newer = TextPosition(fixture.firstDiagramStart, .1f)
                fixture.onMain {
                    fixture.bind(requested, active = false, retainPaused = true)
                    fixture.bind(newer, active = false, retainPaused = true)
                    fixture.bind(newer)
                }
                fixture.settle()
                fixture.onMain {
                    assertEquals("New authoritative intent supersedes the local checkpoint",
                        fixture.view.paddingTop - (newer.fraction * row.height).toInt(), row.top)
                    assertEquals(writes, fixture.writes.get())
                    assertEquals(flushes, fixture.flushes.get())
                }
                // Reuse normal RecyclerView input, and pause BEFORE its terminal event.
                // MOVE may already publish: the pause must still capture the live gesture.
                var draggedTop = 0
                fixture.onMain { activity ->
                    val view = fixture.view
                    val now = SystemClock.uptimeMillis()
                    val x = view.width - 2f
                    val y = view.height * .75f
                    val distance = activity.readerDp(24).toFloat() + android.view.ViewConfiguration.get(activity).scaledTouchSlop * 2
                    fun touch(action: Int, dy: Float, elapsed: Long) {
                        val event = android.view.MotionEvent.obtain(now, now + elapsed, action, x, y + dy, 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    touch(android.view.MotionEvent.ACTION_DOWN, 0f, 0)
                    try {
                        touch(android.view.MotionEvent.ACTION_MOVE, -distance / 2, 80)
                        touch(android.view.MotionEvent.ACTION_MOVE, -distance, 160)
                        assertEquals(androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING, view.scrollState)
                        assertTrue(row.completedPresentationBounds(Rect()))
                        assertSame(bitmap, (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                        assertTrue(image.getGlobalVisibleRect(Rect()))
                        assertEquals(index, (view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                            .findFirstVisibleItemPosition())
                        draggedTop = row.top
                        val actual = TextPosition(fixture.firstDiagramStart,
                            ((view.paddingTop - row.top).toFloat() / row.height).coerceIn(0f, 1f))
                        assertTrue("The live gesture has changed the source fraction", actual.fraction > newer.fraction)
                        val beforePause = fixture.writes.get()
                        fixture.bind(newer, active = false, retainPaused = true)
                        assertTrue("Task pause preserves real gesture publication", fixture.writes.get() > beforePause)
                        assertEquals(actual, fixture.lastPosition.get())
                    } finally { touch(android.view.MotionEvent.ACTION_CANCEL, -distance, 240) }
                }
                fixture.onMain { fixture.bind(newer) }
                fixture.settle()
                fixture.onMain { assertEquals(draggedTop.toDouble(), row.top.toDouble(), 1.0) }
            }
        }
    }

    @Test fun pausedDiagramBudgetIsSharedAcrossActualVisibleAllocations() =
        withDiagramRestore(2, trailing = true, graphicSize = 4096 to 131072) { fixture ->
            // Real tall SVG rasters approach the existing per-raster ceiling. Admission
            // below uses observed allocations, rather than inferring bytes from SVG units.
            var predecessorIndex = -1
            var headingIndex = -1
            fixture.onMain {
                predecessorIndex = requireNotNull(fixture.view.findContainingViewHolder(fixture.rows[0])).bindingAdapterPosition
                val heading = nativeTestViews(fixture.view).filterIsInstance<TextView>()
                    .single { it.text.toString().contains(fixture.target) }
                headingIndex = requireNotNull(fixture.view.findContainingViewHolder(heading)).bindingAdapterPosition
                assertTrue(predecessorIndex >= 0 && headingIndex > predecessorIndex)
                assertTrue(fixture.view.canScrollVertically(-1))
                // Build the baseline before testing pause: first accept B while it is
                // actually mounted. Its stable image then anchors the split viewport.
                fixture.view.scrollBy(0, -1)
                (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                    .scrollToPositionWithOffset(predecessorIndex, 0)
            }
            fixture.release[0].countDown()
            await(fixture.scenario) {
                val row = fixture.view.findViewHolderForAdapterPosition(predecessorIndex)?.itemView as? NativeMarkdownDiagramRow
                row != null && fixture.imageReady(row)
            }
            fixture.settle()
            fixture.onMain {
                (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                    .scrollToPositionWithOffset(headingIndex, fixture.view.height / 3)
            }
            fixture.release[1].countDown()
            await(fixture.scenario) {
                val currentRows = nativeTestViews(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>()
                    .sortedBy { requireNotNull(fixture.view.findContainingViewHolder(it)).bindingAdapterPosition }.toList()
                if (currentRows.size != 2) false else {
                    fixture.rows = currentRows
                    fixture.imageReady(0) && fixture.imageReady(1)
                }
            }
            fixture.settle()
            fixture.onMain {
                val images = fixture.rows.map { row ->
                    nativeTestViews(row).filterIsInstance<android.widget.ImageView>().single()
                }
                val accepted = images.map { (it.drawable as android.graphics.drawable.BitmapDrawable).bitmap }
                val bytes = accepted.map { it.allocationByteCount.toLong() }
                assertTrue("Each real raster individually fits", bytes.all { it in 1..8_000_000L })
                assertTrue("Together they exceed the shared budget", bytes.sum() > 8_000_000L)
                val visibleImages = images.map { image ->
                    val visible = Rect()
                    assertTrue("Both accepted images really intersect the bounded viewport", image.getGlobalVisibleRect(visible))
                    assertTrue(visible.width() > 0 && visible.height() > 0)
                    visible
                }
                val position = fixture.view.captureViewport()
                val origin = IntArray(2).also(fixture.view::getLocationOnScreen)
                val focus = origin[1] + fixture.view.paddingTop +
                    (fixture.view.height - fixture.view.paddingTop - fixture.view.paddingBottom) / 3f
                val distances = visibleImages.map { bounds ->
                    when { focus < bounds.top -> bounds.top - focus; focus > bounds.bottom -> focus - bounds.bottom; else -> 0f }
                }
                assertNotEquals("This viewport gives a decisive focal priority", distances[0], distances[1])
                val winner = if (distances[0] < distances[1]) 0 else 1
                fixture.bind(position, active = false, retainPaused = true)
                val retained = images.mapIndexedNotNull { index, image ->
                    (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { index to it }
                }
                assertEquals("Do not satisfy the cap by discarding both", 1, retained.size)
                assertEquals(winner, retained.single().first)
                assertSame(accepted[winner], retained.single().second)
                assertFalse(accepted[winner].isRecycled)
                assertTrue(accepted[1 - winner].isRecycled)
                assertTrue(retained.sumOf { it.second.allocationByteCount.toLong() } <= 8_000_000L)
                fixture.bind(position, active = false, retainPaused = true)
                assertSame(accepted[winner], (images[winner].drawable as android.graphics.drawable.BitmapDrawable).bitmap)
                fixture.view.onLowMemory()
                assertTrue(accepted.all { it.isRecycled })
                fixture.bind(position, active = false, retainPaused = true)
                assertTrue("Trimmed inactive admission cannot refill", images.all { it.drawable == null })
            }
        }

    @Test fun savedPlacementDrawsLoadingButSkipsQueuedCorrectionFrames() {
        for (displaceCoarseTarget in listOf(false, true)) withDiagramRestore(1) { fixture ->
            val saved = fixture.saved.copy(fraction = .37f)
            fixture.onMain { fixture.bind(saved) }
            fixture.settle()
            var expectedLoadingAnchor = Rect()
            fixture.onMain {
                expectedLoadingAnchor = requireNotNull(markerBounds(fixture.view, fixture.target))
                val visible = Rect()
                assertTrue(fixture.view.getGlobalVisibleRect(visible))
                assertFalse("The pending target is at the real document end", fixture.view.canScrollVertically(1))
                assertTrue("The end clamp legitimately prevents top-aligned fine placement",
                    expectedLoadingAnchor.top > visible.top + fixture.view.paddingTop)
            }
            fixture.onMain { fixture.bind(fixture.saved) }
            fixture.settle()
            val knownCorrections = AtomicInteger()
            val missingTargetCorrections = AtomicInteger()
            val loadingDraws = AtomicInteger()
            val readyDraws = AtomicInteger()
            val failure = AtomicReference<String?>()
            var layoutRequestedBeforePlacement = false
            var queuedThisPass = false
            lateinit var tree: android.view.ViewTreeObserver
            val beforePlacement = android.view.ViewTreeObserver.OnPreDrawListener {
                layoutRequestedBeforePlacement = fixture.view.isLayoutRequested
                true
            }
            // Registered after bind installs the production listener. Neither observer cancels
            // drawing: only the reader's automatic decision can skip its queued-layout frame.
            val beforeDraw = android.view.ViewTreeObserver.OnPreDrawListener {
                queuedThisPass = !layoutRequestedBeforePlacement && fixture.view.isLayoutRequested
                if (queuedThisPass) {
                    if (markerBounds(fixture.view, fixture.target) == null) missingTargetCorrections.incrementAndGet()
                    else knownCorrections.incrementAndGet()
                }
                true
            }
            val onDraw = android.view.ViewTreeObserver.OnDrawListener {
                if (queuedThisPass) failure.compareAndSet(null, "Drew before a queued saved-placement correction")
                if (fixture.release[0].count > 0L && markerBounds(fixture.view, fixture.target) != expectedLoadingAnchor)
                    failure.compareAndSet(null, "An actual held-producer draw lost or moved the saved glyph")
                val row = nativeTestViews(fixture.view).filterIsInstance<NativeMarkdownDiagramRow>().firstOrNull()
                if (row != null && nativeTestViews(row).filterIsInstance<TextView>().any {
                        it.isShown && it.text.toString() == "Rendering diagram…" &&
                            it.getGlobalVisibleRect(Rect())
                    }) loadingDraws.incrementAndGet()
                if (row != null && nativeTestViews(row).filterIsInstance<android.widget.ImageView>().any {
                        val bitmap = (it.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                        it.isShown && bitmap != null && !bitmap.isRecycled
                    } && markerVisible(fixture.view, fixture.target)) readyDraws.incrementAndGet()
            }
            fixture.onMain {
                tree = fixture.view.viewTreeObserver
                tree.addOnPreDrawListener(beforePlacement)
                fixture.bind(saved)
                if (displaceCoarseTarget) {
                    // Synthetic native-layout displacement, not a user drag or the phone cause:
                    // replace only the initial coarse command. Production must remount and refine.
                    (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                        .scrollToPositionWithOffset(0, 0)
                }
                tree.addOnPreDrawListener(beforeDraw)
                tree.addOnDrawListener(onDraw)
            }
            try {
                await(fixture.scenario) {
                    knownCorrections.get() > 0 && (!displaceCoarseTarget || missingTargetCorrections.get() > 0) &&
                        loadingDraws.get() > 0 && markerVisible(fixture.view, fixture.target)
                }
                fixture.settle()
                fixture.onMain {
                    assertNull("Queued correction frames must not draw, displaced=$displaceCoarseTarget", failure.get())
                    assertEquals("Native remount/fine placement recovers the same clamped saved glyph",
                        expectedLoadingAnchor, markerBounds(fixture.view, fixture.target))
                    assertEquals("Loading feedback drew before any controlled producer completed", 1L, fixture.release[0].count)
                    assertEquals(0, fixture.firstRasters[0].get())
                    assertEquals(0, fixture.writes.get())
                    assertEquals(0, fixture.flushes.get())
                }
                if (!displaceCoarseTarget) {
                    // The normal coarse snapshot owns this pending row. The synthetic remount
                    // began in earlier prose and must not claim newly mounted participation.
                    fixture.release[0].countDown()
                    await(fixture.scenario) { readyDraws.get() > 0 }
                    fixture.settle()
                    fixture.onMain {
                        assertNull("Completion corrections must also skip only their queued-layout frames", failure.get())
                        assertTrue("Finite restoration resumes real drawing after geometry settles", readyDraws.get() > 0)
                        assertEquals(0, fixture.writes.get())
                        assertEquals(0, fixture.flushes.get())
                    }
                }
            } finally {
                fixture.onMain {
                    if (tree.isAlive) {
                        tree.removeOnPreDrawListener(beforePlacement)
                        tree.removeOnPreDrawListener(beforeDraw)
                        tree.removeOnDrawListener(onDraw)
                    }
                }
            }
        }
    }

    @Test fun pendingDiagramRestorationYieldsToRealDragAndInactiveRoute() {
        for (inactive in listOf(false, true)) withDiagramRestore(1) { fixture ->
            if (inactive) {
                var before: Rect? = null
                fixture.onMain {
                    before = markerBounds(fixture.view, fixture.target)
                    fixture.bind(fixture.saved, active = false)
                    assertTrue("The retired route cancels its actual producer", requireNotNull(fixture.signals[0].get()).isCanceled)
                }
                fixture.release[0].countDown()
                await(fixture.scenario) { fixture.finished[0].get() > 0 }
                fixture.settle()
                fixture.onMain {
                    assertEquals("Late cancelled output cannot reposition the inactive route", before,
                        markerBounds(fixture.view, fixture.target))
                    assertFalse(fixture.imageReady(0))
                    assertEquals(0, fixture.writes.get())
                    assertEquals(0, fixture.flushes.get())
                }
            } else {
                val dragged = AtomicInteger()
                val moved = AtomicInteger()
                val listener = object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                        if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) dragged.incrementAndGet()
                    }
                    override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                        if (dy != 0) moved.incrementAndGet()
                    }
                }
                var userAnchor: Rect? = null
                var writesAfterDrag = 0
                var flushesAfterDrag = 0
                fixture.onMain { fixture.view.addOnScrollListener(listener) }
                try {
                    fixture.onMain { activity ->
                        val view = fixture.view
                        val now = SystemClock.uptimeMillis()
                        val x = view.width - 2f
                        val y = view.height * .25f
                        fun touch(action: Int, dy: Float, elapsed: Long) {
                            val event = android.view.MotionEvent.obtain(now, now + elapsed, action, x, y + dy, 0)
                            event.source = InputDevice.SOURCE_TOUCHSCREEN
                            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        touch(android.view.MotionEvent.ACTION_DOWN, 0f, 0)
                        try {
                            val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
                            touch(android.view.MotionEvent.ACTION_MOVE, slop * 2, 80)
                            touch(android.view.MotionEvent.ACTION_MOVE, activity.readerDp(48).toFloat() + slop * 2, 160)
                            assertTrue("Exercise actual RecyclerView drag admission", dragged.get() > 0)
                            assertTrue("The gesture must move content, not only enter dragging", moved.get() > 0)
                        } finally { touch(android.view.MotionEvent.ACTION_CANCEL, activity.readerDp(48).toFloat(), 240) }
                    }
                    fixture.settle()
                    fixture.onMain {
                        assertTrue("Late work must still belong to an attached predecessor", fixture.rows[0].isAttachedToWindow)
                        userAnchor = requireNotNull(markerBounds(fixture.view, fixture.user))
                        assertTrue(markerVisible(fixture.view, fixture.user))
                        val userText = nativeTestViews(fixture.view).filterIsInstance<TextView>()
                            .single { it.text.contains(fixture.user) }
                        val userIndex = requireNotNull(fixture.view.findContainingViewHolder(userText)).bindingAdapterPosition
                        val diagramIndex = requireNotNull(fixture.view.findContainingViewHolder(fixture.rows[0])).bindingAdapterPosition
                        val first = (fixture.view.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
                            .findFirstVisibleItemPosition()
                        val diagramTop = IntArray(2).also(fixture.rows[0]::getLocationOnScreen)[1]
                        assertTrue("Pending growth stays below the current native anchor and USER line",
                            first <= userIndex && userIndex < diagramIndex && requireNotNull(userAnchor).bottom <= diagramTop)
                        assertTrue("The user owns a canonical position before the pending diagram",
                            requireNotNull(fixture.lastPosition.get()).offset < fixture.firstDiagramStart)
                        writesAfterDrag = fixture.writes.get()
                        flushesAfterDrag = fixture.flushes.get()
                        assertTrue("The actual user position must be published", writesAfterDrag > 0)
                    }
                    fixture.release[0].countDown()
                    await(fixture.scenario) { fixture.imageReady(0) }
                    fixture.settle()
                    fixture.onMain {
                        val after = requireNotNull(markerBounds(fixture.view, fixture.user))
                        assertEquals("Growth below the new user anchor must not replay the old heading restore",
                            requireNotNull(userAnchor).top.toDouble(), after.top.toDouble(), 1.0)
                        assertEquals(requireNotNull(userAnchor).bottom.toDouble(), after.bottom.toDouble(), 1.0)
                        assertEquals("Passive completion adds no position write", writesAfterDrag, fixture.writes.get())
                        assertEquals("Passive completion adds no scroll-end write", flushesAfterDrag, fixture.flushes.get())
                    }
                } finally { fixture.onMain { fixture.view.removeOnScrollListener(listener) } }
            }
            val drawsAfterRetirement = AtomicInteger()
            lateinit var tree: android.view.ViewTreeObserver
            val drawObserver = android.view.ViewTreeObserver.OnDrawListener { drawsAfterRetirement.incrementAndGet() }
            fixture.onMain {
                tree = fixture.view.viewTreeObserver
                tree.addOnDrawListener(drawObserver)
                fixture.view.postInvalidateOnAnimation()
            }
            try {
                await(fixture.scenario) { drawsAfterRetirement.get() > 0 }
                assertTrue("Input/route retirement must leave drawing enabled, inactive=$inactive", drawsAfterRetirement.get() > 0)
            } finally { fixture.onMain { if (tree.isAlive) tree.removeOnDrawListener(drawObserver) } }
        }
    }

    private fun withDiagramRestore(count: Int, trailing: Boolean = false, preparedInactive: Boolean = false,
        retainedFollowing: Boolean = false, wrapHeight: Boolean = false, graphicSize: Pair<Int, Int>? = null,
        isolatedConfiguration: Boolean = false, block: (DiagramRestoreFixture) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            launchReaderTestActivity().use { scenario ->
                val fixture = DiagramRestoreFixture(scenario, scope, count, trailing, retainedFollowing, graphicSize)
                try { fixture.mount(preparedInactive, wrapHeight, isolatedConfiguration); block(fixture) }
                finally {
                    fixture.release.forEach { it.countDown() }
                    try { fixture.onMain { if (fixture.hasView) fixture.view.dispose() } }
                    finally {
                        if (isolatedConfiguration) {
                            scope.cancel()
                            kotlinx.coroutines.runBlocking {
                                requireNotNull(scope.coroutineContext[kotlinx.coroutines.Job]).children.toList().forEach { it.join() }
                            }
                            fixture.onMain { fixture.restoreOwnedResources() }
                        }
                    }
                }
            }
        } finally { scope.cancel() }
    }

    private inner class DiagramRestoreFixture(val scenario: ActivityScenario<ReaderTestActivity>,
        private val scope: CoroutineScope, count: Int, trailing: Boolean, private val retainedFollowing: Boolean,
        private val graphicSize: Pair<Int, Int>?) {
        val target = "TARGET later heading."
        val user = "USER reading anchor."
        private val markdown = MarkdownDocument.parse(
            (0 until 30).joinToString("\n\n", postfix = "\n\n$user\n\n") { "Earlier owned paragraph $it." } +
                (0 until count).joinToString("\n\n") {
                    (if (trailing && it == count - 1) "## $target\n\n" else "") +
                        "```mermaid\nflowchart LR\n A[Owned gate $it] --> B[End]\n```"
                } + (if (trailing) "" else "\n\n## $target") + "\n\nOwned trailing line.")
        private val diagrams = markdown.diagrams()
        val saved = TextPosition(markdown.plainText.indexOf(target) + 7, .19f)
        val firstDiagramStart: Int get() = diagrams.first().start
        val lastPosition = AtomicReference<TextPosition?>()
        val release = List(count) { java.util.concurrent.CountDownLatch(1) }
        private val entered = List(count) { java.util.concurrent.CountDownLatch(1) }
        val finished = List(count) { AtomicInteger() }
        val productions = List(count) { AtomicInteger() }
        val firstRasters = List(count) { AtomicInteger() }
        val signals = List(count) { AtomicReference<android.os.CancellationSignal?>() }
        val writes = AtomicInteger()
        val flushes = AtomicInteger()
        lateinit var view: NativeReaderTextView
        val hasView: Boolean get() = ::view.isInitialized
        lateinit var rows: List<NativeMarkdownDiagramRow>
        lateinit var initialHeights: List<Int>
        fun onMain(action: (ReaderTestActivity) -> Unit) = scenario.onActivity { action(it) }
        fun bind(position: TextPosition, active: Boolean = true, retainPaused: Boolean = false) {
            view.bind(NativeReaderTextState(41, markdown.plainText, markdown, false, position,
                Color.BLACK, Color.WHITE, "", active, retainPausedDiagramPresentation = retainPaused))
        }
        private var restoreResourceSnapshot: (() -> Unit)? = null
        private fun isolatedContext(activity: ReaderTestActivity): android.content.Context {
            val globals = listOf(activity.resources, activity.applicationContext.resources).map { resources ->
                Triple(resources, android.content.res.Configuration(resources.configuration),
                    android.util.DisplayMetrics().apply { setTo(resources.displayMetrics) })
            }
            val owned = activity.createConfigurationContext(
                android.content.res.Configuration(activity.resources.configuration).apply {
                    densityDpi = globals.maxOf { it.second.densityDpi } + 1
                }).resources
            globals.forEach { (resources, _, _) ->
                assertNotSame(resources, owned)
                assertNotSame(resources.configuration, owned.configuration)
                assertNotSame(resources.displayMetrics, owned.displayMetrics)
                assertNotSame("Only an isolated AssetManager may receive the owned update", resources.assets, owned.assets)
            }
            val original = android.content.res.Configuration(owned.configuration)
            val metrics = android.util.DisplayMetrics().apply { setTo(owned.displayMetrics) }
            restoreResourceSnapshot = {
                owned.updateConfiguration(original, metrics)
                globals.forEach { (resources, config, display) ->
                    assertEquals("Global configuration stayed untouched", config, resources.configuration)
                    assertEquals("Global display metrics stayed untouched", display, resources.displayMetrics)
                }
            }
            return object : android.content.ContextWrapper(activity) {
                override fun getResources(): android.content.res.Resources = owned
            }
        }
        fun updateOwnedConfiguration(value: android.content.res.Configuration) {
            check(restoreResourceSnapshot != null)
            view.resources.updateConfiguration(android.content.res.Configuration(value),
                android.util.DisplayMetrics().apply { setTo(view.resources.displayMetrics) })
        }
        fun restoreOwnedResources() {
            val restore = restoreResourceSnapshot
            restoreResourceSnapshot = null
            restore?.invoke()
        }
        fun mount(preparedInactive: Boolean = false, wrapHeight: Boolean = false, isolatedConfiguration: Boolean = false) {
            onMain { activity ->
                val context = if (isolatedConfiguration) isolatedContext(activity) else activity
                view = NativeReaderTextView(context, scope, NativeReaderTextCallbacks(
                    onPosition = { key, value -> assertEquals(41L, key); lastPosition.set(value); writes.incrementAndGet() },
                    onScrollEnd = { key -> assertEquals(41L, key); flushes.incrementAndGet() },
                    onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
                ), renderDiagram = { _, text, engine, signal ->
                    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
                    val index = diagrams.indexOfFirst { it.source == text && it.engine == engine }
                    check(index >= 0)
                    signals[index].set(signal)
                    productions[index].incrementAndGet()
                    entered[index].countDown()
                    try {
                        release[index].await()
                        signal.throwIfCanceled()
                        if (graphicSize == null && !retainedFollowing && diagrams.size == 2 && index == 0)
                            throw app.smallthingz.alldoc.engine.DiagramSourceException("Owned terminal diagram failure")
                        val width = graphicSize?.first ?: 4096
                        val height = graphicSize?.second ?: if (retainedFollowing) { if (index == 0) 8192 else 256 }
                            else if (index == diagrams.lastIndex) 8192 else 256
                        app.smallthingz.alldoc.engine.DiagramGraphic(
                            "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$width\" height=\"$height\">" +
                                "<rect width=\"$width\" height=\"$height\" fill=\"#2266aa\"/></svg>", width.toFloat(), height.toFloat(),
                            onRasterReady = { firstRasters[index].incrementAndGet() })
                    } finally { finished[index].incrementAndGet() }
                })
                activity.setContentView(FrameLayout(activity).apply {
                    addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                        if (wrapHeight) FrameLayout.LayoutParams.WRAP_CONTENT else FrameLayout.LayoutParams.MATCH_PARENT))
                })
                bind(saved, active = !preparedInactive)
            }
            if (preparedInactive) {
                await(scenario) { (view.adapter?.itemCount ?: 0) > 0 && markerVisible(view, target) }
                settle()
                onMain {
                    assertTrue("Inactive preparation must not admit diagram production",
                        entered.all { it.count == 1L } && signals.all { it.get() == null })
                    assertEquals(0, writes.get())
                    assertEquals(0, flushes.get())
                    bind(saved)
                }
            }
            await(scenario) { entered.all { it.count == 0L } && markerVisible(view, target) }
            settle()
            onMain {
                rows = nativeTestViews(view).filterIsInstance<NativeMarkdownDiagramRow>()
                    .sortedBy { requireNotNull(view.findContainingViewHolder(it)).bindingAdapterPosition }.toList()
                assertEquals("Every controlled predecessor must really be mounted", diagrams.size, rows.size)
                assertTrue(rows.all { it.isAttachedToWindow })
                initialHeights = rows.map { it.height }
                assertTrue(initialHeights.all { it > 0 })
                assertTrue(saved.offset > diagrams.first().end && saved.fraction > 0f)
                val visible = Rect()
                assertTrue("Use the actual bounded Activity viewport", view.getGlobalVisibleRect(visible))
                assertEquals(view.height, visible.height())
                assertEquals(0, writes.get())
                assertEquals(0, flushes.get())
            }
        }
        fun imageReady(index: Int): Boolean = imageReady(rows[index])
        fun imageReady(row: NativeMarkdownDiagramRow): Boolean = nativeTestViews(row).filterIsInstance<android.widget.ImageView>().any {
            val bitmap = (it.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            it.isShown && !it.isLayoutRequested && it.width > 0 && it.height > 0 &&
                it.width == it.layoutParams.width && it.height == it.layoutParams.height && bitmap != null && !bitmap.isRecycled
        }
        fun settle() {
            val frames = AtomicInteger()
            val probe = object : Runnable {
                override fun run() { if (frames.incrementAndGet() < 2) view.postOnAnimation(this) }
            }
            onMain { view.postOnAnimation(probe) }
            try {
                await(scenario) { frames.get() >= 2 && !view.isLayoutRequested && !view.isComputingLayout &&
                    !view.hasPendingAdapterUpdates() && nativeTestViews(view).none { it.isShown && it.isLayoutRequested } }
            } finally { onMain { view.removeCallbacks(probe) } }
        }
    }

    private data class ZoomTestPress(val code: Int, val downTime: Long, val device: Int)

    private fun withZoomKeyboard(markdown: MarkdownDocument? = null, block: (ZoomKeyboardFixture) -> Unit) {
        val display = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDisplayId")
            ?.toIntOrNull()?.takeIf { it > 0 }) { "Owned text keyboard coverage requires a nondefault display" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            launchReaderTestActivity().use { scenario ->
                val fixture = ZoomKeyboardFixture(scenario, scope, display, markdown)
                try { fixture.mount(); fixture.ready(); block(fixture) }
                finally { fixture.onMain { if (fixture.hasView) fixture.view.dispose() } }
            }
        } finally { scope.cancel() }
    }

    private inner class ZoomKeyboardFixture(val scenario: ActivityScenario<ReaderTestActivity>,
        private val scope: CoroutineScope, private val display: Int, private val markdown: MarkdownDocument?) {
        lateinit var view: NativeReaderTextView
        lateinit var focusTarget: TextView
        val hasView: Boolean get() = ::view.isInitialized
        var documentKey = 1L
        private val source = markdown?.plainText ?: "Owned keyboard zoom and source anchor.\n".repeat(100)
        private val position = AtomicReference(TextPosition())
        private val writes = AtomicInteger()
        private val wrongDocumentWrites = AtomicInteger()
        private val lastWriteKey = AtomicReference<Long?>()

        fun onMain(block: (ReaderTestActivity) -> Unit) = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            assertEquals(display, activity.window.decorView.display?.displayId)
            block(activity)
        }
        fun mount() = onMain { activity ->
            view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                onPosition = { key, value ->
                    if (key != documentKey) wrongDocumentWrites.incrementAndGet()
                    lastWriteKey.set(key); position.set(value); writes.incrementAndGet()
                }, onScrollEnd = {}, onLink = { _, _ -> }, onSearchResult = { _, _, _ -> },
            )).apply { isFocusableInTouchMode = true }
            focusTarget = TextView(activity).apply { text = "Owned focus"; isFocusableInTouchMode = true }
            val root = FrameLayout(activity).apply {
                addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(focusTarget, FrameLayout.LayoutParams(activity.readerDp(48), activity.readerDp(48),
                    android.view.Gravity.END or android.view.Gravity.BOTTOM))
            }
            activity.setContentView(root)
            bind()
        }
        fun bind(active: Boolean = true, searching: Boolean = false) {
            view.bind(NativeReaderTextState(documentKey, source, markdown, false, position.get(), Color.BLACK, Color.WHITE, "", active,
                searching = searching))
        }
        fun reset() {
            onMain { documentKey++; position.set(TextPosition()); bind() }
            ready()
        }
        fun ready() {
            await(scenario) { view.isAttachedToWindow && view.hasWindowFocus() && (view.adapter?.itemCount ?: 0) > 0 &&
                view.childCount > 0 && !view.isComputingLayout && !view.isLayoutRequested && view.scaleX == 1f && view.scaleY == 1f }
            onMain { assertTrue(view.requestFocus()); assertTrue(view.hasFocus()) }
        }
        fun sourceAction(): NativeMaterialButtonView {
            return nativeTestViews(view).filterIsInstance<NativeMaterialButtonView>().single {
                it.isShown && it.isEnabled && it.label.getText() == "Source" &&
                    it.contentDescription?.toString() == "Show source"
            }.also { control ->
                var ancestor = control.parent
                while (ancestor is View && ancestor !is NativeMarkdownDiagramRow) ancestor = ancestor.parent
                assertTrue("Use the actual diagram source action", ancestor is NativeMarkdownDiagramRow)
            }
        }
        fun press(code: Int) = ZoomTestPress(code, SystemClock.uptimeMillis(), KeyCharacterMap.VIRTUAL_KEYBOARD)
        fun key(press: ZoomTestPress, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0,
            modifiers: Int = KeyEvent.META_CTRL_ON): Boolean {
            var accepted = false
            onMain { activity ->
                assertSame(activity.window.decorView, view.rootView)
                assertTrue("Keys remain in the admitted owned reader", view.isAttachedToWindow && view.hasFocus() && view.hasWindowFocus())
                accepted = view.dispatchKeyEvent(KeyEvent(press.downTime, SystemClock.uptimeMillis(), action, press.code,
                    repeat, modifiers, press.device, 0, 0, InputDevice.SOURCE_KEYBOARD))
            }
            return accepted
        }
        fun settled(zoom: Float) {
            await(scenario) { position.get().zoom == zoom && view.scaleX == 1f && view.scaleY == 1f &&
                (view.adapter?.itemCount ?: 0) > 0 && view.childCount > 0 && !view.isComputingLayout && !view.isLayoutRequested }
            onMain {
                assertEquals("Only the current document receives zoom writes", documentKey, requireNotNull(lastWriteKey.get()))
                assertEquals("Retired documents cannot publish position", 0, wrongDocumentWrites.get())
            }
        }
        fun unchanged(label: String, action: () -> Unit) {
            val before = position.get()
            val beforeWrites = writes.get()
            action()
            val frames = AtomicInteger()
            val probe = object : Runnable {
                override fun run() { if (frames.incrementAndGet() < 2) view.postOnAnimation(this) }
            }
            onMain { view.postOnAnimation(probe) }
            try { await(scenario) { frames.get() >= 2 } }
            finally { onMain { view.removeCallbacks(probe) } }
            onMain {
                assertEquals(label, before, position.get())
                assertEquals("$label must not schedule zoom callbacks", beforeWrites, writes.get())
                assertEquals("Retired documents cannot publish position", 0, wrongDocumentWrites.get())
            }
        }
    }

    private fun markerVisible(view: ViewGroup, marker: String): Boolean {
        val bounds = markerBounds(view, marker) ?: return false
        val visible = Rect()
        return view.getGlobalVisibleRect(visible) && Rect.intersects(bounds, visible)
    }

    private fun markerBounds(view: ViewGroup, marker: String): Rect? {
        for (i in 0 until view.childCount) {
            val row = view.getChildAt(i) as? TextView ?: continue
            val index = row.text.indexOf(marker)
            val layout = row.layout ?: continue
            if (index < 0) continue
            val line = layout.getLineForOffset(index)
            val location = IntArray(2)
            row.getLocationOnScreen(location)
            val top = location[1] + row.paddingTop + layout.getLineTop(line)
            val bottom = location[1] + row.paddingTop + layout.getLineBottom(line)
            return Rect(location[0] + row.paddingLeft, top, location[0] + row.width - row.paddingRight, bottom)
        }
        return null
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Saved source character was not restored", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
