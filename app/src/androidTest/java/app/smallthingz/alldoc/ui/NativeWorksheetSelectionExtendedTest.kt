package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.Editable
import android.text.Selection
import android.text.Spannable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.components.NativeMaterialButtonView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentSession
import app.smallthingz.alldoc.engine.SheetCellRange
import app.smallthingz.alldoc.engine.SheetGeometry
import app.smallthingz.alldoc.engine.SheetInfo
import app.smallthingz.alldoc.engine.SheetViewport
import app.smallthingz.alldoc.engine.WorkbookInfo
import app.smallthingz.alldoc.sources.PreparedDocument
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeWorksheetSelectionExtendedTest {
    @Test fun retainedRetryCannotRestartRenderingAfterInputIsRevoked() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook().apply { failRaster.set(true) }
            val file = File(fixture.context.root, "failure-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { reader ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(reader, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                scenario.onActivity { activity ->
                    host = NativeWorksheetHost(activity)
                    activity.setContentView(host, ViewGroup.LayoutParams(-1, -1))
                    host.bind(fixture.reader, true)
                }
                fixture.await { it.sheetsError != null }
                val retry = onMainValue(scenario) {
                    host.bind(fixture.reader, true)
                    requireNotNull(button(host, "Retry"))
                }
                val attempts = session.rasterCalls.get()
                scenario.onActivity {
                    host.bind(fixture.reader, false)
                    retry.performClick()
                }
                SystemClock.sleep(200)
                assertEquals("A captured retry cannot restart a displaced worksheet", attempts, session.rasterCalls.get())
                scenario.onActivity {
                    host.bind(fixture.reader, true)
                    assertTrue("Retry remains available after resuming", requireNotNull(button(host, "Retry")).performClick())
                }
                fixture.await { it.sheetsError == null && it.sheetFrame != null }
                scenario.onActivity { host.dispose() }
            }
        }
    }

    @Test fun selectionActionsAndPartialTextCopyRespectInputOwnership() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            // Keep the ownership probe genuinely scrollable on a full-height phone pane.
            val session = Workbook(rows = 200)
            val file = File(fixture.context.root, "selection-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { reader ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(reader, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                val clipboard = instrumentation.targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val marker = "worksheet-selection-${UUID.randomUUID()}"
                var previous: ClipData? = null
                try {
                    scenario.onActivity { activity ->
                        previous = clipboard.primaryClip
                        assumeTrue("Cannot restore clipboard URI or intent grants", previous?.let { clip ->
                            (0 until clip.itemCount).all { clip.getItemAt(it).uri == null && clip.getItemAt(it).intent == null }
                        } != false)
                        clipboard.setPrimaryClip(ClipData.newPlainText("Worksheet test", marker))
                        host = NativeWorksheetHost(activity)
                        activity.setContentView(host, ViewGroup.LayoutParams(-1, -1))
                        host.bind(fixture.reader, true)
                    }
                    await { onMain(scenario) {
                        host.bind(fixture.reader, true)
                        host.worksheet.isShown && host.worksheet.bodySize.width > 0f && host.worksheet.bodySize.height > 0f
                    } }
                    scenario.onActivity { assertTrue(action(host, "Select first visible cell")()) }
                    val staleZoom = onMainValue(scenario) { action(host, "Zoom in") }
                    val staleScroll = onMainValue(scenario) {
                        val view = host.worksheet
                        val pose = view.currentPosition
                        val scale = worksheetScale(pose.zoom, view.resources.displayMetrics.density.toDouble())
                        val sheet = requireNotNull(fixture.reader.sheetGeometry).sheet
                        assertTrue("The mounted ownership fixture must extend below its visible body",
                            pose.y + view.bodySize.height / scale < sheet.height)
                        action(host, "Scroll down")
                    }
                    val staleClear = onMainValue(scenario) { action(host, "Clear cell selection") }
                    scenario.onActivity {
                        host.bind(fixture.reader, false)
                        assertFalse("Inactive worksheet rejects captured zoom", staleZoom())
                        assertFalse("Inactive worksheet rejects captured scroll", staleScroll())
                        assertFalse("Inactive worksheet rejects captured clear", staleClear())
                        assertTrue("Suspension preserves the selection", state(host).contains("selected A1"))
                        host.bind(fixture.reader, true)
                        assertTrue(host.worksheet.requestFocus())
                        assertTrue(key(host.worksheet, KeyEvent.ACTION_DOWN, 0))
                    }
                    await { session.calls.get() == 1 }
                    await { onMain(scenario) { button(host, "Copy")?.isEnabled == true } }
                    scenario.onActivity {
                        assertTrue(key(host.worksheet, KeyEvent.ACTION_DOWN, 1))
                        assertTrue(key(host.worksheet, KeyEvent.ACTION_DOWN, 2))
                        assertTrue(key(host.worksheet, KeyEvent.ACTION_UP, 0))
                    }
                    assertEquals("A held copy chord starts one extraction", 1, session.calls.get())

                    session.failNext.set(true)
                    scenario.onActivity { assertTrue(requireNotNull(button(host, "Copy")).performClick()) }
                    await { onMain(scenario) { button(host, "Retry copy") != null } }
                    assertTrue("A failed copy keeps its selection", onMain(scenario) { state(host).contains("selected A1") })
                    scenario.onActivity { assertTrue(requireNotNull(button(host, "Retry copy")).performClick()) }
                    await { session.calls.get() >= 3 && onMain(scenario) { button(host, "Copy")?.isEnabled == true } }

                    scenario.onActivity { assertTrue(requireNotNull(button(host, "Select text")).performClick()) }
                    await { onMain(scenario) { selectedText(host)?.isShown == true } }
                    val field = onMainValue(scenario) { requireNotNull(selectedText(host)) }
                    val changes = CellTextChanges()
                    scenario.onActivity {
                        assertFalse("Toolbar Copy is unavailable while native text selection owns copying",
                            requireNotNull(button(host, "Copy")).isEnabled)
                        assertSelectedTextSemantics(field, "A \"quoted\" text")
                        // Opening text does not make the still-visible grid unfocusable.
                        // Exercise the mounted key dispatcher, not a selection helper.
                        assertTrue(host.worksheet.requestFocus())
                        assertTrue(host.worksheet.hasFocus())
                        val openText = field.text
                        val openSelection = state(host)
                        val openPose = host.worksheet.currentPosition
                        val extractionCount = session.calls.get()
                        for (modifier in listOf(0, KeyEvent.META_SHIFT_ON)) {
                            for (code in listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT,
                                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT)) {
                                assertFalse("Open cell text owns range navigation: $code/$modifier",
                                    worksheetChord(host.worksheet, code, modifier))
                                assertTrue("An arrow must not dismiss extracted text", field.isShown)
                                assertSame("An arrow must not replace the text buffer", openText, field.text)
                                assertEquals(openSelection, state(host))
                                assertEquals(openPose, host.worksheet.currentPosition)
                                assertEquals(extractionCount, session.calls.get())
                            }
                        }
                        field.addTextChangedListener(changes)
                        assertTrue(field.requestFocus())
                        val span = field.text as Spannable
                        val begin = field.text.toString().indexOf("quoted")
                        assertTrue(begin >= 0)
                        Selection.setSelection(span, begin, begin + "quoted".length)
                        repeat(8) { host.bind(fixture.reader, true) }
                        assertTrue("Equal open-text binds must not rewrite the selectable buffer", changes.values.isEmpty())
                        assertSame(span, field.text)
                        assertEquals(begin, Selection.getSelectionStart(field.text))
                        assertEquals(begin + "quoted".length, Selection.getSelectionEnd(field.text))
                        val savedState = android.util.SparseArray<android.os.Parcelable>()
                        host.saveHierarchyState(savedState)
                        assertTrue("Extracted text stays outside hierarchy restoration",
                            savedState.indexOfKey(R.id.worksheet_selected_text) < 0)
                        assertTrue(field.onTextContextMenuItem(android.R.id.copy))
                    }
                    await { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "quoted" }
                    scenario.onActivity {
                        assertTrue(requireNotNull(button(host, "Close text")).performClick())
                        assertFalse("Closing text hides the extracted field", field.isShown)
                        assertEquals("Closing must erase the nonempty buffer", listOf(""), changes.values)
                        assertFalse("Closing must retire text focus", field.hasFocus())
                        changes.values.clear()
                        repeat(8) { host.bind(fixture.reader, true) }
                        assertTrue("Repeated closed binds must not rewrite empty text", changes.values.isEmpty())
                        assertTrue("Closing text restores whole-cell Copy",
                            requireNotNull(button(host, "Copy")).isEnabled)
                        assertTrue(host.worksheet.requestFocus())
                        assertTrue("Closing text readmits ordinary cell navigation",
                            worksheetChord(host.worksheet, KeyEvent.KEYCODE_DPAD_DOWN))
                        assertTrue(state(host).contains("selected A2"))
                        assertTrue(worksheetChord(host.worksheet, KeyEvent.KEYCODE_DPAD_UP))
                        assertTrue(state(host).contains("selected A1"))
                        session.cellTsv = "\n"
                        assertTrue(requireNotNull(button(host, "Select text")).performClick())
                    }
                    await { onMain(scenario) { selectedText(host)?.isShown == true } }
                    scenario.onActivity {
                        assertSelectedTextSemantics(field, "")
                        assertEquals("Even an empty result must be freshly published", listOf(""), changes.values)
                        changes.values.clear()
                        repeat(8) { host.bind(fixture.reader, true) }
                        assertTrue(changes.values.isEmpty())
                        assertTrue(requireNotNull(button(host, "Close text")).performClick())
                        assertFalse(field.hasFocus())
                        assertTrue("Closing an already empty result needs no text assignment", changes.values.isEmpty())
                        session.cellTsv = Workbook.tsv
                        assertTrue(requireNotNull(button(host, "Select text")).performClick())
                    }
                    await { onMain(scenario) { selectedText(host)?.isShown == true } }
                    scenario.onActivity {
                        assertSelectedTextSemantics(field, "A \"quoted\" text")
                        assertEquals(listOf("A \"quoted\" text"), changes.values)
                        changes.values.clear()
                        clipboard.setPrimaryClip(ClipData.newPlainText("Worksheet test", marker))
                        host.bind(fixture.reader, false)
                        assertSame(field, selectedText(host))
                        assertFalse("Suspension hides extracted text", field.isShown)
                        assertFalse(field.hasFocus())
                        assertSelectedTextSemantics(field, "")
                        assertEquals(listOf(""), changes.values)
                        changes.values.clear()
                        repeat(8) { host.bind(fixture.reader, false) }
                        assertTrue("Repeated inactive binds keep retired text empty", changes.values.isEmpty())
                        field.onTextContextMenuItem(android.R.id.copy)
                        assertEquals("Displaced text controls cannot copy", marker, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                        host.bind(fixture.reader, true)
                        assertSame(field, selectedText(host))
                        assertFalse("Readmission does not restore retired text", field.isShown)
                        assertSelectedTextSemantics(field, "")
                        assertTrue(changes.values.isEmpty())
                    }
                    session.hold = CountDownLatch(1)
                    scenario.onActivity { assertTrue(requireNotNull(button(host, "Select text")).performClick()) }
                    assertTrue("Cell text extraction entered", session.entered.await(5, TimeUnit.SECONDS))
                    scenario.onActivity { host.bind(fixture.reader, false) }
                    session.hold?.countDown()
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertNull("Closed host cannot publish pending text", selectedText(host)?.takeIf { it.isShown })
                        assertSelectedTextSemantics(field, "")
                        assertTrue("A cancelled extraction must not publish text", changes.values.isEmpty())
                        field.removeTextChangedListener(changes)
                        host.dispose()
                    }
                } finally {
                    session.hold?.countDown()
                    scenario.onActivity {
                        val current = clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
                        if (current == marker || current == "quoted" || current == Workbook.tsv)
                            previous?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    }
                }
            }
        }
    }

    @Test fun keyboardZoomRejectsAltAndMetaButKeepsCtrlAndShiftPlus() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            val session = Workbook(rows = 200)
            val file = File(fixture.context.root, "keyboard-${UUID.randomUUID()}.xlsx").apply { writeText("fixture") }
            val uri = Uri.fromFile(file)
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            val opener: suspend (CopySettings?, CancellationSignal) -> PreparedDocument = { _, signal ->
                signal.throwIfCanceled()
                PreparedDocument(hash, file.length(), file.name, session.info.mimeType, session, uri, null)
            }
            fixture.act { reader ->
                ReaderModel::class.java.declaredMethods.single { it.name == "openDocument" }.apply { isAccessible = true }
                    .invoke(reader, uri, null, opener)
            }
            fixture.await { !it.loading && it.sheetMode && it.sheetGeometry != null }
            launchReaderTestActivity().use { scenario ->
                lateinit var host: NativeWorksheetHost
                scenario.onActivity { activity ->
                    host = NativeWorksheetHost(activity)
                    activity.setContentView(host, ViewGroup.LayoutParams(-1, -1))
                    host.bind(fixture.reader, true)
                }
                try {
                    await { onMain(scenario) {
                        host.bind(fixture.reader, true)
                        host.worksheet.isShown && host.worksheet.bodySize.width > 0f && host.worksheet.bodySize.height > 0f
                    } }
                    scenario.onActivity {
                        assertTrue(host.worksheet.requestFocus())
                        val before = host.worksheet.currentPosition
                        val modifiers = listOf(0, KeyEvent.META_ALT_ON, KeyEvent.META_META_ON,
                            KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON,
                            KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON,
                            KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON)
                        for (modifier in modifiers) {
                            for (code in listOf(KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_MINUS)) {
                                assertFalse("Unselected zoom chord must not start an animation: $code/$modifier",
                                    worksheetChord(host.worksheet, code, modifier))
                                assertEquals(before, host.worksheet.currentPosition)
                            }
                        }
                        assertTrue(worksheetChord(host.worksheet, KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON))
                    }
                    await { onMain(scenario) { kotlin.math.abs(host.worksheet.currentPosition.zoom - 1.5f) < .01f } }
                    scenario.onActivity {
                        assertTrue("Shift remains allowed for keyboards that produce plus with it",
                            worksheetChord(host.worksheet, KeyEvent.KEYCODE_PLUS, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON))
                    }
                    await { onMain(scenario) { kotlin.math.abs(host.worksheet.currentPosition.zoom - 2.25f) < .03f } }
                    scenario.onActivity {
                        assertTrue(worksheetChord(host.worksheet, KeyEvent.KEYCODE_MINUS, KeyEvent.META_CTRL_ON))
                    }
                    await { onMain(scenario) { kotlin.math.abs(host.worksheet.currentPosition.zoom - 1.5f) < .03f } }
                    scenario.onActivity {
                        host.bind(fixture.reader, false)
                        assertFalse("Inactive owner cannot use otherwise admitted zoom chord",
                            worksheetChord(host.worksheet, KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON))
                    }
                } finally { scenario.onActivity { host.dispose() } }
            }
        }
    }

    private fun worksheetChord(view: View, code: Int, modifiers: Int = 0): Boolean {
        val time = SystemClock.uptimeMillis()
        val consumed = view.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0, modifiers))
        view.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, code, 0, modifiers))
        return consumed
    }

    private class CellTextChanges : TextWatcher {
        val values = mutableListOf<String>()
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { values += s.toString() }
        override fun afterTextChanged(s: Editable?) = Unit
    }

    private fun key(view: View, action: Int, repeat: Int): Boolean {
        val time = SystemClock.uptimeMillis()
        return view.dispatchKeyEvent(KeyEvent(time, time, action, KeyEvent.KEYCODE_C, repeat, KeyEvent.META_CTRL_ON))
    }
    private fun action(host: NativeWorksheetHost, label: String): () -> Boolean {
        val info = host.worksheet.createAccessibilityNodeInfo()
        val id = requireNotNull(info.actionList.firstOrNull { it.label?.toString() == label }) { "Missing action $label" }.id
        info.recycle()
        return { host.worksheet.performAccessibilityAction(id, null) }
    }
    private fun state(host: NativeWorksheetHost): String {
        val info = host.worksheet.createAccessibilityNodeInfo()
        val result = if (android.os.Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text
        info.recycle(); return result?.toString().orEmpty()
    }
    private fun button(view: View, label: String): NativeMaterialButtonView? = descendants(view).filterIsInstance<NativeMaterialButtonView>()
        .firstOrNull { it.isShown && it.label.getText() == label }
    private fun selectedText(view: View): TextView? = view.findViewById(R.id.worksheet_selected_text)
    private fun assertSelectedTextSemantics(view: TextView, expected: String) {
        val info = view.createAccessibilityNodeInfo()
        try {
            assertEquals("Accessibility exposes the current extracted text", expected, info.text?.toString().orEmpty())
            assertNull("A generic label must not override the extracted text", info.contentDescription)
        } finally { info.recycle() }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    private fun <T> onMainValue(scenario: ActivityScenario<ReaderTestActivity>, block: () -> T): T {
        var result: T? = null
        scenario.onActivity { result = block() }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private fun onMain(scenario: ActivityScenario<ReaderTestActivity>, block: () -> Boolean) = onMainValue(scenario, block)
    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) { if (ready()) return; SystemClock.sleep(25) }
        fail("Worksheet selection did not settle")
    }
    private class Workbook(rows: Int = 20) : DocumentSession {
        companion object { const val tsv = "\"A \"\"quoted\"\" text\"\n" }
        override val info = DocumentInfo("Workbook", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xlsx", 0, true, "STRUCTURED", supportsSheets = true)
        private val sheet = SheetInfo(0, "Sheet 1", rows, 10, rows, 10, 1200.0, rows * 28.0)
        val calls = AtomicInteger()
        val failNext = AtomicBoolean()
        val failRaster = AtomicBoolean()
        val rasterCalls = AtomicInteger()
        val entered = CountDownLatch(1)
        @Volatile var hold: CountDownLatch? = null
        @Volatile var cellTsv = tsv
        override fun workbook(signal: CancellationSignal) = WorkbookInfo(listOf(sheet), 0)
        override fun sheetGeometry(index: Int, signal: CancellationSignal) = SheetGeometry(sheet)
        override fun renderSheet(viewport: SheetViewport, settings: ThemeSettings, signal: CancellationSignal): Bitmap {
            signal.throwIfCanceled()
            if (settings.mode != ReadingMode.ORIGINAL) {
                rasterCalls.incrementAndGet()
                if (failRaster.getAndSet(false)) throw java.io.IOException("Fixture raster failure")
            }
            return Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        }
        override fun sheetText(range: SheetCellRange, signal: CancellationSignal): String {
            calls.incrementAndGet()
            hold?.let { latch -> entered.countDown(); while (!latch.await(10, TimeUnit.MILLISECONDS)) signal.throwIfCanceled() }
            signal.throwIfCanceled()
            if (failNext.getAndSet(false)) throw java.io.IOException("Fixture copy failure")
            return cellTsv
        }
        override fun text(signal: CancellationSignal) = "Cell"
        override fun json(signal: CancellationSignal) = "{}"
        override fun renderPage(index: Int, width: Int, settings: ThemeSettings, signal: CancellationSignal): Bitmap =
            error("Worksheets do not require pages")
        override fun close() = Unit
    }
}
