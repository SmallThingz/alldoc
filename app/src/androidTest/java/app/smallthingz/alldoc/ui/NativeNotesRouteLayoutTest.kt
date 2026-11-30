package app.smallthingz.alldoc.ui

import android.net.Uri
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeNotesRouteLayoutTest {
    @Test fun portraitAndLandscapeKeepDocumentAndNotesSeparateInBothDirections() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "notes-orientation.pptx")
            fixture.context.assets.open("examples/office/office-guide.pptx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && !it.notesLoading && it.info?.supportsNotes == true && it.notes.hasContent }
            // The parser supplies a real presentation; controlled short notes expose dock occlusion
            // without coupling the geometry regression to the bundled presentation's prose.
            val shortBody = "Brief speaker note"
            val short = DocumentNotes(listOf(DocumentNote(shortBody, page = 0),
                DocumentNote("Another slide", page = 1)))
            val setter = ReaderModel::class.java.getDeclaredMethod("setNotes", DocumentNotes::class.java).apply { isAccessible = true }
            fixture.act { setter.invoke(it, short); it.choosePageView(false); it.goToPage(0); it.setNotesVisible(true) }
            for (orientation in listOf(Configuration.ORIENTATION_PORTRAIT, Configuration.ORIENTATION_LANDSCAPE)) {
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    launchReaderTestActivity().use { scenario ->
                        var original = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        scenario.onActivity {
                            original = it.requestedOrientation
                            it.requestedOrientation = if (orientation == Configuration.ORIENTATION_PORTRAIT)
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        }
                        val deadline = SystemClock.uptimeMillis() + 10_000
                        while (true) {
                            var ready = false
                            scenario.onActivity { ready = it.resources.configuration.orientation == orientation }
                            if (ready) break
                            assertTrue("Requested orientation did not settle", SystemClock.uptimeMillis() < deadline)
                            SystemClock.sleep(20)
                        }
                        lateinit var route: NativeReaderDocumentRoute
                        var collector: Job? = null
                        lateinit var container: FrameLayout
                        lateinit var retainedPane: NativeReaderNotesPane
                        fun dp(value: Int) = (value * route.view.resources.displayMetrics.density + .5f).toInt()
                        fun fullBounds(view: View): RectF {
                            val location = IntArray(2); view.getLocationInWindow(location)
                            return RectF(location[0].toFloat(), location[1].toFloat(),
                                (location[0] + view.width).toFloat(), (location[1] + view.height).toFloat())
                        }
                        fun assertWhole(view: View, label: String) {
                            val visible = Rect()
                            assertTrue("$label must have an ancestor-visible rectangle", view.getLocalVisibleRect(visible))
                            assertEquals("$label must not be clipped", Rect(0, 0, view.width, view.height), visible)
                            assertTrue("$label must have a useful area", view.width > 0 && view.height > 0)
                        }
                        fun applyInsets(safe: Insets, imeBottom: Int = 0) = scenario.onActivity {
                            ViewCompat.dispatchApplyWindowInsets(route.view, WindowInsetsCompat.Builder()
                                .setInsets(WindowInsetsCompat.Type.systemBars(), safe)
                                .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars(), safe)
                                .setVisible(WindowInsetsCompat.Type.systemBars(), true)
                                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                                .setVisible(WindowInsetsCompat.Type.ime(), imeBottom > 0).build())
                        }
                        fun assertNotesClearance(safe: Insets, expectedHeight: Int? = null, imeBottom: Int = 0) {
                            val end = SystemClock.uptimeMillis() + 10_000
                            var previousGeometry: List<Int>? = null
                            while (true) {
                                var settled = false
                                scenario.onActivity {
                                    val pane = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
                                    val page = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                                    val chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                                    chrome.revealForTap(fixture.reader.documentId)
                                    val body = nativeTestViews(pane).filterIsInstance<TextView>()
                                        .singleOrNull { it.text.toString() == shortBody && it.isShown }
                                    val filter = nativeTestViews(pane).singleOrNull {
                                        it.contentDescription?.toString() == "Show all notes" && it.isShown }
                                    if (body == null || filter == null || !pane.isShown ||
                                        expectedHeight != null && route.view.height != expectedHeight ||
                                        listOf(route.view, pane, page, body, filter, chrome).any { it.isLayoutRequested || it.width <= 0 || it.height <= 0 } ||
                                        chrome.visibleOccupiedHeaderHeight <= 0 || chrome.visibleOccupiedDockHeight <= 0 || pane.layoutDirection != direction) {
                                        previousGeometry = null
                                        return@onActivity
                                    }
                                    val geometry = listOf(route.view.width, route.view.height, pane.top, pane.left, pane.width,
                                        pane.height, page.width, page.height, page.paddingBottom, body.top, body.height,
                                        pane.paddingTop, pane.paddingBottom, chrome.occupiedHeaderHeight, chrome.occupiedDockHeight)
                                    if (geometry != previousGeometry) { previousGeometry = geometry; return@onActivity }
                                    val column = (route.view as ViewGroup).getChildAt(0)
                                    val bars = (0 until chrome.childCount).map(chrome::getChildAt).filter { it.isShown && it.height > 0 }
                                    val dock = bars.single { (it.layoutParams as FrameLayout.LayoutParams).gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.BOTTOM }
                                    val headerBottom = bars.filter { (it.layoutParams as FrameLayout.LayoutParams).gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP }
                                        .maxOf { fullBounds(it).bottom }
                                    val outer = fullBounds(route.view); val noteBounds = fullBounds(pane)
                                    val document = fullBounds(page); val dockBounds = fullBounds(dock)
                                    val leading = safe.top + maxOf(dp(72), chrome.occupiedHeaderHeight + dp(8))
                                    val trailing = maxOf(safe.bottom, imeBottom) + maxOf(dp(72), chrome.occupiedDockHeight + dp(8))
                                    assertSame("Inset/resize changes retain the Notes pane", retainedPane, pane)
                                    assertEquals("The document/sidebar column remains physically LTR", View.LAYOUT_DIRECTION_LTR, column.layoutDirection)
                                    assertEquals("Notes content follows the locally selected direction", direction, pane.layoutDirection)
                                    assertWhole(body, "Short note body"); assertWhole(filter, "Notes filter")
                                    for (node in listOf(body, filter)) {
                                        val bounds = fullBounds(node)
                                        assertTrue("Notes content must be above the actual dock", bounds.bottom <= dockBounds.top)
                                        assertTrue("Notes content must clear the actual header", bounds.top >= headerBottom)
                                        assertTrue("Notes content must clear the physical safe edges",
                                            bounds.left >= outer.left + safe.left && bounds.right <= outer.right - safe.right)
                                    }
                                    assertTrue("Notes filter retains its full touch target", filter.width >= dp(48) && filter.height >= dp(48))
                                    // This checks the retained notice's local layout contract, not a rendered selection flow.
                                    val noticeMargin = (page.selectionNoticeView.layoutParams as FrameLayout.LayoutParams).bottomMargin
                                    assertEquals("Selection notices must not reserve root chrome twice",
                                        if (orientation == Configuration.ORIENTATION_PORTRAIT) dp(8) else trailing + dp(8), noticeMargin)
                                    if (orientation == Configuration.ORIENTATION_PORTRAIT) {
                                        assertEquals("Portrait reserves the dock once in the column", trailing, column.paddingBottom)
                                        assertEquals("The shortened document must not reserve the dock again", 0, page.paddingBottom)
                                        assertEquals("The document meets Notes without a duplicate runway", noteBounds.top, document.bottom, 1f)
                                        assertEquals("Notes end at the column's single clearance", outer.bottom - trailing, noteBounds.bottom, 1f)
                                        val available = (route.view.height - leading - trailing).coerceAtLeast(0)
                                        val cap = maxOf(dp(48), (available * .35f).toInt()).coerceAtMost(available)
                                        assertTrue("Short notes fit the usable portrait cap", pane.height in dp(48)..cap)
                                        assertEquals(0, pane.paddingBottom)
                                    } else {
                                        assertEquals("Landscape keeps the full-height document column", 0, column.paddingBottom)
                                        assertTrue("The controlled landscape must fit its normal page runway", page.height - page.paddingTop > trailing)
                                        assertEquals("Landscape retains exactly its existing page runway", trailing, page.paddingBottom)
                                        assertEquals(leading, pane.paddingTop)
                                        assertEquals(trailing, pane.paddingBottom)
                                        assertEquals(safe.right, pane.paddingRight)
                                        assertTrue("Landscape Notes remain physically right of the document", noteBounds.left >= document.right)
                                    }
                                    settled = true
                                }
                                if (settled) return
                                assertTrue("Short Notes clearance did not settle", SystemClock.uptimeMillis() < end)
                                SystemClock.sleep(20)
                            }
                        }
                        try {
                            scenario.onActivity { activity ->
                                route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                                route.view.layoutDirection = direction
                                container = FrameLayout(activity)
                                container.addView(route.view, FrameLayout.LayoutParams(-1, -1))
                                activity.setContentView(container)
                                collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                                route.bind(true)
                                retainedPane = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
                            }
                            var safe = Insets.NONE
                            scenario.onActivity { safe = Insets.of(dp(11), dp(20), dp(17), dp(24)) }
                            var document: NativeReaderPages? = null
                            var documentBounds: android.graphics.RectF? = null
                            var documentDetachments = 0
                            val geometryDeadline = SystemClock.uptimeMillis() + 10_000
                            while (documentBounds == null) {
                                scenario.onActivity {
                                    val page = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                                    val pane = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
                                    val d = nativeTestBounds(page); val p = nativeTestBounds(pane)
                                    if (d != null && p != null) {
                                        assertTrue("Document retains useful area", d.width() > 0 && d.height() > 0)
                                        assertTrue("Notes retain useful area", p.width() > 0 && p.height() > 0)
                                        if (orientation == Configuration.ORIENTATION_PORTRAIT)
                                            assertTrue("Portrait notes are below the document", p.top >= d.bottom)
                                        else assertTrue("Landscape notes are physically right of the document", p.left >= d.right)
                                        assertEquals(direction, page.layoutDirection)
                                        assertEquals(direction, pane.layoutDirection)
                                        document = page; documentBounds = d
                                        page.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                                            override fun onViewAttachedToWindow(v: View) = Unit
                                            override fun onViewDetachedFromWindow(v: View) { documentDetachments++ }
                                        })
                                    }
                                }
                                if (documentBounds == null) {
                                    assertTrue("Reader geometry did not settle", SystemClock.uptimeMillis() < geometryDeadline)
                                    SystemClock.sleep(20)
                                }
                            }
                            // Establish the attached Activity geometry before injecting local test insets.
                            applyInsets(safe)
                            assertNotesClearance(safe)
                            scenario.onActivity { documentBounds = nativeTestBounds(requireNotNull(document)) }
                            fixture.act { it.setNotesVisible(false) }
                            val closedDeadline = SystemClock.uptimeMillis() + 10_000
                            while (true) {
                                var expanded = false
                                scenario.onActivity {
                                    val page = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                                    val d = nativeTestBounds(page)
                                    assertSame("Closing notes retains the document view", document, page)
                                    expanded = d != null && if (orientation == Configuration.ORIENTATION_PORTRAIT)
                                        d.height() > documentBounds!!.height() else d.width() > documentBounds!!.width()
                                }
                                if (expanded) break
                                assertTrue("Document did not regain space", SystemClock.uptimeMillis() < closedDeadline)
                                SystemClock.sleep(20)
                            }
                            scenario.onActivity {
                                val page = requireNotNull(document)
                                val chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                                val column = (route.view as ViewGroup).getChildAt(0)
                                assertEquals("Closing Notes returns the column's reserved space", 0, column.paddingBottom)
                                assertEquals("Closing Notes restores the document's one dock runway",
                                    safe.bottom + maxOf(dp(72), chrome.occupiedDockHeight + dp(8)), page.paddingBottom)
                            }
                            fixture.act { it.setNotesVisible(true) }
                            val reopenedDeadline = SystemClock.uptimeMillis() + 10_000
                            while (true) {
                                var reopened = false
                                scenario.onActivity {
                                    val pane = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
                                    val page = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                                    reopened = pane.isShown && nativeTestBounds(pane) != null
                                    assertSame("Reopening notes retains the document view", document, page)
                                    assertEquals("Notes visibility must not detach the document", 0, documentDetachments)
                                }
                                if (reopened) break
                                assertTrue("Notes did not reopen", SystemClock.uptimeMillis() < reopenedDeadline)
                                SystemClock.sleep(20)
                            }
                            assertNotesClearance(safe)
                            var resizedHeight = 0
                            scenario.onActivity {
                                resizedHeight = route.view.height - dp(24)
                                val chrome = nativeTestViews(route.view).filterIsInstance<NativeDocumentChrome>().single()
                                val clearances = safe.top + maxOf(dp(72), chrome.occupiedHeaderHeight + dp(8)) +
                                    safe.bottom + maxOf(dp(72), chrome.occupiedDockHeight + dp(8))
                                assertTrue("The positive-visibility fixture must leave room for its full Notes target after resize",
                                    resizedHeight - clearances >= dp(48) + 12)
                                route.view.layoutParams = FrameLayout.LayoutParams(-1, resizedHeight)
                            }
                            assertNotesClearance(safe, resizedHeight)
                            val changedSafe = Insets.of(safe.left, safe.top + 4, safe.right, safe.bottom + 8)
                            applyInsets(changedSafe)
                            assertNotesClearance(changedSafe, resizedHeight)
                            scenario.onActivity { route.view.layoutParams = FrameLayout.LayoutParams(-1, -1) }
                            applyInsets(safe)
                            assertNotesClearance(safe)
                            // Synthetic IME geometry only: no keyboard is opened and no focus is manufactured.
                            // The previous 24dp shrink establishes room for this smaller 12dp clearance change.
                            var imeBottom = 0
                            var existingFocus: View? = null
                            scenario.onActivity {
                                imeBottom = safe.bottom + dp(12)
                                existingFocus = route.view.findFocus()
                            }
                            applyInsets(safe, imeBottom)
                            assertNotesClearance(safe, imeBottom = imeBottom)
                            scenario.onActivity {
                                existingFocus?.let { assertSame("IME insets retain the existing focus owner", it, route.view.findFocus()) }
                            }
                            applyInsets(safe)
                            assertNotesClearance(safe)
                            scenario.onActivity {
                                existingFocus?.let { assertSame("Inset restoration retains the existing focus owner", it, route.view.findFocus()) }
                                assertSame("Resizing retains the document view", document,
                                    nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single())
                                assertEquals("Inset and resize changes do not detach the document", 0, documentDetachments)
                            }
                        } finally {
                            scenario.onActivity { collector?.cancel(); route.dispose(); it.requestedOrientation = original }
                        }
                    }
                }
            }
        }

    @Test fun portraitShortAndLongNotesRetainDocumentAndBoundTheirViewport() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "notes-layout.pptx")
            fixture.context.assets.open("examples/office/office-guide.pptx").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && !it.notesLoading && it.info?.supportsNotes == true }
            val short = DocumentNotes(listOf(DocumentNote("Brief speaker note", page = 0),
                DocumentNote("Another slide", page = 1)))
            val long = DocumentNotes(List(24) { DocumentNote("Note ${it + 1}", page = 0) } +
                DocumentNote("End of notes", page = 0) + DocumentNote("Another slide", page = 1))
            val setter = ReaderModel::class.java.getDeclaredMethod("setNotes", DocumentNotes::class.java).apply { isAccessible = true }
            fixture.act { setter.invoke(it, short); it.goToPage(0); it.setNotesVisible(true) }
            launchReaderTestActivity().use { scenario ->
                lateinit var route: NativeReaderDocumentRoute
                lateinit var container: FrameLayout
                lateinit var document: View
                var collector: Job? = null
                fun findPane(): NativeReaderNotesPane = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
                fun sizeDp(value: Int, density: Float) = (value * density + .5f).toInt()
                fun waitFor(condition: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 10_000
                    while (true) {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        assertTrue("Notes geometry did not settle", SystemClock.uptimeMillis() < deadline)
                        SystemClock.sleep(20)
                    }
                }
                try {
                    scenario.onActivity { activity ->
                        route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        container = FrameLayout(activity)
                        val density = activity.resources.displayMetrics.density
                        container.addView(route.view, FrameLayout.LayoutParams(sizeDp(320, density), sizeDp(480, density)))
                        activity.setContentView(container)
                        collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                        route.bind(true)
                    }
                    waitFor { findPane().isShown && findPane().height > 0 && nativeTestViews(findPane()).filterIsInstance<TextView>().any { it.text.toString() == "Brief speaker note" && it.isShown } }
                    var shortHeight = 0
                    var viewportHeight = 0
                    scenario.onActivity {
                        val pane = findPane(); shortHeight = pane.height; viewportHeight = route.view.height
                        document = nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()
                        assertTrue("Short notes return unused document area", shortHeight < viewportHeight * .3f)
                    }
                    fixture.act { setter.invoke(it, long) }
                    waitFor { findPane().height > shortHeight }
                    var expanded = 0
                    scenario.onActivity {
                        val pane = findPane(); expanded = pane.height
                        assertTrue("Long notes leave most of the document visible", expanded <= route.view.height * .35f + 1)
                        val list = nativeTestViews(pane).filterIsInstance<RecyclerView>().single()
                        list.scrollToPosition(24)
                    }
                    waitFor { nativeTestViews(findPane()).filterIsInstance<TextView>().any { it.text.toString() == "End of notes" && it.isShown } }
                    fixture.act { setter.invoke(it, short) }
                    waitFor { nativeTestViews(findPane()).filterIsInstance<TextView>().any { it.text.toString() == "Brief speaker note" && it.isShown } }
                    scenario.onActivity { assertEquals("Passive changes retain the expanded viewport", expanded, findPane().height) }
                    fixture.act { it.setNotesVisible(false) }
                    waitFor { !findPane().isShown }
                    fixture.act { it.setNotesVisible(true) }
                    waitFor { findPane().isShown && findPane().height < viewportHeight * .3f }
                    scenario.onActivity { assertSame("Notes toggling retains the document view", document, nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single()) }
                } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
            }
        }
    }
}
