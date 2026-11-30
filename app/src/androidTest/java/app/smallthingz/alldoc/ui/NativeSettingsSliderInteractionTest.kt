package app.smallthingz.alldoc.ui

import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ReadingMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeSlider
import smallthingz.ui.components.NativeSliderValueMode
import java.io.File

/** App callbacks and retained binding, using only the admitted Activity's own views. */
@RunWith(AndroidJUnit4::class)
class NativeSettingsSliderInteractionTest {
    @Test fun storageKeyboardDraftSurvivesBindingAndCommitsOnce() = withSettings { fixture, surface ->
        val slider = surface.ready("Storage limit")
        val initial = fixture.reader.copySettings
        var initialRevision = 0L
        var down = 0L
        surface.act {
            assertTrue(slider.requestFocus())
            assertEquals(5, slider.progress) // 16 MB; the next real discrete keyboard step is 32 MB.
            initialRevision = revision(fixture.reader, "copyRevision")
            down = keyDown(slider)
            assertTrue(slider.isUserInteractionActive)
            assertStorageValue(slider, 6, "32 MB")
            assertEquals(initial, fixture.reader.copySettings)
            assertEquals(initialRevision, revision(fixture.reader, "copyRevision"))
            surface.bind(true)
            assertSame(slider, surface.slider("Storage limit"))
            assertTrue(slider.isUserInteractionActive)
            assertStorageValue(slider, 6, "32 MB")
            assertEquals(initialRevision, revision(fixture.reader, "copyRevision"))
            keyUp(slider, down)
            assertFalse(slider.isUserInteractionActive)
            assertStorageValue(slider, 6, "32 MB")
            assertEquals(32L * MIB, fixture.reader.copySettings.maxBytes)
            assertEquals(initialRevision + 1, revision(fixture.reader, "copyRevision"))
        }
        fixture.stateBarrier()
        fixture.await { !it.storageBusy }
        surface.act {
            surface.bind(true)
            keyUp(slider, down) // A retired terminal event must never write the same value again.
            assertStorageValue(slider, 6, "32 MB")
            assertEquals(initialRevision + 1, revision(fixture.reader, "copyRevision"))
        }
        fixture.stateBarrier()
        assertEquals(fixture.reader.copySettings, fixture.store.copySettings())
    }

    @Test fun settingsCancelledTouchAcceptsFreshKeyboardAndAccessibilityButRejectsInactiveInput() = paperRecovery(false)

    @Test fun appearanceCancelledTouchAcceptsFreshKeyboardAndAccessibility() = paperRecovery(true)

    @Test fun settingsPaperRetainsFractionalDraftsAndTruncatesOnlyAtCommit() = continuousPaper(false)

    @Test fun appearancePaperRetainsFractionalDraftsAndTruncatesOnlyAtCommit() = continuousPaper(true)

