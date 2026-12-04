package app.smallthingz.alldoc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.MarkdownBlock
import app.smallthingz.alldoc.core.MarkdownDocument
import app.smallthingz.alldoc.core.MarkdownTableCell
import app.smallthingz.alldoc.core.MarkdownTextProjection
import app.smallthingz.alldoc.state.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

class NativeMarkdownTablePanLifecycleTest {
    @Test fun panFollowsTableFragmentsThroughRecyclingAndZoom() {
        val document = MarkdownDocument.parse(buildString {
            append("| Long header ").append("W".repeat(100)).append(" | Value |\n|---|---|\n")
            repeat(100) { append("| ").append("wide content ".repeat(20)).append(it).append(" | Target |\n") }
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val position = AtomicReference(TextPosition())
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, value -> position.set(value) }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { _, _, _ -> },
                    ))
                    activity.setContentView(view)
                    view.bind(NativeReaderTextState(1, null, document, false, TextPosition(), Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { (view.adapter?.itemCount ?: 0) > 1 && firstTable(view)?.let { it.childCount > 0 && it.getChildAt(0).width > it.width + 200 } == true }
                scenario.onActivity { requireNotNull(firstTable(view)).scrollTo(200, 0) }
                await(scenario) { position.get().horizontalOffset >= 0 && firstTable(view)?.scrollX == 200 }
                val anchor = position.get().horizontalOffset
                scenario.onActivity { view.scrollToPosition(view.adapter!!.itemCount - 1) }
                await(scenario) { view.findViewHolderForAdapterPosition(view.adapter!!.itemCount - 1) != null && firstTable(view)?.scrollX == 200 }
                scenario.onActivity { view.scrollToPosition(0) }
                await(scenario) { view.findViewHolderForAdapterPosition(0) != null && firstTable(view)?.scrollX == 200 }
                scenario.onActivity {
                    val zoom = view.createAccessibilityNodeInfo().actionList.first { it.label == "Zoom in" }.id
                    assertTrue(view.performAccessibilityAction(zoom, null))
                }
                await(scenario) { position.get().zoom > 1f && (firstTable(view)?.scrollX ?: 0) > 0 }
                assertEquals("Zoom retains the horizontal source column", anchor, position.get().horizontalOffset)
            } finally {
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private val header = "W".repeat(112)

    private fun twoFragments() = MarkdownDocument.parse(buildString {
        append("| Row | ").append(header).append(" |\n|---|---|\n")
        repeat(127) { append("| r$it | **Target_$it** |\n") }
    })

    // Capture one list view in the prepared chunks and observe reads through document.blocks
    // separately. Both expose the parser's original cell values.
    private class BindReads(parsed: MarkdownDocument) {
        private val armed = AtomicBoolean()
        private val blocks = AtomicInteger()
        private val cells = AtomicInteger()
        private val measured = parsed.blocks.map { block ->
            block.copy(tableCells = TableReadList(block.tableCells) { cells.incrementAndGet() })
        }
        private val lookups = Array(parsed.blocks.size) { AtomicBoolean() }
        val pauseNextRemote = AtomicBoolean()
        val remoteEntered = CountDownLatch(1)
        val releaseRemote = CountDownLatch(1)
        private val fragments = parsed.blocks.mapIndexed { part, block ->
            val source = block.tableCells
            block.copy(tableCells = object : AbstractList<MarkdownTableCell>() {
                override val size get() = source.size
                // Header styling iterates. projectMarkdownTable also looks up the next cell by index.
                override fun iterator() = source.iterator()
                override fun get(index: Int): MarkdownTableCell {
                    if (armed.get()) lookups[part].set(true)
                    if (part == 0 && pauseNextRemote.compareAndSet(true, false)) {
                        check(Looper.myLooper() != Looper.getMainLooper())
                        remoteEntered.countDown()
                        check(releaseRemote.await(40, TimeUnit.SECONDS))
                    }
                    return source[index]
                }
            })
        }
        val document = parsed.copy(blocks = object : AbstractList<MarkdownBlock>() {
            override val size get() = parsed.blocks.size
            override fun get(index: Int): MarkdownBlock {
                if (!armed.get()) return fragments[index]
                blocks.incrementAndGet()
                return measured[index]
            }
        })

        fun begin() {
            blocks.set(0)
            cells.set(0)
            lookups.forEach { it.set(false) }
            armed.set(true)
        }

        fun assertSingleScan(vararg projected: Int) {
            armed.set(false)
            assertEquals(projected.toSet(), lookups.indices.filter { lookups[it].get() }.toSet())
            assertEquals(measured.size, blocks.get())
            assertEquals(measured.sumOf { it.tableCells.size }, cells.get())
        }
    }

    private fun tableAt(view: NativeReaderTextView, index: Int) =
        view.findViewHolderForAdapterPosition(index)?.itemView as? HorizontalScrollView

    private fun rowAt(view: NativeReaderTextView, index: Int) = tableAt(view, index)?.getChildAt(0) as? TextView

    private fun projected(row: TextView?) = row != null && row.layout != null && !row.isLayoutRequested &&
        MarkdownTextProjection.FSI in row.text && row.error == null

    @Test fun newlyBoundSiblingRestoresThePannedGlyphAndCopiesProjectedCells() {
        val parsed = twoFragments()
        val (a, b) = parsed.blocks
        val chunks = readerTextChunks(parsed.plainText, parsed, 2400)
        assertEquals(listOf(a.start, b.start), chunks.map { it.start })
        assertTrue(a.start < b.start)
        assertEquals(a.horizontalGroupStart, b.horizontalGroupStart)
        val reads = BindReads(parsed)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val position = AtomicReference(TextPosition())
        lateinit var view: NativeReaderTextView
        launchReaderTestActivity().use { scenario ->
            try {
                scenario.onActivity { activity ->
                    view = NativeReaderTextView(activity, scope, NativeReaderTextCallbacks(
                        onPosition = { _, saved -> position.set(saved) }, onScrollEnd = {}, onLink = { _, _ -> },
                        onSearchResult = { _, _, _ -> },
                    ))
                    view.itemAnimator = null
                    view.layoutManager!!.isItemPrefetchEnabled = false
                    // Each 64-row fragment is taller than the window, even on a large tablet.
                    activity.setContentView(view, ViewGroup.LayoutParams(360, 160))
                    view.bind(NativeReaderTextState(1, null, reads.document, false, TextPosition(),
                        Color.BLACK, Color.WHITE, "", true))
                }
                await(scenario) { projected(rowAt(view, 0)) }
                lateinit var previous: CharSequence
                scenario.onActivity {
                    assertNull(tableAt(view, 1))
                    assertEquals(-1, position.get().horizontalOffset)
                    previous = requireNotNull(rowAt(view, 0)).text
                    reads.begin()
                    view.adapter!!.notifyItemChanged(0, Unit)
                }
                await(scenario) { rowAt(view, 0)?.let { it.text !== previous && projected(it) } == true }
                var ordinaryInset = 0
                scenario.onActivity {
                    reads.assertSingleScan(0) // Current fragment only.
                    val row = requireNotNull(rowAt(view, 0))
                    ordinaryInset = row.paddingLeft
                    assertTrue(row.paddingRight > 2)
                    // Keep text width and shaping fixed. Moving the inset only on A makes
                    // B's restored origin distinguishable from the group's retained pan.
                    row.setPadding(ordinaryInset + row.paddingRight, row.paddingTop, 0, row.paddingBottom)
                }
                await(scenario) { projected(rowAt(view, 0)) }
                lateinit var saved: TextPosition
                var expectedX = 0
                var panX = 0
                scenario.onActivity {
                    val row = requireNotNull(rowAt(view, 0))
                    val offset = row.text.indexOf(header)
                    assertTrue(offset >= 0)
                    val glyph = offset + 12
                    val layout = requireNotNull(row.layout)
                    assertEquals(0, layout.getLineForOffset(glyph))
                    val first = layout.getPrimaryHorizontal(glyph)
                    val next = layout.getPrimaryHorizontal(glyph + 1)
                    val inner = (first + .25f * (next - first)).roundToInt()
                    expectedX = ordinaryInset + inner
                    panX = row.paddingLeft + inner
                    val table = requireNotNull(tableAt(view, 0))
                    assertTrue(panX in 1..(row.width - table.width))
                    table.scrollTo(panX, 0)
                    saved = position.get()
                    val canonical = a.start + a.content.text.indexOf(header) + 12
                    assertEquals(canonical, saved.horizontalOffset)
                    assertTrue(saved.horizontalOffset in a.start until a.start + a.content.text.length)
                    assertTrue(abs(saved.horizontalFraction) > 0f)
                    assertEquals(panX, table.scrollX)
                    assertNull(tableAt(view, 1))
                    reads.begin()
                    (view.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(1, 0)
                }
                await(scenario) {
                    projected(rowAt(view, 1)) && tableAt(view, 1)?.let { abs(it.scrollX - expectedX) <= 1 } == true
                }
                scenario.onActivity { activity ->
                    reads.assertSingleScan(1, 0) // B's bind, including restoration from remote A.
                    val row = requireNotNull(rowAt(view, 1))
                    val table = requireNotNull(tableAt(view, 1))
                    assertEquals(ordinaryInset, row.paddingLeft)
                    assertNotEquals(panX, table.scrollX)
                    assertEquals(saved.horizontalOffset, position.get().horizontalOffset)
                    assertEquals(saved.horizontalFraction, position.get().horizontalFraction, 0f)
                    assertNull(ViewCompat.getStateDescription(row))
                    assertCanonicalCopy(activity, view, row, b, parsed.plainText)
                }
                checkReplacement(scenario, view, scope, reads, parsed, saved)
            } finally {
                reads.releaseRemote.countDown()
                scenario.onActivity { view.dispose() }
                scope.cancel()
            }
        }
    }

    private fun assertCanonicalCopy(activity: ReaderTestActivity, view: NativeReaderTextView, row: TextView,
        b: MarkdownBlock, source: String) {
        val first = b.tableCells[0]
        val second = b.tableCells[1]
        val left = source.substring(first.start, first.end)
        val right = source.substring(second.start, second.end)
        val display = row.text as Spanned
        val leftAt = display.indexOf(left)
        val rightAt = display.indexOf(right)
        assertTrue(leftAt >= 0 && rightAt > leftAt + left.length)
        assertTrue(display.getSpans(rightAt, rightAt + right.length, StyleSpan::class.java)
            .any { it.style and Typeface.BOLD != 0 })
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, leftAt + 1)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, rightAt + right.length - 1)
        }
        val guard = TableClipboardGuard(activity, view, row) { rowAt(view, 1) }
        val expected = source.substring(first.start + 1, second.end - 1)
        fun copy(): Boolean {
            guard.assertOwner()
            assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection))
            return row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null)
        }
        guard.perform(expected) {
            // Rejecting a nested scope must neither run its body nor erase the outer marker.
            var nestedRan = false
            assertThrows(IllegalStateException::class.java) {
                view.withSelectionCopyMarkerForTest(UUID.randomUUID().toString()) { nestedRan = true }
            }
            assertFalse("Nested action must not run", nestedRan)
            copy()
        }
        assertCopyOwnershipControls(guard, expected, ::copy)
    }

    /** Local table fixture transaction, sharing the accepted Pages ownership/readback primitives. */
    private class TableClipboardGuard(private val activity: ReaderTestActivity,
        private val view: NativeReaderTextView, private val row: TextView, private val currentRow: () -> TextView?) {
        private val root = activity.window.decorView
        private val token = requireNotNull(root.applicationWindowToken)
        private val viewContext = view.context
        private val rowContext = row.context
        private val source = row.text.toString()
        private val clipboard = requireNotNull(rowContext.getSystemService(ClipboardManager::class.java))

        fun assertOwner() {
            check(Looper.myLooper() == Looper.getMainLooper())
            activity.verifyTestDisplay()
            check(!activity.isFinishing && !activity.isDestroyed && activity.window.decorView === root &&
                root.hasWindowFocus() && root.applicationWindowToken === token &&
                view.isAttachedToWindow && row.isAttachedToWindow && view.rootView === root && row.rootView === root &&
                view.hasWindowFocus() && row.applicationWindowToken === token && currentRow() === row &&
                view.context === viewContext && row.context === rowContext && row.text.toString() == source &&
                rowContext.getSystemService(ClipboardManager::class.java) === clipboard &&
                viewContext.getSystemService(Context.CLIPBOARD_SERVICE) === clipboard)
        }

        private fun marker(clip: ClipData?) = clip?.description?.extras?.getString(NATIVE_READER_COPY_TEST_MARKER)
        private fun plain(clip: ClipData?, label: String): Boolean {
            if (clip == null || clip.itemCount != 1) return false
            val item = clip.getItemAt(0)
            return clip.description.label?.toString() == label && clip.description.mimeTypeCount == 1 &&
                clip.description.getMimeType(0) == "text/plain" && item.uri == null && item.intent == null &&
                item.htmlText == null && item.text != null
        }
        private fun matches(clip: ClipData?, label: String, text: String) =
            plain(clip, label) && clip?.getItemAt(0)?.text?.toString() == text
        private fun marked(label: String, text: String, marker: String) = ClipData.newPlainText(label, text).apply {
            description.extras = PersistableBundle().apply { putString(NATIVE_READER_COPY_TEST_MARKER, marker) }
        }
        fun snapshot(): ClipData? {
            assertOwner()
            val clip = clipboard.primaryClip
            check(clip != null || !clipboard.hasPrimaryClip()) { "Original clipboard is not safely readable" }
            check(clip == null || clip.itemCount > 0 && clip.description.hasMimeType("text/plain") &&
                (0 until clip.itemCount).all {
                    val item = clip.getItemAt(it)
                    item.uri == null && item.intent == null && item.text != null
                }) { "A restorable plain-text original is required" }
            return clip
        }
        private fun unchanged(before: ClipData?, current: ClipData?) =
            nativeTestSameRestorableClip(before, current) && before?.description?.timestamp == current?.description?.timestamp &&
                marker(before) == marker(current) && (current != null || !clipboard.hasPrimaryClip())
        fun assertRestored(original: ClipData?) {
            assertOwner()
            val current = clipboard.primaryClip
            check(nativeTestSameRestorableClip(original, current) && marker(original) == marker(current) &&
                (current != null || !clipboard.hasPrimaryClip())) { "Original clipboard was not restored" }
        }
        private fun restore(original: ClipData?) {
            assertOwner()
            if (original == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(original)
            assertRestored(original)
        }

        fun perform(expected: String, onOriginal: (ClipData?) -> Unit = {}, copy: (String) -> Boolean) {
            val original = snapshot()
            onOriginal(original)
            val sentinel = "alldoc-table-${UUID.randomUUID()}"
            val sentinelMarker = UUID.randomUUID().toString()
            val copyMarker = UUID.randomUUID().toString()
            var attempted = false
            var sentinelTime: Long? = null
            var resultTime: Long? = null
            var failure: Throwable? = null
            try {
                assertOwner()
                check(unchanged(original, clipboard.primaryClip)) { "Clipboard changed before the first write" }
                attempted = true
                clipboard.setPrimaryClip(marked(sentinel, sentinel, sentinelMarker))
                assertOwner()
                val sent = requireNotNull(clipboard.primaryClip)
                check(marker(sent) == sentinelMarker && matches(sent, sentinel, sentinel)) { "Sentinel was replaced" }
                val writtenAt = sent.description.timestamp
                sentinelTime = writtenAt
                val copied = view.withSelectionCopyMarkerForTest(copyMarker) { copy(copyMarker) }
                assertOwner()
                val result = clipboard.primaryClip
                val observed = result?.takeIf { marker(it) == copyMarker }?.description?.timestamp
                resultTime = observed
                if (!copied || observed == null || observed < writtenAt || !matches(result, "Document text", expected))
                    fail("Copy must publish the exact marked authored range: " +
                        nativeTestRangeCopyReadback(copied, result, sentinel, writtenAt, expected))
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                if (attempted) try {
                    assertOwner()
                    val current = clipboard.primaryClip
                    val time = current?.description?.timestamp
                    val ownSentinel = marker(current) == sentinelMarker && matches(current, sentinel, sentinel) &&
                        time != null && (sentinelTime == null || time == sentinelTime)
                    val writtenAt = sentinelTime
                    val ownResult = marker(current) == copyMarker && plain(current, "Document text") && time != null &&
                        (writtenAt == null || time >= writtenAt) && (resultTime == null || time == resultTime)
                    check(ownSentinel || ownResult) { "Clipboard ownership changed; current contents preserved" }
                    restore(original)
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: throw cleanup
                }
            }
        }

        /** This control owns its injected clip independently; it never restores over a real foreign writer. */
        fun assertForeignWritePreserved(expected: String, copy: () -> Boolean) {
            var original: ClipData? = null
            var captured = false
            val foreignMarker = UUID.randomUUID().toString()
            var attempted = false
            var foreignTime: Long? = null
            var failure: Throwable? = null
            try {
                val rejected = assertThrows(AssertionError::class.java) {
                    perform(expected, onOriginal = { original = it; captured = true }) { actualMarker ->
                        check(copy())
                        assertOwner()
                        val ownCopy = requireNotNull(clipboard.primaryClip)
                        check(plain(ownCopy, "Document text") && marker(ownCopy) == actualMarker &&
                            ownCopy.getItemAt(0).text.toString() == expected)
                        // Same label/text is intentionally insufficient ownership for the inner transaction.
                        assertOwner()
                        check(unchanged(ownCopy, clipboard.primaryClip)) { "Clipboard changed before control write" }
                        attempted = true
                        clipboard.setPrimaryClip(marked("Document text", expected, foreignMarker))
                        assertOwner()
                        val injected = requireNotNull(clipboard.primaryClip)
                        check(marker(injected) == foreignMarker && matches(injected, "Document text", expected))
                        foreignTime = injected.description.timestamp
                        true
                    }
                }
                check(rejected.message?.startsWith("Copy must publish") == true)
                check(rejected.suppressed.any { it.message == "Clipboard ownership changed; current contents preserved" })
                assertOwner()
                val preserved = clipboard.primaryClip
                check(marker(preserved) == foreignMarker && matches(preserved, "Document text", expected) &&
                    preserved?.description?.timestamp == foreignTime) { "Inner cleanup overwrote the foreign control" }
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                if (attempted) try {
                    assertOwner()
                    val current = clipboard.primaryClip
                    val time = current?.description?.timestamp
                    check(marker(current) == foreignMarker && matches(current, "Document text", expected) &&
                        time != null && (foreignTime == null || time == foreignTime)) {
                        "Control lost clipboard ownership; actual foreign contents preserved"
                    }
                    restore(original)
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: throw cleanup
                }
            }
            check(captured)
            assertRestored(original)
        }
    }

    private fun assertCopyOwnershipControls(guard: TableClipboardGuard, expected: String, copy: () -> Boolean) {
        val original = guard.snapshot()
        // False/no-write and claimed-success/no-write must fail, yet restore the owned sentinel.
        for (reported in listOf(false, true)) {
            val rejected = assertThrows(AssertionError::class.java) { guard.perform(expected) { reported } }
            check(rejected.message?.startsWith("Copy must publish") == true && rejected.suppressed.isEmpty())
            guard.assertRestored(original)
        }
        val beforeWrite = IllegalStateException("control before actual Copy")
        assertSame(beforeWrite, assertThrows(IllegalStateException::class.java) {
            guard.perform(expected) { throw beforeWrite }
        })
        check(beforeWrite.suppressed.isEmpty())
        guard.assertRestored(original)
        val afterWrite = IllegalStateException("control after actual Copy")
        assertSame(afterWrite, assertThrows(IllegalStateException::class.java) {
            guard.perform(expected) { check(copy()); throw afterWrite }
        })
        check(afterWrite.suppressed.isEmpty())
        guard.assertRestored(original)
        guard.assertForeignWritePreserved(expected, copy)
        guard.assertRestored(original)
        // An exception/rejected nested action must not leave the one-shot marker installed.
        guard.perform(expected) { copy() }
        guard.assertRestored(original)
    }

    private fun checkReplacement(scenario: ActivityScenario<ReaderTestActivity>, view: NativeReaderTextView,
        scope: CoroutineScope, reads: BindReads, parsed: MarkdownDocument, saved: TextPosition) {
        val (a, b) = parsed.blocks
        // All cells still measure. Only projection of A encounters the backward source range.
        val reversed = a.copy(tableCells = listOf(a.tableCells[1], a.tableCells[0]) + a.tableCells.drop(2))
        val remote = NativeReaderTextState(2, null, parsed.copy(blocks = listOf(reversed, b)), false,
            saved.copy(offset = b.start), Color.BLACK, Color.WHITE, "", true)
        val owner = requireNotNull(scope.coroutineContext[Job])
        lateinit var before: Set<Job>
        scenario.onActivity {
            assertNull(tableAt(view, 0))
            before = owner.children.toSet()
            reads.pauseNextRemote.set(true)
            view.adapter!!.notifyItemChanged(1, Unit)
        }
        assertTrue("B's worker must reach remote A", reads.remoteEntered.await(20, TimeUnit.SECONDS))
        lateinit var displaced: List<Job>
        scenario.onActivity {
            displaced = owner.children.filter { it !in before }.toList()
            assertTrue(displaced.isNotEmpty())
            view.bind(remote)
        }
        val warning = "Table shown as plain text because its layout could not be rendered."
        await(scenario) { rowAt(view, 1)?.error?.toString() == warning }
        reads.releaseRemote.countDown()
        await(scenario) { displaced.all { it.isCompleted } }
        scenario.onActivity {
            val row = requireNotNull(rowAt(view, 1))
            assertEquals(b.content.text, row.text.toString())
            assertEquals(warning, row.error?.toString())
            assertEquals(warning, ViewCompat.getStateDescription(row)?.toString())
            // Same malformed document and valid B, without the remote anchor.
            view.bind(remote.copy(documentKey = 3, position = TextPosition(offset = b.start)))
        }
        await(scenario) { projected(rowAt(view, 1)) }
        scenario.onActivity {
            val row = requireNotNull(rowAt(view, 1))
            assertNull(ViewCompat.getStateDescription(row))
            assertTrue("Target_63" in row.text)
        }
    }

    private fun firstTable(view: View): HorizontalScrollView? {
        if (view is HorizontalScrollView && view.isShown) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) firstTable(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            assertTrue("Timed out waiting for table pan", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }
}
