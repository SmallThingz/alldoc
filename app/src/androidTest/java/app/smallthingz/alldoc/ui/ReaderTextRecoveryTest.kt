package app.smallthingz.alldoc.ui

import android.content.res.Configuration
import android.graphics.Rect
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import smallthingz.ui.scroll.NativeVerticalViewport
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.theme.DocumentColors
import app.smallthingz.alldoc.theme.ReadingMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeText
import smallthingz.ui.controls.ControlPalette
import smallthingz.ui.controls.textSurfaceForeground
import smallthingz.ui.controls.textSurfaceRange
import smallthingz.ui.graphics.NoiseDrawable
import java.io.File

class ReaderTextRecoveryTest {
    @Test fun unavailableTextRetriesOnlyForActiveCurrentDocument() = ReaderPersistenceTest().Fixture().use { fixture ->
        val first = File(fixture.context.root, "recovery.md").apply { writeText("Recovered document text") }
        val second = File(fixture.context.root, "replacement.md").apply { writeText("Replacement text") }
        fixture.launch(width = 0)
        fixture.act { it.open(Uri.fromFile(first)) }
        fixture.await { !it.loading && it.info != null }
        fixture.act { it.setTextMode(true) }
        fixture.await { !it.textLoading && it.text == "Recovered document text" }
        launchReaderTestActivity().use { scenario ->
            lateinit var route: NativeReaderDocumentRoute
            lateinit var oldRetry: () -> Unit
            lateinit var textStatusSurface: View
            var collector: Job? = null
            var routeActive = true
            fun exposeUnavailableText() {
                val reader = fixture.reader
                assertFalse("The initial extraction must be settled", reader.textLoading)
                val before = textGeneration(reader)
                // Model setters publish independently and the Main.immediate collector can bind
                // between them. Establish the error before exposing a missing text result.
                reader.showError("Extraction failed")
                setModelState(reader, "Text", String::class.java, null)
                route.bind(routeActive)
                assertEquals("Presenting the failure must not start another extraction", before, textGeneration(reader))
                assertNull(reader.text)
                assertFalse(reader.textLoading)
            }
            try {
                scenario.onActivity { activity ->
                    route = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                    val density = activity.resources.displayMetrics.density
                    val container = FrameLayout(activity)
                    container.addView(route.view, FrameLayout.LayoutParams((300 * density).toInt(), (220 * density).toInt()))
                    activity.setContentView(container)
                    collector = activity.lifecycleScope.launch {
                        fixture.reader.changes.collect { route.bind(routeActive) }
                    }
                    route.bind(routeActive)
                    exposeUnavailableText()
                }
                await(scenario, timeoutDetail = { unavailableTextState(fixture.reader, route.view) }) {
                    label(route.view, "Text is unavailable.")?.isShown == true &&
                        (label(route.view, "Retry text")?.height ?: 0) > 0
                }
                scenario.onActivity {
                    assertFalse(requireNotNull(label(route.view, "Retry text")).isEnabled)
                    textStatusSurface = requireNotNull(label(route.view, "Text is unavailable.")).parent as View
                    assertTrue(textStatusSurface.isShown)
                    val retry = requireNotNull(label(route.view, "Retry text"))
                    val density = retry.resources.displayMetrics.density
                    assertEquals((300 * density).toInt(), route.view.width)
                    assertEquals((220 * density).toInt(), route.view.height)
                    assertTrue("Retry must remain a 48 dp touch target",
                        retry.height >= (48 * density).toInt())
                    val statusLabel = requireNotNull(label(route.view, "Text is unavailable.")) as NativeText
                    // Observe replacement callbacks, not elapsed time or layout-pass counts.
                    var statusTextChanges = 0
                    val statusWatcher = object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                            statusTextChanges++
                        }
                        override fun afterTextChanged(s: android.text.Editable?) = Unit
                    }
                    statusLabel.addTextChangedListener(statusWatcher)
                    try {
                        repeat(3) { route.bind(true) }
                        assertEquals("Unchanged route binds must retain the initialized status text", 0, statusTextChanges)
                        assertEquals("Text is unavailable.", statusLabel.text.toString())
                        assertTrue(statusLabel.isShown)
                    } finally {
                        statusLabel.removeTextChangedListener(statusWatcher)
                    }
                    val statusBackground = textStatusSurface.background as NoiseDrawable
                    val retryButton = retry as NativeMaterialButtonView
                    val originalApp = fixture.reader.appAppearance
                    val originalDocument = fixture.reader.settings
                    var previousPaint: Long? = null
                    try {
                        for (theme in listOf(AppTheme.DARK, AppTheme.LIGHT, AppTheme.DARK)) {
                            val appearance = AppAppearance(theme, paper = false, tint = false)
                            fixture.reader.updateAppAppearance(appearance)
                            route.bind(true)
                            val controls = NativeControlStyle(NativeReaderTheme.palette(
                                route.view.context, fixture.reader.appAppearance)).palette
                            val painted = statusBackground.paintedTextSurface
                            previousPaint?.let { previous ->
                                assertNotEquals("App theme changes must repaint the retained status", previous, painted)
                            }
                            previousPaint = painted
                            assertStatusPaint(textStatusSurface, statusLabel, statusBackground, controls)
                            assertRetryInk(retryButton, controls.muted, enabled = false)
                            val generation = textGeneration(fixture.reader)
                            assertFalse("Disabled Retry rejects activation", retryButton.performClick())
                            assertEquals(generation, textGeneration(fixture.reader))

                            val documentColors = mutableSetOf<Pair<Int, Int>>()
                            for (mode in listOf(ReadingMode.ADAPTIVE_LIGHT, ReadingMode.ADAPTIVE)) {
                                for (paper in listOf(false, true)) {
                                    fixture.reader.setAppearance(originalDocument.copy(mode = mode, paper = paper, tint = false))
                                    route.bind(true)
                                    val reading = DocumentColors.palette(fixture.reader.effectiveSettings)
                                    documentColors += reading.background to reading.foreground
                                    assertSame(statusLabel, label(route.view, "Text is unavailable."))
                                    assertSame(retryButton, label(route.view, "Retry text"))
                                    assertEquals("Document colors/paper cannot change app status paint",
                                        painted, statusBackground.paintedTextSurface)
                                    assertStatusPaint(textStatusSurface, statusLabel, statusBackground, controls)
                                    assertRetryInk(retryButton, controls.muted, enabled = false)
                                    assertEquals("Appearance binding must not trigger text recovery",
                                        generation, textGeneration(fixture.reader))
                                }
                            }
                            assertTrue("Exercise genuinely different document colors", documentColors.size > 1)
                            fixture.reader.updateAppAppearance(appearance.copy(paper = true))
                            route.bind(true)
                            assertEquals("Optional app backdrop paper cannot toggle foreground grain",
                                painted, statusBackground.paintedTextSurface)
                            assertStatusPaint(textStatusSurface, statusLabel, statusBackground, controls)
                        }
                    } finally {
                        fixture.reader.setAppearance(originalDocument)
                        fixture.reader.updateAppAppearance(originalApp)
                        route.bind(true)
                    }
                    fixture.reader.dismissError()
                    route.bind(true)
                    assertTrue(requireNotNull(label(route.view, "Retry text")).isEnabled)
                    val enabledControls = NativeControlStyle(NativeReaderTheme.palette(
                        route.view.context, fixture.reader.appAppearance)).palette
                    assertStatusPaint(textStatusSurface, statusLabel, statusBackground, enabledControls)
                    assertRetryInk(retryButton, enabledControls.content, enabled = true)
                    try {
                        fixture.reader.updateAppAppearance(AppAppearance(AppTheme.DARK, tint = false))
                        route.bind(true)
                        val darkControls = NativeControlStyle(NativeReaderTheme.palette(
                            route.view.context, fixture.reader.appAppearance)).palette
                        assertRetryInk(retryButton, darkControls.content, enabled = true)
                        fixture.reader.updateAppAppearance(AppAppearance(AppTheme.LIGHT, tint = false))
                        route.bind(true)
                        val lightControls = NativeControlStyle(NativeReaderTheme.palette(
                            route.view.context, fixture.reader.appAppearance)).palette
                        assertStatusPaint(textStatusSurface, statusLabel, statusBackground, lightControls)
                        // Before advancing the button clock: a snapped status backdrop cannot
                        // leave old light ink floating over the new light app surface.
                        assertRetryContrast(retryButton, statusBackground, lightControls)
                        assertRetryInk(retryButton, lightControls.content, enabled = true)
                    } finally {
                        fixture.reader.updateAppAppearance(originalApp)
                        route.bind(true)
                    }
                    oldRetry = route.retryTextAction(fixture.reader.documentId)
                    val button = requireNotNull(label(route.view, "Retry text"))
                    assertTrue(button.performClick())
                    assertTrue(fixture.reader.textLoading)
                    val runningGeneration = textGeneration(fixture.reader)
                    oldRetry()
                    assertEquals("An in-flight retry cannot submit another request", runningGeneration, textGeneration(fixture.reader))
                    route.bind(true)
                    assertFalse(button.isShown)
                }
                fixture.await { !it.textLoading && it.text == "Recovered document text" }
                scenario.onActivity {
                    val inactiveGeneration = textGeneration(fixture.reader)
                    routeActive = false
                    route.bind(false)
                    setModelState(fixture.reader, "Text", String::class.java, null)
                    route.bind(false)
                    assertFalse(requireNotNull(label(route.view, "Retry text")).isEnabled)
                    val inactiveControls = NativeControlStyle(NativeReaderTheme.palette(
                        route.view.context, fixture.reader.appAppearance)).palette
                    assertRetryInk(requireNotNull(label(route.view, "Retry text")) as NativeMaterialButtonView,
                        inactiveControls.muted, enabled = false)
                    assertEquals("Model publications must not reactivate the inactive fixture",
                        inactiveGeneration, textGeneration(fixture.reader))
                    oldRetry()
                    assertFalse("An inactive reader cannot retry", fixture.reader.textLoading)
                    assertEquals(inactiveGeneration, textGeneration(fixture.reader))
                    setModelState(fixture.reader, "Text", String::class.java, "")
                    routeActive = true
                    route.bind(true)
                    oldRetry()
                    assertFalse("Empty text is a completed result, not a retry", fixture.reader.textLoading)
                    assertEquals(inactiveGeneration, textGeneration(fixture.reader))
                }
                await(scenario) { !textStatusSurface.isShown }
                scenario.onActivity {
                    assertEquals("", fixture.reader.text)
                    assertFalse("Successful empty text must not display a status surface", textStatusSurface.isShown)
                    assertFalse(requireNotNull(label(route.view, "Retry text")).isShown)
                    fixture.reader.open(Uri.fromFile(second))
                    route.bind(true)
                }
                fixture.await { !it.loading && it.info != null && it.source == Uri.fromFile(second) }
                fixture.act { it.setTextMode(true) }
                fixture.await { !it.textLoading && it.text == "Replacement text" }
                scenario.onActivity {
                    exposeUnavailableText()
                    fixture.reader.dismissError()
                    route.bind(true)
                    val replacementGeneration = textGeneration(fixture.reader)
                    oldRetry()
                    assertFalse("A previous document's retry cannot start a new document's extraction", fixture.reader.textLoading)
                    assertEquals(replacementGeneration, textGeneration(fixture.reader))
                    route.retryTextAction(fixture.reader.documentId)()
                    assertTrue("The current document can retry", fixture.reader.textLoading)
                    assertTrue(textGeneration(fixture.reader) > replacementGeneration)
                }
                fixture.await { !it.textLoading && it.text == "Replacement text" }
            } finally { scenario.onActivity { collector?.cancel(); route.dispose() } }
        }
    }

    @Test fun openingAndUnavailableTextKeepNaturalActionsReachableAtLargeFont() {
        for (opening in listOf(true, false)) ReaderPersistenceTest().Fixture().use { fixture ->
            val source = File(fixture.context.root, "status-viewport.md").apply { writeText("Recovered status text") }
            fixture.launch(width = 0)
            fixture.act { it.open(Uri.fromFile(source)) }
            fixture.await { !it.loading && it.info != null }
            fixture.act { it.setTextMode(true) }
            fixture.await { !it.textLoading && it.text == "Recovered status text" }
            launchReaderTestActivity().use { scenario ->
                var route: NativeReaderDocumentRoute? = null
                var original: Configuration? = null
                lateinit var action: NativeMaterialButtonView
                lateinit var viewport: NativeVerticalViewport
                var shortRouteHeight = 0
                val caption = if (opening) "Opening document…" else "Text is unavailable."
                val actionCaption = if (opening) "Cancel" else "Retry text"
                try {
                    scenario.onActivity { activity ->
                        original = Configuration(activity.resources.configuration)
                        @Suppress("DEPRECATION")
                        activity.resources.updateConfiguration(Configuration(requireNotNull(original)).apply { fontScale = 2f },
                            activity.resources.displayMetrics)
                        val created = NativeReaderDocumentRoute(activity, fixture.reader, {}, {}, {})
                        route = created
                        activity.setContentView(FrameLayout(activity).apply {
                            val d = resources.displayMetrics.density
                            addView(created.view, FrameLayout.LayoutParams((240 * d).toInt(), (480 * d).toInt()))
                        })
                        if (opening) {
                            // Freeze only the model's loading presentation; cancellation still uses the real model callback.
                            setModelState(fixture.reader, "Loading", Boolean::class.javaPrimitiveType!!, true)
                        } else {
                            setModelState(fixture.reader, "Text", String::class.java, null)
                            setModelState(fixture.reader, "Error", String::class.java, "Extraction failed")
                            created.bind(true) // Retain the failed-text state; dismissing the error must not auto-retry it.
                            fixture.reader.dismissError()
                        }
                        created.bind(true)
                        action = requireNotNull(label(created.view, actionCaption)) as NativeMaterialButtonView
                        viewport = generateSequence(action.parent) { it.parent }.filterIsInstance<NativeVerticalViewport>().first()
                    }
                    await(scenario) { viewport.isAttachedToWindow && !viewport.isLayoutRequested &&
                        !requireNotNull(route).view.isLayoutRequested && action.height > 0 }
                    scenario.onActivity {
                        val root = requireNotNull(route).view
                        assertStatusClearsChrome(root, viewport)
                        // Keep 96 dp USABLE status space after actual laid-out chrome/safe clearance;
                        // a 96 dp entire route cannot also contain the visible header and dock.
                        val reservedHeight = root.height - viewport.height
                        shortRouteHeight = reservedHeight + (96 * root.resources.displayMetrics.density).toInt()
                        root.layoutParams = root.layoutParams.apply { height = shortRouteHeight }
                    }
                    await(scenario) { !viewport.isLayoutRequested && !requireNotNull(route).view.isLayoutRequested &&
                        viewport.height == (96 * viewport.resources.displayMetrics.density).toInt() }
                    scenario.onActivity {
                        assertStatusClearsChrome(requireNotNull(route).view, viewport)
                        val d = action.resources.displayMetrics.density
                        assertEquals(2f, action.resources.configuration.fontScale, .01f)
                        assertTrue("The 96 dp slot must really overflow at font2", viewport.canScrollVertically(1))
                        assertTrue("$actionCaption keeps its natural 48 dp target", action.height >= 48 * d - 1 && action.width >= 48 * d - 1)
                        val message = requireNotNull(label(requireNotNull(route).view, caption)) as NativeText
                        val layout = requireNotNull(message.layout)
                        assertEquals(caption.length, layout.getLineEnd(layout.lineCount - 1))
                        assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                        assertTrue("Message retains every line", message.height >=
                            layout.getLineBottom(layout.lineCount - 1) + message.compoundPaddingTop + message.compoundPaddingBottom)
                        if (opening) assertTrue("Progress description is retained",
                            descendants(requireNotNull(route).view).any { it.contentDescription == "Opening document" })
                        val node = requireNotNull(viewport.createAccessibilityNodeInfo()) { "Mounted status viewport node" }
                        try {
                            assertTrue(node.isScrollable)
                            assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
                        } finally { node.recycle() }
                    }
                    scenario.onActivity {
                        val host = requireNotNull(route).view as ViewGroup
                        val viewportBounds = Rect(0, 0, viewport.width, viewport.height)
                        host.offsetDescendantRectToMyCoords(viewport, viewportBounds)
                        val identity = fixture.reader.documentId
                        val generation = textGeneration(fixture.reader)
                        val down = SystemClock.uptimeMillis()
                        fun send(action: Int, step: Int, y: Float) {
                            val event = MotionEvent.obtain(down, down + step * 16L, action,
                                viewportBounds.exactCenterX(), viewportBounds.top + y, 0)
                            try { assertTrue(host.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        send(MotionEvent.ACTION_DOWN, 0, viewport.height * .85f)
                        for (step in 1..5) send(MotionEvent.ACTION_MOVE, step, viewport.height * (.85f - step * .13f))
                        send(MotionEvent.ACTION_UP, 6, viewport.height * .20f)
                        assertEquals("A drag must not activate Cancel", identity, fixture.reader.documentId)
                        assertEquals("A drag must not activate Retry", generation, textGeneration(fixture.reader))
                    }
                    await(scenario) { viewport.state.value > 0 && !viewport.state.isScrollInProgress }
                    var afterDrag = 0
                    scenario.onActivity {
                        afterDrag = viewport.state.value
                        assertTrue("Accessibility must move back even if the drag reached the end",
                            viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                    }
                    await(scenario) { viewport.state.value < afterDrag && !viewport.state.isScrollInProgress }
                    scenario.onActivity { assertTrue(viewport.canScrollVertically(1)) }
                    // Use the actual shared accessibility scroll path, not direct state/offset mutation.
                    scrollStatusToEnd(scenario, viewport)
                    scenario.onActivity {
                        assertFalse("Finite status body is fully reachable", viewport.canScrollVertically(1))
                        assertStatusClearsChrome(requireNotNull(route).view, action)
                        assertTrue(screenBounds(viewport).contains(screenBounds(action)))
                        val visible = Rect()
                        assertTrue(action.getLocalVisibleRect(visible))
                        assertTrue("Entire action target is revealed", visible.top <= 1 && visible.bottom >= action.height - 1)
                        assertCompleteSelectionActionLabel(actionCaption, requireNotNull(selectionActionTextMetrics(action)))
                        val node = requireNotNull(action.createAccessibilityNodeInfo()) { "Mounted status action node" }
                        try {
                            assertEquals("android.widget.Button", node.className.toString())
                            assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                        } finally { node.recycle() }
                        val current = requireNotNull(route)
                        val identity = fixture.reader.documentId
                        val generation = textGeneration(fixture.reader)
                        val host = current.view as ViewGroup
                        val bounds = Rect(0, 0, action.width, action.height)
                        host.offsetDescendantRectToMyCoords(action, bounds)
                        val down = SystemClock.uptimeMillis()
                        fun send(actionCode: Int, time: Long) {
                            val event = MotionEvent.obtain(down, time, actionCode, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                            try { host.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        assertTrue("Backward scroll is available before disabling admission", viewport.canScrollVertically(-1))
                        send(MotionEvent.ACTION_DOWN, down)
                        current.bind(false)
                        send(MotionEvent.ACTION_UP, down + 16)
                        assertFalse("Inactive scroll rejects available backward accessibility input",
                            viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
                        action.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
                        assertEquals(identity, fixture.reader.documentId)
                        assertEquals(generation, textGeneration(fixture.reader))
                        current.bind(true)
                        // Resize the same retained route to prove common fill/min-height centering.
                        current.view.layoutParams = current.view.layoutParams.apply {
                            height = shortRouteHeight + (264 * action.resources.displayMetrics.density).toInt()
                        }
                    }
                    await(scenario) { !viewport.isLayoutRequested && !viewport.canScrollVertically(-1) && !viewport.canScrollVertically(1) }
                    scenario.onActivity {
                        val body = action.parent as ViewGroup
                        assertEquals("Short body fills the large viewport", viewport.height, body.height)
                        val shown = (0 until body.childCount).map(body::getChildAt).filter { it.visibility != View.GONE }
                        assertTrue("Existing CENTER gravity is retained", kotlin.math.abs(shown.first().top - (body.height - shown.last().bottom)) <= 2)
                        assertCompleteSelectionActionLabel(actionCaption, requireNotNull(selectionActionTextMetrics(action)))
                        assertStatusClearsChrome(requireNotNull(route).view, action)
                        requireNotNull(route).view.layoutParams = requireNotNull(route).view.layoutParams.apply {
                            height = shortRouteHeight
                        }
                    }
                    await(scenario) { !viewport.isLayoutRequested && viewport.canScrollVertically(1) }
                    scrollStatusToEnd(scenario, viewport)
                    scenario.onActivity {
                        assertStatusClearsChrome(requireNotNull(route).view, action)
                        assertTrue(screenBounds(viewport).contains(screenBounds(action)))
                        val identity = fixture.reader.documentId
                        val generation = textGeneration(fixture.reader)
                        // Dispatch through the actual route root: sibling chrome must not steal this tap.
                        val root = requireNotNull(route).view as ViewGroup
                        val bounds = Rect(0, 0, action.width, action.height)
                        root.offsetDescendantRectToMyCoords(action, bounds)
                        val down = SystemClock.uptimeMillis()
                        for ((code, time) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 16)) {
                            val event = MotionEvent.obtain(down, time, code, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        if (opening) {
                            assertFalse(fixture.reader.loading)
                            assertFalse(fixture.reader.readerVisible)
                            assertEquals(identity + 1, fixture.reader.documentId)
                        } else {
                            assertTrue(fixture.reader.textLoading)
                            assertTrue(textGeneration(fixture.reader) > generation)
                        }
                        requireNotNull(route).bind(true)
                        val acceptedIdentity = fixture.reader.documentId
                        val acceptedGeneration = textGeneration(fixture.reader)
                        action.performClick()
                        assertEquals("Retired Cancel cannot affect a later owner", acceptedIdentity, fixture.reader.documentId)
                        assertEquals("Retired Retry cannot duplicate extraction", acceptedGeneration, textGeneration(fixture.reader))
                    }
                    if (!opening) fixture.await { !it.textLoading && it.text == "Recovered status text" }
                } finally {
                    scenario.onActivity { activity ->
                        route?.dispose()
                        original?.let {
                            @Suppress("DEPRECATION")
                            activity.resources.updateConfiguration(it, activity.resources.displayMetrics)
                        }
                    }
                }
            }
        }
    }

    private fun scrollStatusToEnd(scenario: ActivityScenario<ReaderTestActivity>, viewport: NativeVerticalViewport) {
        repeat(3) {
            var before = 0
            var dispatched = false
            scenario.onActivity {
                before = viewport.state.value
                if (viewport.canScrollVertically(1)) {
                    dispatched = viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
                    assertTrue(dispatched)
                }
            }
            if (dispatched) await(scenario) { viewport.state.value > before && !viewport.state.isScrollInProgress }
        }
        scenario.onActivity { assertFalse(viewport.canScrollVertically(1)) }
    }

    private fun screenBounds(view: View): Rect {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    private fun assertStatusClearsChrome(root: View, target: View) {
        val chrome = descendants(root).filterIsInstance<NativeDocumentChrome>().single()
        val targetBounds = screenBounds(target)
        assertTrue("Status target remains inside the route", screenBounds(root).contains(targetBounds))
        val dock = Rect()
        assertTrue("Exercise the actual visible dock, including loading's disabled chrome", chrome.visibleDockBounds(dock))
        assertFalse("Status target must not overlap the later-drawn dock", Rect.intersects(targetBounds, dock))
        // Test actual sibling rectangles, including the header safe-area backing, not just ancestor clipping.
        for (index in 0 until chrome.childCount) {
            val overlay = chrome.getChildAt(index)
            if (overlay.isShown && overlay.width > 0 && overlay.height > 0)
                assertFalse("Status target overlaps chrome child $index", Rect.intersects(targetBounds, screenBounds(overlay)))
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun setModelState(model: ReaderModel, property: String, type: Class<*>, value: Any?) {
        ReaderModel::class.java.getDeclaredMethod("set$property", type).apply { isAccessible = true }.invoke(model, value)
    }

    private fun textGeneration(model: ReaderModel): Long = ReaderModel::class.java.getDeclaredField("textGeneration")
        .apply { isAccessible = true }.getLong(model)

    private fun assertStatusPaint(surface: View, label: NativeText, background: NoiseDrawable,
                                  controls: ControlPalette) {
        assertSame("Status retains its drawing owner", background, surface.background)
        val painted = background.paintedTextSurface
        val expected = AllDocAppearance.foregroundBackground(controls).paintedTextSurface
        assertEquals("Paint must use app fill and foreground grain", expected, painted)
        assertNotEquals("Foreground grain must remain enabled", textSurfaceRange(controls.raised), painted)
        assertEquals("Label contrast follows actual painted grain bounds",
            textSurfaceForeground(painted, controls.content), label.currentTextColor)
        val low = (painted ushr 32).toInt()
        val high = painted.toInt()
        assertEquals(255, Color.alpha(low))
        assertEquals(255, Color.alpha(high))
        assertTrue("Status text remains readable over both grain extremes",
            minOf(ColorUtils.calculateContrast(label.currentTextColor, low),
                ColorUtils.calculateContrast(label.currentTextColor, high)) >= 4.5)
        assertNull("Actual-surface binding cancels the competing label ink clock",
            NativeText::class.java.getDeclaredField("inkMotion").apply { isAccessible = true }.get(label))
    }

    private fun assertRetryInk(button: NativeMaterialButtonView, expected: Int, enabled: Boolean) {
        assertEquals(enabled, button.isEnabled)
        // Match the existing worksheet fixture: settle only this local button's color clock.
        (NativeMaterialButtonView::class.java.getDeclaredField("colorMotion")
            .apply { isAccessible = true }.get(button) as? ViewColorTransition)?.doFrame(Long.MAX_VALUE)
        assertEquals("Retry ink follows its final enabled state", expected,
            NativeMaterialButtonView::class.java.getDeclaredField("displayedInk")
                .apply { isAccessible = true }.get(button))
    }

    private fun assertRetryContrast(button: NativeMaterialButtonView, status: NoiseDrawable,
                                    controls: ControlPalette) {
        val fill = (NativeMaterialButtonView::class.java.getDeclaredField("paint")
            .apply { isAccessible = true }.get(button) as Paint).color
        val ink = NativeMaterialButtonView::class.java.getDeclaredField("displayedInk")
            .apply { isAccessible = true }.getInt(button)
        assertEquals("Retry owns an opaque backing during appearance transitions", 255, Color.alpha(fill))
        val painted = AllDocAppearance.foregroundBackground(controls, fill).paintedTextSurface
        assertTrue("Enabled Retry must remain readable immediately after the app backdrop changes",
            minOf(ColorUtils.calculateContrast(ink, (painted ushr 32).toInt()),
                ColorUtils.calculateContrast(ink, painted.toInt())) >= 4.5)
    }

    private fun label(view: View, value: String): View? {
        if (view is NativeMaterialButtonView && view.label.getText() == value) return view
        if (view is TextView && view.text.toString() == value) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) label(view.getChildAt(index), value)?.let { return it }
        return null
    }

    private fun unavailableTextState(reader: ReaderModel, root: View): String {
        fun describe(view: View?) = view?.let {
            "shown=${it.isShown}, attached=${it.isAttachedToWindow}, visibility=${it.visibility}, " +
                "size=${it.width}x${it.height}, layoutRequested=${it.isLayoutRequested}"
        } ?: "missing"
        val status = label(root, "Text is unavailable.")
        val retry = label(root, "Retry text")
        val viewport = generateSequence(retry?.parent) { it.parent }.filterIsInstance<NativeVerticalViewport>().firstOrNull()
        return "epoch=${reader.documentId}, textMode=${reader.textMode}, continuous=${reader.info?.continuous}, " +
            "textPresent=${reader.text != null}, textLoading=${reader.textLoading}, errorPresent=${reader.error != null}, " +
            "generation=${textGeneration(reader)}; status[${describe(status)}], retry[${describe(retry)}], " +
            "viewport[${describe(viewport)}], root[${describe(root)}]"
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, timeoutDetail: (() -> String)? = null,
        condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition() }
            if (ready) return
            if (SystemClock.uptimeMillis() >= deadline) {
                var detail: String? = null
                if (timeoutDetail != null) scenario.onActivity { detail = timeoutDetail() }
                throw AssertionError(detail?.let { "Timed out waiting for text recovery ($it)" } ?: "Timed out waiting for text recovery")
            }
            SystemClock.sleep(25)
        }
    }
}