    private fun continuousPaper(sheet: Boolean) = withSettings(sheet = sheet) { fixture, surface ->
        val slider = surface.ready("Paper roughness")
        surface.act {
            assertEquals(NativeSliderValueMode.CONTINUOUS, slider.valueMode)
            assertEquals(0, slider.min)
            assertEquals(100, slider.max)
            assertTrue(slider.requestFocus())
            val initialRevision = revision(fixture.reader, "appearanceRevision")
            val down = SystemClock.uptimeMillis()
            var draft = 0f
            touch(slider, down, MotionEvent.ACTION_DOWN, .2f)
            try {
                touch(slider, down, MotionEvent.ACTION_MOVE, .64321f)
                draft = slider.continuousValue
                assertTrue("The owned drag must produce a fractional draft", draft - draft.toInt() > .0001f)
                assertTrue("The drag must move beyond the saved percentage", draft in 50f..80f)
                assertTrue(slider.isUserInteractionActive)
                assertContinuousPaperValue(slider, draft)
                assertEquals(20, fixture.reader.appearanceForControls.paperRoughness)
                assertEquals(initialRevision, revision(fixture.reader, "appearanceRevision"))
                surface.bind(true)
                assertSame(slider, surface.slider("Paper roughness"))
                assertTrue(slider.isUserInteractionActive)
                assertContinuousPaperValue(slider, draft)
                assertEquals(initialRevision, revision(fixture.reader, "appearanceRevision"))
                touch(slider, down, MotionEvent.ACTION_UP, .64321f)
            } finally {
                if (slider.isUserInteractionActive) touch(slider, down, MotionEvent.ACTION_CANCEL, .64321f)
            }
            assertFalse(slider.isUserInteractionActive)
            assertEquals(draft.toInt(), fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 1, revision(fixture.reader, "appearanceRevision"))
            assertContinuousPaperValue(slider, draft)

            // A different fraction in the same persisted bucket must not write another revision.
            val sameBucket = draft.toInt() + if (draft - draft.toInt() < .5f) .75f else .25f
            assertTrue(setAccessibleContinuousProgress(slider, sameBucket))
            assertContinuousPaperValue(slider, sameBucket)
            assertEquals(draft.toInt(), fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 1, revision(fixture.reader, "appearanceRevision"))

            val cancelledDown = SystemClock.uptimeMillis()
            touch(slider, cancelledDown, MotionEvent.ACTION_DOWN, .6f)
            try {
                touch(slider, cancelledDown, MotionEvent.ACTION_MOVE, .82731f)
                assertTrue(slider.isUserInteractionActive)
                touch(slider, cancelledDown, MotionEvent.ACTION_CANCEL, .82731f)
            } finally {
                if (slider.isUserInteractionActive) touch(slider, cancelledDown, MotionEvent.ACTION_CANCEL, .82731f)
            }
            assertContinuousPaperValue(slider, draft.toInt().toFloat())
            assertEquals(initialRevision + 1, revision(fixture.reader, "appearanceRevision"))

            assertTrue(setAccessibleContinuousProgress(slider, 37.75f))
            assertContinuousPaperValue(slider, 37.75f)
            assertEquals(37, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 2, revision(fixture.reader, "appearanceRevision"))
            val key = keyDown(slider)
            try {
                assertContinuousPaperValue(slider, 38.75f)
                assertEquals(37, fixture.reader.appearanceForControls.paperRoughness)
            } finally { keyUp(slider, key) }
            assertEquals(38, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 3, revision(fixture.reader, "appearanceRevision"))
            assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            assertContinuousPaperValue(slider, 43.75f)
            assertEquals(43, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 4, revision(fixture.reader, "appearanceRevision"))
        }
        fixture.stateBarrier()
        assertEquals(43, fixture.context.getSharedPreferences("reader", 0).getInt("paperRoughness", -1))
    }

