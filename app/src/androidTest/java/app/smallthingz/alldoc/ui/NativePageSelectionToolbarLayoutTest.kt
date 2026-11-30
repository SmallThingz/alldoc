package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView
import smallthingz.ui.components.NativeMaterialButtonView

class NativePageSelectionToolbarLayoutTest {
    @Test fun selectionActionsFitTheReadingViewportAcrossSizeAndFontScale() {
        val copy = AtomicInteger()
        val selectAll = AtomicInteger()
        val clear = AtomicInteger()
        val baselineTextSp = mutableMapOf<String, Float>()
        val cases = listOf(Triple(320, 180, 1f), Triple(320, 180, 2f), Triple(240, 180, 2f),
            Triple(240, 140, 2f), Triple(320, 180, 1f))
        for ((index, dimensions) in cases.withIndex()) {
            val (width, height, scale) = dimensions
            launchReaderTestActivity().use { scenario ->
                var actions: NativePageSelectionActions? = null
                lateinit var owner: View
                try {
                    scenario.onActivity { activity ->
                        val context = ContextThemeWrapper(activity, android.R.style.Theme_Material_Light_NoActionBar)
                        context.applyOverrideConfiguration(Configuration(activity.resources.configuration).apply { fontScale = scale })
                        val density = context.resources.displayMetrics.density
                        val frame = FrameLayout(context)
                        owner = View(context)
                        frame.addView(owner, FrameLayout.LayoutParams((width * density).toInt(), (height * density).toInt()))
                        activity.setContentView(frame)
                        actions = NativePageSelectionActions(owner, { true }, { copy.incrementAndGet() },
                            { selectAll.incrementAndGet() }, { clear.incrementAndGet() })
                    }
                    await(scenario) {
                        val d = owner.resources.displayMetrics.density
                        owner.isAttachedToWindow && !owner.isLayoutRequested &&
                            kotlin.math.abs(owner.width - width * d) <= 1f && kotlin.math.abs(owner.height - height * d) <= 1f
                    }
                    scenario.onActivity {
                        val d = owner.resources.displayMetrics.density
                        requireNotNull(actions).show(Rect(((width / 2f - 30f) * d).toInt(), ((height - 50) * d).toInt(),
                            ((width / 2f + 30f) * d).toInt(), ((height - 10) * d).toInt()), true)
                    }
                    val labels = listOf("Copy", "Select all", "Clear")
                    await(scenario) {
                        labels.all { label -> findAction(owner.context, label)?.let { action ->
                            !action.isLayoutRequested && selectionActionTextMetrics(action) != null && action.width > 0 && action.height > 0
                        } == true }
                    }
                    scenario.onActivity { activity ->
                        val viewport = screenBounds(owner)
                        val d = activity.resources.displayMetrics.density
                        val boxes = labels.associateWith { label ->
                            val view = requireNotNull(findAction(activity, label))
                            assertTrue("$label must remain enabled", view.isEnabled)
                            val bounds = screenBounds(view)
                            val visible = Rect()
                            assertTrue("$label must be visible", view.getLocalVisibleRect(visible))
                            visible.offset(bounds.left.toInt(), bounds.top.toInt())
                            assertTrue("$label must not be clipped", visible.left <= bounds.left + 1 && visible.top <= bounds.top + 1 &&
                                visible.right >= bounds.right - 1 && visible.bottom >= bounds.bottom - 1)
                            assertTrue("$label must retain a 48 dp target", bounds.width() >= 48 * d - 1 && bounds.height() >= 48 * d - 1)
                            assertTrue("$label must stay inside the reading viewport", bounds.left >= viewport.left - 1 &&
                                bounds.top >= viewport.top - 1 && bounds.right <= viewport.right + 1 && bounds.bottom <= viewport.bottom + 1)
                            val text = requireNotNull(selectionActionTextMetrics(view))
                            assertEquals("$label must inherit the requested font scale", scale, text.label.resources.configuration.fontScale, .01f)
                            if (index == 0) baselineTextSp.putIfAbsent(label, text.textSizePx / text.label.resources.displayMetrics.density)
                            val expectedTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                                baselineTextSp.getValue(label), text.label.resources.displayMetrics)
                            assertEquals("$label must render at the requested font scale", expectedTextSize, text.textSizePx, .5f)
                            assertCompleteSelectionActionLabel(label, text)
                            bounds
                        }
                        labels.forEachIndexed { index, label -> labels.drop(index + 1).forEach { other ->
                            val a = boxes.getValue(label); val b = boxes.getValue(other)
                            assertTrue("Actions must not overlap", a.right <= b.left + 1 || b.right <= a.left + 1 ||
                                a.bottom <= b.top + 1 || b.bottom <= a.top + 1)
                        } }
                        val selectedTop = viewport.top + (height - 50) * d
                        val selectedBottom = viewport.top + (height - 10) * d
                        val top = boxes.values.minOf { it.top }; val bottom = boxes.values.maxOf { it.bottom }
                        val toolbarHeight = bottom - top; val gap = 8 * d
                        if (selectedTop - viewport.top >= toolbarHeight + 2 * gap) assertTrue(bottom <= selectedTop - gap + 1)
                        else if (viewport.bottom - selectedBottom >= toolbarHeight + 2 * gap) assertTrue(top >= selectedBottom + gap - 1)
                        if (scale == 1f) assertTrue(boxes.values.all { kotlin.math.abs(it.centerY() - boxes.getValue("Copy").centerY()) <= 1f })
                        tap(activity, requireNotNull(findAction(activity, "Copy")))
                        tap(activity, requireNotNull(findAction(activity, "Select all")))
                    }
                    await(scenario) { copy.get() == index + 1 && selectAll.get() == index + 1 }
                    assertEquals(0, clear.get())
                    if (index == cases.lastIndex) {
                        scenario.onActivity { activity -> tap(activity, requireNotNull(findAction(activity, "Clear"))) }
                        await(scenario) { clear.get() == 1 && findAction(owner.context, "Copy") == null }
                    }
                } finally { scenario.onActivity { actions?.close() } }
            }
        }
        assertEquals(cases.size, copy.get())
        assertEquals(cases.size, selectAll.get())
        assertEquals(1, clear.get())
    }

    @Test fun shortenedFontTwoPopupKeepsPlatformScrollingAndAdmittedActions() {
        val copied = AtomicInteger()
        val cleared = AtomicInteger()
        launchReaderTestActivity().use { scenario ->
            var actions: NativePageSelectionActions? = null
            lateinit var owner: View
            lateinit var copy: View
            lateinit var scroll: NativeScrollIndicatorScrollView
            lateinit var appPalette: NativeReaderPalette
            var admitted = true
            fun show(paper: Int) {
                val d = owner.resources.displayMetrics.density
                requireNotNull(actions).show(Rect((80*d).toInt(), (108*d).toInt(), (120*d).toInt(), (112*d).toInt()),
                    true, paper = paper,
                    handleExclusion = Rect((60*d).toInt(), (96*d).toInt(), (140*d).toInt(), (124*d).toInt()))
            }
            try {
                scenario.onActivity { activity ->
                    val context = ContextThemeWrapper(activity, android.R.style.Theme_Material_Light_NoActionBar)
                    context.applyOverrideConfiguration(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                    val d = context.resources.displayMetrics.density
                    owner = View(context)
                    activity.setContentView(FrameLayout(context).apply {
                        addView(owner, FrameLayout.LayoutParams((200*d).toInt(), (220*d).toInt()))
                    })
                    appPalette = NativeReaderTheme.palette(context, app.smallthingz.alldoc.state.AppTheme.DARK)
                    actions = NativePageSelectionActions(owner, { admitted }, { copied.incrementAndGet() }, {},
                        { cleared.incrementAndGet() }, { appPalette })
                }
                await(scenario) { owner.isAttachedToWindow && owner.width > 0 && !owner.isLayoutRequested }
                scenario.onActivity { show(android.graphics.Color.WHITE) }
                await(scenario) { findAction(owner.context, "Copy")?.let { !it.isLayoutRequested && it.height > 0 } == true }
                scenario.onActivity { activity ->
                    copy = requireNotNull(findAction(activity, "Copy"))
                    var ancestor = copy.parent
                    while (ancestor != null && ancestor !is NativeScrollIndicatorScrollView) ancestor = ancestor.parent
                    scroll = ancestor as NativeScrollIndicatorScrollView
                    val d = owner.resources.displayMetrics.density
                    assertTrue("Popup must exercise the shortened scrolling branch", scroll.canScrollVertically(1))
                    assertTrue("Clear side retains a natural 48dp target", scroll.height >= 48*d - 1)
                    assertTrue("Fixture must constrain the popup below its full flow height", scroll.height <= 80*d + 1)
                    assertFalse("Platform ScrollView drawing remains enabled", scroll.willNotDraw())
                    assertCompleteSelectionActionLabel("Copy", requireNotNull(selectionActionTextMetrics(copy)))
                    tap(activity, copy)
                }
                await(scenario) { copied.get() == 1 }
                scenario.onActivity {
                    val node = requireNotNull(scroll.createAccessibilityNodeInfo()) { "Mounted scroller has no accessibility node" }
                    try { assertTrue(node.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) }
                    finally { node.recycle() }
                    assertTrue(scroll.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                }
                await(scenario) { scroll.scrollY > 0 }
                scenario.onActivity {
                    scroll.fullScroll(View.FOCUS_DOWN)
                }
                await(scenario) { !scroll.canScrollVertically(1) }
                scenario.onActivity { activity ->
                    val offset = scroll.scrollY
                    appPalette = NativeReaderTheme.palette(owner.context, app.smallthingz.alldoc.state.AppTheme.LIGHT)
                    show(android.graphics.Color.BLACK)
                    assertEquals("App palette/paper rebind must retain scroll", offset, scroll.scrollY)
                    val clear = requireNotNull(findAction(activity, "Clear"))
                    assertTrue(clear.requestFocusFromTouch())
                    assertTrue(clear.hasFocus())
                    assertCompleteSelectionActionLabel("Clear", requireNotNull(selectionActionTextMetrics(clear)))
                    assertTrue("Action stays inside the clipped scroll viewport", screenBounds(scroll).contains(screenBounds(clear)))
                    admitted = false
                    clear.performClick()
                    assertEquals("Owner rejection still guards an existing visible action", 0, cleared.get())
                    admitted = true
                    tap(activity, clear)
                }
                await(scenario) { cleared.get() == 1 && findAction(owner.context, "Copy") == null }
                scenario.onActivity {
                    assertFalse(scroll.isAttachedToWindow)
                    copy.performClick()
                    assertEquals("Retired Copy cannot replay", 1, copied.get())
                }
            } finally { scenario.onActivity { actions?.close() } }
        }
    }

    private fun findAction(context: android.content.Context, label: String): View? {
        var current = context
        while (current is android.content.ContextWrapper && current !is ReaderTestActivity) current = current.baseContext
        val activity = current as? ReaderTestActivity ?: return null
        return activity.testViewWindows().firstNotNullOfOrNull { root ->
            nativeTestTextAction(root, label)
        }
    }

    private fun tap(activity: ReaderTestActivity, target: View) {
        activity.verifyTestDisplay()
        val root = target.rootView
        assertTrue("Selection action must belong to the owned app window", activity.testViewWindows().any { it === root })
        assertTrue(root.isAttachedToWindow && target.isShown)
        val origin = IntArray(2).also(root::getLocationOnScreen)
        val bounds = screenBounds(target)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now + if (action == MotionEvent.ACTION_UP) 1L else 0L,
                action, bounds.centerX() - origin[0], bounds.centerY() - origin[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private fun screenBounds(view: View): RectF {
        val location = IntArray(2).also(view::getLocationOnScreen)
        return RectF(location[0].toFloat(), location[1].toFloat(), (location[0] + view.width).toFloat(), (location[1] + view.height).toFloat())
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (true) {
            var ready = false
            scenario.onActivity { ready = predicate() }
            if (ready) return
            assertTrue("Native selection toolbar did not settle", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}

/** Inspect the actual native label layout for both shared material buttons and secondary chips. */
internal data class SelectionActionTextMetrics(
    val label: View,
    val text: String,
    val textSizePx: Float,
    val lineCount: Int,
    val ellipsized: Boolean,
    val visibleEnd: Int,
    val lineLeft: Float,
    val lineRight: Float,
    val height: Float,
    val availableWidth: Int,
    val availableHeight: Int,
)

internal fun selectionActionTextMetrics(action: View): SelectionActionTextMetrics? = when (action) {
    is NativeMaterialButtonView -> action.label.currentParagraph?.let { paragraph ->
        val label = action.label
        val intrinsics = paragraph.paragraphIntrinsics
        SelectionActionTextMetrics(label, label.getText(), with(intrinsics.density) { intrinsics.style.fontSize.toPx() },
            paragraph.lineCount, (0 until paragraph.lineCount).any(paragraph::isLineEllipsized) || paragraph.didExceedMaxLines,
            if (paragraph.lineCount > 0) paragraph.getLineEnd(paragraph.lineCount - 1, visibleEnd = true) else 0,
            if (paragraph.lineCount > 0) paragraph.getLineLeft(0) else 0f,
            if (paragraph.lineCount > 0) paragraph.getLineRight(0) else 0f,
            paragraph.height, label.width - label.paddingLeft - label.paddingRight,
            label.height - label.paddingTop - label.paddingBottom)
    }
    is TextView -> action.layout?.let { layout ->
        SelectionActionTextMetrics(action, action.text.toString(), action.textSize, layout.lineCount,
            (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 },
            if (layout.lineCount > 0) layout.getLineVisibleEnd(layout.lineCount - 1) else 0,
            if (layout.lineCount > 0) layout.getLineLeft(0) else 0f,
            if (layout.lineCount > 0) layout.getLineLeft(0) + layout.getLineWidth(0) else 0f,
            layout.height.toFloat(), action.width - action.compoundPaddingLeft - action.compoundPaddingRight,
            action.height - action.compoundPaddingTop - action.compoundPaddingBottom)
    }
    else -> error("Unsupported selection action ${action.javaClass.name}")
}

internal fun assertCompleteSelectionActionLabel(expected: String, metrics: SelectionActionTextMetrics) {
    assertEquals("The visible action label must be unchanged", expected, metrics.text)
    assertEquals("$expected must remain on one line", 1, metrics.lineCount)
    assertFalse("$expected must not be ellipsized", metrics.ellipsized)
    assertEquals("$expected must retain every character", expected.length, metrics.visibleEnd)
    assertTrue("$expected text must not overflow", metrics.lineLeft >= -1f &&
        metrics.lineRight <= metrics.availableWidth + 1f)
    assertTrue("$expected glyphs must not be vertically clipped", metrics.height <= metrics.availableHeight + 1f)
    val visible = Rect()
    assertTrue("$expected label must be visible", metrics.label.getLocalVisibleRect(visible))
    assertTrue("$expected label must not be clipped by its button or toolbar", visible.left <= 1 && visible.top <= 1 &&
        visible.right >= metrics.label.width - 1 && visible.bottom >= metrics.label.height - 1)
}
