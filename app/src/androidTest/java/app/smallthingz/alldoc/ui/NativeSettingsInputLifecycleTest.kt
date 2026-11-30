package app.smallthingz.alldoc.ui

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeThemeMode
import smallthingz.ui.components.NativeThemeSelector
import smallthingz.ui.components.NativeToggleRow
import smallthingz.ui.components.NativeSegmentedChoice
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class NativeSettingsInputLifecycleTest {
    @Test fun settingsPaperDragIsAbandonedOnCloseAndFreshDragCommits() = paperDragClose(false)
    @Test fun appearancePaperDragIsAbandonedOnCloseAndFreshDragCommits() = paperDragClose(true)

    private fun paperDragClose(sheet: Boolean) {
        if (sheet) assumeTrue("The exit-frame regression requires system animations", ValueAnimator.areAnimatorsEnabled())
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady }
            fixture.act { it.setAppearance(it.appearanceForControls.copy(mode = ReadingMode.ADAPTIVE_LIGHT,
                paper = true, tint = true, paperRoughness = 20)) }
            fixture.await { it.appearanceForControls.let { appearance -> appearance.mode == ReadingMode.ADAPTIVE_LIGHT &&
                appearance.paper && appearance.tint && appearance.paperRoughness == 20 } }
            launchReaderTestActivity().use { scenario ->
                lateinit var settings: NativeReaderSettings
                lateinit var panels: NativeReaderPanels
                lateinit var slider: SeekBar
                lateinit var touchRoot: View
                val closed = AtomicInteger()
                scenario.onActivity { activity ->
                    settings = NativeReaderSettings(activity, fixture.reader, null, { settings.bind(false); closed.incrementAndGet() }, {}, {}, {}, {})
                    settings.bind(true)
                    activity.setContentView(settings.view)
                    panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId, { closed.incrementAndGet() }, {}, {}, {})
                    if (sheet) panels.show("appearance")
                }
                fun root(): View = if (sheet) {
                    requireNotNull(panels.currentDialog?.window).decorView
                } else settings.view
                fun assertRoughnessLabel(expected: Int) {
                    val label = requireNotNull(find<TextView>(root()) { it.text.startsWith("Paper roughness:") })
                    assertEquals("The ordinary label exposes the exact current amount", "Paper roughness: $expected%", label.text.toString())
                }
                fun ready() {
                    await("Paper slider did not become visible") {
                        var ready = false
                        scenario.onActivity {
                            slider = requireNotNull(find<SeekBar>(root()) { it.contentDescription == "Paper roughness" })
                            slider.requestRectangleOnScreen(Rect(0, 0, slider.width, slider.height), true)
                            ready = nativeTestBounds(slider)?.let { it.width() > 80 && it.height() > 0 } == true && slider.isEnabled
                        }
                        ready
                    }
                    scenario.onActivity {
                        assertEquals(20, slider.progress)
                        assertRoughnessLabel(20)
                    }
                }
                var down = 0L
                var x = 0f
                var y = 0f
                fun send(action: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    try { event.source = InputDevice.SOURCE_TOUCHSCREEN; touchRoot.dispatchTouchEvent(event) }
                    finally { event.recycle() }
                }
                fun drag() {
                    scenario.onActivity {
                        touchRoot = root().rootView
                        val origin = IntArray(2).also(touchRoot::getLocationInWindow)
                        val bounds = requireNotNull(nativeTestBounds(slider))
                        x = bounds.left + bounds.width() * .2f - origin[0]
                        y = bounds.centerY() - origin[1]
                        down = SystemClock.uptimeMillis()
                        send(MotionEvent.ACTION_DOWN)
                        x = bounds.left + bounds.width() * .75f - origin[0]
                        send(MotionEvent.ACTION_MOVE)
                        assertTrue("The held pointer must change the draft", slider.progress > 40)
                        assertRoughnessLabel(slider.progress)
                        assertEquals("A held drag must not commit", 20, fixture.reader.appearanceForControls.paperRoughness)
                    }
                }
                try {
                    ready(); drag()
                    val exitFrames = mutableListOf<Float>()
                    var observer: ViewTreeObserver? = null
                    var listener: ViewTreeObserver.OnPreDrawListener? = null
                    scenario.onActivity {
                        if (sheet) {
                            val dialog = requireNotNull(panels.currentDialog)
                            val window = requireNotNull(dialog.window)
                            observer = window.decorView.viewTreeObserver
                            listener = ViewTreeObserver.OnPreDrawListener {
                                exitFrames.add(window.decorView.alpha)
                                true
                            }.also { observer!!.addOnPreDrawListener(it) }
                            assertTrue("The owned appearance panel must accept dismissal", panels.requestDismiss())
                            assertTrue("The exiting dialog must remain attached", dialog.isShowing)
                            assertEquals("Close callback waits for exit completion", 0, closed.get())
                            assertTrue("The exiting dialog must reject input",
                                window.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                        } else {
                            requireNotNull(find<NativeMaterialButtonView>(settings.view) { it.contentDescription == "Back" }).performClick()
                            assertEquals("Close must be delivered once", 1, closed.get())
                        }
                        send(MotionEvent.ACTION_UP)
                        assertEquals("Closing must abandon the draft", 20, fixture.reader.appearanceForControls.paperRoughness)
                    }
                    if (sheet) {
                        await("Appearance exit did not complete") { closed.get() == 1 }
                        scenario.onActivity {
                            if (observer?.isAlive == true) listener?.let { observer?.removeOnPreDrawListener(it) }
                            assertTrue("The held exit must render an intermediate frame", exitFrames.any { it > 0f && it < 1f })
                            assertEquals(20, fixture.reader.appearanceForControls.paperRoughness)
                        }
                    }
                    scenario.onActivity { if (sheet) panels.show("appearance") else settings.bind(true) }
                    ready(); drag()
                    var expected = 0
                    var initialRevision = 0L
                    val revision = ReaderModel::class.java.getDeclaredField("appearanceRevision").apply { isAccessible = true }
                    scenario.onActivity {
                        expected = slider.progress
                        initialRevision = revision.getLong(fixture.reader)
                        send(MotionEvent.ACTION_UP)
                        assertEquals("A fresh release must commit exactly once", initialRevision + 1, revision.getLong(fixture.reader))
                        assertRoughnessLabel(expected)
                    }
                    fixture.await { it.appearanceForControls.paperRoughness == expected }
                    SystemClock.sleep(80)
                    fixture.act {
                        assertEquals(expected, it.appearanceForControls.paperRoughness)
                        assertEquals("A single gesture must not commit twice", initialRevision + 1, revision.getLong(it))
                    }
                } finally {
                    scenario.onActivity { panels.dispose(); settings.dispose() }
                }
            }
        }
    }

    @Test fun inactiveSettingsStopScrollAndRetainPositionsOnReturn() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady }
            fixture.act {
                it.updateAppTheme(AppTheme.LIGHT)
                it.setAppearance(it.appearanceForControls.copy(
                    mode = ReadingMode.ADAPTIVE_LIGHT, imageTreatment = ImageTreatment.DIM, paper = false))
            }
            fixture.await { it.appearanceForControls.mode == ReadingMode.ADAPTIVE_LIGHT &&
                it.appearanceForControls.imageTreatment == ImageTreatment.DIM }
            launchReaderTestActivity().use { scenario ->
                lateinit var settings: NativeReaderSettings
                lateinit var vertical: ScrollView
                lateinit var themes: NativeSegmentedChoice
                lateinit var choices: List<NativeChip>
                val modes = NativeThemeMode.entries
                lateinit var paper: NativeToggleRow
                scenario.onActivity { activity ->
                    settings = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
                    settings.bind(true)
                    val density = activity.resources.displayMetrics.density
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        addView(settings.view, android.widget.FrameLayout.LayoutParams((148 * density).toInt(), (440 * density).toInt()))
                    })
                    vertical = requireNotNull(find<ScrollView>(settings.view) { true })
                    val selector = requireNotNull(find<NativeThemeSelector>(settings.view) { true })
                    themes = requireNotNull(find<NativeSegmentedChoice>(selector) { true })
                    paper = requireNotNull(find<NativeToggleRow>(settings.view) { row ->
                        find<TextView>(row) { it.contentDescription == "Document paper" } != null
                    })
                    choices = modes.map { requireNotNull(themes.choiceView(it.name)) }
                }
                fun assertChoices(active: Boolean, expected: NativeThemeMode = NativeThemeMode.LIGHT) {
                    assertEquals(expected.name, themes.selectedId)
                    assertEquals("Legacy DIM remains passive through active/hidden binds",
                        ImageTreatment.DIM, fixture.reader.appearanceForControls.imageTreatment)
                    modes.forEachIndexed { index, mode ->
                        val choice = requireNotNull(themes.choiceView(mode.name))
                        assertSame("Rebinding retains each wrapped theme choice", choices[index], choice)
                        assertEquals(mode == expected, choice.isChecked)
                        assertEquals(active, choice.isEnabled)
                    }
                }
                await("Settings and wrapped theme choices did not lay out") {
                    var ready = false
                    scenario.onActivity { ready = vertical.canScrollVertically(1) &&
                        !themes.isLayoutRequested && choices.all { it.width > 0 && it.height > 0 } }
                    ready
                }
                scenario.onActivity {
                    assertTrue("The narrow fixture must wrap the theme choices", choices.map { it.top }.distinct().size > 1)
                    assertChoices(true)
                    vertical.fling(5000)
                }
                await("The settings scroller must move") {
                    var ready = false
                    scenario.onActivity { ready = vertical.scrollY > 0 }
                    ready
                }
                scenario.onActivity {
                    assertTrue("Vertical fixture must still be in flight", vertical.scrollY < vertical.getChildAt(0).height - vertical.height)
                    settings.bind(false)
                    assertChoices(false)
                }
                SystemClock.sleep(80)
                var y = 0
                scenario.onActivity { y = vertical.scrollY }
                SystemClock.sleep(400)
                scenario.onActivity {
                    assertEquals("Inactive settings continued scrolling", y, vertical.scrollY)
                    assertChoices(false)
                    settings.bind(true)
                }
                SystemClock.sleep(100)
                scenario.onActivity {
                    assertEquals("Returning reset or replayed settings", y, vertical.scrollY)
                    assertChoices(true)
                    val retained = choices[modes.indexOf(NativeThemeMode.LIGHT)]
                    assertTrue("The retained theme choice accepts focus after return", nativeTestRequestFocus(retained))
                    assertSame(retained, themes.findFocus())
                    settings.bindVisibility(visible = false, active = false)
                    assertEquals(View.GONE, settings.view.visibility)
                    assertChoices(false)
                }
                fixture.act { reader ->
                    reader.updateAppTheme(AppTheme.DARK)
                    reader.setAppearance(reader.appearanceForControls.copy(paper = true))
                }
                fixture.await { it.appTheme == AppTheme.DARK && it.appearanceForControls.paper }
                fixture.stateBarrier()
                assertEquals("Hidden theme/Paper updates preserve stored legacy DIM", "DIM",
                    fixture.context.getSharedPreferences("reader", 0).getString("imageTreatment", null))
                scenario.onActivity { activity ->
                    val group = generateSequence<View>(paper) { it.parent as? View }.filterIsInstance<NativeGroupLayout>().first()
                    val currentFill = NativeReaderTheme.palette(activity, fixture.reader.appAppearance).field
                    assertNotEquals(currentFill, group.paintedFillColor)
                    settings.bindVisibility(visible = false, active = false)
                    assertChoices(false) // Hidden scan updates leave the last rendered choice alone.
                    settings.bindVisibility(visible = true, active = false)
                    assertEquals(View.VISIBLE, settings.view.visibility)
                    assertEquals("The first visible underlay has the new palette", currentFill, group.paintedFillColor)
                    assertChoices(false, NativeThemeMode.DARK)
                    settings.bindVisibility(visible = true, active = true)
                    assertChoices(true, NativeThemeMode.DARK)
                    settings.dispose()
                }
            }
        }
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            if (condition()) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(message)
    }

    private inline fun <reified T : View> find(root: View, noinline predicate: (T) -> Boolean): T? =
        nativeTestViews(root).filterIsInstance<T>().firstOrNull(predicate)
}