    private fun paperRecovery(sheet: Boolean) = withSettings(sheet = sheet) { fixture, surface ->
        val slider = surface.ready("Paper roughness")
        surface.act {
            assertTrue(slider.requestFocus())
            val initialRevision = revision(fixture.reader, "appearanceRevision")
            val touchDown = SystemClock.uptimeMillis()
            touch(slider, touchDown, MotionEvent.ACTION_DOWN, .2f)
            touch(slider, touchDown, MotionEvent.ACTION_MOVE, .8f)
            assertTrue("A real held touch must change the draft", slider.progress > 40)
            assertTrue(slider.isUserInteractionActive)
            assertEquals(20, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision, revision(fixture.reader, "appearanceRevision"))
            touch(slider, touchDown, MotionEvent.ACTION_CANCEL, .8f)
            assertFalse(slider.isUserInteractionActive)
            assertPaperValue(slider, 20)
            assertEquals(initialRevision, revision(fixture.reader, "appearanceRevision"))

            val down = keyDown(slider)
            assertTrue(slider.isUserInteractionActive)
            assertPaperValue(slider, 21)
            surface.bind(true)
            assertSame("An unrelated bind must retain the active control", slider, surface.slider("Paper roughness"))
            assertPaperValue(slider, 21)
            assertEquals(initialRevision, revision(fixture.reader, "appearanceRevision"))
            keyUp(slider, down)
            assertFalse(slider.isUserInteractionActive)
            assertEquals(21, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 1, revision(fixture.reader, "appearanceRevision"))
            assertPaperValue(slider, 21)

            assertTrue(setAccessibleProgress(slider, 37))
            assertFalse(slider.isUserInteractionActive)
            assertPaperValue(slider, 37)
            assertEquals(37, fixture.reader.appearanceForControls.paperRoughness)
            assertEquals(initialRevision + 2, revision(fixture.reader, "appearanceRevision"))
            if (!sheet) {
                val retiredDown = keyDown(slider)
                assertPaperValue(slider, 38)
                surface.bind(false)
                assertFalse(slider.isEnabled)
                assertFalse(slider.isUserInteractionActive)
                assertPaperValue(slider, 37)
                keyUp(slider, retiredDown)
                val rejectedDown = keyDown(slider, accepted = false)
                keyUp(slider, rejectedDown)
                assertFalse(setAccessibleProgress(slider, 50))
                assertEquals(initialRevision + 2, revision(fixture.reader, "appearanceRevision"))
                assertEquals(37, fixture.reader.appearanceForControls.paperRoughness)
                surface.bind(true)
                assertSame(slider, surface.slider("Paper roughness"))
                assertTrue(slider.isEnabled)
                val freshDown = keyDown(slider)
                keyUp(slider, freshDown)
                assertPaperValue(slider, 38)
                assertEquals(38, fixture.reader.appearanceForControls.paperRoughness)
                assertEquals(initialRevision + 3, revision(fixture.reader, "appearanceRevision"))
            }
        }
        fixture.stateBarrier()
        val expected = if (sheet) 37 else 38
        assertEquals(expected, fixture.context.getSharedPreferences("reader", 0).getInt("paperRoughness", -1))
    }

    @Test fun documentAndDefaultOwnerChangesCancelDraftsBeforeStaleKeyUp() = withSettings(
        prepare = { fixture ->
            val file = File(fixture.context.root, "slider-owner.md").apply { writeText("# Slider owner\n\nScoped appearance document.\n") }
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { it.info != null && !it.loading && it.documentHash != null }
            fixture.act { it.setAppearance(it.appearanceForControls.copy(mode = ReadingMode.SEPIA, paperRoughness = 67)) }
            fixture.stateBarrier()
        },
    ) { fixture, surface ->
        val slider = surface.ready("Paper roughness")
        var hash = ""
        var expectedRevision = 0L
        surface.act {
            val reader = fixture.reader
            hash = requireNotNull(reader.documentHash)
            val identity = reader.documentId
            expectedRevision = revision(reader, "appearanceRevision")
            assertTrue(slider.requestFocus())
            assertPaperValue(slider, 67)
            val documentDown = keyDown(slider)
            assertPaperValue(slider, 68)
            assertTrue(reader.showReader(false, identity))
            // Input can arrive before the next binding frame: the commit callback must
            // reject the retired target independently of bind's cancellation path.
            keyUp(slider, documentDown)
            assertEquals("Retired document input must not write defaults", 20, reader.appearanceForControls.paperRoughness)
            assertEquals(67, reader.settings.paperRoughness)
            assertEquals(expectedRevision, revision(reader, "appearanceRevision"))
            surface.bind(true)
            assertSame(slider, surface.slider("Paper roughness"))
            assertFalse(slider.isUserInteractionActive)
            assertPaperValue(slider, 20)
            keyUp(slider, documentDown)
            assertEquals("Retired document input must not write defaults", 20, reader.appearanceForControls.paperRoughness)
            assertEquals(67, reader.settings.paperRoughness)
            assertEquals(expectedRevision, revision(reader, "appearanceRevision"))

            val defaultsDown = keyDown(slider)
            assertPaperValue(slider, 21)
            assertTrue(reader.showReader(true, identity))
            surface.bind(true)
            assertFalse(slider.isUserInteractionActive)
            assertPaperValue(slider, 67)
            keyUp(slider, defaultsDown)
            assertEquals("Retired default input must not write the document", 67, reader.appearanceForControls.paperRoughness)
            assertEquals(expectedRevision, revision(reader, "appearanceRevision"))
            assertTrue(setAccessibleProgress(slider, 72))
            assertPaperValue(slider, 72)
            assertEquals(72, reader.appearanceForControls.paperRoughness)
            assertEquals(expectedRevision + 1, revision(reader, "appearanceRevision"))
            assertTrue(reader.showReader(false, identity))
            surface.bind(true)
            assertPaperValue(slider, 20)
            val freshDefaultsDown = keyDown(slider)
            keyUp(slider, freshDefaultsDown)
            assertPaperValue(slider, 21)
            assertEquals(21, reader.appearanceForControls.paperRoughness)
            assertEquals(72, reader.settings.paperRoughness)
            assertEquals(expectedRevision + 2, revision(reader, "appearanceRevision"))
        }
        fixture.stateBarrier()
        assertEquals("Only the fresh document interaction is durable", 72, requireNotNull(fixture.store.get(hash)).state.appearance.paperRoughness)
        assertEquals("Only the fresh defaults interaction is durable", 21,
            fixture.context.getSharedPreferences("reader", 0).getInt("paperRoughness", -1))
        fixture.act { assertEquals(expectedRevision + 2, revision(it, "appearanceRevision")) }
    }

