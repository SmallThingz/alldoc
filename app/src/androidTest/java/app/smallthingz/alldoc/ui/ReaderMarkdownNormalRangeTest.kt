package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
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
import app.smallthingz.alldoc.sources.ExampleDocuments
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderMarkdownNormalRangeTest {
    @SdkSuppress(minSdkVersion = 29)
    @Test(timeout = 60_000)
    fun bundledMarkdownCopiesHeadingThroughNorthCove() {
        verifyBundledMarkdown("md", "text/markdown", SOURCE_SHA)
    }

    internal fun verifyBundledMarkdownAlias(extension: String, mime: String, sha256: String) {
        require(extension == "markdown" && mime == "text/markdown" && sha256 == SOURCE_SHA)
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        verifyBundledMarkdown(extension, mime, sha256)
    }

    private fun verifyBundledMarkdown(extension: String, mime: String, sha256: String) {
        val deadline = SystemClock.uptimeMillis() + 40_000
        ReaderPersistenceTest().Fixture().use { fixture ->
            val example = ExampleDocuments.list(fixture.context).single { it.id == "text-$extension" }
            assertEquals("examples/text/trail-guide.$extension", example.asset)
            assertEquals(extension, example.extension)
            assertEquals(mime, example.mime)
            assertEquals(sha256, example.sha256)
            val source = File(fixture.context.filesDir, "examples/${example.name}")

            fixture.launch(width = 0)
            val model = fixture.reader
            checkFixtureAdmission()
            launchReaderTestActivity().use { scenario ->
                lateinit var decor: View
                var app: NativeReaderApp? = null
                var epoch = 0L
                lateinit var flow: MarkdownDocument
                lateinit var list: NativeReaderTextView
                lateinit var start: PointF
                var down = 0L
                var pointerDown = false

                fun assertOwner(activity: ReaderTestActivity) {
                    activity.verifyTestDisplay()
                    check(activity.window.decorView === decor && decor.isAttachedToWindow && decor.hasWindowFocus()) {
                        "The mounted Markdown fixture window lost ownership"
                    }
                    assertNull(model.error)
                    assertEquals(epoch, model.documentId)
                    assertEquals(sha256, model.documentHash)
                    assertTrue(model.readerVisible && !model.loading && !model.textLoading &&
                        !model.textMode && !model.horizontalPages)
                    assertEquals(1f, model.textPosition.zoom, 0f)
                    assertTrue(model.markdown === flow && model.text == flow.plainText)
                    assertTrue(list.isAttachedToWindow && list.isShown && list.hasWindowFocus())
                }

                var primaryFailure: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        decor = activity.window.decorView
                        val mounted = NativeReaderApp(activity, model, null, onOpen = {}, onExport = { _, _ -> },
                            onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                            onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                        app = mounted
                        activity.setContentView(mounted.view)
                        mounted.start()
                        model.openExample(example)
                    }
                    await(deadline, "Normal Markdown with two mounted text rows") {
                        var ready = false
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertNull(model.error)
                            val reader = nativeTestViews(requireNotNull(app).view)
                                .filterIsInstance<NativeReaderTextView>().singleOrNull { it.isShown }
                            val markdown = model.markdown
                            if (!decor.hasWindowFocus() || !model.readerVisible || model.loading ||
                                model.textLoading || markdown == null || model.text != markdown.plainText ||
                                reader == null || reader.isLayoutRequested ||
                                settledRow(reader, 0) == null || settledRow(reader, 1) == null) return@onActivity
                            epoch = model.documentId
                            flow = markdown
                            list = reader
                            ready = true
                        }
                        ready
                    }

                    val originalBytes = source.readBytes()
                    assertEquals(883, originalBytes.size)
                    assertEquals(sha256, MessageDigest.getInstance("SHA-256").digest(originalBytes).toHexString())
                    scenario.onActivity { activity ->
                        assertOwner(activity)
                        val info = requireNotNull(model.info)
                        assertEquals("md", info.format)
                        assertEquals(mime, info.mimeType)
                        assertEquals("SEMANTIC_LAYOUT", info.fidelity)
                        assertTrue(info.continuous)
                        assertEquals(1, info.pageCount)
                        assertNull(model.bitmap)
                        assertTrue(model.pageImages.isEmpty())
                        assertTrue(nativeTestViews(requireNotNull(app).view)
                            .filterIsInstance<NativeReaderPages>().none { it.isShown })
                        assertTrue(flow.diagrams().isEmpty())

                        val chunks = readerTextChunks(flow.plainText, flow, 2400)
                        val heading = chunks[0]
                        val prose = chunks[1]
                        assertEquals(MarkdownKind.HEADING, heading.block?.kind)
                        assertEquals(MarkdownKind.PARAGRAPH, prose.block?.kind)
                        assertEquals(0, heading.start)
                        assertEquals(PROSE_START, prose.start)
                        assertEquals(HEADING + "\n\n", heading.text)
                        assertEquals(EXPECTED, flow.plainText.substring(0, RANGE_END))
                        val headingRow = requireNotNull(settledRow(list, 0))
                        val proseRow = requireNotNull(settledRow(list, 1))
                        assertTrue(headingRow.isAccessibilityHeading)
                        assertEquals(HEADING, headingRow.text.toString())
                        assertEquals(visibleReaderTextChunk(prose, false), proseRow.text.toString())
                        val styled = proseRow.text as Spanned
                        assertTrue(styled.getSpans(COVE_START, PROSE_END, StyleSpan::class.java).any {
                            it.style == Typeface.BOLD && styled.getSpanStart(it) == COVE_START &&
                                styled.getSpanEnd(it) == PROSE_END
                        })
                        assertFalse(list.hasActiveSelection(epoch))
                        assertSelection(headingRow)
                        assertSelection(proseRow)
                        start = point(list, headingRow, 1, insideGlyph = true)
                        down = SystemClock.uptimeMillis()
                        pointerDown = true
                        send(list, down, MotionEvent.ACTION_DOWN, start)
                    }
                    await(minOf(deadline, down + 4_000), "the held heading word") {
                        var selected = false
                        scenario.onActivity { activity ->
                            assertOwner(activity)
                            selected = list.hasActiveSelection(epoch)
                        }
                        selected
                    }
                    scenario.onActivity { activity ->
                        assertOwner(activity)
                        val headingRow = requireNotNull(settledRow(list, 0))
                        val proseRow = requireNotNull(settledRow(list, 1))
                        assertSelection(headingRow, 0 to 6)
                        assertSelection(proseRow)
                        val end = point(list, proseRow, PROSE_END, insideGlyph = false)
                        assertTrue(send(list, down, MotionEvent.ACTION_MOVE, end))
                        assertTrue(send(list, down, MotionEvent.ACTION_UP, end))
                        pointerDown = false
                        assertOwner(activity)
                        assertTrue(list.hasActiveSelection(epoch))
                        assertSelection(headingRow, 0 to HEADING.length)
                        assertSelection(proseRow, 0 to PROSE_END)
                        check(SystemClock.uptimeMillis() < deadline) { "Markdown Copy deadline expired" }
                        copyWithCustody(activity, decor, headingRow)
                        assertOwner(activity)
                    }
                    assertTrue("The materialized catalog asset changed", originalBytes.contentEquals(source.readBytes()))
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    try {
                        scenario.onActivity {
                            try {
                                if (pointerDown && list.isAttachedToWindow)
                                    send(list, down, MotionEvent.ACTION_CANCEL, start)
                            } finally {
                                app?.dispose()
                            }
                        }
                    } catch (cleanup: Throwable) {
                        primaryFailure?.addSuppressed(cleanup) ?: throw cleanup
                    }
                }
            }
        }
    }

    private fun settledRow(list: NativeReaderTextView, position: Int): TextView? =
        (list.findViewHolderForAdapterPosition(position)?.itemView as? TextView)?.takeIf {
            nativeTestBounds(it) != null && !it.isLayoutRequested && it.layout != null
        }

    private fun assertSelection(row: TextView, vararg expected: Pair<Int, Int>) {
        val text = row.text as Spanned
        val painted = text.getSpans(0, text.length, BackgroundColorSpan::class.java)
            .map { text.getSpanStart(it) to text.getSpanEnd(it) }
        assertEquals(expected.toList(), painted)
    }

    private fun point(list: NativeReaderTextView, row: TextView, offset: Int, insideGlyph: Boolean): PointF {
        val layout = requireNotNull(row.layout)
        val line = layout.getLineForOffset(if (insideGlyph) offset else offset - 1)
        val x = when {
            insideGlyph -> (layout.getPrimaryHorizontal(offset) + layout.getPrimaryHorizontal(offset + 1)) / 2f
            layout.getLineForOffset(offset) == line -> layout.getPrimaryHorizontal(offset)
            else -> layout.getLineRight(line)
        }
        if (!insideGlyph) assertEquals(offset, layout.getOffsetForHorizontal(line, x))
        val localX = row.totalPaddingLeft + x - row.scrollX
        val localY = row.totalPaddingTop + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f - row.scrollY
        val visible = Rect()
        assertTrue(row.getLocalVisibleRect(visible))
        visible.offset(-row.scrollX, -row.scrollY)
        assertTrue(visible.contains(localX.toInt(), localY.toInt()))
        val rowPosition = IntArray(2).also(row::getLocationOnScreen)
        val listPosition = IntArray(2).also(list::getLocationOnScreen)
        val result = PointF(rowPosition[0] - listPosition[0] + localX, rowPosition[1] - listPosition[1] + localY)
        assertTrue("The caret must be in the exposed reading runway",
            result.x >= list.paddingLeft && result.x < list.width - list.paddingRight &&
                result.y >= list.paddingTop && result.y < list.height - list.paddingBottom)
        return result
    }

    private fun send(list: NativeReaderTextView, down: Long, action: Int, point: PointF): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        return try {
            list.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun await(deadline: Long, stage: String, ready: () -> Boolean) {
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready() && SystemClock.uptimeMillis() < deadline) return
            Thread.sleep(25)
        }
        error("Timed out waiting for $stage")
    }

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
            val unchanged = if (original == null || prior == null) original === prior else
                original.description.timestamp == prior.description.timestamp &&
                    original.description.label?.toString() == prior.description.label?.toString() &&
                    original.itemCount == prior.itemCount &&
                    (0 until prior.itemCount).all { plainItem(original, it) == plainItem(prior, it) }
            check(unchanged) { "Clipboard changed before the range test's first write" }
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
        const val SOURCE_SHA = "9988ef5e357a2663ebcde1de34afff5df16c5acaf2bd8f20963389507b572bc9"
        const val HEADING = "AllDoc trail guide"
        const val EXPECTED = "AllDoc trail guide\n\nWalk the coastal path from North cove"
        const val PROSE_START = 20
        const val RANGE_END = 57
        const val PROSE_END = RANGE_END - PROSE_START
        const val COVE_START = 47 - PROSE_START
    }
}
