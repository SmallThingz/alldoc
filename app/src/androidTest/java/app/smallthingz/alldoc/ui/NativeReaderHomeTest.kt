package app.smallthingz.alldoc.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.paging.AsyncPagingDataDiffer
import androidx.paging.LoadState
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.DocumentMetadata
import app.smallthingz.alldoc.state.DocumentState
import app.smallthingz.alldoc.state.LibraryCatalog
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryDocument
import app.smallthingz.alldoc.state.LibraryFile
import app.smallthingz.alldoc.state.LibraryFolderEntry
import app.smallthingz.alldoc.state.LibraryFolderKey
import app.smallthingz.alldoc.state.LibraryFolderPath
import app.smallthingz.alldoc.state.LibraryFolderSegment
import app.smallthingz.alldoc.state.LibraryFolderSnapshot
import app.smallthingz.alldoc.state.LibraryHierarchyState
import app.smallthingz.alldoc.state.LibraryRoot
import app.smallthingz.alldoc.state.LibrarySort
import app.smallthingz.alldoc.state.RecentDismissal
import app.smallthingz.alldoc.state.RecentUndoRestoration
import app.smallthingz.alldoc.state.StoredDocument
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import io.smallthingz.alldoc.qualification.LibraryFailureBounds
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocHomeTopBar
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeDividerLayout
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeTabBar
import smallthingz.ui.components.NativeDeterminateLinearProgress
import smallthingz.ui.components.NativeIndeterminateLinearProgress
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.scroll.NativeScrollIndicatorScrollView

@RunWith(AndroidJUnit4::class)
class NativeReaderHomeTest {
    @get:Rule val persistence = ReaderActivityPersistenceRule()

    @Test fun libraryGridFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible() =
        collectionFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible(gridRole = true, pagedList = false)

    @Test fun recentsFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible() =
        collectionFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible(gridRole = false, pagedList = false)

    @Test fun foldersFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible() =
        collectionFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible(gridRole = false, pagedList = true)

    private fun collectionFocusRimFollowsItsWindowAndLeavesPaperAndRowsVisible(gridRole: Boolean, pagedList: Boolean) {
        launchReaderTestActivity().use { scenario ->
            lateinit var grid: NativeHomeCollectionView
            lateinit var host: FrameLayout
            var popup: android.app.Dialog? = null
            val document = NativeHomeItem("focus-row", "Focus.pdf",
                if (gridRole || pagedList) NativeHomeKind.COVER else NativeHomeKind.RECENT)
            val clicks = mutableListOf<String>()
            fun bind(paper: Boolean, items: List<NativeHomeItem> = emptyList()): Int {
                val palette = NativeReaderTheme.palette(grid.context, AppAppearance(AppTheme.DARK, paper, tint = false))
                val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
                    palette.raised, palette.muted, if (paper) Color.WHITE else Color.BLACK,
                    paperTexture = palette.paper, basePalette = palette.colorScheme.pageControls)
                grid.bind(items, true, { true }, colors, 0, { item, _ -> clicks.add(item.key) }, {}, { false })
                return colors.accent
            }
            fun pixels(underlay: Int): IntArray {
                val w = grid.width
                val h = grid.height
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                return try {
                    bitmap.eraseColor(underlay)
                    grid.draw(android.graphics.Canvas(bitmap))
                    IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
                } finally { bitmap.recycle() }
            }
            val papers = listOf(Color.rgb(230, 218, 199), Color.rgb(17, 34, 51))
            scenario.onActivity { grid = NativeHomeCollectionView(it, gridRole, pagedList) }
            try {
                scenario.onActivity { activity ->
                    assertTrue(requireNotNull(grid.foreground).isStateful)
                    assertFalse(grid.defaultFocusHighlightEnabled)
                    bind(true)
                    host = FrameLayout(activity).apply {
                        isFocusableInTouchMode = true
                        addView(grid, FrameLayout.LayoutParams(activity.readerDp(220), activity.readerDp(160)))
                    }
                    activity.setContentView(host)
                    assertTrue(host.requestFocus())
                }
                awaitView(scenario) { grid.hasWindowFocus() && grid.width > 0 && !grid.isLayoutRequested }
                scenario.onActivity { activity ->
                    if (grid.isInTouchMode) {
                        val down = SystemClock.uptimeMillis()
                        fun tab(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_TAB,
                            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                        activity.window.injectInputEvent(tab(KeyEvent.ACTION_DOWN))
                        activity.window.injectInputEvent(tab(KeyEvent.ACTION_UP))
                    }
                }
                awaitView(scenario) {
                    grid.hasWindowFocus() && !grid.isInTouchMode &&
                        NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND) != null
                }
                lateinit var focused: List<IntArray>
                scenario.onActivity { activity ->
                    assertTrue(grid.requestFocus())
                    assertSame(grid, activity.currentFocus)
                    // Rebind the app palette while the same grid owns input focus.
                    val accent = bind(false)
                    val width = grid.width
                    val stroke = activity.readerDp(2).coerceAtLeast(1)
                    focused = papers.map(::pixels)
                    for ((index, underlay) in papers.withIndex()) {
                        val frame = focused[index]
                        val top = frame.take(width)
                        assertTrue("Grain must vary inside the opaque accent band", top.distinct().size > 1)
                        assertTrue(top.all { pixel -> Color.alpha(pixel) == 255 && listOf(16, 8, 0).all { shift ->
                            kotlin.math.abs(((pixel ushr shift) and 255) - ((accent ushr shift) and 255)) <= 17
                        } })
                        assertTrue("All four edges must leave the interior uncovered", frame.indices.all { i ->
                            val x = i % width
                            val y = i / width
                            val edge = x < stroke || y < stroke || x >= width - stroke || y >= grid.height - stroke
                            if (edge) frame[i] == focused[1 - index][i] && frame[i] != underlay
                            else frame[i] == underlay
                        })
                    }
                    bind(true)
                    assertSame(grid, activity.currentFocus)
                    papers.forEachIndexed { i, paper -> assertArrayEquals(focused[i], pixels(paper)) }
                    popup = android.app.Dialog(activity).apply { setContentView(View(activity)); show() }
                }
                awaitView(scenario) { !grid.hasWindowFocus() && popup?.window?.decorView?.hasWindowFocus() == true }
                scenario.onActivity {
                    assertTrue("Underlying grid still owns input focus", grid.isFocused)
                    assertTrue(pixels(papers.first()).all { it == papers.first() })
                    popup?.dismiss()
                }
                awaitView(scenario) { grid.hasWindowFocus() && grid.isFocused }
                scenario.onActivity {
                    assertArrayEquals(focused.first(), pixels(papers.first()))
                    bind(true, listOf(document))
                }
                awaitView(scenario) { grid.findViewHolderForAdapterPosition(0)?.itemView?.isShown == true }
                scenario.onActivity { activity ->
                    val row = requireNotNull(grid.findViewHolderForAdapterPosition(0)).itemView
                    assertTrue(row.requestFocus())
                    assertSame(row, activity.currentFocus)
                    assertTrue(grid.hasFocus() && !grid.isFocused)
                    assertTrue(pixels(papers.first()).take(grid.width).all { it == papers.first() })
                    assertTrue(row.createAccessibilityNodeInfo().isClickable)
                    assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
                    assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
                }
                awaitView(scenario) { clicks == listOf(document.key) }
            } finally {
                scenario.onActivity { popup?.dismiss(); grid.release() }
            }
        }
    }

    @Test fun sameFolderRenamePreservesAnOwnedBreadcrumbEndAndManualPan() {
        launchReaderTestActivity().use { scenario -> scenario.onActivity { activity ->
            val palette = nativeSystemControlPalette(activity)
            val snapshot = LibraryFolderSnapshot("grant", 1, "root", "Root", LibraryHierarchyState.CURRENT)
            fun path(ancestor: String) = LibraryFolderPath(snapshot, listOf(
                LibraryFolderSegment("root", "Root"), LibraryFolderSegment("parent", ancestor),
                LibraryFolderSegment("leaf", "Leaf")))
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                val trail = NativeFolderBreadcrumbs(activity).apply { layoutDirection = direction }
                val width = activity.readerDp(120)
                fun bind(ancestor: String) {
                    trail.bind(path(ancestor), true, palette) { _, _ -> }
                    trail.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    trail.layout(0, 0, width, trail.measuredHeight)
                }
                fun currentIsVisible(): Boolean {
                    val leaf = trail.findViewWithTag<View>("folder-current:leaf")
                    return leaf.left >= trail.scrollX && leaf.right <= trail.scrollX + width
                }
                bind("P")
                assertTrue(currentIsVisible())
                bind("A much longer ancestor folder name ".repeat(5))
                assertTrue("Renaming the same URI keeps the current label visible", currentIsVisible())
                trail.scrollTo(if (direction == View.LAYOUT_DIRECTION_LTR) 0 else trail.getChildAt(0).width - width, 0)
                val panned = trail.scrollX
                assertFalse(currentIsVisible())
                bind("Another similarly long ancestor folder name ".repeat(5))
                assertEquals("Refreshing the same path retains an ancestor viewport", panned, trail.scrollX)
                trail.release()
            }
        } }
    }

    @Test fun centeredAboutAndHeaderActionsSurviveBothHomeRoutes() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val state = NativeReaderHomeState(colors = colors)
            var owned: NativeReaderHome? = null
            try {
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    for (fontScale in listOf(1f, 2f)) {
                        for (widthDp in listOf(220, 260, 360)) {
                            lateinit var home: NativeReaderHome
                            lateinit var brand: NativeMaterialButtonView
                            lateinit var settings: NativeMaterialButtonView
                            lateinit var open: NativeMaterialButtonView
                            var settingsCalls = 0
                            var aboutCalls = 0
                            var openCalls = 0
                            var query = ""
                            var center = 0f
                            scenario.onActivity { activity ->
                                owned?.release()
                                val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                                    this.fontScale = fontScale
                                }
                                val context = activity.createConfigurationContext(configuration)
                                home = NativeReaderHome(context).also { owned = it }.apply {
                                    layoutDirection = direction
                                    onSettings = { settingsCalls++ }
                                    onAbout = { aboutCalls++ }
                                    onOpen = {
                                        assertFalse("Open releases query focus before its callback",
                                            nativeTestViews(this).filterIsInstance<EditText>().single().hasFocus())
                                        openCalls++
                                    }
                                    onLibraryFilter = { text, _ -> query = text }
                                    render(state)
                                }
                                activity.setContentView(FrameLayout(activity).apply {
                                    addView(home, FrameLayout.LayoutParams(context.readerDp(widthDp), FrameLayout.LayoutParams.MATCH_PARENT))
                                })
                            }
                            awaitView(scenario) { home.width > 0 && !home.isLayoutRequested && home.hasWindowFocus() }
                            scenario.onActivity {
                                brand = nativeTestViews(home).filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription?.toString() == "About AllDoc" }
                                settings = nativeTestViews(home).filterIsInstance<NativeMaterialButtonView>().single { it.isShown && it.contentDescription?.toString() == "Settings" }
                                assertNull(home.button("Licences"))
                                open = requireNotNull(home.button("Open")) as NativeMaterialButtonView
                                val full = requireNotNull(nativeHomeBounds(home, clipped = false))
                                val mark = requireNotNull(nativeHomeBounds(brand, clipped = false))
                                val action = requireNotNull(nativeHomeBounds(settings, clipped = false))
                                val openBounds = requireNotNull(nativeHomeBounds(open, clipped = false))
                                center = full.centerX()
                                assertEquals("Brand centers at $widthDp dp/$fontScale/$direction", center, mark.centerX(), 1f)
                                assertEquals(action.centerY(), openBounds.centerY(), 1f)
                                // The shared bar stacks below 248dp of content plus Home's 8dp side insets.
                                if (widthDp == 220 || widthDp == 260) {
                                    assertTrue("The narrow header places its centered mark above the action row",
                                        mark.bottom <= minOf(openBounds.top, action.top))
                                } else {
                                    assertEquals(action.centerY(), mark.centerY(), 1f)
                                    assertFalse(android.graphics.RectF.intersects(mark, openBounds))
                                    assertFalse(android.graphics.RectF.intersects(mark, action))
                                }
                                if (direction == View.LAYOUT_DIRECTION_LTR) {
                                    assertTrue(openBounds.right <= action.left)
                                } else {
                                    assertTrue(openBounds.left >= action.right)
                                }
                                val minimum = home.context.readerDp(48)
                                listOf(brand, open, settings).forEach {
                                    assertTrue(it.width >= minimum && it.height >= minimum)
                                    val bounds = requireNotNull(nativeHomeBounds(it, clipped = false))
                                    val visible = requireNotNull(nativeHomeBounds(it))
                                    assertEquals("The complete header action remains visible", bounds, visible)
                                    assertTrue(full.contains(bounds))
                                }
                                assertEquals("Open", open.contentDescription?.toString())
                                assertPaintedIcon(open)
                                assertNotNull(nativeTestViews(brand).filterIsInstance<ImageView>().single().drawable)
                                assertTrue(open.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(1, openCalls)
                                assertTrue("The app mark remains focusable and actionable", brand.isFocusable && brand.isClickable)
                                val node = requireNotNull(brand.createAccessibilityNodeInfo())
                                try {
                                    assertEquals("About AllDoc", node.contentDescription?.toString())
                                    assertFalse(node.isHeading)
                                    assertTrue(node.isClickable)
                                } finally { @Suppress("DEPRECATION") node.recycle() }
                                assertTrue(brand.requestFocusFromTouch())
                                assertTrue(brand.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(1, aboutCalls)
                            }
                            awaitView(scenario) { !home.isLayoutRequested }
                            scenario.onActivity {
                                assertEquals("Activating header actions cannot shift the mark", center,
                                    requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                                assertTrue(settings.requestFocusFromTouch())
                                assertTrue(settings.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(1, settingsCalls)
                                home.render(state.copy(active = false))
                                listOf(brand, open, settings).forEach {
                                    assertFalse(it.isEnabled)
                                    it.performClick()
                                }
                                assertEquals("Inactive Home rejects retained Settings", 1, settingsCalls)
                                assertEquals("Inactive Home rejects retained About", 1, aboutCalls)
                                assertEquals("Inactive Home rejects retained Open", 1, openCalls)
                                home.render(state)
                                assertTrue(requireNotNull(home.button("Library")).performClick())
                            }
                            awaitView(scenario) { home.button("Library")?.isSelected == true && settings.isEnabled && !home.isLayoutRequested }
                            scenario.onActivity {
                                assertTrue("Expanded Library retains the app identity", brand.isShown)
                                assertSame("Both routes use one header Open control", open, home.button("Open"))
                                assertSame("Both routes use one Settings control", settings,
                                    nativeTestViews(home).filterIsInstance<NativeMaterialButtonView>().single { it.isShown && it.contentDescription?.toString() == "Settings" })
                                assertEquals(center, requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                                if (home.editText()?.isShown != true) {
                                    assertTrue(requireNotNull(home.button("Find documents")).performClick())
                                }
                            }
                            awaitView(scenario) { home.editText()?.isShown == true && home.editText()?.isEnabled == true }
                            scenario.onActivity {
                                val input = requireNotNull(home.editText())
                                assertTrue("Search retains usable query width", input.width > home.context.readerDp(48))
                                input.setText("annual report")
                                assertEquals("annual report", query)
                                assertTrue(settings.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(2, settingsCalls)
                                assertEquals("Settings preserves the retained query", "annual report", input.text.toString())
                                assertTrue(input.requestFocusFromTouch())
                                assertTrue(brand.requestFocusFromTouch())
                                assertTrue(brand.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(2, aboutCalls)
                                assertFalse(input.hasFocus())
                                assertEquals("About preserves the retained query", "annual report", input.text.toString())
                                assertTrue(input.requestFocusFromTouch())
                                assertTrue(open.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                                assertEquals(2, openCalls)
                                assertEquals("Open preserves the retained query", "annual report", input.text.toString())
                                assertTrue(requireNotNull(home.button("Recents")).performClick())
                            }
                            awaitView(scenario) { brand.isShown && home.button("Open")?.isEnabled == true && !home.isLayoutRequested }
                            scenario.onActivity {
                                assertSame(brand, nativeTestViews(home).filterIsInstance<NativeMaterialButtonView>().single { it.contentDescription?.toString() == "About AllDoc" })
                                assertEquals(center, requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                            }
                        }
                    }
                }
            } finally { scenario.onActivity { owned?.release() } }
        }
    }

    @Test fun libraryProgressKeepsItsSlotAndOnlyOwnedPullsCanRefresh() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            lateinit var content: ViewGroup
            lateinit var progress: ViewGroup
            var busyIndicator: NativeIndeterminateLinearProgress? = null
            fun assertBusyProgress() {
                assertEquals(View.VISIBLE, progress.visibility)
                val indicator = progress.getChildAt(0) as NativeIndeterminateLinearProgress
                assertEquals(indicator.id, progress.labelFor)
                busyIndicator?.let { assertSame("Busy binds keep the same attached component", it, indicator) }
                busyIndicator = indicator
                val info = requireNotNull(indicator.createAccessibilityNodeInfo())
                try { assertNull(info.rangeInfo) } finally { info.recycle() }
            }
            fun pullFraction(): Float {
                val indicator = progress.getChildAt(0) as NativeDeterminateLinearProgress
                assertEquals(indicator.id, progress.labelFor)
                val info = requireNotNull(indicator.createAccessibilityNodeInfo())
                return try { requireNotNull(info.rangeInfo).current } finally { info.recycle() }
            }
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                entries = listOf(LibraryEntry.Document(LibraryDocument(1, null, "Owned.md", "text/markdown",
                    128, "content://owned-library/1", 1, 1))))
            var refreshes = 0
            var contentTop = 0
            var contentHeight = 0
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onRefresh = { refreshes++; state = state.copy(libraryScanning = true); render(state) }
                    render(state)
                }
                activity.setContentView(home)
            }
            try {
                awaitView(scenario) { home.hasWindowFocus() && !home.isLayoutRequested }
                scenario.onActivity { assertTrue(requireNotNull(home.button("Library")).performClick()) }
                awaitView(scenario) { home.button("Library")?.isSelected == true && home.button("Open")?.isEnabled == true && !home.isLayoutRequested }
                scenario.onActivity {
                    library = home.nativeHomeSection(1)
                    content = library.parent as ViewGroup
                    progress = requireNotNull(home.findViewWithTag<ViewGroup>("library-progress-slot"))
                    contentTop = content.top; contentHeight = content.height
                    assertEquals(home.context.readerDp(3), progress.height)
                    assertEquals(home.width, progress.width)
                    assertEquals(View.INVISIBLE, progress.visibility)
                    assertEquals(0, progress.childCount)
                    state = state.copy(libraryScanning = true); home.render(state)
                }
                awaitView(scenario) { !home.isLayoutRequested }
                scenario.onActivity {
                    val status = nativeTestViews(home).filterIsInstance<TextView>().single {
                        it.text.toString() == "Discovering documents"
                    }
                    assertEquals(1, status.lineCount)
                    assertEquals(status.layout.height + status.paddingTop + status.paddingBottom, status.height)
                    assertEquals(contentTop + status.height, content.top)
                    assertEquals(contentHeight - status.height, content.height)
                    assertBusyProgress()
                    state = state.copy(libraryScanning = false); home.render(state)
                }
                awaitView(scenario) { !home.isLayoutRequested && library.childCount > 0 && library.isPointerInputAdmitted }
                scenario.onActivity {
                    assertEquals(contentTop, content.top)
                    assertEquals(contentHeight, content.height)
                    val threshold = home.context.readerDp(64).toFloat()
                    val first = maxOf(threshold / 2, ViewConfiguration.get(home.context).scaledTouchSlop * 3 + 1f)
                    assertTrue("Fixture must admit a pull before its commit distance", first < threshold)
                    val second = (first + threshold) / 2
                    val x = library.left + library.width / 2f
                    val y = library.top + home.context.readerDp(24).toFloat()
                    fun send(action: Int, distance: Float, down: Long) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y + distance, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try { assertTrue("The Library must own this pointer sequence", content.dispatchTouchEvent(event)) }
                        finally { event.recycle() }
                    }
                    var down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, first, down)
                    assertEquals(View.VISIBLE, progress.visibility)
                    assertEquals("Pull to refresh", progress.contentDescription)
                    assertEquals(first / threshold, pullFraction(), .001f)
                    send(MotionEvent.ACTION_MOVE, second, down)
                    assertEquals(second / threshold, pullFraction(), .001f)
                    assertEquals(contentTop, content.top); assertEquals(contentHeight, content.height)
                    send(MotionEvent.ACTION_UP, second, down)
                    assertEquals("A subthreshold pull cannot refresh", 0, refreshes)
                    assertEquals(View.INVISIBLE, progress.visibility)

                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, threshold * 1.5f, down)
                    send(MotionEvent.ACTION_CANCEL, threshold * 1.5f, down)
                    assertEquals(View.INVISIBLE, progress.visibility); assertEquals(0, refreshes)

                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, threshold * 1.5f, down)
                    assertEquals(1f, pullFraction(), .001f)
                    home.render(state.copy(active = false)); home.render(state)
                    send(MotionEvent.ACTION_UP, threshold * 1.5f, down)
                    assertEquals("A retired pull cannot refresh after Home returns", 0, refreshes)
                    assertEquals(View.INVISIBLE, progress.visibility)

                    state = state.copy(refresh = LoadState.Loading); home.render(state)
                    assertFalse("This busy state belongs to paging, not a library scan", state.libraryScanning)
                    assertBusyProgress()
                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, threshold * 1.5f, down)
                    send(MotionEvent.ACTION_UP, threshold * 1.5f, down)
                    assertEquals("A paging refresh already in progress must reject a new pull", 0, refreshes)
                    assertBusyProgress()
                    state = state.copy(refresh = LoadState.NotLoading(false)); home.render(state)
                    assertEquals("The rejected sequence must not leave pull progress behind", View.INVISIBLE, progress.visibility)

                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, first, down)
                    assertEquals(View.VISIBLE, progress.visibility)
                    state = state.copy(refresh = LoadState.Loading); home.render(state)
                    assertFalse(state.libraryScanning)
                    assertBusyProgress()
                    send(MotionEvent.ACTION_UP, threshold * 1.5f, down)
                    assertEquals("Paging that begins during an owned pull must prevent its commit", 0, refreshes)
                    assertBusyProgress()
                    state = state.copy(refresh = LoadState.NotLoading(false)); home.render(state)
                    assertEquals("Finishing the busy pull must clear pointer progress", View.INVISIBLE, progress.visibility)

                    down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, 0f, down)
                    send(MotionEvent.ACTION_MOVE, threshold, down)
                    send(MotionEvent.ACTION_UP, threshold, down)
                    assertEquals("The original 64dp commit remains sufficient", 1, refreshes)
                    assertBusyProgress()
                    assertEquals("Updating documents", progress.contentDescription)
                    assertEquals(contentTop, content.top); assertEquals(contentHeight, content.height)
                    home.release()
                    assertEquals("A released Home still reserves the strip", View.INVISIBLE, progress.visibility)
                    assertEquals("A retired busy view must release its animation owner", 0, progress.childCount)
                    assertEquals(contentTop, content.top); assertEquals(contentHeight, content.height)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun libraryRefreshActionsRespectOwnershipAndRetainSearch() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            lateinit var search: EditText
            lateinit var editable: android.text.Editable
            var inputAllowed = true
            var refreshes = 0
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                entries = listOf(LibraryEntry.Document(LibraryDocument(1, null, "Owned.md", "text/markdown",
                    128, "content://owned-library/1", 1, 1))))
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    this.inputAllowed = { inputAllowed }
                    onRefresh = { refreshes++; state = state.copy(libraryScanning = true); render(state) }
                    render(state)
                }
                activity.setContentView(home)
                library = home.nativeHomeSection(1)
            }
            fun refreshAction(): Int? {
                val node = library.createAccessibilityNodeInfo()
                return try { node.actionList.firstOrNull { it.label?.toString() == "Refresh library" }?.id }
                finally { @Suppress("DEPRECATION") node.recycle() }
            }
            fun key(action: Int, down: Long, repeat: Int = 0, modifiers: Int = 0) = home.dispatchKeyEvent(
                KeyEvent(down, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_F5, repeat, modifiers,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
            fun assertSearch() {
                assertSame("Refresh must retain the existing editor buffer", editable, search.text)
                assertEquals("annual report", search.text.toString())
                assertEquals(6, search.selectionStart)
                assertEquals("annual report", home.saveHomeState().getString("query"))
            }
            try {
                awaitView(scenario) { home.hasWindowFocus() && home.button("Library")?.isEnabled == true }
                scenario.onActivity {
                    assertNull("Recents does not advertise Library refresh", refreshAction())
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                }
                awaitView(scenario) { home.button("Open")?.isEnabled == true && refreshAction() != null }
                scenario.onActivity {
                    if (home.editText()?.isShown != true) requireNotNull(home.button("Find documents")).performClick()
                }
                awaitView(scenario) { home.editText()?.isShown == true && home.editText()?.isEnabled == true }
                scenario.onActivity {
                    search = requireNotNull(home.editText())
                    search.setText("annual report"); search.setSelection(6)
                    editable = search.text
                    assertTrue(search.requestFocusFromTouch())
                    val action = requireNotNull(refreshAction())
                    val unowned = SystemClock.uptimeMillis()
                    key(KeyEvent.ACTION_UP, unowned)
                    key(KeyEvent.ACTION_DOWN, unowned, modifiers = KeyEvent.META_CTRL_ON)
                    key(KeyEvent.ACTION_UP, unowned, modifiers = KeyEvent.META_CTRL_ON)
                    assertEquals("Unmatched release and modified F5 must not refresh", 0, refreshes)
                    assertTrue(library.performAccessibilityAction(action, null))
                    assertEquals(1, refreshes)
                    assertNull("An active scan must not advertise another refresh", refreshAction())
                    assertFalse(library.performAccessibilityAction(action, null))
                    val busy = SystemClock.uptimeMillis()
                    key(KeyEvent.ACTION_DOWN, busy); key(KeyEvent.ACTION_UP, busy)
                    assertEquals("Busy input must not start a second scan", 1, refreshes)
                    assertSearch()
                    assertTrue("Refresh must not move keyboard focus from search", search.hasFocus())
                    state = state.copy(libraryScanning = false, refresh = LoadState.Loading); home.render(state)
                    assertNull(refreshAction())
                    val loading = SystemClock.uptimeMillis()
                    key(KeyEvent.ACTION_DOWN, loading); key(KeyEvent.ACTION_UP, loading)
                    assertEquals("Loading results must reject duplicate refresh", 1, refreshes)
                    state = state.copy(refresh = LoadState.NotLoading(false)); home.render(state)
                }
                awaitView(scenario) { refreshAction() != null }
                scenario.onActivity {
                    assertTrue(search.hasFocus())
                    val down = SystemClock.uptimeMillis()
                    assertTrue(key(KeyEvent.ACTION_DOWN, down))
                    assertEquals(2, refreshes)
                    assertTrue("The owned repeat is consumed even after loading begins", key(KeyEvent.ACTION_DOWN, down, repeat = 1))
                    assertTrue(key(KeyEvent.ACTION_UP, down))
                    assertEquals("One physical F5 press refreshes only once", 2, refreshes)
                    assertSearch()
                    assertTrue(search.hasFocus())
                    state = state.copy(libraryScanning = false); home.render(state)
                }
                awaitView(scenario) { refreshAction() != null }
                scenario.onActivity {
                    fun assertBlocked(label: String, retainedAction: Int) {
                        assertNull("$label cannot advertise refresh", refreshAction())
                        assertFalse("$label rejects a retained action", library.performAccessibilityAction(retainedAction, null))
                        val down = SystemClock.uptimeMillis()
                        key(KeyEvent.ACTION_DOWN, down); key(KeyEvent.ACTION_UP, down)
                        assertEquals("$label cannot refresh", 2, refreshes)
                        assertSearch()
                    }
                    var retained = requireNotNull(refreshAction())
                    inputAllowed = false; home.render(state)
                    assertBlocked("Covered Home", retained)
                    inputAllowed = true; home.render(state)
                    retained = requireNotNull(refreshAction())
                    home.render(state.copy(active = false))
                    assertBlocked("Inactive Home", retained)
                    home.render(state)
                    retained = requireNotNull(refreshAction())
                    home.visibility = View.INVISIBLE; home.render(state)
                    assertBlocked("Hidden Home", retained)
                    home.visibility = View.VISIBLE; home.render(state)
                    retained = requireNotNull(refreshAction())
                    assertTrue(requireNotNull(home.button("Recents")).performClick())
                    assertBlocked("Changing to Recents", retained)
                }
                awaitView(scenario) { home.button("Recents")?.isSelected == true && home.button("Open")?.isEnabled == true }
                scenario.onActivity {
                    assertNull(refreshAction())
                    val down = SystemClock.uptimeMillis()
                    key(KeyEvent.ACTION_DOWN, down); key(KeyEvent.ACTION_UP, down)
                    assertEquals("Settled Recents cannot refresh Library", 2, refreshes)
                    assertSearch()
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                }
                awaitView(scenario) { home.button("Open")?.isEnabled == true && refreshAction() != null }
                scenario.onActivity {
                    val retained = requireNotNull(refreshAction())
                    home.release()
                    assertNull("Released Home must remove the action", refreshAction())
                    assertFalse(library.performAccessibilityAction(retained, null))
                    val down = SystemClock.uptimeMillis()
                    key(KeyEvent.ACTION_DOWN, down); key(KeyEvent.ACTION_UP, down)
                    assertEquals("Released Home cannot refresh", 2, refreshes)
                    assertSearch()
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun continueReadingContextKeepsTheHeroCompactAndItsFullAccessibleLocation() {
        val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
        val document = StoredDocument("hero-context", DocumentMetadata("Owned current document.pdf",
            "application/pdf", 2048), DocumentState(), 0)
        val other = StoredDocument("other-context", DocumentMetadata("Another document.pdf",
            "application/pdf", 4096), DocumentState(), 946728000000L)
        val location = "Quarterly measurements worksheet · AZ240 · " + "authored section name ".repeat(12)
        for (scale in listOf(1f, 2f)) launchReaderTestActivity().use { scenario ->
            var owned: NativeReaderHome? = null
            try {
                for (narrow in listOf(true, false)) {
                    lateinit var home: NativeReaderHome
                    lateinit var recent: NativeHomeCollectionView
                    lateinit var manager: LinearLayoutManager
                    var resumeCalls = 0
                    val base = NativeReaderHomeState(recent = listOf(document, other),
                        currentTitle = document.title, currentHash = document.hash, colors = colors)
                    var state = base
                    scenario.onActivity { activity ->
                        owned?.release()
                        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                            fontScale = scale
                            setLocale(java.util.Locale.US)
                        }
                        val context = activity.createConfigurationContext(configuration)
                        val availableWidth = activity.window.decorView.width.takeIf { it > 0 }
                            ?: activity.resources.displayMetrics.widthPixels
                        val width = if (narrow) minOf(context.readerDp(260), availableWidth * 2 / 3) else availableWidth
                        home = NativeReaderHome(context).also { owned = it }.apply {
                            onResume = { resumeCalls++ }
                            render(base)
                        }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(home, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.MATCH_PARENT))
                        })
                        recent = home.nativeHomeSection(0)
                        manager = recent.layoutManager as LinearLayoutManager
                    }
                    fun currentKey(): String = if (state.currentTitle != null) state.currentHash ?: "current" else document.hash
                    fun row(): View? = recent.committedItems.indexOfFirst { it.key == currentKey() }
                        .takeIf { it >= 0 }?.let(manager::findViewByPosition)
                    fun subtitle(): TextView? = row()?.findViewWithTag("document-subtitle")
                    fun settled() = home.width > 0 && !home.isLayoutRequested && !recent.isLayoutRequested &&
                        !recent.isComputingLayout && !recent.hasPendingAdapterUpdates() && row()?.height?.let { it > 0 } == true
                    fun show(next: NativeReaderHomeState, acceptsText: (String) -> Boolean) {
                        state = next
                        scenario.onActivity { home.render(next) }
                        awaitView(scenario) { recent.committedItems.any { it.key == currentKey() && acceptsText(it.subtitle) } }
                        // A changed current hash can insert a hero above the preserved list anchor.
                        // Show the actual row through the normal public scrolling API after commit.
                        scenario.onActivity { manager.scrollToPositionWithOffset(0, 0) }
                        awaitView(scenario) { settled() && subtitle()?.text?.toString()?.let(acceptsText) == true }
                    }
                    awaitView(scenario) { settled() && home.hasWindowFocus() }
                    var byteHeight = 0
                    scenario.onActivity {
                        assertEquals("2 KiB", requireNotNull(subtitle()).text.toString())
                        byteHeight = requireNotNull(row()).height
                    }
                    fun assertHero(expected: String) = scenario.onActivity {
                        val actual = requireNotNull(row())
                        val metadata = requireNotNull(subtitle())
                        assertEquals(expected, metadata.text.toString())
                        assertEquals("Context must use the existing row budget at font $scale/narrow=$narrow", byteHeight, actual.height)
                        assertEquals(1, metadata.maxLines)
                        assertEquals(android.text.TextUtils.TruncateAt.END, metadata.ellipsize)
                        assertEquals(1, requireNotNull(metadata.layout).lineCount)
                        assertEquals(View.GONE, actual.findViewWithTag<View>("document-progress").visibility)
                        assertTrue(actual.width >= home.context.readerDp(48))
                        assertTrue(actual.height >= home.context.readerDp(48))
                        val node = actual.createAccessibilityNodeInfo()
                        try {
                            assertEquals("android.widget.Button", node.className)
                            assertTrue(node.isClickable)
                            assertEquals("$expected, Continue reading", node.stateDescription?.toString())
                        } finally { @Suppress("DEPRECATION") node.recycle() }
                        for (label in listOf("About AllDoc", "Settings")) {
                            val control = requireNotNull(home.button(label))
                            assertTrue(control.width >= home.context.readerDp(48))
                            assertTrue(control.height >= home.context.readerDp(48))
                        }
                    }
                    show(base.copy(currentPage = 2, currentPageCount = 9)) { it == "Page 3 of 9" }
                    assertHero("Page 3 of 9")
                    show(base.copy(currentPage = 2, currentPageCount = 9, currentPageIsSlide = true)) { it == "Slide 3 of 9" }
                    assertHero("Slide 3 of 9")
                    scenario.onActivity {
                        assertEquals(1f / 3f, requireNotNull(recent.committedItems.single { it.key == document.hash }.progress), 0f)
                    }
                    show(base.copy(currentPage = 2, currentPageCount = 9)) { it == "Page 3 of 9" }
                    assertHero("Page 3 of 9")
                    scenario.onActivity {
                        val item = recent.committedItems.single { it.key == document.hash }
                        assertEquals(1f / 3f, requireNotNull(item.progress), 0f)
                        assertNull(item.progressLabel)
                        assertEquals("4 KiB", recent.committedItems.single { it.key == other.hash }.subtitle)
                    }
                    show(base.copy(currentPage = 0, currentPageCount = 1)) { it == "2 KiB" }
                    assertHero("2 KiB")
                    show(base.copy(currentPage = 2, currentPageCount = 9, currentLocationLabel = location)) { it == location }
                    assertHero(location)
                    scenario.onActivity {
                        assertTrue("Long context is visually abbreviated", requireNotNull(subtitle()).layout.getEllipsisCount(0) > 0)
                        assertNull(recent.committedItems.single { it.key == document.hash }.progress)
                        assertTrue(requireNotNull(row()).performClick())
                        assertEquals(1, resumeCalls)
                    }
                    // Semantic fallbacks need one mounted configuration; geometry above covers all four.
                    if (scale == 1f && narrow) {
                        val dated = base.copy(recent = listOf(document.copy(lastOpenedAt = other.lastOpenedAt), other))
                        show(dated.copy(currentPage = 9, currentPageCount = 9)) { it.startsWith("Reading activity · ") }
                        var activityText = ""
                        scenario.onActivity {
                            activityText = requireNotNull(subtitle()).text.toString()
                            assertTrue("Calendar context includes its year", activityText.contains("2000"))
                        }
                        assertHero(activityText)
                        show(dated.copy(currentPage = 0, currentPageCount = 1)) { it == activityText }
                        assertHero(activityText)
                        show(base.copy(currentPage = -1, currentPageCount = 9,
                            recent = listOf(document.copy(lastOpenedAt = Long.MAX_VALUE), other))) { it == "2 KiB" }
                        assertHero("2 KiB")
                        show(base.copy(currentPage = 0, currentPageCount = null, currentLocationLabel = "  ")) { it == "2 KiB" }
                        assertHero("2 KiB")
                        for (hash in listOf("unmatched-current", null)) {
                            show(dated.copy(currentHash = hash)) { it.isEmpty() }
                            scenario.onActivity {
                                val actual = requireNotNull(row())
                                assertEquals(View.GONE, requireNotNull(subtitle()).visibility)
                                val node = actual.createAccessibilityNodeInfo()
                                try { assertEquals("Continue reading", node.stateDescription?.toString()) }
                                finally { @Suppress("DEPRECATION") node.recycle() }
                            }
                        }
                    }
                    show(base.copy(currentLocationLabel = location)) { it == location }
                    lateinit var featuredRow: View
                    scenario.onActivity { featuredRow = requireNotNull(row()) }
                    show(base.copy(currentTitle = null, currentPage = 2, currentPageCount = 9,
                        currentLocationLabel = location)) { it == "2 KiB" }
                    scenario.onActivity {
                        val actual = requireNotNull(row())
                        assertSame("The same keyed RECENT row is rebound as ordinary", featuredRow, actual)
                        assertEquals(Int.MAX_VALUE, requireNotNull(subtitle()).maxLines)
                        assertNull(requireNotNull(subtitle()).ellipsize)
                        val node = actual.createAccessibilityNodeInfo()
                        try { assertEquals("2 KiB", node.stateDescription?.toString()) }
                        finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                }
            } finally { scenario.onActivity { owned?.release() } }
        }
    }

    @Test fun unavailableRecentsKeepCurrentDocumentAndOfferOnlyLiveRetry() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var retainedRetry: View
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, recentLoading = true, recentHistoryAvailable = false)
            var retries = 0
            var opens = 0
            var input = true
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    inputAllowed = { input }
                    onRecentRetry = { retries++; state = state.copy(recentLoading = true); render(state) }
                    onOpen = { opens++ }
                    render(state)
                }
                activity.setContentView(home)
            }
            fun visibleText(text: String) = nativeTestViews(home).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == text }
            try {
                awaitView(scenario) { home.hasWindowFocus() && visibleText("Loading recents") }
                scenario.onActivity {
                    assertFalse(home.button("Open a document")?.isShown == true)
                    state = state.copy(recentLoading = false); home.render(state)
                }
                awaitView(scenario) { home.button("Retry recent documents")?.isShown == true }
                scenario.onActivity {
                    assertTrue(visibleText("Recent documents couldn't be loaded."))
                    assertFalse(visibleText("No recent documents"))
                    assertFalse(home.button("Open a document")?.isShown == true)
                    state = state.copy(currentTitle = "Still open.md", currentHash = "a".repeat(64)); home.render(state)
                }
                awaitView(scenario) { visibleText("Still open.md") && home.button("Retry recent documents")?.isShown == true }
                scenario.onActivity {
                    retainedRetry = requireNotNull(home.button("Retry recent documents"))
                    assertTrue(retainedRetry.isFocusable && retainedRetry.height >= home.context.readerDp(48))
                    assertTrue(retainedRetry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(1, retries)
                    retainedRetry.performClick()
                    assertEquals("Pending retry rejects a retained action", 1, retries)
                }
                awaitView(scenario) { home.button("Retry recent documents")?.isShown != true && visibleText("Still open.md") && visibleText("Loading recents") }
                scenario.onActivity { state = state.copy(recentLoading = false); home.render(state) }
                awaitView(scenario) { home.button("Retry recent documents")?.isShown == true }
                scenario.onActivity {
                    retainedRetry = requireNotNull(home.button("Retry recent documents"))
                    input = false; home.render(state); retainedRetry.performClick()
                    assertEquals("Covered input cannot retry", 1, retries)
                    input = true; home.render(state.copy(active = false)); retainedRetry.performClick()
                    assertEquals("Inactive Home cannot retry", 1, retries)
                    home.render(state)
                }
                awaitView(scenario) { home.button("Retry recent documents")?.isEnabled == true }
                scenario.onActivity {
                    assertTrue(requireNotNull(home.button("Retry recent documents")).performClick())
                    assertEquals(2, retries)
                    state = state.copy(recentLoading = false, recentHistoryAvailable = true); home.render(state)
                    retainedRetry.performClick()
                    assertEquals("Recovered history rejects its obsolete Retry", 2, retries)
                }
                awaitView(scenario) { home.button("Retry recent documents")?.isShown != true && visibleText("Still open.md") }
                scenario.onActivity {
                    assertFalse(visibleText("Recent documents couldn't be loaded."))
                    assertFalse(home.button("Open a document")?.isShown == true)
                    state = state.copy(currentTitle = null, currentHash = null); home.render(state)
                }
                awaitView(scenario) { home.button("Open a document")?.isShown == true }
                lateinit var retainedOpen: View
                scenario.onActivity {
                    assertTrue(visibleText("No recent documents"))
                    retainedOpen = requireNotNull(home.button("Open a document"))
                    assertTrue(retainedOpen is NativeMaterialButtonView)
                    assertTrue(retainedOpen.isFocusable && retainedOpen.height >= home.context.readerDp(48))
                    assertTrue(retainedOpen.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(1, opens)
                    // A retained row must recheck the current state before opening a picker.
                    for (blocked in listOf(state.copy(active = false), state.copy(recentLoading = true),
                        state.copy(recentHistoryAvailable = false), state.copy(resumeLookupPending = true),
                        state.copy(currentTitle = "Still open.md", currentHash = "a".repeat(64)))) {
                        home.render(blocked); retainedOpen.performClick()
                        assertEquals("An obsolete empty-state action cannot open a document", 1, opens)
                    }
                    input = false; home.render(state); retainedOpen.performClick()
                    assertEquals("Covered Home cannot open from its empty state", 1, opens)
                    input = true
                    state = state.copy(hasMarkdownDrafts = true); home.render(state)
                }
                awaitView(scenario) { home.button("Resume Markdown drafts")?.isShown == true &&
                    home.button("Open a document")?.isShown == true }
                scenario.onActivity {
                    retainedOpen = requireNotNull(home.button("Open a document"))
                    assertTrue(retainedOpen.performClick())
                    assertEquals("Opening a document remains available alongside draft recovery", 2, opens)
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                    retainedOpen.performClick()
                    assertEquals("Tab motion rejects the retained Recents action", 2, opens)
                }
                awaitView(scenario) { home.button("Library")?.isSelected == true && home.button("Open")?.isEnabled == true }
                scenario.onActivity {
                    retainedOpen.performClick()
                    assertEquals("A retained Recents action cannot open from Library", 2, opens)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun draftRecoveryRemainsReachableWhenRecentsAreUnavailableAndRejectsStaleActions() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var drafts: View
            var opened = 0
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val state = NativeReaderHomeState(colors = colors, recentHistoryAvailable = false, hasMarkdownDrafts = true)
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply { onMarkdownDrafts = { opened++ }; render(state) }
                activity.setContentView(home)
            }
            try {
                awaitView(scenario) { home.hasWindowFocus() && home.button("Resume Markdown drafts")?.isShown == true }
                scenario.onActivity {
                    drafts = requireNotNull(home.button("Resume Markdown drafts"))
                    assertTrue(drafts.isFocusable && drafts.height >= home.context.readerDp(48))
                    assertTrue(drafts.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(1, opened)
                    assertTrue(requireNotNull(home.button("Retry recent documents")).isShown)
                    home.render(state.copy(active = false)); drafts.performClick()
                    assertEquals("Covered Home cannot launch draft recovery", 1, opened)
                    home.render(state.copy(hasMarkdownDrafts = false)); drafts.performClick()
                    assertEquals("An obsolete recovery entry cannot open a draft", 1, opened)
                    home.render(state)
                }
                awaitView(scenario) { home.button("Resume Markdown drafts")?.isShown == true }
                scenario.onActivity { assertTrue(requireNotNull(home.button("Library")).performClick()) }
                awaitView(scenario) { home.button("Library")?.isSelected == true && home.button("Open")?.isEnabled == true }
                scenario.onActivity {
                    drafts.performClick()
                    assertEquals("A retained Recents action cannot run from Library", 1, opened)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun retiredHomeCannotConsumeQueuedUndoRestoration() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val state = NativeReaderHomeState(colors = colors)
            val event = RecentUndoRestoration(RecentDismissal("a".repeat(64), 1, "A", 0), 2)
            val consumed = ArrayList<RecentUndoRestoration>()
            lateinit var home: NativeReaderHome
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onRecentUndoRestorationConsumed = { consumed.add(it); true }
                    render(state)
                }
                activity.setContentView(home)
            }
            try {
                awaitView(scenario) { home.isAttachedToWindow && home.width > 0 && !home.isLayoutRequested }
                scenario.onActivity {
                    home.render(state.copy(recentUndoRestoration = event))
                    home.release()
                    home.render(state.copy(recentUndoRestoration = event.copy(restoredRevision = 3)))
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { assertTrue("A retired Home cannot acknowledge a pending Undo", consumed.isEmpty()) }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun detachedHomeReconcilesOnlyItsLatestUndoRestorationAfterReattach() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors)
            val first = RecentUndoRestoration(RecentDismissal("a".repeat(64), 1, "A", 0), 2)
            val latest = RecentUndoRestoration(RecentDismissal("b".repeat(64), 3, "B", 0), 4)
            val consumed = ArrayList<RecentUndoRestoration>()
            lateinit var home: NativeReaderHome
            lateinit var host: FrameLayout
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onRecentUndoRestorationConsumed = { event ->
                        consumed.add(event)
                        if (state.recentUndoRestoration == event) {
                            state = state.copy(recentUndoRestoration = null)
                            render(state)
                            true
                        } else false
                    }
                    render(state)
                }
                host = FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                }
                activity.setContentView(host)
            }
            try {
                awaitView(scenario) { home.isAttachedToWindow && home.width > 0 && !home.isLayoutRequested }
                scenario.onActivity {
                    state = state.copy(recentUndoRestoration = first)
                    home.render(state)
                    host.removeView(home)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    assertTrue("Detaching retires queued Undo consumption", consumed.isEmpty())
                    state = state.copy(recentUndoRestoration = latest)
                    home.render(state)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    assertTrue("Detached binds retain the event without consuming it", consumed.isEmpty())
                    host.addView(home, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                }
                awaitView(scenario) { consumed == listOf(latest) && !home.isLayoutRequested }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { assertEquals("Only the attached owner's latest event is acknowledged", listOf(latest), consumed) }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun captureInitialLibraryFailureBounds() {
        org.junit.Assume.assumeTrue(LibraryFailureBounds.requested(InstrumentationRegistry.getArguments()))
        val result = launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var sample: Bundle
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity)
                home.restoreHomeState(Bundle().apply { putInt("tab", 1) })
                val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                    Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
                home.render(NativeReaderHomeState(colors = colors,
                    refresh = LoadState.Error(IllegalStateException("Fixture read failure"))))
                activity.setContentView(home)
            }
            try {
                awaitView(scenario) {
                    val retry = home.button("Retry library results")
                    home.hasWindowFocus() && !home.isLayoutRequested && retry?.isShown == true && retry.width > 0
                }
                scenario.onActivity { activity ->
                    val status = nativeTestViews(home).filterIsInstance<smallthingz.ui.components.NativeText>()
                        .single { it.isShown && it.text.toString() == "Library results couldn't be updated." }
                    val retry = requireNotNull(home.button("Retry library results"))
                    sample = LibraryFailureBounds.read(activity.findViewById(android.R.id.content), status, retry)
                }
                sample
            } finally { scenario.onActivity { home.release() } }
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, result)
    }

    @Test fun libraryRetryRequiresCurrentVisibleFailureAndInputOwner() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, libraryScanError = "Scan failed")
            var input = true
            var scans = 0
            var results = 0
            lateinit var home: NativeReaderHome
            lateinit var retry: View
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    inputAllowed = { input }
                    onRefresh = { scans++ }
                    onRetry = { results++ }
                    restoreHomeState(Bundle().apply { putInt("tab", 1) })
                    render(state)
                }
                activity.setContentView(home)
            }
            try {
                awaitView(scenario) { home.hasWindowFocus() && home.button("Retry library scan")?.isShown == true }
                scenario.onActivity {
                    retry = requireNotNull(home.button("Retry library scan"))
                    assertTrue(retry.isEnabled)
                    assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(1, scans)
                    input = false // The callback must recheck admission even before a rebind.
                    retry.performClick()
                    assertEquals(1, scans)
                    home.render(state)
                    assertFalse(retry.isEnabled)
                    input = true
                    home.render(state.copy(active = false)); retry.performClick()
                    assertEquals(1, scans)
                    home.render(state.copy(libraryScanning = true)); retry.performClick()
                    assertFalse(retry.isEnabled)
                    assertEquals(1, scans)
                    home.render(state.copy(libraryScanError = null)); retry.performClick()
                    assertFalse(retry.isShown)
                    assertEquals(1, scans)
                    home.render(state)
                    home.restoreHomeState(Bundle().apply { putInt("tab", 0) })
                    retry.performClick()
                    assertFalse(retry.isShown)
                    assertEquals(1, scans)
                    home.restoreHomeState(Bundle().apply { putInt("tab", 1) })
                    state = state.copy(refresh = LoadState.Error(IllegalStateException("Results failed")), libraryScanning = true)
                    home.render(state)
                    assertTrue(retry.isEnabled)
                    retry.performClick()
                    assertEquals("A results retry must not restart the simultaneous library scan", 1, scans)
                    assertEquals(1, results)
                    state = state.copy(refresh = LoadState.Loading)
                    home.render(state); retry.performClick()
                    assertFalse(retry.isEnabled)
                    assertEquals(1, results)
                    home.release(); retry.performClick()
                    assertEquals(1, scans)
                    assertEquals(1, results)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun libraryRecoveryActionsRetainTheirQueryFilterAndAccessMeaning() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, hiddenTypes = setOf(LibraryCategory.BOOKS))
            val queries = mutableListOf<String>()
            val masks = mutableListOf<Set<LibraryCategory>>()
            var opens = 0
            var accessRequests = 0
            var owned: NativeReaderHome? = null
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            lateinit var input: EditText
            try {
                scenario.onActivity { activity ->
                    home = NativeReaderHome(activity).also { owned = it }.apply {
                        onLibraryFilter = { value, _ -> queries += value }
                        onHiddenTypesChange = { masks += it.toSet() }
                        onOpen = { opens++ }
                        onLibraryAccess = { accessRequests++ }
                        render(state)
                        restoreHomeState(Bundle().apply { putInt("tab", 1); putString("query", "missing") })
                    }
                    activity.setContentView(home)
                    library = home.nativeHomeSection(1)
                    input = requireNotNull(home.editText()).apply { showSoftInputOnFocus = false }
                }
                awaitView(scenario) { library.isPointerInputAdmitted && library.button("Clear search")?.isShown == true }
                lateinit var oldItem: NativeHomeItem
                scenario.onActivity {
                    val clear = requireNotNull(library.button("Clear search"))
                    oldItem = library.committedItems.single { it.kind == NativeHomeKind.MESSAGE }
                    queries.clear()
                    assertTrue(clear.performClick())
                    assertEquals(listOf(""), queries)
                    assertEquals("", input.text.toString())
                    assertEquals(oldItem, library.committedItems.single { it.kind == NativeHomeKind.MESSAGE })
                    // The displayed Clear button remains attached until a later diff commits.
                    // A second activation must not reinterpret it as Show all types.
                    assertTrue(clear.isAttachedToWindow && clear.isShown)
                    clear.performClick()
                    assertEquals(listOf(""), queries)
                    assertTrue("An old Clear search action cannot reset hidden types", masks.isEmpty())
                    input.setText("replacement"); input.setSelection(3)
                    val editable = input.text
                    val acceptedQueries = queries.toList()
                    clear.performClick()
                    assertEquals("An old action cannot clear a newer nonblank query", acceptedQueries, queries)
                    assertSame(editable, input.text)
                    assertEquals("replacement", input.text.toString())
                    assertEquals(3, input.selectionStart); assertEquals(3, input.selectionEnd)
                    assertTrue(masks.isEmpty())
                    home.render(state)
                }
                awaitView(scenario) { !library.hasPendingAdapterUpdates() && !library.isLayoutRequested &&
                    library.button("Clear search")?.isShown == true &&
                    library.committedItems.singleOrNull { it.kind == NativeHomeKind.MESSAGE }?.let { it != oldItem } == true }
                scenario.onActivity {
                    val clear = requireNotNull(library.button("Clear search"))
                    oldItem = library.committedItems.single { it.kind == NativeHomeKind.MESSAGE }
                    val acceptedQueries = queries.toList()
                    state = state.copy(hiddenTypes = setOf(LibraryCategory.DOCUMENTS))
                    home.render(state)
                    assertEquals(oldItem, library.committedItems.single { it.kind == NativeHomeKind.MESSAGE })
                    clear.performClick()
                    assertEquals("A changed authoritative mask retires the old recovery action", acceptedQueries, queries)
                    assertTrue(masks.isEmpty())
                }
                awaitView(scenario) { !library.hasPendingAdapterUpdates() && !library.isLayoutRequested &&
                    library.button("Clear search")?.isShown == true &&
                    library.committedItems.singleOrNull { it.kind == NativeHomeKind.MESSAGE }?.let { it != oldItem } == true }
                scenario.onActivity {
                    val clear = requireNotNull(library.button("Clear search"))
                    val acceptedQueries = queries.toList()
                    home.render(state.copy(refresh = LoadState.Loading))
                    clear.performClick()
                    assertEquals("Loading results do not authorize an old No matches action", acceptedQueries, queries)
                    home.render(state)
                }
                awaitView(scenario) { !library.hasPendingAdapterUpdates() && library.button("Clear search")?.isShown == true }
                scenario.onActivity {
                    assertTrue(requireNotNull(library.button("Show all types")).performClick())
                    assertEquals(listOf(emptySet<LibraryCategory>()), masks)
                    assertEquals("The current secondary action preserves the query", "replacement", input.text.toString())
                    masks.clear()
                    assertTrue(requireNotNull(library.button("Clear search")).performClick())
                    assertEquals("", queries.last())
                    assertTrue("The current Clear action preserves the filter", masks.isEmpty())
                    home.render(state)
                }
                awaitView(scenario) { library.button("Clear search") == null && library.button("Show all types")?.isShown == true }
                scenario.onActivity {
                    assertTrue(requireNotNull(library.button("Show all types")).performClick())
                    assertEquals(listOf(emptySet<LibraryCategory>()), masks)
                    state = state.copy(hiddenTypes = emptySet())
                    home.render(state)
                }
                awaitView(scenario) { library.button("Allow document access")?.isShown == true }
                scenario.onActivity {
                    val allow = requireNotNull(library.button("Allow document access"))
                    oldItem = library.committedItems.single { it.kind == NativeHomeKind.MESSAGE }
                    state = state.copy(libraryAccessGranted = true)
                    home.render(state)
                    assertEquals(oldItem, library.committedItems.single { it.kind == NativeHomeKind.MESSAGE })
                    allow.performClick()
                    assertEquals("Old Allow access cannot turn into Open a document", 0, opens)
                    assertEquals(0, accessRequests)
                }
                awaitView(scenario) { library.button("Open a document")?.isShown == true }
                scenario.onActivity {
                    val open = requireNotNull(library.button("Open a document"))
                    assertTrue(open.performClick())
                    assertEquals(1, opens)
                    state = state.copy(libraryAccessGranted = false)
                    home.render(state)
                    open.performClick()
                    assertEquals("Old Open cannot turn into Allow access", 0, accessRequests)
                    assertEquals(1, opens)
                }
                awaitView(scenario) { library.button("Allow document access")?.isShown == true }
                scenario.onActivity {
                    val allow = requireNotNull(library.button("Allow document access"))
                    home.render(state.copy(libraryScanning = true))
                    allow.performClick()
                    assertEquals("Scanning is not an established empty result", 0, accessRequests)
                    home.render(state)
                }
                awaitView(scenario) { !library.hasPendingAdapterUpdates() && library.button("Allow document access")?.isShown == true }
                scenario.onActivity {
                    assertTrue(requireNotNull(library.button("Allow document access")).performClick())
                    assertEquals(1, accessRequests)
                    assertEquals(1, opens)
                }
            } finally { scenario.onActivity { owned?.release() } }
        }
    }

    @Test fun folderRecoveryActionsKeepTheirLocationFilterAndAccessMeaning() {
        launchReaderTestActivity().use { scenario ->
            val root = app.smallthingz.alldoc.state.LibraryRoot("file:///owned-folders", true, 1)
            val other = root.copy(uri = "file:///other-folders")
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            var state = NativeReaderHomeState(colors = colors, folderRoots = listOf(root, other),
                selectedFolderRoot = root.uri, folderQuery = "missing", hiddenTypes = setOf(LibraryCategory.BOOKS),
                libraryTypesEnabled = true, libraryAccessGranted = true)
            val calls = mutableListOf<String>()
            lateinit var home: NativeReaderHome
            lateinit var folders: NativeHomeCollectionView
            fun show(next: NativeReaderHomeState) { state = next; home.render(next) }
            fun button(label: String) = requireNotNull(folders.button(label))
            fun awaitAction(label: String, title: String) = awaitView(scenario) {
                folders.committedItems.any { it.title == title && it.actionLabel == label } &&
                    !folders.hasPendingAdapterUpdates() && !folders.isLayoutRequested &&
                    folders.isPointerInputAdmitted && folders.button(label)?.isShown == true
            }
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onFolderFilter = { query, _ -> calls += "query:$query" }
                    onHiddenTypesChange = { hidden -> calls += "types:${hidden.size}" }
                    onRefresh = { calls += "refresh" }
                    onFolderRootsRetry = { calls += "roots" }
                    onLibraryAccess = { calls += "access" }
                    render(state)
                    restoreHomeState(Bundle().apply { putInt("tab", 2) })
                }
                activity.setContentView(home)
                folders = home.nativeHomeSection(2)
            }
            try {
                awaitAction("Clear search", "No matching documents")
                scenario.onActivity {
                    val clear = button("Clear search")
                    button("Show all types").performClick()
                    clear.performClick()
                    assertEquals(listOf("types:0", "query:"), calls)
                    calls.clear()
                    show(state.copy(selectedFolderRoot = other.uri))
                    clear.performClick()
                    show(state.copy(selectedFolderRoot = root.uri, folderQuery = ""))
                    assertTrue(clear.isAttachedToWindow && clear.isShown)
                    clear.performClick()
                    assertTrue("A retained clear cannot act on another location or reset the mask", calls.isEmpty())
                }
                awaitAction("Show all types", "No matching documents")
                scenario.onActivity {
                    val reset = button("Show all types")
                    reset.performClick()
                    show(state.copy(folderQuery = "new"))
                    reset.performClick()
                    assertEquals(listOf("types:0"), calls)
                    show(state.copy(folderQuery = "", libraryTypesEnabled = false))
                }
                awaitView(scenario) { !folders.isLayoutRequested && !folders.hasPendingAdapterUpdates() &&
                    folders.committedItems.any { it.actionLabel == "Show all types" && !it.enabled } }
                scenario.onActivity {
                    val disabledReset = nativeTestViews(folders).filterIsInstance<NativeMaterialButtonView>()
                        .single { it.isShown && it.label.getText() == "Show all types" }
                    assertFalse(disabledReset.isEnabled)
                    show(state.copy(folderRoots = emptyList(), selectedFolderRoot = null))
                }
                awaitAction("Refresh", "No indexed locations")
                scenario.onActivity {
                    val refresh = button("Refresh")
                    refresh.performClick()
                    show(state.copy(libraryAccessGranted = false))
                    refresh.performClick()
                    assertEquals(listOf("types:0", "refresh"), calls)
                }
                awaitAction("Allow access", "No indexed locations")
                scenario.onActivity {
                    val access = button("Allow access")
                    access.performClick()
                    show(state.copy(folderRootsLoading = true))
                    access.performClick()
                    show(state.copy(folderRootsLoading = false, libraryAccessGranted = true))
                    access.performClick()
                    assertEquals(listOf("types:0", "refresh", "access"), calls)
                    show(state.copy(folderRootsError = "Locations couldn’t be loaded."))
                }
                awaitAction("Retry", "Some locations could not be loaded")
                scenario.onActivity {
                    val retry = button("Retry")
                    retry.performClick()
                    show(state.copy(folderRootsLoading = true))
                    retry.performClick()
                    show(state.copy(folderRootsLoading = false, folderRootsError = null))
                    retry.performClick()
                    show(state.copy(folderRoots = listOf(root), selectedFolderRoot = root.uri,
                        folderRootsError = "Locations couldn’t be loaded."))
                    retry.performClick()
                    assertEquals(listOf("types:0", "refresh", "access", "roots"), calls)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun libraryQueryAndTabRestoreAndInactiveHomeRejectsActions() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val state = NativeReaderHomeState(colors = colors)
            var opened = 0
            var filtered = ""
            var tabSelections = 0
            var acceptInput = true
            lateinit var first: NativeReaderHome
            lateinit var restored: NativeReaderHome
            var ownedHome: NativeReaderHome? = null
            try {
                scenario.onActivity { activity ->
                    first = NativeReaderHome(activity).also { ownedHome = it }.apply {
                        onOpen = { opened++ }
                        onTabSelected = { tabSelections++ }
                        onLibraryFilter = { query, _ -> filtered = query }
                        render(state)
                    }
                    activity.setContentView(first)
                }
                awaitView(scenario) { first.button("Recents")?.height?.let { it > 0 } == true }
                scenario.onActivity {
                    assertTabs(first, selectedLabel = "Recents", enabled = true)
                    assertTrue(requireNotNull(first.button("Library")).performClick())
                }
                awaitView(scenario) { first.button("Open")?.isEnabled == true && first.editText()?.isEnabled == true }
                scenario.onActivity { activity ->
                    assertTabs(first, selectedLabel = "Library", enabled = true)
                    val input = requireNotNull(first.editText())
                    input.setText("annual report")
                    assertEquals("annual report", filtered)
                    assertTrue(requireNotNull(first.button("Open")).performClick())
                    assertEquals(1, opened)
                    val saved = first.saveHomeState()
                    first.release()
                    ownedHome = null
                    restored = NativeReaderHome(activity).also { ownedHome = it }.apply {
                        onOpen = { opened++ }
                        onTabSelected = { tabSelections++ }
                        onLibraryFilter = { query, _ -> filtered = query }
                        inputAllowed = { acceptInput }
                        render(state)
                        restoreHomeState(saved)
                    }
                    activity.setContentView(restored)
                }
                awaitView(scenario) { restored.button("Library")?.height?.let { it > 0 } == true }
                scenario.onActivity {
                    assertTabs(restored, selectedLabel = "Library", enabled = true)
                    assertEquals("annual report", requireNotNull(restored.editText()).text.toString())
                    assertEquals("annual report", filtered)
                    restored.render(state.copy(active = false))
                    assertTabs(restored, selectedLabel = "Library", enabled = false)
                    val acceptedTabs = tabSelections
                    assertFalse(requireNotNull(restored.button("Recents")).performClick())
                    assertFalse(requireNotNull(restored.button("Library")).performClick())
                    assertEquals("Inactive tabs must not dispatch actions", acceptedTabs, tabSelections)
                    assertEquals(1, restored.saveHomeState().getInt("tab"))
                    assertEquals("annual report", restored.saveHomeState().getString("query"))
                    val open = requireNotNull(restored.button("Open"))
                    assertFalse(open.isEnabled)
                    open.performClick()
                    assertEquals("Inactive home must not dispatch an open action", 1, opened)
                    acceptInput = false
                    restored.render(state)
                    assertTabs(restored, selectedLabel = "Library", enabled = false)
                    assertFalse(requireNotNull(restored.button("Recents")).performClick())
                    assertEquals("Covered tabs must not dispatch actions", acceptedTabs, tabSelections)
                    assertEquals(1, restored.saveHomeState().getInt("tab"))
                    acceptInput = true
                    restored.render(state)
                    assertTabs(restored, selectedLabel = "Library", enabled = true)
                    assertTrue("The selected Library tab remains actionable", requireNotNull(restored.button("Library")).performClick())
                    assertEquals(acceptedTabs + 1, tabSelections)
                    assertEquals("annual report", requireNotNull(restored.editText()).text.toString())
                    restored.release()
                    ownedHome = null
                }
            } finally { scenario.onActivity { ownedHome?.release() } }
        }
    }

    @Test fun foldersRetainIndependentQuerySelectionAndViewportAcrossHomeReconstruction() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val root = app.smallthingz.alldoc.state.LibraryRoot("file:///owned-fixture/Documents", true, 36)
            val locations = List(20) { root.copy(uri = "file:///owned-fixture/Location ${it.toString().padStart(2, '0')}") }
                .toMutableList().apply { this[6] = root }
            var returnRequested = false
            fun documents(first: Long) = (first until first + 36).map { id ->
                LibraryEntry.Document(LibraryDocument(id, null, "Document $id.pdf", "application/pdf",
                    1024, "content://home-sections/$id", 1, 1))
            }
            var state = NativeReaderHomeState(entries = documents(1), folderEntries = documents(101),
                folderRoots = locations, libraryAccessGranted = true, colors = colors)
            lateinit var home: NativeReaderHome
            var ownedHome: NativeReaderHome? = null
            fun mount(activity: ReaderTestActivity, saved: Bundle? = null, asUnderlay: Boolean = false) {
                home = NativeReaderHome(activity).also { ownedHome = it }.apply {
                    onFolderSelected = { uri ->
                        if (uri == null) returnRequested = true
                        else {
                            state = state.copy(selectedFolderRoot = uri)
                            render(state)
                        }
                    }
                    onFolderFilter = { text, _ ->
                        state = state.copy(folderQuery = text)
                        render(state)
                    }
                    if (asUnderlay) {
                        restoreHomeState(requireNotNull(saved))
                        render(state.copy(active = false))
                    } else {
                        render(state)
                        if (saved != null) restoreHomeState(saved)
                    }
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * density).toInt(), (500 * density).toInt()))
                })
            }
            fun pane(index: Int) = home.nativeHomeSection(index)
            fun viewport(index: Int): Pair<Int, Int> {
                val collection = pane(index)
                val manager = requireNotNull(collection.layoutManager)
                val position = when (manager) {
                    is androidx.recyclerview.widget.StaggeredGridLayoutManager -> manager.findFirstVisibleItemPositions(null)
                        .filter { it != androidx.recyclerview.widget.RecyclerView.NO_POSITION }.minOrNull()!!
                    is LinearLayoutManager -> manager.findFirstVisibleItemPosition()
                    else -> error("Unexpected home layout manager")
                }
                val row = requireNotNull(manager.findViewByPosition(position))
                return position to manager.getDecoratedTop(row) - collection.paddingTop
            }
            fun ready(index: Int) = pane(index).let {
                it.isShown && it.isPointerInputAdmitted && !home.isLayoutRequested && !it.isLayoutRequested && !it.isComputingLayout &&
                    it.childCount > 0 && home.button("Open")?.isEnabled == true
            }
            fun query(text: String, start: Int, end: Int) {
                val input = requireNotNull(home.editText())
                assertTrue(input.isShown && input.isEnabled)
                assertEquals(text, input.text.toString())
                assertEquals(start, input.selectionStart)
                assertEquals(end, input.selectionEnd)
            }
            fun anchor(prefix: String): Pair<Int, Int> = home.saveHomeState().let {
                it.getInt("${prefix}Index") to it.getInt("${prefix}Offset")
            }
            try {
                scenario.onActivity { mount(it) }
                awaitView(scenario) { home.button("Library")?.isEnabled == true && home.width > 0 }
                scenario.onActivity { assertTrue(requireNotNull(home.button("Library")).performClick()) }
                awaitView(scenario) { ready(1) }
                scenario.onActivity {
                    requireNotNull(home.editText()).apply { setText("library query"); setSelection(2, 7) }
                    requireNotNull(pane(1).layoutManager).scrollToPosition(10)
                }
                awaitView(scenario) { ready(1) && viewport(1).first > 0 }
                lateinit var libraryAnchor: Pair<Int, Int>
                lateinit var libraryViewport: Pair<Int, Int>
                scenario.onActivity {
                    libraryAnchor = anchor("library")
                    libraryViewport = viewport(1)
                    assertTrue(requireNotNull(home.button("Folders")).performClick())
                }
                awaitView(scenario) { ready(2) && pane(2).committedItems.any { it.key == "folder-location:${root.uri}" } }
                scenario.onActivity {
                    val manager = pane(2).layoutManager as LinearLayoutManager
                    manager.scrollToPositionWithOffset(7, -home.context.readerDp(6))
                }
                awaitView(scenario) { ready(2) && viewport(2) == (7 to -home.context.readerDp(6)) }
                scenario.onActivity {
                    assertFalse("Locations do not reuse Library search", requireNotNull(home.editText()).isShown)
                    val row = nativeTestViews(pane(2)).single { it.tag == "folder-location:${root.uri}" }
                    assertTrue(row.performClick())
                }
                awaitView(scenario) { ready(2) && pane(2).committedItems.any { it.key == "document:101" } }
                scenario.onActivity {
                    assertEquals(root.uri, state.selectedFolderRoot)
                    requireNotNull(home.editText()).apply {
                        setText("folder query"); setSelection(1, 6)
                        showSoftInputOnFocus = false
                        assertTrue(requestFocusFromTouch())
                    }
                    assertTrue(home.height - home.paddingTop - home.paddingBottom > home.context.readerDp(400))
                    val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                    androidx.core.view.ViewCompat.dispatchApplyWindowInsets(home,
                        androidx.core.view.WindowInsetsCompat.Builder()
                            .setInsets(ime, androidx.core.graphics.Insets.of(0, 0, 0, home.context.readerDp(160)))
                            .setVisible(ime, true).build())
                }
                awaitView(scenario) { ready(2) && !pane(2).hasPendingAdapterUpdates() &&
                    nativeTestViews(pane(2)).filterIsInstance<TextView>().any { it.text.toString() == "Document 101.pdf" } }
                scenario.onActivity {
                    query("folder query", 1, 6)
                    assertTrue(requireNotNull(home.editText()).hasFocus())
                    assertEquals(1, (pane(2).layoutManager as androidx.recyclerview.widget.GridLayoutManager).spanCount)
                    val title = nativeTestViews(pane(2)).filterIsInstance<TextView>()
                        .single { it.text.toString() == "Document 101.pdf" }
                    val full = requireNotNull(nativeHomeBounds(title, clipped = false))
                    val visible = requireNotNull(nativeHomeBounds(title))
                    assertEquals(full.height(), visible.height(), 1f)
                    val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                    androidx.core.view.ViewCompat.dispatchApplyWindowInsets(home,
                        androidx.core.view.WindowInsetsCompat.Builder().setVisible(ime, false).build())
                }
                awaitView(scenario) { ready(2) && !pane(2).hasPendingAdapterUpdates() &&
                    nativeTestViews(pane(2)).filterIsInstance<TextView>().any {
                        it.tag == "document-title" && it.text.toString() == "Document 101"
                    }
                }
                scenario.onActivity {
                    query("folder query", 1, 6)
                    assertTrue(requireNotNull(home.editText()).hasFocus())
                    requireNotNull(home.editText()).clearFocus()
                    requireNotNull(pane(2).layoutManager).scrollToPosition(12)
                }
                awaitView(scenario) { ready(2) && viewport(2).first > 0 }
                lateinit var folderAnchor: Pair<Int, Int>
                lateinit var folderViewport: Pair<Int, Int>
                scenario.onActivity {
                    folderAnchor = anchor("folder")
                    folderViewport = viewport(2)
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                }
                awaitView(scenario) { ready(1) && viewport(1) == libraryViewport }
                scenario.onActivity {
                    query("library query", 2, 7)
                    assertEquals(libraryAnchor, anchor("library"))
                    assertTrue(requireNotNull(home.button("Folders")).performClick())
                }
                awaitView(scenario) { ready(2) && viewport(2) == folderViewport }
                scenario.onActivity { activity ->
                    query("folder query", 1, 6)
                    assertEquals(folderAnchor, anchor("folder"))
                    val saved = home.saveHomeState()
                    assertEquals(2, saved.getInt("tab"))
                    home.release()
                    ownedHome = null
                    mount(activity, saved)
                }
                awaitView(scenario) { ready(2) && viewport(2) == folderViewport }
                scenario.onActivity {
                    query("folder query", 1, 6)
                    assertEquals(folderAnchor, anchor("folder"))
                    assertEquals(root.uri, state.selectedFolderRoot)
                    assertTrue(requireNotNull(home.button("Folders")).isSelected)
                    requireNotNull(pane(2).layoutManager).scrollToPosition(0)
                }
                awaitView(scenario) { ready(2) && home.button("Back to locations")?.isShown == true }
                scenario.onActivity {
                    assertTrue(requireNotNull(home.button("Back to locations")).performClick())
                    assertTrue(returnRequested)
                    assertTrue(pane(2).committedItems.any { it.pagingIndex >= 0 })
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals("The old folder must not consume the Locations seek", 0, viewport(2).first)
                    val pendingReturn = home.saveHomeState()
                    assertTrue(pendingReturn.getBoolean("folderReturnToLocations"))
                    assertFalse("A pending Locations return must not save the child index", pendingReturn.containsKey("folderIndex"))
                    state = state.copy(selectedFolderRoot = null, folderRoots = emptyList(), folderRootsLoading = true)
                    home.release()
                    ownedHome = null
                    // The host restores a freshly rebuilt Home before its first inactive underlay bind.
                    mount(activity, pendingReturn, asUnderlay = true)
                }
                awaitView(scenario) {
                    home.hasWindowFocus() && pane(2).isShown && !pane(2).isLayoutRequested &&
                        !pane(2).hasPendingAdapterUpdates() && pane(2).committedItems.any { it.key == "folder-roots-loading" }
                }
                scenario.onActivity {
                    assertFalse("Covered Home cannot take collection input", pane(2).isPointerInputAdmitted)
                    assertTrue("An inactive underlay bind must keep the pending Locations return",
                        home.saveHomeState().getBoolean("folderReturnToLocations"))
                    home.render(state)
                }
                awaitView(scenario) { ready(2) && pane(2).committedItems.any { it.key == "folder-roots-loading" } }
                scenario.onActivity {
                    assertTrue("Loading locations cannot consume the saved root key", home.saveHomeState().getBoolean("folderReturnToLocations"))
                    state = state.copy(folderRoots = locations.drop(1), folderRootsLoading = false)
                    home.render(state)
                }
                awaitView(scenario) { ready(2) && pane(2).committedItems.getOrNull(viewport(2).first)?.key ==
                    "folder-location:${root.uri}" && viewport(2).second == -home.context.readerDp(6) }
                scenario.onActivity {
                    assertEquals(6, viewport(2).first)
                    assertNull(state.selectedFolderRoot)
                    assertFalse(requireNotNull(home.editText()).isShown)
                    assertTrue(requireNotNull(home.button("Open")).isShown)
                    assertFalse("A stale folder document cannot remain in Locations", pane(2).committedItems.any { it.pagingIndex >= 0 })
                    val nextLocation = nativeTestViews(pane(2)).single { it.tag == "folder-location:${locations[7].uri}" }
                    assertTrue(nextLocation.performClick())
                }
                awaitView(scenario) { ready(2) && home.button("Back to locations")?.isShown == true }
                scenario.onActivity {
                    returnRequested = false
                    assertTrue(requireNotNull(home.button("Back to locations")).performClick())
                    assertTrue(returnRequested)
                    assertTrue(home.saveHomeState().getBoolean("folderReturnToLocations"))
                    home.render(state.copy(active = false))
                    assertFalse("Leaving an already active Home retires the live Locations return",
                        home.saveHomeState().getBoolean("folderReturnToLocations"))
                    home.render(state)
                    assertFalse("Reactivating that Home must not rearm the cancelled seek",
                        home.saveHomeState().getBoolean("folderReturnToLocations"))
                }
                awaitView(scenario) { ready(2) && home.button("Back to locations")?.isShown == true }
                scenario.onActivity {
                    returnRequested = false
                    assertTrue(requireNotNull(home.button("Back to locations")).performClick())
                    assertTrue(returnRequested)
                    assertTrue(home.saveHomeState().getBoolean("folderReturnToLocations"))
                    state = state.copy(selectedFolderRoot = null, folderRoots = locations.drop(1).filterNot { it.uri == root.uri })
                    home.render(state)
                }
                awaitView(scenario) { ready(2) && pane(2).committedItems.none { it.pagingIndex >= 0 } &&
                    viewport(2) == (0 to 0) && !home.saveHomeState().getBoolean("folderReturnToLocations") }
                scenario.onActivity { assertTrue(requireNotNull(home.button("Library")).performClick()) }
                awaitView(scenario) { ready(1) && viewport(1) == libraryViewport }
                scenario.onActivity {
                    query("library query", 2, 7)
                    assertEquals(libraryAnchor, anchor("library"))
                }
            } finally { scenario.onActivity { ownedHome?.release() } }
        }
    }

    @Test fun folderKeyboardReturnRestoresTheEnterOrSpaceOpenerWithoutMovingTheViewport() {
        launchReaderTestActivity().use { scenario ->
            val snapshot = LibraryFolderSnapshot("content://keyboard-folders/tree/root", 7,
                "content://keyboard-folders/document/root", "Books", LibraryHierarchyState.CURRENT)
            val parent = LibraryFolderPath(snapshot, listOf(LibraryFolderSegment(snapshot.rootFolderUri, "Books")))
            val children = List(18) { index ->
                LibraryFolderEntry(LibraryFolderKey(snapshot.rootUri, snapshot.rootFolderUri,
                    "content://keyboard-folders/document/child-$index"), "Folder $index", snapshot.generation)
            }
            val opener = children[1]
            val childPath = parent.copy(segments = parent.segments + LibraryFolderSegment(opener.key.uri, opener.displayName))
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val parentState = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                folderRoots = listOf(LibraryRoot(snapshot.rootUri, true, 0, snapshot)), selectedFolderRoot = snapshot.rootUri,
                folderPath = parent, folderChildren = children, folderChildrenRefresh = LoadState.NotLoading(true),
                folderChildrenAppend = LoadState.NotLoading(true), folderRefresh = LoadState.NotLoading(true),
                folderAppend = LoadState.NotLoading(true))
            val childState = parentState.copy(folderPath = childPath, folderChildren = emptyList())
            var state = parentState
            lateinit var home: NativeReaderHome
            var enters = 0
            var returns = 0
            var oldChildPublished = false
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var originalTouchMode = false
            class ParentLayoutGate(context: android.content.Context) : FrameLayout(context) {
                var holdHomeLayout = false
                override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                    if (!holdHomeLayout) super.onLayout(changed, left, top, right, bottom)
                }
                fun releaseHomeLayout() {
                    holdHomeLayout = false
                    requestLayout()
                }
            }
            lateinit var host: ParentLayoutGate
            var orderedFramesPassed = false
            var finalLayoutListener: View.OnLayoutChangeListener? = null
            var finalLayoutObservation: String? = null
            fun pane() = home.nativeHomeSection(2)
            fun focusDescription(): String = pane().findFocus()?.let {
                "${it.javaClass.simpleName}:tag=${it.tag}:self=${it === pane()}"
            } ?: "none"
            fun settled() = home.hasWindowFocus() && pane().isPointerInputAdmitted && !home.isLayoutRequested &&
                !pane().isLayoutRequested && !pane().isComputingLayout
            fun openerRow(): View? {
                val collection = pane()
                // Breadcrumbs retain the same folder tooltip while the child route is loading.
                // Only an attached RecyclerView row can be the parent folder's input owner.
                return (0 until collection.childCount).asSequence().map(collection::getChildAt)
                    .firstOrNull { it.tooltipText?.toString() == opener.displayName }
            }
            fun viewport(): Pair<Any?, Int> {
                val manager = pane().layoutManager as LinearLayoutManager
                val index = manager.findFirstVisibleItemPosition()
                val row = requireNotNull(manager.findViewByPosition(index))
                val bounds = android.graphics.Rect()
                manager.getDecoratedBoundsWithMargins(row, bounds)
                return row.tag to bounds.top - pane().paddingTop
            }
            fun show(next: NativeReaderHomeState) { state = next; home.render(state) }
            fun confirm(target: View, keyCode: Int) {
                assertTrue(target.requestFocus())
                assertSame(target, home.rootView.findFocus())
                val down = SystemClock.uptimeMillis()
                val before = enters to returns
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    assertTrue(home.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), action,
                        keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)))
                    if (action == KeyEvent.ACTION_DOWN)
                        assertEquals("Folder confirmation must wait for key release", before, enters to returns)
                }
            }
            fun awaitMask(retainsChildBreadcrumb: Boolean = false) {
                awaitView(scenario) {
                    settled() && pane().committedItems.any { it.key == "folder-navigation-loading" } && openerRow() == null
                }
                scenario.onActivity {
                    assertTrue("The loading mask excludes folder rows", pane().committedItems.none { it.folder })
                    if (retainsChildBreadcrumb) {
                        val breadcrumb = nativeTestViews(pane()).single {
                            it.tag == "folder-current:${opener.key.uri}"
                        }
                        assertEquals("The current child label remains during return loading",
                            opener.displayName, breadcrumb.tooltipText?.toString())
                        assertNull("A retained breadcrumb is not the parent folder's opener row", openerRow())
                    }
                }
            }

            scenario.onActivity { activity ->
                originalTouchMode = activity.window.decorView.isInTouchMode
                home = NativeReaderHome(activity).apply {
                    onFolderEnter = { path, key ->
                        assertEquals(parent, path)
                        assertEquals(opener.key, key)
                        enters++
                        show(state.copy(folderNavigationLoading = true))
                    }
                    onFolderFilter = { text, _ ->
                        show(state.copy(folderQuery = text.trim(), folderEditingQuery = text))
                    }
                    onFolderNavigate = { path, ancestor, anchor ->
                        assertEquals(childPath, path)
                        assertEquals(0, ancestor)
                        assertNull("The heading viewport remains independent of keyboard focus", anchor)
                        returns++
                        oldChildPublished = false
                        // Leave one ordinary reconciliation on the child before the delayed route bind.
                        show(state)
                        home.post { oldChildPublished = true }
                    }
                    render(parentState)
                    restoreHomeState(Bundle().apply { putInt("tab", 2) })
                }
                host = ParentLayoutGate(activity).apply {
                    addView(home, FrameLayout.LayoutParams(activity.readerDp(360), activity.readerDp(500)))
                }
                activity.setContentView(host)
            }
            try {
                instrumentation.setInTouchMode(false)
                awaitView(scenario) { settled() && !home.isInTouchMode && openerRow() != null }
                lateinit var expectedViewport: Pair<Any?, Int>
                scenario.onActivity {
                    expectedViewport = viewport()
                    assertEquals("folder-location-heading", expectedViewport.first)
                }
                data class ReturnCase(val openKey: Int? = KeyEvent.KEYCODE_ENTER, val returnKey: Int? = null,
                    val newerFocus: Boolean = false, val moveOpenerOffscreen: Boolean = false,
                    val rawWhitespace: Boolean = false)
                val cases = listOf(
                    ReturnCase(returnKey = KeyEvent.KEYCODE_ENTER),
                    ReturnCase(),
                    ReturnCase(returnKey = KeyEvent.KEYCODE_SPACE),
                    ReturnCase(openKey = KeyEvent.KEYCODE_SPACE, returnKey = KeyEvent.KEYCODE_ENTER),
                    ReturnCase(openKey = KeyEvent.KEYCODE_SPACE, returnKey = KeyEvent.KEYCODE_SPACE),
                    ReturnCase(newerFocus = true),
                    ReturnCase(openKey = null),
                    ReturnCase(returnKey = KeyEvent.KEYCODE_ENTER, rawWhitespace = true),
                    ReturnCase(moveOpenerOffscreen = true),
                )
                cases.forEachIndexed { round, case ->
                    scenario.onActivity {
                        val row = requireNotNull(openerRow())
                        if (case.openKey == null) {
                            assertTrue(row.requestFocus())
                            assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        } else confirm(row, case.openKey)
                        assertEquals(round + 1, enters)
                    }
                    awaitMask()
                    scenario.onActivity { show(childState) }
                    awaitView(scenario) { settled() && pane().committedItems.none { it.key == "folder-navigation-loading" } &&
                        home.button("Back to parent folder") != null }
                    scenario.onActivity {
                        val up = requireNotNull(home.button("Back to parent folder"))
                        if (case.returnKey != null) confirm(up, case.returnKey)
                        else {
                            assertTrue(up.requestFocus())
                            assertTrue(home.handleBack())
                        }
                        assertEquals(round + 1, returns)
                        if (case.rawWhitespace) {
                            // A route rebind can arrive while keyboard return still waits
                            // for the parent page. Editing whitespace must keep that owner.
                            requireNotNull(home.editText()).setText(" ")
                            assertEquals("", state.folderQuery)
                            assertEquals(" ", requireNotNull(home.editText()).text.toString())
                        }
                    }
                    awaitView(scenario) { oldChildPublished }
                    scenario.onActivity { show(state.copy(folderNavigationLoading = true)) }
                    awaitMask(retainsChildBreadcrumb = true)
                    scenario.onActivity {
                        if (case.newerFocus) assertTrue(requireNotNull(home.button("Settings")).requestFocus())
                        show(parentState.copy(folderChildren = emptyList(), folderEditingQuery = state.folderEditingQuery))
                    }
                    awaitView(scenario) { settled() && pane().committedItems.any {
                        it.key == "folder-location-heading" && it.title == "Books"
                    } && pane().committedItems.none { it.folder || it.key == "folder-navigation-loading" } }
                    scenario.onActivity {
                        if (round == 0) host.holdHomeLayout = true
                        val next = if (case.moveOpenerOffscreen) parentState.copy(folderChildren = children - opener + opener) else parentState
                        show(next.copy(folderEditingQuery = state.folderEditingQuery))
                    }
                    if (round == 0) {
                        // Commit the delayed parent page before permitting its native layout.
                        // Attached opener geometry is deliberately not required while layout is held.
                        awaitView(scenario) { home.isLayoutRequested && !pane().isComputingLayout &&
                            pane().committedItems.any { it.folder && it.title == opener.displayName } }
                        scenario.onActivity {
                            orderedFramesPassed = false
                            host.postOnAnimation { host.postOnAnimation { orderedFramesPassed = true } }
                        }
                        awaitView(scenario) { orderedFramesPassed }
                        scenario.onActivity {
                            val beforeFocus = focusDescription()
                            assertTrue("The return retains collection focus before its delayed layout", pane().hasFocus())
                            assertTrue("Home layout remains pending while the parent rows are committed", home.isLayoutRequested)
                            finalLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                                val row = openerRow()
                                if (finalLayoutObservation == null && row != null) {
                                    val bounds = android.graphics.Rect()
                                    pane().layoutManager?.getDecoratedBoundsWithMargins(row, bounds)
                                    val intersects = bounds.bottom > pane().paddingTop &&
                                        bounds.top < pane().height - pane().paddingBottom
                                    finalLayoutObservation = "parentLayoutPending=${home.isLayoutRequested} " +
                                        "beforeFocus=$beforeFocus childLayoutFocus=${focusDescription()} " +
                                        "openerFocused=${row.isFocused} attached=${row.parent === pane()} " +
                                        "enabled=${row.isEnabled} focusable=${row.isFocusable} intersects=$intersects " +
                                        "row=$bounds firstVisible=${(pane().layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()}"
                                    println("AllDocFolderReturn layoutWitness $finalLayoutObservation")
                                }
                            }
                            pane().addOnLayoutChangeListener(requireNotNull(finalLayoutListener))
                            // Use the ordinary measured layout path; no forced focus, scroll or render.
                            host.releaseHomeLayout()
                        }
                    }
                    var finalObservation = "not observed"
                    try {
                        awaitView(scenario) {
                            val collection = pane()
                            val ready = settled()
                            val openerPublished = collection.committedItems.any { it.title == opener.displayName }
                            // Keep the original short-circuit order; observation must not touch
                            // transient row geometry or assert a control before the same readiness.
                            val actualViewport = if (ready && openerPublished) viewport() else null
                            val expectedFocus = if (actualViewport == expectedViewport) when {
                                case.newerFocus -> requireNotNull(home.button("Settings")).hasFocus()
                                case.openKey == null -> openerRow()?.isFocused == false
                                case.moveOpenerOffscreen -> openerRow() == null
                                else -> openerRow()?.isFocused == true
                            } else null
                            finalObservation = "round=$round case=$case settled=$ready openerPublished=$openerPublished " +
                                "expectedViewport=$expectedViewport actualViewport=$actualViewport " +
                                "expectedFocus=$expectedFocus focus=${focusDescription()} " +
                                "parentLayoutPending=${home.isLayoutRequested} childLayoutPending=${collection.isLayoutRequested} " +
                                "computing=${collection.isComputingLayout} pointer=${collection.isPointerInputAdmitted} " +
                                "window=${home.hasWindowFocus()} layoutWitness=$finalLayoutObservation"
                            ready && openerPublished && actualViewport == expectedViewport && expectedFocus == true
                        }
                    } catch (failure: AssertionError) {
                        throw AssertionError("Native folder return did not settle: $finalObservation", failure)
                    } finally {
                        scenario.onActivity {
                            finalLayoutListener?.let(pane()::removeOnLayoutChangeListener)
                            finalLayoutListener = null
                        }
                    }
                    if (case.rawWhitespace) scenario.onActivity {
                        assertEquals(" ", requireNotNull(home.editText()).text.toString())
                        assertEquals(expectedViewport, viewport())
                        assertTrue(requireNotNull(openerRow()).hasFocus())
                    }
                    if (round == 0) {
                        scenario.onActivity {
                            assertNotNull("The delayed parent layout publishes attached opener geometry", finalLayoutObservation)
                            println("AllDocFolderReturn final $finalObservation")
                        }
                    }
                }
            } finally {
                scenario.onActivity {
                    finalLayoutListener?.let(pane()::removeOnLayoutChangeListener)
                    host.holdHomeLayout = false
                    home.release()
                }
                instrumentation.setInTouchMode(originalTouchMode)
            }
        }
    }

    @Test fun indexedFolderBackRetainsItsActualParentAnchorAcrossPendingAndCompletedNavigation() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val snapshot = app.smallthingz.alldoc.state.LibraryFolderSnapshot(
                "content://home-folders/tree/root", 7, "content://home-folders/document/root-id", "Books",
                app.smallthingz.alldoc.state.LibraryHierarchyState.CURRENT)
            val path = app.smallthingz.alldoc.state.LibraryFolderPath(snapshot,
                listOf(app.smallthingz.alldoc.state.LibraryFolderSegment(snapshot.rootFolderUri, "Books")))
            val children = (0 until 24).map { index -> app.smallthingz.alldoc.state.LibraryFolderEntry(
                app.smallthingz.alldoc.state.LibraryFolderKey(snapshot.rootUri, snapshot.rootFolderUri,
                    "content://home-folders/document/opaque-$index"), "Folder $index", snapshot.generation) }
            val document = LibraryDocument(1, null, "Parent.pdf", "application/pdf", 10,
                "content://home-folders/document/parent-pdf", 1, 1)
            var state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                folderRoots = listOf(app.smallthingz.alldoc.state.LibraryRoot(snapshot.rootUri, true, 1, snapshot)),
                selectedFolderRoot = snapshot.rootUri, folderPath = path, folderChildren = children,
                folderChildrenRefresh = LoadState.NotLoading(true), folderChildrenAppend = LoadState.NotLoading(true),
                folderEntries = listOf(LibraryEntry.Document(document)), folderRefresh = LoadState.NotLoading(true),
                folderAppend = LoadState.NotLoading(true))
            lateinit var home: NativeReaderHome
            val entered = mutableListOf<Pair<app.smallthingz.alldoc.state.LibraryFolderPath, app.smallthingz.alldoc.state.LibraryFolderKey>>()
            val navigated = mutableListOf<Triple<app.smallthingz.alldoc.state.LibraryFolderPath, Int, app.smallthingz.alldoc.state.LibraryFolderKey?>>()
            val anchors = mutableListOf<Pair<app.smallthingz.alldoc.state.LibraryFolderPath, app.smallthingz.alldoc.state.LibraryFolderKey?>>()
            fun pane() = home.nativeHomeSection(2)
            fun ready() = pane().let { it.isPointerInputAdmitted && it.isShown && !home.isLayoutRequested &&
                !it.isLayoutRequested && !it.isComputingLayout && it.childCount > 0 }
            fun leadingRow(): View {
                val manager = pane().layoutManager as LinearLayoutManager
                return requireNotNull(manager.findViewByPosition(manager.findFirstVisibleItemPosition()))
            }
            fun chromeBounds() = listOf(
                nativeHomeBounds(requireNotNull(home.button("Open")), clipped = false),
                nativeHomeBounds(requireNotNull(home.editText()), clipped = false),
                nativeHomeBounds(pane(), clipped = false))
            fun viewport(): Pair<String, Int> {
                val row = leadingRow()
                return requireNotNull(row.tag as? String) to
                    (requireNotNull(pane().layoutManager).getDecoratedTop(row) - pane().paddingTop)
            }
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onFolderEnter = { captured, child ->
                        entered += captured to child
                        state = state.copy(folderNavigationLoading = true)
                        render(state)
                    }
                    onFolderNavigate = { captured, ancestor, child ->
                        navigated += Triple(captured, ancestor, child)
                        state = state.copy(folderNavigationLoading = true)
                        render(state)
                    }
                    onFolderChildAnchor = { captured, child -> anchors += captured to child }
                    onFolderFilter = { query, _ ->
                        state = state.copy(folderQuery = query,
                            folderEntries = if (query.isEmpty() || query == "Parent") listOf(LibraryEntry.Document(document))
                                else emptyList())
                        render(state)
                    }
                    render(state)
                    restoreHomeState(Bundle().apply { putInt("tab", 2) })
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * density).toInt(), (500 * density).toInt()))
                })
            }
            try {
                awaitView(scenario) { ready() && pane().committedItems.any { it.title == "Folder 12" } }
                scenario.onActivity { requireNotNull(home.editText()).setText("Parent") }
                awaitView(scenario) {
                    val rows = pane().committedItems
                    ready() && state.folderQuery == "Parent" && !pane().hasPendingAdapterUpdates() &&
                        rows.none { it.folderChildIndex >= 0 } && rows.any { it.key == "document:1" } &&
                        nativeTestViews(pane()).any { it.tag == "document:1" && it.isShown }
                }
                scenario.onActivity { requireNotNull(home.editText()).setText("") }
                awaitView(scenario) { ready() && state.folderQuery.isEmpty() &&
                    pane().committedItems.count { it.folderChildIndex >= 0 } == children.size }
                lateinit var topViewport: Pair<String, Int>
                var topChildOffset = 0
                scenario.onActivity {
                    val folderRows = pane().committedItems.filter { it.folder }
                    assertEquals(children.size, folderRows.size)
                    assertEquals(NativeRecentGroup.FIRST, folderRows.first().recentGroup)
                    assertTrue(folderRows.drop(1).dropLast(1).all { it.recentGroup == NativeRecentGroup.MIDDLE })
                    assertEquals(NativeRecentGroup.LAST, folderRows.last().recentGroup)
                    topViewport = viewport()
                    assertEquals("folder-location-heading", topViewport.first)
                    val firstChild = requireNotNull(pane().layoutManager).findViewByPosition(1)!!
                    topChildOffset = requireNotNull(pane().layoutManager).getDecoratedTop(firstChild)
                    assertEquals("Folder 0", firstChild.tooltipText.toString())
                    assertTrue(firstChild.performClick())
                    assertEquals(listOf(path to children.first().key), entered)
                    val childPath = path.copy(segments = path.segments +
                        app.smallthingz.alldoc.state.LibraryFolderSegment(children.first().key.uri, children.first().displayName))
                    state = state.copy(folderNavigationLoading = false, folderPath = childPath,
                        folderAnchorKey = null, folderChildren = emptyList())
                    home.render(state)
                }
                awaitView(scenario) { ready() && home.button("Back to parent folder") != null }
                scenario.onActivity { requireNotNull(home.editText()).setText("child-only search") }
                awaitView(scenario) { ready() && state.folderQuery == "child-only search" &&
                    pane().committedItems.any { it.actionLabel == "Clear search" } }
                scenario.onActivity { requireNotNull(home.editText()).setText("") }
                awaitView(scenario) { ready() && state.folderQuery.isEmpty() &&
                    pane().committedItems.any { it.key == "document:1" } }
                scenario.onActivity {
                    assertTrue(home.handleBack())
                    assertEquals("A saved header position must not become a departed-child seed",
                        Triple(state.folderPath, 0, null), navigated.single())
                    state = state.copy(folderNavigationLoading = false, folderPath = path,
                        folderAnchorKey = null, folderChildren = children)
                    home.render(state)
                }
                awaitView(scenario) { ready() && viewport() == topViewport }
                scenario.onActivity {
                    val firstChild = requireNotNull(pane().layoutManager).findViewByPosition(1)!!
                    assertEquals(topChildOffset, requireNotNull(pane().layoutManager).getDecoratedTop(firstChild))
                    assertTrue("Clearing a child's search must recover the parent's saved header pose",
                        requireNotNull(home.button("Back to locations")).isShown)
                    entered.clear(); navigated.clear(); anchors.clear()
                    assertTrue(firstChild.performClick())
                    val childPath = path.copy(segments = path.segments +
                        app.smallthingz.alldoc.state.LibraryFolderSegment(children.first().key.uri, children.first().displayName))
                    state = state.copy(folderNavigationLoading = false, folderPath = childPath,
                        folderAnchorKey = null, folderChildren = emptyList())
                    home.render(state)
                }
                awaitView(scenario) { ready() && home.button("Back to parent folder") != null }
                scenario.onActivity {
                    state = state.copy(folderSort = app.smallthingz.alldoc.state.LibrarySort.NAME_DESC)
                    home.render(state)
                }
                awaitView(scenario) { ready() }
                scenario.onActivity {
                    assertTrue(home.handleBack())
                    assertEquals("A different result scope must reject the parent's saved header offset",
                        Triple(state.folderPath, 0, children.first().key), navigated.single())
                    state = state.copy(folderNavigationLoading = false, folderPath = path,
                        folderAnchorKey = children.first().key, folderChildren = children)
                    home.render(state)
                }
                awaitView(scenario) { ready() && leadingRow().tooltipText?.toString() == "Folder 0" }
                scenario.onActivity {
                    assertNotEquals("The incompatible HEADER snapshot must not be replayed", topViewport.first, viewport().first)
                    assertEquals("The validated branch begins at its fresh offset", 0, viewport().second)
                    state = state.copy(folderSort = app.smallthingz.alldoc.state.LibrarySort.TYPE)
                    home.render(state)
                    entered.clear(); navigated.clear(); anchors.clear()
                    requireNotNull(pane().layoutManager).scrollToPosition(12)
                }
                awaitView(scenario) {
                    if (!ready()) false else {
                        val child = children.singleOrNull { it.displayName == leadingRow().tooltipText?.toString() }
                        child != null && anchors.lastOrNull() == (path to child.key)
                    }
                }
                scenario.onActivity { pane().scrollBy(0, home.context.readerDp(48)) }
                awaitView(scenario) { ready() && !requireNotNull(home.button("Open")).isShown &&
                    !requireNotNull(home.editText()).isShown && children.any { it.displayName == leadingRow().tooltipText?.toString() } }
                lateinit var parentViewport: Pair<String, Int>
                lateinit var parentChrome: List<android.graphics.RectF?>
                lateinit var selected: app.smallthingz.alldoc.state.LibraryFolderEntry
                var anchorBoundary = 0
                scenario.onActivity {
                    val row = leadingRow()
                    selected = children.single { it.displayName == row.tooltipText?.toString() }
                    parentViewport = viewport()
                    parentChrome = chromeBounds()
                    assertNull(parentChrome[0])
                    assertNull(parentChrome[1])
                    assertNotNull(parentChrome[2])
                    assertEquals(selected.key, anchors.last().second)
                    anchorBoundary = anchors.size
                    assertTrue(row.performClick())
                    assertEquals(listOf(path to selected.key), entered)
                    row.performClick()
                    assertEquals("The masked outgoing row cannot enter twice", 1, entered.size)
                }
                awaitView(scenario) { ready() && pane().committedItems.any { it.key == "folder-navigation-loading" } }
                scenario.onActivity {
                    assertFalse(pane().committedItems.any { it.key.startsWith("folder-node:") || it.pagingIndex >= 0 })
                    assertEquals("Transient loading rows must not expand the parent's chrome", parentChrome, chromeBounds())
                    assertTrue(home.handleBack())
                    assertEquals(Triple(path, 0, selected.key), navigated.single())
                    state = state.copy(folderNavigationLoading = false, folderAnchorKey = selected.key)
                    home.render(state)
                }
                awaitView(scenario) { ready() && viewport() == parentViewport }
                scenario.onActivity {
                    assertEquals("Pending Back restores the same global viewport", parentChrome, chromeBounds())
                    assertTrue("Restoration cannot publish a transient header as the current child anchor",
                        anchors.drop(anchorBoundary).none { it.first == path && it.second == null })
                    assertTrue(leadingRow().performClick())
                    assertEquals(2, entered.size)
                    val childPath = path.copy(segments = path.segments +
                        app.smallthingz.alldoc.state.LibraryFolderSegment(selected.key.uri, selected.displayName))
                    state = state.copy(folderNavigationLoading = false, folderPath = childPath,
                        folderAnchorKey = null, folderChildren = emptyList(), folderEntries = emptyList())
                    home.render(state)
                }
                awaitView(scenario) { ready() && pane().committedItems.any { it.key == "folder-empty" } &&
                    requireNotNull(home.button("Open")).isShown && requireNotNull(home.editText()).isShown }
                scenario.onActivity {
                    val childChrome = chromeBounds()
                    assertNotNull(childChrome[0])
                    assertNotNull(childChrome[1])
                    assertTrue("A genuinely short child may expand its controls",
                        requireNotNull(childChrome[2]).top > requireNotNull(parentChrome[2]).top)
                    state = state.copy(folderEntries = listOf(
                            LibraryEntry.Document(document.copy(id = 101, title = "Child.pdf",
                                uri = "content://home-folders/document/child-pdf")),
                            LibraryEntry.Document(document.copy(id = 102, title = "Slides.pptx",
                                mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                uri = "content://home-folders/document/slides-pptx"))))
                    home.render(state)
                }
                awaitView(scenario) { ready() && pane().committedItems.any { it.key == "document:101" } }
                scenario.onActivity {
                    val items = pane().committedItems
                    assertEquals("The folder section must not repeat its leading Documents category", 1,
                        items.count { it.kind == NativeHomeKind.HEADER && it.title == "Documents" })
                    assertEquals(0, items.count { it.kind == NativeHomeKind.HEADER && it.title == "Presentations" })
                    assertEquals(NativeHomeKind.RECENT, items.single { it.key == "document:102" }.kind)
                    assertEquals(0, items.single { it.key == "document:101" }.pagingIndex)
                    assertEquals(1, items.single { it.key == "document:102" }.pagingIndex)
                    val label = nativeTestViews(pane()).single {
                        it.contentDescription?.toString() == "Current folder: ${selected.displayName}"
                    }
                    assertTrue("The current breadcrumb retains the folder heading",
                        androidx.core.view.ViewCompat.isAccessibilityHeading(label))
                    val ancestor = requireNotNull(home.button("Open folder: Books"))
                    assertTrue(ancestor.performClick())
                    assertEquals(Triple(state.folderPath, 0, selected.key), navigated.last())
                    ancestor.performClick()
                    assertEquals("A masked breadcrumb cannot supersede the accepted navigation", 2, navigated.size)
                    state = state.copy(folderNavigationLoading = false, folderPath = path,
                        folderAnchorKey = selected.key, folderChildren = children,
                        folderEntries = listOf(LibraryEntry.Document(document)))
                    home.render(state)
                }
                awaitView(scenario) { ready() && viewport() == parentViewport }
                scenario.onActivity {
                    assertEquals("Parent Back restores header/search bounds and the list viewport", parentChrome, chromeBounds())
                    assertTrue("Returning to the parent preserves the accepted child until actual layout",
                        anchors.drop(anchorBoundary).none { it.first == path && it.second == null })
                    val stale = leadingRow()
                    val nextSnapshot = snapshot.copy(generation = 8)
                    val nextPath = path.copy(snapshot = nextSnapshot)
                    state = state.copy(folderPath = nextPath, folderAnchorKey = selected.key,
                        folderRoots = listOf(app.smallthingz.alldoc.state.LibraryRoot(snapshot.rootUri, true, 1, nextSnapshot)),
                        folderChildren = children.map { it.copy(snapshotGeneration = 8) })
                    home.render(state)
                    stale.performClick()
                    assertEquals("A row bound to the prior snapshot cannot enter the new scope", 2, entered.size)
                }
                awaitView(scenario) { ready() && viewport() == parentViewport &&
                    pane().committedItems.filter { it.folderChildIndex >= 0 }.all { it.revision == 8L } }
                scenario.onActivity {
                    assertTrue(leadingRow().performClick())
                    assertEquals(3, entered.size)
                    assertEquals(8L, entered.last().first.snapshot.generation)
                    // Complete Back in the same Main turn: the masked list need not
                    // commit and the restored row/offset/chrome may all be unchanged.
                    assertTrue(home.handleBack())
                    state = state.copy(folderNavigationLoading = false, folderAnchorKey = entered.last().second)
                    home.render(state)
                }
                awaitView(scenario) { ready() && viewport() == parentViewport }
                scenario.onActivity { pane().scrollBy(0, -home.context.readerDp(8)) }
                awaitView(scenario) { ready() && requireNotNull(home.button("Open")).isShown &&
                    requireNotNull(home.editText()).isShown }
                scenario.onActivity {
                    assertTrue("A no-op restore must release normal upward-scroll chrome behavior",
                        requireNotNull(chromeBounds()[2]).top > requireNotNull(parentChrome[2]).top)
                    val search = requireNotNull(home.editText())
                    search.showSoftInputOnFocus = false
                    assertTrue(search.requestFocusFromTouch())
                    pane().scrollBy(0, home.context.readerDp(8))
                }
                awaitView(scenario) { ready() }
                scenario.onActivity {
                    assertTrue("Newer search focus remains authoritative", requireNotNull(home.editText()).hasFocus())
                    assertNotNull(chromeBounds()[0])
                    assertNotNull(chromeBounds()[1])
                }
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    lateinit var parent: NativeReaderHomeState
                    lateinit var expected: Pair<String, Int>
                    fun decoratedOffset(row: View): Int {
                        val bounds = android.graphics.Rect()
                        requireNotNull(pane().layoutManager).getDecoratedBoundsWithMargins(row, bounds)
                        return bounds.top - pane().paddingTop
                    }
                    scenario.onActivity {
                        requireNotNull(home.editText()).clearFocus()
                        home.layoutDirection = direction
                        val manager = pane().layoutManager as LinearLayoutManager
                        manager.scrollToPositionWithOffset(1, -home.context.readerDp(24))
                    }
                    awaitView(scenario) { ready() && pane().layoutDirection == direction &&
                        leadingRow().tooltipText?.toString() == "Folder 0" &&
                        decoratedOffset(leadingRow()) == -home.context.readerDp(24) }
                    scenario.onActivity {
                        parent = state
                        val row = leadingRow()
                        val child = parent.folderChildren.filterNotNull().first()
                        expected = requireNotNull(row.tag as? String) to decoratedOffset(row)
                        assertTrue("The leading grouped row crosses the padded start",
                            expected.second < 0 && row.bottom > pane().paddingTop)
                        assertTrue("Raw row top excludes the leading group inset",
                            row.top - pane().paddingTop > expected.second)
                        val parentPath = requireNotNull(parent.folderPath)
                        val enterCount = entered.size
                        assertTrue(row.performClick())
                        assertEquals(listOf(parentPath to child.key), entered.drop(enterCount))
                        state = parent.copy(folderPath = parentPath.copy(segments = parentPath.segments +
                            app.smallthingz.alldoc.state.LibraryFolderSegment(child.key.uri, child.displayName)),
                            folderChildren = emptyList(), folderEntries = emptyList(), folderAnchorKey = null)
                        home.render(state)
                    }
                    awaitView(scenario) { ready() && home.button("Back to parent folder") != null }
                    scenario.onActivity {
                        val backCount = navigated.size
                        assertTrue(home.handleBack())
                        val child = parent.folderChildren.filterNotNull().first()
                        assertEquals(backCount + 1, navigated.size)
                        assertEquals(child.key, navigated.last().third)
                        state = parent.copy(folderAnchorKey = child.key)
                        home.render(state)
                    }
                    awaitView(scenario) {
                        ready() && leadingRow().tag == expected.first && decoratedOffset(leadingRow()) == expected.second
                    }
                }
                lateinit var searchParent: NativeReaderHomeState
                scenario.onActivity {
                    searchParent = state
                    val parentPath = requireNotNull(state.folderPath)
                    val child = state.folderChildren.filterNotNull().first()
                    val childPath = parentPath.copy(segments = parentPath.segments +
                        LibraryFolderSegment(child.key.uri, child.displayName))
                    state = state.copy(folderPath = childPath, folderQuery = "Parent", folderEntries = emptyList(),
                        folderChildren = emptyList(), folderAnchorKey = null)
                    home.render(state)
                }
                awaitView(scenario) { ready() && home.button("Back to parent folder")?.isShown == true }
                scenario.onActivity {
                    val childPath = state.folderPath
                    assertTrue(requireNotNull(home.button("Back to parent folder")).performClick())
                    assertEquals(Triple(childPath, 0, null), navigated.last())
                    state = searchParent.copy(folderQuery = state.folderQuery, folderAnchorKey = null,
                        folderChildrenRefresh = LoadState.Loading)
                    home.render(state)
                }
                awaitView(scenario) {
                    val rows = pane().committedItems
                    ready() && state.folderQuery == "Parent" && !pane().hasPendingAdapterUpdates() &&
                        rows.none { it.folderChildIndex >= 0 } &&
                        nativeTestViews(pane()).any { it.tag == "document:1" && it.isShown }
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun pagingStatusChangesRetainLibraryDocumentAndPlaceholderRows() {
        launchReaderTestActivity().use { scenario -> scenario.onActivity { activity ->
            val home = NativeReaderHome(activity)
            try {
                val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                    Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
                val document = LibraryEntry.Document(LibraryDocument(1, "saved-pdf", "Guide.pdf", "application/pdf",
                    10, "content://test/guide", 1, 1))
                val state = NativeReaderHomeState(colors = colors, entries = listOf(document, null), libraryScanning = true)
                val field = NativeReaderHome::class.java.getDeclaredField("displayedLibrary").apply { isAccessible = true }
                fun rows(value: NativeReaderHomeState): List<NativeHomeItem> {
                    home.render(value)
                    @Suppress("UNCHECKED_CAST")
                    return field.get(home) as List<NativeHomeItem>
                }
                val original = rows(state)
                val loading = rows(state.copy(append = LoadState.Loading))
                assertEquals(listOf(document.key, "placeholder-1", "library-appending"), loading.map { it.key })
                assertSame(original[0], loading[0]); assertSame(original[1], loading[1])
                val error = LoadState.Error(IllegalStateException("test page failure"))
                val retry = rows(state.copy(prepend = error, append = error))
                assertEquals(listOf("library-prepend-error", document.key, "placeholder-1", "library-append-error"), retry.map { it.key })
                assertSame(original[0], retry[1]); assertSame(original[1], retry[2])
                val settled = rows(state)
                assertEquals(original, settled)
                assertSame(original[0], settled[0]); assertSame(original[1], settled[1])
                val updated = rows(state.copy(currentHash = document.value.hash, append = LoadState.Loading))
                assertNotSame(original[0], updated[0])
                assertTrue(updated[0].featured)
            } finally { home.release() }
        } }
    }

    @Test fun libraryPrependRetryChecksItsErrorOnEnter() =
        checkLibraryPagingRetry(prepend = true, keyboard = true)

    @Test fun libraryAppendRetryChecksItsErrorOnEnter() =
        checkLibraryPagingRetry(prepend = false, keyboard = true)

    @Test fun libraryPrependRetryChecksItsErrorOnAccessibilityClick() =
        checkLibraryPagingRetry(prepend = true, keyboard = false)

    @Test fun libraryAppendRetryChecksItsErrorOnAccessibilityClick() =
        checkLibraryPagingRetry(prepend = false, keyboard = false)

    private fun checkLibraryPagingRetry(prepend: Boolean, keyboard: Boolean) {
        val earlier = "library-prepend-error"
        val later = "library-append-error"
        val target = if (prepend) earlier else later
        val opposite = if (prepend) later else earlier
        val name = if (prepend) "Retry earlier documents" else "Retry loading more documents"
        val document = LibraryEntry.Document(LibraryDocument(1, "guide", "Guide.pdf", "application/pdf",
            10, "content://test/guide", 1, 1))
        val failure = LoadState.Error(IllegalStateException("Page failed"))
        val initial = NativeReaderHomeState(entries = listOf(document), prepend = failure, append = failure,
            libraryAccessGranted = true, colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE))
        val initialKeys = listOf(earlier, document.key, later)
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            var retries = 0
            scenario.onActivity { activity -> home = NativeReaderHome(activity) }
            try {
                scenario.onActivity { activity ->
                    home.onRetry = { retries++ }
                    home.restoreHomeState(Bundle().apply { putInt("tab", 1) })
                    home.render(initial)
                    activity.setContentView(home)
                    library = home.nativeHomeSection(1)
                }
                fun initialLayoutReady() = library.hasWindowFocus() && library.isPointerInputAdmitted &&
                    nativeHomeBounds(library) != null && !home.isLayoutRequested && !library.isLayoutRequested &&
                    !library.isComputingLayout && !library.hasPendingAdapterUpdates() &&
                    library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                    library.committedItems.map { it.key } == initialKeys
                for (own in listOf(LoadState.Loading, LoadState.NotLoading(false), failure)) {
                    val live = own is LoadState.Error
                    val other = if (live) LoadState.NotLoading(false) else failure
                    val next = if (prepend) initial.copy(prepend = own, append = other)
                        else initial.copy(prepend = other, append = own)
                    scenario.onActivity { home.render(initial) }
                    awaitView(scenario) { initialLayoutReady() }
                    scenario.onActivity {
                        val position = library.committedItems.indexOfFirst { it.key == target }
                        library.scrollToPosition(position)
                    }
                    awaitView(scenario) {
                        initialLayoutReady() &&
                            library.findViewHolderForAdapterPosition(initialKeys.indexOf(target))?.itemView
                                ?.findViewWithTag<View>("document-primary-action")?.let { nativeHomeBounds(it) } != null
                    }
                    lateinit var replacement: List<NativeHomeItem>
                    scenario.onActivity { activity ->
                        val original = library.committedItems
                        val position = original.indexOfFirst { it.key == target }
                        val item = original[position]
                        val holder = requireNotNull(library.findViewHolderForAdapterPosition(position))
                        val row = holder.itemView
                        val button = requireNotNull(row.findViewWithTag<View>("document-primary-action"))
                        assertEquals(name, button.contentDescription)
                        assertEquals(0, retries)

                        // The new projection is submitted now. Its diff cannot commit during this main turn.
                        home.render(next)
                        replacement = library.updatePreviews { it.bitmap }
                        val keys = replacement.map { it.key }
                        assertTrue(document.key in keys)
                        assertEquals(live, target in keys)
                        assertEquals(!live, opposite in keys)

                        if (keyboard) {
                            assertTrue(nativeTestRequestFocus(button))
                            assertSame(button, activity.currentFocus)
                        }
                        assertTrue(library.isPointerInputAdmitted)
                        assertSame(original, library.committedItems)
                        assertEquals(position, holder.bindingAdapterPosition)
                        assertSame(item, library.committedItems[holder.bindingAdapterPosition])
                        assertTrue(item.enabled)
                        assertSame(holder, library.findViewHolderForAdapterPosition(position))
                        assertSame(row, library.findContainingItemView(button))
                        assertEquals(target, row.tag)
                        assertSame(button, row.findViewWithTag<View>("document-primary-action"))
                        assertTrue(row.isEnabled && nativeHomeBounds(row) != null)
                        assertTrue(button.isEnabled && nativeHomeBounds(button) != null)

                        if (keyboard) {
                            // Start the press after render and focus restoration, on the retained button.
                            val down = SystemClock.uptimeMillis()
                            fun enter(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action,
                                KeyEvent.KEYCODE_ENTER, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                                InputDevice.SOURCE_KEYBOARD)
                            assertTrue(activity.dispatchKeyEvent(enter(KeyEvent.ACTION_DOWN)))
                            assertSame(button, activity.currentFocus)
                            assertTrue(activity.dispatchKeyEvent(enter(KeyEvent.ACTION_UP)))
                        } else {
                            val node = button.createAccessibilityNodeInfo()
                            try {
                                assertEquals(name, node.contentDescription?.toString())
                                assertTrue(node.isEnabled && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                            } finally { @Suppress("DEPRECATION") node.recycle() }
                            assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        }
                        assertEquals("$target after $own", if (live) 1 else 0, retries)
                    }
                    awaitView(scenario) { library.committedItems == replacement && !library.hasPendingAdapterUpdates() }
                    scenario.onActivity { assertEquals(if (live) 1 else 0, retries) }
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun previewOnlyUpdatesKeepOtherProjectionsAndRetainedRowOwnership() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val allDocuments = (0 until 192).map { index -> LibraryEntry.Document(LibraryDocument(
                index.toLong() + 1, "owned-preview-$index", "Preview $index.pdf", "application/pdf", 10,
                "content://owned-preview/document/$index", 1, 1)) }
            val documents = allDocuments.take(144)
            val nextWindow = allDocuments.drop(48)
            val red = android.graphics.Bitmap.createBitmap(24, 32, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val blue = android.graphics.Bitmap.createBitmap(24, 32, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val recents = (1L..3L).map { id -> StoredDocument("owned-recent-preview-$id",
                DocumentMetadata("Recent $id.pdf", "application/pdf", 10), DocumentState(), id) }
            var state = NativeReaderHomeState(colors = colors, recent = recents, libraryAccessGranted = true,
                entries = documents, refresh = LoadState.NotLoading(true), append = LoadState.NotLoading(true),
                libraryScanning = true, libraryScanProgress = app.smallthingz.alldoc.sources.LibraryScanProgress(visited = 100))
            fun cover(document: LibraryDocument, bitmap: android.graphics.Bitmap) = LibraryCover(document.revision, document.hash, document.mimeType, bitmap)
            val opened = mutableListOf<LibraryDocument>()
            val pagingAccesses = mutableListOf<Int>()
            val libraryProjection = NativeReaderHome::class.java.getDeclaredField("displayedLibrary").apply { isAccessible = true }
            val recentProjection = NativeReaderHome::class.java.getDeclaredField("displayedRecent").apply { isAccessible = true }
            lateinit var home: NativeReaderHome
            fun pane() = home.nativeHomeSection(1)
            fun settled() = !home.isLayoutRequested && !pane().isLayoutRequested && !pane().isComputingLayout &&
                pane().isPointerInputAdmitted && pane().childCount > 0
            fun row(key: String) = requireNotNull(nativeTestViews(pane()).firstOrNull { it.tag == key })
            fun viewport(): Pair<String, Int> {
                val manager = requireNotNull(pane().layoutManager)
                val child = (0 until pane().childCount).map(pane()::getChildAt)
                    .filter { manager.getDecoratedBottom(it) > pane().paddingTop }
                    .minByOrNull { pane().getChildAdapterPosition(it) }
                return requireNotNull(child?.tag as? String) to (manager.getDecoratedTop(requireNotNull(child)) - pane().paddingTop)
            }
            fun coverColor(view: View): Int {
                val cover = requireNotNull(nativeTestViews(view).firstOrNull { it.tag == "document-cover" })
                val image = android.graphics.Bitmap.createBitmap(cover.width, cover.height, android.graphics.Bitmap.Config.ARGB_8888)
                return try {
                    cover.draw(android.graphics.Canvas(image))
                    image.getPixel(image.width / 2, image.height / 2)
                } finally { image.recycle() }
            }
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    onLibrary = { opened += it }
                    onPagingAccess = { pagingAccesses += it }
                    render(state)
                    restoreHomeState(Bundle().apply { putInt("tab", 1) })
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * density).toInt(), (600 * density).toInt()))
                })
            }
            try {
                awaitView(scenario) { settled() && pane().committedItems.size == documents.size }
                scenario.onActivity { requireNotNull(pane().layoutManager).scrollToPosition(80) }
                awaitView(scenario) { settled() && viewport().first.let { first -> nextWindow.any { it.key == first } } }
                scenario.onActivity {
                    row(viewport().first).requestFocus()
                    home.render(state)
                }
                awaitView(scenario) { settled() }
                lateinit var key: String
                lateinit var target: LibraryEntry.Document
                lateinit var committedLibrary: List<NativeHomeItem>
                lateinit var retainedRow: View
                lateinit var retainedTitle: TextView
                lateinit var before: Pair<String, Int>
                lateinit var others: List<List<NativeHomeItem>>
                scenario.onActivity {
                    before = viewport()
                    key = before.first
                    target = documents.single { it.key == key }
                    committedLibrary = pane().committedItems
                    retainedRow = row(key)
                    retainedTitle = requireNotNull(nativeTestViews(retainedRow).filterIsInstance<TextView>().firstOrNull { it.tag == "document-title" })
                    others = listOf(home.nativeHomeSection(0).committedItems, home.nativeHomeSection(2).committedItems)
                    state = state.copy(libraryPreviews = mapOf(target.value.id to cover(target.value, red)))
                    home.render(state)
                    assertFalse("Bitmap-only delivery must not request a Home layout", home.isLayoutRequested)
                    assertSame(others[0], home.nativeHomeSection(0).committedItems)
                    assertSame(others[1], home.nativeHomeSection(2).committedItems)
                }
                awaitView(scenario) { settled() && coverColor(row(key)) == Color.RED }
                scenario.onActivity {
                    assertSame(retainedRow, row(key))
                    assertSame(committedLibrary, pane().committedItems)
                    assertEquals(Color.RED, coverColor(retainedRow))
                    assertEquals(before, viewport())
                    assertTrue(retainedRow.hasFocus())
                    retainedRow.performClick()
                    assertEquals(listOf(target.value), opened)
                    val titleLayout = retainedTitle.layout
                    state = state.copy(libraryPreviews = mapOf(target.value.id to cover(target.value, blue)),
                        libraryScanProgress = requireNotNull(state.libraryScanProgress).copy(visited = 101))
                    home.render(state)
                    assertFalse("A cover and scan count in one bind must not request a Home layout", home.isLayoutRequested)
                    assertSame("The title is not rebound for pixels", titleLayout, retainedTitle.layout)
                    assertTrue(nativeTestViews(home).filterIsInstance<TextView>().any {
                        it.text.toString() == "Discovering documents · 101 file entries seen"
                    })
                }
                awaitView(scenario) { settled() && coverColor(row(key)) == Color.BLUE }
                scenario.onActivity {
                    assertSame(retainedRow, row(key))
                    assertSame(committedLibrary, pane().committedItems)
                    assertEquals(Color.BLUE, coverColor(retainedRow))
                    val committed = (0..2).map { home.nativeHomeSection(it).committedItems }
                    state = state.copy()
                    home.render(state)
                    assertFalse("An equivalent route bind must not request a Home layout", home.isLayoutRequested)
                    for (index in 0..2) assertSame(committed[index], home.nativeHomeSection(index).committedItems)
                    assertEquals(before, viewport())
                    retainedRow.performClick()
                    assertEquals(listOf(target.value, target.value), opened)
                    val projectedRows = libraryProjection.get(home)
                    home.render(state)
                    assertTrue("A local render must apply presentation work", home.isLayoutRequested)
                    assertSame("Presentation-only work keeps the populated Library projection", projectedRows, libraryProjection.get(home))
                }
                awaitView(scenario) {
                    val projected = recentProjection.get(home) as List<*>
                    settled() && home.nativeHomeSection(0).committedItems.getOrNull(1) === projected.getOrNull(1)
                }
                scenario.onActivity {
                    val projectedRecents = recentProjection.get(home)
                    // The explicit local render above may legitimately replace the submitted list.
                    others = listOf(home.nativeHomeSection(0).committedItems, home.nativeHomeSection(2).committedItems)
                    val appended = LibraryEntry.Document(documents.last().value.copy(
                        id = 281L, hash = "owned-preview-280", title = "Preview 280.pdf", uri = "content://owned-preview/document/280"))
                    val projectedRows = libraryProjection.get(home)
                    state = state.copy(entries = documents + appended)
                    home.render(state)
                    assertNotSame("A new paging window still replaces the Library projection", projectedRows, libraryProjection.get(home))
                    assertSame("Library membership does not rebuild the hidden grouped Recents projection",
                        projectedRecents, recentProjection.get(home))
                }
                awaitView(scenario) { settled() && pane().committedItems.size == documents.size + 1 }
                lateinit var titleLayoutBeforeDrop: android.text.Layout
                scenario.onActivity {
                    assertSame(retainedRow, row(key))
                    assertEquals(before, viewport())
                    titleLayoutBeforeDrop = retainedTitle.layout
                    pagingAccesses.clear()
                    state = state.copy(entries = nextWindow)
                    home.render(state)
                    assertEquals("A surviving cover remains painted before its new index commits", Color.BLUE, coverColor(retainedRow))
                }
                awaitView(scenario) {
                    settled() && pane().committedItems.getOrNull(nextWindow.indexOf(target))?.key == key &&
                        nextWindow.indexOf(target) in pagingAccesses
                }
                scenario.onActivity {
                    assertSame(retainedRow, row(key))
                    assertTrue(retainedRow.hasFocus())
                    assertSame("A pure index move keeps the title layout", titleLayoutBeforeDrop, retainedTitle.layout)
                    assertEquals(before, viewport())
                    assertEquals(Color.BLUE, coverColor(retainedRow))
                    // Reverse scrolling prepends the original page and drops the trailing page.
                    pagingAccesses.clear()
                    state = state.copy(entries = documents)
                    home.render(state)
                    assertEquals(Color.BLUE, coverColor(retainedRow))
                }
                awaitView(scenario) {
                    settled() && pane().committedItems.getOrNull(documents.indexOf(target))?.key == key &&
                        documents.indexOf(target) in pagingAccesses
                }
                scenario.onActivity {
                    assertSame(retainedRow, row(key))
                    assertTrue(retainedRow.hasFocus())
                    assertSame(titleLayoutBeforeDrop, retainedTitle.layout)
                    assertEquals(before, viewport())
                    assertEquals(Color.BLUE, coverColor(retainedRow))
                    committedLibrary = pane().committedItems
                    pagingAccesses.clear()
                    state = state.copy(libraryPreviews = emptyMap())
                    home.render(state)
                    assertFalse(home.isLayoutRequested)
                }
                awaitView(scenario) { settled() && coverColor(row(key)) != Color.BLUE }
                scenario.onActivity {
                    assertSame(committedLibrary, pane().committedItems)
                    assertFalse("A cover-only update after paging append must not bind the visible item again",
                        documents.indexOf(target) in pagingAccesses)
                    assertNotEquals(Color.BLUE, coverColor(retainedRow))
                    assertNotEquals(Color.RED, coverColor(retainedRow))
                    retainedRow.performClick()
                    assertEquals(listOf(target.value, target.value, target.value), opened)
                    assertEquals(before, viewport())
                    assertSame(others[0], home.nativeHomeSection(0).committedItems)
                    assertSame(others[1], home.nativeHomeSection(2).committedItems)
                    // Equal size does not preserve source identity or geometry. A preview delivered
                    // while this structural diff is pending must not resurrect its departed owner.
                    val replacement = target.value.copy(id = 999, hash = "replacement-preview", title = "Replacement.pptx",
                        mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation", revision = 2)
                    state = state.copy(entries = documents.map { if (it.key == key) LibraryEntry.Document(replacement) else it })
                    home.render(state)
                    assertTrue("A changed source/format still uses the complete layout path", home.isLayoutRequested)
                    retainedRow.performClick()
                    assertEquals("A retired state owner cannot open during a pending diff", 3, opened.size)
                    state = state.copy(libraryPreviews = mapOf(target.value.id to cover(target.value, blue), replacement.id to cover(replacement, red)))
                    home.render(state)
                }
                awaitView(scenario) { settled() && pane().committedItems.any { it.title == "Replacement.pptx" } }
                scenario.onActivity {
                    assertFalse(pane().committedItems.any { it.key == key })
                    val item = pane().committedItems.single { it.title == "Replacement.pptx" }
                    assertEquals(16f / 9f, item.aspect, .001f)
                    val replacementRow = row(item.key)
                    assertEquals(Color.RED, coverColor(replacementRow))
                    assertTrue(replacementRow.contentDescription.toString().contains("Presentation"))
                    replacementRow.performClick()
                    assertEquals(4, opened.size)
                    assertEquals(999L, opened.last().id)
                    val recent = home.nativeHomeSection(0).committedItems
                    assertEquals("recent-heading", recent.first().key)
                    assertEquals(listOf(NativeRecentGroup.FIRST, NativeRecentGroup.MIDDLE, NativeRecentGroup.LAST),
                        recent.filter { it.kind == NativeHomeKind.RECENT }.map { it.recentGroup })
                    state = state.copy(previews = mapOf(recents[1].hash to blue))
                    home.render(state)
                    assertFalse("Recents cover delivery must not request a Home layout", home.isLayoutRequested)
                }
                awaitView(scenario) { home.nativeHomeSection(0).committedItems.any { it.key == recents[1].hash && it.bitmap === blue } }
                scenario.onActivity {
                    val recent = home.nativeHomeSection(0).committedItems
                    assertEquals("recent-heading", recent.first().key)
                    assertEquals(recents.map { it.hash }, recent.filter { it.kind == NativeHomeKind.RECENT }.map { it.key })
                    assertEquals(listOf(NativeRecentGroup.FIRST, NativeRecentGroup.MIDDLE, NativeRecentGroup.LAST),
                        recent.filter { it.kind == NativeHomeKind.RECENT }.map { it.recentGroup })
                    pagingAccesses.clear()
                    state = state.copy(colors = colors.copy(text = Color.MAGENTA), libraryPreviews = mapOf(999L to LibraryCover(2, "replacement-preview", "application/vnd.openxmlformats-officedocument.presentationml.presentation", blue)))
                    home.render(state)
                }
                awaitView(scenario) {
                    settled() && coverColor(row("document:999")) == Color.BLUE
                }
                scenario.onActivity {
                    val replacement = row("document:999")
                    val title = requireNotNull(nativeTestViews(replacement).filterIsInstance<TextView>()
                        .firstOrNull { it.tag == "document-title" })
                    assertEquals(Color.MAGENTA, title.currentTextColor)
                    assertEquals(Color.BLUE, coverColor(replacement))
                    assertTrue("A changed palette still binds the visible item", documents.indexOf(target) in pagingAccesses)
                    val updated = (state.entries[documents.indexOf(target)] as LibraryEntry.Document).value.copy(
                        revision = 3, hash = "new-content")
                    state = state.copy(entries = state.entries.map { if (it?.key == "document:999") LibraryEntry.Document(updated) else it })
                    home.render(state)
                }
                awaitView(scenario) {
                    settled() && pane().committedItems.any { it.key == "document:999" && it.revision == 3L }
                }
                scenario.onActivity {
                    assertNotEquals("A previous revision's cover cannot transfer to the same id", Color.BLUE,
                        coverColor(row("document:999")))
                    pane().setItemViewCacheSize(20)
                    requireNotNull(pane().layoutManager).scrollToPosition(0)
                }
                awaitView(scenario) { settled() && (0 until pane().childCount).none { pane().getChildAt(it).tag == "document:999" } }
                scenario.onActivity {
                    val updated = (state.entries[documents.indexOf(target)] as LibraryEntry.Document).value
                    val committed = pane().committedItems
                    state = state.copy(libraryPreviews = mapOf(updated.id to cover(updated, red)))
                    home.render(state)
                    assertSame(committed, pane().committedItems)
                    requireNotNull(pane().layoutManager).scrollToPosition(documents.indexOf(target))
                }
                awaitView(scenario) {
                    settled() && (0 until pane().childCount).any { pane().getChildAt(it).tag == "document:999" } &&
                        coverColor(row("document:999")) == Color.RED
                }
                scenario.onActivity {
                    val recent = state.recent.first()
                    state = state.copy(recent = listOf(recent.copy(state = recent.state.copy(visiblePage = 2))) + state.recent.drop(1),
                        entries = state.entries + LibraryEntry.Document(documents.last().value.copy(id = 1000L)))
                    home.render(state)
                }
                awaitView(scenario) {
                    home.nativeHomeSection(0).committedItems.any { it.key == recents.first().hash && it.progressLabel == "Saved page 3" }
                }
            } finally {
                scenario.onActivity { home.release() }
                red.recycle(); blue.recycle()
            }
        }
    }

    @Test fun scanCountsKeepSettledCollectionsAndSameCountContentChangesStillRender() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val documents = (0 until 20).map { index -> LibraryEntry.Document(LibraryDocument(
                index.toLong() + 1, null, "Document $index.txt", "text/plain", 10,
                "content://owned-scan/document/$index", 1, 1)) }
            var state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                entries = documents, refresh = LoadState.NotLoading(true), append = LoadState.NotLoading(true),
                folderRoots = listOf(app.smallthingz.alldoc.state.LibraryRoot("content://owned-scan/tree/root", true, 20)),
                libraryScanning = true,
                libraryScanProgress = app.smallthingz.alldoc.sources.LibraryScanProgress(visited = 100, indexed = 5))
            lateinit var home: NativeReaderHome
            fun pane() = home.nativeHomeSection(1)
            fun settled() = !home.isLayoutRequested && !pane().isLayoutRequested && !pane().isComputingLayout &&
                pane().isPointerInputAdmitted && pane().childCount > 0
            fun viewport(): Pair<String, Int> {
                val manager = pane().layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager
                val index = requireNotNull(manager.findFirstVisibleItemPositions(null)
                    .filter { it != androidx.recyclerview.widget.RecyclerView.NO_POSITION }.minOrNull())
                val row = requireNotNull(manager.findViewByPosition(index))
                return requireNotNull(row.tag as? String) to (manager.getDecoratedTop(row) - pane().paddingTop)
            }
            scenario.onActivity { activity ->
                home = NativeReaderHome(activity).apply {
                    render(state)
                    restoreHomeState(Bundle().apply { putInt("tab", 1) })
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    addView(home, FrameLayout.LayoutParams((360 * density).toInt(), (600 * density).toInt()))
                })
            }
            try {
                awaitView(scenario) { settled() && pane().committedItems.count { it.kind == NativeHomeKind.COVER } == documents.size }
                scenario.onActivity { requireNotNull(pane().layoutManager).scrollToPosition(4) }
                awaitView(scenario) { settled() && viewport().first != documents.first().key }
                // Establish the normal presentation after the real size and input owner settle.
                scenario.onActivity { home.render(state) }
                awaitView(scenario) { settled() }
                lateinit var before: Pair<String, Int>
                lateinit var projections: List<List<NativeHomeItem>>
                scenario.onActivity {
                    before = viewport()
                    projections = (0..2).map { home.nativeHomeSection(it).committedItems }
                    state = state.copy(libraryScanProgress = requireNotNull(state.libraryScanProgress).copy(visited = 101, indexed = 6))
                    home.render(state)
                    assertFalse("A counter-only update must not request another collection layout", home.isLayoutRequested)
                    for (index in 0..2) assertSame(projections[index], home.nativeHomeSection(index).committedItems)
                    assertTrue(nativeTestViews(home).filterIsInstance<TextView>().any {
                        it.text.toString() == "Discovering documents · 101 file entries seen"
                    })
                }
                awaitView(scenario) { settled() }
                scenario.onActivity {
                    assertEquals(before, viewport())
                    for (index in 0..2) assertSame(projections[index], home.nativeHomeSection(index).committedItems)
                    for (refresh in listOf(LoadState.Loading, LoadState.NotLoading(true))) {
                        state = state.copy(refresh = refresh)
                        home.render(state)
                        assertFalse("A populated scan is busy across non-error refresh changes", home.isLayoutRequested)
                        for (index in 0..2) assertSame(projections[index], home.nativeHomeSection(index).committedItems)
                        assertEquals(before, viewport())
                    }
                    state = state.copy(refresh = LoadState.Error(IllegalStateException("Owned refresh failure")))
                    home.render(state)
                    assertTrue(nativeTestViews(home).filterIsInstance<TextView>().any {
                        it.text.toString() == "Library results couldn't be updated."
                    })
                    state = state.copy(refresh = LoadState.NotLoading(true))
                    home.render(state)
                    val changed = documents.mapIndexed { index, entry ->
                        if (index == 4) LibraryEntry.Document(entry.value.copy(title = "Renamed visible document.txt", revision = 2)) else entry
                    }
                    state = state.copy(entries = changed,
                        libraryScanProgress = requireNotNull(state.libraryScanProgress).copy(visited = 102))
                    home.render(state)
                }
                awaitView(scenario) { settled() && pane().committedItems.any { it.title == "Renamed visible document.txt" } }
                scenario.onActivity {
                    assertEquals(documents.size, pane().committedItems.count { it.kind == NativeHomeKind.COVER })
                    assertNotSame("Equal item counts do not make changed content reusable", projections[1], pane().committedItems)
                    // Reconcile the actual settled presentation before comparing the next data-only update.
                    home.render(state)
                }
                awaitView(scenario) { settled() }
                scenario.onActivity {
                    val folders = home.nativeHomeSection(2)
                    // An unchanged bitmap lookup exposes the latest submission without waiting for its diff.
                    val hidden = folders.updatePreviews { it.bitmap }
                    state = state.copy(append = LoadState.Error(IllegalStateException("Owned append failure")),
                        libraryScanProgress = requireNotNull(state.libraryScanProgress).copy(visited = 103))
                    home.render(state)
                    assertSame("A Library-only append update keeps the hidden Folders projection", hidden,
                        folders.updatePreviews { it.bitmap })
                }
                awaitView(scenario) { settled() && pane().committedItems.any { it.key == "library-append-error" } }
                scenario.onActivity {
                    assertEquals(1, home.saveHomeState().getInt("tab"))
                    val folders = home.nativeHomeSection(2)
                    val hidden = folders.updatePreviews { it.bitmap }
                    state = state.copy(selectedFolderRoot = state.folderRoots.single().uri,
                        folderNavigationError = "Owned folder navigation failure")
                    home.render(state)
                    assertNotSame(hidden, folders.updatePreviews { it.bitmap })
                    assertTrue(requireNotNull(home.button("Folders")).performClick())
                }
                awaitView(scenario) { home.nativeHomeSection(2).let { folders ->
                    folders.isPointerInputAdmitted && folders.committedItems.any { it.key == "folder-navigation-error" }
                } }
                scenario.onActivity {
                    state = state.copy(folderNavigationError = null, folderEntries = documents)
                    home.render(state)
                }
                awaitView(scenario) { home.nativeHomeSection(2).committedItems.let { rows ->
                    rows.any { it.key == documents.first().key } && rows.none { it.key == "folder-navigation-error" }
                } }
                var retries = 0
                scenario.onActivity {
                    home.onFolderRetry = { retries++ }
                    state = state.copy(folderRefresh = LoadState.Error(IllegalStateException("Owned folder refresh failure")))
                    home.render(state)
                }
                awaitView(scenario) {
                    val folders = home.nativeHomeSection(2)
                    folders.isPointerInputAdmitted && folders.committedItems.any { it.key == documents.first().key } &&
                        home.button("Retry folder documents")?.isShown == true
                }
                scenario.onActivity {
                    val retry = requireNotNull(home.button("Retry folder documents"))
                    assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals("Retry must reach the active folder document query", 1, retries)
                    state = state.copy(folderRefresh = LoadState.NotLoading(true))
                    home.render(state)
                    retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                    assertEquals("The old Retry cannot target a recovered query", 1, retries)
                    state = state.copy(folderPrepend = LoadState.Error(FolderDocumentLoadFailure("folder-1:", IllegalStateException())))
                    home.render(state)
                }
                fun prependRetry() = nativeTestViews(home.nativeHomeSection(2)).firstOrNull {
                    (it.tag as? String)?.startsWith("folder-prepend-error:folder-1:") == true
                }?.button("Retry")
                awaitView(scenario) { prependRetry()?.isShown == true }
                scenario.onActivity {
                    val retry = requireNotNull(prependRetry())
                    assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(2, retries)
                    state = state.copy(folderPrepend = LoadState.Error(FolderDocumentLoadFailure("folder-2:", IllegalStateException())))
                    home.render(state)
                    retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                    assertEquals("The old edge Retry cannot target the replacement request's error", 2, retries)
                    state = state.copy(folderPrepend = LoadState.NotLoading(true))
                    home.render(state)
                }
                awaitView(scenario) { home.nativeHomeSection(2).committedItems.let { rows ->
                    rows.any { it.key == documents.first().key } && rows.none { it.key.startsWith("folder-refresh-error:") }
                } }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun narrowLargeScanStatusKeepsExactCountsAndDefersGeometryAcrossPointer() {
        launchReaderTestActivity().use { scenario ->
            val colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)
            val documents = (1L..40L).map { id -> LibraryEntry.Document(LibraryDocument(
                id, null, "Document $id.txt", "text/plain", 10, "content://owned-narrow-scan/$id", 1, 1)) }
            val start = app.smallthingz.alldoc.sources.LibraryScanProgress(visited = 11)
            var state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true,
                entries = documents, libraryScanning = true, libraryScanProgress = start)
            lateinit var home: NativeReaderHome
            lateinit var status: TextView
            lateinit var focusedRow: View
            var focusedTop = 0
            var initialHeight = 0
            fun pane() = home.nativeHomeSection(1)
            fun settled() = !home.isLayoutRequested && !pane().isLayoutRequested && !pane().isComputingLayout &&
                pane().isPointerInputAdmitted && pane().childCount > 0
            fun screenTop(view: View) = IntArray(2).also(view::getLocationOnScreen)[1]
            scenario.onActivity { activity ->
                val config = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val context = activity.createConfigurationContext(config)
                home = NativeReaderHome(context).apply {
                    render(state)
                    restoreHomeState(Bundle().apply { putInt("tab", 1) })
                }
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(context.readerDp(240), ViewGroup.LayoutParams.MATCH_PARENT))
                })
                status = nativeTestViews(home).filterIsInstance<TextView>().single {
                    it.text.toString() == "Discovering documents · 11 file entries seen"
                }
            }
            try {
                awaitView(scenario) { settled() }
                scenario.onActivity { requireNotNull(pane().layoutManager).scrollToPosition(10) }
                awaitView(scenario) { settled() && pane().canScrollVertically(-1) }
                scenario.onActivity {
                    val manager = requireNotNull(pane().layoutManager)
                    focusedRow = (0 until pane().childCount).asSequence().map(pane()::getChildAt).first {
                        it.isFocusable && manager.getDecoratedTop(it) >= pane().paddingTop + home.context.readerDp(64) &&
                            manager.getDecoratedBottom(it) <= pane().height - pane().paddingBottom
                    }
                    assertTrue(focusedRow.requestFocus())
                }
                awaitView(scenario) { settled() && focusedRow.hasFocus() }
                scenario.onActivity {
                    focusedTop = screenTop(focusedRow)
                    initialHeight = status.height
                    val content = pane().parent as ViewGroup
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            pane().left + pane().width / 2f, pane().top + pane().height / 2f, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        try { assertTrue(content.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN)
                    state = state.copy(libraryScanProgress = start.copy(visited = 12))
                    home.render(state)
                    assertEquals("Discovering documents · 12 file entries seen", status.text.toString())
                    assertEquals(initialHeight, status.height)
                    state = state.copy(libraryScanning = false, libraryScanProgress = start.copy(visited = Long.MAX_VALUE,
                        skipped = Long.MAX_VALUE - 1, phase = app.smallthingz.alldoc.sources.LibraryScanPhase.FINISHED))
                    home.render(state)
                    assertEquals("Discovering documents · 12 file entries seen", status.text.toString())
                    assertEquals(focusedTop, screenTop(focusedRow))
                    send(MotionEvent.ACTION_CANCEL)
                }
                awaitView(scenario) { settled() && status.text.toString().startsWith("Scan incomplete") }
                scenario.onActivity {
                    assertEquals("Scan incomplete · 9223372036854775807 file entries seen · 9223372036854775806 skipped",
                        status.text.toString())
                    assertTrue(status.height > initialHeight)
                    assertTrue(status.lineCount > 2)
                    assertEquals(status.length(), status.layout.getLineEnd(status.lineCount - 1))
                    for (line in 0 until status.lineCount) assertEquals(0, status.layout.getEllipsisCount(line))
                    assertEquals(status.layout.height + status.paddingTop + status.paddingBottom, status.height)
                    assertTrue(focusedRow.hasFocus())
                    assertEquals(focusedTop, screenTop(focusedRow))
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun homeNavigationKeepsWholeLabelsAt240dpNormalText() = checkNarrowHomeNavigation(240, 1f)
    @Test fun homeNavigationKeepsWholeLabelsAt240dpLargeText() {
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        if (nonce == null) {
            checkNarrowHomeNavigation(240, 2f)
            return
        }
        check(Build.VERSION.SDK_INT >= 29) { "Home window evidence requires API 29+ frame commit" }
        require(nonce.matches(Regex("[0-9a-f]{32}"))) { "Home evidence requires a fresh 32-digit lowercase hexadecimal nonce" }
        require(listOf("listener", "alldocDisplayId", "alldocNonce", "alldocHeadless", "alldocOrdinaryFullscreen",
            "alldocOrdinaryCallerPackage", "alldocExampleExtensions").none(args::containsKey))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.cacheDir, "home-narrow-$nonce")
        check(directory.mkdir()) { "Home evidence directory already exists or cannot be created" }
        val evidence = NarrowHomeEvidence(directory, nonce)
        var failure: Throwable? = null
        try {
            for (heightDp in listOf(320, 280)) checkNarrowHomeNavigation(240, heightDp, 2f, evidence)
            assertEquals(3, evidence.captures.length())
            evidence.receipt.put("status", "passed")
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            try {
                val report = evidence.receipt.toString()
                val output = File(directory, "receipt.json")
                check(output.createNewFile())
                output.writeText(report + "\n")
                // Status 2 is a diagnostic and does not add a JUnit completion to the legacy runner.
                instrumentation.sendStatus(2, Bundle().apply { putString("stream", "ALLDOC_HOME_NARROW_PNG $report\n") })
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
        }
    }
    @Test fun homeNavigationKeepsWholeLabelsAt280dpNormalText() = checkNarrowHomeNavigation(280, 1f)
    @Test fun homeNavigationKeepsWholeLabelsAt280dpLargeText() = checkNarrowHomeNavigation(280, 2f)
    @Test fun homeNavigationKeepsWholeLabelsAt320dpNormalText() = checkNarrowHomeNavigation(320, 1f)
    @Test fun homeNavigationKeepsWholeLabelsAt320dpLargeText() = checkNarrowHomeNavigation(320, 2f)

    @Test fun homeNavigationViewportBoundsIgnoreOwnScrollAndRetainAncestorClipping() {
        launchReaderTestActivity().use { scenario ->
            lateinit var clippingParent: FrameLayout
            lateinit var viewport: android.widget.HorizontalScrollView
            scenario.onActivity { activity ->
                viewport = android.widget.HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(View(activity).apply { minimumWidth = 600 }, FrameLayout.LayoutParams(600, 62))
                }
                clippingParent = FrameLayout(activity).apply {
                    addView(viewport, FrameLayout.LayoutParams(160, 62))
                }
                activity.setContentView(FrameLayout(activity).apply {
                    addView(clippingParent, FrameLayout.LayoutParams(180, 62))
                })
            }
            awaitView(scenario) { viewport.width == 160 && viewport.height == 62 && !viewport.isLayoutRequested }
            scenario.onActivity {
                val full = requireNotNull(nativeHomeBounds(viewport, clipped = false))
                assertEquals(full, navigationViewportVisibleBounds(viewport))
                viewport.scrollTo(292, 0)
                assertEquals(292, viewport.scrollX)
                assertEquals("Scrolling content must leave the viewport bounds fixed", full, navigationViewportVisibleBounds(viewport))
                clippingParent.layoutParams = clippingParent.layoutParams.apply { height = 60 }
            }
            awaitView(scenario) { clippingParent.height == 60 && !clippingParent.isLayoutRequested }
            scenario.onActivity {
                assertEquals(292, viewport.scrollX)
                val full = requireNotNull(nativeHomeBounds(viewport, clipped = false))
                val clipped = android.graphics.RectF(full).apply { bottom -= 2f }
                assertEquals("The viewport must report the actual two-pixel ancestor clip", clipped,
                    navigationViewportVisibleBounds(viewport))
            }
        }
    }

    private fun navigationViewportVisibleBounds(view: android.widget.HorizontalScrollView): android.graphics.RectF? {
        // Global bounds omit the viewport's own scroll origin. Map their root-relative
        // coordinates to the same window space used by nativeHomeBounds.
        val visible = android.graphics.Rect()
        if (!view.getGlobalVisibleRect(visible)) return null
        val rootInWindow = IntArray(2).also(view.rootView::getLocationInWindow)
        visible.offset(rootInWindow[0], rootInWindow[1])
        return android.graphics.RectF(visible)
    }

    /** Actual bounded Home: each full-size destination is reachable in the native horizontal viewport. */
    private fun checkNarrowHomeNavigation(widthDp: Int, scale: Float) {
        for (heightDp in listOf(320, 280)) checkNarrowHomeNavigation(widthDp, heightDp, scale)
    }

    private fun checkNarrowHomeNavigation(widthDp: Int, heightDp: Int, scale: Float, evidence: NarrowHomeEvidence? = null) {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var tabs: NativeTabBar
            lateinit var header: AllDocHomeTopBar
            lateinit var chromeViewport: NativeScrollIndicatorScrollView
            lateinit var state: NativeReaderHomeState
            val labels = listOf("Recents", "Library", "Folders")
            scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = scale }
                val context = activity.createConfigurationContext(configuration)
                // Mount the same page backdrop and control roles that NativeReaderHomeRoute binds.
                val palette = NativeReaderTheme.palette(context, AppAppearance(AppTheme.LIGHT, paper = true, tint = false))
                val previewPaper = DocumentColors.palette(ThemeSettings(ReadingMode.ORIGINAL)).background
                val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
                    palette.raised, palette.muted, previewPaper, field = palette.field, onAccent = palette.onAccent,
                    paperTexture = palette.paper, basePalette = palette.colorScheme.pageControls, colorScheme = palette.colorScheme)
                state = NativeReaderHomeState(colors = colors, libraryAccessGranted = true)
                home = NativeReaderHome(context).apply {
                    background = NativeReaderTheme.background(context, palette)
                    render(state)
                }
                tabs = nativeTestViews(home).filterIsInstance<NativeTabBar>().single()
                header = nativeTestViews(home).filterIsInstance<AllDocHomeTopBar>().single()
                chromeViewport = generateSequence(header as View) { it.parent as? View }
                    .filterIsInstance<NativeScrollIndicatorScrollView>().single()
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(context.readerDp(widthDp), context.readerDp(heightDp)))
                })
            }
            try {
                for ((index, selected) in labels.withIndex()) {
                    awaitView(scenario) { home.hasWindowFocus() && !home.isLayoutRequested &&
                        home.width == home.context.readerDp(widthDp) && home.height == home.context.readerDp(heightDp) && tabs.width > 0 }
                    if (index > 0) scenario.onActivity {
                        val target = requireNotNull(home.button(selected))
                        target.requestRectangleOnScreen(android.graphics.Rect(0, 0, target.width, target.height), true)
                        assertEquals("Reveal the complete target before activation",
                            nativeHomeBounds(target, clipped = false), nativeHomeBounds(target))
                        assertTrue("$selected must remain activatable", target.performClick())
                    }
                    awaitView(scenario) { !home.isLayoutRequested && !tabs.isLayoutRequested &&
                        home.nativeHomeSection(index).isPointerInputAdmitted &&
                        labels.all { label -> (home.button(label) as? TextView)?.let {
                            !it.isLayoutRequested && it.layout != null && it.width > 0 && it.height > 0
                        } == true } }
                    scenario.onActivity {
                        val case = "${widthDp}x$heightDp dp/font $scale/selected $selected"
                        assertTabs(home, selected, enabled = true)
                        val homeBounds = requireNotNull(nativeHomeBounds(home, clipped = false))
                        val navViewport = tabs.parent as android.widget.HorizontalScrollView
                        val navBounds = requireNotNull(nativeHomeBounds(navViewport, clipped = false))
                        val collection = home.nativeHomeSection(index)
                        val visibleNavigation = navigationViewportVisibleBounds(navViewport)
                        val clipping = if (visibleNavigation == navBounds) "" else {
                            val children = (0 until home.childCount).joinToString { childIndex ->
                                val child = home.getChildAt(childIndex)
                                val params = child.layoutParams as android.widget.LinearLayout.LayoutParams
                                "${child.javaClass.simpleName}(visibility=${child.visibility}," +
                                    " measuredH=${child.measuredHeight}, top=${child.top}, bottom=${child.bottom}," +
                                    " margins=${params.topMargin}/${params.bottomMargin}, weight=${params.weight})"
                            }
                            " densityDpi=${home.resources.displayMetrics.densityDpi}, home=$homeBounds," +
                                " collectionHeight=${collection.height}, minimumTarget=${home.context.readerDp(48)}," +
                                " children=[$children], ancestors=${nativeHomeGeometryDiagnostic(navViewport)}"
                        }
                        assertEquals("$case: complete navigation viewport fits$clipping", navBounds, visibleNavigation)
                        assertTrue("$case: viewport stays inside Home", homeBounds.contains(navBounds))
                        assertEquals("$case: navigation cannot consume multiple rows", 1,
                            labels.map { requireNotNull(home.button(it)).top }.distinct().size)
                        val boxes = labels.map { label ->
                            val tab = requireNotNull(home.button(label)) as TextView
                            val text = requireNotNull(tab.layout)
                            tab.requestRectangleOnScreen(android.graphics.Rect(0, 0, tab.width, tab.height), true)
                            val bounds = requireNotNull(nativeHomeBounds(tab, clipped = false))
                            val visible = requireNotNull(nativeHomeBounds(tab))
                            assertEquals("$case: $label must retain its complete visible target", bounds, visible)
                            assertTrue("$case: $label stays inside Home", homeBounds.contains(bounds))
                            assertEquals("$case: label unchanged", label, tab.text.toString())
                            assertEquals("$case: font configuration retained", scale, tab.resources.configuration.fontScale, 0f)
                            val expected = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                                12f, tab.resources.displayMetrics)
                            assertEquals("$case: $label must not shrink its font to fit", expected, tab.textSize, .5f)
                            val available = tab.width - tab.compoundPaddingLeft - tab.compoundPaddingRight
                            val detail = "$case: $label cell=${tab.width}px textSpace=${available}px " +
                                "word=${tab.paint.measureText(label)}px lines=${text.lineCount}"
                            assertEquals("$detail must not split a navigation word", 1, text.lineCount)
                            assertEquals("$detail must not ellipsize", 0, text.getEllipsisCount(0))
                            assertEquals("$detail must show every character", label.length, text.getLineVisibleEnd(0))
                            assertTrue("$detail must fit horizontally", text.getLineLeft(0) >= -1f && text.getLineRight(0) <= available + 1f)
                            assertTrue("$detail must fit vertically", text.height <=
                                tab.height - tab.compoundPaddingTop - tab.compoundPaddingBottom + 1)
                            // Compare stable content-space boxes; viewport scrolling changes screen X.
                            android.graphics.RectF(tab.left.toFloat(), tab.top.toFloat(), tab.right.toFloat(), tab.bottom.toFloat())
                        }
                        boxes.forEachIndexed { i, box -> boxes.drop(i + 1).forEach { other ->
                            assertFalse("$case: navigation targets must not overlap", android.graphics.RectF.intersects(box, other))
                        } }
                        val viewport = requireNotNull(nativeHomeBounds(collection))
                        assertTrue("$case: navigation leaves at least one 48dp collection target",
                            viewport.width() > 0 && viewport.height() >= home.context.readerDp(48))
                        assertTrue("$case: collection must end above navigation", viewport.bottom <= navBounds.top + 1f)
                        val margins = navViewport.layoutParams as android.widget.LinearLayout.LayoutParams
                        val minTarget = home.context.readerDp(48)
                        val chromeBudget = home.height - home.paddingTop - home.paddingBottom -
                            navViewport.height - margins.topMargin - margins.bottomMargin - minTarget
                        assertTrue("$case: chrome height ${chromeViewport.height}px exceeds budget ${chromeBudget}px",
                            chromeViewport.height <= chromeBudget)
                        assertEquals("$case: navigation bottom margin must remain inside Home",
                            margins.bottomMargin.toFloat(), homeBounds.bottom - home.paddingBottom - navBounds.bottom)
                        if (chromeViewport.getChildAt(0).height > chromeViewport.height) {
                            assertTrue("$case: overflow uses the upper native scroll viewport",
                                chromeViewport.canScrollVertically(-1) || chromeViewport.canScrollVertically(1))
                        }
                        val actions = mutableListOf(header.identity, header.open, header.settings)
                        if (selected == "Library") {
                            val libraryControls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                            actions += libraryControls.launcher
                            actions += nativeTestViews(libraryControls).filterIsInstance<NativeMaterialButtonView>()
                                .filter { it.contentDescription?.toString() in listOf("Filter documents", "Sort documents") }.toList()
                            assertEquals("$case: all Library chrome actions retained", 6, actions.size)
                        }
                        val previousScroll = chromeViewport.scrollY
                        val previousFocus = home.findFocus()
                        for (action in actions) {
                            val label = requireNotNull(action.contentDescription).toString()
                            action.requestRectangleOnScreen(android.graphics.Rect(0, 0, action.width, action.height), true)
                            assertTrue("$case: $label retains its enabled native action",
                                action.isEnabled && action.isFocusable && action.isClickable)
                            assertEquals("$case: $label target is fully reachable",
                                nativeHomeBounds(action, clipped = false), requireNotNull(nativeHomeBounds(action)))
                            assertTrue("$case: $label keeps a 48 dp target",
                                action.width >= minTarget && action.height >= minTarget)
                            val node = requireNotNull(action.createAccessibilityNodeInfo()) { "$case: $label must expose an accessibility node" }
                            try {
                                assertEquals(label, node.contentDescription?.toString())
                                assertTrue("$case: $label exposes accessibility click",
                                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                            } finally { @Suppress("DEPRECATION") node.recycle() }
                        }
                        assertSame("$case: revealing geometry cannot move focus", previousFocus, home.findFocus())
                        chromeViewport.scrollTo(0, previousScroll)
                    }
                    if (evidence != null && selected == "Library") {
                        captureNarrowHomeLibrary(scenario, home, tabs, header, chromeViewport, heightDp, evidence)
                    }
                }
                if (widthDp == 240 && heightDp == 280 && scale == 2f)
                    checkHomeChromeAtInsufficientHeight(scenario, home, state, tabs, header, chromeViewport)
            } finally { scenario.onActivity { home.release() } }
        }
    }

    private class NarrowHomeEvidence(val directory: File, nonce: String,
        selector: String = "app.smallthingz.alldoc.ui.NativeReaderHomeTest#homeNavigationKeepsWholeLabelsAt240dpLargeText",
    ) {
        val captures = JSONArray()
        val receipt = JSONObject().put("schema", 1).put("nonce", nonce)
            .put("selector", selector)
            .put("scope", "owned ReaderTestActivity window with the attached Home layout fixture")
            .put("method", "Window PixelCopy after frame commit")
            .put("status", "incomplete_or_failed").put("captures", captures)
    }

    private fun captureNarrowHomeLibrary(
        scenario: ActivityScenario<ReaderTestActivity>,
        home: NativeReaderHome,
        tabs: NativeTabBar,
        header: AllDocHomeTopBar,
        chrome: NativeScrollIndicatorScrollView,
        heightDp: Int,
        evidence: NarrowHomeEvidence,
    ) {
        lateinit var nav: HorizontalScrollView
        lateinit var actions: List<View>
        var priorX = 0
        var priorY = 0
        var priorFocus: View? = null
        var fixedViewports: List<RectF>? = null
        fun reveal(view: View) = view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        scenario.onActivity {
            nav = tabs.parent as HorizontalScrollView
            priorX = nav.scrollX
            priorY = chrome.scrollY
            priorFocus = home.findFocus()
            val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
            actions = listOf(header.identity, header.open, header.settings, controls.launcher) +
                nativeTestViews(controls).filterIsInstance<NativeMaterialButtonView>()
                    .filter { it.contentDescription?.toString() in listOf("Filter documents", "Sort documents") }.toList()
            assertEquals(6, actions.size)
        }
        try {
            for (showSearch in if (heightDp == 280) listOf(false, true) else listOf(false)) {
                scenario.onActivity {
                    reveal(requireNotNull(home.button("Library")))
                    val offset = if (showSearch) (chrome.getChildAt(0).height - chrome.height).coerceAtLeast(0) else 0
                    chrome.scrollTo(0, offset)
                    assertSame("Capture positioning must keep Home focus", priorFocus, home.findFocus())
                }
                val phase = "library-$heightDp-" + if (showSearch) "search" else "top"
                captureNarrowHomeWindow(scenario, home, evidence, phase) {
                    fun rect(bounds: RectF?) = bounds?.let { JSONArray(listOf(it.left, it.top, it.right, it.bottom)) }
                        ?: JSONObject.NULL
                    fun exact(view: View) = requireNotNull(nativeHomeBounds(view, clipped = false))
                    fun fullyVisible(view: View) {
                        assertEquals("$phase must show the complete ${view.contentDescription ?: view.javaClass.simpleName}",
                            exact(view), requireNotNull(nativeHomeBounds(view)))
                    }
                    assertTabs(home, "Library", enabled = true)
                    val selected = requireNotNull(home.button("Library"))
                    val collection = home.nativeHomeSection(1)
                    val collectionBounds = requireNotNull(nativeHomeBounds(collection))
                    val navBounds = exact(nav)
                    assertTrue(collection.isPointerInputAdmitted && collectionBounds.height() >= home.context.readerDp(48))
                    assertEquals(navBounds, navigationViewportVisibleBounds(nav))
                    assertTrue(collectionBounds.bottom <= navBounds.top)
                    val viewports = listOf(exact(home), navBounds, collectionBounds, exact(chrome))
                    val previous = fixedViewports
                    if (previous == null) fixedViewports = viewports
                    else assertEquals("Revealing Library search keeps the same viewports", previous, viewports)
                    fullyVisible(selected)
                    (if (showSearch) actions.drop(3) else actions.take(3)).forEach(::fullyVisible)
                    assertEquals(2f, home.resources.configuration.fontScale, 0f)
                    assertEquals(home.context.readerDp(240), home.width)
                    assertEquals(home.context.readerDp(heightDp), home.height)
                    val margins = nav.layoutParams as LinearLayout.LayoutParams
                    val destinations = JSONArray()
                    for (label in listOf("Recents", "Library", "Folders")) {
                        val tab = requireNotNull(home.button(label))
                        destinations.put(JSONObject().put("label", label)
                            .put("fullInWindow", rect(exact(tab))).put("visibleInWindow", rect(nativeHomeBounds(tab))))
                    }
                    val controls = JSONArray()
                    for (action in actions) {
                        controls.put(JSONObject().put("label", action.contentDescription.toString())
                            .put("fullInWindow", rect(exact(action))).put("visibleInWindow", rect(nativeHomeBounds(action))))
                    }
                    JSONObject().put("widthDp", 240).put("heightDp", heightDp).put("fontScale", 2)
                        .put("densityDpi", home.resources.displayMetrics.densityDpi).put("selectedTab", "Library")
                        .put("homeInWindow", rect(exact(home))).put("navigationInWindow", rect(navBounds))
                        .put("collectionInWindow", rect(collectionBounds)).put("chromeInWindow", rect(exact(chrome)))
                        .put("navigationScrollX", nav.scrollX).put("chromeScrollY", chrome.scrollY)
                        .put("chromeContentHeight", chrome.getChildAt(0).height)
                        .put("navigationMargins", JSONArray(listOf(margins.topMargin, margins.bottomMargin)))
                        .put("tabs", destinations).put("actions", controls)
                }
            }
        } finally {
            scenario.onActivity { nav.scrollTo(priorX, 0); chrome.scrollTo(0, priorY) }
        }
    }

    @android.annotation.TargetApi(29) // The exact selector only enters capture after the frame-commit API gate.
    private fun captureNarrowHomeWindow(
        scenario: ActivityScenario<ReaderTestActivity>,
        home: NativeReaderHome,
        evidence: NarrowHomeEvidence,
        phase: String,
        requireStableGeometry: Boolean = true,
        geometry: () -> JSONObject,
    ) {
        val deadline = SystemClock.uptimeMillis() + 2_500
        fun remaining() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
        lateinit var owner: ReaderTestActivity
        lateinit var decor: View
        lateinit var token: android.os.IBinder
        lateinit var observer: android.view.ViewTreeObserver
        lateinit var bounds: Rect
        val decorOrigin = IntArray(2)
        lateinit var observed: JSONObject
        val movingGeometry = JSONArray()
        fun sample(stage: String, value: JSONObject) {
            movingGeometry.put(JSONObject().put("stage", stage).put("geometry", JSONObject(value.toString())))
        }
        var focus: View? = null
        val committed = CountDownLatch(1)
        val onCommit = Runnable { committed.countDown() }
        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            assertSame(owner, activity)
            assertSame(decor, activity.window.decorView)
            assertSame(token, decor.windowToken)
            assertSame(token, home.windowToken)
            assertSame(decor, home.rootView)
            assertSame(focus, home.findFocus())
            assertEquals(Display.DEFAULT_DISPLAY, requireNotNull(decor.display).displayId)
            assertArrayEquals(decorOrigin, IntArray(2).also(decor::getLocationOnScreen))
            assertTrue(decor.isHardwareAccelerated && decor.isAttachedToWindow && decor.hasWindowFocus() &&
                !decor.isLayoutRequested && home.isShown && !home.isLayoutRequested)
            assertEquals(bounds.width(), decor.width)
            assertEquals(bounds.height(), decor.height)
        }
        scenario.onActivity { activity ->
            owner = activity
            decor = activity.window.decorView
            token = requireNotNull(decor.windowToken)
            bounds = Rect(0, 0, decor.width, decor.height)
            decor.getLocationOnScreen(decorOrigin)
            check(!bounds.isEmpty && bounds.width().toLong() * bounds.height() <= 16_777_216)
            focus = home.findFocus()
            verify(activity)
            observed = geometry()
            if (!requireStableGeometry) sample("before-frame-commit", observed)
            observer = decor.viewTreeObserver
            observer.registerFrameCommitCallback(onCommit)
            decor.postInvalidateOnAnimation()
        }
        try { assertTrue("$phase frame commit timed out", committed.await(remaining(), TimeUnit.MILLISECONDS)) }
        finally { scenario.onActivity { if (observer.isAlive) observer.unregisterFrameCommitCallback(onCommit) } }
        val copied = CompletableFuture<Bitmap>()
        val bitmap = try {
            scenario.onActivity { activity ->
                verify(activity)
                val current = geometry()
                if (requireStableGeometry)
                    assertEquals("$phase changed before the committed window was copied", observed.toString(), current.toString())
                else sample("before-pixel-copy", current)
                val destination = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(activity.window, Rect(bounds), destination, { status ->
                        if (status == PixelCopy.SUCCESS) {
                            if (!copied.complete(destination)) destination.recycle()
                        } else {
                            destination.recycle()
                            copied.completeExceptionally(AssertionError("$phase PixelCopy status $status"))
                        }
                    }, Handler(Looper.getMainLooper()))
                } catch (requestFailure: Throwable) {
                    destination.recycle()
                    throw requestFailure
                }
            }
            copied.get(remaining(), TimeUnit.MILLISECONDS)
        } catch (failure: Throwable) {
            copied.whenComplete { image, _ -> image?.recycle() }
            copied.cancel(false)
            throw failure
        }
        try {
            scenario.onActivity { activity ->
                verify(activity)
                val current = geometry()
                if (requireStableGeometry)
                    assertEquals("$phase changed during PixelCopy", observed.toString(), current.toString())
                else sample("after-pixel-copy", current)
            }
            if (!requireStableGeometry) observed.put("geometrySamples", movingGeometry)
                .put("geometryPixelAlignment", "moving_failure_samples_not_pixel_exact")
            val file = File(evidence.directory, "$phase.png")
            check(file.createNewFile())
            val hash = MessageDigest.getInstance("SHA-256")
            try {
                DigestOutputStream(file.outputStream(), hash).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                evidence.captures.put(observed.put("phase", phase).put("png", file.name)
                    .put("sha256", hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
                    .put("bytes", file.length()).put("width", bitmap.width).put("height", bitmap.height)
                    .put("displayId", Display.DEFAULT_DISPLAY).put("decorOriginOnScreen", JSONArray(decorOrigin.toList()))
                    .put("sourceRectInWindow", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))))
            } catch (writeFailure: Throwable) {
                if (!file.delete()) writeFailure.addSuppressed(IllegalStateException("Could not remove incomplete owned PNG"))
                throw writeFailure
            }
        } finally { bitmap.recycle() }
    }

    private fun checkHomeChromeAtInsufficientHeight(
        scenario: ActivityScenario<ReaderTestActivity>,
        home: NativeReaderHome,
        state: NativeReaderHomeState,
        tabs: NativeTabBar,
        header: AllDocHomeTopBar,
        chrome: NativeScrollIndicatorScrollView,
    ) {
        lateinit var nav: android.widget.HorizontalScrollView
        scenario.onActivity {
            nav = tabs.parent as android.widget.HorizontalScrollView
            home.restoreHomeState(Bundle().apply { putInt("tab", 1) })
        }
        val target = home.context.readerDp(48)
        val available = target + target / 2
        awaitView(scenario) { home.nativeHomeSection(1).isPointerInputAdmitted && !home.isLayoutRequested }
        scenario.onActivity {
            // Keep resize from starting a separate automatic reveal of a focused upper child.
            assertTrue(requireNotNull(home.button("Library")).requestFocusFromTouch())
            val margins = nav.layoutParams as android.widget.LinearLayout.LayoutParams
            // Model owned bottom insets that leave room for nav and one and a half targets.
            val bottom = home.height - home.paddingTop - nav.height - margins.topMargin - margins.bottomMargin - available
            assertTrue(bottom > home.paddingBottom)
            home.setPadding(home.paddingLeft, home.paddingTop, home.paddingRight, bottom)
        }
        awaitView(scenario) { !home.isLayoutRequested && !chrome.isLayoutRequested }
        var coveredOffset = -1
        var coveredFrames = 0
        scenario.onActivity {
            assertEquals("Keep a complete upper action when two 48 dp regions cannot fit", target, chrome.height)
            assertEquals("The collection keeps the actual remaining space",
                available - target, home.nativeHomeSection(1).height)
            assertEquals("The full navigation retains both of its margins in the budget",
                nativeHomeBounds(nav, clipped = false), navigationViewportVisibleBounds(nav))
            val open = header.open
            assertEquals("The constrained top bar uses one 48 dp row", target, header.height)
            val headerActions = listOf(header.identity, open, header.settings)
                .map { requireNotNull(nativeHomeBounds(it, clipped = false)) }
            assertEquals("Identity, Open and Settings occupy the same row", 1, headerActions.map { it.top }.distinct().size)
            headerActions.forEachIndexed { index, rect -> headerActions.drop(index + 1).forEach { other ->
                assertFalse("The one-row header actions do not overlap", android.graphics.RectF.intersects(rect, other))
            } }
            open.requestRectangleOnScreen(android.graphics.Rect(0, 0, open.width, open.height), true)
            assertEquals("Open is fully reachable in the short chrome viewport",
                nativeHomeBounds(open, clipped = false), requireNotNull(nativeHomeBounds(open)))
            assertTrue(open.isEnabled && open.isFocusable)
            chrome.scrollTo(0, 0)
            assertTrue(chrome.canScrollVertically(1))
            val child = chrome.getChildAt(0)
            val reveal = android.graphics.Rect(0, child.height - target, 1, child.height)
            coveredOffset = chrome.scrollY
            assertTrue("Active chrome accepts a deferred programmatic reveal",
                chrome.requestChildRectangleOnScreen(child, android.graphics.Rect(reveal), false))
            assertEquals("The accepted reveal must be queued before the route is covered", coveredOffset, chrome.scrollY)
            home.render(state.copy(active = false))
            assertEquals("Cover itself leaves the current offset in place", coveredOffset, chrome.scrollY)
            assertFalse("Covered chrome rejects another deferred reveal",
                chrome.requestChildRectangleOnScreen(child, android.graphics.Rect(reveal), false))
            assertFalse("Covered chrome rejects accessibility scroll",
                chrome.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            chrome.postOnAnimation {
                coveredFrames = 1
                chrome.postOnAnimation { coveredFrames = 2 }
            }
        }
        awaitView(scenario) { coveredFrames == 2 && !home.isLayoutRequested && !chrome.isLayoutRequested }
        scenario.onActivity {
            assertEquals("Cover retires the pending platform scroll", coveredOffset, chrome.scrollY)
            home.render(state)
            assertTrue("Readmitting the same owner restores native accessibility scrolling",
                chrome.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        }
    }

    @Test fun homeTabKeysMoveFocusWithoutActivationAndConfirmKeysPreserveReselection() {
        val expectedDisplay = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocDisplayId")
            ?.toIntOrNull()?.takeIf { it > 0 }) { "Home keyboard coverage requires an explicit owned nondefault display" }
        launchReaderTestActivity().use { scenario ->
            lateinit var owner: ReaderTestActivity
            lateinit var home: NativeReaderHome
            lateinit var tabs: NativeTabBar
            var ownedHome: NativeReaderHome? = null
            val tabLabels = listOf("Recents", "Library", "Folders")
            var selectedLibrary = false
            var tabSelections = 0
            var filterRequests = 0
            var opens = 0
            fun verifyOwner() {
                owner.verifyTestDisplay()
                assertEquals(expectedDisplay, requireNotNull(tabs.display).displayId)
                assertSame(owner.window.decorView, tabs.rootView)
                assertTrue("The owned tab bar must remain active", tabs.isAttachedToWindow && tabs.isShown &&
                    tabs.isEnabled && tabs.hasWindowFocus())
            }
            fun assertState(selected: String, selections: Int, filters: Int) {
                assertTabs(home, selected, enabled = true)
                assertEquals("Keyboard focus must not change the saved route", tabLabels.indexOf(selected), home.saveHomeState().getInt("tab"))
                assertEquals("Library and Folders share the index", selected != "Recents", selectedLibrary)
                assertEquals("Only explicit activation dispatches tab callbacks", selections, tabSelections)
                assertEquals("Only Library activation requests its filter", filters, filterRequests)
                assertEquals("Tab keys must never open a document", 0, opens)
            }
            fun key(code: Int): View {
                var initialFocus: View? = null
                scenario.onActivity {
                    verifyOwner()
                    initialFocus = tabs.findFocus()
                    val beforeSelections = tabSelections
                    val beforeFilters = filterRequests
                    val beforeRoute = home.saveHomeState().getInt("tab")
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        verifyOwner()
                        val focused = tabs.findFocus()
                        assertTrue("The key must stay with a retained tab", focused != null && tabLabels.any { focused === home.button(it) })
                        // The group routes key-up to the child that owns focus after key-down.
                        assertTrue("The owned tab bar must handle ${KeyEvent.keyCodeToString(code)} action=$action",
                            tabs.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)))
                        if (action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_SPACE)) {
                            assertEquals("A confirm-key press must wait for release", beforeSelections, tabSelections)
                            assertEquals("A confirm-key press must not request a filter", beforeFilters, filterRequests)
                            assertEquals("A confirm-key press must not change the saved route", beforeRoute, home.saveHomeState().getInt("tab"))
                        }
                    }
                }
                return requireNotNull(initialFocus)
            }
            fun moveFocus(code: Int, label: String, selected: String, selections: Int, filters: Int) {
                key(code)
                scenario.onActivity {
                    verifyOwner()
                    assertTrue("Navigation must focus $label", requireNotNull(home.button(label)).isFocused)
                    assertState(selected, selections, filters)
                }
            }
            fun activate(code: Int, selected: String, selections: Int, filters: Int) {
                val retainedFocus = key(code)
                awaitView(scenario) { home.button("Open")?.isEnabled == true &&
                    home.nativeHomeSection(tabLabels.indexOf(selected)).isPointerInputAdmitted }
                scenario.onActivity {
                    verifyOwner()
                    assertSame("Activation must retain its focused tab instance", retainedFocus, tabs.findFocus())
                    assertTrue("Activation must retain the selected tab's focus",
                        requireNotNull(home.button(selected)).isFocused)
                    assertState(selected, selections, filters)
                }
            }
            try {
                scenario.onActivity { activity ->
                    owner = activity
                    activity.verifyTestDisplay()
                    home = NativeReaderHome(activity).also { ownedHome = it }.apply {
                        onTabSelected = { tabSelections++ }
                        onLibrarySelected = { selectedLibrary = it }
                        onLibraryFilter = { _, _ -> filterRequests++ }
                        onOpen = { opens++ }
                        render(NativeReaderHomeState(colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)))
                    }
                    tabs = nativeTestViews(home).filterIsInstance<NativeTabBar>().single()
                    activity.setContentView(home)
                }
                awaitView(scenario) { tabs.height > 0 && home.button("Open")?.isEnabled == true &&
                    owner.nativeHomeCollection(false)?.isPointerInputAdmitted == true }
                var rtl = false
                scenario.onActivity {
                    verifyOwner()
                    rtl = tabs.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    assertTrue("Recents must accept focus in the owned window", nativeTestRequestFocus(requireNotNull(home.button("Recents"))))
                    assertState("Recents", selections = 0, filters = 0)
                }
                val nextKey = if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                val previousKey = if (rtl) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                moveFocus(nextKey, "Library", "Recents", selections = 0, filters = 0)
                moveFocus(KeyEvent.KEYCODE_MOVE_HOME, "Recents", "Recents", selections = 0, filters = 0)
                moveFocus(KeyEvent.KEYCODE_MOVE_END, "Folders", "Recents", selections = 0, filters = 0)
                activate(KeyEvent.KEYCODE_ENTER, "Folders", selections = 1, filters = 0)
                moveFocus(previousKey, "Library", "Folders", selections = 1, filters = 0)
                activate(KeyEvent.KEYCODE_ENTER, "Library", selections = 2, filters = 1)
                activate(KeyEvent.KEYCODE_SPACE, "Library", selections = 3, filters = 2)
                moveFocus(KeyEvent.KEYCODE_MOVE_HOME, "Recents", "Library", selections = 3, filters = 2)
                activate(KeyEvent.KEYCODE_SPACE, "Recents", selections = 4, filters = 2)
                activate(KeyEvent.KEYCODE_ENTER, "Recents", selections = 5, filters = 2)
            } finally { scenario.onActivity { ownedHome?.release() } }
        }
    }

    @Test fun shortRecentsRetainFocusAndRestoreCachedRowsAtNormalHeight() {
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = (1L..24L).map { id -> StoredDocument("short-recents-$id",
            DocumentMetadata("Quarterly presentation title $id.pptx", mime, 1024), DocumentState(), id) }
        for (scale in listOf(1f, 2f)) launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var recent: NativeHomeCollectionView
            lateinit var manager: LinearLayoutManager
            lateinit var settings: View
            lateinit var brand: View
            lateinit var header: View
            lateinit var retainedRow: View
            lateinit var retainedCover: View
            lateinit var retainedTitle: TextView
            var titleSize = 0f
            var anchorKey: String? = null
            var invalidations = 0
            var observerRegistered = false
            val observer = object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
                override fun onChanged() { invalidations++ }
                override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) { invalidations++ }
            }
            scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                    fontScale = scale
                    // Exercise both Library policies in the existing two font cases, independent of the owned display.
                    orientation = if (scale == 1f) android.content.res.Configuration.ORIENTATION_PORTRAIT
                        else android.content.res.Configuration.ORIENTATION_LANDSCAPE
                }
                val context = activity.createConfigurationContext(configuration)
                home = NativeReaderHome(context).apply {
                    render(NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
                        currentHash = documents.first().hash, colors = NativeHomeColors(Color.BLACK, Color.DKGRAY,
                            Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)))
                }
                activity.setContentView(FrameLayout(activity).apply {
                    val ownerWidth = activity.window.decorView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                    addView(home, FrameLayout.LayoutParams(minOf(context.readerDp(360), ownerWidth), context.readerDp(500)))
                })
                recent = home.nativeHomeSection(0)
                recent.setItemViewCacheSize(30)
                manager = recent.layoutManager as LinearLayoutManager
                settings = requireNotNull(home.button("Settings"))
                brand = requireNotNull(home.button("About AllDoc"))
                header = (brand.parent as View).parent as View
            }
            fun settled(heightDp: Int) = home.height == home.context.readerDp(heightDp) &&
                !home.isLayoutRequested && (!recent.isShown || !recent.isLayoutRequested && !recent.isComputingLayout)
            fun resize(heightDp: Int) {
                home.layoutParams = home.layoutParams.apply { height = home.context.readerDp(heightDp) }
            }
            fun assertGeometry(compact: Boolean) {
                val dp = home.context::readerDp
                assertEquals(dp(if (compact) 48 else 64), header.height)
                assertEquals(dp(if (compact) 0 else 4), header.paddingTop)
                assertEquals(header.paddingTop, header.paddingBottom)
                for (action in listOf(settings, brand)) {
                    assertEquals("Shared header keeps its 56dp identity and 48dp actions",
                        dp(if (action === brand) 56 else 48), action.width)
                    assertEquals(dp(if (action === brand && !compact) 56 else 48), action.height)
                }
                assertEquals("The authored mark stays centered", requireNotNull(nativeHomeBounds(home, clipped = false)).centerX(),
                    requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                assertEquals(dp(if (compact) 4 else 12), recent.paddingTop)
                assertEquals(dp(if (compact) 96 else 116), retainedRow.minimumHeight)
                assertEquals(dp(if (compact) 8 else 10), retainedRow.paddingTop)
                assertEquals(retainedRow.paddingTop, retainedRow.paddingBottom)
                assertEquals(dp(if (compact) 60 else 72), retainedCover.width)
                assertEquals(dp(if (compact) 80 else 96), retainedCover.height)
                assertEquals("Density must not shrink document typography", titleSize, retainedTitle.textSize, 0f)
                assertTrue(retainedRow.height >= retainedRow.minimumHeight)
                val textLayout = requireNotNull(retainedTitle.layout)
                assertTrue("Titles must retain enough vertical space for their existing wrapping",
                    retainedTitle.height >= textLayout.height + retainedTitle.compoundPaddingTop + retainedTitle.compoundPaddingBottom)
                if (scale == 2f) assertTrue("Enlarged text must grow beyond the row minimum", retainedRow.height > retainedRow.minimumHeight)
            }
            try {
                awaitView(scenario) { settled(500) && home.hasWindowFocus() && recent.committedItems.size == documents.size + 2 &&
                    manager.findViewByPosition(0)?.isShown == true }
                scenario.onActivity {
                    assertEquals("Tall passive headings retain normal minimum height", home.context.readerDp(32),
                        requireNotNull(manager.findViewByPosition(0)).minimumHeight)
                    manager.scrollToPositionWithOffset(8, 0)
                }
                awaitView(scenario) { settled(500) && manager.findFirstVisibleItemPosition() == 8 && manager.findViewByPosition(8)?.isShown == true }
                scenario.onActivity {
                    retainedRow = requireNotNull(manager.findViewByPosition(8))
                    retainedCover = requireNotNull(retainedRow.findViewWithTag<View>("document-cover"))
                    retainedTitle = requireNotNull(retainedRow.findViewWithTag<TextView>("document-title"))
                    titleSize = retainedTitle.textSize
                    anchorKey = recent.committedItems[manager.findFirstVisibleItemPosition()].key
                    assertTrue(retainedRow.requestFocusFromTouch())
                    assertGeometry(false)
                    requireNotNull(recent.adapter).registerAdapterDataObserver(observer)
                    observerRegistered = true
                    resize(340)
                }
                awaitView(scenario) { settled(340) }
                scenario.onActivity {
                    assertSame("The focused document view survives the height change", retainedRow, manager.findViewByPosition(8))
                    assertTrue("Compact layout retains the document's focus", retainedRow.isFocused)
                    assertEquals("Compact layout retains the first visible document", anchorKey,
                        recent.committedItems[manager.findFirstVisibleItemPosition()].key)
                    assertGeometry(true)
                    // A full-window route can exceed 400dp while its inset content is short.
                    home.setPadding(0, home.context.readerDp(24), 0, home.context.readerDp(16))
                    resize(420)
                }
                awaitView(scenario) { settled(420) }
                scenario.onActivity {
                    assertTrue(home.height > home.context.readerDp(400))
                    assertTrue(home.height - home.paddingTop - home.paddingBottom <= home.context.readerDp(400))
                    assertEquals("Compact measurement must retain the host's top inset", home.context.readerDp(24), home.paddingTop)
                    assertEquals("Compact measurement must retain the host's bottom inset", home.context.readerDp(16), home.paddingBottom)
                    assertSame(retainedRow, manager.findViewByPosition(8))
                    assertTrue("Changing inset content height retains document focus", retainedRow.isFocused)
                    assertEquals(anchorKey, recent.committedItems[manager.findFirstVisibleItemPosition()].key)
                    assertGeometry(true)
                    assertTrue(settings.requestFocusFromTouch())
                    manager.scrollToPositionWithOffset(20, 0)
                }
                awaitView(scenario) { settled(420) && manager.findFirstVisibleItemPosition() == 20 && retainedRow.parent !== recent }
                scenario.onActivity {
                    assertTrue(settings.isFocused)
                    val newlyBoundRow = requireNotNull(manager.findViewByPosition(20))
                    assertNotSame(retainedRow, newlyBoundRow)
                    assertEquals("Rows first bound in the short viewport use compact geometry", home.context.readerDp(96), newlyBoundRow.minimumHeight)
                    assertEquals(home.context.readerDp(8), newlyBoundRow.paddingTop)
                    assertEquals(home.context.readerDp(8), newlyBoundRow.paddingBottom)
                    val newlyBoundCover = requireNotNull(newlyBoundRow.findViewWithTag<View>("document-cover"))
                    assertEquals(home.context.readerDp(60), newlyBoundCover.width)
                    assertEquals(home.context.readerDp(80), newlyBoundCover.height)
                    assertEquals("The cached row still represents its original document", anchorKey, retainedRow.tag)
                    resize(500)
                }
                awaitView(scenario) { settled(500) }
                scenario.onActivity {
                    assertEquals("Restoring normal geometry keeps the top inset", home.context.readerDp(24), home.paddingTop)
                    assertEquals("Restoring normal geometry keeps the bottom inset", home.context.readerDp(16), home.paddingBottom)
                    assertTrue("Resizing cannot steal focus from Settings", settings.isFocused)
                    assertTrue("The original document remains outside the attached viewport", retainedRow.parent !== recent)
                    manager.scrollToPositionWithOffset(8, 0)
                }
                awaitView(scenario) { settled(500) && manager.findFirstVisibleItemPosition() == 8 && manager.findViewByPosition(8)?.isShown == true }
                scenario.onActivity {
                    assertSame("A cached document returns as the same row", retainedRow, manager.findViewByPosition(8))
                    assertSame(retainedCover, retainedRow.findViewWithTag<View>("document-cover"))
                    assertSame(retainedTitle, retainedRow.findViewWithTag<TextView>("document-title"))
                    assertGeometry(false)
                    assertEquals("Geometry changes need no adapter-wide rebind", 0, invalidations)
                    resize(340)
                }
                awaitView(scenario) { settled(340) && manager.findFirstVisibleItemPosition() > 0 }
                fun recentAnchor(): Pair<Any?, Int> {
                    val top = requireNotNull(manager.findViewByPosition(manager.findFirstVisibleItemPosition()))
                    return top.tag to (manager.getDecoratedTop(top) - recent.paddingTop)
                }
                lateinit var beforeSwitch: Pair<Any?, Int>
                scenario.onActivity {
                    assertGeometry(true)
                    beforeSwitch = recentAnchor()
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                }
                awaitView(scenario) { settled(340) && home.button("Library")?.isSelected == true &&
                    home.nativeHomeSection(1).isPointerInputAdmitted }
                scenario.onActivity {
                    val landscape = scale == 2f
                    val expectedOrientation = if (landscape) android.content.res.Configuration.ORIENTATION_LANDSCAPE
                        else android.content.res.Configuration.ORIENTATION_PORTRAIT
                    val renderedConfiguration = home.resources.configuration
                    assertEquals("Mounted Library orientation", expectedOrientation, renderedConfiguration.orientation)
                    assertEquals("Mounted Library font scale", scale, renderedConfiguration.fontScale, 0f)
                    assertEquals("Short Library uses a 48dp landscape header and retains 64dp in portrait",
                        home.context.readerDp(if (landscape) 48 else 64), header.height)
                    assertEquals(home.context.readerDp(if (landscape) 0 else 4), header.paddingTop)
                    assertEquals(header.paddingTop, header.paddingBottom)
                    for (action in listOf(settings, brand)) {
                        assertTrue(action.isShown)
                        assertEquals("Library retains the shared identity and action widths",
                            home.context.readerDp(if (action === brand) 56 else 48), action.width)
                        assertEquals(home.context.readerDp(if (action === brand && !landscape) 56 else 48), action.height)
                    }
                    assertEquals("Library keeps the authored mark centered", requireNotNull(nativeHomeBounds(home, clipped = false)).centerX(),
                        requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                    assertTrue(requireNotNull(home.button("Recents")).performClick())
                }
                awaitView(scenario) { settled(340) && home.button("Recents")?.isSelected == true && recent.isPointerInputAdmitted }
                scenario.onActivity {
                    assertEquals(home.context.readerDp(48), header.height)
                    assertEquals("Returning to Recents preserves the top row and offset", beforeSwitch, recentAnchor())
                    assertTrue("Reselecting Recents returns to the top", requireNotNull(home.button("Recents")).performClick())
                }
                awaitView(scenario) { settled(340) && manager.findFirstVisibleItemPosition() == 0 &&
                    manager.findViewByPosition(0)?.isShown == true }
                scenario.onActivity {
                    val passiveHeading = requireNotNull(manager.findViewByPosition(0))
                    assertEquals(home.context.readerDp(28), passiveHeading.minimumHeight)
                    val headingText = requireNotNull(passiveHeading.findViewWithTag<TextView>("document-title"))
                    val headingLayout = requireNotNull(headingText.layout)
                    assertTrue("Large heading text grows without clipping", passiveHeading.height >= headingLayout.height)
                    assertTrue(headingText.height >= headingLayout.height + headingText.compoundPaddingTop + headingText.compoundPaddingBottom)
                    home.render(NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
                        currentHash = documents.first().hash, hasMarkdownDrafts = true,
                        colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)))
                }
                awaitView(scenario) { settled(340) && recent.committedItems.firstOrNull()?.key == "markdown-drafts" &&
                    manager.findViewByPosition(0)?.let { it.isShown && it.tag == "markdown-drafts" && !it.isLayoutRequested } == true }
                scenario.onActivity {
                    val actionHeading = requireNotNull(manager.findViewByPosition(0))
                    val drafts = requireNotNull(actionHeading.findViewWithTag<View>("document-primary-action"))
                    assertEquals("A heading with an action retains its target height", home.context.readerDp(48), actionHeading.minimumHeight)
                    assertTrue(drafts.isShown)
                    assertTrue(drafts.width >= home.context.readerDp(48) && drafts.height >= home.context.readerDp(48))
                    assertEquals("Resume Markdown drafts", drafts.contentDescription?.toString())
                    resize(500)
                }
                awaitView(scenario) { settled(500) }
                scenario.onActivity {
                    assertEquals(home.context.readerDp(64), header.height)
                    assertEquals(home.context.readerDp(4), header.paddingTop)
                    assertEquals(header.paddingTop, header.paddingBottom)
                    assertEquals(home.context.readerDp(12), recent.paddingTop)
                }
            } finally { scenario.onActivity {
                if (observerRegistered) recent.adapter?.unregisterAdapterDataObserver(observer)
                home.release()
            } }
        }
    }

    @Test fun inlineRecentHeadingRetainsOneActionAndFocusAcrossMeasuredFallback() {
        val documents = (1L..24L).map { id -> StoredDocument("inline-recents-$id",
            DocumentMetadata("Reading notes $id.md", "text/markdown", 1024), DocumentState(), id) }
        val state = NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
            currentHash = documents.first().hash, hasMarkdownDrafts = true,
            colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE))
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            for (scale in listOf(1f, 2f, 3f)) launchReaderTestActivity().use { scenario ->
                lateinit var home: NativeReaderHome
                lateinit var host: FrameLayout
                lateinit var recent: NativeHomeCollectionView
                lateinit var manager: LinearLayoutManager
                lateinit var inlineHeading: TextView
                lateinit var inlineDrafts: NativeMaterialButtonView
                lateinit var settings: View
                lateinit var brand: View
                lateinit var header: View
                var draftsCalls = 0
                var documentCalls = 0
                var headerCalls = 0
                var created = false
                var expectedWidth = if (scale == 3f) 900 else 360
                var keys = emptyList<String>()
                var adapter: androidx.recyclerview.widget.RecyclerView.Adapter<*>? = null
                fun settled() = home.width == home.context.readerDp(expectedWidth) &&
                    !home.isLayoutRequested && !recent.isLayoutRequested && !recent.isComputingLayout &&
                    recent.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                fun resize(widthDp: Int) {
                    expectedWidth = widthDp
                    home.layoutParams = home.layoutParams.apply { width = home.context.readerDp(widthDp) }
                }
                fun firstHeader() = requireNotNull(manager.findViewByPosition(0)).also {
                    assertEquals("markdown-drafts", it.tag)
                    assertEquals(0, recent.getChildAdapterPosition(it))
                }
                fun listDrafts() = requireNotNull(firstHeader().findViewWithTag<View>("document-primary-action"))
                fun assertFullBounds(view: View) {
                    val whole = requireNotNull(nativeHomeBounds(view, clipped = false))
                    val visible = requireNotNull(nativeHomeBounds(view))
                    assertEquals(whole.left, visible.left, 1f)
                    assertEquals(whole.top, visible.top, 1f)
                    assertEquals(whole.right, visible.right, 1f)
                    assertEquals(whole.bottom, visible.bottom, 1f)
                }
                fun assertFullText(view: TextView) {
                    assertFullBounds(view)
                    val layout = requireNotNull(view.layout)
                    assertEquals("The combined heading/action must fit one complete line", 1, layout.lineCount)
                    assertEquals(0, layout.getEllipsisCount(0))
                    assertTrue(layout.getLineWidth(0) <= view.width - view.compoundPaddingLeft - view.compoundPaddingRight + 1f)
                    assertTrue(layout.height + view.compoundPaddingTop + view.compoundPaddingBottom <= view.height)
                }
                fun assertMembership() {
                    assertSame(adapter, recent.adapter)
                    assertSame(manager, recent.layoutManager)
                    assertEquals(keys, recent.committedItems.map { it.key })
                    assertEquals(keys.size, requireNotNull(recent.adapter).itemCount)
                    assertEquals(NativeHomeKind.HEADER, recent.committedItems[0].kind)
                    assertEquals("markdown-drafts", recent.committedItems[0].key)
                    assertEquals(0, draftsCalls)
                    assertEquals(0, documentCalls)
                    assertEquals(0, headerCalls)
                }
                fun assertInheritedPadding(expectedDirection: Int) {
                    assertSame(host, home.parent)
                    assertTrue(home.isLayoutDirectionResolved)
                    assertEquals(expectedDirection, home.layoutDirection)
                    assertTrue(home.isPaddingRelative)
                    assertEquals(home.context.readerDp(7), home.paddingStart)
                    assertEquals(home.context.readerDp(11), home.paddingEnd)
                    assertEquals(home.context.readerDp(if (expectedDirection == View.LAYOUT_DIRECTION_RTL) 11 else 7), home.paddingLeft)
                    assertEquals(home.context.readerDp(if (expectedDirection == View.LAYOUT_DIRECTION_RTL) 7 else 11), home.paddingRight)
                    assertEquals(home.context.readerDp(3), home.paddingTop)
                    assertEquals(home.context.readerDp(5), home.paddingBottom)
                    assertTrue(home.isLaidOut && header.height > 0 && recent.height > 0)
                }
                fun assertFallbackAtStart() {
                    assertMembership()
                    assertFalse(inlineHeading.isShown)
                    assertFalse(inlineDrafts.isShown)
                    val row = firstHeader()
                    val drafts = listDrafts()
                    assertTrue(row.height >= home.context.readerDp(48))
                    assertTrue(drafts.isShown && drafts.isEnabled)
                    assertTrue(drafts.width >= home.context.readerDp(48) && drafts.height >= home.context.readerDp(48))
                    assertFullBounds(drafts)
                    assertEquals(1, nativeTestViews(home).count {
                        it.contentDescription?.toString() == "Resume Markdown drafts" && nativeHomeBounds(it) != null
                    })
                    val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    assertEquals("Continue reading", title.text.toString())
                    assertTrue(title.height >= requireNotNull(title.layout).height + title.compoundPaddingTop + title.compoundPaddingBottom)
                }
                try {
                    scenario.onActivity { activity ->
                        val context = activity.createConfigurationContext(android.content.res.Configuration(activity.resources.configuration).apply {
                            // Fit a real 900dp local wide viewport inside an ordinary >=900px owned window.
                            // This is component geometry, not a change to the phone's display or globals.
                            densityDpi = 160
                            fontScale = scale
                        })
                        val ownerWidth = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                        val ownerHeight = activity.window.decorView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                        assertTrue("The owned fixture must contain the complete wide header", ownerWidth >= context.readerDp(900))
                        assertTrue("The owned fixture must contain the complete short Home", ownerHeight >= context.readerDp(340))
                        home = NativeReaderHome(context)
                        created = true
                        home.apply {
                            // First render must not eagerly resolve inherited padding through an RTL callback.
                            // setPaddingRelative is a public unresolved-padding seam; do not read padding here.
                            setPaddingRelative(context.readerDp(7), context.readerDp(3), context.readerDp(11), context.readerDp(5))
                            assertFalse("Fresh Home inherits its unresolved direction", isLayoutDirectionResolved)
                            onMarkdownDrafts = { draftsCalls++ }
                            onRecent = { documentCalls++ }
                            onResume = { documentCalls++ }
                            onSettings = { headerCalls++ }
                            onAbout = { headerCalls++ }
                            render(state)
                        }
                        host = FrameLayout(activity).apply {
                            layoutDirection = direction
                            addView(home, FrameLayout.LayoutParams(context.readerDp(expectedWidth), context.readerDp(340)))
                        }
                        activity.setContentView(host)
                        recent = home.nativeHomeSection(0)
                        manager = recent.layoutManager as LinearLayoutManager
                        adapter = recent.adapter
                        inlineHeading = requireNotNull(home.findViewWithTag<TextView>("inline-recent-heading"))
                        inlineDrafts = requireNotNull(home.findViewWithTag<NativeMaterialButtonView>("inline-recent-drafts"))
                        settings = requireNotNull(home.button("Settings"))
                        brand = requireNotNull(home.button("About AllDoc"))
                        header = (brand.parent as View).parent as View
                    }
                    awaitView(scenario) { settled() && home.hasWindowFocus() && recent.isPointerInputAdmitted &&
                        recent.committedItems.size == documents.size + 2 &&
                        manager.findViewByPosition(0)?.let { it.tag == "markdown-drafts" &&
                            it.findViewWithTag<View>("document-primary-action")?.isEnabled == true } == true }
                    val reversedDirection = if (direction == View.LAYOUT_DIRECTION_RTL) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
                    scenario.onActivity {
                        assertInheritedPadding(direction)
                        host.layoutDirection = reversedDirection
                    }
                    awaitView(scenario) { settled() && home.isLayoutDirectionResolved && home.layoutDirection == reversedDirection }
                    scenario.onActivity {
                        assertInheritedPadding(reversedDirection)
                        // Return to the original geometry before the existing focus/anchor assertions.
                        host.layoutDirection = direction
                        home.setPaddingRelative(0, 0, 0, 0)
                        home.render(state)
                    }
                    awaitView(scenario) { settled() && home.isLayoutDirectionResolved && home.layoutDirection == direction &&
                        recent.isPointerInputAdmitted && manager.findViewByPosition(0)?.let {
                            it.tag == "markdown-drafts" && it.findViewWithTag<View>("document-primary-action")?.isEnabled == true
                        } == true }
                    scenario.onActivity {
                        assertEquals(0, home.paddingLeft)
                        assertEquals(0, home.paddingRight)
                        assertEquals(0, home.paddingTop)
                        assertEquals(0, home.paddingBottom)
                        keys = recent.committedItems.map { it.key }
                        assertFallbackAtStart()
                        if (scale == 3f) {
                            assertEquals("The enlarged-text fallback is genuinely wide", home.context.readerDp(900), home.width)
                            val title = requireNotNull(firstHeader().findViewWithTag<TextView>("document-title"))
                            assertTrue("The actual title layout exceeds the 48dp combined-row height",
                                requireNotNull(title.layout).height > home.context.readerDp(48))
                            assertFullBounds(title)
                            assertFullBounds(listDrafts())
                            assertFalse(inlineHeading.isShown || inlineDrafts.isShown)
                        }
                        assertTrue(nativeTestRequestFocus(listDrafts()))
                        assertTrue(listDrafts().hasFocus())
                    }
                    if (scale == 1f) {
                        scenario.onActivity { resize(900) }
                        awaitView(scenario) { settled() && inlineHeading.isShown && inlineDrafts.hasFocus() &&
                            manager.findViewByPosition(0)?.height == 0 }
                        scenario.onActivity {
                            assertMembership()
                            val row = firstHeader()
                            val decorated = android.graphics.Rect()
                            manager.getDecoratedBoundsWithMargins(row, decorated)
                            assertEquals("The retained header leaves no row or decoration runway", 0, decorated.height())
                            assertFalse(row.isFocusable || row.isClickable)
                            val oldDrafts = listDrafts()
                            assertFalse(oldDrafts.isShown)
                            assertFalse(oldDrafts.isFocusable || oldDrafts.isEnabled)
                            assertFalse(requireNotNull(row.findViewWithTag<View>("document-title")).isShown)
                            oldDrafts.performClick()
                            row.performClick()
                            assertEquals("Retained collapsed controls must not open Drafts", 0, draftsCalls)
                            assertMembership()
                            assertEquals(1, nativeTestViews(home).count {
                                it.contentDescription?.toString() == "Resume Markdown drafts" && nativeHomeBounds(it) != null
                            })
                            assertSame(inlineDrafts, home.findFocus())
                            assertEquals(home.context.readerDp(48), header.height)
                            for (view in listOf(brand, settings, inlineDrafts)) {
                                assertTrue(view.width >= home.context.readerDp(48) && view.height >= home.context.readerDp(48))
                                assertFullBounds(view)
                            }
                            assertEquals(home.context.readerDp(56), brand.width)
                            assertEquals(home.context.readerDp(48), brand.height)
                            assertEquals("Continue reading", inlineHeading.text.toString())
                            assertFullText(inlineHeading)
                            assertCompleteLabel(inlineDrafts, inlineDrafts.label.getText())
                            val whole = requireNotNull(nativeHomeBounds(home, clipped = false))
                            val mark = requireNotNull(nativeHomeBounds(brand, clipped = false))
                            val title = requireNotNull(nativeHomeBounds(inlineHeading, clipped = false))
                            val action = requireNotNull(nativeHomeBounds(inlineDrafts, clipped = false))
                            val end = requireNotNull(nativeHomeBounds(settings, clipped = false))
                            assertEquals(whole.centerX(), mark.centerX(), 1f)
                            if (direction == View.LAYOUT_DIRECTION_LTR) {
                                assertTrue(whole.left <= title.left && title.right <= mark.left)
                                assertTrue(mark.right <= action.left && action.right <= end.left)
                            } else {
                                assertTrue(whole.right >= title.right && title.left >= mark.right)
                                assertTrue(mark.left >= action.right && action.left >= end.right)
                            }
                        }
                        var heroTop = 0f
                        lateinit var library: NativeHomeCollectionView
                        scenario.onActivity {
                            heroTop = requireNotNull(nativeHomeBounds(requireNotNull(manager.findViewByPosition(1)), clipped = false)).top
                            library = home.nativeHomeSection(1)
                            assertTrue(requireNotNull(home.button("Library")).performClick())
                        }
                        awaitView(scenario) { home.button("Library")?.isSelected == true && library.isPointerInputAdmitted &&
                            !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout &&
                            !library.hasPendingAdapterUpdates() }
                        scenario.onActivity {
                            assertEquals(home.context.readerDp(900), home.width)
                            assertEquals(home.context.readerDp(340), home.height)
                            assertTrue(requireNotNull(home.button("Recents")).performClick())
                        }
                        // No render, resize or layout request: ordinary tab completion must
                        // restore the eligible heading using the unchanged measured geometry.
                        awaitView(scenario) { settled() && home.button("Recents")?.isSelected == true &&
                            recent.isPointerInputAdmitted && !recent.hasPendingAdapterUpdates() &&
                            inlineHeading.isShown && inlineDrafts.isShown && inlineDrafts.isEnabled &&
                            manager.findViewByPosition(1)?.isShown == true }
                        scenario.onActivity {
                            assertMembership()
                            assertEquals(home.context.readerDp(900), home.width)
                            assertEquals(home.context.readerDp(340), home.height)
                            assertTrue(inlineHeading.isShown && inlineDrafts.isShown && inlineDrafts.isEnabled)
                            assertFullText(inlineHeading); assertCompleteLabel(inlineDrafts, inlineDrafts.label.getText())
                            assertEquals(1, nativeTestViews(home).count {
                                it.contentDescription?.toString() == "Resume Markdown drafts" && nativeHomeBounds(it) != null
                            })
                            // A zero-height header may stay outside the attached range when
                            // the list restores its first positive-height document anchor.
                            manager.findViewByPosition(0)?.let { row ->
                                assertEquals("markdown-drafts", row.tag)
                                val decorated = android.graphics.Rect()
                                manager.getDecoratedBoundsWithMargins(row, decorated)
                                assertEquals(0, decorated.height())
                                val drafts = requireNotNull(row.findViewWithTag<View>("document-primary-action"))
                                assertFalse(drafts.isShown || drafts.isEnabled || drafts.isFocusable)
                            }
                            assertEquals("Tab return must not add a separate heading runway", heroTop,
                                requireNotNull(nativeHomeBounds(requireNotNull(manager.findViewByPosition(1)), clipped = false)).top, 0f)
                            // Re-establish only the original keyboard precondition after the
                            // roundtrip oracle; tab selection need not retain Drafts focus.
                            assertTrue(nativeTestRequestFocus(inlineDrafts))
                            resize(360)
                        }
                        awaitView(scenario) { settled() && !inlineDrafts.isShown &&
                            manager.findViewByPosition(0)?.findViewWithTag<View>("document-primary-action")?.hasFocus() == true }
                        scenario.onActivity {
                            assertFallbackAtStart()
                            assertSame(listDrafts(), home.findFocus())
                            resize(900)
                        }
                        awaitView(scenario) { settled() && inlineDrafts.hasFocus() }
                        scenario.onActivity { manager.scrollToPositionWithOffset(7, -home.context.readerDp(12)) }
                        awaitView(scenario) { settled() && manager.findViewByPosition(7) != null && manager.findViewByPosition(0) == null }
                        lateinit var anchorKey: String
                        var anchorTop = 0
                        scenario.onActivity {
                            assertTrue(nativeTestRequestFocus(inlineDrafts))
                            anchorKey = recent.committedItems[7].key
                            anchorTop = manager.getDecoratedTop(requireNotNull(manager.findViewByPosition(7))) - recent.paddingTop
                            resize(360)
                        }
                        awaitView(scenario) { settled() && settings.hasFocus() && manager.findViewByPosition(7) != null }
                        scenario.onActivity {
                            assertMembership()
                            assertEquals(anchorKey, requireNotNull(manager.findViewByPosition(7)).tag)
                            assertEquals("Fallback keeps the current document's exact viewport offset", anchorTop,
                                manager.getDecoratedTop(requireNotNull(manager.findViewByPosition(7))) - recent.paddingTop)
                            assertSame("An offscreen Drafts row cannot pull focus or the viewport back to the top", settings, home.findFocus())
                            assertFullBounds(settings)
                            assertNull(manager.findViewByPosition(0))
                            resize(900)
                        }
                        awaitView(scenario) { settled() && inlineHeading.isShown && settings.hasFocus() }
                        scenario.onActivity {
                            assertMembership()
                            assertSame("A later merge must not steal unrelated Settings focus", settings, home.findFocus())
                            assertEquals(anchorKey, requireNotNull(manager.findViewByPosition(7)).tag)
                            assertEquals(anchorTop, manager.getDecoratedTop(requireNotNull(manager.findViewByPosition(7))) - recent.paddingTop)
                            assertTrue(nativeTestRequestFocus(inlineDrafts))
                            val down = SystemClock.uptimeMillis()
                            assertTrue(inlineDrafts.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)))
                            home.render(state.copy(hasMarkdownDrafts = false))
                            // The old control can receive a release in this UI turn, before the next layout.
                            inlineDrafts.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
                            inlineDrafts.performClick()
                            assertEquals(0, draftsCalls)
                            assertEquals(0, documentCalls)
                        }
                    }
                } finally { scenario.onActivity { if (created) home.release() } }
            }
        }
    }

    @Test fun reconstructedHomeRestoresOwnedHeaderFocusUnlessNewerKeyboardInputWins() {
        launchReaderTestActivity().use { scenario ->
            lateinit var context: android.content.Context
            lateinit var host: FrameLayout
            lateinit var home: NativeReaderHome
            lateinit var recent: NativeHomeCollectionView
            var owned: NativeReaderHome? = null
            var expectedWidth = 360
            var expectedHeight = 640
            var draftsCalls = 0
            var headerCalls = 0
            var documentCalls = 0
            val documents = (1L..8L).map { id -> StoredDocument("recreated-home-$id",
                DocumentMetadata("Reading notes $id.md", "text/markdown", 1024), DocumentState(), id) }
            val state = NativeReaderHomeState(recent = documents, currentTitle = documents.first().title,
                currentHash = documents.first().hash, hasMarkdownDrafts = true,
                colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                    Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE))
            fun settled() = home.width == context.readerDp(expectedWidth) && home.height == context.readerDp(expectedHeight) &&
                home.hasWindowFocus() && !home.isLayoutRequested && !recent.isLayoutRequested && !recent.isComputingLayout &&
                recent.committedItems.size == documents.size + 2
            fun visibleDrafts() = nativeTestViews(home).singleOrNull {
                it.contentDescription?.toString() == "Resume Markdown drafts" && nativeHomeBounds(it) != null
            }
            fun assertQuiet() {
                assertEquals("Restoring focus must not open drafts", 0, draftsCalls)
                assertEquals("Restoring focus must not activate a header action", 0, headerCalls)
                assertEquals("Restoring focus must not open a document", 0, documentCalls)
                assertEquals("Exactly one current Drafts control remains visible", 1, nativeTestViews(home).count {
                    it.contentDescription?.toString() == "Resume Markdown drafts" && nativeHomeBounds(it) != null
                })
            }
            fun assertVisibleFocus(target: View) {
                assertSame(target, home.findFocus())
                assertTrue(target.isAttachedToWindow && target.isShown && target.isEnabled && target.hasFocus())
                val whole = requireNotNull(nativeHomeBounds(target, clipped = false))
                val visible = requireNotNull(nativeHomeBounds(target))
                assertEquals(whole.left, visible.left, 1f)
                assertEquals(whole.top, visible.top, 1f)
                assertEquals(whole.right, visible.right, 1f)
                assertEquals(whole.bottom, visible.bottom, 1f)
                assertTrue(target.width >= context.readerDp(48) && target.height >= context.readerDp(48))
                assertQuiet()
            }
            fun saveFrom(target: View): Bundle {
                assertTrue(nativeTestRequestFocus(target))
                assertFalse("The saved owner is actual non-touch keyboard focus", home.isInTouchMode)
                assertVisibleFocus(target)
                return home.saveHomeState()
            }
            fun mount(widthDp: Int, heightDp: Int, saved: Bundle? = null, initialInactive: Boolean = false) {
                val previous = owned
                previous?.let { it.release(); host.removeView(it) }
                expectedWidth = widthDp
                expectedHeight = heightDp
                home = NativeReaderHome(context)
                owned = home
                home.onMarkdownDrafts = { draftsCalls++ }
                home.onSettings = { headerCalls++ }
                home.onAbout = { headerCalls++ }
                home.onRecent = { documentCalls++ }
                home.onResume = { documentCalls++ }
                saved?.let(home::restoreHomeState)
                if (!initialInactive) home.render(state)
                host.addView(home, FrameLayout.LayoutParams(context.readerDp(widthDp), context.readerDp(heightDp)))
                assertTrue(home.isAttachedToWindow)
                assertFalse("A replacement Home has not reused its predecessor's measured layout", home.isLaidOut)
                if (initialInactive) {
                    // Framework/default focus before the first route bind must not consume the saved role.
                    val initial = requireNotNull(home.button("Open"))
                    assertTrue(nativeTestRequestFocus(initial))
                    assertSame(initial, home.findFocus())
                    home.render(state.copy(active = false))
                }
                recent = home.nativeHomeSection(0)
                if (previous != null) {
                    assertNotSame("This must exercise a new Home, not a resize", previous, home)
                    assertFalse(previous.isAttachedToWindow)
                }
            }
            try {
                scenario.onActivity { activity ->
                    context = activity.createConfigurationContext(android.content.res.Configuration(activity.resources.configuration).apply {
                        densityDpi = 160
                        fontScale = 1f
                    })
                    val ownerWidth = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
                    val ownerHeight = activity.window.decorView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                    assertTrue(ownerWidth >= context.readerDp(900) && ownerHeight >= context.readerDp(640))
                    host = FrameLayout(activity)
                    activity.setContentView(host)
                    mount(360, 640)
                }
                awaitView(scenario) { settled() && recent.isPointerInputAdmitted && visibleDrafts()?.isEnabled == true }
                lateinit var savedDrafts: Bundle
                scenario.onActivity {
                    val oldDrafts = requireNotNull(visibleDrafts())
                    assertEquals("The saved source is the actual portrait list action", "document-primary-action", oldDrafts.tag)
                    savedDrafts = saveFrom(oldDrafts)
                    mount(360, 640, savedDrafts, initialInactive = true)
                }
                awaitView(scenario) { settled() && !requireNotNull(home.button("Open")).isEnabled && visibleDrafts() != null }
                scenario.onActivity {
                    assertFalse("Initial inactive construction must not activate the saved Drafts owner", requireNotNull(visibleDrafts()).hasFocus())
                    assertQuiet()
                    home.render(state)
                }
                awaitView(scenario) { settled() && recent.isPointerInputAdmitted && visibleDrafts()?.hasFocus() == true }
                scenario.onActivity {
                    assertVisibleFocus(requireNotNull(visibleDrafts()))
                    val savedAbout = saveFrom(requireNotNull(home.button("About AllDoc")))
                    mount(900, 340, savedAbout, initialInactive = true)
                }
                awaitView(scenario) { settled() && !requireNotNull(home.button("Open")).isEnabled && visibleDrafts() != null }
                scenario.onActivity {
                    assertFalse(requireNotNull(home.button("About AllDoc")).hasFocus())
                    assertQuiet()
                    home.render(state)
                }
                awaitView(scenario) { settled() && requireNotNull(home.button("About AllDoc")).hasFocus() }
                lateinit var newerSettings: View
                scenario.onActivity {
                    assertVisibleFocus(requireNotNull(home.button("About AllDoc")))
                    assertEquals("The distinct wide replacement uses its inline Drafts presentation", "inline-recent-drafts", requireNotNull(visibleDrafts()).tag)
                    val savedAbout = saveFrom(requireNotNull(home.button("About AllDoc")))
                    mount(360, 640, savedAbout)
                    newerSettings = requireNotNull(home.button("Settings"))
                    assertTrue(nativeTestRequestFocus(newerSettings))
                    assertSame(newerSettings, home.findFocus())
                    assertFalse(home.isLaidOut)
                    // This real, non-activating key dispatch retires a still-pending saved role.
                    // It does not claim to emulate ViewRoot's Tab/focus navigation.
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        home.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_SHIFT_LEFT,
                            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                    }
                    assertSame(newerSettings, home.findFocus())
                    assertEquals(0, headerCalls)
                    assertEquals(0, draftsCalls)
                    assertEquals(0, documentCalls)
                }
                awaitView(scenario) { settled() && recent.isPointerInputAdmitted && newerSettings.hasFocus() }
                scenario.onActivity {
                    assertVisibleFocus(newerSettings)
                    assertFalse(requireNotNull(home.button("About AllDoc")).hasFocus())
                    home.render(state)
                    home.requestLayout()
                }
                awaitView(scenario) { settled() && newerSettings.hasFocus() }
                scenario.onActivity { assertVisibleFocus(newerSettings) }
            } finally { scenario.onActivity { owned?.release(); owned = null } }
        }
    }

    @Test fun finalRowsRemainReachableWithHeaderOpenInBothLanesAtLargeFont() {
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = (1L..30L).map { id -> LibraryDocument(id, null, "Quarterly review $id.pptx", mime,
            1024, "content://native-home-clearance/$id", 1, 1) }
        val recent = documents.map { document -> StoredDocument("clearance-${document.id}",
            DocumentMetadata(document.title, mime, 1024), DocumentState(), document.id) }
        for (scale in listOf(1f, 2f)) launchReaderTestActivity().use { scenario ->
            lateinit var owner: ReaderTestActivity
            lateinit var home: NativeReaderHome
            lateinit var viewport: android.widget.FrameLayout
            var openedRecent: String? = null
            var openedLibrary: LibraryDocument? = null
            scenario.onActivity { activity ->
                owner = activity
                val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                    applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = scale })
                }
                home = NativeReaderHome(context).apply {
                    onRecent = { openedRecent = it }
                    onLibrary = { openedLibrary = it }
                    render(NativeReaderHomeState(recent = recent, entries = documents.map { LibraryEntry.Document(it) },
                        colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)))
                }
                viewport = android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    val ownerWidth = activity.window.decorView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                    val heightDp = 640
                    addView(home, android.widget.FrameLayout.LayoutParams(
                        minOf((360 * density).toInt(), ownerWidth), (heightDp * density).toInt()))
                }
                activity.setContentView(viewport)
            }
            try {
                for (library in listOf(false, true)) {
                    if (library) scenario.onActivity { assertTrue(requireNotNull(home.button("Library")).performClick()) }
                    lateinit var collection: NativeHomeCollectionView
                    awaitView(scenario) {
                        val candidate = owner.nativeHomeCollection(library)
                        val kind = if (library) NativeHomeKind.COVER else NativeHomeKind.RECENT
                        val documentCount = candidate?.adapter?.let { adapter ->
                            (0 until adapter.itemCount).count { adapter.getItemViewType(it) == kind.ordinal }
                        }
                        if (candidate != null && documentCount == documents.size &&
                            home.button("Open")?.isEnabled == true && !candidate.isComputingLayout && !candidate.isLayoutRequested) {
                            collection = candidate
                            true
                        } else false
                    }
                    scenario.onActivity { collection.scrollToPosition(requireNotNull(collection.adapter).itemCount - 1) }
                    var previousGeometry: List<Float>? = null
                    awaitView(scenario) {
                        if (home.isLayoutRequested || collection.isComputingLayout || collection.isLayoutRequested) {
                            previousGeometry = null
                            false
                        } else if (collection.canScrollVertically(1)) {
                            collection.scrollBy(0, collection.height)
                            previousGeometry = null
                            false
                        } else {
                            val row = owner.nativeHomeRow(documents.last().title, library)
                            val rowBounds = row?.let { nativeHomeBounds(it, clipped = false) }
                            val collectionBounds = nativeHomeBounds(collection, clipped = false)
                            if (row == null || rowBounds == null || collectionBounds == null || row.isLayoutRequested) {
                                previousGeometry = null
                                false
                            } else {
                                val geometry = listOf(home.height.toFloat(), collection.height.toFloat(),
                                    rowBounds.left, rowBounds.top, rowBounds.right, rowBounds.bottom,
                                    collectionBounds.left, collectionBounds.top, collectionBounds.right, collectionBounds.bottom)
                                val stable = previousGeometry == geometry
                                previousGeometry = geometry
                                stable
                            }
                        }
                    }
                    scenario.onActivity {
                        val homeBounds = requireNotNull(nativeHomeBounds(home, clipped = false))
                        val homeVisible = requireNotNull(nativeHomeBounds(home))
                        val ownerBounds = requireNotNull(nativeHomeBounds(viewport))
                        val fixtureDetail = "font=$scale home=$homeBounds visible=$homeVisible owner=$ownerBounds"
                        assertEquals("The fixture width must fit its visible owner: $fixtureDetail", homeBounds.width(), homeVisible.width(), 1f)
                        assertEquals("The fixture height must fit its visible owner: $fixtureDetail", homeBounds.height(), homeVisible.height(), 1f)
                        assertTrue("The complete fixture must stay inside its owner: $fixtureDetail",
                            homeBounds.left >= ownerBounds.left - 1f && homeBounds.top >= ownerBounds.top - 1f &&
                                homeBounds.right <= ownerBounds.right + 1f && homeBounds.bottom <= ownerBounds.bottom + 1f)
                        val row = requireNotNull(owner.nativeHomeRow(documents.last().title, library))
                        val full = requireNotNull(nativeHomeBounds(row, clipped = false))
                        val visible = requireNotNull(nativeHomeBounds(row))
                        val openButton = requireNotNull(home.button("Open"))
                        val viewport = requireNotNull(nativeHomeBounds(collection))
                        val detail = "lane=$library font=$scale row=$full visible=$visible viewport=$viewport"
                        assertEquals("Final row width must remain visible: $detail", full.width(), visible.width(), 1f)
                        assertEquals("Final row height must remain visible: $detail", full.height(), visible.height(), 1f)
                        assertEquals("The collection no longer reserves a floating-action runway", home.context.readerDp(12), collection.paddingBottom)
                        assertTrue("The final row clears the collection's trailing inset: $detail",
                            full.bottom <= viewport.bottom - collection.paddingBottom + 1f)
                        if (openButton.isShown) {
                            val open = requireNotNull(nativeHomeBounds(openButton, clipped = false))
                            val openVisible = requireNotNull(nativeHomeBounds(openButton))
                            assertEquals("Open width must remain visible: $detail", open.width(), openVisible.width(), 1f)
                            assertEquals("Open height must remain visible: $detail", open.height(), openVisible.height(), 1f)
                            assertTrue("Open belongs above the collection viewport", open.bottom <= viewport.top + 1f)
                            assertFalse("Open must not obscure the last document: $detail", android.graphics.RectF.intersects(full, open))
                        }
                        assertEquals(documents.last().title, row.tooltipText?.toString())
                        val node = row.createAccessibilityNodeInfo()
                        try {
                            assertEquals("${documents.last().title}, Presentation", node.contentDescription?.toString())
                            assertTrue(node.isEnabled && node.isClickable)
                        } finally { @Suppress("DEPRECATION") node.recycle() }
                        assertTrue("The unobscured last document remains actionable", row.performClick())
                        if (library) assertEquals(documents.last(), openedLibrary)
                        else assertEquals(recent.last().hash, openedRecent)
                    }
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test(timeout = 35_000)
    fun compactLibraryFocusRevealsFittedCaptionWithoutWholeRowOverscroll() {
        launchReaderTestActivity().use { scenario ->
            lateinit var library: NativeHomeCollectionView
            var mountedLibrary: NativeHomeCollectionView? = null
            lateinit var manager: androidx.recyclerview.widget.StaggeredGridLayoutManager
            val opened = mutableListOf<String>()
            val items = (0..7).map { NativeHomeItem("caption-$it", "Report $it.pptx", NativeHomeKind.COVER,
                mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation") }
            val target = 3
            fun row() = requireNotNull(library.findViewHolderForAdapterPosition(target)).itemView
            fun predecessor() = requireNotNull(library.findViewHolderForAdapterPosition(target - 1)).itemView
            fun title() = requireNotNull(row().findViewWithTag<smallthingz.ui.components.NativeText>("document-title"))
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                        applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
                    }
                    val palette = NativeReaderTheme.palette(context, AppAppearance(AppTheme.LIGHT, paper = true, tint = false))
                    val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
                        palette.raised, palette.muted, Color.WHITE, field = palette.field, onAccent = palette.onAccent,
                        paperTexture = palette.paper, basePalette = palette.colorScheme.pageControls, colorScheme = palette.colorScheme)
                    library = NativeHomeCollectionView(context, true).apply {
                        setCompactLibraryRows(true)
                        bind(items, true, { true }, colors, 0, { item, _ -> opened.add(item.key) }, {}, { false })
                    }
                    mountedLibrary = library
                    manager = library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager
                    activity.setContentView(FrameLayout(activity).apply {
                        setBackgroundColor(palette.surface)
                        addView(library, FrameLayout.LayoutParams(context.readerDp(360), context.readerDp(200)))
                    })
                }
                awaitView(scenario) { library.hasWindowFocus() && !library.isLayoutRequested && library.adapter?.itemCount == items.size }
                scenario.onActivity { activity ->
                    if (library.isInTouchMode) {
                        val now = SystemClock.uptimeMillis()
                        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) activity.window.injectInputEvent(
                            KeyEvent(now, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_DPAD_DOWN, 0, 0,
                                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD))
                    }
                    manager.scrollToPositionWithOffset(target, 0)
                }
                awaitView(scenario) { !library.isInTouchMode && !library.isLayoutRequested &&
                    library.scrollState == RecyclerView.SCROLL_STATE_IDLE && library.findViewHolderForAdapterPosition(target) != null }
                for (oversized in listOf(false, true)) {
                    var targetOffset = 0
                    scenario.onActivity {
                        val available = if (oversized) title().height + library.context.readerDp(8)
                            else row().height + title().height
                        val caption = Rect(0, 0, title().width, title().height)
                        (row() as ViewGroup).offsetDescendantRectToMyCoords(title(), caption)
                        val margins = row().layoutParams as RecyclerView.LayoutParams
                        val rowGap = manager.getBottomDecorationHeight(row()) + manager.getTopDecorationHeight(row()) +
                            margins.topMargin + margins.bottomMargin
                        val nextHeight = available + library.paddingTop + library.paddingBottom
                        // Arrange the clipped target with a visible tail of its attached predecessor.
                        // Layout setup is complete before the ordinary Window key; no test scroll follows it.
                        targetOffset = maxOf(nextHeight + library.context.readerDp(8) - caption.bottom - library.paddingTop,
                            rowGap + library.context.readerDp(8))
                        library.layoutParams = library.layoutParams.apply { height = nextHeight }
                        manager.scrollToPositionWithOffset(target - 1, 0)
                    }
                    awaitView(scenario) { !library.isLayoutRequested && !library.isComputingLayout &&
                        library.findViewHolderForAdapterPosition(target - 1) != null }
                    scenario.onActivity { assertTrue(predecessor().requestFocus()) }
                    awaitView(scenario) { library.scrollState == RecyclerView.SCROLL_STATE_IDLE && !library.isLayoutRequested }
                    scenario.onActivity { manager.scrollToPositionWithOffset(target, targetOffset) }
                    awaitView(scenario) { !library.isLayoutRequested && !library.isComputingLayout &&
                        library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                        library.findViewHolderForAdapterPosition(target - 1) != null &&
                        library.findViewHolderForAdapterPosition(target) != null }
                    var beforeCaption = RectF()
                    var paddedBottom = 0f
                    var rowTop = 0
                    scenario.onActivity { activity ->
                        assertSame("The adjacent predecessor must own the Window key", predecessor(), library.findFocus())
                        assertFalse(library.isInTouchMode)
                        val available = library.height - library.paddingTop - library.paddingBottom
                        assertEquals("Exercise both the normal-height and oversized row contracts", oversized, row().height > available)
                        assertTrue(title().height <= available)
                        assertTrue("Both native focus candidates must intersect the viewport", predecessor().bottom > 0 &&
                            row().top < library.height)
                        beforeCaption = requireNotNull(nativeHomeBounds(title(), clipped = false))
                        val viewport = requireNotNull(nativeHomeBounds(library))
                        assertTrue("Fixture must reproduce a clipped caption before the production reveal", beforeCaption.bottom > viewport.bottom)
                        paddedBottom = viewport.bottom - library.paddingBottom
                        rowTop = row().top
                        // Let ViewRoot perform the same predecessor-to-target traversal as the real Library case.
                        val downTime = SystemClock.uptimeMillis()
                        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) activity.window.injectInputEvent(
                            KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_DPAD_DOWN, 0, 0,
                                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD))
                    }
                    awaitView(scenario) { library.findViewHolderForAdapterPosition(target)?.itemView?.isFocused == true &&
                        library.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                        !library.isLayoutRequested && !library.isComputingLayout }
                    scenario.onActivity {
                        val after = requireNotNull(nativeHomeBounds(title(), clipped = false))
                        assertEquals("The entire title must be exposed", after, nativeHomeBounds(title()))
                        assertEquals("Only the fitted caption needs to reach the padded edge", paddedBottom, after.bottom, 1f)
                        assertEquals("Do not scroll extra metadata/cover space into view", beforeCaption.bottom - paddedBottom,
                            (rowTop - row().top).toFloat(), 1f)
                        assertEquals(items[target].title, title().getText())
                        assertSame(row(), library.findFocus())
                        assertTrue("A reveal cannot open the document", opened.isEmpty())
                    }
                }
            } finally { scenario.onActivity { mountedLibrary?.release() } }
        }
    }

    @Test(timeout = 45_000)
    fun dpadTraversesRecycledLibraryRowsAndOpensTheVisibleLastCaptionAtDoubleFontSize() = verifyRecycledLibraryDpad(false)

    @Test(timeout = 45_000) fun populatedCompactLandscapeLibraryTraversesAndOpensAtDoubleFontSize() =
        verifyRecycledLibraryDpad(true)

    @Test(timeout = 35_000)
    fun deferredLibraryDpadFollowsOnlyTheSameParkedFocusOwner() {
        // This mounted coordinator test controls the framework miss and subsequent attach.
        // The ordinary Library test above still exercises real Window D-pad traversal.
        launchReaderTestActivity().use { scenario ->
            for ((boundaryExternal, focusLeftWindowCollection) in listOf(
                false to false, false to true, true to false, true to true,
            )) {
                val keys = if (boundaryExternal) listOf("prior", "source", "next") else listOf("source", "next")
                val sourcePosition = if (boundaryExternal) 1 else 0
                val targetPosition = sourcePosition + 1
                lateinit var recycler: RecyclerView
                lateinit var outside: View
                lateinit var manager: androidx.recyclerview.widget.StaggeredGridLayoutManager
                var park: String? = null
                var nativeSearches = 0
                var navigation: smallthingz.ui.alldoc.AllDocHomeGridFocus.CompactDpadNavigation? = null
                try {
                    scenario.onActivity { activity ->
                        activity.verifyTestDisplay()
                        recycler = RecyclerView(activity).apply {
                            isFocusable = true
                            clipToPadding = false
                            if (boundaryExternal) setPadding(0, 0, 0, 32)
                        }
                        outside = View(activity).apply { isFocusable = true }
                        manager = object : androidx.recyclerview.widget.StaggeredGridLayoutManager(1, RecyclerView.VERTICAL) {
                            override fun onRequestChildFocus(parent: RecyclerView, state: RecyclerView.State,
                                child: View, focused: View?): Boolean =
                                boundaryExternal || super.onRequestChildFocus(parent, state, child, focused)

                            override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View,
                                rect: Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean =
                                !boundaryExternal && super.requestChildRectangleOnScreen(parent, child, rect,
                                    immediate, focusedChildVisible)
                        }
                        recycler.layoutManager = manager
                        recycler.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                            override fun getItemCount() = keys.size
                            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                                val row = View(parent.context).apply {
                                    isFocusable = true
                                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                        if (boundaryExternal) 295 else activity.readerDp(520))
                                }
                                return object : RecyclerView.ViewHolder(row) {}
                            }

                            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                                holder.itemView.tag = keys[position]
                            }
                        }
                        activity.setContentView(FrameLayout(activity).apply {
                            addView(recycler, FrameLayout.LayoutParams(activity.readerDp(260),
                                if (boundaryExternal) 407 else activity.readerDp(180)))
                            addView(outside, FrameLayout.LayoutParams(activity.readerDp(48), activity.readerDp(48),
                                android.view.Gravity.BOTTOM))
                        })
                        if (boundaryExternal) manager.scrollToPositionWithOffset(sourcePosition, 237)
                        val paint = smallthingz.ui.components.NativeColorScheme.fallback(false).pageControls
                        navigation = smallthingz.ui.alldoc.AllDocHomeGridFocus(recycler, paint).compactDpadNavigation(
                            canNavigate = { true },
                            documentKeyAt = { keys.getOrNull(it) },
                            boundDocumentKey = { it.tag as? String },
                            ownerRevision = { 1L },
                            nativeFocusSearch = { _, _ -> nativeSearches++; if (boundaryExternal) outside else null },
                            parkedDocumentKey = { park },
                        )
                    }
                    awaitView(scenario) {
                        recycler.hasWindowFocus() && !recycler.isLayoutRequested &&
                            recycler.findViewHolderForAdapterPosition(sourcePosition) != null
                    }
                    scenario.onActivity { activity ->
                        if (recycler.isInTouchMode) {
                            val now = SystemClock.uptimeMillis()
                            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                                activity.window.injectInputEvent(KeyEvent(now, SystemClock.uptimeMillis(), action,
                                    KeyEvent.KEYCODE_DPAD_DOWN, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD))
                            }
                        }
                    }
                    awaitView(scenario) { !recycler.isInTouchMode }
                    if (boundaryExternal) {
                        scenario.onActivity { manager.scrollToPositionWithOffset(sourcePosition, 237) }
                        awaitView(scenario) { !recycler.isLayoutRequested && !recycler.isComputingLayout &&
                            recycler.findViewHolderForAdapterPosition(sourcePosition) != null }
                    }
                    scenario.onActivity {
                        val first = requireNotNull(recycler.findViewHolderForAdapterPosition(sourcePosition)).itemView
                        assertTrue(first.requestFocus())
                        assertSame(first, recycler.findFocus())
                        assertNull("The next committed row starts unattached", recycler.findViewHolderForAdapterPosition(targetPosition))
                        if (boundaryExternal) {
                            val bounds = Rect()
                            manager.getDecoratedBoundsWithMargins(first, bounds)
                            assertEquals("Source ends exactly at the native focus-fill boundary", 532, bounds.bottom)
                            assertEquals(407 + (407 - 32) / 3, bounds.bottom)
                            assertTrue("The boundary case must not depend on an oversized row", bounds.height() <= 407 - 32)
                        }
                        recycler.smoothScrollBy(0, 8, null, 1_000)
                        assertEquals(RecyclerView.SCROLL_STATE_SETTLING, recycler.scrollState)
                        val now = SystemClock.uptimeMillis()
                        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0)
                        val coordinator = requireNotNull(navigation)
                        assertFalse(coordinator.beforeKeyDispatch(down))
                        assertFalse("Fresh settling DOWN remains unhandled by Window", coordinator.offerUnhandledKey(down))
                        assertSame("A native miss cannot escape the still-owned adjacent boundary", first,
                            coordinator.focusSearch(first, View.FOCUS_DOWN))
                        assertFalse("Recovery must not claim the matching Window UP", coordinator.beforeKeyDispatch(
                            KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN, 0)))
                        assertEquals(1, nativeSearches)

                        recycler.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        assertTrue(recycler.requestFocus())
                        coordinator.onInputFocusChanged(recycler, parking = true)
                        park = keys[sourcePosition]
                        if (focusLeftWindowCollection) {
                            assertTrue(outside.requestFocus())
                            coordinator.onInputFocusChanged(outside, parking = false)
                            assertTrue(recycler.requestFocus())
                            coordinator.onInputFocusChanged(recycler, parking = true)
                        }
                        recycler.stopScroll()
                        if (boundaryExternal && !focusLeftWindowCollection) {
                            // The coordinator must attach the exact target with its one owned reveal.
                            coordinator.onLayoutOrScrollChanged()
                        } else manager.scrollToPositionWithOffset(targetPosition, 0)
                    }
                    awaitView(scenario) {
                        !recycler.isLayoutRequested && !recycler.isComputingLayout && !recycler.hasPendingAdapterUpdates() &&
                            recycler.findViewHolderForAdapterPosition(targetPosition)?.itemView?.isShown == true
                    }
                    val retried = java.util.concurrent.atomic.AtomicBoolean()
                    scenario.onActivity {
                        assertTrue("Layout keeps the exact collection parking owner", recycler.isFocused)
                        assertEquals(RecyclerView.SCROLL_STATE_IDLE, recycler.scrollState)
                        recycler.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                        requireNotNull(navigation).onLayoutOrScrollChanged()
                        assertTrue(recycler.post { retried.set(true) })
                    }
                    awaitView(scenario) { retried.get() }
                    scenario.onActivity {
                        val next = requireNotNull(recycler.findViewHolderForAdapterPosition(targetPosition)).itemView
                        assertEquals("A parked catch cannot search from the former child", 1, nativeSearches)
                        assertSame(
                            if (focusLeftWindowCollection) "An external focus departure retires the old move"
                            else "The original key advances to the exact attached next row",
                            if (focusLeftWindowCollection) recycler else next, recycler.findFocus(),
                        )
                    }
                } finally {
                    scenario.onActivity {
                        navigation?.clear()
                        if (navigation != null) recycler.stopScroll()
                    }
                }
            }
        }
    }

    @Test(timeout = 35_000)
    fun compactIdleTallRowClaimsOnlyAnOwnedAdjacentDpadReveal() {
        val keys = listOf("first", "second", "third", "fourth")
        for ((leavesAfterFirst, releasesBeforeStockFocus) in listOf(
            false to false, false to true, true to false,
        )) launchReaderTestActivity().use { scenario ->
            lateinit var host: RecyclerView
            lateinit var manager: androidx.recyclerview.widget.StaggeredGridLayoutManager
            lateinit var outside: View
            var navigation: smallthingz.ui.alldoc.AllDocHomeGridFocus.CompactDpadNavigation? = null
            var park: String? = null
            var nativeTarget: View? = null
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    host = RecyclerView(activity).apply {
                        isFocusable = true
                        clipToPadding = false
                    }
                    manager = androidx.recyclerview.widget.StaggeredGridLayoutManager(1, RecyclerView.VERTICAL)
                    host.layoutManager = manager
                    host.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                        override fun getItemCount() = keys.size
                        override fun getItemViewType(position: Int) = if (position == 2) 1 else 0
                        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                            val row = View(parent.context).apply {
                                isFocusable = true
                                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                    activity.readerDp(if (viewType == 1) 48 else 360))
                            }
                            return object : RecyclerView.ViewHolder(row) {}
                        }

                        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                            holder.itemView.tag = keys[position]
                        }
                    }
                    outside = View(activity).apply { isFocusable = true }
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(host, FrameLayout.LayoutParams(activity.readerDp(260), activity.readerDp(72)))
                        addView(outside, FrameLayout.LayoutParams(activity.readerDp(48), activity.readerDp(48),
                            android.view.Gravity.BOTTOM))
                    })
                    val paint = smallthingz.ui.components.NativeColorScheme.fallback(false).pageControls
                    navigation = smallthingz.ui.alldoc.AllDocHomeGridFocus(host, paint).compactDpadNavigation(
                        canNavigate = { true },
                        documentKeyAt = { keys.getOrNull(it) },
                        boundDocumentKey = { it.tag as? String },
                        ownerRevision = { 1L },
                        nativeFocusSearch = { _, _ -> checkNotNull(nativeTarget) { "Unexpected stock focus search" } },
                        parkedDocumentKey = { park },
                    )
                }
                awaitView(scenario) {
                    host.hasWindowFocus() && !host.isLayoutRequested &&
                        host.findViewHolderForAdapterPosition(0) != null
                }
                scenario.onActivity { activity ->
                    if (host.isInTouchMode) {
                        val now = SystemClock.uptimeMillis()
                        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                            activity.window.injectInputEvent(KeyEvent(now, SystemClock.uptimeMillis(), action,
                                KeyEvent.KEYCODE_DPAD_DOWN, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD))
                        }
                    }
                }
                awaitView(scenario) { !host.isInTouchMode && host.scrollState == RecyclerView.SCROLL_STATE_IDLE }
                fun key(downTime: Long, action: Int, code: Int, flags: Int = 0, repeat: Int = 0) =
                    KeyEvent(downTime, SystemClock.uptimeMillis(), action, code, repeat, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_DPAD)
                val cancelledThroughMain = java.util.concurrent.atomic.AtomicBoolean()
                scenario.onActivity {
                    val source = requireNotNull(host.findViewHolderForAdapterPosition(0)).itemView
                    assertTrue(source.requestFocus())
                    assertSame(source, host.findFocus())
                    assertEquals(RecyclerView.SCROLL_STATE_IDLE, host.scrollState)
                    assertNull(host.findViewHolderForAdapterPosition(1))
                    val coordinator = requireNotNull(navigation)
                    val downTime = SystemClock.uptimeMillis()
                    val exit = key(downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)
                    assertFalse(coordinator.beforeKeyDispatch(exit))
                    assertFalse("At the first row, the outward key remains native", coordinator.offerUnhandledKey(exit))
                    val down = key(downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                    assertFalse(coordinator.beforeKeyDispatch(down))
                    assertTrue("The tall idle edge owns its real adjacent row", coordinator.offerUnhandledKey(down))
                    assertTrue("A matching repeat leaves the claimed pair owned until cancellation",
                        coordinator.beforeKeyDispatch(key(downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, repeat = 1)))
                    assertTrue(coordinator.beforeKeyDispatch(key(downTime, KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.FLAG_CANCELED)))
                    assertTrue(host.post { cancelledThroughMain.set(true) })
                }
                awaitView(scenario) { cancelledThroughMain.get() && !host.isLayoutRequested }
                fun temporarilyPark(position: Int) {
                    host.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    assertTrue(host.requestFocus())
                    requireNotNull(navigation).onInputFocusChanged(host, parking = true)
                    park = keys[position]
                }
                fun finishReveal(target: Int) {
                    awaitView(scenario) {
                        !host.isLayoutRequested && !host.isComputingLayout && !host.hasPendingAdapterUpdates() &&
                            host.findViewHolderForAdapterPosition(target)?.itemView?.isShown == true
                    }
                    scenario.onActivity {
                        assertTrue(host.isFocused)
                        host.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                        requireNotNull(navigation).onLayoutOrScrollChanged()
                    }
                    awaitView(scenario) {
                        !host.isLayoutRequested && host.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                            host.findViewHolderForAdapterPosition(target)?.itemView?.isFocused == true
                    }
                }
                var holdStarted = 0L
                scenario.onActivity {
                    val source = requireNotNull(host.findViewHolderForAdapterPosition(0)).itemView
                    assertSame("A cancelled pair leaves the source focused", source, host.findFocus())
                    assertNull("Its posted reveal cannot attach the target", host.findViewHolderForAdapterPosition(1))
                    val coordinator = requireNotNull(navigation)
                    holdStarted = SystemClock.uptimeMillis()
                    val down = key(holdStarted, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                    assertFalse(coordinator.beforeKeyDispatch(down))
                    assertTrue(coordinator.offerUnhandledKey(down))
                    assertTrue("A repeat cannot cancel or duplicate the first pending layout",
                        coordinator.beforeKeyDispatch(key(holdStarted, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, repeat = 1)))
                    temporarilyPark(0)
                }
                finishReveal(1)

                val observedAfterDeparture = java.util.concurrent.atomic.AtomicBoolean()
                scenario.onActivity {
                    assertNull("The third row still needs its own reveal", host.findViewHolderForAdapterPosition(2))
                    val coordinator = requireNotNull(navigation)
                    val repeat = key(holdStarted, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, repeat = 2)
                    if (leavesAfterFirst) {
                        val second = requireNotNull(host.findViewHolderForAdapterPosition(1)).itemView
                        assertTrue(outside.requestFocus())
                        coordinator.onInputFocusChanged(outside, parking = false)
                        assertTrue(second.requestFocus())
                        coordinator.onInputFocusChanged(second, parking = false)
                        assertFalse(coordinator.beforeKeyDispatch(repeat))
                        assertFalse("Returning to the row cannot re-arm its old hold", coordinator.offerUnhandledKey(repeat))
                        assertTrue(host.post { observedAfterDeparture.set(true) })
                    } else {
                        assertFalse("The completed owner lets the child try the repeat first", coordinator.beforeKeyDispatch(repeat))
                        assertTrue("The same held key admits the exact third row", coordinator.offerUnhandledKey(repeat))
                        assertTrue("The second pending layout coalesces the same key again",
                            coordinator.beforeKeyDispatch(key(holdStarted, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, repeat = 3)))
                        temporarilyPark(1)
                    }
                }
                if (leavesAfterFirst) {
                    awaitView(scenario) { observedAfterDeparture.get() && !host.isLayoutRequested }
                    scenario.onActivity {
                        assertTrue(requireNotNull(host.findViewHolderForAdapterPosition(1)).itemView.isFocused)
                        assertNull("A retired hold cannot attach the third row", host.findViewHolderForAdapterPosition(2))
                        assertFalse(requireNotNull(navigation).beforeKeyDispatch(
                            key(holdStarted, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN)))
                    }
                } else {
                    finishReveal(2)
                    scenario.onActivity {
                        val coordinator = requireNotNull(navigation)
                        val third = requireNotNull(host.findViewHolderForAdapterPosition(2)).itemView
                        val fourth = requireNotNull(host.findViewHolderForAdapterPosition(3)).itemView
                        val repeat = key(holdStarted, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, repeat = 4)
                        assertFalse(coordinator.beforeKeyDispatch(repeat))
                        assertFalse("An already attached neighbor stays with stock focus", coordinator.offerUnhandledKey(repeat))
                        nativeTarget = fourth
                        assertSame(fourth, coordinator.focusSearch(third, View.FOCUS_DOWN))
                        val release = key(holdStarted, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN)
                        if (releasesBeforeStockFocus) assertTrue("The current hold owns its release",
                            coordinator.beforeKeyDispatch(release))
                        assertTrue(fourth.requestFocus(View.FOCUS_DOWN))
                        coordinator.onInputFocusChanged(fourth, parking = false)
                        if (releasesBeforeStockFocus) {
                            assertFalse("Focus arriving after release cannot make the same UP owned again",
                                coordinator.beforeKeyDispatch(release))
                        } else {
                            assertTrue("A real adjacent stock transfer retains the original held-key release",
                                coordinator.beforeKeyDispatch(release))
                        }
                        val fresh = key(SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                        assertFalse(coordinator.beforeKeyDispatch(fresh))
                        assertFalse("The true final edge still falls through to native focus", coordinator.offerUnhandledKey(fresh))
                    }
                }
            } finally {
                scenario.onActivity {
                    navigation?.clear()
                    if (navigation != null) host.stopScroll()
                }
            }
        }
    }

    private fun verifyRecycledLibraryDpad(landscape: Boolean) {
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = (1L..18L).map { id ->
            val number = id.toString().padStart(2, '0')
            LibraryDocument(id, null, "Report $number.pptx", mime, 1024,
                "content://native-home-keyboard-end/$id", 1, 1)
        }
        val opened = mutableListOf<LibraryDocument>()
        val requireSettlingEdge = InstrumentationRegistry.getArguments()
            .getString("alldocRequireLibraryDpadSettlingEdge") == "true"
        val completedSettlingEdges = mutableListOf<String>()
        class TraversalKey(val target: Int, val downTime: Long) {
            var downHandledByWindow: Boolean? = null
            var upHandledByWindow: Boolean? = null
            var positionOnDown = RecyclerView.NO_POSITION
            var downLayout: String? = null
            var settlingEdgeOnDown = false
            var boundary = "windowDown"
            var eventsSeen = 0
            var targetAttaches = 0
            var targetDetaches = 0
            val events = ArrayList<String>(12)
            val recent = ArrayDeque<String>(8)

            fun record(event: String) {
                eventsSeen++
                val observed = "$boundary:$event"
                if (events.size < 12) events.add(observed)
                if (recent.size == 8) recent.removeFirst()
                recent.addLast(observed)
            }

            fun diagnostic() = "downLayout={$downLayout} " +
                "windowDownHandled=$downHandledByWindow windowUpHandled=$upHandledByWindow " +
                "targetAttaches=$targetAttaches targetDetaches=$targetDetaches " +
                "events=$eventsSeen firstEvents=$events lastEvents=$recent"
        }
        fun traverseLibrary(scenario: ActivityScenario<ReaderTestActivity>) {
            lateinit var owner: ReaderTestActivity
            lateinit var token: android.os.IBinder
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            var mountedHome: NativeReaderHome? = null
            var listenedLibrary: NativeHomeCollectionView? = null
            var removeKeyObserver: (() -> Unit)? = null
            var removeNavigationObservers: (() -> Unit)? = null
            var traversalKey: TraversalKey? = null
            var recycledRows = 0
            val completedTransitions = ArrayList<String>(documents.lastIndex)
            var finalCaptionAndOpenVerified = false
            var traversalPassed = false
            var captionEvidence: NarrowHomeEvidence? = null
            var captionEvidencePublished = false
            var windowCaptureAttempted = false
            fun publishTraversalEvidence() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_LIBRARY_DPAD_FLOW " +
                        "completed=${completedTransitions.size}/${documents.lastIndex} " +
                        "finalCaptionAccessibilityAndOpenVerified=$finalCaptionAndOpenVerified\n")
                })
                completedTransitions.forEach { transition ->
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("stream", "ALLDOC_LIBRARY_DPAD_TRANSITION $transition\n")
                    })
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "ALLDOC_LIBRARY_DPAD_SETTLING_EDGE " +
                        "completed=${completedSettlingEdges.size} ${completedSettlingEdges.firstOrNull().orEmpty()}\n")
                })
                captionEvidence?.takeUnless { captionEvidencePublished }?.let { evidence ->
                    evidence.receipt.put("status", if (traversalPassed) "passed" else "incomplete_or_failed")
                        .put("finalCaptionAccessibilityAndOpenVerified", finalCaptionAndOpenVerified)
                        .put("completedTransitions", completedTransitions.size)
                        .put("completedSettlingEdges", completedSettlingEdges.size)
                    val report = evidence.receipt.toString()
                    val output = File(evidence.directory, "receipt.json")
                    check(output.createNewFile())
                    output.writeText(report + "\n")
                    captionEvidencePublished = true
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("stream", "ALLDOC_LIBRARY_CAPTION_PNG $report\n")
                    })
                }
            }
            val recycler = RecyclerView.RecyclerListener { holder ->
                if (holder.itemViewType == NativeHomeKind.RECENT.ordinal) recycledRows++
            }
            fun verifyOwner(activity: ReaderTestActivity) {
                activity.verifyTestDisplay()
                assertSame(owner, activity)
                assertSame(token, owner.window.decorView.windowToken)
                assertSame(owner.window.decorView, library.rootView)
                assertTrue(library.isAttachedToWindow && library.isShown && library.hasWindowFocus())
                assertTrue(library.isPointerInputAdmitted)
            }
            fun focusedPosition(): Int = owner.currentFocus?.let(library::findContainingViewHolder)
                ?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
            fun activeTrace() = traversalKey?.takeIf { it.downLayout != null }
            fun focusLabel(view: View?): String = when (view) {
                null -> "none"
                library -> "collection"
                else -> library.findContainingViewHolder(view)?.bindingAdapterPosition?.toString()
                    ?: view.javaClass.simpleName
            }
            fun captureLibraryWindow(phase: String, movingFailure: Boolean = false) {
                if (!landscape || windowCaptureAttempted) return
                windowCaptureAttempted = true
                val retainedHome = checkNotNull(mountedHome) { "No owned Home window was mounted for failure capture" }
                check(Build.VERSION.SDK_INT >= 29) { "Library caption evidence requires API 29+ frame commit" }
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
                    ?: java.util.UUID.randomUUID().toString().replace("-", "")
                require(nonce.matches(Regex("[0-9a-f]{32}")))
                val directory = File(instrumentation.targetContext.cacheDir, "home-library-caption-$nonce")
                check(directory.mkdir()) { "Library caption evidence directory already exists or cannot be created" }
                val evidence = NarrowHomeEvidence(directory, nonce,
                    "app.smallthingz.alldoc.ui.NativeReaderHomeTest#populatedCompactLandscapeLibraryTraversesAndOpensAtDoubleFontSize")
                captionEvidence = evidence
                // The same bounded owned-window helper also captures an early focus escape.
                // Observe all attached captions; the intended next holder may not exist yet.
                captureNarrowHomeWindow(scenario, retainedHome, evidence, phase, requireStableGeometry = !movingFailure) {
                    verifyOwner(owner)
                    fun rect(view: View?, clipped: Boolean) = view?.let { nativeHomeBounds(it, clipped) }?.let {
                        JSONArray(listOf(it.left, it.top, it.right, it.bottom))
                    } ?: JSONObject.NULL
                    val captions = JSONArray()
                    for (index in 0 until library.childCount) {
                        val row = library.getChildAt(index)
                        val title = row.findViewWithTag<smallthingz.ui.components.NativeText>("document-title") ?: continue
                        val layout = title.layout
                        val lines = JSONArray()
                        if (layout != null) for (line in 0 until layout.lineCount) lines.put(JSONObject()
                            .put("left", layout.getLineLeft(line)).put("right", layout.getLineRight(line))
                            .put("top", layout.getLineTop(line)).put("bottom", layout.getLineBottom(line))
                            .put("visibleEnd", layout.getLineVisibleEnd(line)).put("ellipsisCount", layout.getEllipsisCount(line)))
                        captions.put(JSONObject().put("position", library.getChildAdapterPosition(row))
                            .put("rowInWindow", rect(row, false)).put("rowVisibleInWindow", rect(row, true))
                            .put("captionInWindow", rect(title, false)).put("captionVisibleInWindow", rect(title, true))
                            .put("captionText", title.getText().toString()).put("captionTextColorArgb", title.currentTextColor)
                            .put("captionLayoutHeight", layout?.height ?: JSONObject.NULL).put("captionLines", lines)
                            .put("captionAncestorGeometry", nativeHomeGeometryDiagnostic(title)))
                    }
                    JSONObject().put("fixtureAppearance", "explicit_light_app_palette_fixed_home_bounds")
                        .put("homeBackgroundInstalled", retainedHome.background != null)
                        .put("homeInWindow", rect(retainedHome, false))
                        .put("homeVisibleInWindow", rect(retainedHome, true))
                        .put("collectionInWindow", rect(library, false)).put("collectionVisibleInWindow", rect(library, true))
                        .put("captions", captions).put("expectedPosition", traversalKey?.target ?: documents.lastIndex)
                        .put("focusedPosition", focusedPosition()).put("focusOwner", focusLabel(owner.currentFocus))
                        .put("focusInWindow", rect(owner.currentFocus, false)).put("focusVisibleInWindow", rect(owner.currentFocus, true))
                        .put("collectionPadding", JSONArray(listOf(library.paddingLeft, library.paddingTop,
                            library.paddingRight, library.paddingBottom)))
                        .put("fontScale", retainedHome.resources.configuration.fontScale)
                        .put("densityDpi", retainedHome.resources.displayMetrics.densityDpi)
                }
            }

            fun captureDownLayout(key: TraversalKey): String {
                val manager = requireNotNull(library.layoutManager)
                val source = owner.currentFocus?.let(library::findContainingItemView)
                val last = if (manager.childCount > 0) manager.getChildAt(manager.childCount - 1) else null
                val bounds = android.graphics.Rect()
                fun decoratedEnd(child: View?): Int? = child?.let {
                    manager.getDecoratedBoundsWithMargins(it, bounds)
                    bounds.bottom
                }
                val positions = (0 until manager.childCount).mapNotNull { index ->
                    manager.getChildAt(index)?.let(library::getChildAdapterPosition)
                }
                val lastEnd = decoratedEnd(last)
                val limit = manager.height + ((manager.height - manager.paddingTop - manager.paddingBottom) / 3f).toInt()
                key.settlingEdgeOnDown = library.scrollState == RecyclerView.SCROLL_STATE_SETTLING &&
                    !manager.isSmoothScrolling && !library.clipToPadding && !library.isLayoutSuppressed &&
                    !library.isLayoutRequested && !library.isComputingLayout && !library.hasPendingAdapterUpdates() &&
                    key.positionOnDown == key.target - 1 && positions.lastOrNull() == key.positionOnDown &&
                    key.target !in positions && lastEnd != null && lastEnd >= limit
                return "scrollState=${library.scrollState} smoothScrolling=${manager.isSmoothScrolling} " +
                    "layoutRequested=${library.isLayoutRequested} computingLayout=${library.isComputingLayout} " +
                    "pendingUpdates=${library.hasPendingAdapterUpdates()} " +
                    "height=${manager.height} padding=${manager.paddingTop}/${manager.paddingBottom} " +
                    "clipToPadding=${library.clipToPadding} sourceEnd=${decoratedEnd(source)} " +
                    "lastPosition=${positions.lastOrNull()} lastEnd=$lastEnd ordinaryFillLimit=$limit " +
                    "attachedPositions=$positions targetInLayout=${key.target in positions}"
            }
            fun press(activity: ReaderTestActivity, code: Int, target: Int? = null) {
                verifyOwner(activity)
                val down = SystemClock.uptimeMillis()
                traversalKey = target?.let { TraversalKey(it, down) }
                fun event(action: Int) = KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)
                try { activity.window.injectInputEvent(event(KeyEvent.ACTION_DOWN)) }
                finally { activity.window.injectInputEvent(event(KeyEvent.ACTION_UP)) }
            }

            try {
                scenario.onActivity { activity ->
                    owner = activity
                    activity.verifyTestDisplay()
                    val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                        applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
                    }
                    // Use the production route's resolved light palette and page backdrop.
                    // A transparent fixture must not combine hardcoded black text with an inherited dark window.
                    val palette = NativeReaderTheme.palette(context, AppAppearance(AppTheme.LIGHT, paper = true, tint = false))
                    val colors = NativeHomeColors(palette.content, palette.muted, palette.accent, palette.surface,
                        palette.raised, palette.muted, Color.WHITE, field = palette.field, onAccent = palette.onAccent,
                        paperTexture = palette.paper, basePalette = palette.colorScheme.pageControls, colorScheme = palette.colorScheme)
                    home = NativeReaderHome(context).also { mountedHome = it }.apply {
                        background = NativeReaderTheme.background(context, palette)
                        onLibrary = { opened.add(it) }
                        restoreHomeState(Bundle().apply { putInt("tab", 1) })
                        render(NativeReaderHomeState(entries = documents.map { LibraryEntry.Document(it) },
                            colors = colors))
                    }
                    library = home.nativeHomeSection(1)
                    activity.setContentView(FrameLayout(activity).apply {
                        setBackgroundColor(palette.surface)
                        if (landscape) {
                            assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE,
                                activity.resources.configuration.orientation)
                            assertTrue(activity.window.decorView.width > activity.window.decorView.height)
                        }
                        addView(home, FrameLayout.LayoutParams(context.readerDp(360), context.readerDp(if (landscape) 240 else 400)))
                    })
                }
                awaitView(scenario) {
                    owner.nativeHomeCollection(true) === library && library.hasWindowFocus() &&
                        library.isPointerInputAdmitted &&
                        library.adapter?.itemCount == documents.size && !library.isLayoutRequested &&
                        library.findViewHolderForAdapterPosition(0)?.itemView?.isShown == true
                }
                scenario.onActivity { activity ->
                    token = requireNotNull(activity.window.decorView.windowToken)
                    verifyOwner(activity)
                    assertEquals(2f, home.resources.configuration.fontScale, 0f)
                    assertEquals("Fixture must fit its owned window", nativeHomeBounds(home, clipped = false), nativeHomeBounds(home))
                    assertEquals("Compact Library must have one vertical lane", 1,
                        (library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager).spanCount)
                    assertNull("The last document must begin offscreen", library.findViewHolderForAdapterPosition(documents.lastIndex))
                    assertNull(owner.nativeHomeRow(documents.last().title, library = true))
                    if (library.isInTouchMode) press(activity, KeyEvent.KEYCODE_DPAD_DOWN)
                }
                awaitView(scenario) { !library.isInTouchMode }
                scenario.onActivity { activity ->
                    verifyOwner(activity)
                    val first = requireNotNull(owner.nativeHomeRow(documents.first().title, library = true))
                    // Seed only the first visible row. The remaining focus moves must come from D-pad.
                    assertTrue(first.requestFocus())
                    assertEquals(0, focusedPosition())
                    library.addRecyclerListener(recycler)
                    listenedLibrary = library
                    val childObserver = object : RecyclerView.OnChildAttachStateChangeListener {
                        private fun observe(child: View, attached: Boolean) {
                            val trace = activeTrace() ?: return
                            val position = library.getChildAdapterPosition(child)
                            if (position == trace.target) {
                                if (attached) trace.targetAttaches++ else trace.targetDetaches++
                            }
                            trace.record("child(position=$position,attached=$attached)")
                        }

                        override fun onChildViewAttachedToWindow(view: View) = observe(view, attached = true)
                        override fun onChildViewDetachedFromWindow(view: View) = observe(view, attached = false)
                    }
                    val focusObserver = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { old, new ->
                        activeTrace()?.record("focus(${focusLabel(old)}→${focusLabel(new)})")
                    }
                    val tree = library.viewTreeObserver
                    library.addOnChildAttachStateChangeListener(childObserver)
                    tree.addOnGlobalFocusChangeListener(focusObserver)
                    removeNavigationObservers = {
                        traversalKey = null
                        library.removeOnChildAttachStateChangeListener(childObserver)
                        val attachedTree = if (tree.isAlive) tree else library.viewTreeObserver
                        if (attachedTree.isAlive) attachedTree.removeOnGlobalFocusChangeListener(focusObserver)
                    }
                    val window = activity.window
                    val previous = requireNotNull(window.callback)
                    val observer = object : android.view.Window.Callback by previous {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            val attempt = traversalKey?.takeIf {
                                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.downTime == it.downTime &&
                                    event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD && event.source == InputDevice.SOURCE_DPAD
                            }
                            if (attempt != null) when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    attempt.positionOnDown = focusedPosition()
                                    attempt.downLayout = captureDownLayout(attempt)
                                }
                                KeyEvent.ACTION_UP -> {
                                    attempt.boundary = "windowUp"
                                    attempt.record("focusAtUp(${focusedPosition()})")
                                }
                            }
                            val handled = previous.dispatchKeyEvent(event)
                            // ViewRoot can run focus navigation after an unhandled window dispatch.
                            if (attempt != null) when (event.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    attempt.downHandledByWindow = handled
                                    attempt.boundary = "afterWindowDown"
                                }
                                KeyEvent.ACTION_UP -> {
                                    attempt.upHandledByWindow = handled
                                    attempt.boundary = "afterWindowUp"
                                }
                            }
                            return handled
                        }
                    }
                    window.callback = observer
                    removeKeyObserver = { if (window.callback === observer) window.callback = previous }
                }
                for (position in 1..documents.lastIndex) {
                    scenario.onActivity { activity ->
                        assertEquals("Previous Library row must own the next key", position - 1, focusedPosition())
                        press(activity, KeyEvent.KEYCODE_DPAD_DOWN, target = position)
                    }
                    var lastObservation = "No post-key poll"
                    var lastNavigation = "No navigation snapshot"
                    var sawReadyLayout = false
                    awaitView(scenario, timeoutMessage = {
                        "D-pad transition ${position - 1} → $position timed out: " +
                            "sawReadyLayout=$sawReadyLayout; $lastObservation; $lastNavigation"
                    }) {
                        check(opened.isEmpty()) { "D-pad navigation opened a document at row $position" }
                        val layoutRequested = library.isLayoutRequested
                        val computingLayout = library.isComputingLayout
                        val pendingUpdates = library.hasPendingAdapterUpdates()
                        val windowFocused = library.hasWindowFocus()
                        val ready = !layoutRequested && !computingLayout && !pendingUpdates && windowFocused
                        val actual = focusedPosition()
                        if (ready) {
                            sawReadyLayout = true
                            check(actual == position - 1 || actual == position) {
                                "D-pad skipped row $position or lost Library focus " +
                                    "(actual=$actual owner=${focusLabel(owner.currentFocus)} scrollState=${library.scrollState}); " +
                                    "${traversalKey?.diagnostic()}"
                            }
                            if (actual == position) {
                                val key = requireNotNull(traversalKey)
                                // Retain each completed key's actual dispatch geometry; publishing here
                                // would change the timing of the next key and its settling-edge sample.
                                completedTransitions.add("${position - 1}→$position " +
                                    "settlingEdgeOnDown=${key.settlingEdgeOnDown} ${key.diagnostic()}")
                                if (key.settlingEdgeOnDown && key.downHandledByWindow == false &&
                                    key.upHandledByWindow == false && key.targetAttaches > 0) {
                                    completedSettlingEdges.add("${position - 1}→$position ${key.diagnostic()}")
                                }
                                return@awaitView true
                            }
                        }
                        val key = requireNotNull(traversalKey)
                        check(key.target == position)
                        lastNavigation = key.diagnostic()
                        val target = library.findViewHolderForAdapterPosition(position)?.itemView
                        lastObservation = "focused=$actual focusType=${owner.currentFocus?.javaClass?.simpleName} " +
                            "focusOnDown=${key.positionOnDown} windowDownHandled=${key.downHandledByWindow} " +
                            "windowUpHandled=${key.upHandledByWindow} windowFocused=$windowFocused " +
                            "touchMode=${library.isInTouchMode} inputAdmitted=${library.isPointerInputAdmitted} " +
                            "layoutRequested=$layoutRequested computingLayout=$computingLayout pendingUpdates=$pendingUpdates " +
                            "scrollState=${library.scrollState} targetAttached=${target?.isAttachedToWindow} " +
                            "targetShown=${target?.isShown} targetFocusable=${target?.hasFocusable()} targetEnabled=${target?.isEnabled}"
                        false
                    }
                }
                // Focus can enter the last holder before its keyboard-driven reveal has finished.
                var lastDraw = Long.MIN_VALUE
                var previousCaption: RectF? = null
                var captionPolls = 0
                var readyCaptionPolls = 0
                var freshCaptionDraws = 0
                var captionObservation = "No final-caption poll"
                scenario.onActivity { lastDraw = it.window.decorView.drawingTime }
                awaitView(scenario, timeoutMessage = {
                    "Final Library caption did not settle after all D-pad transitions: " +
                        "polls=$captionPolls readyPolls=$readyCaptionPolls freshDraws=$freshCaptionDraws; " +
                        captionObservation
                }) {
                    captionPolls++
                    if (!library.hasWindowFocus() || library.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
                        library.layoutManager?.isSmoothScrolling == true || library.isLayoutRequested ||
                        library.isComputingLayout || library.hasPendingAdapterUpdates() ||
                        focusedPosition() != documents.lastIndex) {
                        captionObservation = "ready=false focused=${focusedPosition()} " +
                            "focusType=${owner.currentFocus?.javaClass?.simpleName} " +
                            "windowFocused=${library.hasWindowFocus()} inputAdmitted=${library.isPointerInputAdmitted} " +
                            "touchMode=${library.isInTouchMode} scrollState=${library.scrollState} " +
                            "smoothScrolling=${library.layoutManager?.isSmoothScrolling} " +
                            "layoutRequested=${library.isLayoutRequested} computingLayout=${library.isComputingLayout} " +
                            "pendingUpdates=${library.hasPendingAdapterUpdates()} " +
                            "draw=${owner.window.decorView.drawingTime} lastDraw=$lastDraw previous=$previousCaption"
                        previousCaption = null
                        return@awaitView false
                    }
                    readyCaptionPolls++
                    val caption = library.findViewHolderForAdapterPosition(documents.lastIndex)?.itemView
                        ?.findViewWithTag<View>("document-title")
                    val bounds = caption?.let { nativeHomeBounds(it, clipped = false) }
                    val draw = owner.window.decorView.drawingTime
                    val stable = bounds != null && draw > lastDraw && bounds == previousCaption
                    captionObservation = "ready=true focused=${focusedPosition()} " +
                        "captionAttached=${caption?.isAttachedToWindow} captionShown=${caption?.isShown} " +
                        "captionSize=${caption?.width}x${caption?.height} bounds=$bounds previous=$previousCaption " +
                        "draw=$draw lastDraw=$lastDraw newDraw=${draw > lastDraw} stable=$stable"
                    if (draw > lastDraw) {
                        freshCaptionDraws++
                        previousCaption = bounds
                        lastDraw = draw
                    }
                    if (!stable) owner.window.decorView.postInvalidateOnAnimation()
                    stable
                }
                captureLibraryWindow("final-caption-before-assert")
                scenario.onActivity { activity ->
                    verifyOwner(activity)
                    assertTrue("Keyboard traversal must cross recycled document holders", recycledRows > 0)
                    assertNull("The first row must have left the viewport", library.findViewHolderForAdapterPosition(0))
                    val target = documents.last()
                    val last = requireNotNull(owner.nativeHomeRow(target.title, library = true))
                    assertSame(last, owner.currentFocus)
                    assertEquals(documents.lastIndex, focusedPosition())
                    val caption = requireNotNull(last.findViewWithTag<smallthingz.ui.components.NativeText>("document-title"))
                    val fullCaption = requireNotNull(nativeHomeBounds(caption, clipped = false))
                    assertEquals("The complete caption must be exposed by keyboard focus", fullCaption, nativeHomeBounds(caption))
                    assertTrue(requireNotNull(nativeHomeBounds(library)).contains(fullCaption))
                    assertEquals(target.title, caption.getText())
                    val layout = requireNotNull(caption.layout)
                    assertTrue(layout.lineCount > 0)
                    assertEquals(target.title.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    assertTrue(layout.height <= caption.height + 1f)
                    assertTrue((0 until layout.lineCount).all {
                        layout.getLineLeft(it) >= 0f && layout.getLineRight(it) <= caption.width + 1f
                    })
                    val node = requireNotNull(last.createAccessibilityNodeInfo())
                    try {
                        assertEquals("${target.title}, Presentation", node.contentDescription?.toString())
                        assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    assertTrue(opened.isEmpty())
                    press(activity, KeyEvent.KEYCODE_DPAD_CENTER)
                }
                awaitView(scenario) { opened.isNotEmpty() }
                scenario.onActivity { assertEquals(listOf(documents.last()), opened) }
                finalCaptionAndOpenVerified = true
                // Keep this mandatory coverage check, but do not let a missing transient
                // sample prevent the independent final-caption/accessibility/Enter checks.
                if (requireSettlingEdge) {
                    assertTrue("No completed D-pad transition sampled the settling focus-fill edge",
                        completedSettlingEdges.isNotEmpty())
                }
                traversalPassed = true
                publishTraversalEvidence()
            } catch (failure: Throwable) {
                try { captureLibraryWindow("failure-before-teardown", movingFailure = true) }
                catch (captureFailure: Throwable) { failure.addSuppressed(captureFailure) }
                try { publishTraversalEvidence() }
                catch (evidenceFailure: Throwable) { failure.addSuppressed(evidenceFailure) }
                throw failure
            } finally {
                scenario.onActivity {
                    removeKeyObserver?.invoke()
                    removeNavigationObservers?.invoke()
                    listenedLibrary?.removeRecyclerListener(recycler)
                    mountedHome?.release()
                }
            }
        }
        launchReaderTestActivity().use { scenario ->
            if (landscape) withOwnedLibraryLandscape(scenario) { traverseLibrary(scenario) }
            else traverseLibrary(scenario)
        }
    }

    private fun withOwnedLibraryLandscape(scenario: ActivityScenario<ReaderTestActivity>, action: () -> Unit) {
        var originalRequest = 0
        var originalConfiguration = 0
        var task = -1
        var display = -1
        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.taskId == task && activity.window.decorView.display?.displayId == display)
        }
        fun awaitOrientation(request: Int, configuration: Int) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                scenario.onActivity { activity ->
                    verify(activity)
                    val decor = activity.window.decorView
                    ready = activity.requestedOrientation == request &&
                        activity.resources.configuration.orientation == configuration &&
                        decor.isAttachedToWindow && decor.hasWindowFocus() &&
                        (configuration != android.content.res.Configuration.ORIENTATION_LANDSCAPE || decor.width > decor.height)
                }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError("Owned Library orientation did not settle")
        }
        scenario.onActivity { activity ->
            activity.verifyTestDisplay()
            task = activity.taskId
            display = requireNotNull(activity.window.decorView.display).displayId
            originalRequest = activity.requestedOrientation
            originalConfiguration = activity.resources.configuration.orientation
        }
        var primary: Throwable? = null
        try {
            val landscape = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            scenario.onActivity { verify(it); it.requestedOrientation = landscape }
            awaitOrientation(landscape, android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            action()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                scenario.onActivity { verify(it); it.requestedOrientation = originalRequest }
                awaitOrientation(originalRequest, originalConfiguration)
            } catch (restore: Throwable) {
                primary?.addSuppressed(restore) ?: throw restore
            }
        }
    }

    @Test fun lastLibraryCaptionIsReachableByNativeScrollingInCompactLargeFontViewport() {
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val documents = (1L..30L).map { id -> LibraryDocument(id, null, "Quarterly review $id.pptx", mime,
            1024, "content://native-home-reachability/$id", 1, 1) }
        launchReaderTestActivity().use { scenario ->
            lateinit var owner: ReaderTestActivity
            lateinit var home: NativeReaderHome
            lateinit var viewport: android.widget.FrameLayout
            lateinit var collection: NativeHomeCollectionView
            var opened: LibraryDocument? = null
            var openCallbacks = 0
            var tracingTap = false
            val firstTapEvents = ArrayList<String>(32)
            val latestTapEvents = java.util.ArrayDeque<String>(32)
            var omittedTapEvents = 0
            val tapSnapshots = ArrayList<String>(6)
            var previousMovementAt: Long? = null
            fun recordTap(message: String) {
                if (!tracingTap) return
                val event = "${SystemClock.uptimeMillis()} $message"
                if (firstTapEvents.size < 32) firstTapEvents.add(event)
                else {
                    if (latestTapEvents.size == 32) { latestTapEvents.removeFirst(); omittedTapEvents++ }
                    latestTapEvents.addLast(event)
                }
            }
            var scrollListener: androidx.recyclerview.widget.RecyclerView.OnScrollListener? = null
            scenario.onActivity { activity ->
                owner = activity
                activity.verifyTestDisplay()
                val context = android.view.ContextThemeWrapper(activity, app.smallthingz.alldoc.R.style.Theme_AllDoc).apply {
                    applyOverrideConfiguration(android.content.res.Configuration().apply { fontScale = 2f })
                }
                home = NativeReaderHome(context).apply {
                    onLibrary = {
                        opened = it
                        openCallbacks++
                        recordTap("callback=$openCallbacks id=${it.id} revision=${it.revision} title=${it.title}")
                    }
                    render(NativeReaderHomeState(entries = documents.map { LibraryEntry.Document(it) },
                        colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                            Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE)))
                    requireNotNull(button("Open")).minimumHeight = context.readerDp(96)
                }
                viewport = android.widget.FrameLayout(activity).apply {
                    val density = resources.displayMetrics.density
                    val ownerWidth = activity.window.decorView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                    addView(home, android.widget.FrameLayout.LayoutParams(
                        minOf((360 * density).toInt(), ownerWidth), (640 * density).toInt()))
                }
                activity.setContentView(viewport)
                assertTrue(requireNotNull(home.button("Library")).performClick())
            }
            try {
                awaitView(scenario) {
                    val candidate = owner.nativeHomeCollection(true)
                    if (candidate != null && candidate.adapter?.itemCount == documents.size &&
                        home.button("Open")?.isEnabled == true && !candidate.isComputingLayout && !candidate.isLayoutRequested) {
                        collection = candidate
                        true
                    } else false
                }
                var scrollActions = 0
                var consumedY = 0L
                fun settled() = !home.isLayoutRequested && !collection.isComputingLayout && !collection.isLayoutRequested &&
                    collection.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                fun targetReady(): Boolean {
                    if (!settled() || !collection.isPointerInputAdmitted) return false
                    val row = owner.nativeHomeRow(documents.last().title, true) ?: return false
                    if (row.isLayoutRequested || !row.isEnabled || !row.isClickable || row.tooltipText?.toString() != documents.last().title) return false
                    val grid = nativeHomeBounds(collection) ?: return false
                    val open = home.button("Open")?.let { nativeHomeBounds(it, clipped = false) } ?: return false
                    val end = minOf(grid.bottom, open.top - home.context.readerDp(12))
                    val name = row.findViewWithTag<android.widget.TextView>("document-title") ?: return false
                    val type = row.findViewWithTag<android.widget.TextView>("document-type") ?: return false
                    if (name.text.toString() != documents.last().title.removeSuffix(".pptx") || type.text.toString() != ".pptx") return false
                    for (text in listOf(name, type)) {
                        if (text.isLayoutRequested) return false
                        val full = nativeHomeBounds(text, clipped = false) ?: return false
                        val visible = nativeHomeBounds(text) ?: return false
                        if (kotlin.math.abs(full.width() - visible.width()) > 1f || kotlin.math.abs(full.height() - visible.height()) > 1f ||
                            full.top < grid.top - 1f || full.bottom > end + 1f || android.graphics.RectF.intersects(full, open)) return false
                        val layout = text.layout ?: return false
                        if (layout.lineCount == 0 || (0 until layout.lineCount).any { layout.getEllipsisCount(it) != 0 } ||
                            layout.getLineVisibleEnd(layout.lineCount - 1) != text.text.length) return false
                    }
                    val node = row.createAccessibilityNodeInfo()
                    return try {
                        node.isEnabled && node.isClickable && node.isVisibleToUser &&
                            node.contentDescription?.toString() == "${documents.last().title}, Presentation" &&
                            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                }
                fun scrollSnapshot(): String {
                    val row = owner.nativeHomeRow(documents.last().title, true)
                    fun bounds(view: View?) = view?.let { nativeHomeBounds(it, clipped = false) }
                    val manager = collection.layoutManager
                    val edges = listOf(0, collection.childCount - 1).distinct().filter { it in 0 until collection.childCount }.map { index ->
                        val child = collection.getChildAt(index)
                        "${collection.getChildAdapterPosition(child)}:${child.tag}:" +
                            "${manager?.getDecoratedLeft(child)},${manager?.getDecoratedTop(child)}," +
                            "${manager?.getDecoratedRight(child)},${manager?.getDecoratedBottom(child)}"
                    }
                    return "action=$scrollActions consumedY=$consumedY offset=${nativeHomeScrollPosition(collection)} " +
                        "state=${collection.scrollState} requested=${home.isLayoutRequested}/${collection.isLayoutRequested}/${row?.isLayoutRequested} " +
                        "computing=${collection.isComputingLayout} input=${collection.isPointerInputAdmitted} forward=${collection.canScrollVertically(1)} " +
                        "targetReady=${targetReady()} edges=$edges grid=${bounds(collection)} Open=${bounds(home.button("Open"))} " +
                        "target=${bounds(row)} name=${bounds(row?.findViewWithTag<View>("document-title"))} " +
                        "type=${bounds(row?.findViewWithTag<View>("document-type"))}"
                }
                fun tapSnapshot(label: String, x: Float? = null, y: Float? = null): String = try {
                    val row = owner.nativeHomeRow(documents.last().title, true)
                    val caption = row?.findViewWithTag<View>("document-title")
                    fun bounds(view: View?, clipped: Boolean = false) = view?.let { nativeHomeBounds(it, clipped) }
                    fun hit(view: View?, clipped: Boolean) = if (x == null || y == null) null else bounds(view, clipped)?.contains(x, y)
                    val holder = row?.let(collection::findContainingViewHolder)
                    val focus = owner.currentFocus
                    val actual = opened?.let { "id=${it.id},revision=${it.revision},title=${it.title}" }
                    "${SystemClock.uptimeMillis()} $label point=$x,$y state=${collection.scrollState} " +
                        "smooth=${collection.layoutManager?.isSmoothScrolling} nestedTouch=${collection.hasNestedScrollingParent(androidx.core.view.ViewCompat.TYPE_TOUCH)} " +
                        "nestedNonTouch=${collection.hasNestedScrollingParent(androidx.core.view.ViewCompat.TYPE_NON_TOUCH)} " +
                        "consumedY=$consumedY offset=${nativeHomeScrollPosition(collection)} " +
                        "canScroll=${collection.canScrollVertically(-1)}/${collection.canScrollVertically(1)} overscroll=${collection.overScrollMode} " +
                        "input=${collection.isPointerInputAdmitted} pointer=${collection.isPointerSequenceActive}/${collection.pointerSequenceEndAction} " +
                        "ownerTask=${owner.taskId} displays=${home.display?.displayId}/${collection.display?.displayId} lifecycle=${owner.lifecycle.currentState} " +
                        "windowFocus=${home.hasWindowFocus()}/${collection.hasWindowFocus()} " +
                        "focus=${focus?.javaClass?.simpleName}@${focus?.let(System::identityHashCode)}:${focus?.tag} " +
                        "layout=${home.isLayoutRequested}/${collection.isLayoutRequested}/${row?.isLayoutRequested} " +
                        "computing=${collection.isComputingLayout} pendingUpdates=${collection.hasPendingAdapterUpdates()} " +
                        "row=${row?.let(System::identityHashCode)}:${row?.tag} binding=${holder?.bindingAdapterPosition} " +
                        "enabled=${row?.isEnabled} clickable=${row?.isClickable} pressed=${row?.isPressed} " +
                        "focused=${row?.isFocused} focusable=${row?.isFocusable}/${row?.isFocusableInTouchMode} touchMode=${row?.isInTouchMode} " +
                        "tooltip=${row?.tooltipText} spoken=${row?.contentDescription} " +
                        "rowBounds=${bounds(row)}/${bounds(row, true)} rowHit=${hit(row, false)}/${hit(row, true)} " +
                        "caption=${bounds(caption)}/${bounds(caption, true)} captionHit=${hit(caption, false)}/${hit(caption, true)} " +
                        "grid=${bounds(collection)} Open=${bounds(home.button("Open"))} " +
                        "callbacks=$openCallbacks actual=[$actual] expected=${documents.last().id}/${documents.last().revision}"
                } catch (diagnostic: Throwable) {
                    "${SystemClock.uptimeMillis()} $label diagnosticFailure=${diagnostic.javaClass.simpleName}:${diagnostic.message}"
                }
                scenario.onActivity {
                    scrollListener = object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                            consumedY += dy.toLong()
                            if (tracingTap) {
                                val now = SystemClock.uptimeMillis()
                                recordTap("scrolled dx=$dx dy=$dy dt=${previousMovementAt?.let { now - it }} consumedY=$consumedY state=${recyclerView.scrollState}")
                                previousMovementAt = now
                            }
                        }
                        override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                            recordTap("scrollState=$newState consumedY=$consumedY smooth=${recyclerView.layoutManager?.isSmoothScrolling} " +
                                "nestedNonTouch=${recyclerView.hasNestedScrollingParent(androidx.core.view.ViewCompat.TYPE_NON_TOUCH)}")
                        }
                    }.also(collection::addOnScrollListener)
                }
                while (true) {
                    var reached = false
                    var beforeConsumed = 0L
                    var beforeSnapshot = ""
                    scenario.onActivity {
                        owner.verifyTestDisplay()
                        assertTrue("The visible Library must admit ordinary input", collection.isPointerInputAdmitted)
                        reached = targetReady()
                        if (!reached) {
                            assertTrue("The last caption is still unreachable and Library cannot scroll: ${scrollSnapshot()}", collection.canScrollVertically(1))
                            beforeConsumed = consumedY
                            scrollActions++
                            beforeSnapshot = scrollSnapshot()
                            assertTrue("Library accessibility scrolling must accept the forward action",
                                collection.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                        }
                    }
                    if (reached) break
                    try {
                        awaitView(scenario) {
                            // Scrollbar offsets are estimates over currently visible rows.
                            // Require actual net forward consumption or the complete reachable target.
                            settled() && (consumedY > beforeConsumed || targetReady())
                        }
                    } catch (failure: AssertionError) {
                        var afterSnapshot = "unavailable"
                        try { scenario.onActivity { afterSnapshot = scrollSnapshot() } }
                        catch (diagnostic: Throwable) { failure.addSuppressed(diagnostic) }
                        throw AssertionError("${failure.message}; before=[$beforeSnapshot]; after=[$afterSnapshot]; consumedDelta=${consumedY - beforeConsumed}", failure)
                    }
                }
                assertTrue("The final document must be reached through native scrolling", scrollActions > 0)
                var revealDiagnostic = "not evaluated"
                scenario.onActivity {
                    val row = requireNotNull(owner.nativeHomeRow(documents.last().title, true))
                    val full = requireNotNull(nativeHomeBounds(row, clipped = false))
                    val grid = requireNotNull(nativeHomeBounds(collection))
                    val gridFull = requireNotNull(nativeHomeBounds(collection, clipped = false))
                    val open = requireNotNull(nativeHomeBounds(requireNotNull(home.button("Open")), clipped = false))
                    val start = maxOf(grid.top, gridFull.top + collection.paddingTop)
                    val end = minOf(grid.bottom, gridFull.bottom - collection.paddingBottom, open.top - home.context.readerDp(12))
                    // Native reveal respects RecyclerView padding. Revealing a taller card
                    // can move its already reachable caption beneath the Open clearance.
                    val showRequested = full.height() <= end - start + 1f && (full.top < grid.top || full.bottom > end)
                    val before = "row=$full visible=${nativeHomeBounds(row)} grid=$grid fullGrid=$gridFull " +
                        "padding=${collection.paddingTop}/${collection.paddingBottom} usable=$start..$end Open=$open"
                    val accepted = if (showRequested)
                        row.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id, null) else null
                    revealDiagnostic = "before=[$before] requested=$showRequested accepted=$accepted " +
                        "immediateRow=${nativeHomeBounds(row, clipped = false)} immediateGrid=${nativeHomeBounds(collection)}"
                    if (showRequested) assertTrue("A fitting last card must accept the native reveal action; $revealDiagnostic", accepted == true)
                    tracingTap = true
                    recordTap("begin final settlement")
                    tapSnapshots.add(tapSnapshot("before final settlement"))
                }
                var previousGeometry: List<Float>? = null
                awaitView(scenario) {
                    val row = owner.nativeHomeRow(documents.last().title, true)
                    val full = row?.let { nativeHomeBounds(it, clipped = false) }
                    val open = home.button("Open")?.let { nativeHomeBounds(it, clipped = false) }
                    if (home.isLayoutRequested || collection.isComputingLayout || collection.isLayoutRequested ||
                        collection.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE ||
                        row == null || row.isLayoutRequested || full == null || open == null) {
                        previousGeometry = null
                        false
                    } else {
                        val geometry = listOf(collection.height.toFloat(), full.left, full.top, full.right, full.bottom,
                            open.left, open.top, open.right, open.bottom)
                        val stable = geometry == previousGeometry
                        previousGeometry = geometry
                        stable
                    }
                }
                val target = FloatArray(2)
                scenario.onActivity {
                    owner.verifyTestDisplay()
                    assertTrue(collection.isPointerInputAdmitted)
                    val homeFull = requireNotNull(nativeHomeBounds(home, clipped = false))
                    val homeVisible = requireNotNull(nativeHomeBounds(home))
                    val ownerBounds = requireNotNull(nativeHomeBounds(viewport))
                    assertEquals("The compact fixture must fit its owner width", homeFull.width(), homeVisible.width(), 1f)
                    assertEquals("The compact fixture must fit its owner height", homeFull.height(), homeVisible.height(), 1f)
                    assertTrue("The entire compact fixture must stay inside its owner", ownerBounds.contains(homeFull))
                    val row = requireNotNull(owner.nativeHomeRow(documents.last().title, true))
                    val full = requireNotNull(nativeHomeBounds(row, clipped = false))
                    val visible = requireNotNull(nativeHomeBounds(row))
                    val grid = requireNotNull(nativeHomeBounds(collection))
                    val gridFull = requireNotNull(nativeHomeBounds(collection, clipped = false))
                    val openButton = requireNotNull(home.button("Open"))
                    val open = requireNotNull(nativeHomeBounds(openButton, clipped = false))
                    val openVisible = requireNotNull(nativeHomeBounds(openButton))
                    val start = maxOf(grid.top, gridFull.top + collection.paddingTop)
                    val end = minOf(grid.bottom, gridFull.bottom - collection.paddingBottom, open.top - home.context.readerDp(12))
                    val detail = "row=$full visible=$visible grid=$grid fullGrid=$gridFull Open=$open " +
                        "padding=${collection.paddingTop}/${collection.paddingBottom} usable=$start..$end available=${end - start}; reveal=[$revealDiagnostic]"
                    assertEquals("Open must remain fully visible: $detail", open.width(), openVisible.width(), 1f)
                    assertEquals("Open must remain fully visible: $detail", open.height(), openVisible.height(), 1f)
                    assertEquals("The last document must not clip horizontally: $detail", full.width(), visible.width(), 1f)
                    if (full.height() <= end - start + 1f) {
                        assertEquals("A fitting card must be fully reachable: $detail", full.height(), visible.height(), 1f)
                        assertTrue("A fitting card must stay above Open: $detail", full.top >= grid.top - 1f && full.bottom <= end + 1f)
                    } else {
                        assertEquals("An oversized card may clip only at the top: $detail", full.bottom, visible.bottom, 1f)
                        assertTrue("An oversized card's action area must stay above Open: $detail", full.bottom <= end + 1f)
                    }
                    val name = requireNotNull(row.findViewWithTag<android.widget.TextView>("document-title"))
                    val type = requireNotNull(row.findViewWithTag<android.widget.TextView>("document-type"))
                    assertEquals(documents.last().title.removeSuffix(".pptx"), name.text.toString())
                    assertEquals(".pptx", type.text.toString())
                    for (text in listOf(name, type)) {
                        val textFull = requireNotNull(nativeHomeBounds(text, clipped = false))
                        val textVisible = requireNotNull(nativeHomeBounds(text))
                        assertEquals("Complete metadata width must be visible: $detail", textFull.width(), textVisible.width(), 1f)
                        assertEquals("Complete metadata height must be visible: $detail", textFull.height(), textVisible.height(), 1f)
                        assertTrue("Metadata must remain above Open: $detail", textFull.top >= grid.top - 1f && textFull.bottom <= end + 1f)
                        assertFalse("Open must not obscure document metadata: $detail", android.graphics.RectF.intersects(textFull, open))
                        val layout = requireNotNull(text.layout)
                        for (line in 0 until layout.lineCount) assertEquals("The fixture metadata must not be ellipsized", 0, layout.getEllipsisCount(line))
                        assertEquals(text.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    }
                    assertEquals(documents.last().title, row.tooltipText?.toString())
                    val node = row.createAccessibilityNodeInfo()
                    try {
                        assertEquals("${documents.last().title}, Presentation", node.contentDescription?.toString())
                        assertTrue(node.isEnabled && node.isClickable && node.isVisibleToUser)
                        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    val caption = requireNotNull(nativeHomeBounds(name))
                    target[0] = caption.centerX(); target[1] = caption.centerY()
                    assertNull("Scrolling and reveal must never open a document", opened)
                    tapSnapshots.add(tapSnapshot("caption verified", target[0], target[1]))
                }
                try {
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        scenario.onActivity {
                            owner.verifyTestDisplay()
                            assertTrue("The caption must retain its input owner", collection.isPointerInputAdmitted)
                            val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, target[0], target[1], 0).apply {
                                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                            }
                            tapSnapshots.add(tapSnapshot("before action=$action", target[0], target[1]))
                            recordTap("dispatch action=$action downTime=${event.downTime} eventTime=${event.eventTime} " +
                                "source=${event.source} device=${event.deviceId} pointer=${event.getPointerId(0)}/${event.pointerCount}")
                            try { assertTrue("The owned caption tap must reach the native hierarchy", owner.dispatchTouchEvent(event)) }
                            finally {
                                event.recycle()
                                tapSnapshots.add(tapSnapshot("after action=$action", target[0], target[1]))
                            }
                        }
                    }
                    awaitView(scenario) { opened == documents.last() }
                    scenario.onActivity { assertEquals("The visible caption must open the exact final document", documents.last(), opened) }
                } catch (failure: AssertionError) {
                    var diagnostic = "unavailable"
                    try { scenario.onActivity {
                        diagnostic = "snapshots=$tapSnapshots; final=[${tapSnapshot("failure", target[0], target[1])}]; " +
                            "firstEvents=$firstTapEvents; omittedEvents=$omittedTapEvents; latestEvents=$latestTapEvents"
                    } } catch (diagnosticFailure: Throwable) { failure.addSuppressed(diagnosticFailure) }
                    throw AssertionError("${failure.message}; compactTap=[$diagnostic]", failure)
                }
            } finally { scenario.onActivity {
                scrollListener?.let { collection.removeOnScrollListener(it) }
                home.release()
            } }
        }
    }

    @Test fun dockedLibraryImeKeepsHeaderActionsAndRetainedSearchWithinTheViewport() {
        launchReaderTestActivity().use { scenario ->
            lateinit var home: NativeReaderHome
            lateinit var library: NativeHomeCollectionView
            lateinit var open: View
            lateinit var search: EditText
            lateinit var editable: android.text.Editable
            lateinit var brand: View
            lateinit var navigation: NativeTabBar
            lateinit var ordinaryPadding: IntArray
            var compactTitleBounds: android.graphics.RectF? = null
            var opens = 0
            var query = ""
            val state = NativeReaderHomeState(colors = NativeHomeColors(Color.BLACK, Color.DKGRAY, Color.BLUE,
                Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), libraryAccessGranted = true,
                entries = listOf(LibraryEntry.Document(LibraryDocument(1, null, "Annual report.md", "text/markdown",
                    128, "content://owned-library/ime", 1, 1))))
            scenario.onActivity { activity ->
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val context = activity.createConfigurationContext(configuration)
                home = NativeReaderHome(context).apply {
                    onOpen = {
                        assertFalse("Opening a document releases search focus before the callback", home.editText()?.hasFocus() == true)
                        opens++
                    }
                    onLibraryFilter = { value, _ -> query = value }
                    render(state)
                }
                activity.setContentView(FrameLayout(activity).apply {
                    addView(home, FrameLayout.LayoutParams(context.readerDp(260), ViewGroup.LayoutParams.MATCH_PARENT))
                })
                library = home.nativeHomeSection(1)
                open = requireNotNull(home.button("Open"))
                brand = nativeTestViews(home).single { it.contentDescription?.toString() == "About AllDoc" }
                navigation = nativeTestViews(home).filterIsInstance<NativeTabBar>().single()
                ordinaryPadding = intArrayOf(home.paddingLeft, home.paddingTop, home.paddingRight, home.paddingBottom)
            }
            fun dispatchIme(bottom: Int) {
                val bars = androidx.core.graphics.Insets.of(0, home.context.readerDp(20), 0, home.context.readerDp(24))
                val insets = androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars(), bars)
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.systemBars(), true)
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, bottom))
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), bottom > 0).build()
                val returned = androidx.core.view.ViewCompat.dispatchApplyWindowInsets(home, insets)
                assertFalse("Home must leave insets available to its host", returned.isConsumed)
                assertEquals(bars, returned.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()))
                assertEquals(bottom, returned.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom)
            }
            fun assertQuery() {
                assertSame("Keyboard changes must retain the editor", search, home.editText())
                assertSame("Keyboard changes must retain the text buffer", editable, search.text)
                assertEquals("annual report", search.text.toString())
                assertEquals("annual report", query)
                assertEquals("annual report", home.saveHomeState().getString("query"))
                assertEquals(6, search.selectionStart)
            }
            fun assertSearch() {
                assertQuery()
                assertTrue("Keyboard visibility must not move query focus", search.isFocused)
            }
            fun assertVisibleTitle(text: String): android.graphics.RectF {
                val title = nativeTestViews(library).filterIsInstance<TextView>().single { it.text.toString() == text }
                val full = requireNotNull(nativeHomeBounds(title, clipped = false))
                val visible = requireNotNull(nativeHomeBounds(title))
                val viewport = requireNotNull(nativeHomeBounds(library))
                assertEquals("The primary result/status must fit the live viewport", full.width(), visible.width(), 1f)
                assertEquals("The primary result/status must fit the live viewport", full.height(), visible.height(), 1f)
                assertTrue(full.top >= viewport.top && full.bottom <= viewport.bottom - library.paddingBottom + 1f)
                val layout = requireNotNull(title.layout)
                for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
                assertEquals(title.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                return full
            }
            try {
                awaitView(scenario) { home.hasWindowFocus() && !home.isLayoutRequested && open.height > 0 }
                scenario.onActivity {
                    assertEquals(2f, home.resources.configuration.fontScale, 0f)
                    assertTrue("The ordinary fixture must exceed the compact available-height budget",
                        home.height - ordinaryPadding[1] - ordinaryPadding[3] > home.context.readerDp(400))
                    assertEquals(View.VISIBLE, open.visibility)
                    assertTrue(open.isEnabled)
                    home.restoreHomeState(Bundle().apply { putInt("tab", 1) })
                }
                awaitView(scenario) { library.isShown && !home.isLayoutRequested && !library.isLayoutRequested }
                scenario.onActivity {
                    assertEquals(View.VISIBLE, open.visibility)
                    assertTrue(open.isEnabled)
                    assertEquals(home.context.readerDp(12), library.paddingBottom)
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    search = requireNotNull(home.editText())
                    // Focus the retained editor without requesting a platform keyboard;
                    // this fixture drives the normal insets callback deterministically.
                    search.showSoftInputOnFocus = false
                    assertTrue(search.requestFocusFromTouch())
                    search.setText("annual report"); search.setSelection(6)
                    editable = search.text
                    assertSearch()
                    dispatchIme(home.context.readerDp(240))
                    assertTrue("An ordinary-height keyboard does not hide the header Open action", open.isShown)
                    assertTrue(open.isEnabled)
                    assertEquals(0, opens)
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested &&
                    library.paddingBottom == home.context.readerDp(12) }
                scenario.onActivity {
                    assertEquals("The collection keeps only its trailing inset with a header action", home.context.readerDp(12), library.paddingBottom)
                    assertSearch()
                    val controls = nativeTestViews(home).filterIsInstance<NativeLibraryControls>().single()
                    // Apply the same padding contract as NativeReaderHost. Dispatching an
                    // IME inset alone does not reduce this directly mounted Home's budget.
                    val available = controls.measuredHeight + home.context.readerDp(200)
                    val top = home.context.readerDp(20)
                    val bottom = home.height - top - available
                    assertTrue("The fixture needs room for the owned IME inset", bottom > home.context.readerDp(24))
                    assertTrue(available <= home.context.readerDp(400))
                    home.setPadding(ordinaryPadding[0], top, ordinaryPadding[2], bottom)
                    dispatchIme(bottom)
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested &&
                    !library.hasPendingAdapterUpdates() && nativeTestViews(library).filterIsInstance<TextView>()
                        .any { it.text.toString() == "Annual report.md" && it.isShown } }
                scenario.onActivity {
                    assertSearch()
                    assertFalse("Passive branding yields the constrained search viewport", brand.isShown)
                    assertFalse("Open follows the hidden header in constrained search", open.isShown)
                    open.performClick()
                    assertEquals("A retained hidden Open cannot activate", 0, opens)
                    assertEquals(View.GONE, navigation.visibility)
                    compactTitleBounds = assertVisibleTitle("Annual report.md")
                    for (label in listOf("Clear search", "Filter documents", "Sort documents")) {
                        val action = nativeTestViews(home).single { it.contentDescription?.toString() == label }
                        assertTrue("$label remains available while typing", action.isShown && action.isEnabled)
                        val full = requireNotNull(nativeHomeBounds(action, clipped = false))
                        val visible = requireNotNull(nativeHomeBounds(action))
                        assertEquals(full.width(), visible.width(), 1f)
                        assertEquals(full.height(), visible.height(), 1f)
                    }
                    val row = nativeTestViews(library).single { it.tag == "document:1" }
                    val node = row.createAccessibilityNodeInfo()
                    try {
                        assertEquals("Annual report.md, Markdown document", node.contentDescription?.toString())
                        assertTrue(node.isEnabled && node.isClickable && node.isVisibleToUser)
                        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    home.requestLayout()
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested }
                scenario.onActivity {
                    assertSearch()
                    assertEquals("An unchanged measure must not oscillate the presentation", compactTitleBounds,
                        assertVisibleTitle("Annual report.md"))
                    home.render(state.copy(entries = emptyList()))
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested &&
                    nativeTestViews(library).filterIsInstance<TextView>().any { it.text.toString() == "No matches" && it.isShown } }
                scenario.onActivity {
                    assertSearch()
                    assertVisibleTitle("No matches")
                    home.render(state)
                    home.setPadding(ordinaryPadding[0], ordinaryPadding[1], ordinaryPadding[2], ordinaryPadding[3])
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested &&
                    !library.hasPendingAdapterUpdates() && brand.isShown && navigation.isShown }
                scenario.onActivity {
                    assertSearch()
                    assertEquals("Growing the viewport restores chrome even while IME remains visible", View.VISIBLE, navigation.visibility)
                    assertTrue("Growing the viewport restores the header Open action", open.isShown)
                    assertEquals(requireNotNull(nativeHomeBounds(home, clipped = false)).centerX(),
                        requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                    assertVisibleTitle("Annual report.md")
                    dispatchIme(0)
                    assertEquals(View.VISIBLE, open.visibility)
                    assertTrue(open.isEnabled)
                    assertSearch()
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested &&
                    library.paddingBottom == home.context.readerDp(12) }
                scenario.onActivity {
                    val title = nativeTestViews(library).filterIsInstance<TextView>().single {
                        it.tag == "document-title" && it.text.toString() == "Annual report"
                    }
                    assertTrue("Keyboard dismissal restores the cover grid at ordinary height", title.isShown)
                    assertEquals("Keyboard dismissal adds no bottom action runway", home.context.readerDp(12), library.paddingBottom)
                    assertTrue(open.isShown && open.isEnabled)
                    assertSearch()
                    assertTrue(open.performClick())
                    assertEquals("The restored action remains usable", 1, opens)
                    assertQuery()
                    assertFalse("Open deliberately dismisses query focus", search.hasFocus())
                    assertTrue(search.requestFocusFromTouch())
                    assertSearch()
                    dispatchIme(home.context.readerDp(240))
                    home.render(state.copy(active = false))
                    dispatchIme(0)
                    assertEquals(View.VISIBLE, open.visibility)
                    assertFalse("Keyboard dismissal cannot reactivate an inactive route", open.isEnabled)
                    open.performClick()
                    assertEquals("An inactive retained Open cannot activate", 1, opens)
                    assertSame(editable, search.text)
                    assertEquals("annual report", search.text.toString())
                    assertEquals(6, search.selectionStart)
                    home.render(state)
                    dispatchIme(home.context.readerDp(240))
                    assertTrue("The ordinary-height Library retains header Open with IME", open.isShown)
                    home.restoreHomeState(home.saveHomeState().apply { putInt("tab", 0) })
                    assertTrue("Recents retains the same header Open action", open.isShown)
                    assertTrue(open.isEnabled)
                }
            } finally { scenario.onActivity { home.release() } }
        }
    }

    @Test fun compoundLibrarySearchIsMeasuredOnFirstLayoutAndWidthChanges() {
        launchReaderTestActivity().use { scenario ->
            val document = LibraryDocument(17, null, "Sample.md", "text/markdown", 128,
                "content://owned-library/short-alias", 1, 1,
                representative = app.smallthingz.alldoc.state.LibraryRepresentative("Annual report.md", 1))
            val state = NativeReaderHomeState(colors = NativeHomeColors(Color.BLACK, Color.DKGRAY,
                Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), libraryAccessGranted = true,
                entries = listOf(LibraryEntry.Document(document)))
            data class SearchLayout(val shown: Boolean, val width: Int, val height: Int,
                val availableWidth: Int, val text: String, val textLayout: android.text.Layout?)
            var owned: NativeReaderHome? = null
            lateinit var home: NativeReaderHome
            var firstSearchLayout: SearchLayout? = null
            var modelQuery = "Sample"
            var openedDocument: LibraryDocument? = null
            var outgoingObserver: android.view.ViewTreeObserver? = null
            var outgoingListener: android.view.ViewTreeObserver.OnPreDrawListener? = null
            var saved = Bundle().apply { putInt("tab", 1); putString("query", modelQuery) }
            fun captureNextLayout() {
                firstSearchLayout = null
                home.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(view: View, left: Int, top: Int, right: Int, bottom: Int,
                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                        view.removeOnLayoutChangeListener(this)
                        val controls = nativeTestViews(view).filterIsInstance<NativeLibraryControls>().single()
                        val editor = requireNotNull(view.editText())
                        firstSearchLayout = SearchLayout(editor.isShown, editor.width, editor.height,
                            controls.width - controls.paddingLeft - controls.paddingRight,
                            editor.text.toString(), editor.layout)
                    }
                })
            }
            fun mount(fontScale: Float, widthDp: Int, captureSearch: Boolean, heightDp: Int = 700,
                libraryState: NativeReaderHomeState = state) {
                scenario.onActivity { activity ->
                    owned?.release()
                    val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                        this.fontScale = fontScale
                    }
                    val context = activity.createConfigurationContext(configuration)
                    home = NativeReaderHome(context).also { owned = it }.apply {
                        onLibraryFilter = { value, _ -> modelQuery = value }
                        onLibrary = { openedDocument = it }
                        restoreHomeState(saved)
                        render(libraryState)
                    }
                    if (captureSearch) captureNextLayout()
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(home, FrameLayout.LayoutParams(context.readerDp(widthDp), context.readerDp(heightDp)))
                    })
                }
                awaitView(scenario) { home.width > 0 && !home.isLayoutRequested }
            }
            fun assertFirstSearchLayout() {
                awaitView(scenario) { firstSearchLayout != null }
                scenario.onActivity {
                    val first = requireNotNull(firstSearchLayout)
                    assertTrue("The first layout exposes the retained editor", first.shown)
                    assertTrue("The editor has readable measured bounds", first.width >= home.context.readerDp(128) && first.height > 0)
                    assertTrue("The editor stays inside the compound surface", first.width <= first.availableWidth)
                    assertEquals("Sample", first.text)
                    val textLayout = requireNotNull(first.textLayout)
                    assertTrue("The first layout must measure the editor text", textLayout.width > 0)
                    assertEquals(1, textLayout.lineCount)
                    assertEquals("Sample", modelQuery)
                    assertEquals("Sample", home.saveHomeState().getString("query"))
                }
            }
            try {
                // Recreate the complete route at a larger font with its saved query/model.
                mount(fontScale = 1f, widthDp = 360, captureSearch = false)
                lateinit var library: NativeHomeCollectionView
                lateinit var retainedInput: EditText
                lateinit var retainedEditable: android.text.Editable
                var outgoingLayout: Pair<String, Boolean>? = null
                fun assertQuery(focused: Boolean) {
                    assertSame(retainedInput, home.editText())
                    assertSame(retainedEditable, retainedInput.text)
                    assertEquals("Sample", retainedInput.text.toString())
                    assertEquals("Sample", modelQuery)
                    assertEquals("Sample", home.saveHomeState().getString("query"))
                    assertEquals(3, retainedInput.selectionStart)
                    assertEquals(3, retainedInput.selectionEnd)
                    if (focused) assertTrue("A size change must retain query focus", retainedInput.isFocused)
                }
                fun assertShortResult(focused: Boolean) {
                    assertQuery(focused)
                    val row = nativeTestViews(library).single { it.tag == "document:17" }
                    val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    val metadata = requireNotNull(row.findViewWithTag<TextView>("document-subtitle"))
                    val cover = requireNotNull(row.findViewWithTag<View>("document-cover"))
                    val viewport = requireNotNull(nativeHomeBounds(library))
                    val open = requireNotNull(nativeHomeBounds(requireNotNull(home.button("Open")), clipped = false))
                    assertTrue("Header Open stays above the result viewport", open.bottom <= viewport.top + 1f)
                    for (view in listOf(row, title, metadata, cover)) {
                        val full = requireNotNull(nativeHomeBounds(view, clipped = false))
                        val visible = requireNotNull(nativeHomeBounds(view))
                        assertEquals("Complete first-result content must be visible without scrolling", full.width(), visible.width(), 1f)
                        assertEquals("Complete first-result content must be visible without scrolling", full.height(), visible.height(), 1f)
                        assertTrue(full.top >= viewport.top - 1f && full.bottom <= viewport.bottom + 1f)
                        assertFalse("Header Open cannot cover the first result", android.graphics.RectF.intersects(full, open))
                    }
                    assertEquals("Annual report.md", title.text.toString())
                    assertEquals("Matched: Sample.md", metadata.text.toString())
                    for (text in listOf(title, metadata)) {
                        val layout = requireNotNull(text.layout)
                        for (line in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(line))
                        assertEquals(text.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    }
                    assertTrue(requireNotNull(nativeHomeBounds(cover, clipped = false)).right <=
                        requireNotNull(nativeHomeBounds(title, clipped = false)).left)
                    for (label in listOf("About AllDoc", "Settings", "Recents", "Library", "Open")) {
                        val action = requireNotNull(home.button(label))
                        assertTrue("Short height without IME must retain $label", action.isShown && action.isEnabled)
                    }
                    val brand = requireNotNull(home.button("About AllDoc"))
                    assertEquals(requireNotNull(nativeHomeBounds(home, clipped = false)).centerX(),
                        requireNotNull(nativeHomeBounds(brand, clipped = false)).centerX(), 1f)
                    assertEquals("Annual report.md, Markdown document", row.contentDescription?.toString())
                    assertTrue(row.isEnabled && row.isClickable)
                }
                scenario.onActivity {
                    library = home.nativeHomeSection(1)
                    retainedInput = requireNotNull(home.editText())
                    retainedInput.showSoftInputOnFocus = false
                    assertTrue(retainedInput.requestFocusFromTouch())
                    retainedInput.setSelection(3)
                    retainedEditable = retainedInput.text
                    // A real short Home, with system padding only; IME is explicitly absent.
                    val bars = androidx.core.graphics.Insets.of(0, home.context.readerDp(20), 0, home.context.readerDp(24))
                    home.setPadding(0, bars.top, 0, bars.bottom)
                    androidx.core.view.ViewCompat.dispatchApplyWindowInsets(home,
                        androidx.core.view.WindowInsetsCompat.Builder()
                            .setInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars(), bars)
                            .setVisible(androidx.core.view.WindowInsetsCompat.Type.systemBars(), true)
                            .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.NONE)
                            .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), false).build())
                    home.layoutParams = home.layoutParams.apply { height = home.context.readerDp(444) }
                }
                awaitView(scenario) { home.height == home.context.readerDp(444) && home.hasWindowFocus() &&
                    library.isPointerInputAdmitted && !home.isLayoutRequested && !library.isLayoutRequested &&
                    !library.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    assertShortResult(focused = true)
                    home.render(state.copy(active = false))
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isLayoutRequested && !library.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    assertQuery(focused = false) // Deactivation intentionally relinquishes input focus.
                    val row = nativeTestViews(library).single { it.tag == "document:17" }
                    assertEquals("Annual report.md", row.findViewWithTag<TextView>("document-title").text.toString())
                    assertTrue(requireNotNull(nativeHomeBounds(row.findViewWithTag<View>("document-cover"), clipped = false)).right <=
                        requireNotNull(nativeHomeBounds(row.findViewWithTag<View>("document-title"), clipped = false)).left)
                    home.render(state)
                }
                awaitView(scenario) { home.hasWindowFocus() && library.isPointerInputAdmitted &&
                    !home.isLayoutRequested && !library.isLayoutRequested && !library.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    assertShortResult(focused = false)
                    outgoingObserver = home.viewTreeObserver
                    outgoingListener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            outgoingObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
                            if (library.isShown) {
                                val row = nativeTestViews(library).firstOrNull { it.tag == "document:17" }
                                val title = row?.findViewWithTag<TextView>("document-title")
                                val cover = row?.findViewWithTag<View>("document-cover")
                                if (title != null && cover != null) outgoingLayout = title.text.toString() to
                                    (requireNotNull(nativeHomeBounds(cover, clipped = false)).right <=
                                        requireNotNull(nativeHomeBounds(title, clipped = false)).left)
                            }
                            return true
                        }
                    }.also { outgoingObserver?.addOnPreDrawListener(it) }
                    assertTrue(requireNotNull(home.button("Recents")).performClick())
                }
                awaitView(scenario) { !home.isLayoutRequested && !library.isShown }
                scenario.onActivity {
                    outgoingListener?.let { listener -> outgoingObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener) }
                    // A disabled/finished native animation may have no outgoing draw.
                    outgoingLayout?.let { assertEquals("Annual report.md" to true, it) }
                    assertQuery(focused = false)
                    assertTrue(requireNotNull(home.button("Library")).performClick())
                }
                awaitView(scenario) { library.isShown && library.translationX == 0f && !home.isLayoutRequested &&
                    !library.isLayoutRequested && !library.hasPendingAdapterUpdates() && library.isPointerInputAdmitted }
                scenario.onActivity {
                    assertShortResult(focused = false)
                    // Start the next resize with an explicit caret after intentional tab navigation.
                    assertTrue(retainedInput.requestFocusFromTouch())
                    retainedInput.setSelection(3)
                    assertQuery(focused = true)
                    home.setPadding(0, 0, 0, 0)
                    home.layoutParams = home.layoutParams.apply { height = home.context.readerDp(700) }
                }
                awaitView(scenario) { home.height == home.context.readerDp(700) && !home.isLayoutRequested &&
                    !library.isLayoutRequested && !library.hasPendingAdapterUpdates() }
                scenario.onActivity {
                    assertQuery(focused = true)
                    val row = nativeTestViews(library).single { it.tag == "document:17" }
                    val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    val cover = requireNotNull(row.findViewWithTag<View>("document-cover"))
                    assertEquals("Annual report", title.text.toString())
                    assertEquals("Matched: Sample.md", row.findViewWithTag<TextView>("document-subtitle").text.toString())
                    assertTrue("Taller layout restores the cover above its caption",
                        requireNotNull(nativeHomeBounds(cover, clipped = false)).bottom <
                            requireNotNull(nativeHomeBounds(title, clipped = false)).top)
                    for (label in listOf("About AllDoc", "Recents", "Library", "Open"))
                        assertTrue(requireNotNull(home.button(label)).isShown)
                    saved = home.saveHomeState()
                }
                mount(fontScale = 2f, widthDp = 360, captureSearch = true)
                assertFirstSearchLayout()
                scenario.onActivity { saved = home.saveHomeState() }

                // A width change remeasures the same compound field, without replacing or
                // hiding its editor, text buffer or current selection.
                mount(fontScale = 2f, widthDp = 600, captureSearch = false)
                lateinit var input: EditText
                lateinit var editable: android.text.Editable
                scenario.onActivity {
                    input = requireNotNull(home.editText())
                    assertTrue(input.isShown)
                    input.setSelection(3)
                    editable = input.text
                    captureNextLayout()
                    home.layoutParams = (home.layoutParams as FrameLayout.LayoutParams).apply {
                        width = home.context.readerDp(360)
                    }
                }
                assertFirstSearchLayout()
                scenario.onActivity {
                    assertSame(input, home.editText())
                    assertSame(editable, input.text)
                    assertEquals("Sample", input.text.toString())
                    assertEquals(3, input.selectionStart)
                    assertEquals(3, input.selectionEnd)
                    assertTrue("Narrow reflow retains the visible editor", input.isShown)
                }

                // Exercise the mounted route's bounded local geometry. A portrait test
                // window can clip this 840dp Home; no whole-window or IME-fit claim follows.
                val longTitle = "Sample research programme planning notes with complete milestone descriptions, review decisions, dependency tracking and accessibility acceptance criteria.md"
                val documents = (0 until 6).map { index -> document.copy(id = 100L + index,
                    title = if (index == 0) longTitle else "Sample report ${index + 1}.md",
                    uri = "content://owned-library/compact-columns/$index", representative = null) }
                val columnsState = state.copy(entries = documents.map { LibraryEntry.Document(it) })
                val expectedKeys = columnsState.entries.map { requireNotNull(it).key }
                fun adoptLibrary() {
                    library = home.nativeHomeSection(1)
                    retainedInput = requireNotNull(home.editText())
                    retainedInput.showSoftInputOnFocus = false
                    retainedInput.setSelection(3)
                    retainedEditable = retainedInput.text
                }
                fun awaitColumns(count: Int) = awaitView(scenario) {
                    val manager = library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager
                    manager.spanCount == count && !library.hasPendingCompactLibraryColumns && home.hasWindowFocus() &&
                        library.committedItems.map { it.key } == expectedKeys && library.adapter?.itemCount == expectedKeys.size &&
                        library.isPointerInputAdmitted && !library.isComputingLayout && !home.isLayoutRequested && !library.isLayoutRequested &&
                        !library.hasPendingAdapterUpdates() && library.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                }
                fun rowFor(value: LibraryDocument): View = requireNotNull(library.findViewWithTag<View>("document:${value.id}"))
                fun assertCompleteTitle(row: View, expected: LibraryDocument) {
                    val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    val layout = requireNotNull(title.layout)
                    assertEquals(expected.title, title.text.toString())
                    assertTrue(layout.lineCount > 0)
                    for (line in 0 until layout.lineCount) assertEquals("Compact Library titles retain every line", 0, layout.getEllipsisCount(line))
                    assertEquals(expected.title.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    assertTrue("The complete text layout fits its measured title", layout.height <= title.height - title.compoundPaddingTop - title.compoundPaddingBottom)
                    assertEquals(expected.title, row.tooltipText?.toString())
                    assertEquals("${expected.title}, Markdown document", row.contentDescription?.toString())
                    assertEquals(documents.indexOf(expected), library.getChildAdapterPosition(row))
                }
                saved = Bundle().apply { putInt("tab", 1); putString("query", modelQuery) }
                mount(1f, 840, false, heightDp = 400, libraryState = columnsState)
                scenario.onActivity { home.layoutDirection = View.LAYOUT_DIRECTION_LTR; adoptLibrary() }
                awaitColumns(2)
                awaitView(scenario) {
                    (0..2).all { position -> library.findViewHolderForAdapterPosition(position)?.itemView?.let {
                        !it.isLayoutRequested && it.width > 0 && it.height > 0
                    } == true } && library.findViewWithTag<View>("document:${documents.first().id}")
                        ?.findViewWithTag<TextView>("document-title")?.layout != null
                }
                lateinit var manager: androidx.recyclerview.widget.StaggeredGridLayoutManager
                var ordinaryTitleSize = 0f
                scenario.onActivity {
                    manager = library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager
                    val first = rowFor(documents.first())
                    val second = rowFor(documents[1])
                    val firstBounds = requireNotNull(nativeHomeBounds(first, clipped = false))
                    val secondBounds = requireNotNull(nativeHomeBounds(second, clipped = false))
                    assertEquals(home.context.readerDp(840), home.width)
                    assertEquals(2, manager.spanCount)
                    assertFalse((first.layoutParams as androidx.recyclerview.widget.StaggeredGridLayoutManager.LayoutParams).isFullSpan)
                    assertFalse((second.layoutParams as androidx.recyclerview.widget.StaggeredGridLayoutManager.LayoutParams).isFullSpan)
                    assertEquals(firstBounds.top, secondBounds.top, 1f)
                    assertTrue("Ordered documents occupy distinct horizontal cells", firstBounds.right < secondBounds.left)
                    assertTrue("The mixed list starts with its first document", library.committedItems.none { it.kind == NativeHomeKind.HEADER })
                    assertCompleteTitle(first, documents.first())
                    val backgroundPixel = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        val background = requireNotNull(first.background)
                        background.setBounds(0, 0, first.width, first.height)
                        val canvas = android.graphics.Canvas(backgroundPixel)
                        canvas.translate(-(first.width / 2).toFloat(), -(first.height / 2).toFloat())
                        background.draw(canvas)
                        assertEquals("Compact Library results have no resting card fill", Color.TRANSPARENT, backgroundPixel.getPixel(0, 0))
                    } finally { backgroundPixel.recycle() }
                    val title = requireNotNull(first.findViewWithTag<TextView>("document-title"))
                    assertTrue("The long filename must exercise more than the old two-line cap", requireNotNull(title.layout).lineCount > 2)
                    ordinaryTitleSize = title.textSize
                    assertTrue(first.requestFocusFromTouch())
                    assertQuery(focused = false)
                    // Change width during a real native settling interval. The existing
                    // idle listener must apply the requested span without a new controller.
                    assertTrue(library.canScrollVertically(1))
                    library.smoothScrollBy(0, home.context.readerDp(40), null, 10_000)
                    assertEquals(androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING, library.scrollState)
                    home.layoutParams = home.layoutParams.apply { width = home.context.readerDp(360) }
                }
                awaitView(scenario) { home.width == home.context.readerDp(360) && !home.isLayoutRequested && !library.isLayoutRequested }
                scenario.onActivity {
                    assertEquals("Width-only reflow must wait for native scrolling to end", 2, manager.spanCount)
                    assertTrue(library.hasPendingCompactLibraryColumns)
                    assertEquals(androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING, library.scrollState)
                    library.stopScroll()
                }
                awaitColumns(1)
                scenario.onActivity {
                    assertSame(manager, library.layoutManager)
                    assertTrue("The same document key retains keyboard focus after reflow", rowFor(documents.first()).hasFocus())
                    assertQuery(focused = false)
                    assertCompleteTitle(rowFor(documents.first()), documents.first())
                    home.layoutParams = home.layoutParams.apply { width = home.context.readerDp(840) }
                }
                awaitColumns(2)
                scenario.onActivity {
                    assertSame(manager, library.layoutManager)
                    assertTrue(rowFor(documents.first()).hasFocus())
                    assertQuery(focused = false)
                    assertNull("Layout and scrolling cannot activate a document", openedDocument)
                }
                var scrolls = 0
                while (true) {
                    var forward = false
                    scenario.onActivity {
                        forward = library.canScrollVertically(1)
                        if (forward) assertTrue(library.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    }
                    if (!forward) break
                    assertTrue("The finite six-document fixture must reach its end", ++scrolls <= documents.size)
                    awaitColumns(2)
                }
                assertTrue("The terminal pair is reached through native scrolling", scrolls > 0)
                scenario.onActivity {
                    val lastRight = manager.findLastVisibleItemPositions(null)[1]
                    val tail = requireNotNull(library.findViewHolderForAdapterPosition(lastRight)).itemView
                    val expected = documents.single { tail.tag == "document:${it.id}" }
                    val full = requireNotNull(nativeHomeBounds(tail, clipped = false))
                    val viewport = requireNotNull(nativeHomeBounds(library, clipped = false))
                    val openAction = requireNotNull(home.button("Open"))
                    val homeBounds = requireNotNull(nativeHomeBounds(home, clipped = false))
                    assertTrue("The tested tail occupies the right cell", full.centerX() > viewport.centerX())
                    assertTrue("The complete tail stays within the Library's local viewport", full.left >= viewport.left && full.right <= viewport.right && full.top >= viewport.top && full.bottom <= viewport.bottom)
                    assertEquals("Header Open needs no floating footer runway", home.context.readerDp(12), library.paddingBottom)
                    if (openAction.isShown) {
                        val open = requireNotNull(nativeHomeBounds(openAction, clipped = false))
                        assertTrue(homeBounds.contains(open))
                        assertTrue(open.bottom <= viewport.top + 1f)
                        assertFalse(android.graphics.RectF.intersects(full, open))
                    }
                    assertCompleteTitle(tail, expected)
                    assertTrue(tail.isEnabled && tail.isClickable && home.hasWindowFocus())
                    assertTrue(tail.performClick())
                    assertEquals("Activation uses the committed document at that unchanged key", expected, openedDocument)
                }
                mount(2f, 840, false, heightDp = 400, libraryState = columnsState)
                scenario.onActivity { adoptLibrary() }
                awaitColumns(1)
                scenario.onActivity {
                    assertEquals("The same wide width falls back at enlarged native text", home.context.readerDp(840), home.width)
                    val first = rowFor(documents.first())
                    assertCompleteTitle(first, documents.first())
                    assertTrue(requireNotNull(first.findViewWithTag<TextView>("document-title")).textSize > ordinaryTitleSize)
                    assertQuery(focused = false)
                }
            } finally { scenario.onActivity {
                outgoingListener?.let { listener -> outgoingObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener) }
                owned?.let { route ->
                    nativeTestViews(route).filterIsInstance<NativeHomeCollectionView>().forEach { it.stopScroll() }
                    route.release()
                }
            } }
        }
    }

    @Test fun compoundSearchLimitsEditsWithoutReplacingTheBuffer() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                var lastQuery: String? = null
                val controls = NativeLibraryControls(activity).apply { onQueryChange = { lastQuery = it } }
                activity.setContentView(controls)
                val input = requireNotNull(controls.editText())
                val prefix = "a".repeat(64)
                val suffix = "b".repeat(64)
                val fullQuery = prefix + suffix
                val emoji = "\uD83D\uDE00"
                input.setText(fullQuery)
                val editable = input.text
                input.setSelection(prefix.length)

                editable.insert(prefix.length, "x")
                assertSame(editable, input.text)
                assertEquals(fullQuery, editable.toString())
                assertEquals(fullQuery, lastQuery)
                assertEquals(prefix.length, input.selectionStart)
                assertEquals(prefix.length, input.selectionEnd)

                editable.replace(prefix.length, prefix.length + 2, "x$emoji")
                val shortened = prefix + "x" + suffix.drop(2)
                assertSame(editable, input.text)
                assertEquals(shortened, editable.toString())
                assertEquals(shortened, lastQuery)

                editable.replace(prefix.length, prefix.length + 1, emoji)
                val withEmoji = prefix + emoji + suffix.drop(2)
                assertSame(editable, input.text)
                assertEquals(withEmoji, editable.toString())
                assertEquals(withEmoji, lastQuery)

                val restoredPrefix = "c".repeat(127)
                val overlong = restoredPrefix + emoji
                input.setSelection(withEmoji.length)
                controls.renderScope(overlong, emptySet(), true, true, LibrarySort.TYPE,
                    NativeLibraryQuerySnapshot(overlong, overlong.length, overlong.length))
                assertEquals(restoredPrefix, input.text.toString())
                assertEquals(restoredPrefix.length, input.selectionStart)
                assertEquals(withEmoji, lastQuery)
                val restored = input.text
                input.setSelection(2, 5)
                controls.render(overlong, emptySet(), true, true)
                assertSame(restored, input.text)
                assertEquals(2, input.selectionStart)
                assertEquals(5, input.selectionEnd)
            }
        }
    }

    @Test fun compoundSearchKeepsItsInputAndSelectionAcrossRender() {
        launchReaderTestActivity().use { scenario ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var originalTouchMode = false
            scenario.onActivity { originalTouchMode = it.window.decorView.isInTouchMode }
            try {
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    lateinit var controls: NativeLibraryControls
                    lateinit var field: NativeLabeledTextField
                    lateinit var input: EditText
                    lateinit var outside: NativeMaterialButtonView
                    lateinit var editable: android.text.Editable
                    var lastQuery: String? = null
                    val maskRequests = mutableListOf<Set<LibraryCategory>>()
                    instrumentation.setInTouchMode(false)
                    scenario.onActivity { activity ->
                        val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                        val context = activity.createConfigurationContext(configuration)
                        controls = NativeLibraryControls(context).apply {
                            layoutDirection = direction
                            onQueryChange = { lastQuery = it }
                            onHiddenTypesChange = { maskRequests += it.toSet() }
                        }
                        controls.render("", emptySet(), true, true)
                        field = nativeTestViews(controls).filterIsInstance<NativeLabeledTextField>().single()
                        input = field.editor
                        input.showSoftInputOnFocus = false // Focus/geometry assertions do not claim IME visibility.
                        outside = readerAction(context, "Other action", nativeSystemControlPalette(context)) {}
                        activity.setContentView(android.widget.LinearLayout(activity).apply {
                            orientation = android.widget.LinearLayout.VERTICAL
                            addView(outside, ViewGroup.LayoutParams(context.readerDp(260), context.readerDp(48)))
                            addView(controls, ViewGroup.LayoutParams(context.readerDp(260), ViewGroup.LayoutParams.WRAP_CONTENT))
                        })
                        assertTrue(outside.requestFocus())
                    }
                    fun assertBuffer(query: String, start: Int, end: Int = start) {
                        assertSame(input, controls.editText())
                        assertSame(editable, input.text)
                        assertEquals(query, input.text.toString())
                        assertEquals(start, input.selectionStart)
                        assertEquals(end, input.selectionEnd)
                        assertTrue("Closing editing retains the visible editor", input.isShown)
                        assertNotEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, input.importantForAccessibility)
                    }
                    fun assertCompoundGeometry() {
                        fun bounds(view: View) = android.graphics.Rect().also {
                            view.getDrawingRect(it); field.offsetDescendantRectToMyCoords(view, it)
                        }
                        val filter = requireNotNull(controls.button("Filter documents"))
                        val sort = requireNotNull(controls.button("Sort documents"))
                        val dividerRow = filter.parent as NativeDividerLayout
                        assertSame(dividerRow, sort.parent)
                        assertNull("The action row leaves the outer border to the search field", dividerRow.background)
                        for (action in listOf(filter, sort)) {
                            assertTrue((action.layoutParams as NativeGroupLayout.LayoutParams).dividerStart)
                        }
                        val actions = listOf(controls.clear, filter, sort)
                        val fieldBounds = android.graphics.Rect(0, 0, field.width, field.height)
                        val editorBounds = bounds(input)
                        assertTrue(input.width >= controls.context.readerDp(128))
                        assertTrue(fieldBounds.contains(editorBounds))
                        for (action in actions) {
                            assertTrue(action.isShown)
                            assertTrue("Shared actions retain 48dp targets", action.width >= controls.context.readerDp(48) &&
                                action.height >= controls.context.readerDp(48))
                            assertTrue("Search, Filter and Sort share one bounded surface", fieldBounds.contains(bounds(action)))
                            assertFalse("Actions cannot cover the editor", android.graphics.Rect.intersects(editorBounds, bounds(action)))
                        }
                        for (i in actions.indices) for (j in i + 1 until actions.size)
                            assertFalse(android.graphics.Rect.intersects(bounds(actions[i]), bounds(actions[j])))
                        assertTrue("Narrow font-2 layout wraps actions below the readable editor", bounds(filter).top >= editorBounds.bottom)
                        assertTrue(controls.suffix.isShown)
                        assertEquals("3/4", controls.suffix.text.toString())
                        val count = bounds(controls.suffix)
                        assertTrue(fieldBounds.contains(count))
                        val gap = if (direction == View.LAYOUT_DIRECTION_LTR) bounds(filter).left - count.right
                            else count.left - bounds(filter).right
                        assertTrue("The count leaves a logical 4dp gap before Filter", gap >= controls.context.readerDp(4))
                        if (direction == View.LAYOUT_DIRECTION_LTR) {
                            assertTrue(bounds(controls.clear).right <= bounds(filter).left)
                            assertTrue(bounds(filter).right <= bounds(sort).left)
                        } else {
                            assertTrue(bounds(controls.clear).left >= bounds(filter).right)
                            assertTrue(bounds(filter).left >= bounds(sort).right)
                        }
                    }
                    fun enterFromKeyboard(target: View) {
                        assertTrue(nativeTestRequestFocus(target))
                        assertFalse("Exercise real non-touch focus", target.isInTouchMode)
                        val down = SystemClock.uptimeMillis()
                        val pressed = controls.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN,
                            KeyEvent.KEYCODE_ENTER, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                        val released = controls.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                            KeyEvent.KEYCODE_ENTER, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                        assertTrue(pressed || released)
                    }
                    awaitView(scenario) { controls.hasWindowFocus() && !controls.isLayoutRequested && input.width > 0 }
                    instrumentation.setInTouchMode(false)
                    awaitView(scenario) { !controls.isInTouchMode }
                    scenario.onActivity {
                        assertTrue("An idle empty search exposes its leading action", controls.launcher.isShown)
                        assertFalse(controls.clear.isShown)
                        assertTrue(input.isShown && input.isEnabled)
                        enterFromKeyboard(controls.launcher)
                        assertTrue(input.hasFocus())
                        assertFalse("Editing removes the search glyph", controls.launcher.isShown)
                        assertEquals("Close search", controls.clear.contentDescription?.toString())
                        input.setText("annual report"); input.setSelection(6)
                        editable = input.text
                        controls.render("annual report", setOf(LibraryCategory.BOOKS), true, true)
                        assertBuffer("annual report", 6)
                        assertTrue(input.hasFocus())
                    }
                    awaitView(scenario) { !controls.isLayoutRequested && !input.isLayoutRequested }
                    scenario.onActivity {
                        assertCompoundGeometry()
                        assertEquals("Clear search", controls.clear.contentDescription?.toString())
                        assertEquals("There is exactly one visible X action", 1, nativeTestViews(controls).count {
                            it.isShown && it.isClickable && it.contentDescription?.toString() in listOf("Clear search", "Close search")
                        })
                        val down = SystemClock.uptimeMillis()
                        assertTrue(controls.dispatchKeyEvent(KeyEvent(down, down, KeyEvent.ACTION_DOWN,
                            KeyEvent.KEYCODE_ESCAPE, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)))
                        controls.dispatchKeyEvent(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                            KeyEvent.KEYCODE_ESCAPE, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
                        assertFalse(input.hasFocus())
                        assertTrue("Escape returns to the retained Clear action", controls.clear.hasFocus())
                        assertBuffer("annual report", 6)
                        assertFalse("A second Back belongs to the outer route", controls.handleBack())
                        assertEquals("annual report", lastQuery)
                        controls.focusSearch()
                        input.setSelection(2, 8)
                        assertTrue(controls.handleBack())
                        assertBuffer("annual report", 2, 8)
                        assertTrue(controls.clear.hasFocus())
                        controls.focusSearch()
                        input.setSelection(6)
                        assertTrue(nativeTestRequestFocus(controls.clear))
                        assertTrue("Back from the focused X closes editing without clearing", controls.handleBack())
                        assertBuffer("annual report", 6)
                        assertTrue(controls.clear.hasFocus())
                        controls.focusSearch()
                        assertTrue(nativeTestRequestFocus(outside))
                        assertTrue(controls.handleBack())
                        assertTrue("An unrelated current focus owner is retained", outside.hasFocus())
                        assertBuffer("annual report", 6)
                        controls.render("annual report", emptySet(), false, true)
                        assertFalse(input.isEnabled); assertFalse(controls.clear.isEnabled)
                        controls.clear.performClick()
                        assertBuffer("annual report", 6)
                        assertEquals("annual report", lastQuery)
                        assertFalse(controls.handleBack())
                        controls.render("annual report", emptySet(), true, false)
                        val filter = requireNotNull(controls.button("Filter documents"))
                        val sort = requireNotNull(controls.button("Sort documents"))
                        assertTrue(input.isEnabled)
                        assertFalse(filter.isEnabled); assertFalse(sort.isEnabled)
                        filter.performClick(); sort.performClick()
                        assertNull(controls.currentFilterMenu)
                        assertTrue(maskRequests.isEmpty())
                        controls.render("annual report", emptySet(), true, true)
                        assertTrue(nativeTestRequestFocus(controls.clear))
                        val clearDown = SystemClock.uptimeMillis()
                        assertTrue(controls.clear.dispatchKeyEvent(KeyEvent(clearDown, clearDown, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)))
                        controls.render("corrected report", emptySet(), true, true)
                        controls.clear.dispatchKeyEvent(KeyEvent(clearDown, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
                        assertEquals("A held Clear must preserve a replacement query", "corrected report", input.text.toString())
                        assertTrue(controls.clear.performClick())
                        assertEquals("", input.text.toString()); assertEquals("", lastQuery)
                        assertEquals(0, input.selectionStart); assertEquals(0, input.selectionEnd)
                        assertTrue("Clear retains editing focus", input.hasFocus())
                        assertFalse(controls.launcher.isShown)
                        assertEquals("Close search", controls.clear.contentDescription?.toString())
                        enterFromKeyboard(controls.clear)
                        assertFalse(input.hasFocus())
                        assertTrue("Empty X returns keyboard focus to the leading Search action", controls.launcher.hasFocus())
                        assertFalse(controls.clear.isShown)
                        assertFalse(controls.handleBack())
                        enterFromKeyboard(controls.launcher)
                        assertTrue(input.hasFocus())
                        val previousListener = controls.launcher.onFocusChangeListener
                        try {
                            controls.launcher.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                                previousListener?.onFocusChange(view, focused)
                                if (focused) assertTrue(nativeTestRequestFocus(outside))
                            }
                            assertTrue(controls.handleBack())
                            assertTrue("A return-target callback may choose a newer visible owner", outside.hasFocus())
                            assertFalse(input.hasFocus())
                            assertFalse(controls.handleBack())
                        } finally { controls.launcher.onFocusChangeListener = previousListener }
                    }
                    instrumentation.setInTouchMode(true)
                    awaitView(scenario) { controls.isInTouchMode && !controls.isLayoutRequested }
                    scenario.onActivity {
                        controls.focusSearch()
                        assertTrue(input.hasFocus())
                        val close = controls.clear
                        assertEquals("Close search", close.contentDescription?.toString())
                        val down = SystemClock.uptimeMillis()
                        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                                close.width / 2f, close.height / 2f, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                            try { assertTrue("The mounted empty X receives the pointer sequence", close.dispatchTouchEvent(event)) }
                            finally { event.recycle() }
                        }
                    }
                    awaitView(scenario) { !controls.isLayoutRequested }
                    scenario.onActivity {
                        assertTrue(controls.isInTouchMode)
                        assertFalse("Pointer Close must not let native fallback reopen the editor", input.hasFocus())
                        assertTrue(controls.launcher.isShown); assertFalse(controls.clear.isShown)
                        assertFalse("Pointer Close consumes editing once", controls.handleBack())
                        assertFalse("Repeated Back remains available to the outer route", controls.handleBack())
                        controls.focusSearch()
                        val previousListener = input.onFocusChangeListener
                        val previousOutsideTouchFocus = outside.isFocusableInTouchMode
                        var focusLossCallbackRan = false
                        try {
                            input.onFocusChangeListener = View.OnFocusChangeListener { view, focused ->
                                previousListener?.onFocusChange(view, focused)
                                if (!focused) {
                                    focusLossCallbackRan = true
                                    outside.isFocusableInTouchMode = true
                                    assertTrue(outside.requestFocus())
                                }
                            }
                            assertTrue(controls.handleBack())
                            assertTrue("Exercise the native input focus-loss callback", focusLossCallbackRan)
                            assertTrue("Touch Close preserves a callback-selected unrelated owner", outside.hasFocus())
                            assertFalse(input.hasFocus())
                            assertFalse(controls.handleBack())
                        } finally {
                            input.onFocusChangeListener = previousListener
                            outside.isFocusableInTouchMode = previousOutsideTouchFocus
                        }
                        controls.focusSearch()
                        assertTrue("An explicit later edit remains available", input.hasFocus())
                        controls.render("replacement query", setOf(LibraryCategory.BOOKS), true, true)
                        input.setSelection(4, 7); editable = input.text
                        assertTrue(controls.handleBack())
                        assertBuffer("replacement query", 4, 7)
                        assertEquals("3 of 4 types included", nativeTestStateDescription(requireNotNull(controls.button("Filter documents"))))
                        assertTrue(maskRequests.isEmpty())
                        controls.focusSearch()
                        assertBuffer("replacement query", 4, 7)
                        assertTrue(controls.clear.performClick())
                        assertEquals("", input.text.toString())
                        assertEquals(0, input.selectionStart); assertEquals(0, input.selectionEnd)
                        assertTrue(input.hasFocus())
                    }
                }
            } finally { instrumentation.setInTouchMode(originalTouchMode) }
        }
    }

    @Test fun liveFilterRetainsSearchSelectionAndRetiresWhenCovered() {
        launchReaderTestActivity().use { scenario ->
            lateinit var controls: NativeLibraryControls
            lateinit var input: EditText
            lateinit var editable: android.text.Editable
            lateinit var filter: View
            lateinit var unrelated: View
            val masks = mutableListOf<Set<LibraryCategory>>()
            val books = setOf(LibraryCategory.BOOKS)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var originalTouchMode = true
            scenario.onActivity { activity ->
                originalTouchMode = activity.window.decorView.isInTouchMode
                val config = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val scaled = activity.createConfigurationContext(config)
                val context = object : android.content.ContextWrapper(activity) {
                    override fun getResources() = scaled.resources
                }
                controls = NativeLibraryControls(context).apply {
                    onHiddenTypesChange = { value ->
                        masks += value
                        assertTrue(requireNotNull(currentFilterMenu).isShowing)
                        render("office-guide.pdf", value, true, true)
                    }
                    render("office-guide.pdf", books, true, true)
                }
                unrelated = android.widget.Button(activity).apply { text = "Unrelated action" }
                activity.setContentView(android.widget.LinearLayout(activity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    addView(controls, ViewGroup.LayoutParams(activity.readerDp(280), ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(unrelated, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                })
            }
            try {
                instrumentation.setInTouchMode(false)
                awaitView(scenario) { controls.width > 0 && controls.hasWindowFocus() }
                scenario.onActivity {
                    input = requireNotNull(controls.editText())
                    input.setSelection(5, 8)
                    editable = input.text
                    filter = requireNotNull(controls.button("Filter documents"))
                    assertTrue(nativeTestRequestFocus(filter))
                    assertTrue(filter.performClick())
                }
                fun awaitMenu() = awaitView(scenario) { controls.currentFilterMenu?.let {
                    it.isShowing && it.contentView.hasWindowFocus() && it.contentView.width > 0 && it.contentView.height > 0
                } == true }
                awaitMenu()
                scenario.onActivity {
                    val popup = requireNotNull(controls.currentFilterMenu)
                    val screenFrame = android.graphics.Rect().also(filter::getWindowVisibleDisplayFrame)
                    val origin = IntArray(2).also(popup.contentView::getLocationOnScreen)
                    assertTrue(screenFrame.contains(origin[0], origin[1],
                        origin[0] + popup.contentView.width, origin[1] + popup.contentView.height))
                    val rows = nativeTestViews(popup.contentView).filterIsInstance<NativeChip>().toList()
                    assertEquals(LibraryCategory.available.size, rows.size)
                    rows.forEach { row ->
                        val label = requireNotNull(row.layout)
                        assertTrue(label.height <= row.height - row.compoundPaddingTop - row.compoundPaddingBottom)
                        val node = row.createAccessibilityNodeInfo()
                        try { assertTrue(node.isCheckable) }
                        finally { @Suppress("DEPRECATION") node.recycle() }
                    }
                    val documents = rows.single { it.contentDescription == "Library: Documents" }
                    val slides = rows.single { it.contentDescription == "Library: Presentations" }
                    assertTrue(documents.isChecked && slides.isChecked)
                    assertTrue(documents.performClick())
                    assertTrue(slides.performClick())
                    assertEquals(listOf(books + LibraryCategory.DOCUMENTS,
                        books + LibraryCategory.DOCUMENTS + LibraryCategory.PRESENTATIONS), masks)
                    assertSame(popup, controls.currentFilterMenu)
                    assertFalse(documents.isChecked || slides.isChecked)
                    assertSame(editable, input.text)
                    assertEquals(5, input.selectionStart)
                    assertEquals(8, input.selectionEnd)
                    assertTrue(popup.contentView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
                    assertTrue(popup.contentView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)))
                }
                awaitView(scenario) { controls.currentFilterMenu == null && controls.hasWindowFocus() && filter.hasFocus() }
                scenario.onActivity { assertTrue(filter.performClick()) }
                awaitMenu()
                scenario.onActivity {
                    val decor = requireNotNull(controls.currentFilterMenu).contentView.rootView
                    val time = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue(decor.dispatchKeyEvent(KeyEvent(time, time, action, KeyEvent.KEYCODE_BACK, 0)))
                    }
                }
                awaitView(scenario) { controls.currentFilterMenu == null && controls.hasWindowFocus() && filter.hasFocus() }
                scenario.onActivity { assertTrue(filter.performClick()) }
                awaitMenu()
                scenario.onActivity {
                    assertTrue(unrelated.requestFocus())
                    val decor = requireNotNull(controls.currentFilterMenu).contentView.rootView
                    val time = SystemClock.uptimeMillis()
                    val outside = MotionEvent.obtain(time, time, MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
                    try { assertTrue(decor.dispatchTouchEvent(outside)) } finally { outside.recycle() }
                }
                awaitView(scenario) { controls.currentFilterMenu == null && controls.hasWindowFocus() && unrelated.hasFocus() }
                scenario.onActivity {
                    assertEquals(2, masks.size)
                    assertTrue(filter.performClick())
                }
                awaitMenu()
                scenario.onActivity {
                    val popup = requireNotNull(controls.currentFilterMenu)
                    val retained = nativeTestViews(popup.contentView).filterIsInstance<NativeChip>().first()
                    controls.render("office-guide.pdf", masks.last(), false, true)
                    assertNull(controls.currentFilterMenu)
                    retained.performClick()
                    assertEquals(2, masks.size)
                }
            } finally {
                scenario.onActivity { controls.release() }
                instrumentation.setInTouchMode(originalTouchMode)
            }
        }
    }

    @Test fun clearingLibrarySearchRestoresTheBrowseAnchorThroughKeyboardReflow() = checkLibraryGridReturn(false)

    @Test fun clearingLibrarySearchAfterAnInsertionUsesTheSurvivingDocument() = checkLibraryGridReturn(true)

    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @Test fun doubleFontLibrarySearchClearRestoresItsScrolledGridAfterCompactReflow() =
        checkLibraryGridReturn(false, doubleFont = true)

    private fun checkLibraryGridReturn(insertBefore: Boolean, doubleFont: Boolean = false) {
        val application = if (doubleFont) InstrumentationRegistry.getInstrumentation().targetContext.applicationContext else null
        val applicationConfiguration = application?.resources?.configuration?.let { android.content.res.Configuration(it) }
        launchReaderTestActivity(doubleFont = doubleFont).use { scenario ->
            val columns = if (doubleFont) 2 else 3
            val query = app.smallthingz.alldoc.state.LibraryQuery()
            val documents = (0 until 400).map { index ->
                val deck = index % 4 == 1
                val title = if (deck) "Slides $index.pptx" else "Sample report $index.md"
                val mime = if (deck) "application/vnd.openxmlformats-officedocument.presentationml.presentation" else "text/markdown"
                LibraryDocument(index.toLong(), null, title, mime, 128,
                    "content://owned-library/search-anchor/$index", 1, 1)
            }
            fun window(prefix: String, start: Int, count: Int, request: LibraryBrowseReturn? = null): List<LibraryEntry.Document> {
                val rows = documents.subList(start, start + count)
                val displayed = if (insertBefore && request != null) listOf(documents[start - 1]) + rows.dropLast(1) else rows
                return displayed.mapIndexed { index, document ->
                    LibraryEntry.Document(document, "$prefix:document:${document.id}", LibraryBrowseRow(start + index, query, request))
                }
            }
            val browse = NativeReaderHomeState(colors = NativeHomeColors(Color.BLACK, Color.DKGRAY,
                Color.BLUE, Color.WHITE, Color.LTGRAY, Color.GRAY, Color.WHITE), libraryAccessGranted = true,
                entries = window("browse", 200, 96))
            lateinit var home: NativeReaderHome
            var owner: NativeReaderHome? = null
            lateinit var library: NativeHomeCollectionView
            lateinit var manager: androidx.recyclerview.widget.StaggeredGridLayoutManager
            val queries = mutableListOf<String>()
            var returned: LibraryBrowseReturn? = null
            val opened = mutableListOf<LibraryDocument>()
            var returnCalls = 0
            var queryCountBeforeSearch = 0
            lateinit var retainedEditor: EditText
            lateinit var retainedBuffer: android.text.Editable
            fun assertLargeFontGeometry(activity: ReaderTestActivity) {
                if (!doubleFont) return
                activity.verifyTestDisplay()
                assertEquals(applicationConfiguration, application!!.resources.configuration)
                assertEquals(2f, activity.resources.configuration.fontScale, 0f)
                for (view in listOf(home, library, requireNotNull(home.editText())))
                    assertEquals("The owned activity and real controls must use double font", 2f,
                        view.resources.configuration.fontScale, 0f)
                assertEquals(activity.readerDp(408), home.width)
                assertEquals(activity.readerDp(700), home.height)
                for (view in listOf(home, library, requireNotNull(home.editText()))) {
                    assertTrue("The exercised surface must be shown and attached", view.isShown && view.isAttachedToWindow)
                    assertEquals("The exercised surface must not be hidden or off-window",
                        requireNotNull(nativeHomeBounds(view, clipped = false)), requireNotNull(nativeHomeBounds(view)))
                }
                assertEquals("Reflow/search cannot activate a document", emptyList<LibraryDocument>(), opened)
            }
            fun assertRetainedEditor() {
                if (!doubleFont) return
                assertSame(retainedEditor, home.editText())
                assertSame(retainedBuffer, retainedEditor.text)
                assertTrue(retainedEditor.isFocused)
            }
            fun editQuery(text: String) {
                if (doubleFont) {
                    assertRetainedEditor()
                    retainedBuffer.replace(0, retainedBuffer.length, text)
                } else requireNotNull(home.editText()).setText(text)
            }
            fun ready() = home.hasWindowFocus() && library.isShown && library.isPointerInputAdmitted &&
                !library.hasPendingAdapterUpdates() && !home.isLayoutRequested && !library.isLayoutRequested && !library.isComputingLayout
            fun dispatchIme(visible: Boolean) {
                val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                val bottom = if (visible) home.context.readerDp(240) else 0
                val insets = androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(ime, androidx.core.graphics.Insets.of(0, 0, 0, bottom))
                    .setVisible(ime, visible).build()
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(home, insets)
            }
            fun returnedRowTop(key: String): Int? {
                val position = library.committedItems.indexOfFirst { it.key == key }
                return if (position < 0) null else manager.findViewByPosition(position)?.let { it.top - library.paddingTop }
            }
            fun visibleBounds() = buildMap<Long, android.graphics.Rect> {
                for (i in 0 until library.childCount) {
                    val child = library.getChildAt(i)
                    if (child.bottom <= 0 || child.top >= library.height) continue
                    val row = library.committedItems.getOrNull(library.getChildAdapterPosition(child)) ?: continue
                    put(row.key.substringAfterLast(':').toLong(), android.graphics.Rect(child.left, child.top, child.right, child.bottom))
                }
            }
            try {
                scenario.onActivity { activity ->
                    home = NativeReaderHome(activity).apply {
                        owner = this
                        restoreHomeState(Bundle().apply { putInt("tab", 1) })
                        onLibraryFilter = { text, _ -> queries += text }
                        onLibraryBrowseReturn = { returned = it; if (doubleFont) returnCalls++ }
                        if (doubleFont) onLibrary = { opened.add(it) }
                        render(browse)
                    }
                    library = home.nativeHomeSection(1)
                    manager = library.layoutManager as androidx.recyclerview.widget.StaggeredGridLayoutManager
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(home, FrameLayout.LayoutParams(activity.readerDp(if (doubleFont) 408 else 412), activity.readerDp(700)))
                    })
                }
                awaitView(scenario) { ready() && manager.spanCount > 1 && library.committedItems.size == browse.entries.size && library.childCount > 0 }
                if (doubleFont) {
                    // Failure-only observations of the same single seed; never repair its scroll.
                    fun seedSnapshot(label: String): String = try {
                        val saved = home.saveHomeState()
                        val focus = home.rootView.findFocus()
                        val bounds = android.graphics.Rect()
                        val globallyVisible = library.getGlobalVisibleRect(bounds)
                        val children = (0 until minOf(library.childCount, 16)).map { index ->
                            val child = library.getChildAt(index)
                            val position = library.getChildAdapterPosition(child)
                            val row = library.committedItems.getOrNull(position)
                            "$position:${row?.key}:[${child.left},${child.top},${child.right},${child.bottom}]" +
                                ":shown=${child.isShown}:focused=${child.hasFocus()}"
                        }
                        "$label windowFocus=${home.hasWindowFocus()} shown=${library.isShown} " +
                            "input=${library.isPointerInputAdmitted} adapterPending=${library.hasPendingAdapterUpdates()} " +
                            "homeLayout=${home.isLayoutRequested} listLayout=${library.isLayoutRequested} " +
                            "computing=${library.isComputingLayout} scrollState=${library.scrollState} " +
                            "saved=${saved.getInt("libraryIndex")}/${saved.getInt("libraryOffset")} " +
                            "firstBySpan=${manager.findFirstVisibleItemPositions(null).contentToString()} " +
                            "spans=${manager.spanCount} items=${library.committedItems.size} " +
                            "home=${home.width}x${home.height} list=${library.width}x${library.height} " +
                            "padding=${library.paddingLeft},${library.paddingTop},${library.paddingRight},${library.paddingBottom} " +
                            "globalVisible=$globallyVisible globalBounds=$bounds " +
                            "font=${home.resources.configuration.fontScale}/${library.resources.configuration.fontScale} " +
                            "applicationUnchanged=${applicationConfiguration == application!!.resources.configuration} " +
                            "touchMode=${home.isInTouchMode} focus=${focus?.javaClass?.simpleName}:${focus?.tag} " +
                            "children=${library.childCount} sampledFirst16=$children"
                    } catch (failure: Exception) {
                        "$label diagnosticError=${failure.javaClass.name}"
                    }
                    var beforeSeed = "not-sampled"
                    var afterIssue = "not-sampled"
                    var lastUnsettled = "not-sampled"
                    var polls = 0
                    scenario.onActivity {
                        beforeSeed = seedSnapshot("before-seed")
                        manager.scrollToPositionWithOffset(12, -home.context.readerDp(18))
                        afterIssue = seedSnapshot("after-seed-issued")
                    }
                    awaitView(scenario, timeoutMessage = {
                        "Native home did not settle after the single Library seed; target=12 offset=-18dp polls=$polls; " +
                            "$beforeSeed; $afterIssue; $lastUnsettled"
                    }) {
                        polls++
                        val accepted = ready() && home.saveHomeState().getInt("libraryIndex") >= 10
                        if (!accepted) lastUnsettled = seedSnapshot("last-unsettled")
                        accepted
                    }
                } else {
                    scenario.onActivity { manager.scrollToPositionWithOffset(12, -home.context.readerDp(18)) }
                    awaitView(scenario) { ready() && home.saveHomeState().getInt("libraryIndex") >= 10 }
                }
                lateinit var expected: LibraryEntry.Document
                var oldOffset = 0
                lateinit var before: Map<Long, android.graphics.Rect>
                scenario.onActivity { activity ->
                    assertLargeFontGeometry(activity)
                    before = visibleBounds()
                    assertEquals(columns, manager.spanCount)
                    assertEquals(columns, before.values.map { it.left }.distinct().size)
                    assertTrue(before.values.map { it.height() }.distinct().size > 1)
                    val saved = home.saveHomeState()
                    val position = saved.getInt("libraryIndex")
                    expected = browse.entries[position] as LibraryEntry.Document
                    oldOffset = saved.getInt("libraryOffset")
                    assertTrue(oldOffset > 0)
                    if (doubleFont) {
                        assertEquals(expected.key, library.committedItems[position].key)
                        assertEquals(-oldOffset, returnedRowTop(expected.key))
                    }
                    val editor = requireNotNull(home.editText())
                    editor.showSoftInputOnFocus = false
                    assertTrue(editor.requestFocusFromTouch())
                    // Whitespace does not replace the normalized blank query or its viewport.
                    val queryCount = queries.size
                    editor.setText(" ")
                    assertEquals(queryCount, queries.size)
                    if (doubleFont) {
                        retainedEditor = editor
                        retainedBuffer = editor.text
                        queryCountBeforeSearch = queries.size
                        assertEquals(0, returnCalls)
                    }
                    dispatchIme(true)
                }
                awaitView(scenario) { ready() && manager.spanCount == 1 && home.editText()?.isFocused == true }
                scenario.onActivity { activity ->
                    assertLargeFontGeometry(activity)
                    editQuery(" Sample")
                    assertEquals(" Sample", queries.last())
                    if (doubleFont) assertEquals(queryCountBeforeSearch + 1, queries.size)
                    home.render(browse.copy(entries = listOf(LibraryEntry.Document(documents[0], "search:document:0"))))
                }
                awaitView(scenario) { ready() && library.committedItems.singleOrNull()?.key == "search:document:0" }
                scenario.onActivity { activity ->
                    assertLargeFontGeometry(activity)
                    editQuery("")
                    if (doubleFont) {
                        assertEquals(1, returnCalls)
                        assertEquals(queryCountBeforeSearch + 1, queries.size)
                    }
                    requireNotNull(returned).also {
                        assertEquals(expected.value.id, it.target.documentId)
                        assertEquals(requireNotNull(expected.browseRow).sourcePosition, it.target.sourcePosition)
                        assertEquals(200, it.target.initialKey)
                        assertEquals(96, it.target.loadSize)
                        it.locate(true)
                        home.render(browse.copy(entries = window("return", it.target.initialKey, it.target.loadSize, it)))
                    }
                }
                val restoredKey = "return:document:${expected.value.id}"
                // Failure-only cached observations shared by the two existing return waits.
                fun diagnosticField(value: Any?, name: String, type: Class<*>? = null): Any? =
                    value?.let { (type ?: it.javaClass).getDeclaredField(name).apply { isAccessible = true }.get(it) }
                fun libraryReturnSnapshot(label: String): String = try {
                    val saved = home.saveHomeState()
                    val scroll = diagnosticField(home, "libraryState") as NativeLibraryScrollState
                    val anchor = diagnosticField(home, "libraryBrowseAnchor")
                    val anchorRequest = diagnosticField(anchor, "request") as? LibraryBrowseReturn
                    val pending = diagnosticField(scroll, "pendingPosition", NativeHomeScrollState::class.java)
                    val rendered = diagnosticField(home, "state") as NativeReaderHomeState
                    val position = library.committedItems.indexOfFirst { it.key == restoredKey }
                    val row = if (position < 0) null else manager.findViewByPosition(position)
                    val entry = rendered.entries.filterIsInstance<LibraryEntry.Document>()
                        .firstOrNull { it.value.id == expected.value.id }
                    val firstEntry = rendered.entries.firstOrNull() as? LibraryEntry.Document
                    val focus = home.rootView.findFocus()
                    val editor = home.editText()
                    val currentBounds = visibleBounds()
                    val children = (0 until minOf(library.childCount, 16)).map { index ->
                        val child = library.getChildAt(index)
                        val at = library.getChildAdapterPosition(child)
                        "$at:${library.committedItems.getOrNull(at)?.key}:" +
                            "[${child.left},${child.top},${child.right},${child.bottom}]:focused=${child.hasFocus()}"
                    }
                    "$label windowFocus=${home.hasWindowFocus()} shown=${library.isShown} input=${library.isPointerInputAdmitted} " +
                        "adapterPending=${library.hasPendingAdapterUpdates()} homeLayout=${home.isLayoutRequested} " +
                        "listLayout=${library.isLayoutRequested} computing=${library.isComputingLayout} " +
                        "pointer=${library.isPointerSequenceActive} scrollState=${library.scrollState} " +
                        "spans=${manager.spanCount} pendingColumns=${library.hasPendingCompactLibraryColumns} " +
                        "key=$restoredKey position=$position rowTop=${returnedRowTop(restoredKey)} rowShown=${row?.isShown} " +
                        "saved=${saved.getInt("libraryIndex")}/${saved.getInt("libraryOffset")} " +
                        "firstBySpan=${manager.findFirstVisibleItemPositions(null).contentToString()} " +
                        "publication=${scroll.changes.value} published=${scroll.firstVisibleItemIndex}/${scroll.firstVisibleItemScrollOffset} " +
                        "publishedFirst=${scroll.layoutInfo.visibleItemsInfo.firstOrNull()?.let { "${it.index}:${it.key}:${it.topOffset}" }} " +
                        "scrollOwnerMatches=${diagnosticField(scroll, "owner", NativeHomeScrollState::class.java) === library} " +
                        "scheduled=${diagnosticField(scroll, "scheduled", NativeHomeScrollState::class.java)} " +
                        "pending=${pending != null}:${diagnosticField(pending, "index")}/${diagnosticField(pending, "offset")}:" +
                        "automatic=${diagnosticField(pending, "admit") != null} " +
                        "anchor=${anchor != null}:compact=${diagnosticField(anchor, "compact")}:" +
                        "applied=${diagnosticField(anchor, "appliedCompact")}:offset=${diagnosticField(anchor, "offset")}:" +
                        "width=${diagnosticField(anchor, "width")}:requestPresent=${anchorRequest != null}:" +
                        "requestMatches=${anchorRequest != null && anchorRequest === returned} " +
                        "returnedFound=${returned?.found} returnLive=${returned?.let { it.seeks(it.target.initialKey) }} " +
                        "targetEntry=${entry?.key}:${entry?.browseRow?.sourcePosition}:requestMatches=${entry?.browseRow?.request === returned} " +
                        "firstRequestMatches=${firstEntry?.browseRow?.request === returned} " +
                        "refresh=${rendered.refresh} items=${library.committedItems.size}/${rendered.entries.size} " +
                        "compact=${diagnosticField(home, "compactLibraryRows")} ime=${diagnosticField(home, "searchImeVisible")} " +
                        "reconcilePending=${diagnosticField(home, "reconciliationPending")} tabMotion=${diagnosticField(home, "tabMotion") != null} " +
                        "collectorActive=${(diagnosticField(home, "libraryViewportObservation") as? kotlinx.coroutines.Job)?.isActive} " +
                        "query=${saved.getString("query")} editorSame=${editor === retainedEditor} bufferSame=${editor?.text === retainedBuffer} " +
                        "editorFocused=${editor?.isFocused} focus=${focus?.javaClass?.simpleName}:${focus?.tag} " +
                        "home=${home.width}x${home.height} list=${library.width}x${library.height} " +
                        "padding=${library.paddingLeft},${library.paddingTop},${library.paddingRight},${library.paddingBottom} " +
                        "originalOffset=$oldOffset boundsRequired=${!insertBefore} boundsEqual=${currentBounds == before} " +
                        "visibleBounds=${currentBounds.size}:${currentBounds.entries.take(16)} " +
                        "expectedBounds=${before.size}:${before.entries.take(16)} " +
                        "font=${home.resources.configuration.fontScale}/${library.resources.configuration.fontScale} " +
                        "children=${library.childCount} sampledFirst16=$children"
                } catch (failure: Exception) {
                    "$label diagnosticError=${failure.javaClass.name}"
                }
                fun awaitLibraryReturn(stage: String, expectedSpans: Int, expectedTop: Int, condition: () -> Boolean) {
                    var firstUnsettledReturn = "not-sampled"
                    var lastUnsettledReturn = "not-sampled"
                    var returnPolls = 0
                    awaitView(scenario, timeoutMessage = {
                        "Native home did not settle at the $stage Library return; key=$restoredKey " +
                            "expectedSpans=$expectedSpans expectedTop=$expectedTop polls=$returnPolls; " +
                            "$firstUnsettledReturn; $lastUnsettledReturn"
                    }) {
                        returnPolls++
                        val accepted = condition()
                        if (!accepted) {
                            val sample = libraryReturnSnapshot("$stage-unsettled-$returnPolls")
                            if (firstUnsettledReturn == "not-sampled") firstUnsettledReturn = sample
                            lastUnsettledReturn = sample
                        }
                        accepted
                    }
                }
                if (doubleFont) {
                    awaitLibraryReturn("compact", 1, 0) {
                        ready() && manager.spanCount == 1 && returnedRowTop(restoredKey) == 0
                    }
                } else {
                    awaitView(scenario) { ready() && manager.spanCount == 1 && returnedRowTop(restoredKey) == 0 }
                }
                scenario.onActivity { activity ->
                    assertLargeFontGeometry(activity)
                    assertRetainedEditor()
                    assertTrue(requireNotNull(home.editText()).isFocused)
                    dispatchIme(false)
                }
                if (doubleFont) {
                    awaitLibraryReturn("grid", columns, -oldOffset) {
                        ready() && manager.spanCount == columns && returnedRowTop(restoredKey) == -oldOffset &&
                            (insertBefore || visibleBounds() == before)
                    }
                } else {
                    awaitView(scenario) {
                        ready() && manager.spanCount == columns && returnedRowTop(restoredKey) == -oldOffset &&
                            (insertBefore || visibleBounds() == before)
                    }
                }
                if (doubleFont) scenario.onActivity { activity ->
                    assertLargeFontGeometry(activity)
                    assertRetainedEditor()
                    assertEquals("", retainedEditor.text.toString())
                    assertEquals("", home.saveHomeState().getString("query"))
                    assertEquals(1, returnCalls)
                    assertEquals(before, visibleBounds())
                    assertEquals(-oldOffset, returnedRowTop(restoredKey))
                    assertEquals(2, manager.spanCount)
                    // Retaining a staggered-grid offset need not leave any whole card visible.
                    // Require a complete caption inside its visible click target; never repair the viewport.
                    val entry = before.entries.sortedBy { it.value.top }.firstOrNull { (id, _) ->
                        val position = library.committedItems.indexOfFirst { it.key == "return:document:$id" }
                        val row = if (position < 0) null else manager.findViewByPosition(position)
                        val caption = row?.findViewWithTag<TextView>("document-title")
                        val visibleRow = row?.let { nativeHomeBounds(it) }
                        val wholeCaption = caption?.let { nativeHomeBounds(it, clipped = false) }
                        row != null && row.isShown && caption != null && visibleRow != null && wholeCaption != null &&
                            wholeCaption == nativeHomeBounds(caption) && visibleRow.contains(wholeCaption)
                    }
                    val id = requireNotNull(entry) {
                        "No returned document has a complete visible caption inside its click target; " +
                            "rows=${before.size} " + before.entries.take(16).joinToString { (id, expectedBounds) ->
                                val position = library.committedItems.indexOfFirst { it.key == "return:document:$id" }
                                val row = if (position < 0) null else manager.findViewByPosition(position)
                                val caption = row?.findViewWithTag<TextView>("document-title")
                                "$id expected=$expectedBounds position=$position " +
                                    "row=${row?.let { nativeHomeBounds(it, clipped = false) }} visible=${row?.let { nativeHomeBounds(it) }} " +
                                    "caption=${caption?.let { nativeHomeBounds(it, clipped = false) }} visible=${caption?.let { nativeHomeBounds(it) }}"
                            }
                    }.key
                    val document = documents.single { it.id == id }
                    val position = library.committedItems.indexOfFirst { it.key == "return:document:$id" }
                    val row = requireNotNull(manager.findViewByPosition(position))
                    val title = requireNotNull(row.findViewWithTag<TextView>("document-title"))
                    assertEquals(document.title.substringBeforeLast('.'), title.text.toString())
                    val captionBounds = requireNotNull(nativeHomeBounds(title, clipped = false))
                    assertEquals(captionBounds, requireNotNull(nativeHomeBounds(title)))
                    assertTrue(requireNotNull(nativeHomeBounds(row)).contains(captionBounds))
                    val layout = requireNotNull(title.layout)
                    assertTrue(layout.lineCount > 0)
                    assertEquals(0, layout.getEllipsisCount(layout.lineCount - 1))
                    assertEquals(title.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
                    val node = row.createAccessibilityNodeInfo()
                    try {
                        val format = if (document.mimeType == "text/markdown") "Markdown document" else "Presentation"
                        assertEquals("${document.title}, $format", node.contentDescription?.toString())
                        assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
                        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                        val accessibleBounds = android.graphics.Rect().also(node::getBoundsInScreen)
                        val captionOrigin = IntArray(2).also(title::getLocationOnScreen)
                        assertTrue("Accessible click target must contain the entire visible caption",
                            accessibleBounds.contains(captionOrigin[0], captionOrigin[1],
                                captionOrigin[0] + title.width, captionOrigin[1] + title.height))
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                    assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(listOf(document), opened)
                }
                if (insertBefore) scenario.onActivity {
                    assertEquals("return:document:199", library.committedItems.first().key)
                }
            } finally {
                scenario.onActivity { owner?.release() }
            }
        }
        if (doubleFont) InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals("Closing the local font fixture must leave application configuration unchanged",
                applicationConfiguration, application!!.resources.configuration)
        }
    }

    @Test fun homePaintDiagnosticSeparatesFreshCachedAndActualDrawableWithoutRebinding() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.launch(width = 0)
            launchReaderTestActivity().use { scenario ->
                scenario.onActivity { activity ->
                    val route = NativeReaderHomeRoute(activity, activity, fixture.reader, null,
                        onOpen = {}, onInternalOpen = {}, onSettings = {}, onAbout = {}, onAccess = {})
                    try {
                        activity.setContentView(route.view)
                        route.bind(true)
                        val fresh = NativeReaderTheme.palette(activity, fixture.reader.appAppearance)
                        val cached = fresh.copy(surface = Color.MAGENTA, paper = false)
                        route.applyPagePalette(cached)
                        val actual = android.graphics.drawable.ColorDrawable(Color.GREEN).apply {
                            alpha = 173
                            colorFilter = android.graphics.PorterDuffColorFilter(Color.BLUE, android.graphics.PorterDuff.Mode.SRC_ATOP)
                        }
                        route.view.background = actual
                        route.view.backgroundTintList = android.content.res.ColorStateList(
                            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                            intArrayOf(Color.CYAN, Color.YELLOW))
                        route.view.isPressed = true
                        route.view.alpha = 0.75f
                        val appearanceBefore = fixture.reader.appAppearance
                        repeat(2) {
                            val report = requireNotNull(route.homePaintDiagnostic())
                            assertFalse(report.getBoolean("frameJoined"))
                            assertEquals(activity.resources.configuration.uiMode, report.getInt("platformUiMode"))
                            assertTrue(report.getLong("observationUptimeMillis") > 0L)
                            assertTrue(report.getBoolean("active"))
                            assertEquals(fresh.surface, report.getJSONObject("freshResolvedPalette").getInt("surfaceArgb"))
                            assertEquals(Color.MAGENTA, report.getJSONObject("cachedPaletteAtLastAssignment").getInt("surfaceArgb"))
                            val views = report.getJSONArray("ownedViews")
                            assertEquals(5, views.length())
                            val home = views.getJSONObject(0)
                            assertEquals("home", home.getString("role"))
                            assertEquals(actual.color, home.getInt("directColorDrawableArgb"))
                            assertEquals(173, home.getInt("backgroundAlpha"))
                            assertEquals(actual.colorFilter!!.javaClass.name, home.getString("colorFilterClass"))
                            assertEquals(0.75, home.getDouble("alpha"), 0.0)
                            assertTrue(home.getBoolean("pressed"))
                            assertEquals(Color.CYAN, home.getInt("backgroundTintArgb"))
                            if (Build.VERSION.SDK_INT >= 29)
                                assertEquals(route.view.isForceDarkAllowed, home.getBoolean("forceDarkAllowed"))
                            else assertTrue(home.isNull("forceDarkAllowed"))
                            assertSame(actual, route.view.background)
                            assertEquals(appearanceBefore, fixture.reader.appAppearance)
                        }
                        route.bind(false)
                        assertFalse(requireNotNull(route.homePaintDiagnostic()).getBoolean("active"))
                    } finally { route.dispose() }
                }
            }
        }
    }

    @Test fun nativeRouteBindsRetainedHistoryAndRestoresLibraryQuery() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            repeat(3) { fixture.retained("Native route retained document $it") }
            fixture.launch(width = 0)
            fixture.await { !it.recentLoading && it.recentDocuments.size >= 3 }
            launchReaderTestActivity().use { scenario ->
                var opens = 0
                lateinit var route: NativeReaderHomeRoute
                scenario.onActivity { activity ->
                    route = NativeReaderHomeRoute(activity, activity, fixture.reader, null,
                        onOpen = { opens++ }, onInternalOpen = {}, onSettings = {}, onAbout = {}, onAccess = {})
                    route.bind(true)
                    activity.setContentView(route.view)
                }
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    scenario.onActivity { activity ->
                        ready = (activity.nativeHomeCollection(false)?.adapter?.itemCount ?: 0) >= 3
                    }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue("The route must bind the model's retained history", ready)
                scenario.onActivity {
                    assertTrue(requireNotNull(route.view.button("Library")).performClick())
                }
                awaitView(scenario) { route.view.button("Open")?.isEnabled == true && route.view.editText()?.isEnabled == true }
                scenario.onActivity {
                    requireNotNull(route.view.editText()).setText("route query")
                    val saved = Bundle()
                    route.saveState(saved)
                    route.bind(false)
                    requireNotNull(route.view.button("Open")).performClick()
                    assertEquals("An inactive route must not open a document", 0, opens)
                    route.bind(true)
                    route.restoreState(saved)
                    assertTrue(requireNotNull(route.view.button("Library")).isSelected)
                    assertEquals("route query", requireNotNull(route.view.editText()).text.toString())
                    assertTrue(requireNotNull(route.view.button("Open")).performClick())
                    assertEquals(1, opens)
                    route.dispose()
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun nativeRouteReusesEqualLibraryRefreshAndPublishesChangedRows() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val first = LibraryFile("content://catalog/first", "First.md", "text/markdown", 12, 50)
            val second = LibraryFile("content://catalog/second", "Second.md", "text/markdown", 12, 50)
            LibraryCatalog(fixture.context).use { catalog ->
                assertEquals(2, catalog.discoverBatch(listOf(first, second)).size)
                fixture.launch(width = 0, onCreate = { it.setAppVisible(false) })
                fixture.await { it.librarySettingsLoaded.value }
                launchReaderTestActivity().use { scenario ->
                    lateinit var route: NativeReaderHomeRoute
                    lateinit var pager: AsyncPagingDataDiffer<LibraryEntry>
                    val rowsField = NativeReaderHomeRoute::class.java.getDeclaredField("libraryRows").apply { isAccessible = true }
                    var pageUpdates = 0
                    val onPagesUpdated: () -> Unit = { pageUpdates++ }
                    fun visibleTitles() = (route.view as NativeReaderHome).nativeHomeSection(1).committedItems
                        .filter { it.kind == NativeHomeKind.COVER }.map { it.title }
                    fun refresh(expected: List<String>) {
                        var previousUpdates = 0
                        scenario.onActivity { previousUpdates = pageUpdates; pager.refresh() }
                        awaitView(scenario) { pageUpdates > previousUpdates && visibleTitles() == expected }
                        scenario.onActivity { route.bind(true) }
                    }
                    scenario.onActivity { activity ->
                        route = NativeReaderHomeRoute(activity, activity, fixture.reader, null,
                            onOpen = {}, onInternalOpen = {}, onSettings = {}, onAbout = {}, onAccess = {})
                        pager = NativeReaderHomeRoute::class.java.getDeclaredField("differ").apply { isAccessible = true }
                            .get(route) as AsyncPagingDataDiffer<LibraryEntry>
                        pager.addOnPagesUpdatedListener(onPagesUpdated)
                        route.bind(true)
                        route.restoreState(Bundle().apply { putBundle("home", Bundle().apply { putInt("tab", 1) }) })
                        activity.setContentView(route.view)
                    }
                    try {
                        val original = listOf(first.title, second.title)
                        awaitView(scenario) { pageUpdates > 0 && visibleTitles() == original }
                        lateinit var originalRows: Any
                        scenario.onActivity { originalRows = requireNotNull(rowsField.get(route)) }
                        refresh(original)
                        scenario.onActivity {
                            assertSame("An equal presentation keeps the bound Library snapshot", originalRows, rowsField.get(route))
                        }
                        val renamed = first.copy(title = "Third.md")
                        assertNotNull(catalog.discover(renamed))
                        refresh(listOf(second.title, renamed.title))
                        scenario.onActivity { assertNotSame(originalRows, rowsField.get(route)) }
                        assertTrue(catalog.removeLocation(first.uri))
                        assertTrue(catalog.removeLocation(second.uri))
                        refresh(emptyList())
                        assertNotNull(catalog.discover(first))
                        refresh(listOf(first.title))
                    } finally {
                        scenario.onActivity { pager.removeOnPagesUpdatedListener(onPagesUpdated); route.dispose() }
                    }
                }
            }
        }
    }

    @Test fun nativeAppDefersExternalHomeAndRetainsScrolledHomeAcrossReader() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            repeat(18) { fixture.retained("Native app retained document $it") }
            val source = File(fixture.context.root, "Native home transition.pdf")
            writeReaderPdf(source, pages = 2)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { it.info != null && !it.loading && it.readerVisible && !it.recentLoading && it.recentDocuments.size >= 18 }
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                var external = true
                scenario.onActivity { activity ->
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = { external = false }, onFullscreen = {}, externalDocument = { external }, savedState = null,
                        onExternalBack = { error("Explicit Home and internal reader Back must not finish the Activity") })
                    activity.setContentView(app.view)
                    app.start()
                    assertNull("External reader must defer the hidden home collection",
                        activity.nativeHomeCollection(false, visibleOnly = false))
                    assertTrue(requireNotNull(app.view.button("Home")).performClick())
                    assertFalse("Explicit Home retires external origin", external)
                }
                val deadline = SystemClock.uptimeMillis() + 10_000
                fun await(message: String, predicate: () -> Boolean) {
                    var ready = false
                    while (!ready && SystemClock.uptimeMillis() < deadline) {
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        scenario.onActivity { ready = predicate() }
                        if (!ready) SystemClock.sleep(16)
                    }
                    assertTrue(message, ready)
                }
                lateinit var home: NativeHomeCollectionView
                await("Retained home must populate") {
                    val collection = (app.view.context as app.smallthingz.alldoc.ReaderTestActivity).nativeHomeCollection(false)
                    if (collection != null && (collection.adapter?.itemCount ?: 0) >= 18 && collection.canScrollVertically(1)) {
                        home = collection
                        true
                    } else false
                }
                scenario.onActivity { home.scrollBy(0, 700) }
                await("The collection must actually scroll") { nativeHomeScrollPosition(home) > 0 && !home.isLayoutRequested }
                var first = 0
                var offset = 0
                scenario.onActivity {
                    val manager = home.layoutManager as LinearLayoutManager
                    first = manager.findFirstVisibleItemPosition()
                    offset = requireNotNull(manager.findViewByPosition(first)).top - home.paddingTop
                    assertTrue(fixture.reader.showReader(true))
                }
                await("Reader route must cover the retained home") { fixture.reader.readerVisible && !home.isShown }
                scenario.onActivity { assertTrue(app.back()) }
                await("Home route must return") { !fixture.reader.readerVisible && home.isShown && !home.isLayoutRequested }
                scenario.onActivity { activity ->
                    assertSame(home, activity.nativeHomeCollection(false))
                    val manager = home.layoutManager as LinearLayoutManager
                    assertEquals(first, manager.findFirstVisibleItemPosition())
                    assertEquals(offset, requireNotNull(manager.findViewByPosition(first)).top - home.paddingTop)
                    app.dispose()
                }
            }
        }
    }

    @Test fun externalRootBackKeepsTheReaderUntilItsCurrentActivityAcceptsExit() {
        ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "External root.pdf")
            writeReaderPdf(source, pages = 2)
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { it.info != null && !it.loading && it.readerVisible }
            launchReaderTestActivity().use { scenario ->
                lateinit var app: NativeReaderApp
                var external = true
                var acceptExit = false
                var exitRequests = 0
                var acceptedExits = 0
                var cancelledExit = false
                fun mount(activity: ReaderTestActivity, saved: Bundle? = null) {
                    app = NativeReaderApp(activity, fixture.reader, null, onOpen = {}, onExport = { _, _ -> },
                        onShare = {}, onChooseStorage = {}, onPrint = {}, onLibraryAccess = {},
                        onInternalOpen = { external = false }, onFullscreen = {}, externalDocument = { external },
                        savedState = saved, onExternalBack = { identity ->
                            assertEquals(fixture.reader.documentId, identity)
                            if (cancelledExit) {
                                assertTrue(fixture.reader.openingCancelled)
                                assertFalse(fixture.reader.loading)
                                assertFalse(fixture.reader.readerVisible)
                            } else assertTrue(fixture.reader.readerVisible)
                            exitRequests++
                            if (acceptExit) acceptedExits++
                            acceptExit
                        })
                    activity.setContentView(app.view)
                    app.start()
                }
                fun assertRoot() {
                    val snapshot = Bundle().also(app::saveState)
                    assertEquals(listOf("home", "reader"), snapshot.getStringArrayList("nativeReaderRoutes"))
                    assertTrue(fixture.reader.readerVisible)
                }
                try {
                    scenario.onActivity { activity -> mount(activity) }
                    awaitView(scenario) { app.view.button("Home")?.isEnabled == true }
                    scenario.onActivity { activity ->
                        app.followBack(.5f)
                        app.cancelBack()
                        assertRoot()
                        assertEquals(0, exitRequests)
                        assertNull("Predictive external Back must not expose Home",
                            activity.nativeHomeCollection(false, visibleOnly = false))
                        (app.view as NativeReaderHost).showPanel("details")
                        assertTrue(app.back())
                        assertEquals("The panel consumes Back before external exit", 0, exitRequests)
                    }
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
                    scenario.onActivity {
                        assertTrue(app.back())
                        assertRoot()
                        assertEquals(0, exitRequests)
                    }
                    scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                    awaitView(scenario) { app.view.button("Home")?.isEnabled == true }
                    scenario.onActivity {
                        fixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(Uri.parse("content://fixture.invalid/first"), "application/pdf"))
                        val first = requireNotNull(fixture.reader.pendingExternalOpen.value)
                        fixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(Uri.parse("content://fixture.invalid/latest"), "application/pdf"))
                        val latest = requireNotNull(fixture.reader.pendingExternalOpen.value)
                        assertTrue(app.back())
                        assertRoot()
                        assertEquals(0, exitRequests)
                        assertFalse(fixture.reader.consumeExternalOpen(first))
                        assertTrue(fixture.reader.consumeExternalOpen(latest))
                        assertTrue(app.back())
                        assertEquals("A refused callback does not pop to Home", 1, exitRequests)
                        assertEquals(0, acceptedExits)
                        assertRoot()
                    }
                    val saved = Bundle()
                    scenario.onActivity {
                        app.saveState(saved)
                        saved.putBoolean("externalDocument", external)
                        app.dispose()
                        assertTrue(app.back())
                        assertEquals(1, exitRequests)
                    }
                    scenario.recreate()
                    scenario.onActivity { activity ->
                        external = saved.getBoolean("externalDocument")
                        mount(activity, saved)
                    }
                    awaitView(scenario) { app.view.button("Home")?.isEnabled == true }
                    scenario.onActivity {
                        assertRoot()
                        acceptExit = true
                        app.followBack(.5f)
                        assertTrue(app.back())
                        assertEquals(2, exitRequests)
                        assertEquals(1, acceptedExits)
                        assertTrue(app.back())
                        assertEquals("Repeated Back cannot deliver another finish", 1, acceptedExits)
                        assertRoot()
                    }
                    scenario.onActivity { activity ->
                        app.dispose()
                        // Real open sets loading synchronously; no worker can deliver on Main in this block.
                        fixture.reader.open(Uri.fromFile(source))
                        val opening = fixture.reader.documentId
                        assertTrue(fixture.reader.loading)
                        mount(activity)
                        fixture.reader.queueExternalOpen(android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(Uri.parse("content://fixture.invalid/newer-loading"), "application/pdf"))
                        val pending = requireNotNull(fixture.reader.pendingExternalOpen.value)
                        assertTrue(app.back())
                        assertTrue("A pending replacement keeps its current loading owner", fixture.reader.loading)
                        assertEquals(1, acceptedExits)
                        assertTrue(fixture.reader.consumeExternalOpen(pending))
                        cancelledExit = true
                        assertTrue(app.back())
                        assertEquals(opening + 1L, fixture.reader.documentId)
                        assertTrue(fixture.reader.openingCancelled)
                        assertFalse(fixture.reader.readerVisible)
                        assertEquals(2, acceptedExits)
                        assertTrue(app.back())
                        assertEquals(2, acceptedExits)
                    }
                } finally { scenario.onActivity { app.dispose() } }
            }
        }
    }

    private fun assertTabs(home: NativeReaderHome, selectedLabel: String, enabled: Boolean) {
        for (label in listOf("Recents", "Library", "Folders")) {
            val selected = label == selectedLabel
            val tab = requireNotNull(home.button(label))
            assertEquals("$label selected state", selected, tab.isSelected)
            assertEquals("$label enabled state", enabled, tab.isEnabled)
            assertTrue("$label retains its click target", tab.isClickable)
            if (enabled) assertTrue("$label remains keyboard focusable", tab.isFocusable)
            val minimum = 48f * tab.resources.displayMetrics.density
            assertTrue("$label touch target is at least 48dp", tab.width + 1f >= minimum && tab.height + 1f >= minimum)
            val node = tab.createAccessibilityNodeInfo()
            try {
                assertEquals(label, node.contentDescription?.toString())
                assertEquals(selected, node.isSelected)
                assertEquals(enabled, node.isEnabled)
                if (enabled) assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    assertEquals(if (selected) "Selected" else "Not selected", node.stateDescription?.toString())
            } finally { @Suppress("DEPRECATION") node.recycle() }
        }
    }

    private fun awaitView(scenario: ActivityScenario<ReaderTestActivity>,
        timeoutMessage: () -> String = { "Native home did not settle" }, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var ready = false
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { ready = condition() }
            if (!ready) SystemClock.sleep(16)
        }
        if (!ready) fail(timeoutMessage())
    }

    private fun assertCompleteLabel(button: NativeMaterialButtonView, expected: String) {
        val label = button.label
        assertEquals(expected, label.getText())
        val text = requireNotNull(label.currentParagraph)
        assertTrue(text.lineCount > 0)
        assertEquals(expected.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
        assertTrue((0 until text.lineCount).none(text::isLineEllipsized))
        assertTrue((0 until text.lineCount).all { text.getLineLeft(it) >= 0f && text.getLineRight(it) <= label.width + 1f })
        assertTrue(text.height <= label.height + 1f)
        assertEquals(nativeHomeBounds(label, clipped = false), nativeHomeBounds(label))
    }

    private fun assertPaintedIcon(button: NativeMaterialButtonView) {
        val bitmap = android.graphics.Bitmap.createBitmap(button.width, button.height, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            button.draw(android.graphics.Canvas(bitmap))
            val pixels = HashSet<Int>()
            for (y in bitmap.height / 3 until bitmap.height * 2 / 3) {
                for (x in bitmap.width / 3 until bitmap.width * 2 / 3) pixels.add(bitmap.getPixel(x, y))
            }
            assertTrue("The center of ${button.contentDescription} contains its painted icon", pixels.size > 1)
        } finally { bitmap.recycle() }
    }

    private fun View.editText(): EditText? {
        if (this is EditText) return this
        if (this is ViewGroup) for (index in 0 until childCount) {
            getChildAt(index).editText()?.let { return it }
        }
        return null
    }

    private fun View.button(label: String): View? = nativeTestViews(this).singleOrNull { view ->
        view !is EditText && view.isClickable && (view.contentDescription?.toString() == label ||
            view is NativeMaterialButtonView && view.label.getText() == label ||
            view is TextView && view.text.toString() == label)
    }
}
