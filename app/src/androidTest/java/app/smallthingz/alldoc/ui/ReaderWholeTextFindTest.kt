package app.smallthingz.alldoc.ui

import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.core.TexSource
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real source admission, disk-backed session and native Find; no full-document String fixture. */
@RunWith(AndroidJUnit4::class)
class ReaderWholeTextFindTest {
    @Test fun completeSourceFindReachesTailAndWrapsWithBoundedAccessiblePages() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "complete-source.tex")
            source.bufferedWriter().use { output ->
                repeat(8_500) { line ->
                    output.append("% Source line ").append(line.toString()).append(" ")
                    output.append("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
                    when (line) {
                        0 -> output.append(" HEAD wholefindNeedle")
                        4_250 -> output.append(" MIDDLE wholefindNeedle")
                        8_499 -> output.append(" TAIL_END wholefindNeedle")
                    }
                    output.append('\n')
                }
            }
            assertTrue("Tail must be beyond the old successful 512 KiB excerpt", source.length() > 512 * 1024)
            val originalBytes = source.length()
            val originalHash = sourceDigest(source)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source), mimeHint = TexSource.MIME) }
            launchReaderTestActivity().use { scenario ->
                val ui = Screen(fixture, scenario)
                ui.attach()
                ui.awaitReady()
                ui.openFind()
                ui.setQuery("wholefindNeedle")
                ui.assertBoundedPages(count = "1 / 3")
                ui.click("Previous match")
                ui.assertBoundedPages(count = "3 / 3", marker = "TAIL_END", pastFirstPage = true)
                assertTrue(ui.highlighted())
                ui.click("Close search")
                ui.await("Closing tail Find did not retain the page reader") { !ui.hasQueryField() }
                ui.copyTailRange(source, originalHash, originalBytes, "TAIL_END wholefindNeedle")
                assertEquals("Tail selection must not change source length", originalBytes, source.length())
                assertEquals("Tail selection must not change source bytes", originalHash, sourceDigest(source))
                ui.assertBoundedPages()
                // Close clears the query; restore it and the last-match visit before
                // retaining the original next-to-head wrap assertion.
                ui.openFind()
                ui.setQuery("wholefindNeedle")
                ui.await("Reopened Find did not restore all three matches") { ui.count("1 / 3") }
                ui.click("Previous match")
                ui.assertBoundedPages(count = "3 / 3", marker = "TAIL_END", pastFirstPage = true)
                assertTrue(ui.highlighted())
                ui.click("Next match")
                ui.assertBoundedPages(count = "1 / 3", marker = "HEAD wholefindNeedle")
                ui.click("Close search")
                ui.await("Closing Find did not retain the page reader") { !ui.hasQueryField() }
                fixture.act {
                    assertFalse(it.textMode)
                    assertNull("Complete source may not materialize the old text utility", it.text)
                    it.setTextMode(true)
                    assertFalse("The old whole-String utility is unavailable for disk-backed text", it.textMode)
                }
            }
            assertEquals("Find wrap must preserve source length", originalBytes, source.length())
            assertEquals("Find wrap must preserve source bytes", originalHash, sourceDigest(source))
        }

    @Test fun replacementQueryAndDocumentRejectRetainedNavigationAfterBackgrounding() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val first = File(fixture.context.root, "first.tex")
            first.bufferedWriter().use { output ->
                repeat(300) { output.append("% firstNeedle payload ").append(it.toString()).append('\n') }
            }
            val replacement = File(fixture.context.root, "second.tex").apply {
                writeText("\\section{Independent document}\nsecondNeedle\n")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(first)) }
            launchReaderTestActivity().use { scenario ->
                val ui = Screen(fixture, scenario)
                ui.attach()
                ui.awaitReady()
                ui.openFind()
                ui.setQuery("firstNeedle")
                ui.await("Initial complete search did not settle") { ui.count("1 / 300") }
                val previousQueryNext = ui.action("Next match")
                ui.setQuery("absent phrase")
                scenario.onActivity { previousQueryNext() }
                ui.await("A retained previous-query callback published old hits") { ui.count("No matches") }
                assertFalse(ui.highlighted())
                ui.setQuery("firstNeedle")
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                ui.await("Complete Find did not resume after its lifecycle owner returned") { ui.count("1 / 300") }
                val previousDocumentNext = ui.action("Next match")
                var replacementIdentity = -1L
                fixture.act {
                    it.open(Uri.fromFile(replacement))
                    replacementIdentity = it.documentId
                    // Invoke before the host has rebound; model identity must reject the old action.
                    previousDocumentNext()
                    assertEquals(replacementIdentity, it.documentId)
                    assertEquals(Uri.fromFile(replacement), it.source)
                }
                ui.awaitReady(replacement.name)
                ui.await("Previous document's search survived replacement") { !ui.hasQueryField() }
                scenario.onActivity { previousDocumentNext() }
                fixture.act {
                    assertEquals(replacementIdentity, it.documentId)
                    assertEquals(0, it.page)
                    assertNull(it.text)
                }
                ui.openFind()
                ui.setQuery("secondNeedle")
                ui.await("New document search was contaminated by previous hits") { ui.count("1 / 1") }
                ui.assertBoundedPages()
            }
        }

    @Test fun crossPageLiteralAndWhitespaceMatchesRemainCountedWithoutTextFallback() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val splitWord = File(fixture.context.root, "split-word.tex")
            splitWord.bufferedWriter().use { output ->
                // No nearby natural boundary: this long token must use the bounded fallback.
                output.append('%').append("x".repeat(2043)).append("cross boundary\nEnd of source\n")
            }
            val splitWhitespace = File(fixture.context.root, "split-whitespace.tex")
            splitWhitespace.bufferedWriter().use { output ->
                repeat(31) { output.append("% line ").append(it.toString()).append('\n') }
                output.append(" \n\n End of source")
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(splitWord)) }
            launchReaderTestActivity().use { scenario ->
                val ui = Screen(fixture, scenario)
                ui.attach()
                ui.awaitReady()
                fixture.await { it.pageText[0]?.complete == true }
                fixture.act {
                    val page = requireNotNull(it.pageText[0]).text
                    val literal = "cross boundary"
                    val suffix = (1 until literal.length).lastOrNull { page.endsWith(literal.take(it)) }
                    assertNotNull("Fixture must put a measured prefix of the literal at the page boundary", suffix)
                    assertFalse("Fixture must require search across the actual page boundary", literal in page)
                }
                ui.openFind()
                ui.setQuery("cross boundary")
                ui.await("Literal spanning page boundaries was lost") { ui.count("1 / 1") }
                assertFalse(ui.count("Unavailable"))
                ui.assertBoundedPages()
                fixture.act { it.open(Uri.fromFile(splitWhitespace)) }
                ui.awaitReady(splitWhitespace.name)
                fixture.await { it.pageText[0]?.complete == true }
                fixture.act {
                    val page = requireNotNull(it.pageText[0]).text
                    assertTrue("Whitespace fixture must split after its first line break", page.endsWith(" \n"))
                    assertFalse("Complete whitespace match must cross the actual page boundary", " \n\n " in page)
                }
                ui.openFind()
                ui.setQuery(" \n\n ")
                ui.await("Whitespace-only literal must count, even without a painted glyph box") { ui.count("1 / 1") }
                assertFalse(ui.count("Unavailable"))
                assertFalse(ui.hasLabel("Search text instead"))
                ui.click("Next match")
                ui.await("Single whitespace match must remain cyclic") { ui.count("1 / 1") }
                ui.assertBoundedPages()
            }
        }

    private fun sourceDigest(source: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(8_192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    @Test fun tailGestureWitnessAllowsOnlyTheSameLogicalPageAfterHolderReplacement() {
        launchReaderTestActivity().use { scenario ->
            lateinit var pages: RecyclerView
            fun newAdapter(type: Int) = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = 1
                override fun getItemViewType(position: Int) = type
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                    object : RecyclerView.ViewHolder(View(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 160)
                    }) {}
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
            }
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                pages = RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    itemAnimator = null
                    adapter = newAdapter(0)
                }
                activity.setContentView(pages)
            }
            fun settledRow(): Pair<View, List<Any?>> {
                val deadline = SystemClock.uptimeMillis() + 5_000
                while (SystemClock.uptimeMillis() < deadline) {
                    var observed: Pair<View, List<Any?>>? = null
                    scenario.onActivity {
                        if (pages.hasPendingAdapterUpdates() || pages.isComputingLayout) return@onActivity
                        val row = pages.layoutManager?.findViewByPosition(0) ?: return@onActivity
                        tailGestureAncestry(pages, 0, row)?.let { observed = row to it }
                    }
                    observed?.let { return it }
                    SystemClock.sleep(20)
                }
                error("Fixture did not lay out a current RecyclerView holder")
            }
            val (first, settled) = settledRow()
            scenario.onActivity { pages.adapter = newAdapter(1) }
            val (replacement, current) = settledRow()
            assertNotSame(first, replacement)
            assertEquals("Same logical page and geometry must survive holder replacement", settled, current)
            scenario.onActivity {
                assertNull("The retired holder is not a current page", tailGestureAncestry(pages, 0, first))
                assertNull("A different adapter position is not the same page", tailGestureAncestry(pages, 1, replacement))
                replacement.translationY = 2f
                assertNotEquals("A current holder with changed geometry cannot pass the witness", current,
                    requireNotNull(tailGestureAncestry(pages, 0, replacement)))
            }
        }
    }

    private class Screen(
        private val fixture: ReaderPersistenceTest.Fixture,
        private val scenario: ActivityScenario<ReaderTestActivity>,
    ) {
        private lateinit var route: NativeReaderDocumentRoute
        fun attach() = scenario.onActivity { activity ->
            route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
            activity.setContentView(route.view)
            activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
            activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) { route.dispose() }
            })
            route.bind(true)
        }
        fun awaitReady(title: String? = null) = fixture.await {
            !it.loading && !it.pageLoading && it.bitmap != null && it.info?.let { info ->
                info.format == TexSource.FORMAT && info.windowedText
            } == true &&
                (title == null || it.currentTitle == title)
        }
        private fun <T> inspect(read: (List<View>) -> T): T {
            var result: T? = null
            scenario.onActivity { result = read(visible(route.view)) }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
        fun hasQueryField(label: String = "Find in document") = inspect { views -> views.any {
            it is EditText && it.contentDescription == label
        } }
        fun hasLabel(label: String) = inspect { views -> views.any {
            it.contentDescription == label || it is TextView && it.text.toString() == label
        } }
        fun count(value: String) = inspect { views -> views.any { it is TextView && it.text.toString() == value } }
        fun highlighted() = inspect { views -> views.any { ViewCompat.getStateDescription(it) == "Ready, match highlighted" } }
        fun action(label: String): () -> Boolean {
            var target: View? = null
            scenario.onActivity { target = visible(route.view).firstOrNull { it.contentDescription == label && it.isClickable } }
            val view = requireNotNull(target) { "Missing $label action" }
            return { view.performClick() }
        }
        fun click(label: String) {
            val action = action(label)
            scenario.onActivity { assertTrue(action()) }
        }
        fun openFind(fieldLabel: String = "Find in document") {
            click("Find")
            await("$fieldLabel field did not attach") { hasQueryField(fieldLabel) }
        }
        fun setQuery(value: String, fieldLabel: String = "Find in document") = scenario.onActivity {
            val field = visible(route.view).filterIsInstance<EditText>().first { it.contentDescription == fieldLabel }
            field.setText(value)
        }
        fun copyTailRange(source: File, sourceHash: String, sourceBytes: Long, expected: String) {
            val reader = fixture.reader
            lateinit var pages: NativeReaderPages
            var epoch = -1L
            var pageIndex = -1
            await("Original tail page did not settle for mounted selection") {
                var ready = false
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    assertNull(reader.error)
                    val page = reader.pageText.entries.singleOrNull { expected in it.value.text }
                    val view = visible(route.view).filterIsInstance<NativeReaderPages>().singleOrNull()
                    ready = reader.documentHash == sourceHash && reader.source == Uri.fromFile(source) &&
                        !reader.loading && !reader.pageLoading && page != null && page.key > 0 &&
                        view != null && !view.isLayoutRequested && view.hasWindowFocus() &&
                        view.pageGeometry(page.key) != null && view.displayedPageBitmap(page.key) != null
                    if (ready) {
                        pages = requireNotNull(view)
                        pageIndex = requireNotNull(page).key
                        epoch = reader.documentId
                    }
                }
                ready
            }
            fun owner(activity: ReaderTestActivity) {
                activity.verifyTestDisplay()
                assertTrue(activity.window.decorView.hasWindowFocus())
                assertSame(activity.window.decorView, pages.rootView)
                assertTrue(pages.isAttachedToWindow && pages.isShown)
                assertEquals(epoch, reader.documentId)
                assertEquals(Uri.fromFile(source), reader.source)
                assertEquals(sourceHash, reader.documentHash)
                assertNull(reader.error)
                assertTrue(reader.info?.windowedText == true)
                assertFalse(reader.textMode || reader.horizontalPages)
                assertNull("Copy may not create a whole-file text fallback", reader.text)
                assertTrue(reader.pageText.size <= 3)
                assertTrue(reader.pageText.values.all { it.text.length <= 2_048 })
                val text = requireNotNull(reader.pageText[pageIndex])
                val start = text.text.indexOf(expected)
                assertTrue(start >= 0 && start == text.text.lastIndexOf(expected))
                // This fixture is ASCII with one final LF: bind the measured range
                // to the original file's actual tail, not another cached page.
                assertEquals(sourceBytes - expected.length.toLong() - 1L,
                    requireNotNull(text.sourceStart) + start)
                assertSame(requireNotNull(reader.pageImages[pageIndex]).bitmap, pages.displayedPageBitmap(pageIndex))
            }
            fun point(trailing: Boolean): PointF {
                val text = requireNotNull(reader.pageText[pageIndex])
                val start = text.text.indexOf(expected)
                val offset = if (trailing) start + expected.length - 1 else start
                val glyph = text.glyphs.single { it.start == offset && it.end == offset + 1 }
                assertFalse(glyph.resolvedRtl == true)
                val row = requireNotNull(pages.layoutManager?.findViewByPosition(pageIndex))
                val geometry = requireNotNull(pages.pageGeometry(pageIndex))
                val point = geometry.itemAt(glyph.left + (glyph.right - glyph.left) * if (trailing) .9f else .5f,
                    (glyph.top + glyph.bottom) / 2f * geometry.fullHeight)
                point.offset(row.left.toFloat(), row.top.toFloat())
                val origin = IntArray(2).also(pages::getLocationInWindow)
                val x = origin[0] + point.x
                val y = origin[1] + point.y
                assertTrue(requireNotNull(nativeTestBounds(pages)).contains(x, y))
                assertTrue(requireNotNull(nativeTestBounds(row)).contains(x, y))
                val chrome = visible(route.view).filterIsInstance<NativeDocumentChrome>().single()
                for (gravity in listOf(Gravity.TOP, Gravity.BOTTOM)) {
                    val bar = readerChromeBar(chrome, gravity)
                    if (bar.isShown) assertFalse("Tail selection must not hit reader chrome",
                        requireNotNull(nativeTestBounds(bar)).contains(x, y))
                }
                return point
            }
            // Same read-only selection inspection convention as NativePageSelectionInteractionTest.
            // Never write the field or invoke a controller mutation: touch remains the only selector.
            val selectionField = NativeReaderPages::class.java.getDeclaredField("selection").apply { isAccessible = true }
            fun releasedRangeMatches(): Boolean {
                val controller = selectionField.get(pages) as? NativePageSelectionController ?: return false
                val range = controller.selection ?: return false
                val text = reader.pageText[pageIndex] ?: return false
                val start = text.text.indexOf(expected)
                return start >= 0 && controller.endpointActionsReady && controller.canCopy &&
                    !controller.multiplePages && range.page == pageIndex && range.cachedPage === text &&
                    range.startOffset == start && range.endOffset == start + expected.length &&
                    range.text == expected && controller.copyText == expected &&
                    nativeTestAction(pages, "Copy selected text") != null
            }
            fun settledGeometry(): List<Any?>? {
                val insets = ViewCompat.getRootWindowInsets(route.view) ?: return null
                if (insets.isVisible(WindowInsetsCompat.Type.ime()) ||
                    insets.getInsets(WindowInsetsCompat.Type.ime()).bottom != 0 ||
                    pages.scrollState != RecyclerView.SCROLL_STATE_IDLE || pages.isComputingLayout ||
                    pages.hasPendingAdapterUpdates()) return null
                val row = pages.layoutManager?.findViewByPosition(pageIndex) ?: return null
                val ancestry = tailGestureAncestry(pages, pageIndex, row) ?: return null
                val bitmap = reader.pageImages[pageIndex]?.bitmap ?: return null
                val paintedPose = pages.displayedPagePose(pageIndex) ?: return null
                if (bitmap.isRecycled || pages.displayedPageBitmap(pageIndex) !== bitmap ||
                    paintedPose != reader.viewport) return null
                val geometry = pages.pageGeometry(pageIndex) ?: return null
                return listOf(geometry.copy(source = RectF(geometry.source)), reader.viewport,
                    paintedPose, insets.getInsets(WindowInsetsCompat.Type.systemBars()),
                    ancestry, point(false), point(true))
            }
            var previousGeometry: List<Any?>? = null
            var committedGeometry: List<Any?>? = null
            var preDrawFailure: Throwable? = null
            val preDraw = ViewTreeObserver.OnPreDrawListener {
                try {
                    val current = settledGeometry()
                    committedGeometry = current?.takeIf { it == previousGeometry }
                    previousGeometry = current
                    pages.postInvalidateOnAnimation()
                } catch (failure: Throwable) { preDrawFailure = failure }
                true
            }
            scenario.onActivity {
                pages.viewTreeObserver.addOnPreDrawListener(preDraw)
                pages.postInvalidateOnAnimation()
            }
            var settlementFailure: Throwable? = null
            try {
                await("Tail viewport must settle across two pre-draws before touch") {
                    var settled = false
                    var observedFailure: Throwable? = null
                    scenario.onActivity { activity ->
                        observedFailure = preDrawFailure
                        if (observedFailure == null) {
                            owner(activity)
                            settled = committedGeometry != null && settledGeometry() == committedGeometry
                        }
                    }
                    // Propagate the captured callback failure on the test thread.
                    observedFailure?.let { throw it }
                    settled
                }
            } catch (failure: Throwable) {
                settlementFailure = failure
                throw failure
            } finally {
                try {
                    scenario.onActivity {
                        if (pages.viewTreeObserver.isAlive) pages.viewTreeObserver.removeOnPreDrawListener(preDraw)
                    }
                } catch (cleanupFailure: Throwable) {
                    val primary = settlementFailure
                    if (primary == null) throw cleanupFailure
                    if (primary !== cleanupFailure) primary.addSuppressed(cleanupFailure)
                }
            }
            val gestureGeometry = requireNotNull(committedGeometry)
            fun gestureOwner(activity: ReaderTestActivity) {
                owner(activity)
                assertEquals("Tail geometry moved after settlement", gestureGeometry, settledGeometry())
            }
            var down = 0L
            var held = false
            var last = PointF()
            fun send(action: Int, position: PointF) {
                last = position
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position.x, position.y, 0)
                try { assertTrue(pages.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            try {
                scenario.onActivity { activity ->
                    gestureOwner(activity)
                    assertNull("Find must not supply a preinstalled Copy selection", nativeTestAction(pages, "Copy selected text"))
                    down = SystemClock.uptimeMillis()
                    held = true
                    send(MotionEvent.ACTION_DOWN, point(false))
                }
                await("Held tail word did not expose ordinary selection") {
                    var selected = false
                    scenario.onActivity { activity ->
                        gestureOwner(activity)
                        selected = pages.hasActiveSelection(epoch) && nativeTestAction(pages, "Copy selected text") != null
                    }
                    selected
                }
                scenario.onActivity { activity ->
                    gestureOwner(activity)
                    send(MotionEvent.ACTION_MOVE, point(true))
                    gestureOwner(activity)
                    send(MotionEvent.ACTION_UP, last)
                    held = false
                }
                await("Released tail range must be exact before any clipboard mutation") {
                    var exact = false
                    scenario.onActivity { activity -> owner(activity); exact = releasedRangeMatches() }
                    exact
                }
                scenario.onActivity { activity ->
                    fun copyOwner() {
                        owner(activity)
                        assertTrue("Released tail range changed before Copy/restoration", releasedRangeMatches())
                    }
                    copyOwner()
                    var restored = false
                    var copied = false
                    nativeTestCopyCrossElement(pages, expected, onRestored = { restored = true },
                        onExactCopy = { copied = true }) { copyOwner() }
                    assertTrue("Exact tail clipboard result must be observed", copied)
                    assertTrue("The pre-existing clipboard must be restored", restored)
                    assertTrue(requireNotNull(nativeTestAction(pages, "Clear text selection"))())
                    assertNull(nativeTestAction(pages, "Copy selected text"))
                    owner(activity)
                }
            } catch (failure: Throwable) {
                if (held) try {
                    scenario.onActivity { activity -> owner(activity); send(MotionEvent.ACTION_CANCEL, last) }
                } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun assertBoundedPages(count: String? = null, marker: String? = null, pastFirstPage: Boolean = false) {
            val find = if (count == null) "" else " at $count" + (marker?.let { " containing $it" } ?: "")
            await("Visible source page did not publish accessibility text$find") {
                inspect { views ->
                    if (count != null && views.none { it is TextView && it.text.toString() == count }) return@inspect false
                    val reader = fixture.reader
                    val pages = views.filterIsInstance<NativeReaderPages>().singleOrNull() ?: return@inspect false
                    if (nativeTestBounds(pages) == null || pages.hasPendingAdapterUpdates() || pages.isLayoutRequested) {
                        return@inspect false
                    }
                    var hasCurrentExcerpt = false
                    val accessible = (0 until pages.childCount).mapNotNull { child ->
                        val row = pages.getChildAt(child)
                        val index = pages.getChildAdapterPosition(row)
                        if (index == RecyclerView.NO_POSITION || row !in views || nativeTestBounds(row) == null) {
                            return@mapNotNull null
                        }
                        val prefix = "Page ${index + 1}\n"
                        val description = nativeTestDescription(row) ?: return@mapNotNull null
                        if (!description.startsWith(prefix)) return@mapNotNull null
                        val body = description.removePrefix(prefix)
                        if (body == "Page text unavailable") return@mapNotNull null
                        val cache = reader.pageText[index]
                        val bitmap = reader.pageImages[index]?.bitmap
                        if (cache?.complete == true && bitmap != null && !bitmap.isRecycled &&
                            pages.displayedPageBitmap(index) === bitmap &&
                            body.substringAfter('\n', "").isNotBlank() &&
                            (marker == null || (marker in body && marker in cache.text))) {
                            hasCurrentExcerpt = true
                        }
                        // Keep the qualification line in the original 2,048-character cap.
                        body
                    }
                    if (!hasCurrentExcerpt) return@inspect false

                    // Read the visible node, its reader and the Find state in one main-thread turn.
                    if (pastFirstPage) assertTrue("Tail Find must move beyond the first page", reader.page > 0)
                    assertTrue(reader.info?.windowedText == true)
                    assertFalse(reader.textMode)
                    assertNull("Reader must not receive a whole-file paragraph", reader.text)
                    assertTrue("Page selection/accessibility cache must remain bounded", reader.pageText.size <= 3)
                    assertTrue(reader.pageText.values.all { page -> page.text.length <= 2_048 })
                    assertEquals("Document pages", nativeTestDescription(pages))
                    assertTrue("Rendered source pages need readable accessibility text", accessible.isNotEmpty())
                    assertTrue("A page accessibility node cannot contain the entire source", accessible.all { it.length <= 2_048 })
                    assertFalse(views.any {
                        it.contentDescription == "Find in text" || it is TextView && it.text.toString() == "Find in text"
                    })
                    true
                }
            }
        }
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(20)
            }
            error(message)
        }
        companion object {
            private fun visible(root: View): List<View> = buildList {
                fun visit(view: View) {
                    if (!view.isShown || view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) return
                    add(view)
                    if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
                }
                visit(root)
            }
        }
    }
}

private data class TailPageRow(val position: Int, val windowToken: IBinder)

private fun tailGestureAncestry(pages: RecyclerView, position: Int, row: View): List<Any?>? {
    val window = pages.windowToken ?: return null
    if (row.parent !== pages || row.windowToken !== window ||
        pages.getChildAdapterPosition(row) != position ||
        pages.layoutManager?.findViewByPosition(position) !== row) return null

    // The gesture is dispatched to the pages host. A recycled leaf can represent
    // the same page; all ancestor identities and geometric values still matter.
    val ancestry = mutableListOf<Any?>()
    var node: View? = row
    while (node != null) {
        val view = node
        if (view.isLayoutRequested || !view.isAttachedToWindow || !view.isShown) return null
        val bounds = nativeTestBounds(view) ?: return null
        val owner = if (view === row) TailPageRow(position, window) else view
        ancestry.addAll(listOf(owner, RectF(bounds), view.translationX, view.translationY,
            view.scaleX, view.scaleY, view.scrollX, view.scrollY))
        node = view.parent as? View
    }
    return ancestry
}
