package app.smallthingz.alldoc.ui

import android.graphics.Color
import android.graphics.RectF
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.StoredDocument
import org.junit.Assert.fail

/** Real Home views and window-local input shared by the focused motion regressions. */
internal class NativeHomeMotionFixture : AutoCloseable {
    val scenario: ActivityScenario<ReaderTestActivity> = launchReaderTestActivity()
    lateinit var activity: ReaderTestActivity
        private set
    lateinit var home: NativeReaderHome
        private set
    val documents = (1L..60L).map { id ->
        LibraryDocument(id, null, "Motion document $id.pdf", "application/pdf", 1024,
            "content://home-motion/$id", 1, 1)
    }
    var state = NativeReaderHomeState(
        recent = documents.take(12).map { document ->
            StoredDocument("motion-${document.id}", DocumentMetadata(document.title, "application/pdf", 1024),
                DocumentState(), document.id)
        },
        entries = documents.map { LibraryEntry.Document(it) },
        libraryAccessGranted = true,
        colors = NativeHomeColors(Color.WHITE, Color.LTGRAY, Color.BLUE,
            Color.BLACK, Color.DKGRAY, Color.GRAY, Color.WHITE),
    )
    var acceptInput = true
    var openCount = 0
    var refreshCount = 0
    val openedDocuments = mutableListOf<Long>()
    val openedRecent = mutableListOf<String>()
    var filteredQuery = ""
    private val events = java.util.ArrayDeque<String>()

    val library: NativeHomeCollectionView
        get() = requireNotNull(activity.nativeHomeCollection(true, visibleOnly = false))
    val recent: NativeHomeCollectionView
        get() = requireNotNull(activity.nativeHomeCollection(false, visibleOnly = false))
    val density: Float get() = home.resources.displayMetrics.density

    init {
        try {
            scenario.onActivity { owner ->
                owner.verifyTestDisplay()
                activity = owner
                home = NativeReaderHome(owner).apply {
                    inputAllowed = { acceptInput }
                    onOpen = { openCount++ }
                    onRefresh = { refreshCount++ }
                    onLibrary = { openedDocuments.add(it.id) }
                    onRecent = { openedRecent.add(it) }
                    onLibraryFilter = { query, _ -> filteredQuery = query }
                    render(this@NativeHomeMotionFixture.state)
                    restoreHomeState(Bundle().apply {
                        putInt("tab", 1)
                        putString("query", "kept query")
                    })
                }
                owner.setContentView(home)
            }
            await("initial Library is laid out and admitted") {
                library.isPointerInputAdmitted && library.adapter?.itemCount == documents.size &&
                    !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout &&
                    library.width > 0 && library.height > 0 && button("Open").isEnabled
            }
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun ui(block: NativeHomeMotionFixture.() -> Unit) {
        scenario.onActivity {
            it.verifyTestDisplay()
            block()
        }
    }

    fun await(label: String, predicate: NativeHomeMotionFixture.() -> Boolean) {
        // Match the existing Home fixture's bounded state wait; this is not a case deadline.
        val deadline = SystemClock.uptimeMillis() + 10_000
        var detail = ""
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            ui { ready = predicate(); if (!ready) detail = snapshot() }
            if (ready) return
            SystemClock.sleep(20)
        }
        fail("Home did not reach $label: $detail")
    }

    fun button(label: String): View = nativeTestViews(home).single { view ->
        view !is EditText && view.isClickable && (view.contentDescription?.toString() == label ||
            view is TextView && view.text.toString() == label)
    }

    fun bounds(view: View): RectF = requireNotNull(nativeHomeBounds(view, clipped = false)) {
        "View has no shown window bounds: ${view.javaClass.simpleName}; ${snapshot()}"
    }

    fun dispatch(action: Int, x: Float, y: Float, downTime: Long): Boolean =
        dispatchPointers(action, listOf(x to y), downTime)

    fun dispatchPointers(action: Int, points: List<Pair<Float, Float>>, downTime: Long): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        activity.verifyTestDisplay()
        val properties = Array(points.size) { index -> MotionEvent.PointerProperties().apply {
            id = index
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        val coordinates = Array(points.size) { index -> MotionEvent.PointerCoords().apply {
            x = points[index].first
            y = points[index].second
            pressure = 1f
            size = 1f
        } }
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, points.size,
            properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        val before = "scroll=${library.scrollState}/${nativeHomeScrollPosition(library)} " +
            "pointer=${library.isPointerSequenceActive}/${library.pointerSequenceEndAction}"
        return try {
            activity.dispatchTouchEvent(event).also { handled ->
                if (events.size == 24) events.removeFirst()
                events.addLast("action=$action points=$points handled=$handled before=$before " +
                    "after=${library.scrollState}/${nativeHomeScrollPosition(library)} " +
                    "pointer=${library.isPointerSequenceActive}/${library.pointerSequenceEndAction}")
            }
        } finally { event.recycle() }
    }

    fun snapshot(): String = "tab=${home.saveHomeState().getInt("tab")} " +
        "library=${nativeHomeBounds(library, clipped = false)} admitted=${library.isPointerInputAdmitted} " +
        "layout=${home.isLayoutRequested}/${library.isLayoutRequested}/${library.isComputingLayout} " +
        "scroll=${library.scrollState}/${nativeHomeScrollPosition(library)} " +
        "pointer=${library.isPointerSequenceActive}/${library.pointerSequenceEndAction} " +
        "focus=${activity.currentFocus?.javaClass?.simpleName} touchMode=${home.isInTouchMode} " +
        "opens=$openCount/$openedDocuments/$openedRecent events=${events.joinToString(" | ")}"

    override fun close() {
        try { if (::home.isInitialized) scenario.onActivity { home.release() } }
        finally { scenario.close() }
    }
}
