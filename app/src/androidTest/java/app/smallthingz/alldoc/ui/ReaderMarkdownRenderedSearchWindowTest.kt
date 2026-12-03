package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real file/session/model/app; code-row touch dispatch, not a synthetic renderer or scrollTo oracle. */
@RunWith(AndroidJUnit4::class)
class ReaderMarkdownRenderedSearchWindowTest {
    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun foundCodeTokenSurvivesTouchPanAndCopiesExactSourceRange() {
        checkFixtureAdmission()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val output = File(instrumentation.targetContext.cacheDir, "markdown-rendered-search-$nonce")
        check(output.mkdir()) { "Fresh evidence namespace required" }
        val captures = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("selector", "app.smallthingz.alldoc.ui.ReaderMarkdownRenderedSearchWindowTest#foundCodeTokenSurvivesTouchPanAndCopiesExactSourceRange")
            .put("status", "incomplete_or_failed").put("captures", captures)
            .put("expectedCopy", EXPECTED).put("expectedPlainText", CODE)
            .put("inputScope", "Find control action and editor setText; owned-tree MotionEvent pan; node range selection and Copy")
            .put("zoomReopenTablePhysicalKeyboardOrPerformanceQualified", false)
        val deadline = SystemClock.uptimeMillis() + 40_000
        var failure: Throwable? = null
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "rendered-search.md").apply { writeText(SOURCE) }
                val original = source.readBytes()
                val sourceHash = sha(original)
                report.put("sourceBeforeSha256", sourceHash).put("sourceBytes", original.size)
                fixture.launch(width = 0)
                val model = fixture.reader
                var sourceFailure: Throwable? = null
                try {
                    launchReaderTestActivity().use { scenario ->
                        var app: NativeReaderApp? = null
                        lateinit var decor: View
                        lateinit var list: NativeReaderTextView
                        lateinit var row: TextView
                        lateinit var scroller: HorizontalScrollView
                        var epoch = -1L
                        lateinit var richDocument: MarkdownDocument
                        var textFindOpened = false
                        var mountedFailure: Throwable? = null
                        fun owner(activity: ReaderTestActivity) {
                            activity.verifyTestDisplay()
                            check(activity.window.decorView === decor && decor.isAttachedToWindow && decor.hasWindowFocus())
                            assertNull(model.error)
                            assertEquals(sourceHash, model.documentHash)
                            assertEquals(epoch, model.documentId)
                            report.put("lastOwnerState", JSONObject()
                                .put("phase", if (textFindOpened) "text-find" else "before-find")
                                .put("expectedTextMode", textFindOpened)
                                .put("sameRichModel", model.markdown === richDocument)
                                .put("readerVisible", model.readerVisible).put("loading", model.loading)
                                .put("textLoading", model.textLoading).put("textMode", model.textMode)
                                .put("windowFocused", decor.hasWindowFocus())
                                .put("documentId", model.documentId).put("documentHash", model.documentHash)
                                .put("richMarkdownPresent", model.markdown != null)
                                .put("markdownPlainTextMatches", model.markdown?.plainText == CODE)
                                .put("bodyTextMatches", model.text == CODE))
                            assertTrue("Owned reader must remain visible", model.readerVisible)
                            assertFalse("Document loading must have completed", model.loading)
                            assertFalse("Text loading must have completed", model.textLoading)
                            // Find temporarily enables textMode without replacing ordinary rich Markdown.
                            // This phase is advanced only by the real Find action, never by model readback.
                            assertEquals("Text mode must match the actual Find phase", textFindOpened, model.textMode)
                            assertSame("Find must retain the identical rich Markdown model", richDocument, model.markdown)
                            assertEquals(MarkdownKind.CODE, richDocument.blocks.single().kind)
                            assertEquals(CODE, model.markdown?.plainText)
                            assertEquals(CODE, model.text)
                            assertEquals(1f, model.textPosition.zoom, 0f)
                            assertNull(model.bitmap)
                            assertTrue(model.pageImages.isEmpty())
                        }
                        fun stamp(activity: ReaderTestActivity, requireSelectionPaint: Boolean = false): Frame? {
                            owner(activity)
                            // Find legitimately rebinds RecyclerView rows; observe the current real row,
                            // never a retired holder or a replacement renderer supplied by the test.
                            val currentList = nativeTestViews(requireNotNull(app).view)
                                .filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown } ?: return null
                            val currentRow = nativeTestViews(currentList).filterIsInstance<TextView>()
                                .singleOrNull { it.isShown && it.text.toString() == CODE && it.layout != null } ?: return null
                            val currentScroll = currentRow.parent as? HorizontalScrollView ?: return null
                            list = currentList; row = currentRow; scroller = currentScroll
                            if (list.isComputingLayout || list.hasPendingAdapterUpdates()) return null
                            if (decor.isLayoutRequested || list.isLayoutRequested || row.isLayoutRequested ||
                                scroller.isLayoutRequested || !row.isShown || !scroller.isShown) return null
                            if (row.layout == null || scroller.getChildAt(0).width <= scroller.width) return null
                            assertEquals(CODE, row.text.toString())
                            assertEquals(PREFIX.length, list.selectedSearchOffset())
                            val marker = tokenBounds(row)
                            val visible = visibleInWindow(scroller) ?: return null
                            val reading = boundsInWindow(list).apply {
                                left += list.paddingLeft; right -= list.paddingRight
                                top += list.paddingTop; bottom -= list.paddingBottom
                            }
                            if (!visible.intersect(reading) || !visible.contains(marker)) return null
                            val paintedSelection = selectionPaint(row)
                            if (requireSelectionPaint && (!list.hasActiveSelection(epoch) ||
                                paintedSelection != listOf(SelectionPaint(SELECTION_SPAN_CLASS, PREFIX.length,
                                    PREFIX.length + EXPECTED.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE, 0x663f74d8)))) return null
                            return Frame(boundsInWindow(decor), epoch, sourceHash, scroller.scrollX,
                                marker, visible, row.text.toString(), list.selectedSearchOffset(),
                                list.hasActiveSelection(epoch), model.textPosition.zoom, paintedSelection)
                        }
                        fun capture(phase: String, requireSelectionPaint: Boolean = false): Frame {
                            val shot = copyOwnedSettledReaderWindow(scenario, decor, phase, Frame::window,
                                minOf(deadline, SystemClock.uptimeMillis() + 3_000)) {
                                stamp(it, requireSelectionPaint)
                            }
                            try {
                                val file = File(output, "$phase.png")
                                check(file.createNewFile())
                                file.outputStream().use { check(shot.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                captures.put(JSONObject().put("phase", phase).put("png", file.name)
                                    .put("sha256", sha(file.readBytes())).put("bytes", file.length())
                                    .put("width", shot.bitmap.width).put("height", shot.bitmap.height)
                                    .put("window", shot.frame.window.toShortString())
                                    .put("marker", shot.frame.marker.toShortString())
                                    .put("visibleCode", shot.frame.visible.toShortString())
                                    .put("scrollX", shot.frame.x).put("selectedSearchOffset", shot.frame.searchOffset)
                                    .put("hasSelection", shot.frame.selected).put("displayText", shot.frame.displayText)
                                    .put("selectionPaintRequired", requireSelectionPaint)
                                    .put("selectionPaint", JSONArray(shot.frame.selectionPaint.map { it.json() }))
                                    .put("documentHash", shot.frame.hash).put("documentEpoch", shot.frame.epoch))
                                return shot.frame
                            } finally { shot.bitmap.recycle() }
                        }
                        try {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay()
                                decor = activity.window.decorView
                                app = NativeReaderApp(activity, model, null, onOpen = {}, onExport = { _, _ -> },
                                    onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                                    onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                                activity.setContentView(requireNotNull(app).view)
                                requireNotNull(app).start()
                                model.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                                model.open(Uri.fromFile(source))
                            }
                            await(scenario, deadline, "real Markdown code row") { activity ->
                                activity.verifyTestDisplay(); assertNull(model.error)
                                if (model.loading || model.textLoading || model.markdown == null) return@await false
                                val root = requireNotNull(app).view
                                val found = nativeTestViews(root).filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown }
                                    ?: return@await false
                                val text = nativeTestViews(found).filterIsInstance<TextView>()
                                    .singleOrNull { it.isShown && it.text.toString() == CODE && it.layout != null }
                                    ?: return@await false
                                val horizontal = text.parent as? HorizontalScrollView ?: return@await false
                                if (horizontal.isLayoutRequested || horizontal.width <= 0 || text.width <= horizontal.width) return@await false
                                list = found; row = text; scroller = horizontal; epoch = model.documentId
                                richDocument = requireNotNull(model.markdown)
                                owner(activity)
                                assertEquals(MarkdownKind.CODE, requireNotNull(model.markdown).blocks.single().kind)
                                assertEquals("md", requireNotNull(model.info).format)
                                true
                            }
                            await(scenario, deadline, "Find control") { activity ->
                                owner(activity)
                                val find = nativeTestViews(requireNotNull(app).view).firstOrNull {
                                    it.isShown && it.isEnabled && it.contentDescription?.toString() == "Find"
                                } ?: return@await false
                                if (!find.performClick()) return@await false
                                textFindOpened = true
                                owner(activity)
                                true
                            }
                            await(scenario, deadline, "Find editor") { activity ->
                                owner(activity)
                                val editor = nativeTestViews(requireNotNull(app).view).filterIsInstance<EditText>()
                                    .singleOrNull { it.isShown && it.contentDescription?.toString() == "Find in text" }
                                    ?: return@await false
                                editor.setText(EXPECTED)
                                true
                            }
                            await(scenario, deadline, "source-bound visible search token") { activity ->
                                owner(activity)
                                if (list.selectedSearchOffset() != PREFIX.length) return@await false
                                stamp(activity) != null && scroller.scrollX > 0
                            }
                            val initial = capture("search-ready")
                            val pan = drag(scenario, list, scroller, deadline, -.20f) { owner(it) }
                            report.put("forwardGesture", pan)
                            await(scenario, deadline, "touch pan moved code with the same search match") { activity ->
                                stamp(activity)?.let { it.x > initial.x + 8 } == true
                            }
                            val panned = capture("search-panned")
                            assertTrue(panned.marker.left < initial.marker.left)
                            report.put("reverseGesture", drag(scenario, list, scroller, deadline, .10f) { owner(it) })
                            await(scenario, deadline, "reverse touch pan, same fully visible token") { activity ->
                                stamp(activity)?.let { it.x < panned.x - 8 && it.x > initial.x } == true
                            }
                            await(scenario, deadline, "real row selection action") { activity ->
                                owner(activity)
                                val node = row.createAccessibilityNodeInfo()
                                val ready = try { node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION } }
                                    finally { node.recycle() }
                                if (!ready) return@await false
                                row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, PREFIX.length)
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, PREFIX.length + EXPECTED.length)
                                })
                            }
                            await(scenario, deadline, "painted selected range") { activity ->
                                stamp(activity, requireSelectionPaint = true) != null
                            }
                            capture("reverse-selected-before-copy", requireSelectionPaint = true)
                            scenario.onActivity { activity ->
                                owner(activity)
                                check(SystemClock.uptimeMillis() < deadline)
                                copyWithCustody(activity, decor, row)
                                owner(activity)
                            }
                            report.put("copyExact", true).put("clipboardRestored", true)
                            check(captures.length() == 3)
                        } catch (problem: Throwable) {
                            mountedFailure = problem; throw problem
                        } finally {
                            try { scenario.onActivity { app?.dispose() } }
                            catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                        }
                    }
                } catch (problem: Throwable) {
                    sourceFailure = problem; throw problem
                } finally {
                    try {
                        val after = source.readBytes()
                        report.put("sourceAfterSha256", sha(after))
                        assertTrue("Owned Markdown source changed", original.contentEquals(after))
                    } catch (cleanup: Throwable) { sourceFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            report.put("status", "PASS_NATIVE_ASSERTIONS_PENDING_INDEPENDENT_PIXEL_REVIEW")
        } catch (problem: Throwable) {
            failure = problem
            report.put("failure", "${problem.javaClass.name}: ${problem.message}")
                .put("failureStack", problem.stackTraceToString())
            throw problem
        } finally {
            try {
                val destination = File(output, "report.json")
                check(destination.createNewFile())
                destination.writeText(report.toString(2))
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    /** Projected display offsets must map back to the authored cell, not padding or isolates. */
    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun foundTableCellSurvivesTouchPanAndCopiesCanonicalRange() {
        checkFixtureAdmission()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val output = File(instrumentation.targetContext.cacheDir, "markdown-rendered-table-$nonce")
        check(output.mkdir()) { "Fresh evidence namespace required" }
        val captures = JSONArray()
        val report = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("selector", "app.smallthingz.alldoc.ui.ReaderMarkdownRenderedSearchWindowTest#foundTableCellSurvivesTouchPanAndCopiesCanonicalRange")
            .put("status", "incomplete_or_failed").put("captures", captures)
            .put("expectedCopy", EXPECTED).put("expectedCanonicalText", TABLE_PLAIN)
            .put("expectedSourceStart", TABLE_CELL_START).put("expectedSourceEnd", TABLE_CELL_START + EXPECTED.length)
            .put("inputScope", "Find action/setText; owned-tree table MotionEvent pan; node display-range selection and Copy")
            .put("zoomReopenPhysicalKeyboardOrPerformanceQualified", false)
        val deadline = SystemClock.uptimeMillis() + 40_000
        var failure: Throwable? = null
        try {
            ReaderPersistenceTest().Fixture().use { fixture ->
                val source = File(fixture.context.root, "rendered-table.md").apply { writeText(TABLE_SOURCE) }
                val original = source.readBytes()
                val sourceHash = sha(original)
                report.put("sourceBeforeSha256", sourceHash).put("sourceBytes", original.size)
                fixture.launch(width = 0)
                val model = fixture.reader
                var sourceFailure: Throwable? = null
                try {
                    launchReaderTestActivity().use { scenario ->
                        var app: NativeReaderApp? = null
                        lateinit var decor: View
                        lateinit var list: NativeReaderTextView
                        lateinit var row: TextView
                        lateinit var scroller: HorizontalScrollView
                        lateinit var richDocument: MarkdownDocument
                        var epoch = -1L
                        var textFindOpened = false
                        var mountedFailure: Throwable? = null
                        fun owner(activity: ReaderTestActivity) {
                            activity.verifyTestDisplay()
                            check(activity.window.decorView === decor && decor.isAttachedToWindow && decor.hasWindowFocus())
                            report.put("lastOwnerState", JSONObject().put("expectedTextMode", textFindOpened)
                                .put("textMode", model.textMode).put("loading", model.loading)
                                .put("textLoading", model.textLoading).put("readerVisible", model.readerVisible)
                                .put("sameRichModel", model.markdown === richDocument).put("windowFocused", decor.hasWindowFocus()))
                            assertNull(model.error)
                            assertEquals(sourceHash, model.documentHash)
                            assertEquals(epoch, model.documentId)
                            assertTrue("Owned reader must remain visible", model.readerVisible)
                            assertFalse("Document loading must have completed", model.loading)
                            assertFalse("Text loading must have completed", model.textLoading)
                            assertEquals("Mode follows the real Find action, not observed flags", textFindOpened, model.textMode)
                            assertSame(richDocument, model.markdown)
                            assertEquals(TABLE_PLAIN, richDocument.plainText)
                            assertEquals(TABLE_PLAIN, model.text)
                            assertEquals("md", requireNotNull(model.info).format)
                            val block = richDocument.blocks.single()
                            assertEquals(MarkdownKind.TABLE, block.kind)
                            assertEquals(0, block.start)
                            assertEquals(6, block.tableCells.size)
                            val cell = block.tableCells.single { it.row == 1 && it.column == 1 }
                            assertFalse(cell.header)
                            assertEquals(TABLE_CELL_START, cell.start)
                            assertEquals(TABLE_CELL_START + EXPECTED.length, cell.end)
                            assertEquals(EXPECTED, TABLE_PLAIN.substring(cell.start, cell.end))
                            assertEquals(1f, model.textPosition.zoom, 0f)
                            assertNull(model.bitmap)
                            assertTrue(model.pageImages.isEmpty())
                        }
                        fun stamp(activity: ReaderTestActivity, selected: Boolean = false): TableFrame? {
                            owner(activity)
                            val currentList = nativeTestViews(requireNotNull(app).view)
                                .filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown } ?: return null
                            val currentRow = nativeTestViews(currentList).filterIsInstance<TextView>()
                                .singleOrNull { it.isShown && it.layout != null && it.text.toString().contains(EXPECTED) } ?: return null
                            val currentScroll = currentRow.parent as? HorizontalScrollView ?: return null
                            list = currentList; row = currentRow; scroller = currentScroll
                            if (list.isComputingLayout || list.hasPendingAdapterUpdates() || decor.isLayoutRequested ||
                                list.isLayoutRequested || row.isLayoutRequested || scroller.isLayoutRequested || !scroller.isShown) return null
                            if (scroller.width <= 0 || scroller.getChildAt(0).width <= scroller.width) return null
                            val display = row.text.toString()
                            // The authored fixture is ASCII: ONLY these source-pinned generated controls may disappear.
                            // Do not call the production projector to manufacture the expected display/source mapping.
                            if (display.filterNot { it == '\u2068' || it == '\u2069' || it == '\ufffc' } != TABLE_PLAIN) return null
                            val first = display.indexOf(EXPECTED)
                            if (first <= 0 || first != display.lastIndexOf(EXPECTED)) return null
                            val end = first + EXPECTED.length
                            if (end >= display.length || display[first - 1] != '\u2068' || display[end] != '\u2069') return null
                            if (first == TABLE_CELL_START) return null // Identity mapping would make this regression vacuous.
                            val styled = row.text as? Spanned ?: return null
                            if (styled.getSpans(0, styled.length, android.text.style.ReplacementSpan::class.java).isEmpty()) return null
                            assertNull("Plain-text table fallback is not projected table qualification", row.error)
                            val search = list.selectedSearchOffset()
                            if (textFindOpened && search != TABLE_CELL_START) return null
                            if (!textFindOpened && search != null) return null
                            val layout = requireNotNull(row.layout)
                            val line = layout.getLineForOffset(first)
                            if (line != layout.getLineForOffset(end - 1)) return null
                            val at = IntArray(2).also(row::getLocationInWindow)
                            val x = at[0] + row.totalPaddingLeft - row.scrollX
                            val y = at[1] + row.totalPaddingTop - row.scrollY
                            val cellBounds = Rect(kotlin.math.floor(x + layout.getPrimaryHorizontal(first)).toInt(),
                                y + layout.getLineTop(line), kotlin.math.ceil(x + layout.getPrimaryHorizontal(end)).toInt(),
                                y + layout.getLineBottom(line))
                            val visible = visibleInWindow(scroller) ?: return null
                            val reading = boundsInWindow(list).apply {
                                left += list.paddingLeft; right -= list.paddingRight
                                top += list.paddingTop; bottom -= list.paddingBottom
                            }
                            if (!visible.intersect(reading)) return null
                            if (textFindOpened && !visible.contains(cellBounds)) return null
                            val paint = selectionPaint(row)
                            val expectedPaint = if (selected) listOf(SelectionPaint(SELECTION_SPAN_CLASS,
                                first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE, 0x663f74d8)) else emptyList()
                            if (list.hasActiveSelection(epoch) != selected || paint != expectedPaint) return null
                            return TableFrame(boundsInWindow(decor), epoch, sourceHash, scroller.scrollX,
                                cellBounds, visible, display, first, end, search, selected, paint)
                        }
                        fun capture(phase: String, selected: Boolean = false): TableFrame {
                            val shot = copyOwnedSettledReaderWindow(scenario, decor, phase, TableFrame::window,
                                minOf(deadline, SystemClock.uptimeMillis() + 3_000)) { stamp(it, selected) }
                            try {
                                val file = File(output, "$phase.png")
                                check(file.createNewFile())
                                file.outputStream().use { check(shot.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                val frame = shot.frame
                                captures.put(JSONObject().put("phase", phase).put("png", file.name)
                                    .put("sha256", sha(file.readBytes())).put("bytes", file.length())
                                    .put("width", shot.bitmap.width).put("height", shot.bitmap.height)
                                    .put("window", frame.window.toShortString()).put("cellBounds", frame.cell.toShortString())
                                    .put("visibleTable", frame.visible.toShortString()).put("scrollX", frame.x)
                                    .put("displayText", frame.displayText).put("displayStart", frame.first).put("displayEnd", frame.end)
                                    .put("expectedSourceStart", TABLE_CELL_START).put("expectedSourceEnd", TABLE_CELL_START + EXPECTED.length)
                                    .put("selectedSearchOffset", frame.searchOffset).put("hasSelection", frame.selected)
                                    .put("selectionPaint", JSONArray(frame.selectionPaint.map { it.json() }))
                                    .put("documentHash", frame.hash).put("documentEpoch", frame.epoch))
                                return frame
                            } finally { shot.bitmap.recycle() }
                        }
                        try {
                            scenario.onActivity { activity ->
                                activity.verifyTestDisplay(); decor = activity.window.decorView
                                app = NativeReaderApp(activity, model, null, onOpen = {}, onExport = { _, _ -> },
                                    onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                                    onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                                activity.setContentView(requireNotNull(app).view); requireNotNull(app).start()
                                model.setAppearance(ThemeSettings(ReadingMode.ORIGINAL)); model.open(Uri.fromFile(source))
                            }
                            await(scenario, deadline, "real projected Markdown table") { activity ->
                                activity.verifyTestDisplay(); assertNull(model.error)
                                if (model.loading || model.textLoading || model.markdown == null) return@await false
                                epoch = model.documentId; richDocument = requireNotNull(model.markdown)
                                stamp(activity) != null
                            }
                            await(scenario, deadline, "table Find control") { activity ->
                                owner(activity)
                                val find = nativeTestViews(requireNotNull(app).view).firstOrNull {
                                    it.isShown && it.isEnabled && it.contentDescription?.toString() == "Find"
                                } ?: return@await false
                                if (!find.performClick()) return@await false
                                textFindOpened = true; owner(activity); true
                            }
                            await(scenario, deadline, "table Find in text editor") { activity ->
                                owner(activity)
                                val editor = nativeTestViews(requireNotNull(app).view).filterIsInstance<EditText>()
                                    .singleOrNull { it.isShown && it.contentDescription?.toString() == "Find in text" } ?: return@await false
                                editor.setText(EXPECTED); true
                            }
                            await(scenario, deadline, "complete distant table cell revealed by Find") { activity ->
                                stamp(activity)?.let { it.x > 0 } == true
                            }
                            val first = capture("table-search-ready")
                            report.put("forwardGesture", drag(scenario, list, scroller, deadline, -.12f) { owner(it) })
                            await(scenario, deadline, "table touch pan retains the complete source-bound cell") { activity ->
                                stamp(activity)?.let { it.x > first.x + 8 && it.cell.left < first.cell.left } == true
                            }
                            val panned = capture("table-search-panned")
                            await(scenario, deadline, "projected display-range selection") { activity ->
                                val before = stamp(activity) ?: return@await false
                                assertEquals(panned.first, before.first); assertEquals(panned.end, before.end)
                                val node = row.createAccessibilityNodeInfo()
                                val ready = try { node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION } }
                                    finally { node.recycle() }
                                if (!ready) return@await false
                                // Android takes DISPLAY offsets. Copy must still return the independent authored cell.
                                row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, before.first)
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, before.end)
                                })
                            }
                            await(scenario, deadline, "exact production selection paint on the complete projected cell") {
                                stamp(it, selected = true) != null
                            }
                            capture("table-selected-before-copy", selected = true)
                            scenario.onActivity { activity ->
                                owner(activity); check(SystemClock.uptimeMillis() < deadline)
                                checkNotNull(stamp(activity, selected = true))
                                copyWithCustody(activity, decor, row); owner(activity)
                            }
                            report.put("copyExact", true).put("clipboardRestored", true)
                            check(captures.length() == 3)
                        } catch (problem: Throwable) { mountedFailure = problem; throw problem }
                        finally {
                            try { scenario.onActivity { app?.dispose() } }
                            catch (cleanup: Throwable) { mountedFailure?.addSuppressed(cleanup) ?: throw cleanup }
                        }
                    }
                } catch (problem: Throwable) { sourceFailure = problem; throw problem }
                finally {
                    try {
                        val after = source.readBytes(); report.put("sourceAfterSha256", sha(after))
                        assertTrue("Owned table source changed", original.contentEquals(after))
                    } catch (cleanup: Throwable) { sourceFailure?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
            report.put("status", "PASS_NATIVE_ASSERTIONS_PENDING_INDEPENDENT_PIXEL_REVIEW")
        } catch (problem: Throwable) {
            failure = problem
            report.put("failure", "${problem.javaClass.name}: ${problem.message}").put("failureStack", problem.stackTraceToString())
            throw problem
        } finally {
            try {
                val destination = File(output, "report.json"); check(destination.createNewFile())
                destination.writeText(report.toString(2))
            } catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private data class TableFrame(val window: Rect, val epoch: Long, val hash: String, val x: Int,
        val cell: Rect, val visible: Rect, val displayText: String, val first: Int, val end: Int,
        val searchOffset: Int?, val selected: Boolean, val selectionPaint: List<SelectionPaint>)

    private data class Frame(val window: Rect, val epoch: Long, val hash: String, val x: Int,
        val marker: Rect, val visible: Rect, val displayText: String, val searchOffset: Int?,
        val selected: Boolean, val zoom: Float, val selectionPaint: List<SelectionPaint>)

    private data class SelectionPaint(val spanClass: String, val start: Int, val end: Int,
        val flags: Int, val argb: Int) {
        fun json() = JSONObject().put("spanClass", spanClass).put("start", start).put("end", end)
            .put("flags", flags).put("argb", Integer.toHexString(argb))
    }

    private fun selectionPaint(row: TextView): List<SelectionPaint> {
        val text = row.text as? Spanned ?: return emptyList()
        // Find uses ordinary yellow BackgroundColorSpan at the SAME range. Only the
        // pinned production SelectionColor owner counts; color/range/flags are stamped values.
        return text.getSpans(0, text.length, BackgroundColorSpan::class.java)
            .filter { it.javaClass.name == SELECTION_SPAN_CLASS }
            .map { SelectionPaint(it.javaClass.name, text.getSpanStart(it), text.getSpanEnd(it),
                text.getSpanFlags(it), it.backgroundColor) }
    }

    private fun boundsInWindow(view: View): Rect {
        val at = IntArray(2).also(view::getLocationInWindow)
        return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun visibleInWindow(view: View): Rect? {
        val local = Rect()
        if (!view.getLocalVisibleRect(local)) return null
        // getLocalVisibleRect includes this View's own scroll coordinates.
        val at = IntArray(2).also(view::getLocationInWindow)
        local.offset(at[0] - view.scrollX, at[1] - view.scrollY)
        return local
    }

    private fun tokenBounds(row: TextView): Rect {
        val layout = requireNotNull(row.layout)
        val first = PREFIX.length
        val end = first + EXPECTED.length
        assertEquals(EXPECTED, row.text.substring(first, end))
        val line = layout.getLineForOffset(first)
        assertEquals(line, layout.getLineForOffset(end - 1))
        val at = IntArray(2).also(row::getLocationInWindow)
        val x = at[0] + row.totalPaddingLeft - row.scrollX
        val y = at[1] + row.totalPaddingTop - row.scrollY
        return Rect(kotlin.math.floor(x + layout.getPrimaryHorizontal(first)).toInt(),
            y + layout.getLineTop(line), kotlin.math.ceil(x + layout.getPrimaryHorizontal(end)).toInt(),
            y + layout.getLineBottom(line))
    }

    /** Deliver one real timed pointer stream through the owned list; never set scrollX/model pose. */
    private fun drag(scenario: ActivityScenario<ReaderTestActivity>, list: NativeReaderTextView,
        scroll: HorizontalScrollView, deadline: Long, fraction: Float, owner: (ReaderTestActivity) -> Unit): JSONObject {
        var x = 0f; var y = 0f; var distance = 0f
        scenario.onActivity { activity ->
            owner(activity)
            val visible = requireNotNull(visibleInWindow(scroll))
            val area = boundsInWindow(list).apply {
                left += list.paddingLeft; right -= list.paddingRight
                top += list.paddingTop; bottom -= list.paddingBottom
            }
            check(visible.intersect(area) && visible.width() >= 100 && visible.height() >= 8)
            val listAt = IntArray(2).also(list::getLocationInWindow)
            x = visible.centerX().toFloat() - listAt[0]
            y = visible.exactCenterY() - listAt[1]
            distance = visible.width() * fraction
        }
        val down = SystemClock.uptimeMillis()
        var pointerDown = false
        var failure: Throwable? = null
        fun send(action: Int, at: Float) {
            scenario.onActivity { activity ->
                owner(activity)
                check(list.isAttachedToWindow && scroll.isAttachedToWindow && scroll.isShown)
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at, y, 0)
                try { assertTrue("Owned code gesture was not consumed", list.dispatchTouchEvent(event)) }
                finally { event.recycle() }
            }
        }
        try {
            check(SystemClock.uptimeMillis() < deadline)
            pointerDown = true; send(MotionEvent.ACTION_DOWN, x)
            for (step in 1..6) {
                SystemClock.sleep(25)
                check(SystemClock.uptimeMillis() < deadline)
                send(MotionEvent.ACTION_MOVE, x + distance * step / 6)
            }
            // Stationary tail avoids deliberately injecting a fling; strict capture rejects ongoing motion.
            SystemClock.sleep(120)
            send(MotionEvent.ACTION_MOVE, x + distance)
            send(MotionEvent.ACTION_UP, x + distance); pointerDown = false
        } catch (problem: Throwable) { failure = problem; throw problem }
        finally {
            if (pointerDown) try { send(MotionEvent.ACTION_CANCEL, x + distance) }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
        return JSONObject().put("startXInList", x.toDouble()).put("yInList", y.toDouble())
            .put("deltaX", distance.toDouble()).put("durationMs", SystemClock.uptimeMillis() - down)
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long,
        stage: String, ready: (ReaderTestActivity) -> Boolean) {
        while (SystemClock.uptimeMillis() < deadline) {
            var done = false
            scenario.onActivity { done = ready(it) }
            if (done && SystemClock.uptimeMillis() < deadline) return
            SystemClock.sleep(25)
        }
        error("Timed out waiting for $stage")
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun copyWithCustody(activity: ReaderTestActivity, decor: View, row: TextView) {
        fun requireWindow() {
            check(activity.window.decorView === decor && decor.isAttachedToWindow && decor.hasWindowFocus()) {
                "The same focused fixture window must own the clipboard action"
            }
        }

        fun plainItem(clip: ClipData, index: Int): String? = clip.getItemAt(index).let {
            if (it.uri == null && it.intent == null) it.text?.toString() else null
        }

        fun matches(clip: ClipData?, label: String, text: String): Boolean =
            clip != null && clip.itemCount == 1 && clip.description.label?.toString() == label &&
                plainItem(clip, 0) == text

        requireWindow()
        val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
        val original = clipboard.primaryClip
        check(original != null || !clipboard.hasPrimaryClip()) { "The original clipboard could not be read safely" }
        check(original == null || (0 until original.itemCount).all { plainItem(original, it) != null }) {
            "A restorable plain-text clipboard is required"
        }
        val node = row.createAccessibilityNodeInfo()
        @Suppress("DEPRECATION")
        val canCopy = try {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY }
        } finally {
            node.recycle()
        }
        assertTrue("The mounted Markdown row must expose Copy", canCopy)

        val sentinel = "alldoc-markdown-range-${UUID.randomUUID()}"
        var wrote = false
        var sentinelTime: Long? = null
        var resultTime: Long? = null
        var failure: Throwable? = null
        try {
            requireWindow()
            val prior = clipboard.primaryClip
            check(nativeTestSameRestorableClip(original, prior) &&
                original?.description?.timestamp == prior?.description?.timestamp &&
                (prior != null || !clipboard.hasPrimaryClip())) { "Clipboard changed before the range test's first write" }
            clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
            wrote = true
            val marker = requireNotNull(clipboard.primaryClip)
            check(matches(marker, sentinel, sentinel)) { "Clipboard changed before Copy" }
            val writtenAt = marker.description.timestamp
            sentinelTime = writtenAt
            requireWindow()
            val copied = row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null)
            val result = clipboard.primaryClip
            val timestamp = result?.description?.timestamp
            if (copied && timestamp != null && timestamp >= writtenAt &&
                matches(result, "Document text", EXPECTED)) resultTime = timestamp
            check(resultTime != null) { "Copy did not produce the exact authored Markdown range" }
        } catch (problem: Throwable) {
            failure = problem
            throw problem
        } finally {
            if (wrote) try {
                requireWindow()
                val current = clipboard.primaryClip
                val timestamp = current?.description?.timestamp
                val ownsMarker = sentinelTime != null && timestamp == sentinelTime &&
                    matches(current, sentinel, sentinel)
                val ownsResult = resultTime != null && timestamp == resultTime &&
                    matches(current, "Document text", EXPECTED)
                check(ownsMarker || ownsResult) { "Clipboard ownership changed; current contents preserved" }
                if (original == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(original)
                check(nativeTestSameRestorableClip(original, clipboard.primaryClip) &&
                    (original != null || !clipboard.hasPrimaryClip())) { "Clipboard restoration readback failed" }
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    private fun checkFixtureAdmission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        // Match the mounted Retry fixture before AndroidX can apply CLEAR_TASK.
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
            "Existing target app task: Markdown fixture launch refused"
        }
        var idle = false
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
        }
        check(idle) { "Existing target or test Activity: Markdown fixture launch refused" }
    }

    private companion object {
        const val SELECTION_SPAN_CLASS = "app.smallthingz.alldoc.ui.NativeTextSelection\$SelectionColor"
        const val EXPECTED = "NORTHCOVE"
        val PREFIX = "wide ".repeat(64)
        val CODE = PREFIX + EXPECTED + " tail".repeat(48)
        val SOURCE = "```text\n" + CODE + "\n```\n"
        val TABLE_LEFT = "wide".repeat(24)
        val TABLE_TAIL = "tail".repeat(24)
        val TABLE_HEADER = "Left" + " ".repeat(TABLE_LEFT.length - 4 + 2) +
            "Cell" + " ".repeat(EXPECTED.length - 4 + 2) + "Tail"
        val TABLE_PLAIN = TABLE_HEADER + "\n" + TABLE_LEFT + "  " + EXPECTED + "  " + TABLE_TAIL
        val TABLE_CELL_START = TABLE_HEADER.length + 1 + TABLE_LEFT.length + 2
        val TABLE_SOURCE = "| Left | Cell | Tail |\n| --- | --- | --- |\n| " +
            TABLE_LEFT + " | " + EXPECTED + " | " + TABLE_TAIL + " |\n"
    }
}
