package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownKind
import app.smallthingz.alldoc.core.TexSource
import app.smallthingz.alldoc.engine.PageText
import app.smallthingz.alldoc.engine.PageTextScope
import app.smallthingz.alldoc.sources.ExampleDocuments
import app.smallthingz.alldoc.state.CopySettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.hypot

@SdkSuppress(minSdkVersion = 29)
class NativeTexArticleRangeDiagnosticTest {
    @Test(timeout = 60_000)
    fun texArticleNormalMeasuresFractionDenominatorThroughFollowingWord(): Unit {
        verifyTexRange(copy = false)
    }

    @Test(timeout = 60_000)
    fun texArticleNormalCopiesFractionDenominatorThroughFollowingWord(): Unit {
        verifyTexRange(copy = true)
    }

    @Test(timeout = 60_000)
    fun literalTexNormalKeepsEquationPreviewAndCopiesExactSourceToken() {
        // Exact authored input from TexSourceTest.nonordinaryProseKeepsItsLiteralSourceAndEquationPreview.
        val source = "\\documentclass{article}\n\\begin{document}\nDo~not hide this notation.\n\\[x+1\\]\n\\end{document}\n"
        val expectedCopy = "Do~not"
        val sourceBytes = source.toByteArray(Charsets.UTF_8)
        val sourceHash = MessageDigest.getInstance("SHA-256").digest(sourceBytes).toHexString()
        val deadline = SystemClock.elapsedRealtime() + 40_000
        ReaderPersistenceTest().Fixture().use { fixture ->
            val input = File(fixture.context.root, "literal-equation.tex").apply { writeBytes(sourceBytes) }
            val uri = Uri.fromFile(input)
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            fixture.launch(width = 0)
            val reader = fixture.reader
            checkOwnedLaunch()
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var mounted: NativeReaderDocumentRoute? = null
                var collector: Job? = null
                var primary: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, reader, { error("Unexpected Home route") }, {}, {})
                        mounted = route
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        reader.open(uri, mimeHint = TexSource.MIME)
                    }
                    val (epoch, flow) = await(scenario, deadline, "literal TeX with an equation preview") {
                        check(reader.error == null)
                        val info = reader.info ?: return@await null
                        val flow = reader.markdown ?: return@await null
                        if (reader.loading || !reader.readerVisible) return@await null
                        assertEquals(TexSource.FORMAT, info.format)
                        assertEquals(TexSource.MIME, info.mimeType)
                        assertEquals(TexSource.PREVIEW_FIDELITY, info.fidelity)
                        check(info.continuous && flow.texArticleBody == null && !flow.truncated)
                        assertEquals(source, flow.plainText)
                        assertEquals(uri, reader.source)
                        assertEquals(sourceHash, reader.documentHash)
                        reader.documentId to flow
                    }
                    val equation = flow.diagrams().single()
                    check(equation.engine == "math" && equation.complete && equation.renderSource == "x+1")
                    val chunks = readerTextChunks(source, flow, 2400)
                    val diagramIndex = chunks.indexOfFirst { it.start == equation.start }
                    val literalIndex = chunks.indexOfFirst { expectedCopy in it.text }
                    check(diagramIndex >= 0 && literalIndex >= 0 && literalIndex != diagramIndex)
                    val literal = visibleReaderTextChunk(chunks[literalIndex], literalIndex == chunks.lastIndex)
                    val localStart = literal.indexOf(expectedCopy)
                    check(localStart >= 0 && chunks[literalIndex].start + localStart == source.indexOf(expectedCopy))
                    check(literal.contains("\\documentclass{article}") && literal.contains("Do~not hide this notation."))
                    fun sameDocument(): Boolean = reader.documentId == epoch && reader.documentHash == sourceHash &&
                        reader.source == uri && reader.markdown === flow && reader.readerVisible &&
                        !reader.loading && reader.error == null && !reader.textMode && !reader.horizontalPages &&
                        !reader.sheetMode && reader.textPosition.zoom == 1f
                    fun owns(activity: ReaderTestActivity, list: NativeReaderTextView): Boolean {
                        activity.verifyTestDisplay()
                        check(sameDocument())
                        val decor = activity.window.decorView
                        return decor.hasWindowFocus() && list.rootView === decor && list.isAttachedToWindow && list.isShown &&
                            !list.isLayoutRequested && !list.hasPendingAdapterUpdates() &&
                            list.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE &&
                            list.adapter?.itemCount == chunks.size
                    }
                    val (list, equationRow, text) = await(scenario, deadline, "literal row and completed equation in Normal") { activity ->
                        val list = nativeTestViews(route.view).filterIsInstance<NativeReaderTextView>().singleOrNull()
                            ?: return@await null
                        if (!owns(activity, list)) return@await null
                        val row = list.layoutManager?.findViewByPosition(diagramIndex) as? NativeMarkdownDiagramRow
                            ?: return@await null
                        val item = list.layoutManager?.findViewByPosition(literalIndex) ?: return@await null
                        val text = nativeTestViews(item).filterIsInstance<TextView>().singleOrNull { it.text.toString() == literal }
                            ?: return@await null
                        if (!row.showsImage || row.completedPresentationBytes == 0L ||
                            row.selectionImage.visibleBitmapBounds() == null || text.layout == null ||
                            text.isLayoutRequested || !text.isShown || !text.getLocalVisibleRect(Rect())) return@await null
                        val node = text.createAccessibilityNodeInfo()
                        try {
                            if (node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }) return@await null
                        } finally { @Suppress("DEPRECATION") node.recycle() }
                        Triple(list, row, text)
                    }
                    fun owner(activity: ReaderTestActivity): Boolean = owns(activity, list) &&
                        list.layoutManager?.findViewByPosition(diagramIndex) === equationRow &&
                        nativeTestViews(requireNotNull(list.layoutManager?.findViewByPosition(literalIndex))).any { it === text } &&
                        text.text.toString() == literal && equationRow.showsImage && equationRow.completedPresentationBytes > 0L &&
                        equationRow.selectionImage.visibleBitmapBounds() != null
                    fun exactRange(): Boolean {
                        val value = text.text as? Spanned ?: return false
                        val span = value.getSpans(0, value.length, BackgroundColorSpan::class.java).singleOrNull() ?: return false
                        return list.hasActiveSelection(epoch) && value.getSpanStart(span) == localStart &&
                            value.getSpanEnd(span) == localStart + expectedCopy.length &&
                            value.subSequence(localStart, localStart + expectedCopy.length).toString() == expectedCopy
                    }
                    scenario.onActivity { activity ->
                        check(owner(activity))
                        check(text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, localStart)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, localStart + expectedCopy.length)
                        })) { "Literal source row declined native range selection" }
                    }
                    await(scenario, deadline, "exact literal range before Copy") { activity ->
                        if (!owner(activity) || !exactRange()) return@await null
                        val node = text.createAccessibilityNodeInfo()
                        try { true.takeIf { node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY } } }
                        finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                    val receipt = JSONObject()
                    copyTexSelection(scenario, deadline, epoch, list, text, receipt, ::sameDocument,
                        owns = ::owner, expected = expectedCopy) { check(exactRange()) }
                    check(receipt.getBoolean("clipboardRestored"))
                    assertEquals(expectedCopy, receipt.getString("copiedText"))
                    scenario.onActivity { activity ->
                        check(owner(activity) && !list.hasActiveSelection(epoch))
                        assertEquals(TexSource.PREVIEW_FIDELITY, reader.info?.fidelity)
                        check(flow.texArticleBody == null)
                        assertEquals(source, flow.plainText)
                    }
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    val failure = runCatching {
                        scenario.onActivity { try { collector?.cancel() } finally { mounted?.dispose() } }
                    }.exceptionOrNull()
                    if (failure != null) {
                        val original = primary
                        if (original == null) throw failure
                        if (failure !== original) original.addSuppressed(failure)
                    }
                }
            }
            assertEquals(sourceBytes.size.toLong(), input.length())
            assertEquals(sourceHash, MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString())
            check(input.readBytes().contentEquals(sourceBytes))
        }
    }

    private fun verifyTexRange(copy: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 40_000
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val example = ExampleDocuments.list(instrumentation.targetContext).single { it.id == "text-tex" }
        assertEquals("examples/text/integral-and-series.tex", example.asset)
        assertEquals(TexSource.MIME, example.mime)
        assertEquals(TexSource.FORMAT, example.extension)
        assertEquals(272L, example.bytes)
        assertEquals(SOURCE_SHA256, example.sha256)

        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            fixture.launch(width = 0)
            val reader = fixture.reader
            val input = File(fixture.context.filesDir, "examples/${example.name}")
            val sourceUri = Uri.fromFile(input)
            checkOwnedLaunch()
            val observation = launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                var mounted: NativeReaderDocumentRoute? = null
                var collector: Job? = null
                var primary: Throwable? = null
                var endpointRead: JSONObject? = null
                var copyTarget: TexCopyTarget? = null
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, reader, { error("Unexpected Home route") }, {}, {})
                        mounted = route
                        activity.setContentView(route.view)
                        collector = activity.lifecycleScope.launch { reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                        reader.openExample(example)
                    }
                    val article = await(scenario, deadline, "admitted TeX article") {
                        check(reader.error == null) { "Opening the bundled TeX example failed" }
                        val info = reader.info ?: return@await null
                        val flow = reader.markdown ?: return@await null
                        if (reader.loading || !reader.readerVisible) return@await null
                        assertEquals(TexSource.FORMAT, info.format)
                        assertEquals(TexSource.MIME, info.mimeType)
                        assertEquals(TexSource.ARTICLE_FIDELITY, info.fidelity)
                        check(info.continuous && flow.texArticleBody != null && !flow.truncated)
                        assertEquals(sourceUri, reader.source)
                        assertEquals(SOURCE_SHA256, reader.documentHash)
                        reader.documentId to flow
                    }
                    val (epoch, flow) = article
                    val source = flow.plainText
                    val diagrams = flow.diagrams()
                    val diagram = diagrams.first()
                    check(diagram.engine == "math" && diagram.complete && diagram.renderSource.contains("\\frac{1}{3}"))
                    val chunks = readerTextChunks(source, flow, 2400)
                    val diagramIndex = chunks.indexOfFirst { it.start == diagram.start }
                    check(diagramIndex >= 0)
                    val proseIndex = diagramIndex + 1
                    val following = chunks[proseIndex]
                    check(following.block?.kind == MarkdownKind.PARAGRAPH)
                    val prose = visibleReaderTextChunk(following, proseIndex == chunks.lastIndex)
                    assertEquals("This sum gives the same value as a convergent series.", prose)
                    check(source.regionMatches(following.start, prose, 0, prose.length))
                    check(following.start - diagram.end in 0..16)
                    val separator = source.substring(diagram.end, following.start)
                    check(separator.all { it in " \t\r\n" })

                    fun owns(activity: ReaderTestActivity, list: NativeReaderTextView): Boolean {
                        activity.verifyTestDisplay()
                        check(reader.documentId == epoch && reader.documentHash == SOURCE_SHA256 &&
                            reader.source == sourceUri && reader.readerVisible && reader.markdown === flow &&
                            !reader.loading && reader.error == null)
                        check(!reader.textMode && !reader.horizontalPages && !reader.sheetMode &&
                            reader.textPosition.zoom == 1f)
                        val decor = activity.window.decorView
                        return decor.hasWindowFocus() && list.rootView === decor && list.isAttachedToWindow &&
                            list.isShown && !list.isLayoutRequested && !list.hasPendingAdapterUpdates() &&
                            list.adapter?.itemCount == chunks.size
                    }

                    val (list, row, text) = await(scenario, deadline, "first rendered equation and its following paragraph") { activity ->
                        val list = nativeTestViews(route.view).filterIsInstance<NativeReaderTextView>().singleOrNull()
                            ?: return@await null
                        if (!owns(activity, list)) return@await null
                        val row = list.layoutManager?.findViewByPosition(diagramIndex) as? NativeMarkdownDiagramRow
                            ?: return@await null
                        val text = list.layoutManager?.findViewByPosition(proseIndex) as? TextView ?: return@await null
                        val image = row.selectionImage
                        if (!row.showsImage || row.completedPresentationBytes == 0L || image.labelViewport() == null ||
                            image.visibleBitmapBounds() == null || text.layout == null || !text.isShown ||
                            text.isLayoutRequested || !text.getLocalVisibleRect(Rect())) return@await null
                        Triple(list, row, text)
                    }
                    val image = row.selectionImage
                    lateinit var owner: NativeTextSelection
                    scenario.onActivity { activity ->
                        check(owns(activity, list))
                        check(list.layoutManager?.findViewByPosition(diagramIndex) === row &&
                            list.layoutManager?.findViewByPosition(proseIndex) === text)
                        owner = requireNotNull(image.documentOwner)
                        check(image.labelPage == null && !image.hasLabelSelection)
                        val node = image.createAccessibilityNodeInfo()
                        try {
                            check(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
                        } finally {
                            @Suppress("DEPRECATION")
                            node.recycle()
                        }
                        check(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null)) {
                            "Rendered equation declined the native label-selection action"
                        }
                    }
                    val measured = await(scenario, deadline, "current rendered-label publication and measured paragraph") { activity ->
                        if (!owns(activity, list) || text.isLayoutRequested) return@await null
                        check(list.layoutManager?.findViewByPosition(diagramIndex) === row &&
                            list.layoutManager?.findViewByPosition(proseIndex) === text && image.documentOwner === owner)
                        val page = image.labelPage ?: return@await null
                        val viewport = image.labelViewport() ?: return@await null
                        val layout = text.layout ?: return@await null
                        check(row.showsImage && row.completedPresentationBytes > 0 && image.hasLabelSelection)
                        val initialSelection = requireNotNull(image.documentRange)
                        check(list.hasActiveSelection(epoch) && initialSelection.cachedPage === page) {
                            "Rendered labels did not become the mounted owner's selection page"
                        }
                        val read = JSONObject().put("sourceSha256", SOURCE_SHA256).put("epoch", epoch)
                            .put("diagramStart", diagram.start).put("diagramEnd", diagram.end)
                            .put("labelComplete", page.complete).put("labelLength", page.text.length)
                            .put("labelText", page.text.take(64)).put("labelGlyphCount", page.glyphs.size)
                            .put("initialLabelSelectionEnd", initialSelection.endOffset)
                            .put("labelViewport", viewport.toShortString())
                            .put("proseStart", following.start).put("proseLayoutWidth", layout.width)
                        endpointRead = read

                        val wordEnd = 4
                        check(layout.text.length >= wordEnd && layout.lineCount > 0)
                        val line = layout.getLineForOffset(0)
                        val caretX = layout.getPrimaryHorizontal(wordEnd)
                        val caretOffset = layout.getOffsetForHorizontal(line, caretX)
                        read.put("proseLine", line).put("proseCaretX", caretX + text.totalPaddingLeft)
                            .put("proseCaretOffset", caretOffset).put("observedProseEnd", following.start + caretOffset)

                        check(page.scope == PageTextScope.RENDERED_LABELS && page.text.length in 2..64) {
                            "Unexpected label page scope=${page.scope}, complete=${page.complete}, length=${page.text.length}"
                        }
                        val math = requireNotNull(page.mathStructure)
                        val denominator = requireNotNull(page.glyphs.singleOrNull { it.end == page.text.length }) {
                            "No unique terminal glyph in ${page.glyphs.size} glyphs"
                        }
                        read.put("labelStart", denominator.start).put("labelEnd", denominator.end)
                        val numerator = requireNotNull(page.glyphs.singleOrNull { it.end == denominator.start }) {
                            "No unique glyph before the terminal label offset ${denominator.start}"
                        }
                        check(page.text.substring(denominator.start, denominator.end) == "3" &&
                            page.text.substring(numerator.start, numerator.end) == "1") {
                            "Terminal glyphs are not the authored fraction atoms in ${JSONObject.quote(page.text)}"
                        }
                        val fraction = requireNotNull(math.leadingFractionBounds(numerator.start, page.glyphs))
                        check(fraction.start == numerator.start && fraction.end == denominator.end &&
                            denominator.top > numerator.top && denominator.bottom > numerator.bottom) {
                            "Measured fraction bounds do not identify the final denominator"
                        }

                        val denominatorCell = RectF(
                            viewport.left + denominator.left * viewport.width(),
                            viewport.top + denominator.top * viewport.height(),
                            viewport.left + denominator.right * viewport.width(),
                            viewport.top + denominator.bottom * viewport.height(),
                        )
                        read.put("labelCell", denominatorCell.toShortString())
                        checkVisibleCell(image, denominatorCell, "Denominator")
                        val labelX = denominatorCell.left + denominatorCell.width() * .25f
                        val labelY = denominatorCell.centerY()
                        val hit = requireNotNull(image.bitmapPoint(labelX, labelY))
                        val labelStart = nativeNearestBoundary(page, hit, PointF(viewport.width(), viewport.height()), null)
                        read.put("labelStartX", labelX).put("labelStartY", labelY).put("observedLabelStart", labelStart)
                        check(labelStart == denominator.start) {
                            "Measured denominator hit returned label offset $labelStart, expected ${denominator.start}"
                        }

                        check(text.text.toString() == prose && layout.text.toString() == prose)
                        check(layout.getLineForOffset(wordEnd) == line)
                        assertEquals("The visible prose caret must round-trip", wordEnd, caretOffset)
                        // getLocalVisibleRect uses the view's content coordinates, including its own scroll.
                        val wordCell = RectF()
                        val path = Path()
                        layout.getSelectionPath(0, wordEnd, path)
                        path.computeBounds(wordCell, true)
                        wordCell.offset(text.totalPaddingLeft.toFloat(), text.totalPaddingTop.toFloat())
                        read.put("proseCell", wordCell.toShortString())
                        checkVisibleCell(text, wordCell, "Following word")
                        val visible = Rect()
                        check(text.getLocalVisibleRect(visible) &&
                            caretX + text.totalPaddingLeft >= visible.left && caretX + text.totalPaddingLeft < visible.right)
                        val proseEnd = following.start + caretOffset
                        read.put("proseEnd", proseEnd).put("separatorUtf16", JSONArray(separator.map { it.code }))

                        if (copy) {
                            check(diagram.start == 110 && diagram.end == 146 && following.start == 148 && proseEnd == 152 &&
                                separator == "\n\n" && prose.substring(0, wordEnd) == "This" &&
                                denominator.start == 9 && denominator.end == 10) {
                                "Current endpoints no longer match the signed61 fixture calibration"
                            }
                            copyTarget = TexCopyTarget(page, viewport, PointF(labelX, labelY), denominator.start, denominator.end)
                            return@await read.put("calibrated", true)
                        }
                        val projected = requireNotNull(renderedMarkdownCopy(
                            source, diagrams, MarkdownRangePoint(diagram.start, denominator.start, page.text, math),
                            MarkdownRangePoint(proseEnd),
                            { if (it == diagram) MarkdownRangeLabels(page.text, page.complete, math) else null }, 64,
                        ))
                        val label = math.copy(page.text, denominator.start, denominator.end)
                        check(label == "3" && projected == label + separator + prose.substring(0, wordEnd))
                        read.put("calibrated", true).put("projectedText", projected)
                    }
                    if (copy) {
                        assertEquals(example.bytes, input.length())
                        assertEquals(SOURCE_SHA256, MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString())
                        extendAndCopy(scenario, deadline, epoch, list, row, text, requireNotNull(copyTarget), measured,
                            sameDocument = { reader.documentId == epoch && reader.documentHash == SOURCE_SHA256 && reader.source == sourceUri }) { activity ->
                            val ready = owns(activity, list)
                            check(list.layoutManager?.findViewByPosition(diagramIndex) === row &&
                                list.layoutManager?.findViewByPosition(proseIndex) === text && image.documentOwner === owner)
                            ready && !text.isLayoutRequested && row.showsImage && row.completedPresentationBytes > 0L
                        }
                    }
                    measured
                } catch (failure: Throwable) {
                    primary = failure
                    endpointRead?.let { read ->
                        runCatching {
                            if (copy) sendCopyObservation(read.put("status", "failed"))
                            else {
                                read.remove("projectedText")
                                sendObservation(read.put("calibrated", false))
                            }
                        }.exceptionOrNull()?.takeUnless { it === failure }?.let(failure::addSuppressed)
                    }
                    throw failure
                } finally {
                    val failure = runCatching {
                        scenario.onActivity {
                            try { collector?.cancel() } finally { mounted?.dispose() }
                        }
                    }.exceptionOrNull()
                    if (failure != null) {
                        val original = primary
                        if (original == null) throw failure
                        if (failure !== original) original.addSuppressed(failure)
                    }
                }
            }
            assertEquals(example.bytes, input.length())
            assertEquals(SOURCE_SHA256, MessageDigest.getInstance("SHA-256").digest(input.readBytes()).toHexString())
            if (copy) sendCopyObservation(observation.put("status", "passed").put("sourceBytesVerified", true))
            else sendObservation(observation)
        }
    }

    private data class TexCopyTarget(val page: PageText, val viewport: RectF, val point: PointF,
        val start: Int, val end: Int)

    private fun extendAndCopy(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, epoch: Long,
        list: NativeReaderTextView, row: NativeMarkdownDiagramRow, text: TextView, target: TexCopyTarget,
        receipt: JSONObject, sameDocument: () -> Boolean, owns: (ReaderTestActivity) -> Boolean) {
        val image = row.selectionImage
        lateinit var downPoint: PointF
        var downTime = 0L
        var pointerHeld = false
        var failure: Throwable? = null

        fun send(action: Int, point: PointF): Boolean {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { list.dispatchTouchEvent(event) } finally { event.recycle() }
        }

        fun hasExactProseHighlight(): Boolean {
            val value = text.text as Spanned
            val span = value.getSpans(0, value.length, BackgroundColorSpan::class.java).singleOrNull() ?: return false
            return value.getSpanStart(span) == 0 && value.getSpanEnd(span) == 4
        }

        try {
            scenario.onActivity { activity ->
                check(SystemClock.elapsedRealtime() < deadline && owns(activity) &&
                    image.labelPage === target.page && image.labelViewport() == target.viewport)
                check(list.clearActiveSelection(epoch))
                check(image.labelPage === target.page && !image.hasLabelSelection && !hasExactProseHighlight())
                check(image.scrollX == 0 && image.scrollY == 0)
                downPoint = readerTouchPoint(list, image, target.point.x, target.point.y)
                downTime = SystemClock.uptimeMillis()
                pointerHeld = true
                check(send(MotionEvent.ACTION_DOWN, downPoint)) { "The rendered denominator did not accept DOWN" }
            }
            val heldPage = await(scenario, deadline, "held native denominator label") { activity ->
                if (!owns(activity)) return@await null
                val held = image.documentRange ?: return@await null
                val page = requireNotNull(image.labelPage)
                check(held.cachedPage === page && page.scope == PageTextScope.RENDERED_LABELS &&
                    page.text == target.page.text && page.glyphs == target.page.glyphs &&
                    requireNotNull(target.page.mathStructure).sameCopyRules(page.mathStructure) &&
                    image.labelViewport() == target.viewport)
                check(held.startOffset == target.start && held.endOffset == target.end && held.text == "3" &&
                    list.hasActiveSelection(epoch) && !hasExactProseHighlight()) {
                    "The actual long press did not select the calibrated denominator only"
                }
                receipt.put("heldLabelStart", held.startOffset).put("heldLabelEnd", held.endOffset)
                page
            }
            scenario.onActivity { activity ->
                check(SystemClock.elapsedRealtime() < deadline && owns(activity) &&
                    image.labelPage === heldPage && image.labelViewport() == target.viewport)
                check(readerTouchPoint(list, image, target.point.x, target.point.y) == downPoint)
                val layout = requireNotNull(text.layout)
                check(layout.text.toString() == text.text.toString() && text.text.startsWith("This "))
                val line = layout.getLineForOffset(0)
                val x = layout.getPrimaryHorizontal(4)
                check(layout.getLineForOffset(4) == line && layout.getOffsetForHorizontal(line, x) == 4)
                val y = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
                val destination = readerTouchPoint(list, text, x + text.totalPaddingLeft - text.scrollX,
                    y + text.totalPaddingTop - text.scrollY)
                check(hypot(destination.x - downPoint.x, destination.y - downPoint.y) >
                    ViewConfiguration.get(list.context).scaledTouchSlop)
                check(send(MotionEvent.ACTION_MOVE, destination))
                val ended = send(MotionEvent.ACTION_UP, destination)
                pointerHeld = false
                check(ended)
                val range = requireNotNull(image.documentRange)
                check(owns(activity) && image.labelPage === heldPage && image.labelViewport() == target.viewport &&
                    text.layout === layout && readerTouchPoint(list, image, target.point.x, target.point.y) == downPoint &&
                    readerTouchPoint(list, text, x + text.totalPaddingLeft - text.scrollX,
                        y + text.totalPaddingTop - text.scrollY) == destination &&
                    range.cachedPage === heldPage && range.startOffset == target.start && range.endOffset == target.end && range.text == "3" &&
                    list.hasActiveSelection(epoch) && hasExactProseHighlight()) {
                    "Released cross-row selection must retain the denominator and highlight only This"
                }
                receipt.put("proseHighlightStart", 0).put("proseHighlightEnd", 4)
            }
            copyTexSelection(scenario, deadline, epoch, list, text, receipt, sameDocument,
                owns = { activity -> owns(activity) && image.labelPage === heldPage && image.labelViewport() == target.viewport }) {
                val range = requireNotNull(image.documentRange)
                check(range.cachedPage === heldPage && range.startOffset == target.start && range.endOffset == target.end &&
                    range.text == "3" && hasExactProseHighlight() && list.hasActiveSelection(epoch))
            }
        } catch (primary: Throwable) {
            failure = primary
            throw primary
        } finally {
            if (pointerHeld) try {
                scenario.onActivity { activity ->
                    if (list.isAttachedToWindow && list.rootView === activity.window.decorView)
                        send(MotionEvent.ACTION_CANCEL, downPoint)
                }
            } catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) throw cleanup
                if (cleanup !== primary) primary.addSuppressed(cleanup)
            }
        }
    }

    private fun copyTexSelection(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, epoch: Long,
        list: NativeReaderTextView, text: TextView, receipt: JSONObject, sameDocument: () -> Boolean,
        owns: (ReaderTestActivity) -> Boolean, expected: String = EXACT_COPY, verifyRange: () -> Unit) {
        val sentinel = "alldoc-tex-normal-" + UUID.randomUUID()
        lateinit var clipboard: ClipboardManager
        lateinit var decor: View
        var original: ClipData? = null
        var wroteSentinel = false
        var custodyLost = false
        var copyAdmitted = false
        var sentinelTime: Long? = null
        var resultTime: Long? = null
        var primary: Throwable? = null

        fun matches(clip: ClipData?, label: String, value: String): Boolean {
            if (clip == null || clip.itemCount != 1 || clip.description.label?.toString() != label ||
                !clip.description.hasMimeType("text/plain")) return false
            val item = clip.getItemAt(0)
            return item.uri == null && item.intent == null && item.htmlText == null && item.text?.toString() == value
        }

        fun sameOriginal(prior: ClipData?, current: ClipData?): Boolean {
            if (prior == null || current == null) return prior === current
            val a = prior.description
            val b = current.description
            return a.timestamp == b.timestamp && a.label?.toString() == b.label?.toString() &&
                a.mimeTypeCount == b.mimeTypeCount && (0 until a.mimeTypeCount).all { a.getMimeType(it) == b.getMimeType(it) } &&
                prior.itemCount == current.itemCount && (0 until prior.itemCount).all { index ->
                    val first = prior.getItemAt(index)
                    val last = current.getItemAt(index)
                    last.uri == null && last.intent == null && first.htmlText == last.htmlText &&
                        first.text?.toString() == last.text?.toString()
                }
        }

        fun checkClipboardWindow(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(sameDocument() && decor === activity.window.decorView && decor.isAttachedToWindow &&
                decor.hasWindowFocus() && list.rootView === decor) {
                "TeX clipboard access lost the original document or focused fixture window"
            }
        }

        fun loseCustody(message: String): Nothing {
            custodyLost = true
            val failure = AssertionError(message)
            runCatching { list.clearActiveSelection(epoch) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }

        fun sampleResult(): Boolean {
            check(copyAdmitted && !custodyLost)
            val current = clipboard.primaryClip
            val timestamp = current?.description?.timestamp
            val writtenAt = requireNotNull(sentinelTime)
            if (timestamp != null && timestamp >= writtenAt && matches(current, "Document text", expected)) {
                resultTime = timestamp
                return true
            }
            if (timestamp != writtenAt || !matches(current, sentinel, sentinel))
                loseCustody("Copy did not produce the exact calibrated TeX text; unmatched clipboard preserved")
            return false
        }

        try {
            scenario.onActivity { activity ->
                check(SystemClock.elapsedRealtime() < deadline && owns(activity))
                verifyRange()
                val node = text.createAccessibilityNodeInfo()
                try {
                    check(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY }) {
                        "Native document selection does not expose Copy on the selected prose"
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
                decor = activity.window.decorView
                checkClipboardWindow(activity)
                clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                original = clipboard.primaryClip
                val prior = original
                check(prior != null || !clipboard.hasPrimaryClip()) { "Could not read the existing clipboard safely" }
                check(prior == null || (0 until prior.itemCount).all { index ->
                    val item = prior.getItemAt(index)
                    item.uri == null && item.intent == null && item.text != null
                }) { "A restorable plain-text clipboard is required" }
                check(sameOriginal(prior, clipboard.primaryClip)) { "Clipboard changed before the sentinel write" }

                clipboard.setPrimaryClip(ClipData.newPlainText(sentinel, sentinel))
                wroteSentinel = true
                val marker = clipboard.primaryClip
                if (marker == null || !matches(marker, sentinel, sentinel))
                    loseCustody("Clipboard changed before native Copy")
                sentinelTime = marker.description.timestamp
                check(owns(activity))
                verifyRange()
                copyAdmitted = text.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null)
                check(copyAdmitted) { "The selected prose declined the native Copy action" }
                checkClipboardWindow(activity)
                sampleResult()
            }
            if (resultTime == null) {
                await(scenario, minOf(deadline, SystemClock.elapsedRealtime() + 5_000), "native clipboard publication") { activity ->
                    checkClipboardWindow(activity)
                    true.takeIf { sampleResult() }
                }
            }
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (wroteSentinel && !custodyLost) try {
                scenario.onActivity { activity ->
                    check(sameDocument()) { "TeX clipboard restore lost the original document epoch" }
                    // Retire a pending document Copy before attempting to restore the clipboard.
                    list.clearActiveSelection(epoch)
                    checkClipboardWindow(activity)
                    val current = clipboard.primaryClip
                    val timestamp = current?.description?.timestamp
                    val writtenAt = sentinelTime
                    val marker = writtenAt != null && timestamp == writtenAt && matches(current, sentinel, sentinel)
                    val result = copyAdmitted && writtenAt != null && timestamp != null && timestamp >= writtenAt &&
                        (resultTime == null || timestamp == resultTime) && matches(current, "Document text", expected)
                    check(marker || result) { "Clipboard custody changed; unmatched contents preserved" }
                    original?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip()
                    receipt.put("clipboardRestored", true)
                }
            } catch (cleanup: Throwable) {
                val failure = primary
                if (failure == null) throw cleanup
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
        }
        receipt.put("copiedText", expected)
    }

    private fun readerTouchPoint(list: NativeReaderTextView, target: View, x: Float, y: Float): PointF {
        fun containsLocalPoint(view: View, localX: Float, localY: Float): Boolean {
            // Touch coordinates start at the visible View origin. The clip includes its own scroll.
            val clip = Rect()
            val contentX = localX + view.scrollX
            val contentY = localY + view.scrollY
            return view.getLocalVisibleRect(clip) && contentX >= clip.left && contentX < clip.right &&
                contentY >= clip.top && contentY < clip.bottom
        }
        val source = IntArray(2).also(target::getLocationOnScreen)
        val origin = IntArray(2).also(list::getLocationOnScreen)
        val point = PointF(x + source[0] - origin[0], y + source[1] - origin[1])
        check(target.rootView === list.rootView && containsLocalPoint(target, x, y) &&
            containsLocalPoint(list, point.x, point.y)) { "The measured endpoint is outside the visible reader" }
        return point
    }

    private fun sendCopyObservation(value: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\nALLDOC_TEX_NORMAL_COPY $value\n")
        })
    }

    private fun sendObservation(value: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\nALLDOC_TEX_RANGE $value\n")
        })
    }

    private fun checkVisibleCell(view: View, cell: RectF, label: String) {
        val visible = Rect()
        check(!cell.isEmpty && view.isShown && view.getLocalVisibleRect(visible) && RectF(visible).contains(cell)) {
            "$label cell ${cell.toShortString()} outside local clip ${visible.toShortString()}"
        }
    }

    private fun checkOwnedLaunch() {
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
            "Existing target task: refusing ordinary TeX diagnostic launch"
        }
        instrumentation.runOnMainSync {
            val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
            check(Stage.values().filter { it != Stage.DESTROYED }.all { lifecycle.getActivitiesInStage(it).isEmpty() }) {
                "Existing target or test Activity: refusing ordinary TeX diagnostic launch"
            }
        }
    }

    private fun <T : Any> await(scenario: ActivityScenario<ReaderTestActivity>, deadline: Long, phase: String,
        probe: (ReaderTestActivity) -> T?): T {
        while (SystemClock.elapsedRealtime() < deadline) {
            var value: T? = null
            scenario.onActivity { value = probe(it) }
            value?.let { return it }
            SystemClock.sleep(25)
        }
        error("TeX diagnostic deadline: $phase")
    }

    private companion object {
        const val EXACT_COPY = "3\n\nThis"
        const val SOURCE_SHA256 = "d7969358694e67c97aa09a80ccd7ff09f1f4683fccca2e8b4501c246cf97f09d"
    }
}
