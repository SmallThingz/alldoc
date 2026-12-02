package app.smallthingz.alldoc.ui

import android.widget.EditText
import android.widget.FrameLayout
import android.graphics.Color
import android.os.Bundle
import androidx.paging.LoadState
import androidx.recyclerview.widget.LinearLayoutManager
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.LibrarySort
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderFolderQueryTest {
    @Test fun folderSpaceSurvivesModelRebindBeforeNextWord(): Unit =
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.librarySettingsLoaded.value }
            launchReaderTestActivity().use { scenario ->
                var owned: NativeLibraryControls? = null
                lateinit var controls: NativeLibraryControls
                lateinit var editor: EditText
                var prefix = ""
                fun rebind() = controls.renderScope(fixture.reader.folderEditingQuery, emptySet(),
                    enabled = true, typesEnabled = true, sort = fixture.reader.folderSort, selection = null)
                try {
                    scenario.onActivity { activity ->
                        controls = NativeLibraryControls(activity).also { owned = it }
                        controls.onQueryChange = { fixture.reader.setFolderFilter(it, null) }
                        activity.setContentView(controls)
                        rebind()
                        editor = nativeTestViews(controls).filterIsInstance<EditText>().single()
                        editor.setText("Annual")
                        editor.setSelection(editor.length())
                        rebind()
                        prefix = fixture.reader.folderPagePrefix
                        editor.text.append(" ")
                        editor.setSelection(editor.length())
                    }
                    // A separate Main delivery models the route's scheduled rebind before
                    // the next keystroke. No sleep, test scroll, IME or native payload needed.
                    scenario.onActivity {
                        val editable = editor.text
                        rebind()
                        assertEquals("Annual ", editor.text.toString())
                        assertEquals("Annual ", fixture.reader.folderEditingQuery)
                        assertEquals("Annual", fixture.reader.folderQuery)
                        assertSame("An unchanged editing value must retain Editable", editable, editor.text)
                        assertEquals(7, editor.selectionStart)
                        assertEquals(7, editor.selectionEnd)
                        assertEquals("Trailing space must not restart the normalized pager", prefix,
                            fixture.reader.folderPagePrefix)
                        editor.text.append("report")
                        editor.setSelection(editor.length())
                        rebind()
                        assertEquals("Annual report", editor.text.toString())
                        assertEquals("Annual report", fixture.reader.folderEditingQuery)
                        assertEquals(13, editor.selectionStart)
                        assertEquals(13, editor.selectionEnd)
                        assertNotEquals(prefix, fixture.reader.folderPagePrefix)
                    }
                } finally {
                    scenario.onActivity { owned?.release() }
                }
            }
        }

    @Test fun folderEditingNormalizationLimitAndLibraryScopeRemainIndependent() =
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.librarySettingsLoaded.value }
            fixture.act { reader ->
                reader.setLibraryFilter("Library only", null)
                reader.setFolderFilter("Annual report", null)
                val normalized = reader.folderPagePrefix
                reader.setFolderFilter("  Annual report  ", null)
                assertEquals("  Annual report  ", reader.folderEditingQuery)
                assertEquals("Annual report", reader.folderQuery)
                assertEquals(normalized, reader.folderPagePrefix)
                assertEquals("Library only", reader.libraryRequestedQuery.text)
                reader.setFolderSort(LibrarySort.NAME_ASC)
                assertEquals("  Annual report  ", reader.folderEditingQuery)
                assertEquals("Annual report", reader.folderQuery)
                assertEquals(LibrarySort.NAME_ASC, reader.folderSort)
                reader.setFolderFilter("", null)
                val blank = reader.folderPagePrefix
                reader.setFolderFilter("  ", null)
                assertEquals("  ", reader.folderEditingQuery)
                assertEquals("", reader.folderQuery)
                assertEquals(blank, reader.folderPagePrefix)
                reader.setFolderFilter("", null)
                assertEquals("", reader.folderEditingQuery)
                assertEquals(blank, reader.folderPagePrefix)
                // Preserve the existing UTF-16 bound without splitting a supplementary scalar.
                val prefix = "x".repeat(LIBRARY_QUERY_LIMIT - 1)
                reader.setFolderFilter(prefix + "\uD83D\uDE00", null)
                assertEquals(prefix, reader.folderEditingQuery)
                reader.setFolderFilter("x".repeat(LIBRARY_QUERY_LIMIT) + "tail", null)
                assertEquals("x".repeat(LIBRARY_QUERY_LIMIT), reader.folderEditingQuery)
                assertEquals("Library only", reader.libraryRequestedQuery.text)
            }
        }

    @Test fun mountedFolderWhitespaceKeepsViewportEditorFocusAndRecoveryIdentity(): Unit =
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.librarySettingsLoaded.value }
            fixture.act { it.setFolderFilter("Annual", null) }
            launchReaderTestActivity().use { scenario ->
                val root = LibraryRoot("file:///owned-folder-query-fixture", true, 24)
                val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                    Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
                val documents = (1L..24L).map { id -> LibraryEntry.Document(LibraryDocument(
                    id, null, "Annual report $id.pdf", "application/pdf", 10,
                    "content://owned-folder-query-fixture/$id", 1, 1)) }
                var state = NativeReaderHomeState(colors = colors, folderRoots = listOf(root),
                    selectedFolderRoot = root.uri, folderEntries = documents,
                    folderQuery = fixture.reader.folderQuery, folderEditingQuery = fixture.reader.folderEditingQuery,
                    folderRefresh = LoadState.NotLoading(true), folderAppend = LoadState.NotLoading(true))
                var owned: NativeReaderHome? = null
                lateinit var home: NativeReaderHome
                lateinit var editor: EditText
                fun pane() = home.nativeHomeSection(2)
                fun settled() = home.hasWindowFocus() && !home.isLayoutRequested &&
                    !pane().isLayoutRequested && !pane().isComputingLayout && !pane().hasPendingAdapterUpdates()
                fun pose(): Pair<Any?, Int> {
                    val manager = pane().layoutManager as LinearLayoutManager
                    val row = requireNotNull(manager.findViewByPosition(manager.findFirstVisibleItemPosition()))
                    return row.tag to (manager.getDecoratedTop(row) - pane().paddingTop)
                }
                fun projectQuery() {
                    state = state.copy(folderQuery = fixture.reader.folderQuery,
                        folderEditingQuery = fixture.reader.folderEditingQuery)
                    home.render(state)
                }
                try {
                    scenario.onActivity { activity ->
                        home = NativeReaderHome(activity).also { owned = it }.apply {
                            onFolderFilter = { text, category ->
                                fixture.reader.setFolderFilter(text, category)
                                projectQuery()
                            }
                            render(state)
                            restoreHomeState(Bundle().apply { putInt("tab", 2) })
                        }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(home, FrameLayout.LayoutParams(activity.readerDp(360), activity.readerDp(500)))
                        })
                        editor = nativeTestViews(home).filterIsInstance<EditText>().single()
                        assertTrue(editor.requestFocus())
                    }
                    fixture.await { settled() && pane().committedItems.any { row -> row.key == "document:12" } }
                    scenario.onActivity { (pane().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(8, -12) }
                    lateinit var before: Pair<Any?, Int>
                    fixture.await { settled() && (pane().layoutManager as LinearLayoutManager).findFirstVisibleItemPosition() >= 7 }
                    scenario.onActivity {
                        before = pose()
                        assertTrue(editor.hasFocus())
                        editor.text.append(" ")
                        editor.setSelection(editor.length())
                    }
                    fixture.await { settled() }
                    scenario.onActivity {
                        assertEquals("Whitespace-only editing must not request scroll-to-zero", before, pose())
                        assertTrue(editor.hasFocus())
                        assertEquals("Annual ", editor.text.toString())
                        assertEquals(7, editor.selectionStart)
                        assertEquals(7, editor.selectionEnd)
                        state = state.copy(folderEntries = emptyList(),
                            folderRefresh = LoadState.Error(IllegalStateException("Owned fixture failure")))
                        home.render(state)
                    }
                    fixture.await { settled() && pane().committedItems.any { row -> row.key.startsWith("folder-refresh-error:") } }
                    lateinit var recoveryKey: String
                    scenario.onActivity {
                        recoveryKey = pane().committedItems.single { it.key.startsWith("folder-refresh-error:") }.key
                        editor.text.append(" ")
                        projectQuery()
                    }
                    fixture.await { settled() }
                    scenario.onActivity {
                        assertEquals(recoveryKey, pane().committedItems.single { it.key.startsWith("folder-refresh-error:") }.key)
                        assertEquals("Annual  ", editor.text.toString())
                        editor.text.append("report")
                    }
                    fixture.await { settled() && pane().committedItems.any { row ->
                        row.key.startsWith("folder-refresh-error:") && row.key != recoveryKey } }
                    scenario.onActivity {
                        assertEquals("Annual  report", fixture.reader.folderQuery)
                        assertEquals("Annual  report", editor.text.toString())
                    }
                } finally { scenario.onActivity { owned?.release() } }
            }
        }
}
