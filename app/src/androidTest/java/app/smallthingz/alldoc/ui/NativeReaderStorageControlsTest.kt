package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.DocumentState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeCircularProgress
import smallthingz.ui.components.NativeDeterminateLinearProgress
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.components.NativeText

@RunWith(AndroidJUnit4::class)
class NativeReaderStorageControlsTest {
    @Test fun clearIsSingleOwnerAndRetiredActionsCannotDeleteLaterCopies() = ReaderPersistenceTest().Fixture().use { state ->
        val seed = seed(state)
        state.launch(width = 0)
        state.await { it.compoundSettingsReady && !it.storageBusy && it.copyUsageCount == 1 }
        withHost(state) { ui ->
            ui.awaitReady()
            ui.onMain { assertTrue(ui.opener().performClick()) }
            ui.awaitSheet()
            lateinit var first: NativeActionSheet
            lateinit var clear: NativeMaterialButtonView
            lateinit var cancel: NativeMaterialButtonView
            ui.onMain {
                first = ui.sheet()
                clear = ui.action(R.string.clear_saved_copies_confirm)
                cancel = ui.action(R.string.clear_saved_copies_cancel)
                ui.host.showClearCopies()
                assertSame("Repeated requests retain the displayed confirmation", first, ui.sheet())
                val title = ui.host.context.getString(R.string.clear_saved_copies_title)
                assertEquals(title, ViewCompat.getAccessibilityPaneTitle(first.contentView)?.toString())
                val heading = ui.bodyNodes().filterIsInstance<NativeText>().single { it.text.toString() == title }
                assertTrue(heading.isAccessibilityHeading)
                assertTrue(ui.bodyNodes().filterIsInstance<NativeText>().any {
                    it.text.toString() == ui.host.context.getString(R.string.clear_saved_copies_message)
                })
                assertTrue(clear.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertTrue("Clear starts one owned storage operation", state.reader.storageBusy)
                assertFalse("The retiring action is disabled synchronously", clear.isEnabled)
                clear.performClick()
            }
            state.await { !it.storageBusy && it.copyUsageCount == 0 }
            ui.await("The accepted Clear sheet retires") { ui.currentSheet() == null }
            ui.await("Observed empty storage is a valid zero, not unavailable usage") {
                ui.hasSettingsText("0 B · 0 copies") && ui.usageProgress().visibility == View.VISIBLE &&
                    ui.usageProgressFraction() == 0f && ui.busyProgress().visibility == View.GONE
            }
            state.stateBarrier()
            assertFalse("The retained copy is deleted", seed.copy.exists())
            assertEquals("The original is preserved", seed.body, seed.original.readText())
            assertEquals("Reading position survives clearing copies", seed.position, state.store.get(seed.hash)?.state)

            val later = state.retained("A later retained copy must outlive an old confirmation.")
            val laterFile = File(requireNotNull(later.second.path))
            state.act { it.refreshStorageUsage() }
            state.await { !it.storageBusy && it.copyUsageCount == 1 }
            ui.awaitReady()
            ui.onMain { assertTrue(ui.opener().performClick()) }
            ui.awaitSheet()
            ui.onMain {
                val replacement = ui.sheet()
                assertNotSame(first, replacement)
                clear.performClick()
                cancel.performClick()
                first.requestAnimatedDismiss()
                assertFalse("Old actions cannot start clearing a later copy", state.reader.storageBusy)
                assertSame("Old actions cannot retire the replacement", replacement, ui.sheet())
                assertTrue(replacement.isShowing)
            }
            state.stateBarrier()
            assertTrue("A new copy is not owned by the retired confirmation", laterFile.exists())
            assertEquals(later.second.toString(), state.store.get(later.first)?.metadata?.importUri)
            ui.onMain { ui.action(R.string.clear_saved_copies_cancel).performClick() }
            ui.await("Replacement Cancel completes") { ui.currentSheet() == null }
        }
    }

    @Test fun cancelAndStoppedHostRetireActionsAndReturnFocusToTheExactOpener() = ReaderPersistenceTest().Fixture().use { state ->
        val seed = seed(state)
        state.launch(width = 0)
        state.await { it.compoundSettingsReady && !it.storageBusy && it.copyUsageCount == 1 }
        withHost(state) { ui ->
            ui.awaitReady()
            lateinit var opener: NativeMaterialButtonView
            ui.onMain {
                opener = ui.opener()
                opener.isFocusableInTouchMode = true
                assertTrue("The exact owned opener accepts keyboard focus", opener.requestFocus())
                opener.requestRectangleOnScreen(Rect(0, 0, opener.width, opener.height), true)
            }
            ui.await("The focused opener is visible before opening its sheet") { opener.hasFocus() && fullyVisible(opener) }
            ui.onMain { assertTrue(opener.performClick()) }
            ui.awaitSheet()
            lateinit var retired: NativeActionSheet
            lateinit var retiredClear: NativeMaterialButtonView
            lateinit var retiredCancel: NativeMaterialButtonView
            ui.onMain {
                retired = ui.sheet()
                retiredClear = ui.action(R.string.clear_saved_copies_confirm)
                retiredCancel = ui.action(R.string.clear_saved_copies_cancel)
                retiredCancel.performClick()
                assertFalse("Cancel synchronously retires Clear before its animation ends", retiredClear.isEnabled)
                retiredClear.performClick()
                assertFalse(state.reader.storageBusy)
            }
            ui.await("Cancel restores focus to the same re-enabled Settings opener") {
                ui.currentSheet() == null && opener.isEnabled && opener.hasFocus()
            }
            assertTrue(seed.copy.exists())
            ui.onMain { assertTrue(opener.performClick()) }
            ui.awaitSheet()
            lateinit var stoppedClear: NativeMaterialButtonView
            lateinit var stoppedCancel: NativeMaterialButtonView
            ui.onMain {
                val current = ui.sheet()
                assertNotSame(retired, current)
                retiredClear.performClick()
                retiredCancel.performClick()
                assertSame(current, ui.sheet())
                stoppedClear = ui.action(R.string.clear_saved_copies_confirm)
                stoppedCancel = ui.action(R.string.clear_saved_copies_cancel)
                // Only the host owner stops; the owned Activity never changes display or lifecycle.
                ui.owner.registry.currentState = Lifecycle.State.CREATED
                stoppedClear.performClick()
                assertFalse("A stopped host cannot accept a retained Clear action", state.reader.storageBusy)
            }
            ui.await("Stopping the host closes its owned confirmation") { ui.currentSheet() == null }
            ui.onMain {
                ui.owner.registry.currentState = Lifecycle.State.RESUMED
                ui.host.showClearCopies()
            }
            ui.awaitSheet()
            ui.onMain {
                val replacement = ui.sheet()
                stoppedClear.performClick()
                stoppedCancel.performClick()
                assertSame(replacement, ui.sheet())
                assertFalse(state.reader.storageBusy)
                val backClear = ui.action(R.string.clear_saved_copies_confirm)
                assertTrue("Back cancels the current confirmation", ui.host.pop())
                backClear.performClick()
                assertFalse(state.reader.storageBusy)
            }
            ui.await("Back finishes retiring the current confirmation") { ui.currentSheet() == null }
            assertTrue("Cancellation and lifecycle retirement preserve the retained copy", seed.copy.exists())
            assertEquals(seed.body, seed.original.readText())
            assertEquals(seed.position, state.store.get(seed.hash)?.state)
        }
    }

    @Test fun compactClearConfirmationKeepsWrappedActionsReachableAtLargeFont() = ReaderPersistenceTest().Fixture().use { state ->
        val seed = seed(state)
        state.launch(width = 0)
        state.await { it.compoundSettingsReady && !it.storageBusy && it.copyUsageCount == 1 }
        withHost(state, fontScale = 2f) { ui ->
            ui.awaitReady()
            ui.onMain { ui.host.showClearCopies() }
            ui.awaitSheet()
            ui.onMain { requireNotNull(ui.sheet().window).setLayout(320, 240) }
            ui.await("The large-font confirmation fits its controlled short window") {
                val panel = ui.sheet().contentView
                val host = panel.parent as? View
                val scroll = checkNotNull(ui.scrollOwner())
                host != null && host.height in 1..240 && panel.width in 1..320 &&
                    !panel.isLayoutRequested && !scroll.isLayoutRequested && scroll.height > 0
            }
            lateinit var sheet: NativeActionSheet
            lateinit var cancel: NativeMaterialButtonView
            lateinit var clear: NativeMaterialButtonView
            lateinit var actions: ViewGroup
            var narrowWidth = 0
            var requiredActionsWidth = 0
            ui.onMain {
                sheet = ui.sheet()
                val panel = sheet.contentView
                val host = panel.parent as View
                assertTrue("The confirmation leaves space outside its capped panel",
                    panel.height <= (host.height * .88f).roundToInt())
                cancel = ui.action(R.string.clear_saved_copies_cancel)
                clear = ui.action(R.string.clear_saved_copies_confirm)
                actions = clear.parent as ViewGroup
                assertSame(actions, cancel.parent)
                assertEquals(2f, clear.resources.configuration.fontScale, 0f)
                assertEquals(1f, clear.resources.displayMetrics.density, 0f)
                val scroll = checkNotNull(ui.scrollOwner())
                assertTrue("Wrapped actions stay inside the existing scroll owner", isDescendant(scroll, actions))
                assertEquals(1, descendants(requireNotNull(sheet.window).decorView).filterIsInstance<NativeVerticalViewport>().count())
                val warning = ui.bodyNodes().filterIsInstance<NativeText>().single {
                    it.text.toString() == ui.host.context.getString(R.string.clear_saved_copies_message)
                }
                val warningLayout = requireNotNull(warning.layout)
                assertTrue((0 until warningLayout.lineCount).all { warningLayout.getEllipsisCount(it) == 0 })
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                listOf(cancel, clear).forEach { it.measure(free, free) }
                requiredActionsWidth = maxOf(cancel.measuredWidth, clear.measuredWidth) + actions.paddingLeft + actions.paddingRight
                narrowWidth = requiredActionsWidth + panel.width - actions.width
            }
            for (direction in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                ui.onMain {
                    sheet.contentView.layoutDirection = direction
                    actions.requestLayout()
                    requireNotNull(sheet.window).setLayout(narrowWidth, 240)
                }
                ui.await("The same confirmation actions wrap at the complete single-action width") {
                    !actions.isLayoutRequested && !cancel.isLayoutRequested && !clear.isLayoutRequested &&
                        actions.layoutDirection == direction && actions.width == requiredActionsWidth
                }
                ui.onMain {
                    assertSame(sheet, ui.sheet())
                    assertSame(cancel, ui.action(R.string.clear_saved_copies_cancel)); assertSame(clear, ui.action(R.string.clear_saved_copies_confirm))
                    assertTrue(clear.isEnabled)
                    assertTrue("Confirmation is above dismissal in the constrained stack", clear.bottom <= cancel.top)
                }
                for (button in listOf(clear, cancel)) {
                    ui.await("Each complete storage action is reachable through the retained scroll owner") {
                        button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
                        !button.isLayoutRequested && fullyVisible(button)
                    }
                    ui.onMain {
                        assertCompleteAction(button, actions)
                        if (direction == View.LAYOUT_DIRECTION_RTL) assertEquals(actions.paddingLeft, button.left)
                        else assertEquals(actions.width - actions.paddingRight, button.right)
                    }
                }
            }
            ui.onMain {
                assertTrue(cancel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertFalse("Cancellation retires the destructive action immediately", clear.isEnabled)
                clear.performClick()
                assertFalse("A retired action cannot start clearing", state.reader.storageBusy)
            }
            ui.await("The compact confirmation completes cancellation") { ui.currentSheet() == null }
            state.stateBarrier()
            assertTrue("Responsive layout and Cancel preserve the retained copy", seed.copy.exists())
            assertEquals(seed.body, seed.original.readText())
            assertEquals(seed.position, state.store.get(seed.hash)?.state)
        }
    }

    @Test fun readinessAndBusyChangesKeepTheSameDialogAndAccurateStorageProgress() = ReaderPersistenceTest().Fixture().use { state ->
        val seed = seed(state)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var blocker: Future<*>? = null
        val worker = stateWorker()
        try {
            state.launch(width = 0, beforeCreate = {
                blocker = worker.submit { entered.countDown(); release.await() }
                assertTrue("The fixture owns the pending state read", entered.await(5, TimeUnit.SECONDS))
            })
            withHost(state) { ui ->
                ui.onMain { ui.host.showClearCopies() }
                ui.awaitSheet()
                lateinit var sheet: NativeActionSheet
                lateinit var clear: NativeMaterialButtonView
                lateinit var progress: NativeDeterminateLinearProgress
                lateinit var busy: NativeCircularProgress
                ui.onMain {
                    sheet = ui.sheet()
                    clear = ui.action(R.string.clear_saved_copies_confirm)
                    progress = ui.usageProgress()
                    busy = ui.busyProgress()
                    assertFalse(state.reader.compoundSettingsReady)
                    assertTrue(ui.hasSettingsText("Checking storage…"))
                    assertFalse("An unobserved count cannot claim empty storage", ui.hasSettingsText("0 B · 0 copies"))
                    assertEquals("An unobserved usage has no numeric range on screen", View.GONE, progress.visibility)
                    assertFalse(clear.isEnabled)
                    assertFalse(clear.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    clear.performClick()
                    assertSame("A disabled retained callback does not dismiss confirmation", sheet, ui.sheet())
                    assertTrue(sheet.isShowing)
                }
                release.countDown()
                requireNotNull(blocker).get(5, TimeUnit.SECONDS)
                state.await { it.compoundSettingsReady && !it.storageBusy && it.copyUsageCount == 1 }
                ui.await("Readiness enables the existing confirmation") { ui.currentSheet() === sheet && clear.isEnabled }
                ui.onMain {
                    assertSame(progress, ui.usageProgress())
                    assertSame(busy, ui.busyProgress())
                    assertTrue(ui.hasSettingsText("${readerBytes(1024)} · 1 copy"))
                    assertEquals(View.VISIBLE, progress.visibility)
                    assertEquals((3 * progress.resources.displayMetrics.density).roundToInt(), progress.height)
                    val label = ui.usageProgressLabel(progress.id)
                    val labelNode = label.createAccessibilityNodeInfo()
                    try { assertEquals("Copy storage used, ${readerBytes(1024)} · 1 copy", labelNode.contentDescription) }
                    finally { labelNode.recycle() }
                    val info = requireNotNull(progress.createAccessibilityNodeInfo())
                    try {
                        val range = requireNotNull(info.rangeInfo)
                        assertEquals(0f, range.min, 0f)
                        assertEquals(1f, range.max, 0f)
                        assertEquals("A 1024-byte copy uses one quarter of the budget", .25f, range.current, 0f)
                    } finally { info.recycle() }
                }
                val busyEntered = CountDownLatch(1)
                val busyRelease = CountDownLatch(1)
                val busyBlocker = worker.submit { busyEntered.countDown(); busyRelease.await() }
                try {
                    assertTrue(busyEntered.await(5, TimeUnit.SECONDS))
                    ui.onMain { state.reader.refreshStorageUsage() }
                    ui.await("A real pending storage refresh disables the existing Clear action") {
                        state.reader.storageBusy && !clear.isEnabled && busy.visibility == View.VISIBLE &&
                            busy.width > 0 && busy.height > 0 && !busy.isLayoutRequested
                    }
                    ui.onMain {
                        assertSame(sheet, ui.sheet())
                        assertSame(progress, ui.usageProgress())
                        assertSame(busy, ui.busyProgress())
                        assertTrue(ui.hasSettingsText("Last checked: ${readerBytes(1024)} · 1 copy"))
                        assertEquals("A refresh cannot present its previous range as current", View.GONE, progress.visibility)
                        assertEquals((16 * busy.resources.displayMetrics.density).roundToInt(), busy.width)
                        assertEquals((16 * busy.resources.displayMetrics.density).roundToInt(), busy.height)
                        val info = busy.createAccessibilityNodeInfo()
                        try { assertNull("Indeterminate work must not claim a numeric range", info.rangeInfo) }
                        finally { info.recycle() }
                        clear.performClick()
                        assertSame("Busy confirmation remains owned and visible", sheet, ui.sheet())
                        assertTrue(sheet.isShowing)
                    }
                } finally {
                    busyRelease.countDown()
                    busyBlocker.get(5, TimeUnit.SECONDS)
                }
                state.await { !it.storageBusy && it.copyUsageCount == 1 }
                ui.await("Storage completion re-enables the same action") {
                    clear.isEnabled && busy.visibility == View.GONE && ui.currentSheet() === sheet &&
                        ui.hasSettingsText("${readerBytes(1024)} · 1 copy") && progress.visibility == View.VISIBLE
                }
                assertTrue(seed.copy.exists())
                ui.onMain { ui.action(R.string.clear_saved_copies_cancel).performClick() }
                ui.await("Cancel retires the ready confirmation") { ui.currentSheet() == null }
            }
        } finally {
            release.countDown()
            blocker?.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun failedStorageReadsDiscloseUnknownOrLastCheckedUsageAndRecover() {
        val cases = listOf(false to false, true to false, true to true)
        for ((observedBeforeFailure, coveredDuringFailure) in cases) ReaderPersistenceTest().Fixture().use { state ->
            val seed = seed(state)
            // The initial-read failure uses the same real saved values as the model's fallback.
            // Restoring the row therefore recovers measurement without a settings edit or injected status.
            val options = CopySettings()
            state.store.saveCopySettings(options)
            var missingRow = false
            try {
                if (!observedBeforeFailure) {
                    missingRow = true
                    replaceCopySettingsRow(state, null)
                }
                state.launch(width = 0)
                withHost(state) { ui ->
                    if (observedBeforeFailure) {
                        ui.awaitReady()
                        if (coveredDuringFailure) {
                            ui.onMain { assertTrue(ui.opener().performClick()) }
                            ui.awaitSheet()
                        }
                        state.stateBarrier()
                        missingRow = true
                        replaceCopySettingsRow(state, null)
                        ui.onMain { state.reader.refreshStorageUsage() }
                    }
                    val expectedUsage = if (observedBeforeFailure) "Last checked: ${readerBytes(1024)} · 1 copy"
                        else "Storage usage unavailable"
                    ui.await("A real failed settings read discloses whether usage was ever observed") {
                        state.reader.compoundSettingsReady && !state.reader.storageBusy &&
                            !state.reader.storageWarning.isNullOrBlank() && ui.hasSettingsText(expectedUsage) &&
                            ui.usageProgress().visibility == View.GONE && ui.busyProgress().visibility == View.GONE
                    }
                    lateinit var warning: NativeText
                    ui.onMain {
                        assertTrue("The underlying read failure remains visible",
                            ui.hasSettingsText(requireNotNull(state.reader.storageWarning)))
                        warning = ui.settingsText(requireNotNull(state.reader.storageWarning))
                        val info = warning.createAccessibilityNodeInfo()
                        try {
                            assertEquals("Async warnings are live only on the active Settings route",
                                if (coveredDuringFailure) View.ACCESSIBILITY_LIVE_REGION_NONE
                                    else View.ACCESSIBILITY_LIVE_REGION_POLITE,
                                info.liveRegion)
                        } finally { info.recycle() }
                        assertFalse("An unavailable measurement cannot claim empty storage", ui.hasSettingsText("0 B · 0 copies"))
                        assertEquals("Clear respects measurement availability and the active route",
                            observedBeforeFailure && !coveredDuringFailure, ui.opener().isEnabled)
                    }
                    assertTrue("A failed read does not remove its retained copy", seed.copy.exists())
                    assertEquals(seed.body, seed.original.readText())
                    if (coveredDuringFailure) {
                        var warningTextChanges = 0
                        val watcher = object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { warningTextChanges++ }
                            override fun afterTextChanged(s: android.text.Editable?) = Unit
                        }
                        try {
                            ui.onMain { warning.addTextChangedListener(watcher); ui.action(R.string.clear_saved_copies_cancel).performClick() }
                            ui.await("Returning to Settings restores the warning's live status") {
                                ui.currentSheet() == null &&
                                    warning.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE
                            }
                            ui.onMain {
                                assertSame("Route activation retains the warning view", warning,
                                    ui.settingsText(requireNotNull(state.reader.storageWarning)))
                                assertEquals("Rebinding the same warning does not reset its text", 0, warningTextChanges)
                            }
                        } finally { ui.onMain { warning.removeTextChangedListener(watcher) } }
                    }
                    replaceCopySettingsRow(state, options)
                    missingRow = false
                    assertEquals(options, state.store.copySettings())
                    ui.onMain { state.reader.refreshStorageUsage() }
                    ui.await("A successful retry restores current usage and its numeric meter") {
                        !state.reader.storageBusy && state.reader.storageWarning == null &&
                            state.reader.copyUsageBytes == 1024L && state.reader.copyUsageCount == 1 &&
                            ui.hasSettingsText("${readerBytes(1024)} · 1 copy") &&
                            ui.usageProgress().visibility == View.VISIBLE && ui.busyProgress().visibility == View.GONE &&
                            ui.opener().isEnabled
                    }
                    ui.onMain { assertEquals("Recovery hides the retained warning", View.GONE, warning.visibility) }
                    assertTrue(seed.copy.exists())
                    assertEquals(seed.body, seed.original.readText())
                    assertEquals(seed.position, state.store.get(seed.hash)?.state)
                    ui.onMain {
                        ui.host.dispose()
                        assertEquals("Disposal retires live status on the retained warning",
                            View.ACCESSIBILITY_LIVE_REGION_NONE, warning.accessibilityLiveRegion)
                    }
                }
            } finally {
                if (missingRow) replaceCopySettingsRow(state, options)
            }
        }
    }

    private fun replaceCopySettingsRow(state: ReaderPersistenceTest.Fixture, settings: CopySettings?) {
        SQLiteDatabase.openDatabase(state.context.getDatabasePath("documents.db").path, null,
            SQLiteDatabase.OPEN_READWRITE).use { database ->
            if (settings == null) database.execSQL("DELETE FROM settings WHERE id=1")
            else database.execSQL("INSERT OR REPLACE INTO settings(id,enabled,bytes,count,tree) VALUES(1,?,?,?,?)",
                arrayOf<Any?>(if (settings.enabled) 1 else 0, settings.maxBytes, settings.maxCount, settings.treeUri))
        }
    }

    private data class Seed(val hash: String, val copy: File, val original: File, val body: String, val position: DocumentState)

    private fun seed(state: ReaderPersistenceTest.Fixture): Seed {
        state.store.saveCopySettings(CopySettings(enabled = true, maxBytes = 4096, maxCount = 16))
        val start = "<FictionBook><body><section><p>"
        val end = "</p></section></body></FictionBook>"
        val body = start + "x".repeat(1024 - start.length - end.length) + end
        val original = File(state.context.root, "original.fb2").apply { writeText(body) }
        val retained = state.retained(body, original)
        val position = DocumentState(page = 7, pageFraction = .25f)
        assertTrue(state.store.saveState(retained.first, position))
        return Seed(retained.first, File(requireNotNull(retained.second.path)), original, body, position)
    }

    private fun withHost(state: ReaderPersistenceTest.Fixture, fontScale: Float? = null, action: (StorageUi) -> Unit) {
        launchReaderTestActivity().use { scenario ->
            var ui: StorageUi? = null
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val owner = HostOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
                    // Fixture-local sizing only; existing lifecycle/focus cases retain the Activity context.
                    val context = if (fontScale == null) activity else {
                        val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                            this.fontScale = fontScale
                            densityDpi = 160
                        })
                        object : ContextWrapper(activity) {
                            override fun getResources(): Resources = scaled.resources
                        }
                    }
                    lateinit var host: NativeReaderHost
                    lateinit var settings: NativeReaderSettings
                    host = NativeReaderHost(context, owner, state.reader, null, { false }, { name ->
                        check(name == "settings") { "Unexpected storage fixture route: $name" }
                        NativeReaderSettings(context, state.reader, null, {}, {}, {}, { host.showClearCopies() }, {})
                            .also { settings = it }
                    }, Bundle().apply { putStringArrayList("nativeReaderRoutes", arrayListOf("home", "settings")) },
                        {}, {}, { _, _ -> }, {})
                    activity.setContentView(host)
                    ui = StorageUi(scenario, state, owner, host) { settings }
                    host.start()
                }
                action(requireNotNull(ui))
            } finally {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    ui?.let {
                        try { it.host.dispose() }
                        finally { it.owner.registry.currentState = Lifecycle.State.DESTROYED }
                    }
                }
            }
        }
    }

    private class HostOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private inner class StorageUi(
        val scenario: ActivityScenario<ReaderTestActivity>,
        val state: ReaderPersistenceTest.Fixture,
        val owner: HostOwner,
        val host: NativeReaderHost,
        private val settings: () -> NativeReaderSettings,
    ) {
        private val dialogField = NativeReaderHost::class.java.getDeclaredField("clearDialog").apply { isAccessible = true }
        fun currentSheet() = dialogField.get(host) as? NativeActionSheet
        fun sheet() = requireNotNull(currentSheet())
        fun bodyNodes() = descendants(sheet().contentView)
        fun scrollOwner() = currentSheet()?.let { descendants(it.contentView).filterIsInstance<NativeVerticalViewport>().singleOrNull() }
        fun action(label: Int) = bodyNodes().filterIsInstance<NativeMaterialButtonView>()
            .single { it.label.getText() == host.context.getString(label) }
        fun opener() = descendants(settings().view).filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription == "Clear copies" }
        fun usageProgress() = descendants(settings().view).filterIsInstance<NativeDeterminateLinearProgress>().single()
        fun usageProgressFraction(): Float? = usageProgress().createAccessibilityNodeInfo()?.let { node ->
            try { node.rangeInfo?.current } finally { node.recycle() }
        }
        fun usageProgressLabel(id: Int) = descendants(settings().view).filterIsInstance<NativeText>().single { it.labelFor == id }
        fun busyProgress() = descendants(settings().view).filterIsInstance<NativeCircularProgress>().single { it.contentDescription == "Updating storage" }
        fun hasSettingsText(text: String) = descendants(settings().view).filterIsInstance<NativeText>().any {
            it.visibility == View.VISIBLE && it.text.toString() == text
        }
        fun settingsText(text: String) = descendants(settings().view).filterIsInstance<NativeText>().single {
            it.visibility == View.VISIBLE && it.text.toString() == text
        }
        fun <T> read(action: () -> T): T {
            var result: Result<T>? = null
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                currentSheet()?.window?.decorView?.display?.let {
                    assertEquals("The dialog remains on the fixture Activity display", activity.window.decorView.display.displayId, it.displayId)
                }
                result = runCatching(action)
            }
            return requireNotNull(result).getOrThrow()
        }
        fun onMain(action: () -> Unit) = read(action)
        fun awaitReady() = await("Settings exposes the ready Clear opener") {
            state.reader.compoundSettingsReady && !state.reader.storageBusy && opener().isEnabled &&
                opener().isAttachedToWindow && opener().width > 0 && !opener().isLayoutRequested
        }
        fun awaitSheet() = await("The shared storage sheet settles in its owned window") {
            val sheet = currentSheet()
            val scroll = scrollOwner()
            sheet?.isShowing == true && sheet.hasCurrentWindowFocus && fullyVisible(sheet.contentView) &&
                scroll != null && scroll.isAttachedToWindow && scroll.width > 0 && scroll.height > 0 &&
                !scroll.isLayoutRequested && scroll.getChildAt(0)?.isLayoutRequested == false
        }
        fun await(message: String, ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (read(ready)) return
                SystemClock.sleep(20)
            }
            fail(message)
        }
    }

    private fun stateWorker() = ReaderModel::class.java.getDeclaredField("StateWorker").let {
        it.isAccessible = true
        it.get(null) as ExecutorService
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun assertCompleteAction(button: NativeMaterialButtonView, container: ViewGroup) {
        val minimum = (48 * button.resources.displayMetrics.density).roundToInt()
        assertTrue(button.width >= minimum && button.height >= minimum)
        assertTrue(button.left >= container.paddingLeft && button.right <= container.width - container.paddingRight)
        assertTrue(button.top >= container.paddingTop && button.bottom <= container.height - container.paddingBottom)
        assertTrue(fullyVisible(button))
        val label = button.label
        val width = label.width - label.paddingLeft - label.paddingRight
        val height = label.height - label.paddingTop - label.paddingBottom
        assertTrue("The full action label fits its rendered paragraph", width > 0 && label.maxIntrinsicTextWidth() <= width)
        assertTrue(label.intrinsicTextHeight(width) <= height)
        assertTrue(fullyVisible(label))
    }

    private fun isDescendant(parent: View, child: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    private fun fullyVisible(view: View): Boolean {
        val visible = Rect()
        return view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(visible) &&
            visible.width() >= view.width - 1 && visible.height() >= view.height - 1
    }
}
