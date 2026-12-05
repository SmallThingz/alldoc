package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.view.MotionEvent
import smallthingz.ui.controls.ControlStyle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.Transformation
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.EditText
import android.widget.TextView
import android.widget.ScrollView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.doAfterTextChanged
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.fonts.DocumentFontDocumentState
import app.smallthingz.alldoc.fonts.DocumentFontMatch
import app.smallthingz.alldoc.fonts.DocumentFontMissingFace
import app.smallthingz.alldoc.fonts.DocumentFontReportStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.activity.ComponentDialog
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeGrainPreset
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeSegmentedChoice
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.components.NativeText
import smallthingz.ui.components.NativeThemeMode
import smallthingz.ui.components.NativeThemeSelector
import smallthingz.ui.components.NativeUiAppearance
import smallthingz.ui.unit.Density
import smallthingz.ui.animation.ColorTransition
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange

@RunWith(AndroidJUnit4::class)
class NativeDocumentChromeTest {
    private val palette = NativeReaderPalette(false, -1, -1, -1, -16777216, -16777216, -16777216)
    private fun state(id: Long = 1) = NativeDocumentChromeState(
        identity = id, active = true, title = "Document", loading = false, hasDocument = true,
        searching = false, query = "", searchCount = "", searchCanStep = false,
        searchUnavailable = false, searchTextFallback = false, searchRetry = false,
        canSearch = true, canShare = true, canExport = true, canContents = true,
        canNotes = true, notesVisible = false, textMode = false, horizontal = false,
        textAvailable = true, presentationAvailable = true, continuous = false,
        page = 0, pageCount = 3, sheets = emptyList(), selectedSheet = 0,
        working = null, palette = palette,
    )
    private fun callbacks(allowed: (Long) -> Boolean, export: (Long) -> Unit) = NativeDocumentChromeCallbacks(
        allowed = allowed, home = {}, info = {}, share = {}, export = export, cancelWork = {},
        openSearch = {}, query = { _, _ -> }, step = { _, _ -> }, closeSearch = {}, searchFallback = {},
        contents = {}, notes = {}, appearance = {}, pageView = { _, _ -> }, textView = {},
        jump = { _, _ -> }, sheet = { _, _ -> },
    )