    private fun withSettings(
        sheet: Boolean = false,
        prepare: (ReaderPersistenceTest.Fixture) -> Unit = {},
        block: (ReaderPersistenceTest.Fixture, Surface) -> Unit,
    ) {
        // These new input regressions have no default-display route.
        require(InstrumentationRegistry.getArguments().getString("alldocDisplayId")?.toIntOrNull()?.let { it > 0 } == true)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = true, maxBytes = 16L * MIB))
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady && !it.storageBusy }
            fixture.act { it.setAppearance(it.appearanceForControls.copy(mode = ReadingMode.SEPIA, paperRoughness = 20)) }
            fixture.stateBarrier()
            prepare(fixture)
            launchReaderTestActivity().use { scenario ->
                Surface(fixture, scenario, sheet).use { surface ->
                    surface.mount()
                    block(fixture, surface)
                }
            }
        }
    }

    private class Surface(
        private val fixture: ReaderPersistenceTest.Fixture,
        private val scenario: ActivityScenario<ReaderTestActivity>,
        private val sheet: Boolean,
    ) : AutoCloseable {
        private var settings: NativeReaderSettings? = null
        private var panels: NativeReaderPanels? = null
        fun act(block: () -> Unit) = scenario.onActivity { activity -> activity.verifyTestDisplay(); block() }
        fun mount() = scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            settings = NativeReaderSettings(activity, fixture.reader, null, {}, {}, {}, {}, {})
            requireNotNull(settings).bind(true)
            activity.setContentView(requireNotNull(settings).view)
            if (sheet) {
                panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId, {}, {}, {}, {})
                requireNotNull(panels).show("appearance")
            }
        }
        private fun root(): View = if (sheet) requireNotNull(panels?.currentDialog?.window).decorView else requireNotNull(settings).view
        fun slider(description: String): NativeSlider = nativeTestViews(root()).filterIsInstance<NativeSlider>()
            .single { it.contentDescription == description }
        fun bind(active: Boolean) { if (sheet) requireNotNull(panels).bind(active) else requireNotNull(settings).bind(active) }
        fun ready(description: String): NativeSlider {
            var result: NativeSlider? = null
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                act {
                    val candidate = slider(description)
                    candidate.requestRectangleOnScreen(Rect(0, 0, candidate.width, candidate.height), true)
                    val visible = Rect()
                    if (candidate.isEnabled && candidate.isAttachedToWindow && candidate.width > 80 && candidate.height > 0 &&
                        candidate.getLocalVisibleRect(visible) && visible.contains(0, 0, candidate.width, candidate.height)
                    ) result = candidate
                }
                result?.let { return it }
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            error("Owned $description slider did not become visible")
        }
        override fun close() {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                AutoCloseable { settings?.dispose() }.use { panels?.dispose() }
            }
        }
    }

    private fun keyDown(slider: NativeSlider, accepted: Boolean = true): Long {
        val down = SystemClock.uptimeMillis()
        assertEquals("Owned slider keyboard admission", accepted, key(slider, down, KeyEvent.ACTION_DOWN))
        return down
    }
    private fun keyUp(slider: NativeSlider, down: Long) { key(slider, down, KeyEvent.ACTION_UP) }
    private fun key(slider: NativeSlider, down: Long, action: Int): Boolean = slider.dispatchKeyEvent(
        KeyEvent(down, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_PLUS, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
    )
    private fun touch(slider: NativeSlider, down: Long, action: Int, fraction: Float) {
        val physicalFraction = if (slider.layoutDirection == View.LAYOUT_DIRECTION_RTL) 1f - fraction else fraction
        val x = slider.paddingLeft + (slider.width - slider.paddingLeft - slider.paddingRight) * physicalFraction
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, slider.height / 2f, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue("Owned slider must accept the complete touch sequence", slider.dispatchTouchEvent(event))
        } finally { event.recycle() }
    }
    private fun setAccessibleProgress(slider: NativeSlider, value: Int): Boolean = slider.performAccessibilityAction(
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.toFloat()) },
    )
    private fun setAccessibleContinuousProgress(slider: NativeSlider, value: Float): Boolean = slider.performAccessibilityAction(
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) },
    )
    private fun assertContinuousPaperValue(slider: NativeSlider, value: Float) {
        assertEquals(value, slider.continuousValue, 0f)
        assertEquals(value.toInt(), slider.progress)
        assertEquals("${value.toInt()}%", ViewCompat.getStateDescription(slider)?.toString())
        val node = slider.createAccessibilityNodeInfo()
        try {
            val range = requireNotNull(node.rangeInfo)
            assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, range.type)
            assertEquals(0f, range.min, 0f)
            assertEquals(100f, range.max, 0f)
            assertEquals(value, range.current, 0f)
        } finally { node.recycle() }
    }
    private fun assertPaperValue(slider: NativeSlider, value: Int) = assertValue(slider, value, "$value%")
    private fun assertStorageValue(slider: NativeSlider, value: Int, label: String) {
        assertValue(slider, value, label)
        val container = slider.parent as ViewGroup
        val heading = nativeTestViews(container).filterIsInstance<TextView>().single { it.text.toString() == "Storage limit" }
        val header = heading.parent as ViewGroup
        val visibleValue = nativeTestViews(header).filterIsInstance<TextView>().single { it !== heading }
        assertEquals("Visible value must describe the retained draft", label, visibleValue.text.toString())
        assertNotNull("Visible value must remain on screen", nativeTestBounds(visibleValue))
    }
    private fun assertValue(slider: NativeSlider, value: Int, description: String) {
        assertEquals(value, slider.progress)
        assertEquals(description, ViewCompat.getStateDescription(slider)?.toString())
        val node = slider.createAccessibilityNodeInfo()
        try { assertEquals(value.toFloat(), requireNotNull(node.rangeInfo).current, 0f) }
        finally { node.recycle() }
    }
    private fun revision(model: ReaderModel, field: String): Long = ReaderModel::class.java.getDeclaredField(field)
        .apply { isAccessible = true }.getLong(model)

    private companion object { const val MIB = 1024L * 1024 }
}
