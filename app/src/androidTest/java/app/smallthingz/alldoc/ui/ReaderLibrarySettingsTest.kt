package app.smallthingz.alldoc.ui

import android.os.SystemClock
import android.os.CancellationSignal
import android.text.Editable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryCategory
import smallthingz.ui.components.NativeChip
import android.widget.PopupWindow
import smallthingz.ui.components.NativeMaterialButtonView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderLibrarySettingsTest {
    @Test fun pendingTypeSettingsRejectEarlyTapsAndKeepSavedExclusions() = ReaderPersistenceTest().Fixture().use { fixture ->
        val saved = setOf(LibraryCategory.BOOKS)
        LibraryCatalog(fixture.context).use { it.setHiddenTypes(saved) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var blocker: Future<*>? = null
        val worker = ReaderModel::class.java.getDeclaredField("StateWorker").let {
            it.isAccessible = true; it.get(null) as ExecutorService
        }
        try {
            fixture.launch(width = 0, beforeCreate = {
                blocker = worker.submit { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            })
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                scenario.onActivity { activity ->
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                    activity.setContentView(app.view)
                    app.start()
                }
                try {
                    await("Library tab is unavailable") {
                        var opened = false
                        scenario.onActivity { opened = find(app.view, "Library")?.performClick() == true }
                        opened
                    }
                    val label = "Filter documents"
                    lateinit var controls: NativeLibraryControls
                    fun awaitDialog() = await("The owned Filter dropdown did not lay out") {
                        var ready = false
                        scenario.onActivity {
                            ready = controls.currentFilterMenu?.let { it.isShowing && it.libraryFilterBody.isShown &&
                                it.libraryFilterBody.hasWindowFocus() && it.libraryFilterBody.width > 0 } == true
                        }
                        ready
                    }
                    fun choice(type: LibraryCategory) = requireNotNull(find(
                        requireNotNull(controls.currentFilterMenu).libraryFilterBody, "Library: ${type.label}") as? NativeChip)
                    await("The Library Filter action did not lay out") {
                        var visible = false
                        scenario.onActivity {
                            val choice = find(app.view, label)
                            visible = choice != null && choice.isShown && choice.width >= 24 && choice.height >= 24 &&
                                find(app.view, "Open")?.isEnabled == true
                            if (visible) controls = nativeTestViews(app.view).filterIsInstance<NativeLibraryControls>().single()
                        }
                        visible
                    }
                    fun tap() = scenario.onActivity { activity ->
                        val choice = requireNotNull(find(app.view, label))
                        val location = IntArray(2).also(choice::getLocationInWindow)
                        val now = SystemClock.uptimeMillis()
                        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(now, now + if (action == MotionEvent.ACTION_UP) 20 else 0,
                                action, location[0] + choice.width / 2f, location[1] + choice.height / 2f, 0)
                            try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    tap()
                    SystemClock.sleep(80)
                    scenario.onActivity { activity ->
                        assertFalse(fixture.reader.librarySettingsLoaded.value)
                        assertTrue("An early UI tap must not replace unseen saved types", fixture.reader.libraryHiddenTypes.isEmpty())
                        assertFalse(requireNotNull(find(app.view, label)).isEnabled)
                        assertNull("Pending settings cannot open a dropdown based on unseen exclusions", controls.currentFilterMenu)
                        assertTrue("Document opening must remain usable", requireNotNull(find(app.view, "Open")).isEnabled)
                    }
                    release.countDown()
                    blocker!!.get(5, TimeUnit.SECONDS)
                    await("Saved types did not hydrate and enable their controls") {
                        var ready = false
                        scenario.onActivity { activity -> ready = fixture.reader.librarySettingsLoaded.value &&
                            fixture.reader.libraryHiddenTypes == saved && find(app.view, label)?.isEnabled == true }
                        ready
                    }
                    tap()
                    awaitDialog()
                    val expected = saved + LibraryCategory.DOCUMENTS
                    scenario.onActivity {
                        val popup = requireNotNull(controls.currentFilterMenu)
                        assertFalse("The saved exclusion is unchecked", choice(LibraryCategory.BOOKS).isChecked)
                        assertTrue(choice(LibraryCategory.DOCUMENTS).isChecked)
                        assertTrue(choice(LibraryCategory.DOCUMENTS).performClick())
                        assertFalse(choice(LibraryCategory.DOCUMENTS).isChecked)
                        assertEquals(expected, fixture.reader.libraryHiddenTypes)
                        assertSame(popup, controls.currentFilterMenu)
                        popup.dismiss()
                    }
                    fixture.stateBarrier()
                    LibraryCatalog(fixture.context).use { assertEquals(expected, it.hiddenTypes()) }
                } finally { scenario.onActivity { app.dispose() } }
            }
        } finally {
            release.countDown()
            blocker?.get(15, TimeUnit.SECONDS)
        }
    }

    @Test fun rapidTypeChangesMergeBeforeRebindAndPreserveSearch(): Unit = ReaderPersistenceTest().Fixture().use { fixture ->
        fixture.launch(width = 0)
        fixture.await { it.librarySettingsLoaded.value }
        lateinit var library: ReaderLibrary
        fixture.act { reader ->
            library = ReaderModel::class.java.getDeclaredField("library").apply { isAccessible = true }.get(reader) as ReaderLibrary
        }
        val scanField = ReaderLibrary::class.java.getDeclaredField("scan").apply { isAccessible = true }
        val signalField = ReaderLibrary::class.java.getDeclaredField("signal").apply { isAccessible = true }
        val generationField = ReaderLibrary::class.java.getDeclaredField("scanGeneration").apply { isAccessible = true }
        val gate = ReaderLibrary::class.java.getDeclaredField("scanGate").apply { isAccessible = true }.get(null) as Mutex
        val gateOwner = Any()
        var admittedJob: Job? = null
        var admittedSignal: CancellationSignal? = null
        var admittedGeneration = -1L
        fun assertScanContinuity() {
            assertTrue("The independently admitted scan remains active", fixture.reader.libraryScanning)
            assertSame("Changing filters must not replace the admitted job", requireNotNull(admittedJob), scanField.get(library))
            assertSame("Changing filters must not replace its cancellation signal", requireNotNull(admittedSignal), signalField.get(library))
            assertEquals("Changing filters must not advance scan ownership", admittedGeneration, generationField.getLong(library))
            assertTrue(requireNotNull(admittedJob).isActive)
            assertFalse(requireNotNull(admittedSignal).isCanceled)
        }
        // Hold only this owned admission window: no provider or shared-volume traversal starts.
        assertTrue("The fixture needs an available scan admission gate", gate.tryLock(gateOwner))
        try {
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                lateinit var search: EditText
                lateinit var editable: Editable
                scenario.onActivity { activity ->
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = {}, onFullscreen = {}, externalDocument = { false }, savedState = null)
                    activity.setContentView(app.view)
                    app.start()
                }
                try {
                    await("Library tab is unavailable") {
                        var ready = false
                        scenario.onActivity { ready = app.view.hasWindowFocus() && find(app.view, "Library")?.isEnabled == true }
                        ready
                    }
                    scenario.onActivity { assertTrue(requireNotNull(find(app.view, "Library")).performClick()) }
                    fixture.await { it.libraryScanning }
                    scenario.onActivity {
                        admittedJob = requireNotNull(scanField.get(library) as? Job)
                        admittedSignal = requireNotNull(signalField.get(library) as? CancellationSignal)
                        admittedGeneration = generationField.getLong(library)
                        assertScanContinuity()
                    }
                    await("Library search did not become available") {
                        var ready = false
                        scenario.onActivity {
                            if (find(app.view, "Open")?.isEnabled == true) {
                                val field = find(app.view, "Find documents")
                                if (field is EditText && field.isEnabled) { search = field; ready = true }
                                else if (field?.isEnabled == true) field.performClick()
                            }
                        }
                        ready
                    }
                    lateinit var controls: NativeLibraryControls
                    scenario.onActivity {
                        controls = nativeTestViews(app.view).filterIsInstance<NativeLibraryControls>().single()
                        search.setText("annual report")
                        search.setSelection(6)
                        editable = search.text
                        // The Filter action dismisses editing while preserving this retained query.
                    }
                    fun choice(type: LibraryCategory) = requireNotNull(find(
                        requireNotNull(controls.currentFilterMenu).libraryFilterBody, "Library: ${type.label}") as? NativeChip)
                    fun assertSearch() {
                        assertSame(search, nativeTestViews(controls).filterIsInstance<EditText>().single())
                        assertSame(editable, search.text)
                        assertEquals("annual report", search.text.toString())
                        assertEquals(6, search.selectionStart)
                        assertEquals(6, search.selectionEnd)
                    }
                    fun openFilter() {
                        scenario.onActivity { assertTrue(requireNotNull(find(app.view, "Filter documents")).performClick()) }
                        await("The owned Filter dropdown did not lay out") {
                            var ready = false
                            scenario.onActivity {
                                ready = controls.currentFilterMenu?.let { it.isShowing && it.libraryFilterBody.isShown &&
                                    it.libraryFilterBody.hasWindowFocus() && it.libraryFilterBody.width > 0 } == true
                            }
                            ready
                        }
                    }
                    await("The Filter action did not become available") {
                        var ready = false
                        scenario.onActivity { ready = find(app.view, "Filter documents")?.isEnabled == true }
                        ready
                    }
                    openFilter()
                    val paired = setOf(LibraryCategory.DOCUMENTS, LibraryCategory.PRESENTATIONS)
                    scenario.onActivity {
                        assertTrue(fixture.reader.libraryHiddenTypes.isEmpty())
                        val documents = choice(LibraryCategory.DOCUMENTS)
                        val slides = choice(LibraryCategory.PRESENTATIONS)
                        assertTrue(documents.isChecked && slides.isChecked)
                        // Both choices change in one main callback, before any posted rebind.
                        assertTrue(documents.performClick())
                        assertTrue(slides.performClick())
                        assertFalse(documents.isChecked); assertFalse(slides.isChecked)
                        assertEquals(paired, fixture.reader.libraryHiddenTypes)
                        assertTrue(requireNotNull(controls.currentFilterMenu).isShowing)
                        assertSearch()
                        requireNotNull(controls.currentFilterMenu).dismiss()
                    }
                    fixture.stateBarrier()
                    LibraryCatalog(fixture.context).use { assertEquals(paired, it.hiddenTypes()) }
                    scenario.onActivity { assertSearch(); assertScanContinuity() }
                    await("The committed exclusions did not rebind") {
                        var ready = false
                        scenario.onActivity { ready = controls.currentFilterMenu == null && app.view.hasWindowFocus() &&
                            find(app.view, "Filter documents")?.let { ViewCompat.getStateDescription(it)?.toString() == "2 of 4 types included" } == true }
                        ready
                    }
                    openFilter()
                    val finalTypes = setOf(LibraryCategory.SPREADSHEETS)
                    scenario.onActivity {
                        assertFalse(choice(LibraryCategory.DOCUMENTS).isChecked)
                        assertFalse(choice(LibraryCategory.PRESENTATIONS).isChecked)
                        assertTrue(choice(LibraryCategory.SPREADSHEETS).isChecked)
                        assertTrue(choice(LibraryCategory.DOCUMENTS).performClick())
                        assertTrue(choice(LibraryCategory.PRESENTATIONS).performClick())
                        assertTrue(choice(LibraryCategory.SPREADSHEETS).performClick())
                        assertEquals(finalTypes, fixture.reader.libraryHiddenTypes)
                        assertSearch()
                        requireNotNull(controls.currentFilterMenu).dismiss()
                    }
                    fixture.stateBarrier()
                    LibraryCatalog(fixture.context).use { assertEquals(finalTypes, it.hiddenTypes()) }
                    scenario.onActivity { assertSearch(); assertScanContinuity() }
                    await("The final type selection did not rebind") {
                        var ready = false
                        scenario.onActivity { ready = controls.currentFilterMenu == null && app.view.hasWindowFocus() &&
                            find(app.view, "Filter documents")?.let { ViewCompat.getStateDescription(it)?.toString() == "3 of 4 types included" } == true }
                        ready
                    }
                    scenario.onActivity { assertSearch() }
                } finally { scenario.onActivity { app.dispose() } }
            }
        } finally {
            var currentJob: Job? = null
            try {
                fixture.act { reader ->
                    currentJob = scanField.get(library) as? Job
                    reader.setLibraryActive(false)
                }
            } finally {
                // Cancel before releasing our token, including the old-refresh failure path.
                admittedJob?.cancel()
                currentJob?.cancel()
                gate.unlock(gateOwner)
            }
            runBlocking { withTimeout(15_000) { admittedJob?.join(); currentJob?.join() } }
        }
        Unit
    }

    private fun await(message: String, ready: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 5_000
        while (!ready()) {
            check(SystemClock.uptimeMillis() < end) { message }
            SystemClock.sleep(16)
        }
    }

    private fun find(view: View, label: String): View? {
        if (view.isShown && nativeTestReaderControlLabel(view, label)) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), label)?.let { return it }
        }
        return null
    }
}

internal val PopupWindow.libraryFilterBody: View
    get() = contentView

internal fun nativeTestReaderControlLabel(view: View, label: String): Boolean =
    view.contentDescription?.toString() == label || when (view) {
        is NativeMaterialButtonView -> view.label.getText() == label
        is TextView -> view.text?.toString() == label
        else -> false
    }