    @Test fun chromeFadeEvidenceRequiresADrawAndSurvivesRetirementWithoutAdvancing() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var outcome: Result<Unit>? = null
        instrumentation.runOnMainSync {
            outcome = runCatching {
                val bar = View(instrumentation.targetContext)
                val fade = ReaderChromeFadeAnimation(1f, false) { 1f }
                val retiring = ReaderChromeVisibilityTransition(false, fade)
                bar.startAnimation(fade)
                assertNull(fade.lastDraw)
                assertFalse(retiring.matchesFadeEndpoint(bar.animation))

                val transform = Transformation()
                assertTrue(fade.getTransformation(100L, transform))
                assertEquals(1f, transform.alpha, 0f)
                assertTrue(fade.getTransformation(180L, transform))
                val intermediate = checkNotNull(fade.lastDraw)
                assertTrue(intermediate.running)
                assertTrue(intermediate.alpha > 0f && intermediate.alpha < 1f)

                bar.clearAnimation()
                assertNull(bar.animation)
                repeat(3) {
                    assertFalse(retiring.matchesFadeEndpoint(bar.animation))
                    assertEquals(intermediate, fade.lastDraw)
                }
                assertEquals("Retarget computes continuity alpha", 0f, fade.alphaForRetarget(300L), 0f)
                assertEquals("Off-draw advancement cannot report drawn completion", intermediate, fade.lastDraw)
                assertFalse(retiring.matchesFadeEndpoint(bar.animation))

                val hide = ReaderChromeFadeAnimation(1f, false) { 1f }
                bar.startAnimation(hide)
                assertTrue(hide.getTransformation(400L, transform))
                assertFalse(hide.getTransformation(600L, transform))
                bar.clearAnimation()
                assertTrue(ReaderChromeVisibilityTransition(false, hide).matchesFadeEndpoint(bar.animation))
                assertTrue(ReaderChromeVisibilityTransition(false, null).matchesFadeEndpoint(bar.animation))

                val shown = ReaderChromeFadeAnimation(0f, true) { 1f }
                assertTrue(shown.getTransformation(700L, transform))
                assertFalse(shown.getTransformation(900L, transform))
                assertEquals(1f, transform.alpha, 0f)
                assertEquals(ReaderChromeFadeAnimation.DrawFrame(900L, 1f, false), shown.lastDraw)
                assertTrue(ReaderChromeVisibilityTransition(true, shown).matchesFadeEndpoint(bar.animation))
            }
        }
        checkNotNull(outcome).getOrThrow()
    }

    @Test fun worksheetExposureUsesTheDeliveredChromeFrameAcrossReversalAndZeroScale() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity {
                val out = Transformation()
                val hide = ReaderChromeFadeAnimation(1f, false) { 1f }
                hide.alphaForRetarget(100L)
                val mid = hide.alphaForRetarget(165L)
                assertTrue(mid > 0f && mid < 1f)
                assertNull("Projection samples are not delivered draws", hide.lastDraw)
                assertTrue(hide.getTransformation(165L, out))
                assertEquals(mid, out.alpha, 0f)
                val show = ReaderChromeFadeAnimation(mid, true) { 1f }
                assertEquals(mid, show.alphaForRetarget(165L), 0f)
                assertTrue(show.getTransformation(165L, out))
                assertEquals(mid, out.alpha, 0f)
                assertTrue(show.alphaForRetarget(210L) > mid)
                assertFalse(show.getTransformation(500L, out))
                assertEquals(1f, out.alpha, 0f)
                for (visible in listOf(false, true)) {
                    val immediate = ReaderChromeFadeAnimation(if (visible) 0f else 1f, visible) { 0f }
                    val endpoint = if (visible) 1f else 0f
                    assertEquals(endpoint, immediate.alphaForRetarget(550L), 0f)
                    assertFalse(immediate.getTransformation(550L, out))
                    assertEquals(endpoint, out.alpha, 0f)
                }
            }
        }
    }

    @Test fun graphicZoomUsesReadingViewSheetAndDispatchesOnlyAfterOwnedDismissal() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            val actions = mutableListOf<Pair<Long, Boolean>>()
            val graphic = state().copy(canZoomPage = true)
            scenario.onActivity { activity ->
                chrome = NativeDocumentChrome(activity, callbacks({ true }, {}).copy(zoomPage = { id, inward ->
                    assertNull("Zoom dispatch follows sheet dismissal", chrome.currentDialog)
                    actions += id to inward
                }))
                activity.setContentView(chrome)
                chrome.bind(graphic)
            }
            try {
                for ((button, inward) in listOf("Zoom in" to true, "Zoom out" to false)) {
                    scenario.onActivity {
                        assertNull(find(chrome, "Reading view"))
                        assertTrue(requireNotNull(find(chrome, "View and zoom")).performClick())
                    }
                    awaitUi("graphic view and zoom sheet") { sheetReady(chrome) }
                    scenario.onActivity {
                        val sheet = requireNotNull(chrome.currentDialog)
                        assertEquals("View and zoom", modalContent(chrome, sheet).accessibilityPaneTitle?.toString())
                        val choices = descendants(modalContent(chrome, sheet)).filterIsInstance<NativeSegmentedChoice>().single()
                        for (mode in 0..2) assertNotNull(choices.choiceView(mode.toString()))
                        assertTrue(requireNotNull(find(modalContent(chrome, sheet), button)).performClick())
                    }
                    awaitUi("owned zoom dispatch") { chrome.currentDialog == null && actions.lastOrNull() == (graphic.identity to inward) }
                }
                scenario.onActivity { assertTrue(requireNotNull(find(chrome, "View and zoom")).performClick()) }
                awaitUi("second graphic view and zoom sheet") { sheetReady(chrome) }
                scenario.onActivity {
                    val sheet = requireNotNull(chrome.currentDialog)
                    assertTrue(requireNotNull(find(modalContent(chrome, sheet), "Zoom in")).performClick())
                    chrome.bind(state(2).copy(textMode = true))
                }
                awaitUi("stale graphic sheet dismissed") { chrome.currentDialog == null }
                scenario.onActivity {
                    assertEquals(listOf(graphic.identity to true, graphic.identity to false), actions)
                    assertNotNull(find(chrome, "Reading view"))
                    assertNull(find(chrome, "View and zoom"))
                }
            } finally { scenario.onActivity { chrome.dispose() } }
        }
    }

    private fun find(root: View, label: String): View? {
        if (root.contentDescription == label || (label == "File info" && root is TextView &&
            root.contentDescription?.toString() == "${root.text}, File info")) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i), label)?.let { return it }
        return null
    }

    private fun dockContaining(chrome: NativeDocumentChrome, control: View): View {
        var ancestor = control
        while (ancestor.parent !== chrome) {
            ancestor = ancestor.parent as? View ?: error("Control is outside the reading chrome")
        }
        return ancestor
    }

    private fun descendants(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(descendants(root.getChildAt(index)))
    }

    private fun awaitUi(label: String, condition: () -> Boolean) {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val supplied = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("alldocDeadlineElapsedMs")?.let { requireNotNull(it.toLongOrNull()) }
        val end = minOf(SystemClock.elapsedRealtime() + 5_000L, supplied ?: Long.MAX_VALUE)
        while (true) {
            assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < end)
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            assertTrue("Timed out waiting for $label", SystemClock.elapsedRealtime() < end)
            if (ready) return
            SystemClock.sleep(20)
        }
    }

    private fun modalContent(chrome: NativeDocumentChrome, dialog: ComponentDialog): ViewGroup =
        if (dialog is NativeActionSheet) dialog.contentView as ViewGroup else {
            assertSame(dialog, chrome.currentDialog)
            requireNotNull(chrome.currentDialogContent)
        }

    private fun themeChoices(selector: NativeThemeSelector): NativeSegmentedChoice =
        descendants(selector).filterIsInstance<NativeSegmentedChoice>().single()

    private fun sheetReady(chrome: NativeDocumentChrome) = (chrome.currentDialog as? NativeActionSheet)?.let { sheet ->
        val root = sheet.contentView
        val visible = Rect()
        sheet.isShowing && sheet.hasCurrentWindowFocus && root.isShown && root.height > 0 && !root.isLayoutRequested &&
            root.getGlobalVisibleRect(visible) && visible.height() == root.height
    } == true

    private fun dp(view: View, value: Int) = (view.resources.displayMetrics.density * value + .5f).toInt()

    @Test fun compactFontDisclosureReportsCurrentMatchAndKeepsReaderGuards() {
        launchReaderTestActivity().use { scenario ->
            lateinit var windowRoot: View
            scenario.onActivity { windowRoot = it.window.decorView }
            awaitUi("font disclosure test window") { windowRoot.isAttachedToWindow && windowRoot.hasWindowFocus() &&
                windowRoot.width > 0 && windowRoot.height > 0 }
            scenario.onActivity { activity ->
                val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                val context = object : ContextWrapper(activity) { override fun getResources(): Resources = configured.resources }
                val fullTitle = "Owned document with a complete accessible title"
                var current = state().copy(title = fullTitle)
                var allowed = true
                val actions = mutableListOf<Pair<Long, String>>()
                val chrome = NativeDocumentChrome(context, callbacks({ allowed && it == current.identity }, {}).copy(
                    fonts = { identity, snapshot -> actions.add(identity to snapshot) }))
                val host = FrameLayout(context).apply { addView(chrome, FrameLayout.LayoutParams(-1, -1)) }
                activity.setContentView(host)
                fun bind() {
                    chrome.bind(current)
                    val width = minOf(dp(host, 240), activity.window.decorView.width)
                    val height = minOf(dp(host, 600), activity.window.decorView.height)
                    assertTrue("The owned test window is laid out", width > 0 && height > 0)
                    host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    host.layout(0, 0, width, height)
                }
                fun labels() = descendants(chrome).filterIsInstance<TextView>().filter { it.isShown }
                    .joinToString("\n") { it.text.toString() }
                fun visibleTarget(target: View): Rect = Rect().also { bounds ->
                    assertTrue(target.isShown && target.isEnabled)
                    assertTrue(target.getGlobalVisibleRect(bounds))
                    assertTrue("The complete target retains at least 48dp width", bounds.width() >= dp(target, 48))
                    assertTrue("The complete target retains at least 48dp height", bounds.height() >= dp(target, 48))
                    assertEquals("The target is not horizontally clipped", target.width, bounds.width())
                    assertEquals("The target is not vertically clipped", target.height, bounds.height())
                }
                try {
                    bind()
                    val action = requireNotNull(find(chrome, "Document fonts"))
                    val home = requireNotNull(find(chrome, "Home"))
                    val title = requireNotNull(find(chrome, "File info")) as TextView
                    val report = DocumentFontDocumentState("layout-one", "Document", DocumentFontReportStatus.AVAILABLE,
                        listOf(DocumentFontMissingFace("face-one", "Calibri", "Regular", "Carlito", "Regular",
                            DocumentFontMatch.SUBSTITUTE, DocumentFontMatch.EXACT)),
                        detail = "Fonts observed for page 2. Other pages and individual characters may use additional fonts.",
                        compactDetail = "Page 2 · observed layout · partial report")
                    var priorReturn: (() -> Unit)? = null
                    for (direction in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                        host.layoutDirection = direction
                        current = state().copy(title = fullTitle)
                        bind()
                        assertFalse(action.isShown)
                        val baselineDockHeight = chrome.occupiedDockHeight
                        current = current.copy(fontReport = report)
                        bind()
                        assertSame(action, find(chrome, "Document fonts"))
                        assertEquals("The immediate header affordance is named", "Fonts", (action as TextView).text.toString())
                        assertEquals("An ordinary observed font report adds no extra dock row",
                            baselineDockHeight, chrome.occupiedDockHeight)
                        assertFalse(labels().contains("Font substitutions reported"))
                        assertFalse(labels().contains(requireNotNull(report.compactDetail)))
                        assertFalse("The full report stays in Fonts", labels().contains(requireNotNull(report.detail)))
                        val description = requireNotNull(ViewCompat.getStateDescription(action)).toString()
                        assertEquals(description, action.tooltipText.toString())
                        assertTrue(description.contains("Font substitutions reported"))
                        assertTrue(description.contains(requireNotNull(report.compactDetail)))
                        assertFalse("An exact download offer is not a currently used exact match", description.contains("Exact match"))
                        assertEquals("The report remains page 2 even while the reader is on page 1", 0, current.page)
                        val actionBounds = visibleTarget(action)
                        val homeBounds = visibleTarget(home)
                        assertFalse("Header actions do not overlap", Rect.intersects(actionBounds, homeBounds))
                        val titleBounds = Rect()
                        assertTrue("The weighted title retains visible space", title.width > 0 && title.getGlobalVisibleRect(titleBounds))
                        assertTrue(titleBounds.width() > 0 && titleBounds.height() > 0)
                        assertTrue("Home, title and Fonts occupy the same header band",
                            maxOf(homeBounds.top, titleBounds.top, actionBounds.top) <
                                minOf(homeBounds.bottom, titleBounds.bottom, actionBounds.bottom))
                        if (direction == View.LAYOUT_DIRECTION_LTR) {
                            assertTrue(homeBounds.right <= titleBounds.left)
                            assertTrue(titleBounds.right <= actionBounds.left)
                        } else {
                            assertTrue(actionBounds.right <= titleBounds.left)
                            assertTrue(titleBounds.right <= homeBounds.left)
                        }
                        assertEquals(fullTitle, title.text.toString())
                        val titleNode = title.createAccessibilityNodeInfo()
                        try { assertEquals("$fullTitle, File info", titleNode.contentDescription.toString()) }
                        finally { @Suppress("DEPRECATION") titleNode.recycle() }

                        assertTrue(action.requestFocusFromTouch())
                        assertFalse("Exercise the actual keyboard return guard", chrome.isInTouchMode)
                        assertTrue(chrome.hasWindowFocus())
                        val returnFocus = requireNotNull(chrome.captureFontsFocusReturn())
                        priorReturn = returnFocus
                        action.performClick()
                        val acceptedActions = actions.size
                        assertEquals(1L to "layout-one", actions.last())
                        current = current.copy(active = false)
                        bind(); action.performClick()
                        assertEquals(acceptedActions, actions.size)
                        current = current.copy(active = true)
                        bind()
                        assertTrue(home.requestFocusFromTouch())
                        returnFocus()
                        assertTrue("The actual return callback restores the retained Fonts control", action.hasFocus())
                        current = current.copy(palette = NativeReaderTheme.palette(context, AppTheme.DARK))
                        bind()
                        assertSame(action, find(chrome, "Document fonts"))
                        assertTrue("Palette binding preserves the focused header action", action.hasFocus())

                        current = current.copy(searching = true)
                        bind()
                        assertFalse("Fonts does not compete with Find and the IME", action.isShown)
                        action.performClick(); assertEquals(acceptedActions, actions.size)
                        current = current.copy(searching = false, fontReport = report.copy(status = DocumentFontReportStatus.UNSUPPORTED))
                        bind(); assertFalse(action.isShown)
                        current = current.copy(fontReport = report.copy(missingFaces = report.missingFaces.map { it.copy(match = DocumentFontMatch.EXACT) }))
                        bind(); assertFalse("Exact observed matches need no warning", action.isShown)
                        val deferred = "The font update is waiting until selection or editing ends."
                        current = current.copy(fontUpdate = deferred)
                        bind()
                        assertSame(action, find(chrome, "Document fonts"))
                        visibleTarget(action)
                        assertTrue("An actionable update keeps its explanatory dock row", chrome.occupiedDockHeight > baselineDockHeight)
                        assertTrue(labels().contains("Font update"))
                        assertTrue(labels().contains(deferred))
                        val updateText = descendants(chrome).filterIsInstance<TextView>()
                            .single { it.isShown && it.text.toString() == deferred }
                        val updateLayout = requireNotNull(updateText.layout)
                        assertTrue(updateLayout.lineCount > 0)
                        assertEquals(deferred.length, updateLayout.getLineEnd(updateLayout.lineCount - 1))
                        assertTrue((0 until updateLayout.lineCount).all { updateLayout.getEllipsisCount(it) == 0 })
                        val updateBounds = Rect()
                        assertTrue(updateText.getGlobalVisibleRect(updateBounds))
                        assertEquals("The update explanation is not horizontally clipped", updateText.width, updateBounds.width())
                        assertEquals("The update explanation is not vertically clipped", updateText.height, updateBounds.height())
                        val updateDescription = requireNotNull(ViewCompat.getStateDescription(action)).toString()
                        assertTrue(updateDescription.contains(requireNotNull(report.compactDetail)))
                        assertTrue(updateDescription.contains(deferred))
                        assertEquals(updateDescription, action.tooltipText.toString())
                        assertFalse("Pending is not a successful renderer update", labels().contains("Fonts ready"))
                        current = current.copy(fontUpdate = null)
                        bind(); assertFalse("Only the producer can clear the pending update", action.isShown)
                    }
                    assertEquals(listOf(1L to "layout-one", 1L to "layout-one"), actions)
                    current = current.copy(fontReport = report.copy(snapshotId = "layout-two",
                        missingFaces = report.missingFaces.map { it.copy(match = DocumentFontMatch.UNKNOWN) }))
                    bind()
                    assertEquals("Only the observed layout snapshot changed", 1L, current.identity)
                    assertTrue(requireNotNull(ViewCompat.getStateDescription(action)).toString().contains("Font matches unknown"))
                    assertTrue(home.requestFocusFromTouch())
                    requireNotNull(priorReturn).invoke()
                    assertTrue("A return captured for an older snapshot of the same document cannot steal focus", home.hasFocus())
                    val sameSnapshotReturn = requireNotNull(chrome.captureFontsFocusReturn())
                    current = current.copy(identity = 2L)
                    bind()
                    assertEquals("The snapshot stays unchanged for the separate identity check", "layout-two", current.fontReport?.snapshotId)
                    assertTrue(home.requestFocusFromTouch())
                    sameSnapshotReturn()
                    assertTrue("An older document return cannot steal focus even with the same snapshot ID", home.hasFocus())
                    allowed = false
                    action.performClick(); assertEquals(2, actions.size)
                    allowed = true
                    action.performClick()
                    assertEquals(2L to "layout-two", actions.last())
                    chrome.dispose()
                    action.performClick(); assertEquals(3, actions.size)
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun inactiveReaderRebindKeepsSharedThemeKeyboardFocusAndStopsOwnedScroll() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var retainedReader: FrameLayout
            lateinit var themes: NativeThemeSelector
            lateinit var root: FrameLayout
            lateinit var scrollers: List<HorizontalScrollView>
            var selected = NativeThemeMode.SYSTEM
            var current = state().copy(sheets = (0..7).map { NativeDocumentSheet(it, "Worksheet ${it + 1}") })
            var stopped = emptyList<Int>()
            var activations = 0
            try {
                scenario.onActivity { activity ->
                    val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                    })
                    val context = object : ContextWrapper(activity) {
                        override fun getResources(): Resources = configured.resources
                    }
                    val colors = NativeReaderTheme.palette(context, AppTheme.SYSTEM)
                    current = current.copy(palette = colors)
                    root = FrameLayout(context).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
                    chrome = NativeDocumentChrome(context, callbacks({ current.active }, {}))
                    retainedReader = FrameLayout(context).apply {
                        addView(chrome, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    }
                    root.addView(retainedReader, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    val controls = NativeControlStyle(colors).palette
                    themes = NativeUiAppearance.Default.settingsSelectors.createThemeSelector(
                        context, controls.copy(selection = controls.accent), selected, Density(context), readerFontResolver(context),
                        inputAllowed = { !current.active && retainedReader.visibility == View.GONE },
                        onSelectionRequest = { next ->
                            activations++
                            selected = next
                            val palette = NativeReaderTheme.palette(context, when (next) {
                                NativeThemeMode.SYSTEM -> AppTheme.SYSTEM
                                NativeThemeMode.LIGHT -> AppTheme.LIGHT
                                NativeThemeMode.DARK -> AppTheme.DARK
                            })
                            // Host rebinds the retained, hidden Reader before the active Settings route.
                            current = current.copy(palette = palette)
                            chrome.bind(current)
                            val choices = NativeControlStyle(palette).palette
                            themes.bind(selected, choices.copy(selection = choices.accent), Density(context), readerFontResolver(context))
                            true
                        }).apply { visibility = View.GONE }
                    root.addView(themes, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    chrome.bind(current)
                    activity.setContentView(FrameLayout(activity).apply {
                        addView(root, FrameLayout.LayoutParams(dp(root, 260), dp(root, 480)))
                    })
                    scrollers = descendants(chrome).filterIsInstance<HorizontalScrollView>()
                    assertEquals("Exercise both the action dock and worksheet tabs", 2, scrollers.size)
                }
                awaitUi("the retained Reader's two measured scrollers") {
                    chrome.hasWindowFocus() && !chrome.isLayoutRequested && scrollers.all { it.width > 0 && it.canScrollHorizontally(1) }
                }
                scenario.onActivity {
                    assertTrue(scrollers.all { it.isEnabled })
                    assertTrue("Auto starts from this fixture's local dark-system palette", current.palette.dark)
                    scrollers.forEach { it.fling(700) }
                }
                awaitUi("both native Reader scrollers moving") { scrollers.all { it.scrollX > 0 && it.canScrollHorizontally(1) } }
                scenario.onActivity {
                    stopped = scrollers.map { it.scrollX }
                    retainedReader.visibility = View.GONE
                    themes.visibility = View.VISIBLE
                    current = current.copy(active = false)
                    chrome.bind(current)
                    assertEquals("Retiring preserves each owned scroll position", stopped, scrollers.map { it.scrollX })
                }
                awaitUi("the active shared Theme selector") { themes.hasWindowFocus() && themes.isShown &&
                    !themes.isLayoutRequested && themes.width > 0 }
                SystemClock.sleep(400)
                scenario.onActivity { activity ->
                    assertEquals("Inactive Reader momentum must stop", stopped, scrollers.map { it.scrollX })
                    val system = requireNotNull(themeChoices(themes).choiceView(NativeThemeMode.SYSTEM.name))
                    val light = requireNotNull(themeChoices(themes).choiceView(NativeThemeMode.LIGHT.name))
                    assertTrue(nativeTestRequestFocus(system))
                    val decor = activity.window.decorView
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT)))
                    assertSame(light, root.findFocus())
                    assertEquals(NativeThemeMode.SYSTEM.name, themeChoices(themes).selectedId)
                    assertEquals(0, activations)
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                    assertEquals(1, activations)
                    assertEquals(NativeThemeMode.LIGHT.name, themeChoices(themes).selectedId)
                    assertFalse("Light activation changes the local dark-system palette", current.palette.dark)
                    assertSame("Hidden Reader cleanup cannot take the active Theme's focus", light, root.findFocus())
                    assertTrue("Both inactive scrollers reject focus eligibility", scrollers.none { it.isEnabled })
                    assertEquals(stopped, scrollers.map { it.scrollX })
                }
                awaitUi("the selected Theme after layout") { !themes.isLayoutRequested && themes.hasWindowFocus() }
                scenario.onActivity { activity ->
                    val light = requireNotNull(themeChoices(themes).choiceView(NativeThemeMode.LIGHT.name))
                    assertSame("The ordinary layout pass retains the focused choice", light, root.findFocus())
                    // Another inactive publication must remain harmless even without a palette change.
                    chrome.bind(current)
                    assertSame(light, root.findFocus())
                    val decor = activity.window.decorView
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT)))
                    assertSame(requireNotNull(themeChoices(themes).choiceView(NativeThemeMode.SYSTEM.name)), root.findFocus())
                    assertEquals("Directional movement must not activate another theme", 1, activations)
                    assertEquals(NativeThemeMode.LIGHT.name, themeChoices(themes).selectedId)
                    themes.visibility = View.GONE
                    retainedReader.visibility = View.VISIBLE
                    current = current.copy(active = true)
                    chrome.bind(current)
                    assertTrue("Returning restores both scrollers' input eligibility", scrollers.all { it.isEnabled })
                    assertEquals("Returning does not reset the retained scroll positions", stopped, scrollers.map { it.scrollX })
                }
                awaitUi("the reactivated Reader layout") { retainedReader.isShown && chrome.hasWindowFocus() &&
                    !chrome.isLayoutRequested && scrollers.none { it.isLayoutRequested } }
                SystemClock.sleep(100)
                scenario.onActivity {
                    assertEquals("Visible Reader frames must not resume inactive momentum", stopped, scrollers.map { it.scrollX })
                }
            } finally {
                scenario.onActivity {
                    chrome.dispose()
                    themes.close()
                }
            }
        }
    }

    @Test fun findCloseReturnsOwnedFocusOnlyAfterTheStyledSurfaceAdmitsInput() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var root: android.widget.LinearLayout
            lateinit var firstOther: NativeMaterialButtonView
            lateinit var secondOther: NativeMaterialButtonView
            var current = state()
            var closes = 0
            var shares = 0
            var inactiveBindObserved = false
            var inactiveSuccessor: View? = null
            var callbackSelectsFocus = false
            var mounted = false
            try {
                scenario.onActivity { activity ->
                    val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 2f })
                    val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                    root = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
                    chrome = NativeDocumentChrome(context, callbacks({ it == current.identity }, {}).copy(
                        openSearch = {
                            current = current.copy(searching = true, query = "needle", searchCount = "1 / 4",
                                searchCanStep = true, textSearch = true, textMode = true)
                            chrome.bind(current)
                        },
                        closeSearch = {
                            closes++
                            // This component fixture supplies the Route's real transition admission states;
                            // it does not execute the styled renderer, animator, ViewRoot or IME delivery.
                            current = current.copy(searching = false, query = "", textSearch = false, textMode = false, active = false)
                            chrome.bind(current)
                        },
                        share = { shares++ },
                    ))
                    firstOther = readerAction(activity, "Other focus one", nativeSystemControlPalette(activity)) {}
                        .apply { visibility = View.GONE }
                    secondOther = readerAction(activity, "Other focus two", nativeSystemControlPalette(activity)) {}
                        .apply { visibility = View.GONE }
                    root.addView(chrome, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
                    root.addView(firstOther, android.widget.LinearLayout.LayoutParams(-1, -2))
                    root.addView(secondOther, android.widget.LinearLayout.LayoutParams(-1, -2))
                    chrome.onOccupiedHeightChanged = { _, _ ->
                        if (!current.searching && !current.active && !inactiveBindObserved) {
                            inactiveBindObserved = true
                            inactiveSuccessor = root.findFocus()
                            if (callbackSelectsFocus) {
                                firstOther.visibility = View.VISIBLE
                                assertTrue(firstOther.requestFocus())
                            }
                        }
                    }
                    activity.setContentView(root)
                    mounted = true
                    chrome.bind(current)
                }
                awaitUi("attached reader chrome") { chrome.isAttachedToWindow && chrome.hasWindowFocus() && chrome.width > 0 &&
                    chrome.height > 0 && !chrome.isLayoutRequested }
                for (boundary in listOf("return", "newer focus", "callback focus", "replacement", "unavailable")) {
                    lateinit var opener: View
                    scenario.onActivity {
                        firstOther.visibility = View.GONE
                        secondOther.visibility = View.GONE
                        inactiveBindObserved = false
                        inactiveSuccessor = null
                        callbackSelectsFocus = boundary == "callback focus"
                        current = state(current.identity + 1)
                        chrome.bind(current)
                        opener = requireNotNull(find(chrome, "Find"))
                        assertTrue(opener.isShown && opener.isEnabled)
                        assertTrue("Ordinary Find activation opens the retained bar", opener.performClick())
                    }
                    awaitUi("mounted Find editor") {
                        find(chrome, "Find in text")?.let { it.isShown && it.width > 0 && !it.isLayoutRequested } == true &&
                            !chrome.isLayoutRequested
                    }
                    scenario.onActivity { activity ->
                        val editor = requireNotNull(find(chrome, "Find in text")) as EditText
                        val close = requireNotNull(find(chrome, "Close search"))
                        // Reuse the suite's scoped native keyboard-focus setup; production never forces touch mode.
                        assertTrue(editor.requestFocusFromTouch())
                        assertFalse(chrome.isInTouchMode)
                        val decor = activity.window.decorView
                        assertEquals("needle", editor.text.toString())
                        var focused: View = editor
                        repeat(4) {
                            if (focused !== close) {
                                focused = requireNotNull(focused.focusSearch(View.FOCUS_FORWARD))
                                assertTrue(focused.requestFocus())
                            }
                        }
                        assertSame("Native forward traversal reaches Close after any match actions", close, focused)
                        assertTrue("Forward navigation reaches the visible Close action", close.isFocused)
                        val before = closes
                        assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                        assertEquals("Enter down does not close early", before, closes)
                        assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                        assertEquals(before + 1, closes)
                        assertFalse(current.searching)
                        assertFalse("Close precedes styled-transition admission", current.active)
                        assertFalse("The opener is temporarily disabled by the transition", opener.isEnabled)
                        assertFalse("Return must wait for usable Chrome", opener.hasFocus())
                        assertTrue("Closing Find reports its changed occupied heights", inactiveBindObserved)
                        if (callbackSelectsFocus) {
                            assertTrue("A callback-selected newer focus survives the inactive bind", firstOther.isFocused)
                        } else {
                            assertSame("Owned scroll cleanup finishes before external callbacks",
                                inactiveSuccessor, root.findFocus())
                        }
                    }
                    // Let the real native hierarchy settle while the simulated Route transition remains inactive.
                    awaitUi("closed Find with inactive styled controls") { !chrome.isLayoutRequested &&
                        find(chrome, "Find in text")?.isShown != true }
                    scenario.onActivity {
                        // The owned horizontal scroller may acquire native focus from fling(0).
                        // Admit that exact scroller, not an arbitrary newer descendant or outside view.
                        val beforeEnable = chrome.rootView.findFocus()
                        var ancestor = chrome.parent as? View
                        while (ancestor != null && ancestor !== beforeEnable) ancestor = ancestor.parent as? View
                        var actionScroller = opener.parent as? View
                        while (actionScroller != null && actionScroller !is android.widget.HorizontalScrollView)
                            actionScroller = actionScroller.parent as? View
                        assertNotNull("Find belongs to the horizontal dock scroller", actionScroller)
                        if (callbackSelectsFocus) {
                            assertSame(firstOther, beforeEnable)
                        } else {
                            assertTrue("Only the owned scroller or native fallback holds inactive focus",
                                beforeEnable == null || beforeEnable === actionScroller ||
                                    beforeEnable === ancestor && beforeEnable is ViewGroup &&
                                    beforeEnable.descendantFocusability == ViewGroup.FOCUS_AFTER_DESCENDANTS)
                            assertFalse(firstOther.isShown || secondOther.isShown)
                        }
                        var expected = root.findFocus()
                        when (boundary) {
                            "newer focus" -> {
                                firstOther.visibility = View.VISIBLE
                                secondOther.visibility = View.VISIBLE
                                val newer = if (root.findFocus() === firstOther) secondOther else firstOther
                                assertTrue(newer.requestFocus())
                                assertTrue(newer.isFocused)
                                expected = newer
                            }
                            "replacement" -> {
                                current = current.copy(identity = current.identity + 1)
                                chrome.bind(current)
                                expected = root.findFocus()
                            }
                            "unavailable" -> {
                                current = current.copy(canSearch = false)
                                chrome.bind(current)
                                assertFalse(opener.isShown)
                                expected = root.findFocus()
                            }
                        }
                        current = current.copy(active = true, canSearch = true)
                        chrome.bind(current)
                        assertSame("The ordinary Find affordance keeps its identity", opener, find(chrome, "Find"))
                        assertTrue(opener.isShown && opener.isEnabled)
                        if (boundary == "return") {
                            assertTrue("The first usable bind returns owned focus to Find", opener.isFocused)
                        } else {
                            assertFalse("$boundary retires the old return", opener.hasFocus())
                            if (boundary == "newer focus" || boundary == "callback focus")
                                assertSame("An explicit newer focus owner wins", expected, root.findFocus())
                        }
                        chrome.bind(current)
                        if (boundary != "return") {
                            assertFalse("A later bind cannot resurrect $boundary", opener.hasFocus())
                            if (boundary == "newer focus" || boundary == "callback focus") assertSame(expected, root.findFocus())
                        }
                        assertEquals("Focus return never activates Share", 0, shares)
                    }
                }
            } finally {
                scenario.onActivity {
                    if (mounted) { chrome.dispose(); root.removeAllViews() }
                }
            }
        }
    }

    @Test fun findCloseReconcilesOnlyTheOwnedRetiringSurfaceFallback() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var root: android.widget.LinearLayout
            lateinit var surfaces: FrameLayout
            lateinit var retiring: FrameLayout
            lateinit var retiringText: TextView
            lateinit var retained: FrameLayout
            lateinit var pageChild: TextView
            lateinit var other: NativeMaterialButtonView
            var current = state()
            var ownerCurrent = true
            var closes = 0
            var shares = 0
            var mounted = false
            var detachListener: View.OnAttachStateChangeListener? = null
            var immediateMode: String? = null
            var immediateRemovals = 0
            var immediateCallbackSelected = false
            var immediateFocus: View? = null
            try {
                scenario.onActivity { activity ->
                    val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 1f })
                    val context = object : ContextWrapper(activity) { override fun getResources(): Resources = configured.resources }
                    root = android.widget.LinearLayout(context).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        layoutDirection = View.LAYOUT_DIRECTION_LTR
                    }
                    surfaces = FrameLayout(context)
                    retiringText = TextView(context).apply { text = "Retiring text surface"; isFocusable = true }
                    retiring = FrameLayout(context).apply { addView(retiringText, FrameLayout.LayoutParams(-1, -1)) }
                    pageChild = TextView(context).apply { text = "Retained page child"; isFocusable = true }
                    retained = FrameLayout(context).apply {
                        isFocusable = true
                        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        addView(pageChild, FrameLayout.LayoutParams(-1, -1))
                    }
                    other = readerAction(context, "Other focus", nativeSystemControlPalette(context)) {}
                    chrome = NativeDocumentChrome(context, callbacks({ it == current.identity }, {}).copy(
                        openSearch = {
                            surfaces.removeView(retained)
                            surfaces.addView(retiring, FrameLayout.LayoutParams(-1, -1))
                            chrome.setReadingArea(retiring)
                            current = current.copy(searching = true, query = "needle", searchCount = "1 / 1",
                                searchCanStep = false, textSearch = true, textMode = true)
                            chrome.bind(current)
                        },
                        closeSearch = {
                            closes++
                            // Like Route, attach the selected surface while the old text still retires.
                            // Its native removal below, not this supplied transition state, transfers focus.
                            surfaces.addView(retained, FrameLayout.LayoutParams(-1, -1))
                            chrome.setReadingArea(retained)
                            immediateMode?.let { mode ->
                                // The direct route removes the old surface before Chrome sees its first
                                // closed state. Real Back releases editor focus; focused Close stays in Find.
                                assertTrue(current.searching && current.active)
                                val editorBack = mode.startsWith("immediate Back")
                                val beforeRemoval = root.findFocus()
                                assertSame(if (editorBack) retiringText else find(chrome, "Close search"), beforeRemoval)
                                if (mode.endsWith("callback")) {
                                    detachListener = object : View.OnAttachStateChangeListener {
                                        override fun onViewAttachedToWindow(view: View) = Unit
                                        override fun onViewDetachedFromWindow(view: View) {
                                            val newer = if (editorBack) other else retained
                                            assertTrue(newer.requestFocus())
                                            immediateCallbackSelected = true
                                            assertSame(newer, root.findFocus())
                                        }
                                    }.also(retiring::addOnAttachStateChangeListener)
                                }
                                chrome.retireReadingSurface(current.identity, retiring, retained, { ownerCurrent }) {
                                    immediateRemovals++
                                    surfaces.removeView(retiring)
                                }
                                assertEquals(1, immediateRemovals)
                                assertNull(retiring.parent)
                                assertFalse(retiring.isAttachedToWindow)
                                immediateFocus = root.findFocus()
                                when (mode) {
                                    "immediate Close" -> assertSame("Removing an unfocused surface preserves Close", beforeRemoval, immediateFocus)
                                    "immediate Back" -> assertSame("Editor release and native removal reach the retained root", retained, immediateFocus)
                                    "immediate Back callback" -> assertTrue(immediateFocus === other || immediateFocus === retained)
                                    "immediate Close callback" -> assertSame(retained, immediateFocus)
                                }
                                assertEquals(mode.endsWith("callback"), immediateCallbackSelected)
                                detachListener?.let(retiring::removeOnAttachStateChangeListener)
                                detachListener = null
                            }
                            current = current.copy(searching = false, query = "", textSearch = false,
                                textMode = false, active = immediateMode != null)
                            chrome.bind(current)
                        },
                        share = { shares++ },
                    ))
                    val layer = FrameLayout(context).apply {
                        addView(surfaces, FrameLayout.LayoutParams(-1, -1))
                        addView(chrome, FrameLayout.LayoutParams(-1, -1))
                    }
                    root.addView(layer, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
                    root.addView(other, android.widget.LinearLayout.LayoutParams(-1, -2))
                    surfaces.addView(retained, FrameLayout.LayoutParams(-1, -1))
                    chrome.setReadingArea(retained)
                    activity.setContentView(root)
                    mounted = true
                    chrome.bind(current)
                }
                awaitUi("normal-font mounted Chrome and reading surface") {
                    chrome.hasWindowFocus() && chrome.width > 0 && chrome.height > 0 && !chrome.isLayoutRequested &&
                        retained.isAttachedToWindow && retained.width > 0 && other.width > 0 && !root.isLayoutRequested
                }
                for (boundary in listOf("return", "prior outside", "callback outside", "replacement",
                        "owner inactive", "owner changes during removal", "retained child",
                        "immediate Close", "immediate Back", "immediate Back callback", "immediate Close callback")) {
                    lateinit var opener: View
                    scenario.onActivity {
                        detachListener?.let(retiring::removeOnAttachStateChangeListener)
                        detachListener = null
                        ownerCurrent = true
                        immediateMode = boundary.takeIf { it.startsWith("immediate ") }
                        immediateRemovals = 0
                        immediateCallbackSelected = false
                        immediateFocus = null
                        current = state(current.identity + 1)
                        chrome.bind(current)
                        surfaces.removeAllViews()
                        retained.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        surfaces.addView(retained, FrameLayout.LayoutParams(-1, -1))
                        chrome.setReadingArea(retained)
                        opener = requireNotNull(find(chrome, "Find"))
                        assertTrue(opener.performClick())
                    }
                    awaitUi("Find over the mounted retiring text") {
                        find(chrome, "Find in text")?.let { it.isShown && it.width > 0 && !it.isLayoutRequested } == true &&
                            retiring.isAttachedToWindow && retiringText.width > 0 && retiringText.height > 0 && !root.isLayoutRequested
                    }
                    scenario.onActivity { activity ->
                        val editor = requireNotNull(find(chrome, "Find in text")) as EditText
                        val close = requireNotNull(find(chrome, "Close search"))
                        assertTrue(editor.requestFocusFromTouch())
                        assertFalse(chrome.isInTouchMode)
                        val before = closes
                        if (boundary.startsWith("immediate Back")) {
                            assertSame(editor, root.findFocus())
                            // Exercise the real component Back entry; this is not synthetic Escape routing.
                            assertTrue(chrome.handleBack())
                        } else {
                            var focused: View = editor
                            repeat(4) {
                                if (focused !== close) {
                                    focused = requireNotNull(focused.focusSearch(View.FOCUS_FORWARD))
                                    assertTrue(focused.requestFocus())
                                }
                            }
                            assertSame(close, focused)
                            assertTrue(close.isFocused)
                            val decor = activity.window.decorView
                            assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                            assertEquals(before, closes)
                            assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                        }
                        assertEquals(before + 1, closes)
                        assertFalse(current.searching)
                        if (immediateMode == null) {
                            assertFalse(current.active)
                            assertFalse(opener.isEnabled || opener.hasFocus())
                            assertSame("Hiding Find first gives native focus to the retiring text descendant", retiringText, root.findFocus())
                        } else {
                            assertTrue(current.active && opener.isShown && opener.isEnabled)
                            if (boundary.endsWith("callback")) {
                                assertFalse("A callback-selected successor vetoes immediate return", opener.hasFocus())
                                assertSame(immediateFocus, root.findFocus())
                            } else assertSame("Immediate close returns owned focus", opener, root.findFocus())
                        }
                    }
                    if (immediateMode != null) {
                        awaitUi("immediate close layout") { chrome.hasWindowFocus() && !chrome.isLayoutRequested && !root.isLayoutRequested }
                        scenario.onActivity {
                            assertEquals("Immediate removal runs only inside the close callback", 1, immediateRemovals)
                            val expected = if (boundary.endsWith("callback")) immediateFocus else opener
                            assertSame("The first layout preserves the immediate result", expected, root.findFocus())
                            chrome.bind(current)
                            assertSame("A later bind cannot revive or redirect an immediate return", expected, root.findFocus())
                            assertEquals(0, shares)
                        }
                        continue
                    }
                    awaitUi("both native surfaces before retirement") {
                        chrome.hasWindowFocus() && !chrome.isInTouchMode && !root.isLayoutRequested &&
                            !chrome.isLayoutRequested && !retained.isLayoutRequested && !retiring.isLayoutRequested &&
                            retained.isShown && retiring.isShown && retained.width > 0 && retained.height > 0
                    }
                    scenario.onActivity {
                        val owner = current.identity
                        assertSame(retiringText, root.findFocus())
                        var callbackMovedFocus = false
                        when (boundary) {
                            "prior outside" -> assertTrue(other.requestFocus())
                            "callback outside" -> {
                                detachListener = object : View.OnAttachStateChangeListener {
                                    override fun onViewAttachedToWindow(view: View) = Unit
                                    override fun onViewDetachedFromWindow(view: View) {
                                        assertTrue(other.requestFocus())
                                        callbackMovedFocus = true
                                        assertSame("The detach callback selects an outside owner", other, root.findFocus())
                                    }
                                }.also(retiring::addOnAttachStateChangeListener)
                            }
                            "replacement" -> {
                                current = current.copy(identity = current.identity + 1)
                                chrome.bind(current)
                            }
                            "owner inactive" -> ownerCurrent = false
                            "retained child" -> retained.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                        }
                        var removals = 0
                        chrome.retireReadingSurface(owner, retiring, retained, { ownerCurrent }) {
                            removals++
                            surfaces.removeView(retiring)
                            if (boundary == "owner changes during removal") ownerCurrent = false
                        }
                        assertEquals("Every boundary still performs the owned removal once", 1, removals)
                        assertNull(retiring.parent)
                        assertFalse("The old surface is actually detached", retiring.isAttachedToWindow)
                        assertSame(surfaces, retained.parent)
                        val expected = when (boundary) {
                            "prior outside" -> other
                            "callback outside" -> requireNotNull(root.findFocus()).also {
                                // Android can overwrite the detach callback's focus with its own fallback.
                                // Either endpoint must veto the old Find return after that newer handoff.
                                assertTrue(it === other || it === retained)
                            }
                            "retained child" -> pageChild
                            else -> retained
                        }
                        assertSame("Native removal endpoint before active Chrome bind: $boundary", expected, root.findFocus())
                        assertEquals(boundary == "callback outside", callbackMovedFocus)
                        detachListener?.let(retiring::removeOnAttachStateChangeListener)
                        detachListener = null
                        // Only actual native hierarchy removal is exercised; Route rendering, animation,
                        // IME delivery and the physical normal-font flow remain separate qualifications.
                        current = current.copy(active = true)
                        chrome.bind(current)
                        assertSame(opener, find(chrome, "Find"))
                        assertTrue(opener.isShown && opener.isEnabled)
                        if (boundary == "return") {
                            assertSame("Owned native fallback returns to the original Find affordance", opener, root.findFocus())
                        } else {
                            assertFalse("$boundary cannot return to Find", opener.hasFocus())
                            assertSame("Newer or unowned focus survives", expected, root.findFocus())
                        }
                        chrome.bind(current)
                        assertSame("A repeated bind neither steals focus nor resurrects a retired return",
                            if (boundary == "return") opener else expected, root.findFocus())
                        assertEquals("Focus return never activates Share", 0, shares)
                    }
                }
            } finally {
                scenario.onActivity {
                    if (mounted) {
                        detachListener?.let(retiring::removeOnAttachStateChangeListener)
                        detachListener = null
                        chrome.dispose()
                        root.removeAllViews()
                    }
                }
            }
        }
    }

    @Test fun findSuppressesTheFullscreenActionUntilClose() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val area = View(activity)
                val chrome = NativeDocumentChrome(activity, callbacks({ true }, {}))
                activity.setContentView(FrameLayout(activity).apply { addView(area); addView(chrome) })
                try {
                    chrome.bind(state())
                    chrome.setReadingArea(area)
                    val hide = requireNotNull(nativeTestAction(area, "Hide reading controls"))
                    chrome.bind(state().copy(searching = true))
                    assertNull(nativeTestAction(area, "Hide reading controls"))
                    assertNull(nativeTestAction(area, "Show reading controls"))
                    assertFalse(hide())
                    chrome.bind(state())
                    assertTrue(requireNotNull(nativeTestAction(area, "Hide reading controls"))())
                    assertNotNull(nativeTestAction(area, "Show reading controls"))
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun markdownEditIsDiscoverableAndRejectsRetainedUnavailableActions() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val edits = ArrayList<Long>()
                var allowed = true
                val chrome = NativeDocumentChrome(activity, callbacks({ allowed }, {}).copy(edit = { edits.add(it) }))
                activity.setContentView(chrome)
                try {
                    chrome.bind(state().copy(canEdit = true))
                    val width = dp(chrome, 360); val height = dp(chrome, 640)
                    chrome.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    chrome.layout(0, 0, width, height)
                    val edit = requireNotNull(find(chrome, "Edit Markdown"))
                    assertTrue(edit is NativeMaterialButtonView && edit.isShown && edit.isFocusable)
                    assertTrue(edit.width >= dp(chrome, 48) && edit.height >= dp(chrome, 48))
                    assertTrue(edit.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(listOf(1L), edits)
                    chrome.bind(state().copy(canEdit = false)); edit.performClick()
                    assertEquals(View.GONE, edit.visibility)
                    chrome.bind(state().copy(canEdit = true, loading = true)); edit.performClick()
                    assertFalse(edit.isEnabled)
                    chrome.bind(state().copy(canEdit = true, active = false)); edit.performClick()
                    chrome.bind(state().copy(canEdit = true, searching = true)); edit.performClick()
                    assertEquals("Unavailable, inactive and search controls cannot edit", listOf(1L), edits)
                    chrome.bind(state(2).copy(canEdit = true)); allowed = false; edit.performClick()
                    assertEquals(listOf(1L), edits)
                    allowed = true; edit.performClick()
                    assertEquals("The current admitted identity owns Edit", listOf(1L, 2L), edits)
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun wideChromeKeepsFlatFullWidthHeaderAndCompactAccessibleBottomDock() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 3f })
                val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                val chrome = NativeDocumentChrome(context, callbacks({ true }, {}))
                activity.setContentView(chrome)
                try {
                    val working = "Exporting several document pages while preparing the selected output"
                    chrome.bind(state().copy(working = working))
                    // Measured wide fixture on the physical-device runner; not a wide-display screenshot.
                    val width = dp(chrome, 900)
                    val height = dp(chrome, 640)
                    chrome.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    chrome.layout(0, 0, width, height)
                    val header = dockContaining(chrome, requireNotNull(find(chrome, "File info")))
                    val export = requireNotNull(find(chrome, "Export"))
                    val dock = dockContaining(chrome, export)
                    assertTrue("Header uses the shared surface", header is NativeSurface)
                    assertTrue("Dock uses the shared surface", dock is NativeSurface)
                    val headerParams = header.layoutParams as FrameLayout.LayoutParams
                    assertEquals(width - headerParams.leftMargin - headerParams.rightMargin, header.width)
                    assertTrue("Header retains a 56dp minimum", header.height >= dp(chrome, 56))
                    val outline = Outline().also { header.outlineProvider.getOutline(header, it) }
                    assertEquals("Header has square outer corners", 0f, outline.radius, .01f)
                    assertEquals("Header stays flat", 0f, header.elevation, .01f)
                    val title = requireNotNull(find(chrome, "File info")) as TextView
                    val workLabel = descendants(chrome).filterIsInstance<TextView>().single { it.text.toString() == working }
                    for ((label, text) in listOf("Document title" to title, "Export progress" to workLabel)) {
                        assertTrue("$label uses the shared text component", text is NativeText)
                        val textLayout = requireNotNull(text.layout)
                        assertTrue("$label retains its 48dp minimum", text.height >= dp(chrome, 48))
                        assertTrue("$label is not clipped vertically at large font scale",
                            textLayout.height <= text.height - text.totalPaddingTop - text.totalPaddingBottom)
                        assertTrue("$label has no hidden ellipsis", (0 until textLayout.lineCount).all { textLayout.getEllipsisCount(it) == 0 })
                    }
                    assertTrue("The progress fixture exercises wrapping", requireNotNull(workLabel.layout).lineCount > 1)
                    assertEquals("Wide dock stops at 560dp", dp(chrome, 560), dock.width)
                    val dockParams = dock.layoutParams as FrameLayout.LayoutParams
                    assertEquals((width + dockParams.leftMargin - dockParams.rightMargin) / 2f,
                        (dock.left + dock.right) / 2f, 1f)
                    assertEquals(Gravity.BOTTOM, dockParams.gravity and Gravity.VERTICAL_GRAVITY_MASK)
                    assertTrue("Export stays inside the bottom dock", dock.bottom > height / 2 && export.isShown)
                    for (label in listOf("Home", "Find", "Contents", "Notes", "Reading appearance", "Reading view", "Share", "Export")) {
                        val button = requireNotNull(find(chrome, label))
                        assertTrue("$label uses the shared icon button", button is NativeMaterialButtonView)
                        button as NativeMaterialButtonView
                        assertNull("$label has no visible text label", button.label.parent)
                        assertNull("$label has no extra toolbar outline", button.foreground)
                        assertTrue("$label touch width", button.width >= dp(chrome, 48))
                        assertEquals("$label touch height", dp(chrome, 48), button.height)
                        assertTrue("$label is keyboard focusable", button.isFocusable)
                        assertEquals(label, button.tooltipText?.toString())
                        assertEquals(label, button.contentDescription?.toString())
                    }
                    val home = requireNotNull(find(chrome, "Home"))
                    assertTrue("The header control accepts focus", home.requestFocusFromTouch())
                    assertTrue(home.hasFocus())
                    assertTrue("Bottom Export accepts focus", export.requestFocusFromTouch())
                    assertTrue(export.hasFocus())
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun titleKeepsActiveRippleOwnerAcrossPaletteRebindAndReleaseOrCancel() {
        launchReaderTestActivity().use { scenario ->
            val infos = mutableListOf<Long>()
            lateinit var chrome: NativeDocumentChrome
            lateinit var title: View
            lateinit var ripple: RippleDrawable
            var current = state()
            var downTime = 0L
            fun touch(action: Int): Boolean {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    title.width / 2f, title.height / 2f, 0)
                return try { title.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            scenario.onActivity { activity ->
                val initial = NativeReaderTheme.resolvePalette(AppAppearance(AppTheme.LIGHT, tint = false), false, 30) {
                    0xffeeeeee.toInt()
                }
                current = current.copy(palette = initial)
                chrome = NativeDocumentChrome(activity, callbacks({ it == current.identity }, {}).copy(
                    info = { infos.add(it) }))
                activity.setContentView(chrome)
                chrome.bind(current)
                title = requireNotNull(find(chrome, "File info"))
            }
            try {
                awaitUi("attached title feedback target") {
                    title.isAttachedToWindow && title.isShown && title.hasWindowFocus() &&
                        title.width > 0 && title.height > 0 && !chrome.isLayoutRequested
                }
                lateinit var geometry: Rect
                lateinit var hotspot: Rect
                var mask: android.graphics.drawable.Drawable? = null
                var callback: android.graphics.drawable.Drawable.Callback? = null
                val pressedFrame = java.util.concurrent.CountDownLatch(1)
                scenario.onActivity {
                    assertTrue(title.requestFocusFromTouch())
                    ripple = title.background as RippleDrawable
                    mask = ripple.findDrawableByLayerId(android.R.id.mask)
                    assertNotNull(mask)
                    callback = ripple.callback
                    geometry = Rect(title.left, title.top, title.right, title.bottom)
                    downTime = SystemClock.uptimeMillis()
                    assertTrue(touch(MotionEvent.ACTION_DOWN))
                    assertTrue(title.isPressed)
                    assertTrue(ripple.state.contains(android.R.attr.state_pressed))
                    hotspot = Rect().also(ripple::getHotspotBounds)
                    title.postOnAnimation { pressedFrame.countDown() }
                }
                // Await an attached frame off the UI thread while the real press remains held.
                assertTrue("Pressed title must reach a frame", pressedFrame.await(5, java.util.concurrent.TimeUnit.SECONDS))
                for (theme in listOf(AppTheme.DARK, AppTheme.LIGHT, AppTheme.DARK)) {
                    scenario.onActivity {
                        val rebound = NativeReaderTheme.resolvePalette(AppAppearance(theme, tint = false), false, 30) {
                            0xffeeeeee.toInt()
                        }
                        current = current.copy(palette = rebound)
                        chrome.bind(current)
                        assertSame(title, find(chrome, "File info"))
                        assertSame("A held press must keep its ripple owner", ripple, title.background)
                        assertSame(mask, ripple.findDrawableByLayerId(android.R.id.mask))
                        assertSame(callback, ripple.callback)
                        assertEquals(geometry, Rect(title.left, title.top, title.right, title.bottom))
                        assertEquals(hotspot, Rect().also(ripple::getHotspotBounds))
                        assertTrue(title.isPressed)
                        assertTrue(title.hasFocus())
                        assertTrue(ripple.state.contains(android.R.attr.state_pressed))
                        assertTrue(infos.isEmpty())
                        val expectedStyle = ControlStyle(title.context, NativeControlStyle(rebound).palette)
                        val activeState = ripple.state.copyOf()
                        val activeBounds = Rect(ripple.bounds)
                        for (states in listOf(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed),
                            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_selected,
                                android.R.attr.state_pressed), intArrayOf())) {
                            // Only the isolated clone is settled/drawn; the original keeps its live press.
                            val copy = requireNotNull(ripple.constantState).newDrawable(title.resources).mutate() as RippleDrawable
                            assertNotSame(ripple, copy)
                            assertNotSame(mask, copy.findDrawableByLayerId(android.R.id.mask))
                            val reference = RippleDrawable(expectedStyle.rippleColors(), null, expectedStyle.shape(Color.WHITE))
                            val expectedPixels = paintSettledRipple(reference, states)
                            val actualPixels = paintSettledRipple(copy, states)
                            if (states.contains(android.R.attr.state_pressed)) {
                                assertTrue("Configured pressed reference must paint visible feedback",
                                    expectedPixels.any { Color.alpha(it) > 0 })
                                assertTrue("Retained configuration must paint visible pressed feedback",
                                    actualPixels.any { Color.alpha(it) > 0 })
                            }
                            assertArrayEquals("Retained ripple paints the shared feedback colors", expectedPixels, actualPixels)
                        }
                        assertArrayEquals("Oracle must not change the active state", activeState, ripple.state)
                        assertEquals("Oracle must not change the active bounds", activeBounds, ripple.bounds)
                        assertSame(callback, ripple.callback)
                        assertSame(mask, ripple.findDrawableByLayerId(android.R.id.mask))
                        assertTrue(title.isPressed)
                        assertTrue(infos.isEmpty())
                    }
                }
                scenario.onActivity { assertTrue(touch(MotionEvent.ACTION_UP)) }
                awaitUi("one title activation after held rebind") { infos == listOf(current.identity) }
                scenario.onActivity {
                    downTime = SystemClock.uptimeMillis()
                    assertTrue(touch(MotionEvent.ACTION_DOWN))
                    assertTrue(title.isPressed)
                    current = current.copy(palette = current.palette.copy(paper = !current.palette.paper,
                        accent = 0xff8754b3.toInt()))
                    chrome.bind(current)
                    assertSame(ripple, title.background)
                    assertTrue(title.isPressed)
                    assertTrue(touch(MotionEvent.ACTION_CANCEL))
                    assertFalse(title.isPressed)
                    assertFalse(ripple.state.contains(android.R.attr.state_pressed))
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { assertEquals(listOf(current.identity), infos) }
            } finally {
                scenario.onActivity { title.cancelPendingInputEvents(); title.isPressed = false; chrome.dispose() }
            }
        }
    }

    /** Public software rendering of test-owned ripples; never pass the live title background. */
    private fun paintSettledRipple(drawable: RippleDrawable, states: IntArray): IntArray {
        val bitmap = Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, 120, 60)
            drawable.setHotspotBounds(0, 0, 120, 60)
            drawable.setHotspot(60f, 30f)
            drawable.setVisible(true, false)
            drawable.state = states
            val canvas = Canvas(bitmap)
            // Prime draw-time setup, then finish only this test drawable's animations.
            drawable.draw(canvas)
            drawable.jumpToCurrentState()
            bitmap.eraseColor(Color.TRANSPARENT)
            drawable.draw(canvas)
            return IntArray(120 * 60).also { bitmap.getPixels(it, 0, 120, 0, 0, 120, 60) }
        } finally {
            drawable.state = intArrayOf()
            drawable.jumpToCurrentState()
            drawable.setVisible(false, false)
            bitmap.recycle()
        }
    }

    @Test fun titleAndWorkStatusFollowSampledSurfacePaintInBothThemeDirections() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val light = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.LIGHT, tint = false))
                val dark = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.DARK, tint = false))
                for ((start, target) in listOf(light to dark, dark to light)) {
                    // Keep the chrome detached: sample the real publishers without depending on
                    // frame scheduling, device animator scale or shader readiness.
                    val chrome = NativeDocumentChrome(activity, callbacks({ true }, {}))
                    val motions = mutableListOf<ViewColorTransition>()
                    try {
                        val working = "Preparing original…"
                        val current = state().copy(title = "Retained document", working = working, palette = start)
                        chrome.bind(current)
                        val title = requireNotNull(find(chrome, "File info")) as NativeText
                        val work = descendants(chrome).filterIsInstance<NativeText>().single { it.text.toString() == working }
                        val labels = listOf(title, work)
                        val surfaces = labels.map { dockContaining(chrome, it) as NativeSurface }
                        motions += surfaces.map { surface ->
                            NativeSurface::class.java.getDeclaredField("colorMotion")
                                .apply { isAccessible = true }.get(surface) as ViewColorTransition
                        }
                        chrome.bind(current.copy(palette = target))
                        val controls = NativeControlStyle(target).palette
                        val sampled = ColorTransition(intArrayOf(start.surface, start.raised))
                        sampled.retarget(intArrayOf(target.surface, target.raised), 0L)
                        val correctedInk = BooleanArray(labels.size)
                        val texturedPaint = BooleanArray(labels.size)
                        for (ms in 0..160 step 8) {
                            sampled.frame(ms * 1_000_000L)
                            for (index in labels.indices) {
                                // As in NativeSurfaceLabelIntegrationTest, requested style stays
                                // at the destination while actual paint traverses the old fill.
                                motions[index].snap(sampled.color(index), Color.TRANSPARENT, Color.TRANSPARENT)
                                val surface = surfaces[index]
                                val label = labels[index]
                                val painted = surface.paintedTextSurface
                                assertEquals(sampled.color(index), surface.paintedFillColor)
                                assertEquals("${label.text}, dark=${target.dark}, ms=$ms",
                                    textSurfaceForeground(painted, controls.content), label.currentTextColor)
                                correctedInk[index] = correctedInk[index] || label.currentTextColor != controls.content
                                texturedPaint[index] = texturedPaint[index] || painted != textSurfaceRange(surface.paintedFillColor)
                                assertSame(surface, dockContaining(chrome, label))
                            }
                        }
                        for (index in labels.indices) {
                            assertTrue("${labels[index].text} exercises ink different from the requested target", correctedInk[index])
                            assertTrue("${labels[index].text} exercises actual foreground grain bounds", texturedPaint[index])
                        }
                        assertSame(title, find(chrome, "File info"))
                        assertSame(work, descendants(chrome).filterIsInstance<NativeText>().single { it.text.toString() == working })
                        assertEquals(current.title, title.text.toString())
                        assertEquals("${current.title}, File info", title.contentDescription.toString())
                        assertEquals(working, work.text.toString())
                        assertTrue(title.isEnabled)
                    } finally {
                        try { motions.forEach { it.close() } } finally { chrome.dispose() }
                    }
                }
            }
        }
    }

    @Test fun titleAndWorkStatusRebindChangedInkWithUnchangedSurfacePaint() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val chrome = NativeDocumentChrome(activity, callbacks({ true }, {}))
                try {
                    val colors = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.LIGHT, tint = false))
                        .copy(surface = Color.WHITE, raised = Color.WHITE, content = 0xff123456.toInt())
                    val working = "Preparing original…"
                    val current = state().copy(working = working, palette = colors)
                    chrome.bind(current)
                    val title = requireNotNull(find(chrome, "File info")) as NativeText
                    val work = descendants(chrome).filterIsInstance<NativeText>().single { it.text.toString() == working }
                    val labels = listOf(title, work)
                    val surfaces = labels.map { dockContaining(chrome, it) as NativeSurface }
                    val backgrounds = surfaces.map { it.background }
                    val painted = surfaces.map { it.paintedTextSurface }
                    for (label in labels) assertEquals(colors.content, label.currentTextColor)
                    val textWrites = IntArray(labels.size)
                    labels.forEachIndexed { index, label -> label.doAfterTextChanged { textWrites[index]++ } }
                    repeat(3) { chrome.bind(current.copy(page = it)) }
                    assertArrayEquals("Updating the page must not rewrite the title or work label", intArrayOf(0, 0), textWrites)
                    // Fill, preset, geometry and owner stay equal. White requested ink requires
                    // correction; the next readable custom ink must then be preserved.
                    for (ink in listOf(Color.WHITE, 0xff003300.toInt())) {
                        chrome.bind(current.copy(palette = colors.copy(content = ink)))
                        for (index in labels.indices) {
                            val surface = surfaces[index]
                            val expected = textSurfaceForeground(painted[index], ink)
                            assertSame(backgrounds[index], surface.background)
                            assertEquals(Color.WHITE, surface.paintedFillColor)
                            assertEquals(painted[index], surface.paintedTextSurface)
                            if (ink == Color.WHITE) assertNotEquals("Exercise required ink correction", ink, expected)
                            else assertEquals("Preserve readable custom ink", ink, expected)
                            assertEquals("${labels[index].text} updates even without a new fill", expected, labels[index].currentTextColor)
                        }
                    }
                    assertSame(title, find(chrome, "File info"))
                    assertSame(work, descendants(chrome).filterIsInstance<NativeText>().single { it.text.toString() == working })
                    assertEquals("${current.title}, File info", title.contentDescription.toString())
                    assertEquals(working, work.text.toString())
                    assertArrayEquals("Palette changes must not rewrite unchanged labels", intArrayOf(0, 0), textWrites)
                    chrome.bind(current.copy(title = "Updated document", working = null))
                    assertSame(title, find(chrome, "File info"))
                    assertEquals("Updated document, File info", title.contentDescription.toString())
                    assertEquals("Updated document", title.text.toString())
                    assertEquals("", work.text.toString())
                    assertEquals(View.GONE, (work.parent as View).visibility)
                    assertArrayEquals("Real text changes write once to the retained labels", intArrayOf(1, 1), textWrites)
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun filenameGrainChangesOnlyNativeInkAndPreservesTheRawTitleAction() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val clicks = mutableListOf<Long>()
                val chrome = NativeDocumentChrome(activity, callbacks({ true }, {}).copy(info = { clicks.add(it) }))
                val root = FrameLayout(activity).apply {
                    isFocusableInTouchMode = true
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    addView(chrome)
                }
                val filename = "example-flow.mmd"
                val initial = state().copy(title = filename)
                fun bind(foreground: Float, paper: Boolean = false, raw: String = filename) {
                    val preset = NativeGrainPreset(backgroundGrain = if (paper) .5f else 0f, foregroundGrain = foreground)
                    val colors = palette.copy(paper = paper, colorScheme = palette.colorScheme.copy(surfacePreset = preset))
                    chrome.bind(initial.copy(title = raw, palette = colors))
                }
                fun layoutRoot() {
                    val width = activity.readerDp(400)
                    val height = activity.readerDp(580)
                    root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, width, height)
                }
                try {
                    bind(0f)
                    activity.setContentView(root)
                    assertTrue(root.requestFocus())
                    layoutRoot()
                    val title = requireNotNull(find(chrome, "File info")) as NativeText
                    val ripple = title.background
                    val layout = requireNotNull(title.layout)
                    val bounds = Rect(title.left, title.top, title.right, title.bottom)
                    val ink = title.currentTextColor
                    assertTrue(title.isShown && title.isFocusable && title.isClickable)
                    assertNull(title.transformationMethod)
                    assertEquals(filename, title.createAccessibilityNodeInfo().text.toString())
                    assertEquals(1, layout.lineCount)
                    assertEquals(0, layout.getEllipsisCount(0))
                    fun pixels(): IntArray {
                        val bitmap = Bitmap.createBitmap(title.width, title.height, Bitmap.Config.ARGB_8888)
                        try {
                            title.draw(Canvas(bitmap))
                            return IntArray(bitmap.width * bitmap.height).also {
                                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            }
                        } finally { bitmap.recycle() }
                    }
                    val flat = pixels()
                    bind(.5f)
                    assertSame(title, find(chrome, "File info"))
                    assertSame(layout, title.layout)
                    assertSame(ripple, title.background)
                    assertEquals(bounds, Rect(title.left, title.top, title.right, title.bottom))
                    assertEquals(ink, title.currentTextColor)
                    val grained = pixels()
                    val core = flat.indices.filter {
                        flat[it] == ink && Color.alpha(flat[it]) == 255 && Color.alpha(grained[it]) == 255
                    }
                    val rgbMask = 0x00ffffff
                    val texturedRgb = core.map { grained[it] and rgbMask }
                    assertTrue("Matched opaque glyph pixels must respond spatially", texturedRgb.toSet().size >= 2)
                    assertTrue("Grain must change the RGB of more than eight opaque glyph pixels",
                        texturedRgb.count { it != (ink and rgbMask) } > 8)
                    for (i in flat.indices) {
                        val alpha = Color.alpha(flat[i])
                        if (alpha == 0) assertEquals(0, grained[i])
                        else assertTrue(kotlin.math.abs(alpha - Color.alpha(grained[i])) <= 1)
                    }
                    bind(.5f, paper = true)
                    assertArrayEquals(grained, pixels())
                    bind(0f)
                    assertArrayEquals(flat, pixels())

                    val suffix = "مستند طويل ".repeat(80) + ".pdf"
                    val raw = "عنوان\r\n" + suffix
                    bind(0f, raw = raw)
                    layoutRoot()
                    assertSame(title, find(chrome, "$raw, File info"))
                    assertEquals("عنوان\uFEFF " + suffix, title.text.toString())
                    assertEquals(android.text.TextUtils.TruncateAt.MIDDLE, title.ellipsize)
                    assertEquals(1, title.layout.lineCount)
                    assertTrue(title.layout.getEllipsisCount(0) > 0)
                    val node = title.createAccessibilityNodeInfo()
                    assertEquals(android.widget.Button::class.java.name, node.className.toString())
                    assertEquals(raw, node.text.toString())
                    assertEquals("$raw, File info", node.contentDescription.toString())
                    assertTrue(title.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertEquals(listOf(initial.identity), clicks)
                } finally { chrome.dispose() }
            }
        }
    }

    @Test fun topChromePaintsSafeSideGuttersWithoutMovingHeaderOrFindControls() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario ->
            for (fontScale in listOf(1f, 2f)) for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                var ownedChrome: NativeDocumentChrome? = null
                var detachDrawObserver: (() -> Unit)? = null
                lateinit var hiddenSettled: () -> Boolean
                lateinit var assertHidden: () -> Unit
                var failure: Throwable? = null
                try {
                    scenario.onActivity { activity ->
                        val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { this.fontScale = fontScale })
                        val context = object : ContextWrapper(activity) { override fun getResources(): Resources = scaled.resources }
                        val documentColor = Color.rgb(23, 89, 137)
                        val root = FrameLayout(context).apply { setBackgroundColor(documentColor); layoutDirection = direction }
                        val chrome = NativeDocumentChrome(context, callbacks({ true }, {}))
                        ownedChrome = chrome
                        chrome.layoutDirection = direction
                        // Prime the fixed Material palette before attachment. This raster test varies only
                        // chrome visibility; the retained surface otherwise starts a separate color motion.
                        assertFalse(chrome.isAttachedToWindow)
                        chrome.bind(state())
                        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
                        activity.setContentView(root)
                        // This fixture is opaque white with document Paper off; foreground grain remains on.
                        val expectedStyle = NativeControlStyle(palette)
                        assertFalse(palette.paper)
                        assertEquals(Color.WHITE, expectedStyle.surface)
                        assertEquals(255, Color.alpha(expectedStyle.surface))
                        // Obtain the documented bounds from a separately configured foreground drawable.
                        // Do not draw it as a golden or derive expected bounds from the sampled pixels.
                        val expectedRange = smallthingz.ui.alldoc.AllDocAppearance.foregroundBackground(
                            expectedStyle.palette, expectedStyle.surface).paintedTextSurface
                        val darkest = (expectedRange ushr 32).toInt()
                        val lightest = expectedRange.toInt()
                        assertEquals(255, Color.alpha(darkest))
                        assertEquals(255, Color.alpha(lightest))
                        assertNotEquals("The window foreground must expose a non-flat grain range", darkest, lightest)
                        // The gutter backing is the sole childless direct NativeSurface; toolbar/dock
                        // surfaces host controls. Keep the retained owner throughout all transitions.
                        val gutterSurface = (0 until chrome.childCount).map { chrome.getChildAt(it) }
                            .filterIsInstance<NativeSurface>().single { it.childCount == 0 }
                        val width = dp(chrome, if (fontScale == 1f) 600 else 360)
                        val height = dp(chrome, 640)
                        var safe = Insets.of(dp(chrome, 17), dp(chrome, 13), dp(chrome, 29), dp(chrome, 11))
                        val insets = WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.systemBars(), safe)
                            .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars(), safe).build()
                        ViewCompat.dispatchApplyWindowInsets(chrome, insets)
                        fun layoutChrome(measuredWidth: Int = width) {
                            root.measure(View.MeasureSpec.makeMeasureSpec(measuredWidth, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                            root.layout(0, 0, measuredWidth, height)
                            assertEquals(measuredWidth, chrome.measuredWidth)
                            assertEquals(height, chrome.measuredHeight)
                        }
                        fun bounds(view: View): Rect = Rect().also {
                            view.getDrawingRect(it)
                            chrome.offsetDescendantRectToMyCoords(view, it)
                        }
                        fun assertEquivalentInsetsKeepBarsLaidOut(vararg bars: View) {
                            assertTrue("The sampled bars must be laid out before dispatch",
                                bars.all { it.isShown && it.isLaidOut && !it.isLayoutRequested })
                            ViewCompat.dispatchApplyWindowInsets(chrome, insets)
                            assertTrue("Equivalent insets must not request another bar layout",
                                bars.none { it.isLayoutRequested })
                        }
                        fun assertBarGeometry(bar: View, labels: List<String>) {
                            assertEquals(safe.left, bar.left)
                            assertEquals(width - safe.right, bar.right)
                            assertEquals(safe.top, bar.top)
                            assertEquals(bar.height, chrome.occupiedHeaderHeight)
                            assertEquals(bar.height, chrome.visibleOccupiedHeaderHeight)
                            val area = bounds(bar)
                            for (label in labels) {
                                val control = requireNotNull(find(chrome, label))
                                assertTrue("$label remains inside its inset bar", area.contains(bounds(control)))
                                assertEquals("$label touch width", dp(chrome, 48), control.width)
                                assertEquals("$label touch height", dp(chrome, 48), control.height)
                            }
                        }
                        fun assertPaint(bottom: Int, visible: Boolean) {
                            if (visible) {
                                assertTrue("The retained gutter owner is visible", gutterSurface.isShown)
                                assertEquals(expectedStyle.surface, gutterSurface.paintedFillColor)
                                assertEquals(expectedRange, gutterSurface.paintedTextSurface)
                                assertEquals(Rect(0, 0, width, bottom), bounds(gutterSurface))
                            } else {
                                assertFalse("Hidden chrome must relinquish its gutter backing", gutterSurface.isShown)
                            }
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                root.draw(Canvas(bitmap))
                                fun assertForegroundPixel(x: Int, y: Int) {
                                    val pixel = bitmap.getPixel(x, y)
                                    val label = "Side-safe band at $x,$y; font=$fontScale direction=$direction"
                                    assertEquals("$label remains opaque", 255, Color.alpha(pixel))
                                    for (shift in listOf(16, 8, 0)) {
                                        val channel = (pixel ushr shift) and 255
                                        val low = (darkest ushr shift) and 255
                                        val high = (lightest ushr shift) and 255
                                        assertTrue("$label channel $shift outside documented foreground bounds $low..$high: $channel",
                                            channel in low..high)
                                    }
                                    // Black/white grain over this fixture's white base stays neutral.
                                    assertEquals("$label red/green neutrality", Color.red(pixel), Color.green(pixel))
                                    assertEquals("$label green/blue neutrality", Color.green(pixel), Color.blue(pixel))
                                }
                                for (x in listOf(safe.left / 2, width - safe.right / 2)) {
                                    for (y in listOf(safe.top / 2, safe.top + 1, bottom - 1)) {
                                        if (visible) assertForegroundPixel(x, y)
                                        else assertEquals("Side-safe band at $x,$y; font=$fontScale direction=$direction",
                                            documentColor, bitmap.getPixel(x, y))
                                    }
                                    if (visible) {
                                        val observed = mutableSetOf<Int>()
                                        // Each side independently needs bounded, spatially varying paint;
                                        // a white or uniformly off-white fill must still fail this oracle.
                                        for (y in 0 until bottom) {
                                            assertForegroundPixel(x, y)
                                            observed.add(bitmap.getPixel(x, y))
                                        }
                                        assertTrue("Each visible side-safe band must contain foreground texture at x=$x",
                                            observed.size > 1)
                                    }
                                    assertEquals("The document remains exposed below the toolbar", documentColor,
                                        bitmap.getPixel(x, bottom + dp(chrome, 4)))
                                }
                            } finally { bitmap.recycle() }
                        }
                        fun assertFractionalTopPaint(bar: View, outgoing: Boolean) {
                            if (fontScale != 1f || direction != View.LAYOUT_DIRECTION_LTR) return
                            assertEquals("Backing must paint the settled opaque fixture fill", expectedStyle.surface,
                                gutterSurface.paintedFillColor)
                            assertEquals("Backing must paint the expected grain range", expectedRange,
                                gutterSurface.paintedTextSurface)
                            val barRange = when (bar) {
                                is NativeSurface -> {
                                    assertEquals("Header must paint the settled opaque fixture fill", expectedStyle.surface,
                                        bar.paintedFillColor)
                                    bar.paintedTextSurface
                                }
                                is NativeReaderFindBar -> checkNotNull(
                                    bar.background as? smallthingz.ui.graphics.NoiseDrawable).paintedTextSurface
                                else -> error("Expected an owned header or Find bar")
                            }
                            assertEquals("The sampled bar must paint the expected opaque grain range", expectedRange, barRange)
                            val barBounds = bounds(bar)
                            val backingBounds = bounds(gutterSurface)
                            val sampleInsideBar = barBounds.left + dp(chrome, 1)
                            val barY = barBounds.centerY()
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            // Each fresh fade delivers its initial half-alpha on the same draw.
                            // The separate endpoint check below still observes its own natural hide.
                            val barFade = ReaderChromeFadeAnimation(.5f, false) { 1f }
                            val backingFade = ReaderChromeFadeAnimation(.5f, false) { 1f }
                            try {
                                assertNull(bar.animation)
                                assertNull(gutterSurface.animation)
                                bar.startAnimation(barFade)
                                gutterSurface.startAnimation(backingFade)
                                if (outgoing) {
                                    bar.visibility = View.GONE
                                    gutterSurface.visibility = View.GONE
                                    layoutChrome()
                                    assertEquals(0, chrome.visibleOccupiedHeaderHeight)
                                    assertEquals(barBounds, bounds(bar))
                                    assertEquals(backingBounds, bounds(gutterSurface))
                                }
                                root.draw(Canvas(bitmap))
                                val barDraw = checkNotNull(barFade.lastDraw)
                                val backingDraw = checkNotNull(backingFade.lastDraw)
                                assertEquals(barDraw.timeMillis, backingDraw.timeMillis)
                                assertTrue(barDraw.running && backingDraw.running)
                                assertEquals(.5f, barDraw.alpha, .0001f)
                                assertEquals(.5f, backingDraw.alpha, .0001f)
                                val samples = mapOf(
                                    "bar fill" to (sampleInsideBar to barY),
                                    "left gutter" to (barBounds.left / 2 to barY),
                                    "right gutter" to ((barBounds.right + width) / 2 to barY),
                                    "status strip" to (sampleInsideBar to barBounds.top / 2),
                                )
                                for ((label, point) in samples) {
                                    val (x, y) = point
                                    val pixel = bitmap.getPixel(x, y)
                                    assertEquals("$label over the document is opaque", 255, Color.alpha(pixel))
                                    for (shift in listOf(16, 8, 0)) {
                                        val backdrop = (documentColor ushr shift) and 255
                                        val dark = (darkest ushr shift) and 255
                                        val light = (lightest ushr shift) and 255
                                        // Allow integer blending roundoff around one 50% grain-bounded fill.
                                        val low = (backdrop + dark) / 2 - 2
                                        val high = (backdrop + light + 1) / 2 + 2
                                        val channel = (pixel ushr shift) and 255
                                        assertTrue("$label channel $shift with outgoing=$outgoing: $channel outside $low..$high",
                                            channel in low..high)
                                    }
                                }
                                assertEquals(documentColor, bitmap.getPixel(sampleInsideBar, barBounds.bottom + dp(chrome, 4)))
                            } finally {
                                bitmap.recycle()
                                bar.clearAnimation()
                                gutterSurface.clearAnimation()
                                if (outgoing) {
                                    bar.visibility = View.VISIBLE
                                    gutterSurface.visibility = View.VISIBLE
                                    layoutChrome()
                                }
                            }
                        }
                        fun assertDeliveredTopTransitions(bar: View, labels: List<String>) {
                            if (fontScale != 1f || direction != View.LAYOUT_DIRECTION_LTR) return
                            val originalSafe = safe
                            val originalBar = bounds(bar)
                            val dock = dockContaining(chrome, requireNotNull(find(chrome, "Export")))
                            val originalDock = if (dock.isShown) bounds(dock) else null
                            // Hidden status maximum, visible status, physical cutout, visible caption.
                            for ((visibleTop, cutoutTop, caption) in listOf(
                                Triple(0, 0, false), Triple(13, 0, false),
                                Triple(0, 19, false), Triple(17, 0, true))) {
                                val type = if (caption) WindowInsetsCompat.Type.captionBar() else WindowInsetsCompat.Type.statusBars()
                                val visible = Insets.of(0, dp(chrome, visibleTop), 0, 0)
                                val cutout = Insets.of(0, dp(chrome, cutoutTop), 0, 0)
                                val delivered = WindowInsetsCompat.Builder()
                                    .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars(),
                                        Insets.of(safe.left, dp(chrome, 37), safe.right, safe.bottom))
                                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.NONE)
                                    .setVisible(WindowInsetsCompat.Type.systemBars(), false)
                                    .setInsets(type, visible).setVisible(type, visibleTop > 0)
                                    .setInsets(WindowInsetsCompat.Type.displayCutout(), cutout)
                                    .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout(), cutout).build()
                                safe = Insets.of(originalSafe.left, maxOf(visible.top, cutout.top), originalSafe.right, originalSafe.bottom)
                                ViewCompat.dispatchApplyWindowInsets(chrome, delivered)
                                layoutChrome()
                                assertBarGeometry(bar, labels)
                                assertEquals("Visibility changes only the top offset, not toolbar height", originalBar.height(), bar.height)
                                originalDock?.let { assertEquals("Stable side/bottom insets retain the dock bounds", it, bounds(dock)) }
                                assertPaint(bar.bottom, visible = true)
                            }
                            safe = originalSafe
                            ViewCompat.dispatchApplyWindowInsets(chrome, insets)
                            layoutChrome()
                            assertEquals(originalBar, bounds(bar))
                        }
                        layoutChrome()
                        val header = dockContaining(chrome, requireNotNull(find(chrome, "File info")))
                        assertBarGeometry(header, listOf("Home"))
                        val export = requireNotNull(find(chrome, "Export"))
                        val shownDock = dockContaining(chrome, export)
                        val dockTestWidth = dp(chrome, if (fontScale == 1f) 720 else 360)
                        val side = dp(chrome, 48)
                        for (leftInset in listOf(0, side)) {
                            val rightInset = side - leftInset
                            val sides = Insets.of(leftInset, safe.top, rightInset, safe.bottom)
                            val delivered = WindowInsetsCompat.Builder(insets)
                                .setInsets(WindowInsetsCompat.Type.systemBars(), sides)
                                .setInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars(), sides).build()
                            ViewCompat.dispatchApplyWindowInsets(chrome, delivered)
                            layoutChrome(dockTestWidth)
                            val gap = dp(chrome, 8)
                            val available = dockTestWidth - leftInset - rightInset - 2 * gap
                            val dockWidth = minOf(available, dp(chrome, 560))
                            val dockLeft = leftInset + gap + (available - dockWidth) / 2
                            assertEquals(dockLeft, shownDock.left)
                            assertEquals(dockLeft + dockWidth, shownDock.right)
                            assertEquals(height - safe.bottom - gap, shownDock.bottom)

                            val hit = Rect().also(export::getHitRect)
                            chrome.offsetDescendantRectToMyCoords(export.parent as View, hit)
                            val target = dp(chrome, 48)
                            val inner = dp(chrome, 4)
                            val exportLeft = if (direction == View.LAYOUT_DIRECTION_RTL) dockLeft + inner
                                else dockLeft + dockWidth - inner - target
                            assertEquals(exportLeft, hit.left)
                            assertEquals(exportLeft + target, hit.right)
                            assertEquals(target, hit.height())
                            assertTrue("The full Export hit target fits the inset dock", bounds(shownDock).contains(hit))
                        }
                        ViewCompat.dispatchApplyWindowInsets(chrome, insets)
                        layoutChrome()
                        assertEquivalentInsetsKeepBarsLaidOut(header, shownDock)
                        val originalHeader = bounds(header)
                        val originalHome = bounds(requireNotNull(find(chrome, "Home")))
                        assertPaint(header.bottom, visible = true)
                        assertDeliveredTopTransitions(header, listOf("Home"))

                        chrome.bind(state().copy(searching = true, query = "Normal", searchCount = "1 / 3", searchCanStep = true))
                        layoutChrome()
                        val findBar = dockContaining(chrome, requireNotNull(find(chrome, "Find in document")))
                        assertBarGeometry(findBar, listOf("Previous match", "Next match", "Close search"))
                        assertEquivalentInsetsKeepBarsLaidOut(findBar)
                        if (fontScale == 2f) assertTrue("The narrow large-text Find bar exercises its taller layout", findBar.height > originalHeader.height())
                        assertPaint(findBar.bottom, visible = true)
                        assertDeliveredTopTransitions(findBar, listOf("Previous match", "Next match", "Close search"))
                        assertFractionalTopPaint(findBar, outgoing = false)
                        if (fontScale == 2f) {
                            val naturalHeight = findBar.height
                            val editor = requireNotNull(find(chrome, "Find in document"))
                            val available = naturalHeight - dp(chrome, 16)
                            val imeBottom = height - safe.top - available
                            check(available >= dp(chrome, 48) && imeBottom > safe.bottom)
                            val withIme = WindowInsetsCompat.Builder(insets)
                                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                                .setVisible(WindowInsetsCompat.Type.ime(), true).build()
                            ViewCompat.dispatchApplyWindowInsets(chrome, withIme)
                            layoutChrome()
                            assertEquals("Find ends at the delivered IME edge", height - imeBottom, findBar.bottom)
                            assertEquals(available, chrome.visibleOccupiedHeaderHeight)
                            assertTrue(findBar.canScrollVertically(1) || findBar.canScrollVertically(-1))
                            ViewCompat.dispatchApplyWindowInsets(chrome, insets)
                            layoutChrome()
                            assertEquals(naturalHeight, findBar.height)
                            assertSame(editor, find(chrome, "Find in document"))
                        }


                        chrome.bind(state())
                        layoutChrome()
                        assertBarGeometry(header, listOf("Home"))
                        assertEquals(originalHeader, bounds(header))
                        assertEquals(originalHome, bounds(requireNotNull(find(chrome, "Home"))))
                        assertPaint(header.bottom, visible = true)
                        assertFractionalTopPaint(header, outgoing = true)
                        chrome.toggleFromDocumentTap(1)
                        // Retain the actual transition objects; elapsed time or GONE alone is not a painted endpoint.
                        val hideTransitions = listOf(gutterSurface, header, shownDock).map { bar ->
                            bar to requireNotNull(chrome.lastVisibilityTransition(bar))
                        }
                        fun endpointsDrawn(): Boolean = root.isAttachedToWindow && chrome.isAttachedToWindow &&
                            hideTransitions.all { (bar, transition) ->
                                bar.isAttachedToWindow && bar.visibility == View.GONE && !transition.shown &&
                                    chrome.lastVisibilityTransition(bar) === transition &&
                                    transition.matchesFadeEndpoint(bar.animation)
                            }
                        var normalDraws = 0
                        var endpointDraw = -1
                        val drawObserver = root.viewTreeObserver
                        val drawListener = android.view.ViewTreeObserver.OnDrawListener { normalDraws++ }
                        detachDrawObserver = {
                            if (drawObserver.isAlive) drawObserver.removeOnDrawListener(drawListener)
                            else root.viewTreeObserver.removeOnDrawListener(drawListener)
                        }
                        drawObserver.addOnDrawListener(drawListener)
                        hiddenSettled = {
                            val endpoints = endpointsDrawn()
                            if (!endpoints) endpointDraw = -1
                            else if (endpointDraw < 0) endpointDraw = normalDraws
                            // Observe a later normal traversal after the endpoint was delivered. No manual draw,
                            // getTransformation call, duration override, or animation cancellation occurs here.
                            val settled = endpoints && normalDraws > endpointDraw &&
                                !root.isLayoutRequested && !chrome.isLayoutRequested
                            root.postInvalidateOnAnimation()
                            settled
                        }
                        assertHidden = {
                            assertTrue("The original hide transitions reached their drawn endpoints", endpointsDrawn())
                            assertTrue("A normal frame followed the drawn hide endpoints", normalDraws > endpointDraw)
                            // Restore the same synthetic test dimensions after the intervening window traversals.
                            // This does not rebind chrome or change its transition/animation ownership.
                            layoutChrome()
                            assertEquals(0, chrome.visibleOccupiedHeaderHeight)
                            assertFalse(header.isShown || findBar.isShown)
                            assertPaint(originalHeader.bottom, visible = false)
                        }
                        root.postInvalidateOnAnimation()
                    }
                    // The existing bounded waiter runs off the Activity callback and only observes
                    // normal frames plus the maintained draw-endpoint predicate on the UI thread.
                    awaitUi("hidden gutter fade and following frame; font=$fontScale direction=$direction") {
                        hiddenSettled()
                    }
                    scenario.onActivity { assertHidden() }
                } catch (caught: Throwable) {
                    failure = caught
                    throw caught
                } finally {
                    try {
                        scenario.onActivity {
                            try { detachDrawObserver?.invoke() } finally { ownedChrome?.dispose() }
                        }
                    } catch (cleanup: Throwable) {
                        val primary = failure
                        if (primary == null) throw cleanup
                        if (primary !== cleanup) primary.addSuppressed(cleanup)
                    }
                }
            }
        }
    }

    @Test fun tapAndAccessibilityToggleChromeAndExportRemainsInBottomDock() {
        awaitReaderArtworkTexture()
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var area: View
            lateinit var root: FrameLayout
            lateinit var export: View
            lateinit var dock: View
            val exports = mutableListOf<Long>()
            var held = false
            var chromeCreated = false
            var failure: Throwable? = null
            var downTime = 0L
            val frames = mutableListOf<Bitmap>()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val nonce = InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce")
                ?: java.util.UUID.randomUUID().toString().replace("-", "")
            require(nonce.matches(Regex("[a-f0-9]{32}"))) { "alldocEvidenceNonce must be 32 lowercase hex characters" }
            val evidence = java.io.File(instrumentation.targetContext.cacheDir,
                "bottom-dock-pressed-$nonce").apply { check(mkdirs()) }
            instrumentation.sendStatus(0, Bundle().apply { putString("bottomDockEvidence", evidence.absolutePath) })
            fun rect(view: View): Rect {
                val xy = IntArray(2); view.getLocationInWindow(xy)
                return Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
            }
            fun pointer(action: Int) {
                val button = rect(export); val origin = rect(root)
                val properties = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                val coordinates = MotionEvent.PointerCoords().apply {
                    x = button.exactCenterX() - origin.left; y = button.exactCenterY() - origin.top
                    pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                    size = 1f
                }
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                    arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { assertTrue("Dock must consume the pointer", root.dispatchTouchEvent(event)) }
                finally { event.recycle() }
            }
            try {
                scenario.onActivity { activity ->
                    chrome = NativeDocumentChrome(activity, callbacks({ true }, { exports.add(it) }))
                    chromeCreated = true
                    area = View(activity)
                    root = FrameLayout(activity).apply { isFocusableInTouchMode = true }
                    root.addView(area); root.addView(chrome)
                    activity.setContentView(root)
                    chrome.bind(state().copy(palette = NativeReaderTheme.palette(activity,
                        AppAppearance(AppTheme.DARK, paper = false, tint = false))))
                    chrome.setReadingArea(area)
                    export = requireNotNull(find(chrome, "Export"))
                    dock = dockContaining(chrome, export)
                    root.requestFocusFromTouch()
                    assertEquals(Gravity.BOTTOM, (dock.layoutParams as FrameLayout.LayoutParams).gravity and Gravity.VERTICAL_GRAVITY_MASK)
                }
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    awaitUi("mounted, focused dock") {
                        root.isAttachedToWindow && root.hasWindowFocus() && root.isHardwareAccelerated &&
                            !root.isLayoutRequested && !dock.isLayoutRequested && export.isShown && export.width > 0
                    }
                    lateinit var geometry: Pair<Rect, Rect>
                    var density = 0f
                    var requireIdleState = true
                    var idleFocus: View? = null
                    var idleHovered = false
                    scenario.onActivity {
                        geometry = rect(dock) to rect(export)
                        density = root.resources.displayMetrics.density
                        assertTrue("Export touch width >=48dp", export.width + 0.5f >= 48f * density)
                        assertTrue("Export touch height >=48dp", export.height + 0.5f >= 48f * density)
                        assertTrue(geometry.first.contains(geometry.second))
                        idleFocus = root.findFocus()
                        idleHovered = export.isHovered
                        assertFalse("Baseline must not own a press", export.isPressed)
                    }
                    fun capture(phase: String, deadline: Long): Bitmap = copyOwnedCommittedReaderWindow(
                        scenario, root, phase, bounds = { it.first }, deadline = deadline) {
                        val current = rect(dock) to rect(export)
                        if (!root.hasWindowFocus() || root.isLayoutRequested || chrome.currentDialog != null ||
                            !export.isShown || current != geometry ||
                            requireIdleState && (root.findFocus() !== idleFocus ||
                                export.isHovered != idleHovered || export.isPressed)) null else current
                    }.also { frames.add(it) }
                    fun save(name: String, bitmap: Bitmap) {
                        java.io.File(evidence, "$name.png").outputStream().use {
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                    }
                    val settleDeadline = SystemClock.uptimeMillis() + 5_000
                    var baseline = capture("dock-before", settleDeadline)
                    while (true) {
                        val next = capture("dock-before-confirm", settleDeadline)
                        val same = next.sameAs(baseline)
                        frames.remove(baseline); baseline.recycle()
                        baseline = next
                        if (same) break
                        assertTrue("Dock must settle before pointer down", SystemClock.uptimeMillis() < settleDeadline)
                    }
                    save("before", baseline)
                    val button = Rect(geometry.second).apply { offset(-geometry.first.left, -geometry.first.top) }
                    // Symmetric pairs at equal radius above the 24dp icon: radial press ink cancels,
                    // but spatial grain differences survive. This uses this window's baseline, no golden.
                    val pairs = buildList {
                        for (y in button.top + (7 * density).toInt() until button.top + (10 * density).toInt()) {
                            for (x in button.centerX() - (5 * density).toInt() until button.centerX()) {
                                val mirror = button.left + button.right - 1 - x
                                if (kotlin.math.abs(Color.red(baseline.getPixel(x, y)) - Color.red(baseline.getPixel(mirror, y))) >= 2)
                                    add(Triple(x, mirror, y))
                            }
                        }
                    }
                    assertTrue("Baseline must expose measurable foreground grain", pairs.size >= 8)
                    scenario.onActivity {
                        assertTrue(exports.isEmpty())
                        assertFalse("Baseline must not own a press", export.isPressed)
                        assertSame("Pointer down keeps the captured baseline focus owner", idleFocus, root.findFocus())
                        assertEquals("Pointer down keeps captured baseline hover state", idleHovered, export.isHovered)
                        requireIdleState = false
                        downTime = SystemClock.uptimeMillis(); held = true
                        pointer(MotionEvent.ACTION_DOWN); assertTrue("Down must not activate Export", exports.isEmpty())
                    }
                    val radius = minOf(button.width(), button.height()) / 2f
                    val edge = (0 until 8).map { index ->
                        val angle = index * Math.PI / 4
                        (button.exactCenterX() + (radius - 1.5f) * kotlin.math.cos(angle)).toInt() to
                            (button.exactCenterY() + (radius - 1.5f) * kotlin.math.sin(angle)).toInt()
                    }
                    fun assertContained(bitmap: Bitmap, phase: String = "held") {
                        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                            if (baseline.getPixel(x, y) == bitmap.getPixel(x, y)) continue
                            val dx = x + 0.5f - button.exactCenterX(); val dy = y + 0.5f - button.exactCenterY()
                            // One physical pixel allows edge antialiasing; neighbors have no allowance.
                            if (!button.contains(x, y) || dx * dx + dy * dy > (radius + 1f) * (radius + 1f)) {
                                save("$phase-failed-containment", bitmap)
                                fail("$phase feedback escaped Export's rounded touch surface at $x,$y")
                            }
                        }
                    }
                    val pressDeadline = SystemClock.uptimeMillis() + 3_000
                    var previous: Bitmap? = null
                    var stableEdgeFrames = 0
                    lateinit var pressed: Bitmap
                    while (true) {
                        assertTrue("Held feedback must reach the edge and settle", SystemClock.uptimeMillis() < pressDeadline)
                        val current = capture("dock-held", pressDeadline)
                        assertContained(current)
                        val edgeCovered = edge.all { (x, y) -> current.getPixel(x, y) != baseline.getPixel(x, y) }
                        stableEdgeFrames = if (edgeCovered && previous?.sameAs(current) == true) stableEdgeFrames + 1 else 0
                        previous?.let { frames.remove(it); it.recycle() }
                        previous = current
                        if (stableEdgeFrames >= 2) { pressed = current; break }
                    }
                    save("held", pressed)
                    val coveredPairs = pairs.filter { (x, mirror, y) ->
                        pressed.getPixel(x, y) != baseline.getPixel(x, y) &&
                            pressed.getPixel(mirror, y) != baseline.getPixel(mirror, y)
                    }
                    assertTrue("Feedback must cover enough measurable grain pairs", coveredPairs.size >= 8)
                    val retained = coveredPairs.count { (x, mirror, y) ->
                        val before = Color.red(baseline.getPixel(x, y)) - Color.red(baseline.getPixel(mirror, y))
                        val during = Color.red(pressed.getPixel(x, y)) - Color.red(pressed.getPixel(mirror, y))
                        before * during > 0
                    }
                    assertTrue("Pressed foreground must retain baseline grain polarity: $retained/${coveredPairs.size}",
                        retained * 4 >= coveredPairs.size * 3)
                    scenario.onActivity {
                        assertTrue("Held pointer must not activate Export", exports.isEmpty())
                        pointer(MotionEvent.ACTION_UP); held = false
                        assertEquals("Release activates exactly once", listOf(1L), exports)
                        assertSame("Release keeps the baseline focus owner", idleFocus, root.findFocus())
                        assertEquals("Release keeps baseline hover state", idleHovered, export.isHovered)
                        requireIdleState = true
                    }
                    // Same fixture, same state, same pre-press reference: no golden or new gesture.
                    // Keep the existing release budget; capture requires a fresh committed frame.
                    val releaseDeadline = SystemClock.uptimeMillis() + 3_000
                    var consecutiveBaselineFrames = 0
                    var lastRelease: Bitmap? = null
                    while (consecutiveBaselineFrames < 2) {
                        assertTrue("Released feedback must return to the pre-press appearance",
                            SystemClock.uptimeMillis() < releaseDeadline)
                        val current = capture("dock-released-settling", releaseDeadline)
                        assertContained(current, "released")
                        consecutiveBaselineFrames = if (current.sameAs(baseline)) consecutiveBaselineFrames + 1 else 0
                        lastRelease?.let { frames.remove(it); it.recycle() }
                        lastRelease = current
                    }
                    save("released", requireNotNull(lastRelease))
                    instrumentation.sendStatus(0, Bundle().apply {
                        putInt("bottomDockReleaseConsecutiveBaselineFrames", consecutiveBaselineFrames)
                    })
                    instrumentation.waitForIdleSync()
                } else {
                    // Preserve this existing selector's API28 structural coverage; no pixel claim there.
                    scenario.onActivity { assertTrue(export.performClick()) }
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("bottomDockPixelEvidence", "NOT_CAPTURED_API28_LEGACY_STRUCTURAL_ONLY")
                    })
                }
                scenario.onActivity { activity ->
                    assertEquals("No duplicate activation after release", listOf(1L), exports)
                    chrome.toggleFromDocumentTap(1)
                    assertEquals(View.GONE, dock.visibility)
                    val saved = Bundle().also(chrome::saveState)
                    val restored = NativeDocumentChrome(activity, callbacks({ true }, {}), saved)
                    restored.bind(state())
                    val restoredDock = dockContaining(restored, requireNotNull(find(restored, "Export")))
                    assertEquals("Hidden controls survive recreation", View.GONE, restoredDock.visibility)
                    restored.dispose()
                    val action = area.createAccessibilityNodeInfo().actionList.single { it.label == "Show reading controls" }
                    assertTrue(ViewCompat.performAccessibilityAction(area, action.id, Bundle()))
                    assertEquals(View.VISIBLE, dock.visibility)
                    chrome.toggleFromDocumentTap(1)
                    assertEquals(View.GONE, dock.visibility)
                    assertTrue(chrome.revealForKeyboard(1, reverse = false))
                    assertEquals(View.VISIBLE, dock.visibility)

                    chrome.restoreState(saved)
                    assertEquals("Restoring hidden controls updates the existing reading area", View.GONE, dock.visibility)
                    val restoredActions = area.createAccessibilityNodeInfo().actionList
                    assertFalse(restoredActions.any { it.label == "Hide reading controls" })
                    val showRestored = restoredActions.single { it.label == "Show reading controls" }
                    assertTrue(ViewCompat.performAccessibilityAction(area, showRestored.id, Bundle()))
                    assertEquals(View.VISIBLE, dock.visibility)

                    chrome.toggleFromDocumentTap(1)
                    chrome.bind(state(2))
                    assertEquals("A new document reveals its controls", View.VISIBLE, dock.visibility)
                    val newDocumentActions = area.createAccessibilityNodeInfo().actionList
                    assertFalse(newDocumentActions.any { it.label == "Show reading controls" })
                    val hideNewDocument = newDocumentActions.single { it.label == "Hide reading controls" }
                    assertTrue(ViewCompat.performAccessibilityAction(area, hideNewDocument.id, Bundle()))
                    assertEquals("The newly labelled action applies to the current document", View.GONE, dock.visibility)
                }
            } catch (problem: Throwable) {
                failure = problem
                runCatching {
                    frames.lastOrNull()?.let { last ->
                        java.io.File(evidence, "last-capture-on-failure.png").outputStream().use {
                            check(last.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                    }
                }.exceptionOrNull()?.let(problem::addSuppressed)
                throw problem
            } finally {
                val cleanup = runCatching {
                    scenario.onActivity {
                        try { if (held) pointer(MotionEvent.ACTION_CANCEL) }
                        finally { if (chromeCreated) chrome.dispose() }
                    }
                }.exceptionOrNull()
                frames.forEach { it.recycle() }
                if (cleanup != null) {
                    if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    @Test fun readingViewUsesTitlelessSharedSheetAndCurrentChoiceDismissesWithoutModelChange() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            val pages = mutableListOf<Pair<Long, Boolean>>()
            val texts = mutableListOf<Long>()
            var rebindAcceptedPage = false
            lateinit var acceptedState: Bundle
            scenario.onActivity { activity ->
                chrome = NativeDocumentChrome(activity, callbacks({ true }, {}).copy(
                    pageView = { id, horizontal ->
                        pages += id to horizontal
                        if (rebindAcceptedPage) {
                            acceptedState = Bundle().also(chrome::saveState)
                            // A surface change can temporarily cover the chrome before OnDismiss drains.
                            chrome.bind(state(id).copy(active = false, horizontal = horizontal))
                            chrome.bind(state(id).copy(horizontal = horizontal))
                        }
                    }, textView = { texts += it }))
                activity.setContentView(chrome)
            }
            try {
                awaitUi("attached reading chrome") { chrome.isAttachedToWindow && chrome.isShown && chrome.width > 0 }
                for ((document, selected) in listOf(state() to "0", state().copy(horizontal = true) to "1",
                    state().copy(textMode = true) to "2")) {
                    scenario.onActivity {
                        chrome.bind(document)
                        assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                    }
                    awaitUi("attached reading-view sheet") { sheetReady(chrome) }
                    scenario.onActivity {
                        val sheet = requireNotNull(chrome.currentDialog)
                        assertTrue("Reading modes use the shared action sheet", sheet is NativeActionSheet)
                        val panel = modalContent(chrome, sheet)
                        assertTrue(sheet.isShowing && panel.isAttachedToWindow && panel.isShown)
                        assertTrue("Sheet body has completed layout", panel.width > 0 && panel.height > 0)
                        assertEquals("Reading view", panel.accessibilityPaneTitle?.toString())
                        val choices = descendants(panel).filterIsInstance<NativeSegmentedChoice>().single()
                        val bodyScroll = descendants(panel).filterIsInstance<NativeVerticalViewport>().single()
                        assertTrue("The official sheet owns the bounded choice viewport", choices in descendants(bodyScroll))
                        val close = requireNotNull(find(panel, panel.context.getString(smallthingz.ui.R.string.close_sheet)))
                        assertTrue("The official Close action is visible", close.isShown)
                        assertEquals(selected, choices.selectedId)
                        val current = requireNotNull(choices.choiceView(selected))
                        assertTrue(current.isChecked)
                        assertTrue(current.performClick())
                        assertFalse("Tapping the current mode dismisses the chooser", sheet.isShowing)
                    }
                    // Dialog delivers OnDismissListener through the main queue.
                    awaitUi("reading-view dismissal callback") { chrome.currentDialog == null }
                    scenario.onActivity { assertNull(chrome.currentDialog) }
                }
                scenario.onActivity {
                    assertTrue("Unchanged choices never mutate reading mode", pages.isEmpty() && texts.isEmpty())
                    chrome.bind(state())
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                }
                awaitUi("attached reading-view sheet") { sheetReady(chrome) }
                scenario.onActivity {
                    val sheet = requireNotNull(chrome.currentDialog)
                    val choices = descendants(modalContent(chrome, sheet)).filterIsInstance<NativeSegmentedChoice>().single()
                    val present = requireNotNull(choices.choiceView("1"))
                    assertEquals("Present view", present.contentDescription)
                    val normal = requireNotNull(choices.choiceView("0"))
                    val text = requireNotNull(choices.choiceView("2"))
                    assertTrue(normal.requestFocusFromTouch())
                    fun moveFocus(code: Int, target: View) {
                        val decor = requireNotNull(sheet.window).decorView
                        assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                        assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                        assertTrue("Navigation moves actual focus", target.hasFocus())
                        assertEquals("Focus navigation does not select a reading mode", "0", choices.selectedId)
                        assertTrue(normal.isChecked)
                        assertTrue("Focus navigation does not dispatch model changes", pages.isEmpty() && texts.isEmpty())
                        assertSame(sheet, chrome.currentDialog)
                        assertTrue("Focus navigation keeps the chooser open", sheet.isShowing)
                    }
                    moveFocus(if (choices.layoutDirection == View.LAYOUT_DIRECTION_RTL) KeyEvent.KEYCODE_DPAD_LEFT
                        else KeyEvent.KEYCODE_DPAD_RIGHT, present)
                    moveFocus(KeyEvent.KEYCODE_MOVE_END, text)
                    moveFocus(KeyEvent.KEYCODE_MOVE_HOME, normal)
                    assertTrue(present.performClick())
                    assertEquals(listOf(1L to true), pages)
                    assertTrue(texts.isEmpty())
                    assertFalse(sheet.isShowing)
                }
                awaitUi("clicked choice dismissal") { chrome.currentDialog == null }
                scenario.onActivity {
                    chrome.bind(state())
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                }
                awaitUi("reading-view sheet for explicit keyboard activation") { sheetReady(chrome) }
                scenario.onActivity {
                    val sheet = requireNotNull(chrome.currentDialog)
                    val choices = descendants(modalContent(chrome, sheet)).filterIsInstance<NativeSegmentedChoice>().single()
                    val text = requireNotNull(choices.choiceView("2"))
                    assertTrue(text.requestFocusFromTouch())
                    assertEquals("Focus alone keeps Normal selected", "0", choices.selectedId)
                    assertTrue(texts.isEmpty())
                    val decor = requireNotNull(sheet.window).decorView
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                    assertTrue("Enter down waits for explicit activation", texts.isEmpty())
                    assertEquals("Enter down does not select prematurely", "0", choices.selectedId)
                    assertTrue("Enter down keeps the chooser open", sheet.isShowing)
                    assertTrue(decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                    assertEquals(listOf(1L), texts)
                    assertEquals(listOf(1L to true), pages)
                    assertFalse("Enter commits the choice and closes the chooser", sheet.isShowing)
                }
                scenario.onActivity {
                    rebindAcceptedPage = true
                    chrome.bind(state().copy(horizontal = true))
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                }
                awaitUi("Present-to-Normal chooser") { sheetReady(chrome) }
                lateinit var retainedNormal: View
                scenario.onActivity {
                    val sheet = requireNotNull(chrome.currentDialog)
                    val choices = descendants(modalContent(chrome, sheet)).filterIsInstance<NativeSegmentedChoice>().single()
                    retainedNormal = requireNotNull(choices.choiceView("0"))
                    assertTrue(retainedNormal.performClick())
                    assertEquals(listOf(1L to true, 1L to false), pages)
                    assertFalse("Accepted mode dismisses its original window", sheet.isShowing)
                    assertNull("The callback cannot save an already accepted chooser", acceptedState.getString("readerChromeDialog"))
                    assertNull(acceptedState.getString("readerChromeJumpDraft"))
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertNull("The inactive-to-active rebind must not reopen the accepted chooser", chrome.currentDialog)
                    retainedNormal.performClick()
                    assertEquals("Retained activation cannot commit twice", listOf(1L to true, 1L to false), pages)
                    chrome.dispose()
                    chrome = NativeDocumentChrome(activity, callbacks({ true }, {}), acceptedState)
                    activity.setContentView(chrome)
                    chrome.bind(state())
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    assertNull("Recreation from callback-time state keeps the accepted chooser closed", chrome.currentDialog)
                    assertNull(Bundle().also(chrome::saveState).getString("readerChromeDialog"))
                }
            } finally { scenario.onActivity { chrome.dispose() } }
        }
    }

    @Test fun retainedReadingChoiceCannotDismissOrMutateTheNextDocumentsSheet() {
        launchReaderTestActivity().use { scenario ->
            var currentIdentity = 1L
            val texts = mutableListOf<Long>()
            lateinit var chrome: NativeDocumentChrome
            lateinit var retainedTextChoice: View
            lateinit var next: ComponentDialog
            scenario.onActivity { activity ->
                chrome = NativeDocumentChrome(activity, callbacks({ it == currentIdentity }, {}).copy(textView = { texts += it }))
                activity.setContentView(chrome)
                chrome.bind(state())
            }
            try {
                awaitUi("attached reading chrome") { chrome.isAttachedToWindow && chrome.isShown && chrome.width > 0 }
                scenario.onActivity {
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                }
                awaitUi("original reading-view sheet") { sheetReady(chrome) }
                scenario.onActivity {
                    val previous = requireNotNull(chrome.currentDialog)
                    val oldChoices = descendants(modalContent(chrome, previous)).filterIsInstance<NativeSegmentedChoice>().single()
                    retainedTextChoice = requireNotNull(oldChoices.choiceView("2"))
                    currentIdentity = 2L
                    chrome.bind(state(2L))
                    assertFalse(previous.isShowing)
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                    next = requireNotNull(chrome.currentDialog)
                }
                awaitUi("replacement reading-view sheet") { chrome.currentDialog === next && sheetReady(chrome) }
                scenario.onActivity {
                    assertSame("Previous queued dismissal cannot clear the new sheet", next, chrome.currentDialog)
                    assertTrue(next.isShowing && modalContent(chrome, next).isAttachedToWindow && modalContent(chrome, next).isShown)
                    assertFalse("Retired semantic choice rejects activation", retainedTextChoice.performClick())
                    assertTrue("A stale semantic choice cannot mutate the new document", texts.isEmpty())
                    assertSame("A stale choice cannot replace the current chooser", next, chrome.currentDialog)
                    assertTrue("A stale choice cannot dismiss the current chooser", next.isShowing)
                    val choices = descendants(modalContent(chrome, next)).filterIsInstance<NativeSegmentedChoice>().single()
                    assertTrue(requireNotNull(choices.choiceView("2")).performClick())
                    assertEquals(listOf(2L), texts)
                    assertFalse(next.isShowing)
                }
            } finally { scenario.onActivity { chrome.dispose() } }
        }
    }

    @Test fun readingViewDismissalReturnsFocusOnlyToTheOriginatingDocumentBinding() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val queue = Handler(Looper.getMainLooper())
        data class Dismissal(val name: String, val rebinds: List<Long> = emptyList(), val newerFocus: Boolean = false,
            val cover: Boolean = false, val supersede: Boolean = false)
        val cases = listOf(
            Dismissal("same document"),
            Dismissal("replacement document", listOf(2L)),
            Dismissal("return to the original identity", listOf(2L, 1L)),
            Dismissal("replacement with focus", listOf(2L), newerFocus = true),
            Dismissal("two accepted sheets on the same document", supersede = true),
            Dismissal("cover and uncover the same document", cover = true),
        )
        launchReaderTestActivity().use { scenario ->
            var originalTouchMode = true
            var identity = 1L
            val textSelections = mutableListOf<Long>()
            lateinit var chrome: NativeDocumentChrome
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                originalTouchMode = decor.isInTouchMode
                decor.isFocusable = false
                chrome = NativeDocumentChrome(activity, callbacks({ it == identity }, {}).copy(textView = { textSelections += it }))
                // Suppress framework focus search and default restoration. Direct child requests still work.
                val host = object : FrameLayout(activity) {
                    override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: Rect?) = false
                    override fun restoreDefaultFocus() = false
                    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) = Unit
                }.apply { isFocusable = false }
                host.addView(chrome, FrameLayout.LayoutParams(-1, -1))
                activity.setContentView(host)
                chrome.bind(state(identity))
            }
            try {
                instrumentation.setInTouchMode(false)
                for (case in cases) {
                    val sameDocumentEscape = case.rebinds.isEmpty() && !case.cover && !case.supersede
                    awaitUi("Reading view opener in keyboard mode") {
                        chrome.hasWindowFocus() && !chrome.isInTouchMode && !chrome.isLayoutRequested &&
                            find(chrome, "Reading view")?.let { it.isShown && it.width > 0 && it.height > 0 } == true
                    }
                    lateinit var opener: View
                    scenario.onActivity {
                        identity = 1L
                        chrome.bind(state(identity))
                        opener = requireNotNull(find(chrome, "Reading view"))
                        assertTrue(opener.requestFocus())
                        assertTrue(opener.performClick())
                    }
                    awaitUi("Reading view sheet for ${case.name}") { sheetReady(chrome) }
                    val observations = mutableListOf<Result<Unit>>()
                    lateinit var originalSheet: ComponentDialog
                    scenario.onActivity {
                        val sheet = requireNotNull(chrome.currentDialog)
                        originalSheet = sheet
                        val content = modalContent(chrome, sheet)
                        if (sameDocumentEscape) {
                            chrome.bind(state(identity))
                            assertSame("A same-document bind keeps the original chooser", sheet, chrome.currentDialog)
                            assertTrue("The original chooser stays attached and showing",
                                sheet.isShowing && content.isAttachedToWindow && content.isShown)
                        }
                        val choices = descendants(content).filterIsInstance<NativeSegmentedChoice>().single()
                        val root = chrome.rootView
                        root.findFocus()?.clearFocus()
                        assertNull("${case.name}: host focus must start vacant", root.findFocus())
                        val alreadyFocused = if (case.newerFocus) requireNotNull(find(chrome, "Export")) else null

                        // Dialog posts its dismiss listener. Bracket it on the same looper, after the bind(s).
                        assertTrue(queue.post {
                            observations += runCatching {
                                assertEquals(case.rebinds.lastOrNull() ?: 1L, identity)
                                assertFalse(chrome.isInTouchMode)
                                assertSame(opener, find(chrome, "Reading view"))
                                assertTrue(opener.isShown && opener.isEnabled && opener.isFocusable)
                                assertSame("${case.name}: focus before the dismiss listener", alreadyFocused, root.findFocus())
                                assertSame(if (sameDocumentEscape) sheet else null, chrome.currentDialog)
                                assertTrue("The old choices have not reached listener retirement", choices.isEnabled)
                            }
                        })
                        fun observeRetirement(retired: NativeSegmentedChoice, expected: View?,
                            successor: NativeSegmentedChoice? = null) {
                            assertTrue(queue.post {
                                observations += runCatching {
                                    assertFalse("The chooser must retire in every case", retired.isEnabled)
                                    if (successor != null) assertTrue("The successor listener has not run yet", successor.isEnabled)
                                    assertNull(chrome.currentDialog)
                                    assertSame("${case.name}: focus after the dismiss listener", expected, root.findFocus())
                                }
                            })
                        }
                        when {
                            sameDocumentEscape -> {
                                assertTrue(sheet.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
                                assertTrue(sheet.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)))
                                observeRetirement(choices, opener)
                            }
                            case.cover -> {
                                chrome.bind(state(identity).copy(active = false))
                                // Observe the old listener before reactivation's queued restoration.
                                observeRetirement(choices, null)
                                chrome.bind(state(identity))
                                root.findFocus()?.clearFocus()
                                assertNull("Cover/uncover must leave the keyboard host vacant before dispatch", root.findFocus())
                            }
                            case.supersede -> {
                                assertTrue(requireNotNull(choices.choiceView("2")).performClick())
                                assertTrue(opener.performClick())
                                val successor = requireNotNull(chrome.currentDialog)
                                assertNotSame(sheet, successor)
                                assertTrue(successor.isShowing)
                                val successorChoices = descendants(modalContent(chrome, successor))
                                    .filterIsInstance<NativeSegmentedChoice>().single()
                                val successorChoice = requireNotNull(successorChoices.choiceView("2"))
                                assertTrue(successorChoices.isEnabled && successorChoice.isEnabled)
                                observeRetirement(choices, null, successorChoices)
                                assertTrue(successorChoice.performClick())
                                assertEquals(listOf(identity, identity), textSelections)
                                assertFalse(successor.isShowing)
                                observeRetirement(successorChoices, opener)
                            }
                            else -> {
                                for (replacement in case.rebinds) {
                                    identity = replacement
                                    chrome.bind(state(identity))
                                }
                                if (alreadyFocused != null) assertTrue(alreadyFocused.requestFocus())
                                observeRetirement(choices, alreadyFocused)
                            }
                        }
                        assertFalse(sheet.isShowing)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals("All dismiss observations must run for ${case.name}",
                            if (case.supersede) 3 else 2, observations.size)
                        observations.forEach { it.getOrThrow() }
                    }
                    if (case.cover) awaitUi("distinct chooser restored after cover") {
                        chrome.currentDialog !== originalSheet && sheetReady(chrome)
                    }
                }
            } finally {
                try { scenario.onActivity { chrome.dispose() } }
                finally { instrumentation.setInTouchMode(originalTouchMode) }
            }
        }
    }

    @Test fun staleIdentityAndDisposedChromeCannotDispatchActions() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val exports = mutableListOf<Long>()
                var current = 1L
                val chrome = NativeDocumentChrome(activity, callbacks({ it == current }, { exports.add(it) }))
                activity.setContentView(chrome)
                chrome.bind(state())
                val export = requireNotNull(find(chrome, "Export"))
                fun key(action: Int, downTime: Long) =
                    KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_ENTER, 0)
                assertTrue(export.requestFocusFromTouch())
                val retiredDown = SystemClock.uptimeMillis()
                assertTrue(export.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, retiredDown)))
                current = 2
                export.performClick()
                chrome.toggleFromDocumentTap(1)
                val saved = Bundle().also(chrome::saveState)
                assertTrue(saved.getBoolean("readerChromeShown"))
                assertTrue(exports.isEmpty())
                chrome.bind(state(2))
                assertSame("The document rebind retains the command view", export, find(chrome, "Export"))
                assertTrue("Retiring input preserves keyboard focus", export.hasFocus())
                export.dispatchKeyEvent(key(KeyEvent.ACTION_UP, retiredDown))
                assertTrue("A held key must not export the replacement document", exports.isEmpty())
                val freshDown = SystemClock.uptimeMillis()
                assertTrue(export.dispatchKeyEvent(key(KeyEvent.ACTION_DOWN, freshDown)))
                assertTrue(export.dispatchKeyEvent(key(KeyEvent.ACTION_UP, freshDown)))
                assertEquals(listOf(2L), exports)
                chrome.dispose()
                export.performClick()
                assertEquals(listOf(2L), exports)
            }
        }
    }

    @Test fun jumpDialogRestoresAndIsDiscardedWhenDocumentChanges() {
        launchReaderTestActivity().use { scenario ->
            lateinit var restored: NativeDocumentChrome
            scenario.onActivity { activity ->
                val original = NativeDocumentChrome(activity, callbacks({ true }, {}))
                activity.setContentView(original)
                original.bind(state())
                assertTrue(requireNotNull(find(original, "Jump to page")).performClick())
                val saved = Bundle().also(original::saveState)
                assertEquals("jump", saved.getString("readerChromeDialog"))
                original.dispose()
                restored = NativeDocumentChrome(activity, callbacks({ true }, {}), saved)
                activity.setContentView(restored)
                restored.bind(state())
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                assertEquals("jump", Bundle().also(restored::saveState).getString("readerChromeDialog"))
                restored.bind(state(2))
                assertNull("A dialog cannot carry to another document", Bundle().also(restored::saveState).getString("readerChromeDialog"))
                restored.dispose()
            }
        }
    }

    @Test fun jumpCommitRetiresDraftBeforeRebindButInvalidAndCoveredDraftsRemain() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var acceptedState: Bundle
            lateinit var replacement: ComponentDialog
            val jumps = mutableListOf<Pair<Long, Int>>()
            var resizeObserver: android.view.ViewTreeObserver? = null
            var resizeDraws = 0
            val resizeDrawListener = android.view.ViewTreeObserver.OnDrawListener { resizeDraws++ }
            scenario.onActivity { activity ->
                chrome = NativeDocumentChrome(activity, callbacks({ true }, {}).copy(jump = { id, page ->
                    jumps += id to page
                    acceptedState = Bundle().also(chrome::saveState)
                    chrome.bind(state(id).copy(active = false, page = page))
                    chrome.bind(state(id).copy(page = page))
                    // A new intent inside the callback must survive the previous dialog's late dismissal.
                    assertTrue(requireNotNull(find(chrome, "Reading view")).performClick())
                    replacement = requireNotNull(chrome.currentDialog)
                }))
                activity.setContentView(chrome)
                chrome.bind(state())
            }
            try {
                awaitUi("attached jump chrome") { chrome.isAttachedToWindow && chrome.isShown && chrome.width > 0 }
                scenario.onActivity {
                    val counter = requireNotNull(find(chrome, "Jump to page"))
                    fun node() = AccessibilityNodeInfoCompat.wrap(counter.createAccessibilityNodeInfo())
                    assertEquals("Jump to page", node().contentDescription.toString())
                    assertEquals(counter.context.getString(app.smallthingz.alldoc.R.string.reader_page_position, 1, 3), node().stateDescription.toString())
                    chrome.bind(state().copy(page = 1))
                    assertEquals(counter.context.getString(app.smallthingz.alldoc.R.string.reader_page_position, 2, 3), node().stateDescription.toString())
                    chrome.bind(state())
                    assertTrue(counter.performClick())
                }
                awaitUi("attached jump dialog") { chrome.currentDialog?.let { it.isShowing && modalContent(chrome, it).isAttachedToWindow } == true }
                lateinit var covered: ComponentDialog
                lateinit var field: NativeLabeledTextField
                lateinit var invalidInput: EditText
                lateinit var invalidEditable: android.text.Editable
                lateinit var bodyScroll: ScrollView
                var focusBeforeScroll: View? = null
                var preferredBodyHeight = 0
                var constrainedPanelHeight = 0
                var naturalBodyHeight = 0
                var naturalEditorBottom = 0
                var naturalSupportBottom = 0
                val fixedActionBounds = mutableMapOf<String, android.graphics.Rect>()
                val fixedPanelBounds = android.graphics.Rect()
                val rangeError = "Enter a page from 1 to 3"
                val recolored = state().copy(palette = palette.copy(dark = true, error = 0xfff2b8b5.toInt()))
                scenario.onActivity {
                    covered = requireNotNull(chrome.currentDialog)
                    val input = requireNotNull(find(modalContent(chrome, covered), "Page number")) as EditText
                    field = descendants(modalContent(chrome, covered)).filterIsInstance<NativeLabeledTextField>().single()
                    assertSame("The shared field owns the retained editor", input, field.editor)
                    invalidInput = input
                    val go = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Go" }
                    val editorInfo = android.view.inputmethod.EditorInfo()
                    assertNotNull(input.onCreateInputConnection(editorInfo))
                    assertEquals(android.text.InputType.TYPE_CLASS_NUMBER,
                        editorInfo.inputType and android.text.InputType.TYPE_MASK_CLASS)
                    assertEquals(android.view.inputmethod.EditorInfo.IME_ACTION_GO,
                        editorInfo.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION)
                    for (pasted in listOf("x2", "2x", "-2")) {
                        input.text.replace(0, input.text.length, pasted)
                        assertEquals("Paste must reach validation without character filtering", pasted, input.text.toString())
                        assertTrue(go.performClick())
                        assertTrue("Malformed paste must not become an in-range page", jumps.isEmpty())
                        assertEquals(rangeError, field.supportingView.text.toString())
                        assertSame(covered, chrome.currentDialog)
                        assertTrue(covered.isShowing)
                        assertEquals(pasted, Bundle().also(chrome::saveState).getString("readerChromeJumpDraft"))
                    }
                    input.setText("0"); input.setSelection(1)
                    invalidEditable = input.text
                    assertTrue(go.performClick())
                    assertTrue("Invalid Go must not navigate", jumps.isEmpty())
                    assertNull("Invalid Go does not create a platform error popup", input.error)
                    assertEquals(rangeError, field.supportingView.text.toString())
                    val node = input.createAccessibilityNodeInfo()
                    assertTrue("The editor still exposes invalid content", node.isContentInvalid)
                    assertEquals(rangeError, node.error?.toString())
                    assertSame(covered, chrome.currentDialog)
                    assertTrue(covered.isShowing)
                }
                awaitUi("inline range validation layout") {
                    field.supportingView.isShown && field.supportingView.layout != null &&
                        !field.isLayoutRequested && !modalContent(chrome, covered).isLayoutRequested
                }
                scenario.onActivity {
                    val input = invalidInput
                    val support = field.supportingView
                    val supportAt = IntArray(2); support.getLocationOnScreen(supportAt)
                    val inputAt = IntArray(2); input.getLocationOnScreen(inputAt)
                    assertTrue("Inline validation follows the editor", supportAt[1] >= inputAt[1] + input.height)
                    for (label in listOf("Cancel", "Go")) {
                        val action = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == label }
                        val actionAt = IntArray(2); action.getLocationOnScreen(actionAt)
                        assertTrue("Validation stays above the $label action", supportAt[1] + support.height <= actionAt[1])
                    }
                    val layout = requireNotNull(support.layout)
                    assertEquals(rangeError.length, layout.getLineEnd(layout.lineCount - 1))
                    assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    assertTrue(support.height >= layout.height + support.paddingTop + support.paddingBottom)
                    val visibleSupport = android.graphics.Rect()
                    assertTrue("Inline validation is visible", support.getGlobalVisibleRect(visibleSupport))
                    assertEquals("The complete validation height is visible", support.height, visibleSupport.height())
                    assertEquals("The complete validation width is visible", support.width, visibleSupport.width())
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, support.accessibilityLiveRegion)
                    assertSame(invalidEditable, input.text)
                    assertEquals(1, input.selectionStart); assertEquals(1, input.selectionEnd)
                    val panel = modalContent(chrome, covered)
                    bodyScroll = descendants(panel).filterIsInstance<ScrollView>().single()
                    assertTrue(bodyScroll is smallthingz.ui.scroll.NativeScrollIndicatorScrollView)
                    assertTrue(bodyScroll.clipToPadding && bodyScroll.clipChildren)
                    val indicator = smallthingz.ui.reverb.ReverbDesign.appearance.scrollIndicator
                    val innerEdge = bodyScroll.width - (indicator.rightInsetDp + indicator.widthDp) * bodyScroll.resources.displayMetrics.density
                    assertTrue("Raised field stays outside the indicator AA gutter",
                        bodyScroll.getChildAt(0).right <= innerEdge - 1f)
                    val footer = requireNotNull(find(panel, "Go")).parent as View
                    assertTrue("The retained field belongs to the one scrolling body", field in descendants(bodyScroll))
                    assertFalse("Actions remain outside the scrolling body", footer in descendants(bodyScroll))
                    focusBeforeScroll = modalContent(chrome, covered).findFocus()
                    assertTrue("The ordinary Jump opener focuses its retained editor", input.hasFocus())
                    // Leave room for the measured field and actions, but not the heading plus footer padding.
                    // The shared component must keep readable input within this modeled panel cap.
                    // This is not a physical keyboard/font-scale qualification.
                    preferredBodyHeight = field.height
                    constrainedPanelHeight = preferredBodyHeight + footer.height + panel.paddingTop + panel.paddingBottom
                    assertTrue("The modeled panel cap reduces the natural dialog", constrainedPanelHeight < modalContent(chrome, covered).height)
                    assertEquals(0, bodyScroll.scrollY)
                    assertFalse("The natural body needs no earlier scrolling", bodyScroll.canScrollVertically(1))
                    val editorBounds = android.graphics.Rect()
                    assertTrue(input.getGlobalVisibleRect(editorBounds))
                    assertEquals("The focused editor starts wholly visible", input.height, editorBounds.height())
                    input.getDrawingRect(editorBounds)
                    bodyScroll.offsetDescendantRectToMyCoords(input, editorBounds)
                    naturalEditorBottom = editorBounds.bottom
                    support.getDrawingRect(editorBounds)
                    bodyScroll.offsetDescendantRectToMyCoords(support, editorBounds)
                    naturalSupportBottom = editorBounds.bottom
                    naturalBodyHeight = bodyScroll.height
                    resizeObserver = modalContent(chrome, covered).viewTreeObserver.also { it.addOnDrawListener(resizeDrawListener) }
                    // Coalesce the resize and invalid Go before layout. Keep the native editor-only
                    // resize animation alive so it can expose a competing rectangle request.
                    val safeFrame = panel.parent as View
                    requireNotNull(covered.window).let { window ->
                        window.setLayout(window.attributes.width, constrainedPanelHeight + safeFrame.paddingTop + safeFrame.paddingBottom)
                    }
                    val go = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Go" }
                    assertTrue(go.performClick())
                    assertTrue(jumps.isEmpty())
                }
                awaitUi("readable focused line in the constrained scrollable validation body") {
                    if (modalContent(chrome, covered).isLayoutRequested || bodyScroll.isLayoutRequested ||
                        bodyScroll.height <= 0 || bodyScroll.height >= bodyScroll.getChildAt(0).height) false
                    else {
                        // Native focus reveal may still be scrolling after the resize layout completes.
                        val layout = invalidInput.layout
                        val at = IntArray(2); invalidInput.getLocationOnScreen(at)
                        val visible = android.graphics.Rect()
                        layout != null && invalidInput.hasFocus() && invalidInput.getGlobalVisibleRect(visible) &&
                            visible.top <= at[1] + invalidInput.totalPaddingTop - invalidInput.scrollY + layout.getLineTop(0) &&
                            visible.bottom >= at[1] + invalidInput.totalPaddingTop - invalidInput.scrollY + layout.getLineBottom(0)
                    }
                }
                scenario.onActivity {
                    assertTrue("The native body actually resized", bodyScroll.height < naturalBodyHeight)
                    assertTrue("Resizing requires the focused editor to be revealed", naturalEditorBottom > bodyScroll.height)
                    assertTrue("An editor-only reveal would still clip feedback",
                        naturalSupportBottom - naturalEditorBottom > bodyScroll.verticalFadingEdgeLength)
                    assertTrue("The whole validation field can fit", field.height <= bodyScroll.height)
                }
                var stableScroll = Int.MIN_VALUE
                var stableSince = 0L
                awaitUi("whole validation survives the native resize animation") {
                    val visibleField = android.graphics.Rect()
                    val visibleSupport = android.graphics.Rect()
                    val ready = resizeDraws > 0 && !modalContent(chrome, covered).isLayoutRequested && !field.isLayoutRequested &&
                        invalidInput.hasFocus() &&
                        field.getGlobalVisibleRect(visibleField) && visibleField.height() == field.height &&
                        visibleField.width() == field.width && field.supportingView.getGlobalVisibleRect(visibleSupport) &&
                        visibleSupport.height() == field.supportingView.height && visibleSupport.width() == field.supportingView.width
                    val now = SystemClock.uptimeMillis()
                    if (!ready) {
                        stableScroll = Int.MIN_VALUE
                        stableSince = 0L
                    } else if (stableScroll != bodyScroll.scrollY) {
                        stableScroll = bodyScroll.scrollY
                        stableSince = now
                    }
                    // OverScroller.startScroll documents a 250ms default. Observe a complete quiet
                    // interval after real drawing, rather than accepting a transient pre-draw fit.
                    ready && now - stableSince >= 250L
                }
                scenario.onActivity {
                    resizeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(resizeDrawListener)
                    resizeObserver = null
                    assertTrue("The actual panel respects the supplied cap", modalContent(chrome, covered).height <= constrainedPanelHeight)
                    assertTrue("The retained viewport accommodates the measured field including its error",
                        bodyScroll.height >= preferredBodyHeight)
                    val inputLayout = requireNotNull(invalidInput.layout)
                    assertEquals(1, inputLayout.lineCount)
                    val inputAt = IntArray(2); invalidInput.getLocationOnScreen(inputAt)
                    val visibleInput = android.graphics.Rect()
                    assertTrue(invalidInput.getGlobalVisibleRect(visibleInput))
                    val lineTop = inputAt[1] + invalidInput.totalPaddingTop - invalidInput.scrollY + inputLayout.getLineTop(0)
                    val lineBottom = inputAt[1] + invalidInput.totalPaddingTop - invalidInput.scrollY + inputLayout.getLineBottom(0)
                    assertTrue("The focused line starts inside the actual visible editor", visibleInput.top <= lineTop)
                    assertTrue("The focused line and caret are not clipped below the viewport", visibleInput.bottom >= lineBottom)
                    assertEquals(invalidInput.width, visibleInput.width())
                    assertTrue(invalidInput.hasFocus())
                    assertTrue("Heading and body share the retained scroll owner",
                        descendants(bodyScroll).filterIsInstance<TextView>().any { it.text.toString() == "Jump to page" })
                    fixedPanelBounds.set(modalContent(chrome, covered).left, modalContent(chrome, covered).top,
                        modalContent(chrome, covered).right, modalContent(chrome, covered).bottom)
                    for (label in listOf("Cancel", "Go")) {
                        val action = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == label }
                        val bounds = android.graphics.Rect(); action.getDrawingRect(bounds)
                        modalContent(chrome, covered).offsetDescendantRectToMyCoords(action, bounds)
                        fixedActionBounds[label] = bounds
                    }
                    invalidInput.text.replace(0, invalidInput.text.length, "1")
                    assertEquals(View.GONE, field.supportingView.visibility)
                    invalidInput.text.replace(0, invalidInput.text.length, "0")
                }
                awaitUi("edited validation clears at the same panel cap") {
                    !modalContent(chrome, covered).isLayoutRequested && !field.isLayoutRequested &&
                        field.supportingView.visibility == View.GONE
                }
                scenario.onActivity {
                    assertEquals("Clearing validation also keeps the actual panel bounds", fixedPanelBounds,
                        android.graphics.Rect(modalContent(chrome, covered).left, modalContent(chrome, covered).top,
                            modalContent(chrome, covered).right, modalContent(chrome, covered).bottom))
                    if (bodyScroll.canScrollVertically(-1)) assertTrue(bodyScroll.performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                    else {
                        assertEquals("The heading pose is already at the scroll start", 0, bodyScroll.scrollY)
                        // Retire any native focus-scroll animation which has not advanced yet.
                        bodyScroll.smoothScrollTo(0, 0)
                    }
                }
                awaitUi("heading reached after the edited field layout") {
                    bodyScroll.scrollY == 0 && !modalContent(chrome, covered).isLayoutRequested && !field.isLayoutRequested
                }
                scenario.onActivity {
                    val visible = android.graphics.Rect()
                    assertFalse("The pre-Go heading pose does not already expose the entire field",
                        field.getGlobalVisibleRect(visible) && visible.height() == field.height)
                    assertEquals("0", invalidInput.text.toString())
                    assertEquals(View.GONE, field.supportingView.visibility)
                    // Only Go now requests a new error; no further edit or manual scroll drives reveal.
                    val go = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Go" }
                    assertTrue(go.performClick())
                    assertTrue(jumps.isEmpty())
                    assertSame(invalidEditable, invalidInput.text)
                }
                awaitUi("new validation reveals the whole retained field at unchanged panel bounds") {
                    val visible = android.graphics.Rect()
                    !modalContent(chrome, covered).isLayoutRequested && !field.isLayoutRequested &&
                        field.getGlobalVisibleRect(visible) && visible.height() == field.height &&
                        visible.width() == field.width
                }
                scenario.onActivity {
                    assertEquals("Validation does not need changed root bounds to reveal feedback", fixedPanelBounds,
                        android.graphics.Rect(modalContent(chrome, covered).left, modalContent(chrome, covered).top,
                            modalContent(chrome, covered).right, modalContent(chrome, covered).bottom))
                    val support = field.supportingView
                    val visible = android.graphics.Rect()
                    assertTrue(support.getGlobalVisibleRect(visible))
                    assertEquals("New validation is fully visible beside the retained editor", support.height, visible.height())
                    assertEquals(support.width, visible.width())
                    for (label in listOf("Cancel", "Go")) {
                        val action = descendants(modalContent(chrome, covered)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == label }
                        val bounds = android.graphics.Rect(); action.getDrawingRect(bounds)
                        modalContent(chrome, covered).offsetDescendantRectToMyCoords(action, bounds)
                        assertEquals("Body scrolling keeps $label fixed", fixedActionBounds[label], bounds)
                        assertTrue(action.isShown && action.isEnabled)
                        val visibleAction = android.graphics.Rect()
                        assertTrue(action.getGlobalVisibleRect(visibleAction))
                        assertEquals("The full $label target remains visible", action.height, visibleAction.height())
                        assertEquals(action.width, visibleAction.width())
                    }
                    assertSame(invalidInput, field.editor)
                    assertSame(invalidEditable, invalidInput.text)
                    assertEquals(1, invalidInput.selectionStart); assertEquals(1, invalidInput.selectionEnd)
                    assertSame("Body scrolling preserves the focus owner", focusBeforeScroll, modalContent(chrome, covered).findFocus())
                    assertTrue(jumps.isEmpty())
                    requireNotNull(covered.window).setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                awaitUi("normal validation body restored") {
                    !modalContent(chrome, covered).isLayoutRequested && !bodyScroll.isLayoutRequested &&
                        bodyScroll.scrollY == 0 && !bodyScroll.canScrollVertically(1)
                }
                scenario.onActivity {
                    val input = invalidInput
                    assertTrue(field in descendants(bodyScroll))
                    assertSame(input, field.editor)
                    assertSame(bodyScroll, descendants(modalContent(chrome, covered)).filterIsInstance<ScrollView>().single())
                    chrome.bind(recolored)
                    assertSame("Palette binding retains the unaccepted dialog", covered, chrome.currentDialog)
                    assertSame(input, find(modalContent(chrome, covered), "Page number"))
                    assertSame(invalidEditable, input.text)
                    assertEquals(1, input.selectionStart); assertEquals(1, input.selectionEnd)
                    assertEquals("0", input.text.toString())
                    assertEquals(rangeError, field.supportingView.text.toString())
                    assertEquals(recolored.palette.error, field.supportingView.currentTextColor)
                    val invalid = Bundle().also(chrome::saveState)
                    assertEquals("jump", invalid.getString("readerChromeDialog"))
                    assertEquals("0", invalid.getString("readerChromeJumpDraft"))
                    chrome.bind(recolored.copy(active = false))
                    assertFalse(covered.isShowing)
                    assertNull(chrome.currentDialog)
                    assertEquals("jump", Bundle().also(chrome::saveState).getString("readerChromeDialog"))
                    chrome.bind(recolored)
                }
                awaitUi("restored unaccepted jump") { chrome.currentDialog?.let {
                    it !== covered && it.isShowing && modalContent(chrome, it).isAttachedToWindow
                } == true }
                lateinit var retainedGo: NativeMaterialButtonView
                scenario.onActivity {
                    val restored = requireNotNull(chrome.currentDialog)
                    val input = requireNotNull(find(modalContent(chrome, restored), "Page number")) as EditText
                    assertEquals("Temporary covering preserves the unaccepted draft", "0", input.text.toString())
                    retainedGo = descendants(modalContent(chrome, restored)).filterIsInstance<NativeMaterialButtonView>().single { it.label.getText() == "Go" }
                    val restoredField = descendants(modalContent(chrome, restored)).filterIsInstance<NativeLabeledTextField>().single()
                    assertTrue(retainedGo.performClick())
                    assertTrue("The restored invalid draft still cannot navigate", jumps.isEmpty())
                    assertEquals(rangeError, restoredField.supportingView.text.toString())
                    val invalidNode = input.createAccessibilityNodeInfo()
                    assertTrue(invalidNode.isContentInvalid)
                    assertEquals(rangeError, invalidNode.error?.toString())
                    val correctedEditable = input.text
                    correctedEditable.replace(0, correctedEditable.length, "\u0662")
                    assertSame(correctedEditable, input.text)
                    assertEquals("A localized whole number remains intact", "\u0662", input.text.toString())
                    assertEquals(View.GONE, restoredField.supportingView.visibility)
                    assertFalse("Editing clears stale validation semantics", input.createAccessibilityNodeInfo().isContentInvalid)
                    assertTrue(retainedGo.performClick())
                    assertEquals(listOf(1L to 1), jumps)
                    assertNull("Valid Go is retired before its callback saves state", acceptedState.getString("readerChromeDialog"))
                    assertNull("A committed page is no longer a draft", acceptedState.getString("readerChromeJumpDraft"))
                    assertFalse(restored.isShowing)
                    assertSame(replacement, chrome.currentDialog)
                    assertTrue(replacement.isShowing)
                }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                awaitUi("callback-owned replacement chooser") { chrome.currentDialog === replacement && sheetReady(chrome) }
                scenario.onActivity {
                    assertSame("The old OnDismiss must not clear the new intent", replacement, chrome.currentDialog)
                    assertEquals("view", Bundle().also(chrome::saveState).getString("readerChromeDialog"))
                    retainedGo.performClick()
                    assertEquals("A retained Go cannot repeat the accepted navigation", listOf(1L to 1), jumps)
                    assertSame(replacement, chrome.currentDialog)
                    assertTrue(replacement.isShowing)
                }
            } finally { scenario.onActivity {
                resizeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(resizeDrawListener)
                chrome.dispose()
            } }
        }
    }

    @Test fun searchFailureDetailsRetainQueryAndCauseWithoutRetryOrStaleReopen() {
        launchReaderTestActivity().use { scenario ->
            lateinit var chrome: NativeDocumentChrome
            lateinit var editor: EditText
            lateinit var details: View
            val queries = mutableListOf<String>()
            var retries = 0
            var mounted = false
            var primaryFailure: Throwable? = null
            var clipboard: ClipboardManager? = null
            var previousClip: ClipData? = null
            var clipboardSnapshotTaken = false
            var clipboardMayHaveChanged = false
            lateinit var diagnosticLabel: TextView
            lateinit var diagnosticBuffer: CharSequence
            lateinit var ownedDialog: ComponentDialog
            var ownedWindowToken: Any? = null
            val copiedSegment = "café e\u0301 ملف 报告 \uD83D\uDE00"
            val failure = "Owned Unicode: $copiedSegment\nSearching the complete document.\n\njava.io.IOException: index unavailable\n" +
                "    at owned.reader.Index.read(Index.kt:42)\n".repeat(60) + "Caused by: retained final reason"
            var current = state().copy(searching = true, query = "Notebook entry", searchCount = "Unavailable",
                searchUnavailable = true, searchRetry = true, searchFailureDetails = failure)
            try {
                scenario.onActivity { activity ->
                    current = current.copy(palette = NativeReaderTheme.palette(activity,
                        AppAppearance(AppTheme.LIGHT, paper = false, tint = false)))
                    chrome = NativeDocumentChrome(activity, callbacks({ it == current.identity }, {}).copy(
                        query = { _, value -> queries.add(value) }, searchFallback = { retries++ }))
                    mounted = true
                    activity.setContentView(chrome)
                    chrome.bind(current)
                }
                awaitUi("failure status laid out") { find(chrome, "Search failure details")?.let { it.isShown && it.height > 0 } == true }
                scenario.onActivity {
                    editor = requireNotNull(find(chrome, "Find in document")) as EditText
                    editor.setSelection(2, 8)
                    assertTrue(editor.requestFocusFromTouch())
                    details = requireNotNull(find(chrome, "Search failure details"))
                    assertTrue(details.requestFocus())
                    assertTrue(details.performClick())
                }
                awaitUi("failure details attached") { chrome.currentDialogContent?.let {
                    it.isAttachedToWindow && it.height > 0 && !it.isLayoutRequested && it.hasWindowFocus()
                } == true }
                scenario.onActivity {
                    val dialog = requireNotNull(chrome.currentDialog)
                    val message = descendants(modalContent(chrome, dialog)).filterIsInstance<TextView>().single { it.text.toString() == failure }
                    assertNull(message.ellipsize)
                    assertTrue(message.isTextSelectable)
                    assertEquals(failure, message.text.toString())
                    val scroller = descendants(modalContent(chrome, dialog)).filterIsInstance<ScrollView>().single { message in descendants(it) }
                    val close = requireNotNull(find(modalContent(chrome, dialog), "Close details"))
                    val firstVisible = Rect()
                    val firstLocation = IntArray(2).also(message::getLocationOnScreen)
                    assertTrue("Opening must expose the diagnostic beginning, not jump to trailing Close",
                        message.lineCount > 0 && message.getGlobalVisibleRect(firstVisible) &&
                            firstLocation[1] + message.totalPaddingTop + message.layout.getLineTop(0) >= firstVisible.top &&
                            firstLocation[1] + message.totalPaddingTop + message.layout.getLineBottom(0) <= firstVisible.bottom)
                    assertTrue("Full reason and dismissal share one bounded scroll owner", close in descendants(scroller))
                    val decor = requireNotNull(dialog.window).decorView
                    assertTrue(decor.isAttachedToWindow && decor.hasWindowFocus())
                    assertSame(decor, message.rootView)
                    ownedDialog = dialog
                    ownedWindowToken = requireNotNull(decor.windowToken)
                    diagnosticLabel = message
                    diagnosticBuffer = message.text
                    fun offers(action: Int): Boolean = requireNotNull(message.createAccessibilityNodeInfo()).let { node ->
                        try { node.actionList.any { it.id == action } } finally { node.recycle() }
                    }
                    if (!message.isFocused) {
                        assertTrue(offers(AccessibilityNodeInfo.ACTION_FOCUS))
                        assertTrue("The native diagnostic accepts public input focus",
                            message.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))
                    }
                    assertSame(message, decor.findFocus())
                    assertTrue(message.isFocused)
                    assertTrue(offers(AccessibilityNodeInfo.ACTION_SET_SELECTION))
                    val start = failure.indexOf(copiedSegment)
                    assertTrue(start >= 0)
                    assertTrue("The native diagnostic accepts its owned Unicode range",
                        message.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + copiedSegment.length)
                        }))
                    assertEquals(start, message.selectionStart)
                    assertEquals(start + copiedSegment.length, message.selectionEnd)
                    assertSame(diagnosticBuffer, message.text)
                }
                awaitUi("focused diagnostic selection laid out") {
                    diagnosticLabel.isAttachedToWindow && diagnosticLabel.hasWindowFocus() &&
                        diagnosticLabel.isFocused && !diagnosticLabel.isLayoutRequested
                }
                scenario.onActivity { activity ->
                    val message = diagnosticLabel
                    val dialog = requireNotNull(chrome.currentDialog)
                    val decor = requireNotNull(dialog.window).decorView
                    assertSame(ownedDialog, dialog)
                    assertSame(ownedWindowToken, decor.windowToken)
                    assertSame(decor, message.rootView)
                    assertTrue(decor.hasWindowFocus() && message.isFocused)
                    val layout = message.layout
                    val movement = message.movementMethod
                    val start = failure.indexOf(copiedSegment)
                    val end = start + copiedSegment.length
                    fun retainedSelection() {
                        assertSame(message, descendants(modalContent(chrome, dialog)).filterIsInstance<TextView>()
                            .single { it.text.toString() == failure })
                        assertSame(diagnosticBuffer, message.text)
                        assertSame(layout, message.layout)
                        assertSame(movement, message.movementMethod)
                        assertEquals(start, message.selectionStart)
                        assertEquals(end, message.selectionEnd)
                        assertEquals(copiedSegment, message.text.subSequence(start, end).toString())
                        assertTrue(message.isFocused && message.hasWindowFocus())
                    }
                    retainedSelection()
                    val light = current.palette
                    val dark = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.DARK, paper = false, tint = false))
                    assertNotEquals("The retained label is rebound to a genuinely different theme", light, dark)
                    val lightSelection = NativeControlStyle(light).palette.selection
                    assertEquals("The active diagnostic uses the Light selection role", lightSelection, message.highlightColor)
                    assertNotEquals("The theme flip exercises the selection role", lightSelection, NativeControlStyle(dark).palette.selection)
                    current = current.copy(palette = dark)
                    chrome.bind(current)
                    assertSame(dialog, chrome.currentDialog)
                    assertEquals(0, retries); assertTrue(queries.isEmpty())
                    retainedSelection()
                }
                awaitUi("selected diagnostic Dark ink and highlight settled") {
                    val controls = NativeControlStyle(current.palette).palette
                    diagnosticLabel.isAttachedToWindow && diagnosticLabel.hasWindowFocus() &&
                        diagnosticLabel.isFocused && !diagnosticLabel.isLayoutRequested &&
                        diagnosticLabel.currentTextColor == controls.content && diagnosticLabel.highlightColor == controls.selection
                }
                scenario.onActivity { activity ->
                    val message = diagnosticLabel
                    val dialog = requireNotNull(chrome.currentDialog)
                    val decor = requireNotNull(dialog.window).decorView
                    assertSame(ownedDialog, dialog)
                    assertSame(ownedWindowToken, decor.windowToken)
                    assertSame(decor, message.rootView)
                    assertTrue(decor.hasWindowFocus() && message.isFocused)
                    assertSame(diagnosticBuffer, message.text)
                    val start = failure.indexOf(copiedSegment)
                    val end = start + copiedSegment.length
                    assertEquals(start, message.selectionStart); assertEquals(end, message.selectionEnd)
                    val node = requireNotNull(message.createAccessibilityNodeInfo())
                    try {
                        assertTrue(node.isVisibleToUser && node.isEnabled)
                        assertEquals(start, node.textSelectionStart); assertEquals(end, node.textSelectionEnd)
                        assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COPY })
                    } finally { node.recycle() }
                    val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard = manager
                    val snapshot = manager.primaryClip
                    if (snapshot == null) assertFalse("Clipboard snapshot must distinguish absence from an unreadable clip", manager.hasPrimaryClip())
                    previousClip = snapshot // Preserve the entire ClipData, never log its contents.
                    clipboardSnapshotTaken = true
                    clipboardMayHaveChanged = true // Set before any operation that can write, even if it throws.
                    val sentinel = "AllDoc diagnostic copy pending"
                    manager.setPrimaryClip(ClipData.newPlainText("AllDoc test", sentinel))
                    assertTrue("The owned clipboard sentinel must precede native Copy",
                        manager.primaryClip?.let { it.itemCount == 1 && it.getItemAt(0).text?.toString() == sentinel } == true)
                    assertTrue("The focused native diagnostic must execute public Copy",
                        message.performAccessibilityAction(AccessibilityNodeInfo.ACTION_COPY, null))
                    assertTrue("Native Copy must publish exactly the selected owned Unicode string",
                        manager.primaryClip?.let { it.itemCount == 1 && it.getItemAt(0).text?.toString() == copiedSegment } == true)
                    assertSame(diagnosticBuffer, message.text)
                    assertEquals(failure, message.text.toString())
                    // Native Copy may collapse selection when ending its action mode. Accept
                    // that native outcome; otherwise use the public selection action to collapse.
                    if (message.selectionStart != end || message.selectionEnd != end) {
                        assertTrue(message.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, end)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                        }))
                    }
                    assertEquals(end, message.selectionStart); assertEquals(end, message.selectionEnd)
                    val layout = message.layout
                    val movement = message.movementMethod
                    current = current.copy(palette = NativeReaderTheme.palette(activity,
                        AppAppearance(AppTheme.LIGHT, paper = false, tint = false)))
                    chrome.bind(current)
                    assertSame(dialog, chrome.currentDialog)
                    assertSame(message, descendants(modalContent(chrome, dialog)).filterIsInstance<TextView>()
                        .single { it.text.toString() == failure })
                    assertSame(diagnosticBuffer, message.text); assertSame(layout, message.layout)
                    assertSame(movement, message.movementMethod)
                    assertEquals(end, message.selectionStart); assertEquals(end, message.selectionEnd)
                    assertEquals(0, retries); assertTrue(queries.isEmpty())
                }
                awaitUi("collapsed diagnostic Light ink and highlight settled") {
                    val controls = NativeControlStyle(current.palette).palette
                    diagnosticLabel.isAttachedToWindow && diagnosticLabel.hasWindowFocus() && !diagnosticLabel.isLayoutRequested &&
                        diagnosticLabel.currentTextColor == controls.content && diagnosticLabel.highlightColor == controls.selection
                }
                scenario.onActivity {
                    val dialog = requireNotNull(chrome.currentDialog)
                    assertSame(ownedDialog, dialog)
                    assertSame(diagnosticBuffer, diagnosticLabel.text)
                    val end = failure.indexOf(copiedSegment) + copiedSegment.length
                    assertEquals(end, diagnosticLabel.selectionStart); assertEquals(end, diagnosticLabel.selectionEnd)
                    val scroller = descendants(modalContent(chrome, dialog)).filterIsInstance<ScrollView>()
                        .single { diagnosticLabel in descendants(it) }
                    scroller.fullScroll(View.FOCUS_DOWN)
                }
                awaitUi("full error tail and Close reachable") {
                    chrome.currentDialog?.let { dialog ->
                        val close = find(modalContent(chrome, dialog), "Close details") ?: return@let false
                        val visible = Rect()
                        val message = descendants(modalContent(chrome, dialog)).filterIsInstance<TextView>().single { it.text.toString() == failure }
                        val messageVisible = Rect()
                        val location = IntArray(2).also(message::getLocationOnScreen)
                        val lastLine = message.lineCount - 1
                        lastLine >= 0 && message.getGlobalVisibleRect(messageVisible) &&
                            location[1] + message.totalPaddingTop + message.layout.getLineTop(lastLine) >= messageVisible.top &&
                            location[1] + message.totalPaddingTop + message.layout.getLineBottom(lastLine) <= messageVisible.bottom &&
                            close.getGlobalVisibleRect(visible) && visible.height() == close.height && close.height > 0
                    } == true
                }
                scenario.onActivity {
                    val dialog = requireNotNull(chrome.currentDialog)
                    assertTrue(requireNotNull(find(modalContent(chrome, dialog), "Close details")).performClick())
                }
                awaitUi("details dismissal restores its owned status focus") { chrome.currentDialog == null && details.isFocused }
                scenario.onActivity {
                    assertSame(editor, find(chrome, "Find in document"))
                    assertEquals("Notebook entry", editor.text.toString())
                    assertEquals(2, editor.selectionStart); assertEquals(8, editor.selectionEnd)
                    assertEquals(0, retries); assertTrue(queries.isEmpty())
                    assertTrue(details.performClick())
                    val stale = requireNotNull(chrome.currentDialog)
                    current = current.copy(searchFailureDetails = "Replacement reason")
                    chrome.bind(current)
                    assertNull(chrome.currentDialog)
                    assertFalse(stale.isShowing)
                    chrome.bind(current.copy(active = false)); chrome.bind(current)
                    assertNull("Failure details must not reopen after inactive binding", chrome.currentDialog)
                }
            } catch (caught: Throwable) { primaryFailure = caught; throw caught }
            finally {
                var cleanupFailure: Throwable? = null
                try {
                    if (clipboardSnapshotTaken && clipboardMayHaveChanged) {
                        // The captured service remains usable if the scenario has already closed.
                        InstrumentationRegistry.getInstrumentation().runOnMainSync {
                            val manager = requireNotNull(clipboard)
                            previousClip?.let(manager::setPrimaryClip) ?: manager.clearPrimaryClip()
                        }
                    }
                } catch (cleanup: Throwable) { cleanupFailure = cleanup }
                try { scenario.onActivity { if (mounted) chrome.dispose() } }
                catch (cleanup: Throwable) {
                    val first = cleanupFailure
                    if (first == null) cleanupFailure = cleanup else first.addSuppressed(cleanup)
                }
                cleanupFailure?.let { cleanup ->
                    val primary = primaryFailure
                    if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    @Test fun searchRebindPreservesEditorAndSelectionWithoutSendingAnotherQuery() {
        launchReaderTestActivity().use { scenario ->
            scenario.onActivity { activity ->
                val queries = mutableListOf<String>()
                val handlers = callbacks({ true }, {}).copy(query = { _, value -> queries.add(value) })
                val chrome = NativeDocumentChrome(activity, handlers)
                activity.setContentView(chrome)
                val searching = state().copy(searching = true, query = "needle", searchCount = "1 / 2", searchCanStep = true)
                chrome.bind(searching)
                val editor = requireNotNull(find(chrome, "Find in document")) as EditText
                assertEquals("needle", editor.text.toString())
                editor.setSelection(2, 4)
                chrome.bind(searching.copy(searchCount = "2 / 2"))
                assertSame(editor, find(chrome, "Find in document"))
                assertEquals(2, editor.selectionStart)
                assertEquals(4, editor.selectionEnd)
                assertTrue("Binding stored state must not submit another query", queries.isEmpty())
                editor.setText("next")
                assertEquals(listOf("next"), queries)

                val findBar = descendants(chrome).filterIsInstance<NativeReaderFindBar>().single()
                val resultLabels = descendants(findBar).filterIsInstance<NativeText>()
                    .filter { it.text.toString() == "2 / 2" }
                assertEquals(2, resultLabels.size)
                val oldBackground = findBar.background
                val dark = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.DARK, paper = false, tint = false))
                val hidden = state().copy(palette = dark)
                chrome.bind(hidden)
                assertFalse(findBar.isShown)
                val darkBackground = findBar.background
                assertNotSame("Hidden Find must still accept live theme changes", oldBackground, darkBackground)
                var resultWrites = 0
                resultLabels.forEach { label -> label.doAfterTextChanged { resultWrites++ } }
                repeat(3) { chrome.bind(hidden.copy(page = it)) }
                assertEquals("Hidden Find must not rewrite its result labels", 0, resultWrites)
                assertSame(darkBackground, findBar.background)

                chrome.bind(searching.copy(query = "resumed", searchCount = "3 / 3", palette = dark))
                assertTrue(findBar.isShown)
                assertSame(editor, find(chrome, "Find in document"))
                assertEquals("resumed", editor.text.toString())
                assertTrue(resultLabels.all { it.text.toString() == "3 / 3" })
                assertSame(darkBackground, findBar.background)
                assertEquals(listOf("next"), queries)
                chrome.dispose()
            }
        }
    }
}
