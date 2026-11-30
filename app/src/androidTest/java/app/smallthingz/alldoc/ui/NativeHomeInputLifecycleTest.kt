package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.app.Application
import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.KeyEvent
import android.widget.EditText
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.StoredDocument
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeSettingsRow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class NativeHomeInputLifecycleTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()
    private val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
        Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)

    @Test fun recentAndLibraryFlingStopWhenHomeIsCoveredAndDoNotReplay() {
        val recent = (1..30).map { number ->
            StoredDocument(number.toString(16).padStart(64, '0'),
                DocumentMetadata("Recent $number.md", "text/markdown", 12), DocumentState(), number.toLong())
        }
        val entries = (1L..36L).map { id ->
            LibraryEntry.Document(LibraryDocument(id, null, "Library $id.pdf", "application/pdf",
                1024, "content://home-input/$id", 1, 1))
        }
        val state = NativeReaderHomeState(recent = recent, entries = entries, libraryAccessGranted = true, colors = colors)
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply { render(state) }
                activity.setContentView(FrameLayout(activity).apply {
                    val d = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * d).toInt(), (400 * d).toInt()))
                })
            }
            fun await(message: String, condition: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = condition() }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue(message, ready)
            }
            fun collection(library: Boolean) = home.nativeHomeSection(if (library) 1 else 0)
            fun interrupt(library: Boolean) {
                val view = collection(library)
                await("Collection must be laid out and scrollable") { view.isShown && view.canScrollVertically(1) }
                scenario.onActivity { view.smoothScrollBy(0, view.height * 4) }
                await("Fixture must catch an in-flight scroll") {
                    view.scrollState == RecyclerView.SCROLL_STATE_SETTLING && nativeHomeScrollPosition(view) > 0
                }
                scenario.onActivity { home.render(state.copy(active = false)) }
                await("Covered collection must stop") { view.scrollState == RecyclerView.SCROLL_STATE_IDLE }
                var stopped = 0
                scenario.onActivity { stopped = nativeHomeScrollPosition(view) }
                SystemClock.sleep(100)
                scenario.onActivity { activity ->
                    assertEquals("Covered collection continued scrolling", stopped, nativeHomeScrollPosition(view))
                    home.render(state)
                }
                SystemClock.sleep(100)
                scenario.onActivity { assertEquals("Returning replayed the old scroll", stopped, nativeHomeScrollPosition(view)) }
            }
            try {
                interrupt(false)
                scenario.onActivity { assertTrue(requireNotNull(nativeTestTextAction(home, "Library")).performClick()) }
                await("Library tab must be selected") { nativeTestTextAction(home, "Library")?.isSelected == true }
                interrupt(true)
            } finally {
                scenario.onActivity { home.release() }
            }
        }
    }

    @Test fun compoundSearchRejectsCoveredInputAndRecoversItsQueryAndFocus() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            var opened = 0
            var query = ""
            val document = LibraryDocument(1, null, "keep.pdf", "application/pdf", 12,
                "content://home-search-focus/1", 1, 1)
            val openedDocuments = mutableListOf<LibraryDocument>()
            val maskRequests = mutableListOf<Set<LibraryCategory>>()
            val state = NativeReaderHomeState(entries = listOf(LibraryEntry.Document(document)),
                hiddenTypes = setOf(LibraryCategory.BOOKS), colors = colors)
            var liveHiddenTypes = state.hiddenTypes
            lateinit var collection: NativeHomeCollectionView
            lateinit var documentRow: View
            lateinit var retainedInput: EditText
            lateinit var retainedEditable: android.text.Editable
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onOpen = { opened++ }
                    onLibraryFilter = { value, _ -> query = value }
                    isLibraryCategoryExcluded = { it in liveHiddenTypes }
                    onHiddenTypesChange = { value ->
                        liveHiddenTypes = value.toSet()
                        maskRequests += liveHiddenTypes
                    }
                    onLibrary = {
                        assertFalse("Search focus must be released before the accepted document callback",
                            nativeTestViews(this).filterIsInstance<EditText>().single().hasFocus())
                        openedDocuments += it
                    }
                    render(state)
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val d = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((260 * d).toInt(), (400 * d).toInt()))
                })
            }
            fun labelled(label: String): View = requireNotNull(nativeTestViews(home).firstOrNull {
                it.isShown && nativeTestReaderControlLabel(it, label)
            }) { "Missing native action $label" }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            try {
                scenario.onActivity { assertTrue(labelled("Library").performClick()) }
                val deadline = SystemClock.uptimeMillis() + 3_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        val candidate = home.nativeHomeSection(1)
                        val row = nativeTestViews(candidate).firstOrNull { it.tag == "document:1" }
                        ready = labelled("Open").isEnabled && candidate.isPointerInputAdmitted &&
                            !candidate.isComputingLayout && !candidate.isLayoutRequested && row?.isShown == true && row.isEnabled
                        if (ready) { collection = candidate; documentRow = requireNotNull(row) }
                    }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue("The library tab must finish entering", ready)
                scenario.onActivity { activity ->
                    assertTrue(labelled("Open").performClick())
                    assertEquals(1, opened)
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    controls.focusSearch()
                    val input = nativeTestViews(home).filterIsInstance<EditText>().single()
                    assertTrue(input.isShown && input.requestFocus())
                    input.setText("keep"); input.setSelection(2)
                    assertEquals("keep", query)
                    val editable = input.text
                    assertTrue("Entering a search cannot change the document-type mask", maskRequests.isEmpty())
                    assertTrue(collection.isPointerInputAdmitted && documentRow.isShown)
                    // The retained row is stale against current state until the asynchronous list commits.
                    // Rejecting it must not dismiss search or change its draft/filter selection.
                    home.render(state.copy(entries = listOf(LibraryEntry.Document(document.copy(revision = 2)))))
                    assertEquals(1L, collection.committedItems.single { it.pagingIndex >= 0 }.revision)
                    documentRow.performClick()
                    assertTrue(openedDocuments.isEmpty())
                    assertTrue(input.hasFocus())
                    assertSame(editable, input.text)
                    assertEquals("keep", query); assertEquals("keep", input.text.toString())
                    assertEquals(2, input.selectionStart); assertEquals(2, input.selectionEnd)
                    assertTrue("A stale row cannot change the document-type mask", maskRequests.isEmpty())
                    // Restore matching state before that diff can commit; the same mounted row is valid again.
                    home.render(state)
                    assertTrue(collection.isPointerInputAdmitted && documentRow.isShown)
                    assertTrue(documentRow.performClick())
                    assertEquals(listOf(document), openedDocuments)
                    assertFalse(input.hasFocus())
                    assertSame(editable, input.text)
                    assertEquals("keep", query); assertEquals("keep", input.text.toString())
                    assertEquals(2, input.selectionStart); assertEquals(2, input.selectionEnd)
                    assertTrue("Opening a document cannot change the document-type mask", maskRequests.isEmpty())
                    // Preserve the original covered-search regression after checking the open boundary.
                    assertTrue(input.requestFocus())
                    home.render(state.copy(active = false))
                    assertFalse("Covered search must relinquish keyboard focus", input.hasFocus())
                    assertFalse("Covered search must reject input", input.isEnabled)
                    labelled("Open").performClick()
                    assertEquals(1, opened)
                    assertEquals("keep", query)
                    home.render(state)
                    assertTrue("Returning must restore the query", input.text.toString() == "keep")
                    assertTrue(input.isEnabled && input.requestFocus())
                    val clear = labelled("Clear search")
                    assertTrue("The restored clear action must accept keyboard focus", nativeTestRequestFocus(clear))
                    activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    assertEquals("", query)
                    input.setText("keep"); input.setSelection(2)
                    retainedInput = input; retainedEditable = input.text
                    assertTrue(controls.handleBack())
                    assertTrue("Closing editing retains the visible editor", input.isShown)
                    assertTrue("The retained editor stays available for a new edit", input.isEnabled)
                    assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, input.importantForAccessibility)
                    assertFalse(input.hasFocus())
                    assertTrue("A nonempty query returns keyboard focus to Clear", labelled("Clear search").hasFocus())
                    assertFalse("Editing closes once rather than consuming the next route Back", controls.handleBack())
                    assertTrue("Covering and closing search must preserve the document-type mask", maskRequests.isEmpty())
                    assertTrue(labelled("Filter documents").performClick())
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    val filter = requireNotNull(controls.currentFilterMenu)
                    assertTrue(filter.isShowing && filter.libraryFilterBody.isAttachedToWindow && filter.libraryFilterBody.isShown)
                    val choices = nativeTestViews(filter.libraryFilterBody).filterIsInstance<NativeChip>().toList()
                    assertFalse("The excluded Books type survives search and document-open boundaries",
                        choices.single { it.contentDescription == "Library: Books" }.isChecked)
                    assertTrue("The admitted Documents type survives search and document-open boundaries",
                        choices.single { it.contentDescription == "Library: Documents" }.isChecked)
                    filter.dismiss()
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    assertNull("Dismissal closes the filter", controls.currentFilterMenu)
                    assertTrue("Inspecting the dropdown leaves the mask unchanged", maskRequests.isEmpty())
                    controls.focusSearch()
                    val input = nativeTestViews(home).filterIsInstance<EditText>().single()
                    assertSame(retainedInput, input)
                    assertSame(retainedEditable, input.text)
                    assertEquals("keep", query); assertEquals("keep", input.text.toString())
                    assertEquals(2, input.selectionStart); assertEquals(2, input.selectionEnd)
                    assertTrue(labelled("Filter documents").performClick())
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    val filter = requireNotNull(controls.currentFilterMenu)
                    val documents = nativeTestViews(filter.libraryFilterBody).filterIsInstance<NativeChip>()
                        .single { it.contentDescription == "Library: Documents" }
                    assertTrue(documents.isChecked && documents.performClick())
                    assertEquals(listOf(state.hiddenTypes + LibraryCategory.DOCUMENTS), maskRequests)
                    filter.dismiss()
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    // The live mask changed through the popup, while the Paging snapshot was retained.
                    val retained = requireNotNull(nativeTestViews(collection).firstOrNull { it.tag == "document:1" })
                    assertTrue(collection.isPointerInputAdmitted && retained.isShown && retained.isEnabled)
                    assertEquals(1L, collection.committedItems.single { it.pagingIndex >= 0 }.revision)
                    retained.performClick()
                    assertEquals("An excluded document in an older Paging snapshot cannot open",
                        listOf(document), openedDocuments)
                }
            } finally {
                scenario.onActivity { home.release() }
            }
        }
    }

    @Test fun previousEmptyLibraryResultCannotSettleTheNextQuery() {
        launchReaderTestActivity().use { scenario ->
            val state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true)
            lateinit var home: NativeReaderHome
            var requested = ""
            var presented = ""
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    isLibraryEmptyResultCurrent = { requested == presented }
                    onLibraryFilter = { value, _ -> requested = value }
                    render(state)
                }
                activity.setContentView(home)
            }
            fun clickLibrary() = scenario.onActivity {
                assertTrue(nativeTestViews(home).first { it.isShown && nativeTestReaderControlLabel(it, "Library") }.performClick())
            }
            fun edit(value: String) = scenario.onActivity {
                val input = nativeTestViews(home).filterIsInstance<EditText>().single()
                assertTrue(input.isShown)
                input.setText(value)
                assertEquals(value, requested)
            }
            fun awaitRow(key: String) {
                val deadline = SystemClock.uptimeMillis() + 3_000
                var matched = false
                do {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity {
                        matched = home.nativeHomeSection(1).committedItems.any { it.key == key }
                    }
                    if (!matched) SystemClock.sleep(16)
                } while (!matched && SystemClock.uptimeMillis() < deadline)
                assertTrue("Missing committed Library row $key", matched)
            }
            try {
                clickLibrary()
                awaitRow("library-empty:true")
                edit("first")
                scenario.onActivity { presented = "first"; home.render(state.copy()) }
                awaitRow("library-filtered:0:first")
                edit("second")
                // An unrelated render can still observe the old completed empty snapshot.
                scenario.onActivity { home.render(state.copy(recentLoading = true)) }
                awaitRow("library-loading")
                scenario.onActivity {
                    assertFalse(home.nativeHomeSection(1).committedItems.any { it.title == "No matches" })
                    presented = "second"
                    home.render(state.copy())
                }
                awaitRow("library-filtered:0:second")
            } finally {
                scenario.onActivity { home.release() }
            }
        }
    }

    @Test fun interruptedTabMotionSettlesAcceptedDestinationAndStaysAligned() {
        assumeTrue("This regression observes in-flight animation", ValueAnimator.areAnimatorsEnabled())
        launchReaderTestActivity().use { scenario ->
            val state = NativeReaderHomeState(colors = colors)
            lateinit var home: NativeReaderHome
            lateinit var recent: NativeHomeCollectionView
            lateinit var library: NativeHomeCollectionView
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply { render(state) }
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * density).toInt(), (400 * density).toInt()))
                })
                recent = home.nativeHomeSection(0)
                library = home.nativeHomeSection(1)
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            try {
                scenario.onActivity { assertTrue(requireNotNull(nativeTestTextAction(home, "Library")).performClick()) }
                val deadline = SystemClock.uptimeMillis() + 2_000
                var partial = false
                while (!partial && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity {
                        partial = recent.isShown && library.isShown && recent.translationX < 0f &&
                            recent.translationX > -recent.width && library.translationX > 0f && library.translationX < library.width
                        if (partial) {
                            val open = nativeTestViews(home).single {
                                nativeTestBounds(it) != null && nativeTestReaderControlLabel(it, "Open")
                            }
                            assertFalse("Document actions must be gated during tab motion", open.isEnabled)
                            home.render(state.copy(active = false))
                        }
                    }
                    if (!partial) SystemClock.sleep(5)
                }
                assertTrue("The test must interrupt an intermediate tab frame", partial)
                scenario.onActivity {
                    assertFalse(recent.isShown)
                    assertTrue(library.isShown)
                    assertEquals(0f, library.translationX, 0f)
                    home.render(state)
                }
                SystemClock.sleep(100)
                scenario.onActivity {
                    assertFalse(recent.isShown)
                    assertTrue(library.isShown)
                    assertEquals("Returning must not replay tab motion", 0f, library.translationX, 0f)
                    assertTrue(requireNotNull(nativeTestTextAction(home, "Library")).isSelected)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun accessActionRejectsGrantedOrInactiveInputAndRecoversAfterRevocation() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            fixture.await { it.compoundSettingsReady }
            val application = ApplicationProvider.getApplicationContext<Application>()
            val preferences = "native-access-exit-" + UUID.randomUUID()
            val granted = AtomicBoolean(false)
            val store = ViewModelStore()
            launchReaderTestActivity().use { scenario ->
                lateinit var access: ReaderAccessModel
                lateinit var settings: NativeReaderSettings
                var requests = 0
                scenario.onActivity { activity ->
                    access = ReaderAccessModel(application, granted::get, preferences)
                    store.put("access", access)
                    settings = NativeReaderSettings(activity, fixture.reader, access, {}, { requests++ }, {}, {}, {})
                    settings.bind(true)
                    activity.setContentView(settings.view)
                }
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { ready = access.ready }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue("Access state did not load", ready)
                try {
                    scenario.onActivity {
                        settings.bind(true)
                        val button = nativeTestViews(settings.view).filterIsInstance<NativeSettingsRow>().single {
                            it.titleView.text.toString() == "Device access"
                        }
                        assertTrue(button.isShown && button.isEnabled)
                        assertTrue(button.performClick())
                        assertEquals(1, requests)
                        granted.set(true)
                        assertTrue(access.refresh())
                        settings.bind(true)
                        assertFalse("Granted access must leave navigation", button.isShown)
                        button.performClick()
                        assertEquals("Granted access must reject stale actions", 1, requests)
                        granted.set(false)
                        assertTrue(access.refresh())
                        settings.bind(true)
                        assertTrue(button.isShown && button.isEnabled)
                        assertTrue(button.performClick())
                        assertEquals(2, requests)
                        settings.bind(false)
                        assertFalse(button.isEnabled)
                        button.performClick()
                        assertEquals("Covered settings must reject stale actions", 2, requests)
                    }
                } finally {
                    scenario.onActivity { settings.dispose(); store.clear() }
                    kotlinx.coroutines.runBlocking {
                        ReaderModel.orderedStateRead { application.deleteSharedPreferences(preferences) }
                    }
                }
            }
        }
    }
}
