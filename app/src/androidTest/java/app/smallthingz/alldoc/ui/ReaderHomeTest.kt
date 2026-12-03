package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.os.Bundle
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.InputDevice
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.paging.PagingData
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.StoredDocument
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeChip
import android.widget.PopupWindow

@RunWith(AndroidJUnit4::class)
class ReaderHomeTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private data class HomeScope(val scenario: ActivityScenario<ReaderTestActivity>, val task: Int, val display: Int)
    private data class HomeWindowTarget(val activity: ReaderTestActivity, val view: android.view.View,
        val task: Int, val display: Int, val window: Int, val token: android.os.IBinder)
    private var homeScope: HomeScope? = null
    private var visitingHomeWindow: HomeWindowTarget? = null

    private fun <T> withHomeActivity(block: (ActivityScenario<ReaderTestActivity>) -> T): T {
        val previousScope = homeScope
        val previousWindow = visitingHomeWindow
        val automation = instrumentation.uiAutomation
        val originalFlags = automation.serviceInfo.flags
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            return launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    homeScope = HomeScope(scenario, activity.taskId, requireNotNull(activity.window.decorView.display).displayId)
                    visitingHomeWindow = null
                }
                block(scenario)
            }
        } finally {
            homeScope = previousScope
            visitingHomeWindow = previousWindow
            automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
        }
    }

    @Suppress("DEPRECATION")
    private fun ownedHomeWindow(): HomeWindowTarget? {
        val scope = homeScope ?: return null
        var target: HomeWindowTarget? = null
        scope.scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            check(activity.taskId == scope.task && activity.window.decorView.display?.displayId == scope.display) {
                "Home fixture Activity left its captured task/display"
            }
            if (activity.isFinishing || activity.isDestroyed ||
                !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@onActivity
            val view = activity.testViewWindows(includeDialogs = true).singleOrNull {
                it.isAttachedToWindow && it.isShown && it.hasWindowFocus()
            } ?: return@onActivity
            val token = view.applicationWindowToken ?: return@onActivity
            val node = view.createAccessibilityNodeInfo()
            try {
                if (node.windowId >= 0) target = HomeWindowTarget(activity, view, scope.task,
                    scope.display, node.windowId, token)
            } finally { node.recycle() }
        }
        return target
    }

    private fun ownedNode(node: AccessibilityNodeInfo): Boolean = visitingHomeWindow?.let { target ->
        node.windowId == target.window && node.packageName?.toString() == "app.smallthingz.alldoc"
    } == true

    private fun performOwnedAction(node: AccessibilityNodeInfo, action: Int, arguments: Bundle? = null): Boolean {
        val target = visitingHomeWindow ?: return false
        if (!ownedNode(node) || ownedHomeWindow() != target) return false
        return node.performAction(action, arguments)
    }

    private fun verifyHomeWindowInput(activity: ReaderTestActivity, scenario: ActivityScenario<ReaderTestActivity>) {
        activity.verifyTestDisplay()
        val scope = checkNotNull(homeScope)
        check(scope.scenario === scenario && activity.taskId == scope.task &&
            activity.window.decorView.display?.displayId == scope.display)
        check(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            activity.testViewWindows(includeDialogs = true).singleOrNull { it.hasWindowFocus() } === activity.window.decorView) {
            "The captured Home window no longer owns foreground input"
        }
    }

    @Test fun openDocumentRemainsReachableInShortViewportAtLargeFont() {
        val opened = AtomicBoolean()
        val storage = AtomicBoolean()
        withHomeActivity { scenario ->
            scenario.onActivity { activity ->
                val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                    applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
                }
                val home = NativeReaderHome(context).apply {
                    onOpen = { opened.set(true) }
                    onLibraryAccess = { storage.set(true) }
                    render(NativeReaderHomeState(colors = NativeHomeColors(android.graphics.Color.BLACK,
                        android.graphics.Color.DKGRAY, android.graphics.Color.BLUE, android.graphics.Color.WHITE,
                        android.graphics.Color.LTGRAY, android.graphics.Color.GRAY, android.graphics.Color.WHITE)))
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, android.widget.FrameLayout.LayoutParams((320 * density).toInt(), (180 * density).toInt()))
                })
            }
            clickLabel("Open")
            awaitHome { opened.get() }
            assertTrue("Open document must remain reachable in the compact home", opened.get())
            clickLabel("Library")
            clickLabel("Allow document access")
            awaitHome { storage.get() }
        }
    }

    @Test fun retainedScanFailureShowsRetryAndCachedDocumentsUntilCleared() {
        val failure = "Some folders couldn’t be scanned."
        val retries = AtomicInteger()
        val opened = AtomicReference<LibraryDocument?>()
        val document = LibraryDocument(1, null, "Cached manual.pdf", "application/pdf", 1024,
            "content://scan-recovery/1", 1, 1)
        // The merged card speaks the full filename and kind; its visual caption omits .pdf.
        val documentLabel = "Cached manual.pdf, PDF document"
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            var state = NativeReaderHomeState(libraryAccessGranted = true, libraryScanError = failure,
                colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE))
            scenario.onActivity { activity ->
                val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                    applyOverrideConfiguration(android.content.res.Configuration().apply {
                        densityDpi = android.util.DisplayMetrics.DENSITY_DEFAULT; fontScale = 1.5f
                    })
                }
                home = NativeReaderHome(context).apply {
                    onLibrary = opened::set
                    onRefresh = { retries.incrementAndGet(); state = state.copy(libraryScanning = true); render(state) }
                    render(state)
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(home, android.widget.FrameLayout.LayoutParams(320, 520))
                })
            }
            fun retryEnabled(): Boolean? {
                var enabled: Boolean? = null
                scenario.onActivity {
                    enabled = nativeTestViews(home).firstOrNull { it.contentDescription?.toString() == "Retry library scan" }?.isEnabled
                }
                return enabled
            }
            fun cachedCardCount(): Int {
                var matches = 0
                visit { node ->
                    if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                        node.className?.toString() == "android.widget.Button" &&
                        node.contentDescription?.toString() == documentLabel) matches++
                    false
                }
                return matches
            }
            fun cachedCardDiagnostic(): String {
                var detail = "No visible cached Library row"
                scenario.onActivity { activity ->
                    activity.nativeHomeRow(document.title, true)?.let { row ->
                        detail = "description=${row.contentDescription}; ${nativeHomeGeometryDiagnostic(row)}"
                    }
                }
                return detail
            }
            clickLabel("Library")
            awaitHome { count(failure) > 0 && count("Retry library scan") > 0 }
            assertEquals("A failed scan is not a successful empty catalog", 0, count("No documents found"))
            clickLabel("Recents")
            clickLabel("Library")
            awaitHome { count(failure) > 0 }
            assertEquals("An error alone must not advertise a cached document", 0, cachedCardCount())
            scenario.onActivity { state = state.copy(entries = listOf(LibraryEntry.Document(document))); home.render(state) }
            awaitHome(detail = ::cachedCardDiagnostic) { cachedCardCount() == 1 }
            clickLabel(documentLabel)
            assertEquals("The visible cached card must open the exact indexed document", document, opened.get())
            clickLabel("Retry library scan")
            awaitHome { retries.get() == 1 && retryEnabled() == false }
            assertTrue("Retry keeps the recovery state until success", count(failure) > 0)
            assertEquals("Refreshing must retain the actionable cached document", 1, cachedCardCount())
            scenario.onActivity { state = state.copy(libraryScanning = false); home.render(state) }
            awaitHome { retryEnabled() == true }
            assertTrue("Returning idle without success must not erase the failure", count(failure) > 0)
            scenario.onActivity { state = state.copy(libraryScanError = null, entries = emptyList()); home.render(state) }
            awaitHome { count("No documents found") > 0 && count(failure) == 0 }
            assertEquals("Successful recovery removes the scan retry", 0, count("Retry library scan"))
            assertEquals("Successful clearing must retire the cached card", 0, cachedCardCount())
            assertEquals(1, retries.get())
            scenario.onActivity { home.release() }
        }
    }

    @Test fun cachedPreviewsAppearWithoutDuplicateDocumentsOrRepeatedLoads() {
        val first = StoredDocument("a".repeat(64), DocumentMetadata("Current.pdf", "application/pdf", 2048), DocumentState(), 2)
        val second = StoredDocument("b".repeat(64), DocumentMetadata("Notes.md", "text/markdown", 1024), DocumentState(), 1)
        val third = StoredDocument("c".repeat(64), DocumentMetadata("Manual.pdf", "application/pdf", 4096), DocumentState(), 0)
        val requests = mutableListOf<String>()
        val resumed = AtomicInteger(); val reopened = AtomicInteger(); val opened = AtomicInteger()
        val image = Bitmap.createBitmap(72, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.MAGENTA) }
        try {
            withHomeActivity { scenario ->
                lateinit var home: NativeReaderHome
                var state = NativeReaderHomeState(active = false, recent = listOf(second, first, third),
                    currentPage = 1, currentPageCount = 5,
                    colors = NativeHomeColors(android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                        android.graphics.Color.BLUE, android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                        android.graphics.Color.GRAY, android.graphics.Color.WHITE))
                scenario.onActivity { activity ->
                    home = NativeReaderHome(activity).apply {
                        onOpen = { opened.incrementAndGet() }
                        onRecent = { assertEquals(second.hash, it); reopened.incrementAndGet() }
                        onResume = { resumed.incrementAndGet() }
                        onPreviewRequest = { requests.add(it) }
                        render(state)
                    }
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        val density = resources.displayMetrics.density
                        addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (320 * density).toInt()))
                    })
                }
                fun visibleProgressCount(): Int {
                    var result = 0
                    scenario.onActivity { activity ->
                        result = activity.nativeHomeCollection(false)?.let { collection ->
                            nativeHomeTextViews(collection).count { it.tag == "document-progress" && it.text.toString() == "2 / 5" }
                        } ?: 0
                    }
                    return result
                }
                awaitHome {
                    count(first.title) == 1 && count(second.title) == 1 && count(third.title) == 1 && count("Open") == 1
                }
                scenario.onActivity {
                    assertTrue("Hidden Home must not request previews", requests.isEmpty())
                    state = state.copy(currentTitle = first.title, currentHash = first.hash)
                    home.render(state)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertTrue("Loading a retained document offscreen must not request previews", requests.isEmpty())
                    state = state.copy(active = true); home.render(state)
                }
                awaitHome(detail = {
                    "current=${documentRow(first.title)}, recent=${documentRow(second.title)}, " +
                        "titleCount=${count(first.title)}, pageCount=${visibleProgressCount()}, backward=" +
                        visit { node -> node.isVisibleToUser && node.isScrollable && !matches(node, "Document tabs") &&
                            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD } }
                }) {
                    val resume = documentRow(first.title)
                    val recent = documentRow(second.title)
                    resume != null && recent != null && resume.bounds.bottom <= recent.bounds.top &&
                        count(first.title) == 1 && visibleProgressCount() == 1 &&
                        resume.state?.split(", ")?.containsAll(listOf("Continue reading", "2 / 5")) == true &&
                        visit { node -> node.isVisibleToUser && node.isScrollable && !matches(node, "Document tabs") &&
                            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } } &&
                        !visit { node -> node.isVisibleToUser && node.isScrollable && !matches(node, "Document tabs") &&
                            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD } }
                }
                awaitHome {
                    var ready = false
                    scenario.onActivity { ready = requests.toSet() == setOf(first.hash, second.hash, third.hash) }
                    ready
                }
                scenario.onActivity { state = state.copy(previews = mapOf(first.hash to image, second.hash to image, third.hash to image)); home.render(state) }
                awaitHome { previewPixels(scenario) > 1000 }
                scenario.onActivity { assertEquals("Publishing thumbnails must not reload them", 3, requests.size) }
                assertEquals("Current document must appear once", 1, count(first.title))
                assertEquals("Only the current document has known page progress", 1, visibleProgressCount())
                clickLabel(first.title); awaitHome { resumed.get() == 1 }
                clickLabel(second.title); awaitHome { reopened.get() == 1 }
                clickLabel("Open"); awaitHome { opened.get() == 1 }
                scenario.onActivity { home.release() }
            }
        } finally { image.recycle() }
    }

    @Test fun returningFromANewDocumentRevealsItsRecentCardWithoutResettingOtherViewports() {
        val documents = (1..16).map { id -> StoredDocument(id.toString(16).padStart(64, '0'),
            DocumentMetadata("Return %02d.md".format(id), "text/markdown", 128), DocumentState(), id.toLong()) }
        val library = (1L..30L).map { id -> LibraryDocument(id, null, "Anchor %02d.pdf".format(id),
            "application/pdf", 1024, "content://recent-return/$id", 1, 1) }
        // Card accessibility merges the full filename and document kind; covers omit the suffix visually.
        val recentLabel = "${documents[3].title}, Markdown document"
        val promotedLabel = "$recentLabel, Page 8 of 12"
        val libraryLabel = "${library.first().title}, PDF document"
        val opened = AtomicReference<String?>()
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            var state = NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
                currentHash = documents.first().hash, currentPage = 7, currentPageCount = 12,
                entries = library.map { LibraryEntry.Document(it) }, libraryAccessGranted = true,
                colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE))
            fun makeHome(activity: ReaderTestActivity): NativeReaderHome = NativeReaderHome(activity).apply {
                onRecent = { opened.set(it); state = state.copy(active = false); render(state) }
                render(state)
            }
            scenario.onActivity { activity ->
                home = makeHome(activity)
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (520 * density).toInt()))
                })
            }
            fun firstFullyVisible(title: String): Boolean {
                var ready = false
                scenario.onActivity { activity ->
                    val list = activity.nativeHomeCollection(false)
                    val first = activity.nativeHomeRow(title, false)
                    val viewport = list?.let { nativeHomeBounds(it) }
                    val row = first?.let { nativeHomeBounds(it, clipped = false) }
                    ready = list != null && row != null && viewport != null &&
                        nativeStateDescription(first)?.split(", ")?.contains("Continue reading") == true &&
                        row.top >= viewport.top && row.bottom <= viewport.bottom &&
                        nativeHomeScrollPosition(list) == 0
                }
                return ready
            }
            fun position(grid: Boolean): Float? {
                var value: Float? = null
                scenario.onActivity { activity -> value = activity.nativeHomeCollection(grid)?.let { nativeHomeScrollPosition(it).toFloat() } }
                return value
            }
            fun scrollAndSettle(grid: Boolean): Float {
                val before = requireNotNull(position(grid))
                scenario.onActivity { activity ->
                    val collection = requireNotNull(activity.nativeHomeCollection(grid))
                    collection.smoothScrollBy(0, (requireNotNull(nativeHomeBounds(collection)).height() * .65f).toInt())
                }
                var previous: Float? = null
                var stable = 0
                try { awaitHome {
                    val value = position(grid)
                    stable = if (value != null && value == previous) stable + 1 else 0
                    previous = value
                    value != null && value > before && stable >= 3
                } } catch (failure: AssertionError) {
                    var detail = ""
                    scenario.onActivity { activity ->
                        val collection = activity.nativeHomeCollection(grid)
                        detail = "grid=$grid, before=$before, last=$previous, stable=$stable, " +
                            "offset=${collection?.let(::nativeHomeScrollPosition)}, bounds=${collection?.let { nativeHomeBounds(it) }}, " +
                            "scrollState=${collection?.scrollState}, active=${state.active}, current=${state.currentHash}"
                    }
                    throw AssertionError("The existing scroll must advance and settle: $detail", failure)
                }
                return requireNotNull(previous)
            }
            fun awaitTab(page: Int) = awaitHome {
                var ready = false
                scenario.onActivity {
                    ready = nativeTestViews(home).filterIsInstance<android.widget.Button>().any {
                        it.text.toString() == (if (page == 0) "Recents" else "Library") && it.isSelected
                    }
                }
                ready
            }
            awaitHome(detail = { "Initial featured card must be fully visible at scroll zero" }) {
                firstFullyVisible(documents.first().title)
            }
            scenario.onActivity { activity ->
                val collection = requireNotNull(activity.nativeHomeCollection(false))
                // The fourth document need not fit beside the initial featured card in this viewport.
                val target = collection.committedItems.withIndex().filter { (_, item) ->
                    item.kind == NativeHomeKind.RECENT && item.key == documents[3].hash
                }.single()
                assertEquals(documents[3].title, target.value.title)
                assertFalse("The requested document must be a noncurrent Recent", target.value.featured)
                collection.scrollToPosition(target.index)
            }
            awaitHome(detail = { "The requested nonleading Recent must be exposed before clicking" }) {
                count(recentLabel) == 1
            }
            assertNull("Revealing a Recent must not open it", opened.get())
            clickLabel(recentLabel)
            try { awaitHome { opened.get() == documents[3].hash && !state.active } }
            catch (failure: AssertionError) {
                var detail = ""
                scenario.onActivity {
                    detail = "expected=${documents[3].hash}, opened=${opened.get()}, " +
                        "active=${state.active}, current=${state.currentHash}"
                }
                throw AssertionError("Opening the nonleading Recent did not retire Home: $detail", failure)
            }
            // The current model changes while Home is retained behind the document reader.
            scenario.onActivity { state = state.copy(currentTitle = documents[3].title, currentHash = documents[3].hash,
                recent = listOf(documents[3]) + documents.filterNot { it == documents[3] }); home.render(state) }
            scenario.onActivity { state = state.copy(active = true); home.render(state) }
            awaitHome { firstFullyVisible(documents[3].title) }
            assertEquals("The promoted current document is represented once", 1, count(promotedLabel))

            val browsed = scrollAndSettle(false)
            scenario.onActivity { state = state.copy(active = false); home.render(state) }
            scenario.onActivity { state = state.copy(recent = state.recent.map { it.copy(lastOpenedAt = it.lastOpenedAt + 1) }, active = true); home.render(state) }
            awaitHome { position(false)?.let { kotlin.math.abs(it - browsed) <= 1f } == true }
            assertEquals("Same-document return and history refresh preserve browsing", browsed, requireNotNull(position(false)), 1f)
            // Recreate the native home with its saved viewport without replacing the Activity.
            scenario.onActivity { activity ->
                val saved = home.saveHomeState()
                val parent = home.parent as android.view.ViewGroup
                val params = home.layoutParams
                home.release(); parent.removeView(home)
                home = makeHome(activity)
                home.restoreHomeState(saved)
                parent.addView(home, params)
            }
            awaitHome { position(false)?.let { kotlin.math.abs(it - browsed) <= 1f } == true }
            assertEquals("Restoring an existing current document must not jump to the top", browsed, requireNotNull(position(false)), 1f)

            clickLabel("Library"); awaitTab(1)
            awaitHome { position(true) != null && count(libraryLabel) == 1 }
            val libraryPosition = scrollAndSettle(true)
            scenario.onActivity { state = state.copy(active = false); home.render(state) }
            scenario.onActivity { state = state.copy(currentTitle = documents[8].title, currentHash = documents[8].hash,
                recent = listOf(documents[8]) + documents.filterNot { it == documents[8] }); home.render(state) }
            scenario.onActivity { state = state.copy(active = true); home.render(state) }
            awaitHome { position(true)?.let { kotlin.math.abs(it - libraryPosition) <= 1f } == true }
            assertEquals("A new current document must not reset the Library anchor", libraryPosition, requireNotNull(position(true)), 1f)
            clickLabel("Recents"); awaitTab(0)
            awaitHome { firstFullyVisible(documents[8].title) }
            scenario.onActivity { home.release() }
        }
    }

    @Test fun confirmedMissingCurrentIsHiddenUntilItsSourceRecovers() {
        val current = StoredDocument("d".repeat(64), DocumentMetadata("Deleted.pdf", "application/pdf", 2048), DocumentState(), 2)
        val other = StoredDocument("e".repeat(64), DocumentMetadata("Available.pdf", "application/pdf", 1024), DocumentState(), 1)
        val currentLabel = "${current.title}, PDF document, Page 2 of 5"
        val otherLabel = "${other.title}, PDF document"
        val currentPageState = "Page 2 of 5, Continue reading"
        val reopened = AtomicReference<String?>()
        val resumed = AtomicInteger()
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            var state = NativeReaderHomeState(recent = listOf(current, other), currentTitle = current.title,
                currentHash = current.hash, currentPage = 1, currentPageCount = 5,
                colors = NativeHomeColors(android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE))
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onResume = { resumed.incrementAndGet() }; onRecent = reopened::set
                    render(state)
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (360 * density).toInt()))
                })
            }
            fun currentPageStateCount(): Int {
                var matches = 0
                visit { node ->
                    if (node.isVisibleToUser && node.className?.toString() == "android.widget.Button" &&
                        node.contentDescription?.toString() == currentLabel &&
                        AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString() == currentPageState) matches++
                    false
                }
                return matches
            }
            fun visibleCurrentRows(): Int {
                var rows = 0
                scenario.onActivity {
                    rows = nativeTestViews(home).count {
                        it.tooltipText?.toString() == current.title && nativeHomeBounds(it) != null
                    }
                }
                return rows
            }
            awaitHome { count(currentLabel) == 1 && currentPageStateCount() == 1 }
            scenario.onActivity { state = state.copy(recent = listOf(other), currentAvailable = false); home.render(state) }
            awaitHome { visibleCurrentRows() == 0 && currentPageStateCount() == 0 && count(otherLabel) == 1 }
            clickLabel(otherLabel)
            awaitHome { reopened.get() == other.hash }
            assertEquals("The surviving history row must not resume the missing snapshot", 0, resumed.get())
            scenario.onActivity { state = state.copy(recent = listOf(current, other), currentAvailable = true); home.render(state) }
            awaitHome { count(currentLabel) == 1 && count(otherLabel) == 1 && currentPageStateCount() == 1 }
            clickLabel(currentLabel)
            awaitHome { resumed.get() == 1 }
            assertEquals("Resuming the recovered current row must not reopen another document", other.hash, reopened.get())
            scenario.onActivity { home.release() }
        }
    }

    @Test fun recentsRetainHistoryAndLibraryShowsRealPortraitCoversForOnlyItsViewport() {
        val history = (1..10).map { number ->
            StoredDocument(number.toString(16).padStart(64, '0'),
                DocumentMetadata("Recent %02d.md".format(number), "text/markdown", 12), DocumentState(), number.toLong())
        }
        val documents = (1L..40L).map { id ->
            LibraryDocument(id, if (id == 2L) "b".repeat(64) else null, "Library %02d.pdf".format(id), "application/pdf", 1024,
                "content://home-library/$id", 1, 1)
        }
        val flow = flowOf(libraryPageData(documents))
        val visible = AtomicReference<List<LibraryDocument>>(emptyList())
        val demandAtResume = AtomicReference<Pair<Set<Long>, Set<Long>>>()
        val documentsByTitle = documents.associateBy { it.title }
        val selected = AtomicBoolean()
        val tabIntents = AtomicInteger()
        val opened = AtomicReference<LibraryDocument?>()
        val resumed = AtomicInteger()
        val image = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.MAGENTA) }
        try {
            withHomeActivity { scenario ->
                lateinit var fixture: NativeHomePagingFixture
                lateinit var state: NativeReaderHomeState
                var watchCoverResume = false
                var coversPaused = false
                scenario.onActivity { activity ->
                    val colors = NativeHomeColors(android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                        android.graphics.Color.BLUE, android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                        android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                    state = NativeReaderHomeState(recent = history, libraryPreviews = mapOf(1L to LibraryCover(1, null, "application/pdf", image), 2L to LibraryCover(1, documents[1].hash, "application/pdf", image)), colors = colors)
                    fixture = NativeHomePagingFixture(activity, flow, state)
                    fixture.home.apply {
                        onResume = { resumed.incrementAndGet() }
                        onLibrary = opened::set
                        onLibraryVisible = visible::set
                        onLibraryScrolling = { scrolling ->
                            if (watchCoverResume && scrolling) coversPaused = true
                            if (watchCoverResume && coversPaused && !scrolling) {
                                val grid = nativeHomeSection(1)
                                val shown = (0 until grid.childCount).mapNotNull { index ->
                                    val child = grid.getChildAt(index)
                                    if (child.bottom <= 0 || child.top >= grid.height) null
                                    else child.tooltipText?.toString()?.let(documentsByTitle::get)?.id
                                }.toSet()
                                demandAtResume.set(visible.get().map { it.id }.toSet() to shown)
                                watchCoverResume = false
                            }
                        }
                        onLibrarySelected = selected::set
                        onTabSelected = { tabIntents.incrementAndGet() }
                    }
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        val density = resources.displayMetrics.density
                        addView(fixture.home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (520 * density).toInt()))
                    })
                }
                awaitHome { count(history.first().title) == 1 && count("Library") > 0 }
                val seen = linkedSetOf<String>()
                repeat(10) {
                    history.forEach { if (count(it.title) > 0) seen += it.title }
                    visit { node -> node.isVisibleToUser && node.isScrollable && !matches(node, "Document tabs") &&
                        performOwnedAction(node, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                    instrumentation.waitForIdleSync()
                    SystemClock.sleep(100)
                }
                history.forEach { if (count(it.title) > 0) seen += it.title }
                assertEquals("Every retained recent remains reachable by scrolling", history.map { it.title }.toSet(), seen)
                assertTrue("Recents must not request library covers", visible.get().isEmpty())
                assertEquals("Composition and scrolling are not tab intent", 0, tabIntents.get())
                revealControls("Library")
                scenario.onActivity { state = state.copy(currentTitle = documents[1].title, currentHash = documents[1].hash); fixture.update(state) }
                clickLabel("Library")
                awaitHome { tabIntents.get() == 1 }
                awaitHome {
                    val first = documentRow(documents[0].title)
                    val second = documentRow(documents[1].title)
                    val third = documentRow(documents[2].title)
                    selected.get() && first != null && second != null && third != null &&
                        kotlin.math.abs(first.bounds.top - second.bounds.top) <= 2 &&
                        kotlin.math.abs(second.bounds.top - third.bounds.top) <= 2 &&
                        first.bounds.right <= second.bounds.left && second.bounds.right <= third.bounds.left &&
                        first.bounds.height() > first.bounds.width() && second.bounds.height() > second.bounds.width() &&
                        visible.get().map { it.id }.containsAll(listOf(1L, 2L, 3L))
                }
                assertTrue("Only intersecting covers are requested, not forty composed/data items", visible.get().size in 3..12)
                awaitHome { previewPixels(scenario) > 1000 }
                clickLabel(documents[1].title)
                awaitHome { opened.get() == documents[1] }
                assertEquals("A featured Library cover must reopen its source, not resume a snapshot", 0, resumed.get())
                scenario.onActivity { watchCoverResume = true }
                assertTrue(visit { node -> node.isVisibleToUser && node.isScrollable && !matches(node, "Document tabs") &&
                    performOwnedAction(node, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) })
                awaitHome { demandAtResume.get() != null && visible.get().isNotEmpty() &&
                    visible.get().none { it.id == 1L } && visible.get().any { it.id > 4 } }
                val (demand, viewport) = requireNotNull(demandAtResume.get())
                assertTrue("Cover work must resume with actual scrolled rows", viewport.isNotEmpty() && 1L !in viewport)
                assertEquals("The final viewport reaches the cover loader before idle resumes work", viewport, demand)
                assertTrue("Scrolling must replace the bounded viewport window", visible.get().size <= 12)
                val beforeImmediateScroll = visible.get().map { it.id }.toSet()
                scenario.onActivity {
                    val grid = fixture.home.nativeHomeSection(1)
                    val idle = androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                    assertEquals(idle, grid.scrollState)
                    grid.scrollBy(0, grid.height)
                    assertEquals("The immediate scroll has no later settlement to publish its rows", idle, grid.scrollState)
                }
                awaitHome { visible.get().any { it.id !in beforeImmediateScroll } }
                scenario.onActivity { state = state.copy(active = false); fixture.update(state) }
                awaitHome { visible.get().isEmpty() && !selected.get() }
                assertEquals("Leaving Home is not a deliberate tab change", 1, tabIntents.get())
                scenario.onActivity { state = state.copy(active = true); fixture.update(state) }
                awaitHome { selected.get() && visible.get().isNotEmpty() }
                assertEquals("Restoring the saved tab must not cancel startup intent", 1, tabIntents.get())
                revealControls("Recents")
                clickLabel("Recents")
                awaitHome { !selected.get() && visible.get().isEmpty() && tabIntents.get() == 2 }
                scenario.onActivity { fixture.release() }
            }
        } finally { image.recycle() }
    }

    @Test fun groupedLibraryFiltersNamesAndReturnsItsControlsWhenScrollingUp() {
        val documents = (1L..45L).map { id ->
            val presentation = id > 36
            LibraryDocument(id, null, if (presentation) "Deck $id.pptx" else "Report %02d.pdf".format(id),
                if (presentation) "application/vnd.openxmlformats-officedocument.presentationml.presentation" else "application/pdf", 1024, "content://home-filter/$id", 1, 1)
        }
        val history = documents.take(6).map { StoredDocument(it.id.toString().padStart(64, '0'),
            DocumentMetadata(it.title, it.mimeType, it.sizeBytes), DocumentState(), it.id) }
        val requested = AtomicReference<Pair<String, LibraryCategory?>>()
        val hidden = AtomicReference(emptySet<LibraryCategory>())
        var generation = 0
        val pages = MutableStateFlow(libraryPageData(documents))
        withHomeActivity { scenario ->
            var fixture: NativeHomePagingFixture? = null
            lateinit var state: NativeReaderHomeState
            data class DocumentLookup(val recents: Int, val documents: Int, val presentations: Int, val cards: Int)
            var lookupDetail = "No grouped-document lookup yet"
            fun targetDescription(target: HomeWindowTarget?): String = target?.let {
                "task=${it.task},display=${it.display},window=${it.window}," +
                    "view=${System.identityHashCode(it.view)},token=${System.identityHashCode(it.token)}"
            } ?: "no focused owned window"
            fun lookupDocument(filename: String, spokenKind: String): DocumentLookup {
                val attemptedTarget = targetDescription(ownedHomeWindow())
                var visitedTarget: String? = null
                var recents = 0
                var documentHeading = 0
                var presentationHeading = 0
                var cards = 0
                val candidates = ArrayList<String>(6)
                val expectedLabel = "$filename, $spokenKind"
                visit { node ->
                    if (visitedTarget == null) visitedTarget = targetDescription(visitingHomeWindow)
                    val tooltip = node.tooltipText?.toString()
                    val description = node.contentDescription?.toString()
                    if (node.isVisibleToUser) {
                        if (matches(node, "Recents")) recents++
                        if (matches(node, "Documents")) documentHeading++
                        if (matches(node, "Presentations")) presentationHeading++
                        if (node.isEnabled && node.isClickable && node.className?.toString() == "android.widget.Button" &&
                            tooltip == filename && description == expectedLabel) cards++
                    }
                    // Prefixes identify diagnostic candidates only. The assertion above requires
                    // the complete filename and complete spoken kind on exactly one native card.
                    if (candidates.size < 6 && (tooltip == filename || description?.startsWith("$filename,") == true)) {
                        candidates.add("class=${node.className},visible=${node.isVisibleToUser},enabled=${node.isEnabled}," +
                            "clickable=${node.isClickable},tooltip=${tooltip?.take(160)}," +
                            "description=${description?.take(180)},text=${node.text?.toString()?.take(160)}")
                    }
                    false
                }
                lookupDetail = "filename=$filename expectedLabel=$expectedLabel recentsCount=$recents documentCardCount=$cards " +
                    "documentHeadingCount=$documentHeading presentationHeadingCount=$presentationHeading " +
                    "rootVisited=${visitedTarget != null} attemptedTarget=[$attemptedTarget] visitedTarget=[$visitedTarget] candidates=$candidates"
                return DocumentLookup(recents, documentHeading, presentationHeading, cards)
            }
            var testFailure: Throwable? = null
            try {
            scenario.onActivity { activity ->
                val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                state = NativeReaderHomeState(recent = history, colors = colors)
                val created = NativeHomePagingFixture(activity, pages, state)
                fixture = created
                created.home.onHiddenTypesChange = { excluded ->
                    hidden.set(excluded)
                    state = state.copy(hiddenTypes = excluded)
                    created.update(state)
                    val query = requested.get()?.first.orEmpty()
                    val rows = documents.filter { it.category !in excluded &&
                        (query.isBlank() || query == "rpt" && it.category == LibraryCategory.DOCUMENTS) }
                    pages.value = libraryPageData(rows, (++generation).toString())
                }
                created.home.onLibraryFilter = { query, category ->
                    requested.set(query to category)
                    val rows = documents.filter { it.category !in hidden.get() &&
                        (query.isBlank() || query == "rpt" && it.category == LibraryCategory.DOCUMENTS) }
                    pages.value = libraryPageData(rows, (++generation).toString())
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(created.home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (420 * density).toInt()))
                })
            }
            awaitHome({ lookupDetail }) {
                lookupDocument(history.first().title, "PDF document").let { it.recents == 1 && it.cards == 1 }
            }
            dragList(scenario, library = false, up = true)
            awaitHome { count("Recents") == 1 && count("Open") == 1 && count("Settings") == 1 }
            dragList(scenario, library = false, up = false)
            awaitHome { count("Recents") == 1 && count("Open") == 1 && count("Settings") == 1 }
            clickLabel("Library")
            awaitHome({ lookupDetail }) {
                lookupDocument(documents.first().title, "PDF document").let { it.documents == 0 && it.cards == 1 }
            }
            dragList(scenario, library = true, up = true)
            awaitHome { count("Library") == 1 && count("Filter documents") == 0 }
            dragList(scenario, library = true, up = false)
            awaitHome { count("Library") == 1 && count("Filter documents") == 1 }
            assertTrue("Old storage/action strips must not survive", count("Storage") + count("Add folder") + count("Refresh library") == 0)
            awaitHome { visit { it.isVisibleToUser && it.isEditable && performOwnedAction(it, AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "rpt") }) } }
            awaitHome({ lookupDetail }) {
                val lookup = lookupDocument(documents.first().title, "PDF document")
                requested.get() == ("rpt" to null) && lookup.cards == 1
            }
            toggleLibraryType(scenario, requireNotNull(fixture).home, LibraryCategory.DOCUMENTS, included = false)
            assertEquals("Changing a type preserves the query", "rpt" to null, requested.get())
            dismissLibraryFilter(scenario, requireNotNull(fixture).home)
            awaitHome({ "filter=${requested.get()}, noMatches=${count("No matches")}" }) {
                hidden.get() == setOf(LibraryCategory.DOCUMENTS) && count("No matches") == 1
            }
            clickLabel("Show all types")
            awaitHome({ lookupDetail }) {
                val lookup = lookupDocument(documents.first().title, "PDF document")
                hidden.get().isEmpty() && requested.get() == ("rpt" to null) && lookup.cards == 1
            }
            toggleLibraryType(scenario, requireNotNull(fixture).home, LibraryCategory.DOCUMENTS, included = false)
            dismissLibraryFilter(scenario, requireNotNull(fixture).home)
            awaitHome { hidden.get() == setOf(LibraryCategory.DOCUMENTS) && count("No matches") == 1 }
            clickLabel("Clear search")
            awaitHome({ lookupDetail }) {
                val lookup = lookupDocument("Deck 37.pptx", "Presentation")
                requested.get() == ("" to null) && lookup.presentations == 0 && lookup.cards == 1
            }
            toggleLibraryType(scenario, requireNotNull(fixture).home, LibraryCategory.DOCUMENTS, included = true)
            dismissLibraryFilter(scenario, requireNotNull(fixture).home)
            awaitHome({ lookupDetail }) {
                val lookup = lookupDocument(documents.first().title, "PDF document")
                hidden.get().isEmpty() && requested.get() == ("" to null) && lookup.documents == 0 && lookup.cards == 1
            }
            } catch (failure: Throwable) {
                testFailure = failure
                throw failure
            } finally {
                var cleanupFailure: Throwable? = null
                try {
                    instrumentation.runOnMainSync {
                        try { fixture?.release() } catch (failure: Throwable) { cleanupFailure = failure }
                    }
                } catch (failure: Throwable) { cleanupFailure = failure }
                cleanupFailure?.let { failure -> testFailure?.addSuppressed(failure) ?: throw failure }
            }
        }
    }

    @Test fun retainedHomeKeepsLibraryChoicesWithoutInterceptingItsDestination() {
        val clicked = AtomicBoolean()
        val requested = AtomicReference<Pair<String, LibraryCategory?>>()
        val hidden = AtomicReference(emptySet<LibraryCategory>())
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var state: NativeReaderHomeState
            lateinit var destination: android.widget.Button
            scenario.onActivity { activity ->
                val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                state = NativeReaderHomeState(colors = colors)
                home = NativeReaderHome(activity).apply {
                    onHiddenTypesChange = { hidden.set(it); state = state.copy(hiddenTypes = it); render(state) }
                    onLibraryFilter = { text, category -> requested.set(text to category) }
                    render(state)
                }
                destination = android.widget.Button(activity).apply {
                    text = "Current destination"; visibility = android.view.View.GONE
                    setOnClickListener { clicked.set(true) }
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(home); addView(destination)
                })
            }
            clickLabel("Library")
            awaitHome { visit { it.isVisibleToUser && it.isEditable && performOwnedAction(it, AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "rpt") }) } }
            toggleLibraryType(scenario, home, LibraryCategory.PRESENTATIONS, included = false)
            dismissLibraryFilter(scenario, home)
            awaitHome { hidden.get() == setOf(LibraryCategory.PRESENTATIONS) }
            scenario.onActivity {
                state = state.copy(active = false); home.render(state)
                home.visibility = android.view.View.GONE; destination.visibility = android.view.View.VISIBLE
            }
            awaitHome { count("Filter documents") == 0 && count("Current destination") == 1 }
            clickLabel("Current destination")
            assertTrue("Retained controls must not intercept their new destination", clicked.get())
            scenario.onActivity {
                destination.visibility = android.view.View.GONE; home.visibility = android.view.View.VISIBLE
                state = state.copy(active = true); home.render(state)
            }
            awaitHome { count("Filter documents") == 1 && count("Current destination") == 0 }
            assertEquals("Changing destinations preserves search", "rpt" to null, requested.get())
            assertEquals(setOf(LibraryCategory.PRESENTATIONS), hidden.get())
            toggleLibraryType(scenario, home, LibraryCategory.PRESENTATIONS, included = true)
            dismissLibraryFilter(scenario, home)
            awaitHome { count("Filter documents") == 1 && count("Library: Presentations") == 0 }
            assertEquals("Dismissal preserves the retained query", "rpt" to null, requested.get())
            awaitHome { hidden.get().isEmpty() && requested.get() == ("rpt" to null) }
            scenario.onActivity { home.release() }
        }
    }

    @Test fun focusedLibrarySearchSurvivesViewportResize() {
        val requested = AtomicReference<Pair<String, LibraryCategory?>>()
        val hidden = AtomicReference(emptySet<LibraryCategory>())
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var state: NativeReaderHomeState
            scenario.onActivity { activity ->
                val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                state = NativeReaderHomeState(colors = colors)
                home = NativeReaderHome(activity).apply {
                    onHiddenTypesChange = { hidden.set(it); state = state.copy(hiddenTypes = it); render(state) }
                    onLibraryFilter = { text, category -> requested.set(text to category) }
                    render(state)
                }
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (360 * density).toInt()))
                })
            }
            clickLabel("Library")
            awaitHome { visit { it.isVisibleToUser && it.isEditable } }
            awaitHome { visit { it.isVisibleToUser && it.isEditable &&
                performOwnedAction(it, AccessibilityNodeInfo.ACTION_FOCUS) } }
            awaitHome { count("Close search") == 1 && visit { it.isVisibleToUser && it.isEditable && it.isFocused } }
            assertFalse("The editing session removes the leading search action", visit {
                it.isVisibleToUser && !it.isEditable && it.isClickable && matches(it, "Find documents")
            })
            // imePadding can reduce the parent constraint while the field still owns input focus.
            scenario.onActivity {
                home.layoutParams = home.layoutParams.apply { height = (180 * home.resources.displayMetrics.density).toInt() }
            }
            awaitHome { count("Close search") == 1 &&
                visit { it.isVisibleToUser && it.isEditable && it.isFocused } }
            awaitHome { visit { it.isVisibleToUser && it.isEditable && performOwnedAction(it,
                AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "rpt")
                }) } }
            awaitHome { requested.get() == ("rpt" to null) }
            clickLabel("Clear search")
            awaitHome { requested.get() == ("" to null) && visit { it.isVisibleToUser && it.isEditable && it.isFocused } }
            assertEquals("Constrained search keeps its Filter action reachable", 1, count("Filter documents"))
            clickLabel("Close search")
            awaitHome(detail = {
                "search-close findActions=${count("Find documents")} " +
                    "closeActions=${count("Close search")} " +
                    "editable=${visit { it.isVisibleToUser && it.isEditable }} " +
                    "focusedEditable=${visit { it.isVisibleToUser && it.isEditable && it.isFocused }}"
            }) { count("Close search") == 0 &&
                visit { it.isVisibleToUser && it.isEditable } &&
                !visit { it.isVisibleToUser && it.isEditable && it.isFocused } &&
                visit { it.isVisibleToUser && !it.isEditable && it.isClickable && matches(it, "Find documents") } }
            toggleLibraryType(scenario, home, LibraryCategory.PRESENTATIONS, included = false)
            dismissLibraryFilter(scenario, home)
            awaitHome { hidden.get() == setOf(LibraryCategory.PRESENTATIONS) }
            awaitHome { visit { it.isVisibleToUser && !it.isEditable && it.isClickable &&
                matches(it, "Find documents") && click(it) } }
            awaitHome { count("Filter documents") == 1 && visit { it.isVisibleToUser && it.isEditable && it.isFocused } }
            assertEquals("Closing search keeps the chosen filter", setOf(LibraryCategory.PRESENTATIONS), hidden.get())
            awaitHome { visit { it.isVisibleToUser && it.isEditable && performOwnedAction(it,
                AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "keep")
                }) } }
            awaitHome { requested.get() == ("keep" to null) }
            scenario.onActivity { activity ->
                activity.window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
                activity.window.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
            }
            awaitHome { count("Close search") == 0 && count("Clear search") == 1 &&
                count("Filter documents") == 1 && visit { it.isVisibleToUser && it.isEditable } &&
                !visit { it.isVisibleToUser && it.isEditable && it.isFocused } }
            assertEquals("Escape ends editing without clearing its retained query", "keep" to null, requested.get())
            scenario.onActivity { home.release() }
        }
    }

    @Test fun libraryCaptionsKeepTwoLineNamesAndExtensionsWithinEqualHeightCaptionAreas() {
        data class CaptionCase(val title: String, val caption: String, val badge: String, val mime: String,
            val ellipsized: Boolean = false, val spokenKind: String = "Presentation")
        val pptx = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val longName = "W".repeat(80)
        val unknownTitle = "brief." + "unrecognized".repeat(12)
        val cases = listOf(
            CaptionCase("A.pptx", "A", ".pptx", pptx),
            CaptionCase("office-guide.pptx", "office-guide", ".pptx", pptx),
            CaptionCase("gradient-shadow.pptx", "gradient-shadow", ".pptx", pptx),
            CaptionCase("office-guide.odt", "office-guide", ".odt", "application/vnd.oasis.opendocument.text", spokenKind = "Word processing document"),
            CaptionCase("office-guide.xlsx", "office-guide", ".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", spokenKind = "Spreadsheet"),
            CaptionCase("$longName.pptx", longName, ".pptx", pptx, ellipsized = true),
            CaptionCase(unknownTitle, unknownTitle, "FILE", "application/octet-stream", ellipsized = true, spokenKind = "Document"),
        )
        fun documents(sample: CaptionCase): List<LibraryDocument> {
            val suffix = sample.title.substring(sample.title.lastIndexOf('.'))
            return listOf(sample.title, "B$suffix", "C$suffix").mapIndexed { index, title ->
                LibraryDocument(index + 1L, null, title, sample.mime, 1024,
                    "content://home-caption/${index + 1}", 1, 1)
            }
        }
        val pages = MutableStateFlow(libraryPageData(documents(cases.first())))
        val opened = AtomicReference<LibraryDocument?>()
        val expectedTextPixels = AtomicReference<Triple<Float, Float, Float>>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val startedAt = SystemClock.elapsedRealtime()
        var caseIndex = 0
        var caseFont = 1f
        fun stage(phase: String) {
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "[owned-caption] phase=$phase case=$caseIndex font=$caseFont elapsedMs=${SystemClock.elapsedRealtime() - startedAt}\n")
            })
        }
        stage("launch-start")
        withHomeActivity { scenario ->
            lateinit var owner: ReaderTestActivity
            lateinit var decor: android.view.View
            fun onOwner(block: (ReaderTestActivity) -> Unit) {
                var failure: Throwable? = null
                instrumentation.runOnMainSync {
                    try {
                        check(!owner.isFinishing && !owner.isDestroyed &&
                            owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) {
                            "The originally admitted caption Activity is no longer resumed"
                        }
                        owner.verifyTestDisplay()
                        check(owner.window.decorView === decor && decor.isAttachedToWindow && decor.hasWindowFocus())
                        block(owner)
                    } catch (error: Throwable) { failure = error }
                }
                failure?.let { throw it }
            }
            fun awaitCaption(phase: String, deadline: Long = SystemClock.uptimeMillis() + 10_000, predicate: () -> Boolean) {
                stage("$phase-start")
                while (SystemClock.uptimeMillis() < deadline) {
                    if (predicate()) { stage("$phase-ready"); return }
                    SystemClock.sleep(30)
                }
                stage("$phase-timeout")
                val failure = AssertionError("Owned Library caption did not settle")
                try {
                    onOwner { activity ->
                        val sample = cases.getOrNull(caseIndex - 1)
                        val allCollections = activity.nativeHomeCollectionCandidates()
                        val candidates = allCollections.filter { it.isLibraryCollection }
                        val visible = candidates.filter { nativeHomeBounds(it) != null }
                        val collection = visible.firstOrNull() ?: candidates.firstOrNull()
                        val matchingRows = candidates.sumOf { grid -> (0 until grid.childCount).count { index ->
                            val row = grid.getChildAt(index)
                            row.tooltipText?.toString() == sample?.title && nativeHomeBounds(row) != null
                        } }
                        fun textState(view: android.widget.TextView?): String = if (view == null) "missing" else
                            "text=${view.text.toString().take(180)},px=${view.textSize},requested=${view.isLayoutRequested}," +
                                "visibility=${view.visibility},size=${view.width}x${view.height}," +
                                "layout=${view.layout?.width}x${view.layout?.height},lines=${view.layout?.lineCount}"
                        val nativeFocus = activity.window.decorView.findFocus()
                        val focusIdentity = nativeFocus?.let { "${it.javaClass.simpleName}@${System.identityHashCode(it)}#${it.id}" }
                        val collectionStates = allCollections.take(4).map { grid ->
                            "library=${grid.isLibraryCollection} inputAdmitted=${grid.isPointerInputAdmitted} " +
                                "nativeTouchMode=${grid.isInTouchMode} ownsNativeFocus=${grid.findFocus() === nativeFocus && nativeFocus != null} " +
                                nativeHomeGeometryDiagnostic(grid)
                        }
                        val adapterItems = (collection?.adapter as? androidx.recyclerview.widget.ListAdapter<*, *>)
                            ?.currentList?.take(6)?.map { item -> (item as? NativeHomeItem)?.let {
                                "${it.key.take(220)}:${it.title.take(180)}"
                            } ?: item?.javaClass?.simpleName }
                        val rows = collection?.let { grid -> (0 until minOf(grid.childCount, 6)).map { index ->
                            val row = grid.getChildAt(index)
                            "row$index key=${row.tag?.toString()?.take(220)} tooltip=${row.tooltipText?.toString()?.take(180)} " +
                                "position=${grid.getChildAdapterPosition(row)} parentSelf=${row.parent === grid} " +
                                "attached=${row.isAttachedToWindow} shown=${row.isShown} requested=${row.isLayoutRequested} " +
                                "enabled=${row.isEnabled} focusable=${row.isFocusable}/${row.isFocusableInTouchMode} " +
                                "frame=${row.left},${row.top},${row.right},${row.bottom} focus=${row.isFocused}/${row.hasFocus()} " +
                                "name=[${textState(row.findViewWithTag("document-title"))}] " +
                                "badge=[${textState(row.findViewWithTag("document-type"))}]"
                        } }
                        val detail = "phase=$phase expectedKey=${sample?.let { "$caseFont:${it.title}:document:1" }} " +
                            "expectedName=${sample?.caption} expectedBadge=${sample?.badge} expectedPixels=${expectedTextPixels.get()} " +
                            "collections=${candidates.size} visibleCollections=${visible.size} matchingRows=$matchingRows " +
                            "collection=${collection?.let(System::identityHashCode)} computing=${collection?.isComputingLayout} " +
                            "requested=${collection?.isLayoutRequested} adapterCount=${collection?.adapter?.itemCount} " +
                            "adapterItems=$adapterItems rows=$rows nativeFocus=$focusIdentity " +
                            "allCollectionCount=${allCollections.size} collectionStates=$collectionStates"
                        failure.addSuppressed(AssertionError(detail))
                    }
                } catch (diagnosticError: Throwable) {
                    failure.addSuppressed(diagnosticError)
                }
                throw failure
            }
            fun textView(row: android.view.View, tag: String): android.widget.TextView? = row.findViewWithTag(tag)
            data class CaptionViews(val collection: NativeHomeCollectionView, val card: android.view.View,
                val name: android.widget.TextView, val badge: android.widget.TextView)
            fun currentCaption(activity: ReaderTestActivity, sample: CaptionCase, scale: Float): CaptionViews? {
                val collection = activity.nativeHomeCollection(true) ?: return null
                val card = activity.nativeHomeRow(sample.title, true) ?: return null
                // groupedLibrary prefixes document keys with this fixture generation.
                if (card.tag != "$scale:${sample.title}:document:1" || card.parent !== collection ||
                    collection.isComputingLayout || collection.isLayoutRequested || card.isLayoutRequested) return null
                val name = textView(card, "document-title") ?: return null
                val badge = textView(card, "document-type") ?: return null
                val expected = expectedTextPixels.get() ?: return null
                if (name.text.toString() != sample.caption || badge.text.toString() != sample.badge ||
                    name.isLayoutRequested || badge.isLayoutRequested || name.layout == null || badge.layout == null ||
                    name.layout.width <= 0 || badge.layout.width <= 0 || expected.first != scale ||
                    kotlin.math.abs(name.textSize - expected.second) > .01f ||
                    kotlin.math.abs(badge.textSize - expected.third) > .01f) return null
                return CaptionViews(collection, card, name, badge)
            }
            fun assertPaintBounds(view: android.widget.TextView, allGlyphs: Boolean) {
                val text = requireNotNull(view.layout)
                val width = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
                val height = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
                val clipped = requireNotNull(nativeHomeBounds(view))
                assertEquals("The measured layout must use the painted text area", width, text.width)
                assertTrue("The complete caption width must be visible", clipped.width() + 1f >= view.width)
                assertTrue("The complete caption height must be visible", clipped.height() + 1f >= view.height)
                for (line in 0 until text.lineCount) {
                    assertTrue("Text must not paint beyond its left edge", text.getLineLeft(line) >= -1f)
                    assertTrue("Text must not paint beyond its measured width", text.getLineRight(line) <= width + 1f)
                    assertTrue("Text must not paint below its measured height", text.getLineBottom(line) <= height + 1f)
                }
                // Layout selection paths are the actual shaped character-cell bounds, including bidi placement.
                if (allGlyphs) for (offset in view.text.indices) {
                    val path = android.graphics.Path()
                    val glyph = android.graphics.RectF()
                    text.getSelectionPath(offset, offset + 1, path)
                    path.computeBounds(glyph, true)
                    assertFalse("Glyph $offset must have a laid-out cell", path.isEmpty)
                    assertTrue("Glyph $offset must fit horizontally", glyph.left >= -1f && glyph.right <= width + 1f)
                    assertTrue("Glyph $offset must fit vertically", glyph.top >= -1f && glyph.bottom <= height + 1f)
                }
            }
            stage("setup-start")
            var fixture: NativeHomePagingFixture? = null
            var originalConfiguration: android.content.res.Configuration? = null
            var configuredResources: android.content.res.Resources? = null
            var captionFailure: Throwable? = null
            try {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                owner = activity
                decor = activity.window.decorView
                val resources = activity.resources
                configuredResources = resources
                val original = android.content.res.Configuration(resources.configuration)
                originalConfiguration = original
                @Suppress("DEPRECATION")
                resources.updateConfiguration(android.content.res.Configuration(original).apply { fontScale = 1f }, resources.displayMetrics)
                val scaledDensity = activity.resources.displayMetrics.scaledDensity
                expectedTextPixels.set(Triple(1f, 14 * scaledDensity, 11 * scaledDensity))
                val created = NativeHomePagingFixture(activity, pages)
                fixture = created
                created.home.onLibrary = opened::set
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(created.home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (720 * density).toInt()))
                })
            }
            stage("setup-complete")
            awaitCaption("library") {
                var clicked = false
                onOwner { activity -> clicked = nativeTestTextAction(activity.window.decorView, "Library")?.performClick() == true }
                clicked
            }
            var previousTitle = cases.first().title
            for (scale in listOf(1f, 2f)) {
                var captionAreaHeight: Float? = null
                for ((index, sample) in cases.withIndex()) {
                    caseIndex = index + 1
                    caseFont = scale
                    stage("case-start")
                    val title = sample.title
                    val name = sample.caption
                    // Library click acceptance precedes both Paging attachment and the native
                    // tab animation's input handoff. A laid-out card can still be intentionally
                    // disabled/non-focusable in the moving pane. Admit its actual input state
                    // before requiring native focus and replacing its document generation.
                    awaitCaption("outgoing-focus") {
                        var admitted = false
                        onOwner { activity ->
                            val collection = activity.nativeHomeCollection(true)
                            val outgoing = activity.nativeHomeRow(previousTitle, true)
                            if (collection != null && outgoing != null && outgoing.parent === collection &&
                                collection.isPointerInputAdmitted && outgoing.isEnabled && outgoing.isFocusable &&
                                !collection.isComputingLayout && !collection.isLayoutRequested &&
                                !outgoing.isLayoutRequested) {
                                assertTrue("The admitted outgoing document must accept keyboard focus before replacement: " +
                                    nativeHomeGeometryDiagnostic(outgoing),
                                    outgoing.requestFocusFromTouch())
                                assertTrue("The admitted outgoing document must own native focus before replacement", outgoing.hasFocus())
                                @Suppress("DEPRECATION")
                                activity.resources.updateConfiguration(android.content.res.Configuration(requireNotNull(originalConfiguration)).apply { fontScale = scale }, activity.resources.displayMetrics)
                                val scaledDensity = activity.resources.displayMetrics.scaledDensity
                                expectedTextPixels.set(Triple(scale, 14 * scaledDensity, 11 * scaledDensity))
                                pages.value = libraryPageData(documents(sample), "$scale:$title")
                                admitted = true
                            }
                        }
                        admitted
                    }
                    // All replacement checks share the original layout readiness deadline.
                    val captionDeadline = SystemClock.uptimeMillis() + 10_000
                    awaitCaption("layout", captionDeadline) {
                        var ready = false
                        onOwner { activity -> ready = currentCaption(activity, sample, scale) != null }
                        ready
                    }
                    if (scale == 2f) {
                        var requests = 0
                        var positionDetail = "no position snapshot"
                        try {
                            awaitCaption("position", captionDeadline) {
                                var positioned = false
                                onOwner { activity ->
                                    val admitted = currentCaption(activity, sample, scale)
                                    if (admitted != null) {
                                        val card = admitted.card
                                        val texts = listOf(admitted.name, admitted.badge)
                                        val grid = admitted.collection
                                        val full = texts.map { requireNotNull(nativeHomeBounds(it, clipped = false)) }
                                        val top = full.minOf { it.top }
                                        val bottom = full.maxOf { it.bottom }
                                        val visible = requireNotNull(nativeHomeBounds(grid))
                                        val open = requireNotNull(nativeTestViews(activity.window.decorView).singleOrNull { view ->
                                            view !is android.widget.EditText && view.isClickable && nativeTestBounds(view) != null &&
                                                nativeTestReaderControlLabel(view, "Open")
                                        })
                                        val end = minOf(visible.bottom, requireNotNull(nativeHomeBounds(open)).top -
                                            12f * grid.resources.displayMetrics.density)
                                        assertTrue("Owned viewport must fit the caption above the bottom action", end - visible.top >= bottom - top)
                                        val dy = if (bottom > end) bottom - end else if (top < visible.top) top - visible.top else 0f
                                        positioned = kotlin.math.abs(dy) <= 1f && texts.all {
                                            nativeHomeBounds(it)?.height()?.let { visibleHeight -> visibleHeight + 1f >= it.height } == true
                                        }
                                        positionDetail = "viewport=$visible end=$end text=$top..$bottom dy=$dy requests=$requests " +
                                            "clipped=${texts.map { nativeHomeBounds(it) }} sizes=${texts.map { it.width to it.height }}"
                                        if (!positioned && kotlin.math.abs(dy) > 1f) {
                                            val before = nativeHomeScrollPosition(grid)
                                            val requestCase = caseIndex
                                            val requestFont = caseFont
                                            requests++
                                            if (requests <= 4) stage("position-request $positionDetail")
                                            // RecyclerView.scrollBy completes its layout-owned pixel consumption synchronously.
                                            grid.scrollBy(0, kotlin.math.round(dy).toInt())
                                            check(caseIndex == requestCase && caseFont == requestFont)
                                            check(activity.nativeHomeCollection(true) === grid && card.isAttachedToWindow &&
                                                card.tooltipText?.toString() == title)
                                            stage("position-consumed ${nativeHomeScrollPosition(grid) - before}")
                                        }
                                    }
                                }
                                positioned
                            }
                        } catch (error: Throwable) {
                            val detail = "name=$name scale=$scale; $positionDetail"
                            stage("position-failed $detail")
                            error.addSuppressed(AssertionError(detail))
                            throw error
                        }
                    }
                    awaitCaption("geometry", captionDeadline) {
                        var checked = false
                        onOwner { activity ->
                            val admitted = currentCaption(activity, sample, scale)
                            if (admitted != null) {
                                val card = admitted.card
                                val collection = admitted.collection
                                assertEquals("Row replacement must restore the collection's descendant focus policy",
                                    android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS, collection.descendantFocusability)
                                assertTrue("Keyboard focus must recover onto the replacement document", card.hasFocus())
                                val nameView = admitted.name
                                val extensionView = admitted.badge
                                val nameLayout = requireNotNull(nameView.layout)
                                val extensionLayout = requireNotNull(extensionView.layout)
                                val grid = admitted.collection
                                val density = grid.resources.displayMetrics.density
                                val availableWidth = grid.width / density - 32f
                                val columns = (grid.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount
                                fun textDetails(label: String, view: android.widget.TextView) =
                                    "$label view=${view.width}x${view.height} bounds=${nativeHomeBounds(view)} textPx=${view.textSize} " +
                                        "layout=${view.layout.width}x${view.layout.height} lines=${view.layout.lineCount} " +
                                        "ends=${(0 until view.layout.lineCount).map { view.layout.getLineEnd(it) }} " +
                                        "visibleEnds=${(0 until view.layout.lineCount).map { view.layout.getLineVisibleEnd(it) }} " +
                                        "ellipsis=${(0 until view.layout.lineCount).map { view.layout.getEllipsisCount(it) }}"
                                val diagnostic = "name=$name scale=$scale grid=${grid.width}x${grid.height} card=${card.width}x${card.height} " +
                                    "cardBounds=${nativeHomeBounds(card)} columns=$columns availableWidthDp=$availableWidth; " +
                                    textDetails("basename", nameView) + "; " + textDetails("extension", extensionView)
                                try {
                                    // This 360dp fixture keeps compact covers at normal text size,
                                    // and gives large text one readable lane without reducing its font.
                                    assertEquals("Library columns must reserve readable width for the fixture's caption size",
                                        if (scale == 1f) 3 else 1, columns)
                                    assertEquals("Caption uses the real adaptive card width", (availableWidth - 12f * (columns - 1)) / columns * density,
                                        card.width.toFloat(), 2f)
                                    val accessibleCard = card.createAccessibilityNodeInfo()
                                    try { assertEquals("$title, ${sample.spokenKind}", accessibleCard.contentDescription?.toString()) }
                                    finally { @Suppress("DEPRECATION") accessibleCard.recycle() }
                                    assertTrue("Basename must occupy at most two lines", nameLayout.lineCount in 1..2)
                                    if (sample.ellipsized) {
                                        assertEquals(2, nameLayout.lineCount)
                                        assertTrue("An overlong token must end in an ellipsis", nameLayout.getEllipsisCount(1) > 0)
                                    } else {
                                        for (line in 0 until nameLayout.lineCount)
                                            assertEquals("Short filenames must never be ellipsized", 0, nameLayout.getEllipsisCount(line))
                                        assertEquals(name.length, nameLayout.getLineEnd(nameLayout.lineCount - 1))
                                        assertEquals("The complete basename must be visible", name.length,
                                            nameLayout.getLineVisibleEnd(nameLayout.lineCount - 1))
                                    }
                                    assertEquals("Extension remains on one line", 1, extensionLayout.lineCount)
                                    assertEquals(0, extensionLayout.getEllipsisCount(0))
                                    assertEquals(sample.badge.length, extensionLayout.getLineEnd(0))
                                    assertEquals("The complete displayed type must be visible", sample.badge.length, extensionLayout.getLineVisibleEnd(0))
                                    assertPaintBounds(nameView, !sample.ellipsized)
                                    assertPaintBounds(extensionView, true)
                                    assertEquals("The basename must use the full caption width", card.width - 4f * density,
                                        (nameView.width - nameView.compoundPaddingLeft - nameView.compoundPaddingRight).toFloat(), 2f)
                                    val expectedSlotAspect = if (sample.mime == pptx) 16f / 9f else .75f
                                    val cardBounds = requireNotNull(nativeHomeBounds(card, clipped = false))
                                    val coverBottom = cardBounds.top + card.width / expectedSlotAspect
                                    val badgeBounds = requireNotNull(nativeHomeBounds(extensionView))
                                    val nameBounds = requireNotNull(nativeHomeBounds(nameView))
                                    assertTrue("Type badge stays inside the thumbnail", badgeBounds.left >= cardBounds.left &&
                                        badgeBounds.right <= cardBounds.right && badgeBounds.top >= cardBounds.top && badgeBounds.bottom <= coverBottom + 1f)
                                    assertTrue("Type badge must not obscure the caption", badgeBounds.bottom <= nameBounds.top)
                                    assertEquals("The full filename remains the only accessible label", android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                                        extensionView.importantForAccessibility)
                                    assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO, nameView.importantForAccessibility)
                                    assertFalse("The informational type adds no action", extensionView.isClickable || extensionView.isLongClickable)
                                    assertFalse("The informational type adds no focus stop", extensionView.isFocusable)
                                    val height = card.height - card.width / expectedSlotAspect
                                    captionAreaHeight?.let { assertEquals("One- and two-line captions must keep equal caption area height", it, height, 2f) }
                                    captionAreaHeight = height
                                    if (scale == 2f && sample == cases.last()) {
                                        assertTrue(card.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                        assertEquals(title, opened.get()?.title)
                                    }
                                } catch (failure: AssertionError) {
                                    throw AssertionError("${failure.message}; $diagnostic", failure)
                                }
                                previousTitle = title
                                checked = true
                            }
                        }
                        checked
                    }
                    stage("case-complete")
                }
            }
            stage("cases-complete")
            } catch (failure: Throwable) {
                captionFailure = failure
                throw failure
            } finally {
                var cleanupFailure: Throwable? = null
                try {
                    // These references belong to this fixture. Restore them on the Activity
                    // thread even if setup failed or the Activity can no longer be re-entered.
                    instrumentation.runOnMainSync {
                        try { fixture?.release() }
                        catch (failure: Throwable) { cleanupFailure = failure }
                        finally {
                            try {
                                val resources = configuredResources
                                val configuration = originalConfiguration
                                if (resources != null && configuration != null) {
                                    @Suppress("DEPRECATION")
                                    resources.updateConfiguration(configuration, resources.displayMetrics)
                                }
                            } catch (failure: Throwable) {
                                val prior = cleanupFailure
                                if (prior == null) cleanupFailure = failure else prior.addSuppressed(failure)
                            }
                        }
                    }
                } catch (failure: Throwable) { cleanupFailure = failure }
                cleanupFailure?.let { failure -> captionFailure?.addSuppressed(failure) ?: throw failure }
            }
        }
        stage("scenario-closed")
    }

    @Test fun collapsedLibraryControlsReturnAutomaticallyWhenResultsFitTheViewport() {
        val documents = (1L..30L).map { id -> LibraryDocument(id, null, "Shrinking %02d.pdf".format(id),
            "application/pdf", 1024, "content://home-shrinking/$id", 1, 1) }
        val opened = AtomicBoolean()
        val settings = AtomicBoolean()
        val requested = AtomicReference("")
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var current: NativeReaderHomeState
            var lastDragStart = "No drag dispatched"
            var lastDragTrace: List<String> = emptyList()
            var consumedY = 0
            val scrollProbe = object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) { consumedY += dy }
            }
            fun entries(count: Int) = documents.take(count).map { LibraryEntry.Document(it) }
            fun visible(label: String): Boolean {
                var result = false
                scenario.onActivity { activity -> result = activity.nativeHomeRow(label, true) != null ||
                    nativeTestViews(home).any { view -> nativeTestBounds(view) != null &&
                        nativeTestReaderControlLabel(view, label) } }
                return result
            }
            fun awaitLocal(predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < deadline) {
                    instrumentation.waitForIdleSync()
                    if (predicate()) return
                    SystemClock.sleep(30)
                }
                val failure = AssertionError("Owned native Home fixture did not settle")
                var state = "No post-timeout snapshot"
                var labels = "No post-timeout visibility snapshot"
                try {
                    labels = "Library=${visible("Library")} Open=${visible("Open")}" +
                        " category=${visible("Library: Documents")}"
                    scenario.onActivity { state = ownedHomeInputState(it) }
                } catch (diagnostic: Throwable) { failure.addSuppressed(diagnostic) }
                failure.addSuppressed(AssertionError("condition=$labels; after=$state; " +
                    "beforeDrag=$lastDragStart; drag=${lastDragTrace.joinToString(" | ")}"))
                throw failure
            }
            fun clickLocal(label: String) {
                var clicked = false
                scenario.onActivity { clicked = nativeTestViews(home).firstOrNull { view ->
                    view.isEnabled && nativeTestBounds(view) != null && nativeTestReaderControlLabel(view, label)
                }?.performClick() == true }
                assertTrue("The visible $label action must accept its click", clicked)
            }
            fun drag(up: Boolean = true) {
                val location = FloatArray(3)
                val trace = ArrayList<String>(14)
                lastDragTrace = trace
                lateinit var target: NativeHomeCollectionView
                var down = 0L
                var admission = "No visible Library collection"
                fun send(activity: ReaderTestActivity, action: Int, y: Float) {
                    activity.verifyTestDisplay()
                    check(activity.nativeHomeCollection(true) === target) { "The admitted Library pointer owner changed" }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, location[0], y, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try {
                        if (action == MotionEvent.ACTION_DOWN) lastDragStart = "up=$up; ${ownedHomeInputState(activity)}"
                        val beforeState = target.scrollState
                        val beforeScroll = nativeHomeScrollPosition(target)
                        val beforeConsumedY = consumedY
                        val handled = activity.dispatchTouchEvent(event)
                        val focused = activity.window.decorView.findFocus()
                        trace.add("action=$action xy=${location[0]},$y handled=$handled inputAdmitted=${target.isPointerInputAdmitted} " +
                            "pointer=${target.isPointerSequenceActive}/${target.pointerSequenceEndAction} state=$beforeState->${target.scrollState} " +
                            "scroll=$beforeScroll->${nativeHomeScrollPosition(target)} consumedDy=${consumedY - beforeConsumedY} totalDy=$consumedY " +
                            "canScroll=${target.canScrollVertically(-1)}/${target.canScrollVertically(1)} " +
                            "suppressed=${target.isLayoutSuppressed} computing=${target.isComputingLayout} requested=${target.isLayoutRequested} " +
                            "touchMode=${target.isInTouchMode} focus=${focused?.javaClass?.simpleName}@${focused?.let(System::identityHashCode)} " +
                            "focusInTarget=${focused != null && target.findFocus() === focused} " +
                            "grid=${nativeHomeBounds(target, false)} parent=${(target.parent as? android.view.View)?.let { nativeHomeBounds(it, false) }}")
                        if (action == MotionEvent.ACTION_DOWN) assertTrue("The admitted Library must accept the pointer " +
                            "at ${location[0]},$y; $admission; ${trace.last()}", handled)
                    }
                    finally { event.recycle() }
                }
                try {
                    awaitLocal {
                        var started = false
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            val grid = activity.nativeHomeCollection(true) ?: return@onActivity
                            val bounds = nativeHomeBounds(grid) ?: return@onActivity
                            admission = "inputAdmitted=${grid.isPointerInputAdmitted} computing=${grid.isComputingLayout} " +
                                "requested=${grid.isLayoutRequested}; ${nativeHomeGeometryDiagnostic(grid)}"
                            if (!grid.isPointerInputAdmitted || grid.isComputingLayout || grid.isLayoutRequested) return@onActivity
                            // Tab motion can expose laid-out rows before accepting input. Capture
                            // the settled target and deliver DOWN in this same admitted UI turn.
                            target = grid
                            location[0] = bounds.centerX()
                            location[1] = bounds.top + bounds.height() * if (up) .85f else .2f
                            location[2] = bounds.top + bounds.height() * if (up) .15f else .65f
                            down = SystemClock.uptimeMillis()
                            send(activity, MotionEvent.ACTION_DOWN, location[1])
                            started = true
                        }
                        started
                    }
                } catch (failure: Throwable) {
                    failure.addSuppressed(AssertionError("Library pointer admission: $admission"))
                    throw failure
                }
                for (step in 1..12) {
                    SystemClock.sleep(15)
                    scenario.onActivity { send(it, MotionEvent.ACTION_MOVE, location[1] + (location[2] - location[1]) * step / 12f) }
                }
                scenario.onActivity { send(it, MotionEvent.ACTION_UP, location[2]) }
            }
            fun key(code: Int, shift: Boolean = false) = scenario.onActivity { activity ->
                val time = SystemClock.uptimeMillis()
                val modifiers = if (shift) KeyEvent.META_SHIFT_ON else 0
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    verifyHomeWindowInput(activity, scenario)
                    activity.window.injectInputEvent(KeyEvent(time, SystemClock.uptimeMillis(), action, code, 0, modifiers,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                }
            }
            fun focusedField(): android.widget.EditText? {
                var field: android.widget.EditText? = null
                scenario.onActivity { field = nativeTestViews(home).filterIsInstance<android.widget.EditText>()
                    .firstOrNull { it.hasFocus() && nativeTestBounds(it) != null } }
                return field
            }
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                home = NativeReaderHome(activity).apply {
                    onOpen = { opened.set(true) }; onSettings = { settings.set(true) }
                    onLibraryFilter = { text, _ -> requested.set(text) }
                }
                current = NativeReaderHomeState(entries = entries(30), libraryAccessGranted = true,
                    colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                        android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                        android.graphics.Color.GRAY, android.graphics.Color.WHITE))
                home.render(current)
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (480 * density).toInt()))
                })
                requireNotNull(activity.nativeHomeCollection(true, visibleOnly = false)).addOnScrollListener(scrollProbe)
            }
            clickLocal("Library")
            awaitLocal { visible(documents.first().title) && visible("Library: Documents") }
            drag()
            awaitLocal { visible("Library") && visible("Open") && !visible("Library: Documents") }
            scenario.onActivity {
                assertFalse("Clipped search must leave input and accessibility navigation",
                    nativeTestViews(home).filterIsInstance<android.widget.EditText>().any { nativeTestBounds(it) != null })
            }
            var cardFocused = false
            for (step in 0 until 24) {
                key(KeyEvent.KEYCODE_TAB)
                instrumentation.waitForIdleSync()
                assertNull("Tab must skip the collapsed search", focusedField())
                scenario.onActivity { activity -> cardFocused = documents.any { document ->
                    activity.nativeHomeRow(document.title, true)?.let { it.hasFocus() && nativeHomeBounds(it) != null } == true
                } }
                if (cardFocused) break
            }
            assertTrue("The clipped header must not trap Tab before visible documents", cardFocused)
            key(KeyEvent.KEYCODE_R)
            assertEquals("Keys on a visible document must not edit the hidden query", "", requested.get())
            key(KeyEvent.KEYCODE_PAGE_UP)
            awaitLocal { visible("Library: Documents") }
            for (step in 0 until 24) {
                if (focusedField() != null) break
                key(KeyEvent.KEYCODE_TAB, true)
                instrumentation.waitForIdleSync()
            }
            assertNotNull("Hardware Tab must reach the Library search", focusedField())
            key(KeyEvent.KEYCODE_R)
            awaitLocal { requested.get() == "r" && focusedField() != null }
            drag()
            awaitLocal { focusedField() == null && !visible("Library: Documents") }
            assertEquals("Focus recovery must preserve the query", "r", requested.get())
            drag(false)
            awaitLocal { visible("Library: Documents") }
            drag()
            awaitLocal { !visible("Library: Documents") }
            scenario.onActivity { current = current.copy(entries = entries(3)); home.render(current) }
            awaitLocal { documents.take(3).all { visible(it.title) } && visible("Recents") &&
                visible("Library") && visible("Open") && visible("Library: Documents") }
            assertEquals("Fitting-results recovery must preserve the query", "r", requested.get())
            assertTrue("Settings remains available on the expanded Library header", visible("Settings"))
            clickLocal("Open")
            awaitLocal { opened.get() }
            clickLocal("Recents")
            awaitLocal { visible("Settings") }
            clickLocal("Settings")
            awaitLocal { settings.get() }
            scenario.onActivity {
                it.nativeHomeCollection(true, visibleOnly = false)?.removeOnScrollListener(scrollProbe)
                home.release()
            }
        }
    }

    @Test fun retainedLibraryRowsExposeRefreshProgressAndRecoveryAboveTheGrid() {
        val documents = (1L..48L).map { id -> LibraryDocument(id, null, "Refresh %02d.pdf".format(id),
            "application/pdf", 1024, "content://home-refresh/$id", 1, 1) }
        val refreshes = AtomicInteger()
        val releaseRefresh = CompletableDeferred<Unit>()
        lateinit var paging: NativeHomePagingFixture
        val pages = Pager(PagingConfig(pageSize = 48, initialLoadSize = 48, enablePlaceholders = false)) {
            object : PagingSource<Int, LibraryDocument>() {
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, LibraryDocument> {
                    if (params is LoadParams.Refresh && refreshes.incrementAndGet() == 2) {
                        releaseRefresh.await()
                        return LoadResult.Error(IOException("Controlled catalog refresh failure"))
                    }
                    return LoadResult.Page(documents, null, null)
                }
                override fun getRefreshKey(state: PagingState<Int, LibraryDocument>): Int? = null
            }
        }.flow.map { it.libraryEntries("") }
        try { withHomeActivity { scenario ->
            val ui = OwnedReaderFixtureUi(scenario)
            scenario.onActivity { activity ->
                paging = NativeHomePagingFixture(activity, pages, NativeReaderHomeState(libraryAccessGranted = true,
                    colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                        android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                        android.graphics.Color.GRAY, android.graphics.Color.WHITE)))
                val density = activity.resources.displayMetrics.density
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(paging.home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (520 * density).toInt()))
                })
            }
            ui.clickLabel("Library")
            ui.await {
                var enabled = false
                scenario.onActivity { activity ->
                    enabled = activity.nativeHomeRow(documents.first().title, true)?.let { it.isEnabled && it.isClickable } == true
                }
                refreshes.get() == 1 && enabled && ui.visible(documents.first().title)
            }
            scenario.onActivity { paging.refresh() }
            ui.await { refreshes.get() == 2 && ui.visible("Updating documents") }
            assertTrue("Pending refresh must retain the visible document", ui.visible(documents.first().title))
            var owner: ReaderTestActivity? = null
            scenario.onActivity { activity -> activity.verifyTestDisplay(); owner = activity }
            val activity = requireNotNull(owner)
            fun touch(action: Int, x: Float, y: Float, down: Long) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { instrumentation.runOnMainSync {
                    activity.verifyTestDisplay()
                    assertTrue("The owned Library must receive the pointer", activity.dispatchTouchEvent(event))
                } } finally { event.recycle() }
            }
            val viewport = android.graphics.Rect()
            scenario.onActivity {
                val bounds = requireNotNull(nativeHomeBounds(paging.home))
                viewport.set(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
            }
            val down = SystemClock.uptimeMillis()
            val x = viewport.exactCenterX()
            val from = viewport.top + viewport.height() * .85f
            val to = viewport.top + viewport.height() * .1f
            touch(MotionEvent.ACTION_DOWN, x, from, down)
            for (step in 1..12) {
                SystemClock.sleep(16)
                touch(MotionEvent.ACTION_MOVE, x, from + (to - from) * step / 12f, down)
            }
            touch(MotionEvent.ACTION_UP, x, to, down)
            var previous: Pair<String, Rect>? = null
            var stable = 0
            ui.await {
                val document = documents.firstOrNull { ui.visible(it.title) }
                val current = document?.let { value -> ui.labelBounds(value.title)?.let { value.title to it } }
                stable = if (current != null && current == previous) stable + 1 else 0
                previous = current
                !ui.visible("Find documents") && ui.visible("Updating documents") && stable >= 3
            }
            val retained = requireNotNull(previous).first
            val progress = requireNotNull(ui.labelBounds("Updating documents"))
            var paintedProgress: android.graphics.RectF? = null
            var gridBounds: android.graphics.RectF? = null
            var retainedBounds: android.graphics.RectF? = null
            scenario.onActivity { activity ->
                val slot = requireNotNull(paging.home.findViewWithTag<ViewGroup>("library-progress-slot"))
                val indicator = slot.getChildAt(0) as smallthingz.ui.components.NativeIndeterminateLinearProgress
                paintedProgress = nativeTestBounds(indicator)
                gridBounds = activity.nativeHomeCollection(true)?.let { nativeHomeBounds(it) }
                retainedBounds = activity.nativeHomeRow(retained, true)?.let { nativeHomeBounds(it) }
            }
            val paint = requireNotNull(paintedProgress)
            val grid = requireNotNull(gridBounds)
            val card = requireNotNull(retainedBounds)
            val geometry = "semantics=$progress, paint=$paint, grid=$grid, card=$card, viewport=$viewport"
            assertTrue("Collapsed progress must remain inside the owned viewport: $geometry", viewport.contains(progress))
            assertTrue("The progress indicator must have visible pixels: $geometry", paint.width() > 0f && paint.height() > 0f)
            assertTrue("Collapsed progress must stay above the grid: $geometry", paint.bottom <= grid.top)
            assertTrue("Collapsed progress must stay above the visible document: $geometry", paint.bottom <= card.top)
            releaseRefresh.complete(Unit)
            ui.await { ui.visible("Library results couldn't be updated.") && ui.visible("Retry library results") }
            assertTrue("Failed refresh must retain the visible document", ui.visible(retained))
            assertFalse("A failed refresh is not an empty successful search", ui.visible("No matches"))
            assertFalse("Failure must end the refresh indicator", ui.visible("Updating documents"))
            // No scrolling after failure: use an actual owned pointer tap on the visible recovery target.
            val retry = requireNotNull(ui.labelBounds("Retry library results"))
            assertTrue("Retry must be physically inside the owned viewport", viewport.contains(retry))
            assertTrue("Retry must stay above retained covers", retry.bottom <= requireNotNull(ui.labelBounds(retained)).top)
            val tapped = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, retry.exactCenterX(), retry.exactCenterY(), tapped)
            touch(MotionEvent.ACTION_UP, retry.exactCenterX(), retry.exactCenterY(), tapped)
            ui.await { refreshes.get() == 3 && !ui.visible("Retry library results") &&
                !ui.visible("Library results couldn't be updated.") && ui.visible(retained) }
            scenario.onActivity { paging.release() }
        } } finally { releaseRefresh.complete(Unit) }
    }

    @Test fun failedEarlierLibraryPageRetriesWithoutReplacingLoadedCovers() {
        val documents = (1L..24L).map { id ->
            LibraryDocument(id, null, "Earlier %02d.pdf".format(id), "application/pdf", 1024,
                "content://home-prepend/$id", 1, 1)
        }
        val refreshes = AtomicInteger()
        val prepends = AtomicInteger()
        val opened = AtomicReference<LibraryDocument?>()
        val visible = AtomicReference<List<LibraryDocument>>(emptyList())
        // An anchored refresh has earlier rows, just like returning after leading pages were dropped.
        val pages = Pager(PagingConfig(pageSize = 12, initialLoadSize = 12, prefetchDistance = 3,
            maxSize = 36, enablePlaceholders = false), initialKey = 12) {
            object : PagingSource<Int, LibraryDocument>() {
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, LibraryDocument> {
                    if (params is LoadParams.Refresh) refreshes.incrementAndGet()
                    if (params is LoadParams.Prepend && prepends.incrementAndGet() == 1)
                        return LoadResult.Error(IOException("Earlier page unavailable"))
                    val boundary = params.key ?: 12
                    val start = if (params is LoadParams.Prepend) (boundary - params.loadSize).coerceAtLeast(0) else boundary
                    val end = if (params is LoadParams.Prepend) boundary else (start + params.loadSize).coerceAtMost(documents.size)
                    return LoadResult.Page(documents.subList(start, end), if (start == 0) null else start,
                        if (end == documents.size) null else end)
                }
                override fun getRefreshKey(state: PagingState<Int, LibraryDocument>): Int? = null
            }
        }.flow.map { it.libraryEntries("") }
        val cover = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.MAGENTA) }
        try {
            withHomeActivity { scenario ->
                lateinit var paging: NativeHomePagingFixture
                scenario.onActivity { activity ->
                    val state = NativeReaderHomeState(libraryPreviews = mapOf(13L to LibraryCover(1, null, "application/pdf", cover)),
                        colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                            android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                            android.graphics.Color.GRAY, android.graphics.Color.WHITE))
                    paging = NativeHomePagingFixture(activity, pages, state)
                    paging.home.onLibrary = opened::set
                    paging.home.onLibraryVisible = visible::set
                    val density = activity.resources.displayMetrics.density
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        addView(paging.home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (480 * density).toInt()))
                    })
                }
                clickLabel("Library")
                awaitHome { prepends.get() == 1 && count("Retry earlier documents") == 1 && count(documents[12].title) == 1 }
                awaitHome { previewPixels(scenario) > 1000 }
                clickLabel(documents[12].title)
                awaitHome { opened.get() == documents[12] }
                assertEquals("A failed earlier page must not refresh current covers", 1, refreshes.get())
                clickLabel("Retry earlier documents")
                awaitHome { prepends.get() == 2 && count("Retry earlier documents") == 0 }
                repeat(4) {
                    if (documents.take(12).none { count(it.title) > 0 }) {
                        assertTrue("Earlier rows must be reachable with accessibility scrolling", visit { node ->
                            node.isVisibleToUser && !matches(node, "Document tabs") && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD } &&
                                performOwnedAction(node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                        })
                        instrumentation.waitForIdleSync()
                        SystemClock.sleep(100)
                    }
                }
                awaitHome { documents.take(12).any { count(it.title) == 1 } }
                assertEquals("Retry must reload only the failed earlier page", 1, refreshes.get())
                assertTrue("Grouped lazy keys must not duplicate documents", documents.all { count(it.title) <= 1 })
                awaitHome {
                    val shown = documents.filter { count(it.title) == 1 }.map { it.id }.toSet()
                    shown.isNotEmpty() && visible.get().map { it.id }.toSet().containsAll(shown)
                }
                val earlier = documents.take(12).first { count(it.title) == 1 }
                clickLabel(earlier.title)
                awaitHome { opened.get() == earlier }
                scenario.onActivity { paging.release() }
            }
        } finally { cover.recycle() }
    }

    @Test fun swipingTabsPreservesLibraryFilterAndScrollWithBottomActions() {
        val documents = (1L..45L).map { id -> LibraryDocument(id, null, "Swipe %02d.pdf".format(id),
            "application/pdf", 1024, "content://home-swipe/$id", 1, 1) }
        val pages = MutableStateFlow(libraryPageData(documents))
        val requested = AtomicReference<Pair<String, LibraryCategory?>>()
        val selected = AtomicBoolean()
        val opened = AtomicBoolean()
        withHomeActivity { scenario ->
            val ui = OwnedReaderFixtureUi(scenario)
            lateinit var home: NativeReaderHome
            var consumedY = 0
            val scrollProbe = object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) { consumedY += dy }
            }
            scenario.onActivity { activity ->
                val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY, android.graphics.Color.BLUE,
                    android.graphics.Color.WHITE, android.graphics.Color.LTGRAY, android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                home = NativeReaderHome(activity).apply {
                    onOpen = { opened.set(true) }; onLibrarySelected = selected::set
                    onLibraryFilter = { text, category -> requested.set(text to category) }
                    render(NativeReaderHomeState(entries = documents.map { LibraryEntry.Document(it) }, colors = colors))
                }
                val density = activity.resources.displayMetrics.density
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (520 * density).toInt()))
                })
                requireNotNull(activity.nativeHomeCollection(true, visibleOnly = false)).addOnScrollListener(scrollProbe)
            }
            fun gridBounds(): android.graphics.RectF? {
                var result: android.graphics.RectF? = null
                scenario.onActivity { activity ->
                    result = activity.nativeHomeCollection(true)?.let { nativeHomeBounds(it) }
                }
                return result
            }
            var lastGestureTrace = emptyList<String>()
            var lastGestureStart = "No gesture dispatched"
            fun awaitTab(page: Int) {
                try {
                    ui.await {
                        var settled = false
                        scenario.onActivity { activity ->
                            val target = activity.nativeHomeCollection(page == 1)
                            settled = target?.isPointerInputAdmitted == true && !target.isComputingLayout &&
                                !target.isLayoutRequested && selected.get() == (page == 1)
                        }
                        settled
                    }
                } catch (failure: AssertionError) {
                    var state = "No post-timeout snapshot"
                    try { scenario.onActivity { state = ownedHomeInputState(it) } }
                    catch (diagnostic: Throwable) { failure.addSuppressed(diagnostic) }
                    failure.addSuppressed(AssertionError("Expected tab=$page selectedLibrary=${selected.get()}; after=$state; " +
                        "beforeGesture=$lastGestureStart; gesture=${lastGestureTrace.joinToString(" | ")}"))
                    throw failure
                }
            }
            fun geometry(): String {
                var result = "No owned geometry"
                scenario.onActivity { activity ->
                    val grid = activity.nativeHomeCollection(true)
                    val first = activity.nativeHomeRow(documents.first().title, true)
                    result = "grid=${grid?.let { nativeHomeBounds(it) }}, scroll=${grid?.let(::nativeHomeScrollPosition)}, " +
                        "first=${first?.let { nativeHomeBounds(it) }}, firstUnclipped=${first?.let { nativeHomeBounds(it, false) }}, " +
                        "inputAdmitted=${grid?.isPointerInputAdmitted}, pointer=${grid?.isPointerSequenceActive}/${grid?.pointerSequenceEndAction}, " +
                        "scrollState=${grid?.scrollState}, layoutSuppressed=${grid?.isLayoutSuppressed}, filter=${requested.get()}"
                }
                return result
            }
            fun drag(horizontal: Boolean, forward: Boolean) {
                var owner: ReaderTestActivity? = null
                scenario.onActivity { activity -> activity.verifyTestDisplay(); owner = activity }
                val activity = requireNotNull(owner)
                var area: android.graphics.RectF? = null
                lateinit var target: NativeHomeCollectionView
                scenario.onActivity {
                    target = requireNotNull(it.nativeHomeCollection(if (horizontal) !forward else true))
                    area = nativeHomeBounds(target)
                }
                val bounds = requireNotNull(area)
                val trace = ArrayList<String>(14)
                val from = if (forward) .99f else .01f
                val to = if (forward) .15f else .85f
                val verticalStart = bounds.top + bounds.height() * .85f
                // The collapsing search header consumes part of a grid-local swipe. Continue
                // the same owned gesture toward the pager top, where the grid will expand.
                val verticalEnd = bounds.top + bounds.height() * if (forward) .05f else .95f
                if (!horizontal && forward) {
                    var first: android.graphics.RectF? = null
                    scenario.onActivity { first = it.nativeHomeRow(documents.first().title, true)?.let { row -> nativeHomeBounds(row) } }
                    val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
                    assertTrue("The single swipe must clear the first cover after header collapse: " + geometry(),
                        verticalStart - verticalEnd > requireNotNull(first).bottom - bounds.top + slop)
                }
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, fraction: Float) {
                    val x = if (horizontal) bounds.left + bounds.width() * fraction else bounds.centerX()
                    val progress = (fraction - from) / (to - from)
                    val y = if (horizontal) bounds.top + bounds.height() * .55f
                        else verticalStart + (verticalEnd - verticalStart) * progress
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    var dispatchFailure: Throwable? = null
                    try { instrumentation.runOnMainSync { try {
                        activity.verifyTestDisplay()
                        if (action == MotionEvent.ACTION_DOWN) lastGestureStart =
                            "horizontal=$horizontal forward=$forward selectedLibrary=${selected.get()}; ${ownedHomeInputState(activity)}"
                        val beforeState = target.scrollState
                        val beforeScroll = nativeHomeScrollPosition(target)
                        val beforeConsumedY = consumedY
                        val handled = activity.dispatchTouchEvent(event)
                        val focused = activity.window.decorView.findFocus()
                        trace.add("action=$action xy=$x,$y handled=$handled inputAdmitted=${target.isPointerInputAdmitted} " +
                            "pointer=${target.isPointerSequenceActive}/${target.pointerSequenceEndAction} state=$beforeState->${target.scrollState} " +
                            "scroll=$beforeScroll->${nativeHomeScrollPosition(target)} consumedDy=${consumedY - beforeConsumedY} totalDy=$consumedY " +
                            "canScroll=${target.canScrollVertically(-1)}/${target.canScrollVertically(1)} " +
                            "suppressed=${target.isLayoutSuppressed} computing=${target.isComputingLayout} requested=${target.isLayoutRequested} " +
                            "touchMode=${target.isInTouchMode} focus=${focused?.javaClass?.simpleName}@${focused?.let(System::identityHashCode)} " +
                            "focusInTarget=${focused != null && target.findFocus() === focused} " +
                            "grid=${nativeHomeBounds(target, false)} parent=${(target.parent as? android.view.View)?.let { nativeHomeBounds(it, false) }}")
                        assertTrue("Owned Home must receive the swipe; ${trace.last()}", handled)
                        if (!horizontal) {
                            assertTrue("The intended Library must retain pointer ownership; ${trace.last()}",
                                if (action == MotionEvent.ACTION_UP) !target.isPointerSequenceActive &&
                                    target.pointerSequenceEndAction == MotionEvent.ACTION_UP else target.isPointerSequenceActive)
                        }
                    } catch (failure: Throwable) { dispatchFailure = failure } }
                        dispatchFailure?.let { throw it }
                    } finally { event.recycle() }
                }
                try {
                    send(MotionEvent.ACTION_DOWN, from)
                    for (step in 1..12) { SystemClock.sleep(15); send(MotionEvent.ACTION_MOVE, from + (to - from) * step / 12f) }
                    send(MotionEvent.ACTION_UP, to)
                } catch (failure: Throwable) {
                    failure.addSuppressed(AssertionError("Owned swipe trace: ${trace.joinToString(" | ")}"))
                    throw failure
                } finally { lastGestureTrace = trace.toList() }
            }
            ui.await { var ready = false; scenario.onActivity { ready = it.nativeHomeCollection(false) != null }; ready }
            drag(horizontal = true, forward = true)
            awaitTab(1)
            ui.await { var visible = false; scenario.onActivity { visible = it.nativeHomeRow(documents.first().title, true) != null }; selected.get() && visible }
            scenario.onActivity {
                nativeTestViews(home).filterIsInstance<android.widget.EditText>().first().setText("swp")
            }
            ui.await { requested.get() == ("swp" to null) }
            val beforeScroll = geometry()
            drag(horizontal = false, forward = true)
            try { ui.await { var visible = false; scenario.onActivity { visible = it.nativeHomeRow(documents.first().title, true) != null }; !visible } }
            catch (failure: AssertionError) {
                throw AssertionError("${failure.message}; before=$beforeScroll; after=${geometry()}; " +
                    "gesture=${lastGestureTrace.joinToString(" | ")}", failure)
            }
            var anchor = ""
            scenario.onActivity { activity -> anchor = documents.first { activity.nativeHomeRow(it.title, true) != null }.title }
            drag(horizontal = true, forward = false)
            awaitTab(0)
            ui.await { !selected.get() && ui.countLabel("Recents") == 1 && ui.countLabel("Library") == 1 }
            drag(horizontal = true, forward = true)
            awaitTab(1)
            ui.await { var ready = false; scenario.onActivity { ready = it.nativeHomeRow(anchor, true) != null && it.nativeHomeRow(documents.first().title, true) == null }; selected.get() && ready }
            assertEquals("Tab swipes must preserve the filter", "swp" to null, requested.get())
            val nav = requireNotNull(ui.labelBounds("Library"))
            val open = requireNotNull(ui.labelBounds("Open"))
            assertTrue("Open floats above the bottom navigation", open.bottom <= nav.top)
            assertTrue("Open stays on the right", open.centerX() > nav.left)
            ui.clickLabel("Open")
            ui.await { opened.get() }
            scenario.onActivity {
                it.nativeHomeCollection(true, visibleOnly = false)?.removeOnScrollListener(scrollProbe)
                home.release()
            }
        }
    }

    @Test fun mixedLibraryUsesThreePhoneColumnsAndAdaptsToLargeText() {
        val pptx = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = listOf("A.pptx", "B.pptx", "C.pps", "D.pptx", "E.pptx", "F.xlsx").mapIndexed { index, title ->
            LibraryDocument(index + 1L, null, title, when {
                title.endsWith(".pps") -> "application/vnd.ms-powerpoint"
                title.endsWith(".xlsx") -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                else -> pptx
            }, 1024, "content://home-mixed-covers/${index + 1}", 1, 1)
        }
        val entries = documents.map { LibraryEntry.Document(it) }
        val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY, android.graphics.Color.BLUE,
            android.graphics.Color.WHITE, android.graphics.Color.LTGRAY, android.graphics.Color.GRAY, android.graphics.Color.WHITE)
        val opened = AtomicInteger()
        val bitmap = android.graphics.Bitmap.createBitmap(160, 90, android.graphics.Bitmap.Config.ARGB_8888)
        try { withHomeActivity { scenario ->
            val ui = OwnedReaderFixtureUi(scenario)
            fun card(activity: ReaderTestActivity, title: String) = activity.nativeHomeRow(title, true)
            fun geometry(view: android.view.View) = requireNotNull(nativeHomeBounds(view, clipped = false))
            for (scale in listOf(1f, 2f)) {
                lateinit var home: NativeReaderHome
                scenario.onActivity { activity ->
                    val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = scale }
                    val context = activity.createConfigurationContext(configuration)
                    home = NativeReaderHome(context).apply {
                        onLibrary = { opened.incrementAndGet() }
                        render(NativeReaderHomeState(entries = entries, colors = colors))
                    }
                    val density = context.resources.displayMetrics.density
                    activity.setContentView(android.widget.FrameLayout(activity).apply {
                        addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (720 * density).toInt()))
                    })
                }
                ui.clickLabel("Library")
                ui.await {
                    var settled = false
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val library = activity.nativeHomeCollection(true)
                        val columns = (library?.layoutManager as? androidx.recyclerview.widget.StaggeredGridLayoutManager)?.spanCount
                        settled = columns != null && documents.take(columns).all { card(activity, it.title) != null }
                    }
                    settled
                }
                var before = emptyList<android.graphics.RectF>()
                scenario.onActivity { activity ->
                    val library = requireNotNull(activity.nativeHomeCollection(true))
                    val columns = (library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount
                    if (scale == 1f) assertEquals("A standard phone fits three cover previews", 3, columns)
                    else assertTrue("Large font scale gives each cover more room", columns < 3)
                    assertEquals(entries.map { it.key }, library.committedItems.map { it.key })
                    val cards = documents.take(columns).map { requireNotNull(card(activity, it.title)) }
                    assertEquals(columns, cards.map { geometry(it).left }.distinct().size)
                    before = cards.map(::geometry)
                    home.render(NativeReaderHomeState(entries = entries, libraryPreviews = documents.associate { it.id to LibraryCover(it.revision, it.hash, it.mimeType, bitmap) }, colors = colors))
                }
                val frames = CountDownLatch(1)
                val frameFailure = AtomicReference<Throwable?>()
                scenario.onActivity { activity ->
                    fun nextFrame(remaining: Int) {
                        activity.window.decorView.postOnAnimation {
                            try {
                                activity.verifyTestDisplay()
                                check(activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED)
                                if (remaining == 1) frames.countDown() else nextFrame(remaining - 1)
                            } catch (failure: Throwable) { frameFailure.set(failure); frames.countDown() }
                        }
                    }
                    nextFrame(2)
                }
                assertTrue("Owned thumbnail frames must complete", frames.await(5, TimeUnit.SECONDS))
                frameFailure.get()?.let { throw it }
                scenario.onActivity { activity ->
                    assertEquals("Thumbnail arrival must preserve the measured slots and lane positions", before,
                        documents.take(before.size).map { card(activity, it.title)?.let { node -> geometry(node) } })
                    home.release()
                }
            }
            assertEquals("Layout and thumbnail arrival must not open a document", 0, opened.get())
        } } finally { bitmap.recycle() }
    }

    @Test fun pinchingLibraryCoversResizesWithoutOpeningDocumentsAndKeepsAccessibleControls() =
        assertLibraryCoverDensity(1f)

    @Test fun largeFontLibraryDensityStillChangesCoversAndPreservesTheirAnchor() =
        assertLibraryCoverDensity(2f)

    private fun assertLibraryCoverDensity(fontScale: Float) {
        val documents = (1L..30L).map { id -> LibraryDocument(id, null, "Pinch %02d.pdf".format(id),
            "application/pdf", 1024, "content://home-pinch/$id", 1, 1) }
        val opened = AtomicInteger()
        withHomeActivity { scenario ->
            lateinit var home: NativeReaderHome
            scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { this.fontScale = fontScale }
                val context = activity.createConfigurationContext(configuration)
                home = NativeReaderHome(context)
                home.onLibrary = { opened.incrementAndGet() }
                val colors = NativeHomeColors(android.graphics.Color.BLACK, android.graphics.Color.DKGRAY,
                    android.graphics.Color.BLUE, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY,
                    android.graphics.Color.GRAY, android.graphics.Color.WHITE)
                home.render(NativeReaderHomeState(entries = documents.map { LibraryEntry.Document(it) },
                    libraryAccessGranted = true, colors = colors))
                val density = activity.resources.displayMetrics.density
                activity.setContentView(android.widget.FrameLayout(activity).apply {
                    addView(home, android.widget.FrameLayout.LayoutParams((360 * density).toInt(), (600 * density).toInt()))
                })
            }
            fun grid(activity: ReaderTestActivity) = activity.nativeHomeCollection(true)
            fun firstCard(activity: ReaderTestActivity) = activity.nativeHomeRow(documents.first().title, true)
            fun bounds(view: android.view.View) = requireNotNull(nativeHomeBounds(view, clipped = false))
            fun clippedFraction(activity: ReaderTestActivity): Float? {
                val card = firstCard(activity) ?: return null
                val viewport = grid(activity)?.let { nativeHomeBounds(it) } ?: return null
                return (viewport.top - bounds(card).top) / card.height
            }
            fun firstCardWidth(): Int? {
                var width: Int? = null
                scenario.onActivity { activity -> width = firstCard(activity)?.width }
                return width
            }
            var phase = "launch"
            var positionDetail = "not positioned"
            val dispatched = ArrayList<String>()
            fun inputDetail(activity: ReaderTestActivity): String {
                val card = firstCard(activity)
                val actions = nativeActionLabels(grid(activity))
                return "density=${nativeStateDescription(grid(activity))} " +
                    "coverEnabled=${card != null && card.isEnabled} " +
                    "densityActions=${actions} fontScale=$fontScale"
            }
            fun awaitPinch(ready: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (ready()) return
                    SystemClock.sleep(30)
                }
                var geometry = "no owned geometry"
                scenario.onActivity { activity ->
                    val card = firstCard(activity)
                    geometry = "grid=${grid(activity)?.let { nativeHomeBounds(it) }} card=${card?.let { "${it.width}x${it.height}" }} " +
                        "cardY=${card?.let { bounds(it).top }} fraction=${clippedFraction(activity)}; ${inputDetail(activity)}"
                }
                fail("Pinch did not settle: phase=$phase; $positionDetail; $geometry; dispatched=$dispatched")
            }
            fun awaitSize(label: String) = awaitPinch {
                var ready = false
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    ready = nativeStateDescription(grid(activity)) == "$label document covers"
                }
                ready
            }
            fun pinch(expand: Boolean) {
                var touchActivity: ReaderTestActivity? = null
                var bounds: android.graphics.RectF? = null
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    bounds = requireNotNull(nativeHomeBounds(requireNotNull(grid(activity))))
                    val card = requireNotNull(firstCard(activity))
                    val expectedAction = if (expand) "Larger covers" else "Smaller covers"
                    assertFalse("Pinch must start on the enabled Library: ${inputDetail(activity)}",
                        !card.isEnabled)
                    assertTrue("Pinch action must be installed before DOWN: ${inputDetail(activity)}",
                        nativeActionLabels(grid(activity))
                            .any { it == expectedAction })
                    dispatched += "before DOWN: expand=$expand bounds=$bounds ${inputDetail(activity)}"
                    touchActivity = activity
                }
                val activity = requireNotNull(touchActivity)
                val area = requireNotNull(bounds)
                val center = area.centerX()
                val touchY = area.top + area.height() * .35f
                val from = area.width() * if (expand) .1f else .23f
                val to = area.width() * if (expand) .23f else .1f
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, distance: Float, count: Int) {
                    val properties = Array(count) { id -> MotionEvent.PointerProperties().apply {
                        this.id = id; toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coordinates = Array(count) { id -> MotionEvent.PointerCoords().apply {
                        x = center + if (id == 0) -distance else distance
                        y = touchY; pressure = 1f; size = 1f
                    } }
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, properties, coordinates,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    // ActivityScenario.onActivity waits for global idleness before entering the
                    // callback. A held pointer may keep the UI animating; dispatch on main directly.
                    try { instrumentation.runOnMainSync {
                        activity.verifyTestDisplay()
                        val accepted = activity.dispatchTouchEvent(event)
                        dispatched += "${event.actionMasked}/${event.pointerCount}@${event.eventTime - down}ms " +
                            "distance=$distance accepted=$accepted"
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            dispatched += "after UP: ${inputDetail(activity)}"
                        }
                        assertTrue("The owned Library must receive the pinch", accepted)
                    } } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, from, 1)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), from, 2)
                for (step in 1..12) {
                    SystemClock.sleep(16)
                    send(MotionEvent.ACTION_MOVE, from + (to - from) * step / 12f, 2)
                }
                send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), to, 2)
                send(MotionEvent.ACTION_UP, to, 1)
            }
            scenario.onActivity {
                val tab = requireNotNull(nativeTestTextAction(home, "Library"))
                assertTrue(tab.performClick())
            }
            phase = "settle Library tab before pinch"
            awaitPinch {
                var settled = false
                scenario.onActivity { activity ->
                    val card = firstCard(activity)
                    val inputReady = card != null && card.isEnabled &&
                        nativeActionLabels(grid(activity)).any { it == "Larger covers" }
                    positionDetail = "Library inputReady=$inputReady; ${inputDetail(activity)}"
                    settled = inputReady
                }
                settled
            }
            awaitSize("Small")
            awaitPinch { firstCardWidth() != null }
            phase = "enlarge small covers"
            val before = requireNotNull(firstCardWidth())
            pinch(expand = true)
            awaitSize("Medium")
            awaitPinch { (firstCardWidth() ?: 0) > before }
            phase = "enlarge medium covers"
            val mediumWidth = requireNotNull(firstCardWidth())
            pinch(expand = true)
            awaitSize("Large")
            awaitPinch { (firstCardWidth() ?: 0) > mediumWidth }
            phase = "position clipped anchor"
            var consumed: Int? = null
            var requests = 0
            awaitPinch {
                    var ready = false
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        val area = requireNotNull(grid(activity))
                        val card = requireNotNull(firstCard(activity))
                        val fraction = requireNotNull(clippedFraction(activity))
                        positionDetail = "requests=$requests consumed=$consumed fraction=$fraction"
                        ready = fraction in 0.65f..0.8f
                        if (!ready) {
                            // Collapsing controls changes the grid viewport after the first scroll.
                            // Recompute from completed movement and the actual current geometry.
                            check(requests < 4) { "Could not position clipped anchor: $positionDetail" }
                            val dy = bounds(card).top - requireNotNull(nativeHomeBounds(area)).top + card.height * .72f
                            requests++
                            val before = nativeHomeScrollPosition(area)
                            area.scrollBy(0, dy.toInt())
                            consumed = nativeHomeScrollPosition(area) - before
                        }
                    }
                    ready
            }
            phase = "shrink clipped anchor to medium"
            pinch(expand = false)
            awaitSize("Medium")
            awaitPinch {
                var retained = false
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    retained = clippedFraction(activity)?.let { it in 0.55f..0.87f } == true
                }
                retained
            }
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                val action = requireNotNull(nativeHomeAction(requireNotNull(grid(activity)), "Smaller covers"))
                assertTrue(action())
            }
            phase = "accessible shrink clipped anchor to small"
            awaitSize("Small")
            awaitPinch {
                var retained = false
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    retained = clippedFraction(activity)?.let { it in 0.45f..0.9f } == true
                }
                retained
            }
            assertEquals("Resizing must never open the document beneath either finger", 0, opened.get())
            scenario.onActivity { home.release() }
        }
    }

    private fun nativeStateDescription(view: android.view.View?): String? = view?.createAccessibilityNodeInfo()?.let { node ->
        try { AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString() }
        finally { @Suppress("DEPRECATION") node.recycle() }
    }

    private fun nativeActionLabels(view: android.view.View?): List<String> = view?.createAccessibilityNodeInfo()?.let { node ->
        try { node.actionList.mapNotNull { it.label?.toString() } }
        finally { @Suppress("DEPRECATION") node.recycle() }
    }.orEmpty()

    // Static test data must explicitly finish loading, including empty filter results.
    private fun libraryPageData(documents: List<LibraryDocument>, key: String = "") = PagingData.from(documents,
        sourceLoadStates = LoadStates(LoadState.NotLoading(false), LoadState.NotLoading(true), LoadState.NotLoading(true)))
        .libraryEntries(key)

    private fun revealControls(label: String) {
        awaitHome(detail = { "Missing $label and a backward accessibility action" }) {
            count(label) > 0 || visit { node ->
                node.isVisibleToUser && !matches(node, "Document tabs") && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD } &&
                    performOwnedAction(node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
        }
        awaitHome { count(label) == 1 }
    }

    private fun dragList(scenario: ActivityScenario<ReaderTestActivity>, library: Boolean, up: Boolean) {
        lateinit var target: NativeHomeCollectionView
        var x = 0f
        var from = 0f
        var to = 0f
        var start = 0L
        var pressed = false
        fun send(action: Int, y: Float) = scenario.onActivity { activity ->
            verifyHomeWindowInput(activity, scenario)
            check(target === activity.nativeHomeCollection(library, visibleOnly = false) &&
                target.rootView === activity.window.decorView && target.isAttachedToWindow)
            if (action != MotionEvent.ACTION_CANCEL) check(target.isPointerInputAdmitted) {
                "The owned collection stopped admitting this drag"
            }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue("The owned Home must accept its pointer event", activity.dispatchTouchEvent(event)) }
            finally { event.recycle() }
        }
        var failure: Throwable? = null
        try {
            awaitHome {
                var ready = false
                scenario.onActivity { activity ->
                    verifyHomeWindowInput(activity, scenario)
                    val collection = activity.nativeHomeCollection(library) ?: return@onActivity
                    val box = nativeHomeBounds(collection) ?: return@onActivity
                    if (!collection.isPointerInputAdmitted || collection.isLayoutRequested ||
                        collection.isComputingLayout || box.height() <= 80f) return@onActivity
                    target = collection
                    // Native bounds are already in this Activity's window coordinates. Keep
                    // them fixed throughout the original 14-event physical pointer sequence.
                    x = box.centerX()
                    from = box.top + box.height() * if (up) .85f else .2f
                    to = box.top + box.height() * if (up) .15f else .65f
                    start = SystemClock.uptimeMillis()
                    val event = MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, x, from, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try {
                        assertTrue("The admitted owned collection must accept DOWN", activity.dispatchTouchEvent(event))
                        pressed = true
                    } finally { event.recycle() }
                    ready = true
                }
                ready
            }
            for (step in 1..12) {
                SystemClock.sleep(15)
                send(MotionEvent.ACTION_MOVE, from + (to - from) * step / 12f)
            }
            send(MotionEvent.ACTION_UP, to)
            pressed = false
            instrumentation.waitForIdleSync()
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            if (pressed) try { send(MotionEvent.ACTION_CANCEL, to) }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun previewPixels(scenario: ActivityScenario<ReaderTestActivity>): Int {
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1); val status = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        try {
            scenario.onActivity { activity ->
                val view = activity.window.decorView
                if (view.width > 0 && view.height > 0) {
                    bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    PixelCopy.request(activity.window, bitmap!!, { status.set(it); done.countDown() }, Handler(Looper.getMainLooper()))
                } else done.countDown()
            }
            val image = bitmap ?: return 0
            assertTrue("Preview capture timed out", done.await(5, TimeUnit.SECONDS))
            if (status.get() == PixelCopy.ERROR_SOURCE_NO_DATA) return 0
            assertEquals(PixelCopy.SUCCESS, status.get())
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return pixels.count { it == android.graphics.Color.MAGENTA }
        } finally { bitmap?.recycle() }
    }

    /** Bounded failure/pre-gesture evidence from this fixture's ordinary View tree. */
    private fun ownedHomeInputState(activity: ReaderTestActivity): String {
        activity.verifyTestDisplay()
        val focused = activity.window.decorView.findFocus()
        val collections = activity.nativeHomeCollectionCandidates().take(4).map { grid ->
            "library=${grid.isLibraryCollection} identity=${System.identityHashCode(grid)} " +
                "inputAdmitted=${grid.isPointerInputAdmitted} visibility=${grid.visibility} shown=${grid.isShown} attached=${grid.isAttachedToWindow} " +
                "frame=${grid.left},${grid.top},${grid.right},${grid.bottom} visible=${nativeHomeBounds(grid)} full=${nativeHomeBounds(grid, false)} " +
                "parent=${(grid.parent as? android.view.View)?.let { nativeHomeBounds(it, false) }} translation=${grid.translationX},${grid.translationY} " +
                "state=${grid.scrollState} scroll=${nativeHomeScrollPosition(grid)} pointer=${grid.isPointerSequenceActive}/${grid.pointerSequenceEndAction} " +
                "computing=${grid.isComputingLayout} requested=${grid.isLayoutRequested} suppressed=${grid.isLayoutSuppressed} " +
                "canScroll=${grid.canScrollVertically(-1)}/${grid.canScrollVertically(1)} touchMode=${grid.isInTouchMode} " +
                "ownsFocus=${focused != null && grid.findFocus() === focused}"
        }
        val labels = setOf("Recents", "Library", "Open", "Library: Documents", "Find documents")
        val controls = nativeTestViews(activity.window.decorView).filter { view ->
            view.contentDescription?.toString() in labels || view is android.widget.TextView && view.text?.toString() in labels
        }.take(12).map { view ->
            "${view.contentDescription ?: (view as? android.widget.TextView)?.text}:visible=${nativeTestBounds(view)} " +
                "enabled=${view.isEnabled} selected=${view.isSelected} focused=${view.hasFocus()}"
        }.toList()
        return "lifecycle=${activity.lifecycle.currentState} windowFocused=${activity.window.decorView.hasWindowFocus()} " +
            "focus=${focused?.javaClass?.simpleName}@${focused?.let(System::identityHashCode)} collections=$collections controls=$controls"
    }

    private fun toggleLibraryType(
        scenario: ActivityScenario<ReaderTestActivity>,
        home: NativeReaderHome,
        type: LibraryCategory,
        included: Boolean,
    ): PopupWindow {
        clickLabel("Filter documents")
        var current: PopupWindow? = null
        awaitHome {
            scenario.onActivity {
                val dialog = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single().currentFilterMenu
                current = dialog?.takeIf { it.isShowing && it.libraryFilterBody.isAttachedToWindow &&
                    it.libraryFilterBody.isShown && it.libraryFilterBody.hasWindowFocus() && it.libraryFilterBody.width > 0 }
            }
            current != null
        }
        val dialog = requireNotNull(current)
        scenario.onActivity {
            val checkbox = nativeTestViews(dialog.libraryFilterBody).filterIsInstance<NativeChip>()
                .single { it.contentDescription?.toString() == "Library: ${type.label}" }
            assertEquals("The menu starts from the retained mask", !included, checkbox.isChecked)
            assertTrue("The native checkbox accepts its live change", checkbox.performClick())
            assertEquals(included, checkbox.isChecked)
        }
        return dialog
    }

    private fun dismissLibraryFilter(
        scenario: ActivityScenario<ReaderTestActivity>, home: NativeReaderHome,
    ) {
        lateinit var controls: NativeLibraryControls
        lateinit var dialog: PopupWindow
        scenario.onActivity {
            controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
            dialog = requireNotNull(controls.currentFilterMenu)
            dialog.dismiss()
        }
        awaitHome {
            var finished = false
            scenario.onActivity {
                finished = !dialog.isShowing && controls.currentFilterMenu == null && home.hasWindowFocus()
            }
            finished
        }
    }

    private fun awaitHome(detail: () -> String = { "" }, predicate: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < end) { if (predicate()) return; SystemClock.sleep(30) }
        fail("Home did not settle. ${detail()}; ${homeWindow()}")
    }
    private fun homeWindow(): String {
        val scope = homeScope ?: return "No active Home fixture"
        var detail = "No current Home Activity"
        return runCatching {
            scope.scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                detail = "task=${activity.taskId}/${scope.task}, display=${activity.window.decorView.display?.displayId}/${scope.display}; " +
                    ownedHomeInputState(activity)
            }
            detail
        }.getOrElse { "Owned Home diagnostic unavailable: ${it.javaClass.simpleName}: ${it.message}" }
    }
    private fun matches(node: AccessibilityNodeInfo, label: String) =
        node.contentDescription?.toString() == label || node.text?.toString()?.lineSequence()?.any { it == label } == true
    private data class DocumentRowInfo(val bounds: Rect, val state: String?)
    private fun documentRow(label: String): DocumentRowInfo? {
        var result: DocumentRowInfo? = null
        visit { node ->
            if (node.isVisibleToUser && matches(node, label)) result = rowOwner(node)
            result != null
        }
        return result
    }
    // Native title text may sit beneath the clickable row that owns its state and hit bounds.
    @Suppress("DEPRECATION")
    private fun rowOwner(node: AccessibilityNodeInfo, depth: Int = 0): DocumentRowInfo? {
        if (!node.refresh() || !ownedNode(node) ||
            !node.isVisibleToUser || !node.isEnabled) return null
        if (node.isClickable) return DocumentRowInfo(Rect().also(node::getBoundsInScreen),
            AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
        if (depth == 16) return null
        val parent = node.parent ?: return null
        return try { rowOwner(parent, depth + 1) } finally { parent.recycle() }
    }
    private fun count(label: String): Int {
        var result = 0
        visit { if (it.isVisibleToUser && matches(it, label)) result++; false }
        return result
    }
    private fun clickLabel(label: String) = awaitHome { visit { it.isVisibleToUser && matches(it, label) && click(it) } }

    @Suppress("DEPRECATION")
    private fun visit(action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val target = ownedHomeWindow() ?: return false
        val displays = instrumentation.uiAutomation.windowsOnAllDisplays
        try {
            val window = displays[target.display]?.singleOrNull {
                it.displayId == target.display && it.id == target.window
            } ?: return false
            val root = window.root ?: return false
            val previousWindow = visitingHomeWindow
            try {
                if (ownedHomeWindow() != target || root.windowId != target.window ||
                    root.packageName?.toString() != "app.smallthingz.alldoc") return false
                visitingHomeWindow = target
                return visit(root, 0, intArrayOf(0), action)
            } finally {
                visitingHomeWindow = previousWindow
                root.recycle()
            }
        } finally {
            for (index in 0 until displays.size()) displays.valueAt(index).forEach { it.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun visit(node: AccessibilityNodeInfo, depth: Int, visited: IntArray,
        action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (depth > 24 || visited[0]++ >= 512 || !node.refresh() || !ownedNode(node)) return false
        if (action(node)) return true
        for (index in 0 until minOf(node.childCount, 64)) {
            val child = node.getChild(index) ?: continue
            try { if (visit(child, depth + 1, visited, action)) return true }
            finally { child.recycle() }
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun click(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (!node.refresh() || !ownedNode(node) ||
            !node.isVisibleToUser || !node.isEnabled) return false
        if (node.isClickable) return node.isEnabled && node.isVisibleToUser &&
            performOwnedAction(node, AccessibilityNodeInfo.ACTION_CLICK)
        if (depth == 16) return false
        val parent = node.parent ?: return false
        return try { click(parent, depth + 1) } finally { parent.recycle() }
    }
}
