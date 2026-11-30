package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.os.Bundle
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.engine.DocumentInfo
import app.smallthingz.alldoc.engine.DocumentNote
import app.smallthingz.alldoc.engine.DocumentNotes
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNotesRestorationTest {
    @Test fun routeRestoresDocumentAndNotesAcrossActivityRecreation(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        val source = File(fixture.context.root, "notes-route-restoration.pptx")
        fixture.context.assets.open("examples/office/office-guide.pptx").use { input ->
            source.outputStream().use { output -> input.copyTo(output) }
        }
        val replacement = File(fixture.context.root, "notes-route-replacement.docx")
        fixture.context.assets.open("examples/office/office-guide.docx").use { input ->
            replacement.outputStream().use { output -> input.copyTo(output) }
        }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(source)) }
        fixture.await { !it.loading && !it.notesLoading && it.info?.supportsNotes == true }
        val notes = DocumentNotes((0..1).flatMap { page -> (0..39).map { index ->
            DocumentNote("Route note $page/$index: " + "Retained note content. ".repeat(18), page = page)
        } })
        val setter = ReaderModel::class.java.getDeclaredMethod("setNotes", DocumentNotes::class.java).apply { isAccessible = true }
        fixture.act { setter.invoke(it, notes); it.goToPage(0); it.setNotesVisible(true) }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            var collector: Job? = null
            fun install(saved: Bundle? = null) = scenario.onActivity { activity ->
                route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                saved?.let(route::restoreState)
                activity.setContentView(route.view)
                collector = activity.lifecycleScope.launch { fixture.reader.changes.collect { route.bind(true) } }
                route.bind(true)
            }
            fun await(condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (true) {
                    var ready = false
                    scenario.onActivity { ready = condition() }
                    if (ready) return
                    assertTrue("Route notes did not settle", SystemClock.uptimeMillis() < deadline)
                    SystemClock.sleep(20)
                }
            }
            fun pane() = nativeTestViews(route.view).filterIsInstance<NativeReaderNotesPane>().single()
            fun list() = nativeTestViews(pane()).filterIsInstance<RecyclerView>().single()
            try {
                install()
                await { pane().isShown && list().childCount > 0 && nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single().isShown }
                scenario.onActivity {
                    val filter = nativeTestViews(pane()).single {
                        it.isShown && it.contentDescription == "Show all notes"
                    }
                    assertTrue(filter.performClick())
                    list().scrollToPosition(12)
                }
                await { (list().layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 12 }
                val state = Bundle()
                val documentId = fixture.reader.documentId
                val title = fixture.reader.currentTitle
                scenario.onActivity { route.saveState(state); collector?.cancel(); route.dispose() }
                scenario.recreate()
                install(state)
                await { pane().isShown && (list().layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() == 12 &&
                    nativeTestViews(route.view).filterIsInstance<NativeReaderPages>().single().isShown }
                assertEquals(documentId, fixture.reader.documentId)
                assertEquals(title, fixture.reader.currentTitle)
                assertTrue(fixture.reader.notesVisible)
                var replacementId = 0L
                scenario.onActivity {
                    assertFalse(requireNotNull(pane().savePosition()).currentPageOnly)
                    // This is the same admission used after a replacement VIEW intent is accepted.
                    fixture.reader.open(Uri.fromFile(replacement))
                    replacementId = fixture.reader.documentId
                    assertNotEquals(documentId, replacementId)
                    assertTrue(fixture.reader.loading)
                    assertNull(fixture.reader.info)
                    route.bind(true)
                    assertEquals(documentId, requireNotNull(pane().savePosition()).identity)
                    // Reuse the saved Bundle to also catch fields left over from the previous save.
                    route.saveState(state)
                    assertEquals(replacementId, state.getLong("documentRouteIdentity"))
                    assertFalse(state.containsKey("documentRouteNotesPage"))
                    collector?.cancel(); route.dispose()
                }
                scenario.recreate()
                install(state)
                await { pane().savePosition()?.identity == replacementId && !fixture.reader.loading }
                scenario.onActivity {
                    val position = requireNotNull(pane().savePosition())
                    assertTrue("The replacement starts with Current page notes", position.currentPageOnly)
                    assertEquals(0, position.firstItem)
                }
            } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
        }
        Unit
    }

    @Test fun adaptiveMovesAndActivityRecreationPreserveBothSubtrees() = Fixture().use { f ->
        f.scrollTo(12)
        val anchor = f.anchor()
        f.scenario.onActivity {
            f.document.text = "Document state 41"
            f.root.orientation = LinearLayout.HORIZONTAL
            assertSame(f.document, f.root.getChildAt(0))
            assertSame(f.pane, f.root.getChildAt(1))
        }
        f.await { f.anchor() == anchor }
        f.recreate()
        f.await { f.anchor() == anchor }
        f.scenario.onActivity {
            assertEquals("Document state 41", f.document.text.toString())
            f.root.orientation = LinearLayout.VERTICAL
        }
        f.await { f.anchor() == anchor }
    }

    @Test fun deliberateFilterAndPageChangesKeepTheirPendingResetAcrossRecreation() = Fixture().use { f ->
        f.scrollTo(12)
        f.click("Show all notes")
        f.await { f.anchor() == "Note 0/0" }
        f.scrollTo(12)
        val anchor = f.anchor()
        f.scenario.onActivity { f.page = 1; f.bind() }
        assertEquals("All-notes mode ignores changes to the current page", anchor, f.anchor())
        f.click("Show current page notes")
        f.await { f.anchor() == "Note 1/0" }
        f.scrollTo(12)
        f.scenario.onActivity { f.active = false; f.page = 0; f.bind() }
        f.recreate()
        f.scenario.onActivity { f.active = true; f.bind() }
        f.await { f.anchor() == "Note 0/0" }
    }

    private class Fixture : AutoCloseable {
        val scenario = launchReaderTestActivity()
        lateinit var root: LinearLayout
        lateinit var pane: NativeReaderNotesPane
        lateinit var document: TextView
        var page = 0
        var active = true
        private val info = DocumentInfo("Slides", "application/test", "PPTX", 2, true, "FULL", supportsNotes = true)
        private val notes = DocumentNotes((0..1).flatMap { page -> (0..39).map { index ->
            DocumentNote("Note $page/$index: " + "Retained note content. ".repeat(18), page = page)
        } })
        init { install(); await { anchor() == "Note 0/0" } }
        private fun install(position: NativeReaderNotesPosition? = null, documentText: String = "Document state 0") {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                document = TextView(activity).apply { text = documentText }
                pane = NativeReaderNotesPane(activity)
                root.addView(document, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                root.addView(pane, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 320))
                activity.setContentView(root)
                position?.let(pane::restorePosition)
                bind()
            }
        }
        fun bind() = pane.bind(info, notes, false, page, 991L, active, { active }, {}, null, {}, 0)
        fun recreate() {
            var position: NativeReaderNotesPosition? = null
            var text = ""
            scenario.onActivity { position = pane.savePosition(); text = document.text.toString() }
            scenario.recreate()
            install(position, text)
        }
        private fun list() = nativeTestViews(pane).filterIsInstance<RecyclerView>().single()
        fun scrollTo(index: Int) {
            scenario.onActivity { list().scrollToPosition(index) }
            await { anchor() == "Note $page/$index" }
        }
        fun anchor(): String? {
            var result: String? = null
            scenario.onActivity {
                val list = list()
                val position = (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                val row = list.findViewHolderForAdapterPosition(position)?.itemView
                fun find(view: View): String? {
                    if (view is TextView && view.text.startsWith("Note ")) return view.text.toString().substringBefore(':')
                    if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                    return null
                }
                if (row != null) result = find(row)
            }
            return result
        }
        fun click(label: String) = scenario.onActivity {
            val button = nativeTestViews(pane).single { it.contentDescription == label && nativeTestBounds(it) != null }
            assertTrue(button.performClick())
        }
        fun await(condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 5000
            while (!condition()) { check(SystemClock.uptimeMillis() < end) { "Notes state did not settle" }; SystemClock.sleep(16) }
        }
        override fun close() = scenario.close()
    }
}
