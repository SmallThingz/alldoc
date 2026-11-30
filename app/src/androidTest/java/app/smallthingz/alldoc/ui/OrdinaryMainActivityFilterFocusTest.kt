package app.smallthingz.alldoc.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.widget.PopupWindow
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import app.smallthingz.alldoc.state.LibraryCategory
import app.smallthingz.alldoc.state.LibraryQuery
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import smallthingz.ui.animation.SpringValue
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeLabeledTextFieldStyle
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.reverb.ReverbDesign

/** Real Home; never forces row focus, touch mode or component styling. */
@RunWith(AndroidJUnit4::class)
class OrdinaryMainActivityFilterFocusTest {
    private val persistence = ReaderActivityPersistenceRule()
    private val deadline = ReaderNativePortDeadline()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(deadline).around(persistence)

    @Test fun keyboardOpenedFilterRetainsNaturalFocusAcrossTheme() = runCase(keyboard = true)

    /** Diagnostic only: no invented first-row focus expectation for touch opening. */
    @Test fun touchOpenedFilterRecordsUntouchedFocusAcrossTheme() = runCase(keyboard = false)

    @android.annotation.TargetApi(34)
    private fun runCase(keyboard: Boolean) {
        check(Build.VERSION.SDK_INT >= 34)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = requireNotNull(args.getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        OrdinaryMainActivityScope.checkAdmission()
        val directory = File(instrumentation.targetContext.cacheDir, "home-filter-$nonce")
        check(directory.mkdir()) { "Evidence nonce must be fresh" }
        val method = if (keyboard) "keyboardOpenedFilterRetainsNaturalFocusAcrossTheme"
            else "touchOpenedFilterRecordsUntouchedFocusAcrossTheme"
        val receipt = JSONObject().put("nonce", nonce)
            .put("selector", "app.smallthingz.alldoc.ui.OrdinaryMainActivityFilterFocusTest#$method")
            .put("fixture", "real Home; method-private persistence; no documents")
            .put("entry", if (keyboard) "owned-window keyboard queue" else "owned-window touchscreen queue")
            .put("appearanceQualification", if (keyboard) "PENDING_NATURAL_KEYBOARD_AND_PARENT_IMAGE_REVIEW"
                else "UNQUALIFIED_TOUCH_APPEARANCE_DIAGNOSTIC_ONLY")
            .put("lightHomeSurfaceLabel", "PENDING_SEPARATE_ACTIVITY_PIXEL_ORACLE")
            .put("captures", JSONArray()).put("events", JSONArray()).put("phases", JSONArray())
            .put("captureStatus", "incomplete_or_failed")
            .put("parentRenderedImageReview", "PENDING")
            .put("escapeDelivery", "exact attached popup BaseInputConnection queue; post-IME, not hardware/pre-IME evidence")
        val end = deadline.conditionDeadline(35_000)
        try {
            persistence.runOrdinaryHome { scenario ->
                Session(scenario, directory, receipt, end, keyboard).run()
            }
            // Captures + owned task cleanup completed, not a substitute for the runner's final result.
            receipt.put("captureStatus", "captured")
        } catch (failure: Throwable) {
            receipt.put("failure", failure.javaClass.name + ": " + failure.message)
                .put("failureKind", if (receipt.optJSONObject("lastAwait")?.optString("outcome") == "READINESS_TIMEOUT")
                    "READINESS_TIMEOUT" else if (failure is AssertionError) "ASSERTION_FAILURE" else "EXCEPTION")
                .put("failureAt", failure.stackTrace.firstOrNull()?.toString() ?: "unknown")
            throw failure
        } finally {
            File(directory, "receipt.json").writeText(receipt.toString(2))
        }
    }

    @android.annotation.TargetApi(34)
    private inner class Session(
        val scenario: ActivityScenario<MainActivity>, val directory: File,
        val receipt: JSONObject, val end: Long, val keyboard: Boolean,
    ) {
        lateinit var activity: MainActivity
        lateinit var model: ReaderModel
        lateinit var controls: NativeLibraryControls
        lateinit var filter: View
        lateinit var popup: PopupWindow
        lateinit var panel: NativeGroupLayout
        lateinit var activityToken: android.os.IBinder
        lateinit var popupRoot: View
        lateinit var popupToken: android.os.IBinder
        lateinit var initialQuery: LibraryQuery
        private var initialSelection: NativeLibraryQuerySnapshot? = null
        private var lightHomeObservation: JSONObject? = null
        private val lightHomeErrors = JSONArray()
        private fun searchField() = nativeTestViews(controls).filterIsInstance<NativeLabeledTextField>().single()
        private fun fieldValue(field: NativeLabeledTextField, name: String): Any =
            requireNotNull(NativeLabeledTextField::class.java.getDeclaredField(name).apply { isAccessible = true }.get(field))
        private fun floatingLabelSettled(): Boolean {
            val field = searchField()
            val motion = fieldValue(field, "labelMotion") as SpringValue<*, *>
            return !motion.isRunning && kotlin.math.abs((motion.value as Float) - 1f) < .0001f &&
                kotlin.math.abs((motion.targetValue as Float) - 1f) < .0001f && !field.isLayoutRequested
        }

        fun main(action: () -> Unit) {
            deadline.check(end)
            scenario.onActivity { owner ->
                OrdinaryMainActivityScope.verify(owner)
                if (::activity.isInitialized) assertSame(activity, owner)
                else activity = owner
                if (::activityToken.isInitialized) assertSame(activityToken, activity.window.decorView.windowToken)
                action()
            }
        }

        private fun homeReadinessState(): JSONObject {
            val decor = activity.window.decorView
            val found = nativeTestViews(decor).filterIsInstance<NativeLibraryControls>().toList()
            return JSONObject().put("windowFocused", decor.hasWindowFocus())
                .put("librarySettingsLoaded", model.librarySettingsLoaded.value)
                .put("readerVisible", model.readerVisible).put("documentHashAbsent", model.documentHash == null)
                .put("appearance", model.appAppearance.toString()).put("requestedQuery", model.libraryRequestedQuery.text)
                .put("focus", focus(decor)).put("visibleControls", found.count { it.isShown })
                .put("controls", JSONArray(found.map { current ->
                    val button = nativeTestViews(current).singleOrNull { it.contentDescription == "Filter documents" }
                    JSONObject().put("visibility", current.visibility).put("shown", current.isShown)
                        .put("enabled", current.isEnabled).put("width", current.width)
                        .put("layoutRequested", current.isLayoutRequested).put("windowFocused", current.hasWindowFocus())
                        .put("query", current.querySnapshot()?.query ?: JSONObject.NULL)
                        .put("filterShown", button?.isShown ?: false).put("filterEnabled", button?.isEnabled ?: false)
                        .put("filterWidth", button?.width ?: 0)
                }))
        }

        fun await(label: String, ready: () -> Boolean) {
            val until = minOf(end, deadline.conditionDeadline(3_000))
            val observation = JSONObject().put("label", label).put("deadlineElapsedMs", until).put("outcome", "WAITING")
            receipt.put("lastAwait", observation)
            while (true) {
                var done = false
                observation.put("predicateReturned", false).put("ready", JSONObject.NULL)
                    .put("stateObservedThisPoll", false).put("elapsedMs", SystemClock.elapsedRealtime())
                try {
                    main {
                        try {
                            done = ready()
                            observation.put("predicateReturned", true).put("ready", done)
                        } finally {
                            // Diagnostic failure must never replace the original readiness/ownership assertion.
                            runCatching { observation.put("state", homeReadinessState()).put("stateElapsedMs", SystemClock.elapsedRealtime())
                                .put("stateObservedThisPoll", true) }
                                .onFailure { observation.put("stateDiagnosticError", it.toString()) }
                        }
                    }
                } catch (failure: Throwable) {
                    observation.put("outcome", "ASSERTION_OR_OWNERSHIP_FAILURE").put("failure", failure.toString())
                    throw failure
                }
                if (done) { observation.put("outcome", "READY"); return }
                if (SystemClock.elapsedRealtime() >= until) {
                    observation.put("outcome", "READINESS_TIMEOUT")
                    fail(label)
                }
                SystemClock.sleep(20)
            }
        }

        fun homeOwner() {
            assertTrue(activity.window.decorView.hasWindowFocus())
            assertTrue(controls.isAttachedToWindow && controls.isShown)
            assertSame(activity.window.decorView, controls.rootView)
            assertEquals(0, controls.display.displayId)
            assertFalse(model.readerVisible)
            assertNull(model.documentHash)
            assertNull(controls.currentFilterMenu)
        }

        fun popupOwner() {
            assertSame(popup, controls.currentFilterMenu)
            assertTrue(popup.isShowing && popup.contentView.isAttachedToWindow && popup.contentView.hasWindowFocus())
            assertTrue(panel.isAttachedToWindow && panel.isShown)
            assertSame(popupRoot, popup.contentView.rootView)
            assertSame(popupRoot, panel.rootView)
            assertSame(popupToken, panel.windowToken)
            assertNotSame(activity.window.decorView, popupRoot)
            assertEquals(requireNotNull(activity.window.decorView.applicationWindowToken), popupRoot.applicationWindowToken)
            assertEquals(0, panel.display.displayId)
            assertFalse(model.readerVisible)
            assertNull(model.documentHash)
        }

        fun stateUnchanged() {
            assertEquals(initialQuery, model.libraryRequestedQuery)
            assertEquals(initialQuery.excluded, model.libraryHiddenTypes)
            assertEquals(initialQuery.sort, model.librarySort)
            assertEquals(initialSelection, controls.querySnapshot())
        }

        fun key(code: Int, inPopup: Boolean = code == KeyEvent.KEYCODE_ESCAPE) {
            // A single owned root receives the whole key pair. Never global injection.
            main {
                require(!inPopup || code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_ESCAPE)
                if (inPopup) popupOwner() else homeOwner()
                require(code in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_ESCAPE))
                if (code == KeyEvent.KEYCODE_ENTER) {
                    assertSame(filter, activity.window.decorView.findFocus())
                    assertFalse(filter.isInTouchMode)
                }
                val root = if (inPopup) popup.contentView.rootView else activity.window.decorView
                val token = requireNotNull(root.windowToken)
                receipt.getJSONArray("events").put(JSONObject().put("keyCode", code)
                    .put("elapsedMs", SystemClock.elapsedRealtime()).put("root", System.identityHashCode(root))
                    .put("token", token.toString()).put("beforeFocus", focus(root)))
                val downTime = SystemClock.uptimeMillis()
                fun event(action: Int) = KeyEvent(downTime, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                if (inPopup) {
                    // Public target-view connection queues genuine keys at this root's post-IME stage.
                    // This does not claim pre-IME/hardware keyboard delivery. No null-target fallback.
                    assertTrue(root.isAttachedToWindow && root.isShown && root.hasWindowFocus())
                    assertNotSame(activity.window.decorView, root)
                    assertEquals(activity.window.decorView.applicationWindowToken, root.applicationWindowToken)
                    val connection = BaseInputConnection(root, false)
                    // BaseInputConnection may return false after enqueueing; observe the window result.
                    try { connection.sendKeyEvent(event(KeyEvent.ACTION_DOWN)) }
                    finally {
                        assertTrue(root.isAttachedToWindow && root.hasWindowFocus())
                        assertSame(token, root.windowToken)
                        connection.sendKeyEvent(event(KeyEvent.ACTION_UP))
                    }
                } else {
                    activity.window.injectInputEvent(event(KeyEvent.ACTION_DOWN))
                    activity.window.injectInputEvent(event(KeyEvent.ACTION_UP))
                }
                assertSame(token, root.windowToken)
            }
        }

        fun touchFilter() {
            main {
                homeOwner()
                val visible = Rect()
                assertTrue(filter.isShown && filter.isEnabled && filter.getGlobalVisibleRect(visible))
                assertEquals(filter.width, visible.width()); assertEquals(filter.height, visible.height())
                val location = IntArray(2).also(filter::getLocationInWindow)
                val downTime = SystemClock.uptimeMillis()
                val token = requireNotNull(activity.window.decorView.windowToken)
                receipt.getJSONArray("events").put(JSONObject().put("touch", "Filter documents")
                    .put("token", token.toString()).put("boundsInWindow", rect(Rect(location[0], location[1],
                        location[0] + filter.width, location[1] + filter.height))))
                fun event(action: Int) = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    location[0] + filter.width / 2f, location[1] + filter.height / 2f, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                // Window/ViewRoot owns queued event objects. Do not recycle while in flight.
                activity.window.injectInputEvent(event(MotionEvent.ACTION_DOWN))
                activity.window.injectInputEvent(event(MotionEvent.ACTION_UP))
                assertSame(token, activity.window.decorView.windowToken)
            }
        }

        fun run() {
            main {
                val owners = ViewModelProvider(activity)
                model = owners[ReaderModel::class.java]
                val app = model.getApplication<Application>()
                assertEquals(persistence.context.filesDir, app.filesDir)
                assertNotEquals(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, app.filesDir)
                assertSame(app, owners[ReaderAccessModel::class.java].getApplication<Application>())
                assertSame(app, owners[MarkdownEditModel::class.java].getApplication<Application>())
                model.updateAppAppearance(AppAppearance(AppTheme.LIGHT, paper = false, tint = false))
            }
            // A fresh real Home opens Recents; Library owns the search/filter controls.
            // This is explicit fixture navigation, not evidence of keyboard tab activation.
            await("Owned Home Library action and private settings must settle") {
                val library = nativeTestTextAction(activity.window.decorView, "Library")
                activity.window.decorView.hasWindowFocus() && !model.readerVisible && model.documentHash == null &&
                    model.librarySettingsLoaded.value && library?.let { it.isAttachedToWindow && it.isShown && it.isEnabled && it.width > 0 } == true
            }
            main {
                val library = requireNotNull(nativeTestTextAction(activity.window.decorView, "Library"))
                assertSame(activity.window.decorView, library.rootView)
                assertTrue(library.isAttachedToWindow && library.isShown && library.isEnabled)
                receipt.getJSONArray("events").put(JSONObject().put("setupAction", "Library.performClick")
                    .put("before", homeReadinessState()))
                assertTrue("The owned Library navigation action is accepted", library.performClick())
            }
            await("Actual Home controls and private library settings must settle") {
                val found = nativeTestViews(activity.window.decorView).filterIsInstance<NativeLibraryControls>()
                    .filter { it.isShown }.toList()
                if (found.size != 1 || !model.librarySettingsLoaded.value || model.readerVisible) false
                else {
                    controls = found.single()
                    filter = nativeTestViews(controls).single { it.contentDescription == "Filter documents" }
                    filter.isShown && filter.isEnabled && filter.width > 0 && controls.hasWindowFocus() &&
                        !controls.isLayoutRequested && model.appAppearance == AppAppearance(AppTheme.LIGHT, false, false)
                }
            }
            // Seed the owned editor without focus/input injection. Its existing TextWatcher updates
            // Home's local query and then the private model; a model-only write leaves Home blank.
            main {
                homeOwner()
                val before = activity.window.decorView.findFocus()
                val editor = searchField().editor
                assertTrue("Query setup uses the enabled owned editor", editor.isAttachedToWindow && editor.isShown && editor.isEnabled)
                assertSame(activity.window.decorView, editor.rootView)
                editor.setText("draft")
                assertSame("Query setup preserves natural Home focus", before, activity.window.decorView.findFocus())
                receipt.getJSONArray("events").put(JSONObject().put("setupAction", "owned editor setText")
                    .put("query", "draft").put("after", homeReadinessState()))
            }
            await("Real Home displays the private query and settles its floating label") {
                model.libraryRequestedQuery.text == "draft" && controls.querySnapshot()?.query == "draft" &&
                    !controls.isLayoutRequested
            }
            main {
                homeOwner()
                activityToken = requireNotNull(activity.window.decorView.windowToken)
                val safe = requireNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView))
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val clipped = Rect().also { assertTrue(filter.getGlobalVisibleRect(it)) }
                assertEquals(filter.width, clipped.width()); assertEquals(filter.height, clipped.height())
                val xy = IntArray(2).also(filter::getLocationOnScreen)
                val visible = Rect(xy[0], xy[1], xy[0] + filter.width, xy[1] + filter.height)
                val decor = activity.window.decorView
                val origin = IntArray(2).also(decor::getLocationOnScreen)
                assertTrue(Rect(origin[0] + safe.left, origin[1] + safe.top,
                    origin[0] + decor.width - safe.right, origin[1] + decor.height - safe.bottom).contains(visible))
                initialQuery = model.libraryRequestedQuery.copy(excluded = model.libraryHiddenTypes.toSet())
                receipt.put("sourceState", JSONObject().put("query", initialQuery.text)
                    .put("excluded", JSONArray(initialQuery.excluded.map { it.name }))
                    .put("sort", initialQuery.sort.name).put("documentHash", JSONObject.NULL))
            }
            if (keyboard) {
                var reached = false
                for (step in 0 until 12) {
                    main { reached = filter.hasFocus() && !filter.isInTouchMode }
                    if (reached) break
                    var previous: View? = null
                    var beganInTouchMode = false
                    main {
                        previous = activity.window.decorView.findFocus()
                        beganInTouchMode = filter.isInTouchMode
                    }
                    key(KeyEvent.KEYCODE_TAB)
                    await("Tab must enter keyboard mode or naturally move Home focus") {
                        homeOwner()
                        val current = activity.window.decorView.findFocus()
                        !filter.isInTouchMode && current != null && (beganInTouchMode || current !== previous)
                    }
                }
                main { assertTrue("Filter was not reached within12 natural Tabs", filter.hasFocus() && !filter.isInTouchMode) }
                key(KeyEvent.KEYCODE_ENTER)
            } else touchFilter()
            await("Filter must open its own popup window") {
                controls.currentFilterMenu?.let { menu ->
                    if (!menu.isShowing || !menu.contentView.hasWindowFocus()) false else {
                        popup = menu
                        panel = (menu.contentView as ViewGroup).getChildAt(0) as NativeGroupLayout
                        popupRoot = menu.contentView.rootView
                        popupToken = requireNotNull(panel.windowToken)
                        panel.isLaidOut && panel.width >= 64 && panel.height > controls.context.readerDp(8)
                    }
                } ?: false
            }
            main { initialSelection = controls.querySnapshot() }
            var firstFocus: View? = null
            for (phase in 0..1) {
                val appearance = AppAppearance(if (phase == 0) AppTheme.LIGHT else AppTheme.DARK, false, false)
                main { if (phase == 1) model.updateAppAppearance(appearance) }
                var fill = 0
                var range = 0L
                await("Real Home propagates the retained popup theme") {
                    popupOwner()
                    val theme = NativeReaderTheme.palette(activity, appearance)
                    fill = ReverbDesign.appearance.modals.anchoredPanel.surfaceColor(theme.colorScheme)
                    range = AllDocAppearance.foregroundBackground(NativeControlStyle(theme).palette, fill).paintedTextSurface
                    model.appAppearance == appearance && panel.paintedTextSurface == range && !panel.isLayoutRequested
                }
                main {
                    val phaseState = JSONObject().put("phase", phase).put("theme", appearance.theme.name)
                        .put("focus", focus(popup.contentView)).put("expectedArgb", argb(fill))
                        .put("paintedTextSurface", panel.paintedTextSurface.toString())
                        .put("frameworkUiMode", activity.resources.configuration.uiMode)
                    val highlight = TypedValue()
                    if (activity.theme.resolveAttribute(android.R.attr.colorControlHighlight, highlight, true)) {
                        phaseState.put("frameworkHighlightType", highlight.type)
                            .put("frameworkHighlightData", highlight.data).put("frameworkHighlightResource", highlight.resourceId)
                    }
                    receipt.getJSONArray("phases").put(phaseState)
                }
                if (phase == 0) settleLightLabelForObservation()
                // Preserve both real frames BEFORE testing the untouched focus/color expectation.
                capture(activity.findViewById(android.R.id.content), phase, "activity")
                val sample = capture(panel, phase, "popup")
                main {
                    popupOwner(); stateUnchanged()
                    val chips = nativeTestViews(panel).filterIsInstance<NativeChip>().toList()
                    assertEquals(LibraryCategory.available.size, chips.size)
                    for (type in LibraryCategory.available) assertEquals(type !in initialQuery.excluded,
                        chips.single { it.contentDescription == "Library: ${type.label}" }.isChecked)
                    if (keyboard) {
                        assertFalse(popup.contentView.isInTouchMode)
                        val expectedRow = chips.single { it.contentDescription == "Library: ${LibraryCategory.available.first().label}" }
                        assertSame("Keyboard opening must naturally focus the first category", expectedRow, popup.contentView.findFocus())
                        if (phase == 0) firstFocus = expectedRow else assertSame(firstFocus, expectedRow)
                        val rowBounds = Rect(0, 0, expectedRow.width, expectedRow.height)
                        panel.offsetDescendantRectToMyCoords(expectedRow, rowBounds)
                        assertTrue("Sample must be outside the natural row focus indication",
                            controls.context.readerDp(4) + 2 <= rowBounds.top)
                        assertEquals(range, panel.paintedTextSurface)
                        if (phase == 1) {
                            val foreground = NativeReaderTheme.palette(activity, appearance).colorScheme.surfaceContainerHigh
                            val expectedPopup = darkPopupFromForeground(foreground)
                            assertEquals("DARK anchored popup uses the foreground role plus4% white", expectedPopup, fill)
                            receipt.getJSONArray("phases").getJSONObject(phase)
                                .put("popupRoleBaseArgb", argb(foreground)).put("popupRoleExpectedArgb", argb(expectedPopup))
                        }
                        assertTrue("Foreground grain must remain visible", sample.distinct().size > 1)
                        assertTrue("Actual unfocused padding must match this phase", sample.all { pixel ->
                            pixel ushr 24 == 255 && listOf(0, 8, 16).all { shift ->
                                kotlin.math.abs(((pixel ushr shift) and 255) - ((fill ushr shift) and 255)) <= 24
                            }
                        })
                    } else if (phase == 0) {
                        assertTrue("Touch input must enter actual touch mode", popup.contentView.isInTouchMode)
                    }
                    receipt.getJSONArray("phases").getJSONObject(phase).put("naturalFocusOracle",
                        if (keyboard) "PASS" else "UNTOUCHED_TOUCH_DIAGNOSTIC")
                }
                if (phase == 0) assertLightHomeObservation()
            }
            if (keyboard) {
                val secondLabel = "Library: ${LibraryCategory.available[1].label}"
                lateinit var second: NativeChip
                main {
                    second = nativeTestViews(panel).filterIsInstance<NativeChip>()
                        .single { it.contentDescription == secondLabel }
                    assertSame(firstFocus, popup.contentView.findFocus())
                }
                key(KeyEvent.KEYCODE_TAB, inPopup = true)
                await("Popup Tab naturally focuses the second category") {
                    popupOwner(); stateUnchanged()
                    popup.contentView.findFocus() === second
                }
                main { panel.requestLayout() }
                await("Retained popup completes a later layout") {
                    popupOwner()
                    !panel.isLayoutRequested && !popup.contentView.isLayoutRequested
                }
                main {
                    stateUnchanged()
                    assertSame("Opening focus must not reset later keyboard navigation", second,
                        popup.contentView.findFocus())
                    receipt.put("popupTabAfterRelayout", focus(popup.contentView))
                }
            }
            key(KeyEvent.KEYCODE_ESCAPE)
            await("Escape dismisses the exact retained popup") {
                controls.currentFilterMenu == null && !popup.isShowing && activity.window.decorView.hasWindowFocus()
            }
            main {
                homeOwner(); stateUnchanged()
                if (keyboard) assertSame("Escape naturally restores Filter focus", filter, activity.window.decorView.findFocus())
                receipt.put("escapeDismissed", true).put("homeFocusAfter", focus(activity.window.decorView))
            }
        }

        private fun <T> labelObservation(stage: String, action: () -> T): T? {
            // Only label reflection/geometry/math is deferred; window ownership and I/O stay fail-fast.
            try { return action() }
            catch (failure: Exception) { recordLabelError(stage, failure) }
            catch (failure: AssertionError) { recordLabelError(stage, failure) }
            return null
        }

        private fun recordLabelError(stage: String, failure: Throwable) {
            lightHomeErrors.put(JSONObject().put("stage", stage).put("error", failure.javaClass.name + ": " + failure.message))
            val metrics = lightHomeObservation ?: JSONObject().put("scope", "LIGHT real-Home Activity surface/label")
                .also { lightHomeObservation = it }
            metrics.put("status", "INVALID_LABEL_OBSERVATION").put("errors", lightHomeErrors)
            receipt.put("lightHomeSurfaceLabel", metrics)
        }

        private fun ownedLabelField(): NativeLabeledTextField? {
            val field = labelObservation("find label component") { searchField() } ?: return null
            assertTrue(field.isAttachedToWindow)
            assertSame(activityToken, field.windowToken)
            assertSame(activity.window.decorView, field.rootView)
            return field
        }

        private fun settleLightLabelForObservation() {
            val until = minOf(end, deadline.conditionDeadline(2_000))
            while (true) {
                var ready = false
                main {
                    popupOwner()
                    if (ownedLabelField() != null) ready = labelObservation("label settling") { floatingLabelSettled() } == true
                }
                if (ready || lightHomeErrors.length() != 0) return
                if (SystemClock.elapsedRealtime() >= until) {
                    recordLabelError("label settling", AssertionError("Floating label did not settle")); return
                }
                SystemClock.sleep(20)
            }
        }

        private fun observedLabelProbe(): HomeLabelProbe? {
            val field = ownedLabelField() ?: return null
            return labelObservation("label geometry/color probe") { homeLabelProbe(field) }
        }

        private fun homeLabelProbe(field: NativeLabeledTextField): HomeLabelProbe {
            // Read-only observations of the pinned component; never draw it to a software bitmap.
            assertEquals("Find documents", fieldValue(field, "fieldLabel"))
            assertTrue(floatingLabelSettled())
            val visible = Rect().also { assertTrue(field.getGlobalVisibleRect(it)) }
            assertEquals(field.width, visible.width()); assertEquals(field.height, visible.height())
            val location = IntArray(2).also(field::getLocationInWindow)
            val cutout = RectF(fieldValue(field, "cutoutBounds") as RectF).apply {
                offset(location[0].toFloat(), location[1].toFloat())
            }
            val body = Rect(fieldValue(field, "fieldBounds") as Rect).apply { offset(location[0], location[1]) }
            val style = fieldValue(field, "componentStyle") as NativeLabeledTextFieldStyle
            val ink = NativeLabeledTextField::class.java.getDeclaredMethod("labelColor")
                .apply { isAccessible = true }.invoke(field) as Int
            val theme = NativeReaderTheme.palette(activity, AppAppearance(AppTheme.LIGHT, false, false))
            return HomeLabelProbe(field, cutout, body, ink, theme.surface, theme.field,
                (style.cutoutPaddingDp * field.resources.displayMetrics.density).roundToInt().toFloat(),
                ceil(style.editorStyle.radiusDp * field.resources.displayMetrics.density).toInt())
        }

        private fun observeLightHome(bitmap: Bitmap, crop: Rect, probe: HomeLabelProbe, capture: JSONObject) {
            val cutout = RectF(probe.cutout).apply { offset(-crop.left.toFloat(), -crop.top.toFloat()) }
            val body = Rect(probe.body).apply { offset(-crop.left, -crop.top) }
            val metrics = JSONObject().put("scope", "LIGHT real-Home Activity surface/label; separate from popup focus")
                .put("label", "Find documents").put("labelArgb", argb(probe.ink))
                .put("expectedHomeSurfaceArgb", argb(probe.surface)).put("expectedFieldArgb", argb(probe.field))
                .put("cutoutInCrop", JSONArray(listOf(cutout.left, cutout.top, cutout.right, cutout.bottom)))
                .put("fieldBoundsInCrop", rect(body)).put("status", "OBSERVED_PENDING_ASSERTIONS")
                .put("errors", lightHomeErrors).put("fieldCornerRadiusCeilPx", probe.radius)
            lightHomeObservation = metrics
            capture.put("lightHomeSurfaceLabel", metrics)
            receipt.put("lightHomeSurfaceLabel", metrics)
            // Both gutters must retain the component's actual cutout padding, not a guessed label width.
            require(cutout.left > body.left && cutout.right < body.right && probe.padding >= 4f)
            val left = ceil(cutout.left).toInt() + 1
            val right = floor(cutout.right).toInt() - 1
            val top = ceil(cutout.top).toInt() + 1
            val bottom = floor(cutout.bottom).toInt() - 1
            val upper = listOf(Rect(left, top, left + 2, body.top - 1), Rect(right - 2, top, right, body.top - 1))
            // Only sample below-label gutters proven inside the rounded fill's flat horizontal span.
            // The near-left gutter may expose parent pixels around the rounded top-left corner.
            val lower = listOf(Rect(left, body.top + 1, left + 2, bottom), Rect(right - 2, body.top + 1, right, bottom))
                .filter { it.left >= body.left + probe.radius + 2 && it.right <= body.right - probe.radius - 2 }
            require(lower.isNotEmpty()) { "No label gutter lies safely inside the rounded field fill" }
            val glyphs = Rect(ceil(cutout.left + probe.padding).toInt(), ceil(cutout.top).toInt(),
                floor(cutout.right - probe.padding).toInt(), floor(cutout.bottom).toInt())
            val bounds = Rect(0, 0, bitmap.width, bitmap.height)
            fun pixels(rectangle: Rect): List<Int> {
                require(!rectangle.isEmpty && bounds.contains(rectangle) && rectangle.width().toLong() * rectangle.height() <= 65_536)
                val values = IntArray(rectangle.width() * rectangle.height())
                bitmap.getPixels(values, 0, rectangle.width(), rectangle.left, rectangle.top, rectangle.width(), rectangle.height())
                return values.toList()
            }
            fun near(a: Int, b: Int, tolerance: Int) = a ushr 24 == 255 && b ushr 24 == 255 &&
                listOf(0, 8, 16).all { kotlin.math.abs(((a ushr it) and 255) - ((b ushr it) and 255)) <= tolerance }
            val above = upper.flatMap(::pixels)
            val below = lower.flatMap(::pixels)
            val upperGlyphs = Rect(glyphs.left, glyphs.top, glyphs.right, body.top - 1)
            pixels(upperGlyphs) // Validate complete containment before reading positions.
            val inkPositions = mutableListOf<Triple<Int, Int, Int>>()
            for (y in upperGlyphs.top until upperGlyphs.bottom) for (x in upperGlyphs.left until upperGlyphs.right) {
                val color = bitmap.getPixel(x, y)
                if (near(color, probe.ink, 8)) inkPositions.add(Triple(x, y, color))
            }
            val ink = inkPositions.map { it.third }
            val bins = inkPositions.map { ((it.first - upperGlyphs.left) * 3 / upperGlyphs.width()).coerceAtMost(2) }.toSet()
            val background = (above + below).distinct()
            val contrast = if (ink.isEmpty() || background.any { it ushr 24 != 255 }) 0.0
                else ink.distinct().minOf { foreground -> background.minOf { ColorUtils.calculateContrast(foreground, it) } }
            val declaredContrast = if (background.any { it ushr 24 != 255 } || probe.ink ushr 24 != 255) 0.0
                else background.minOf { ColorUtils.calculateContrast(probe.ink, it) }
            metrics.put("aboveSampleRects", JSONArray(upper.map(::rect))).put("belowSampleRects", JSONArray(lower.map(::rect)))
                .put("glyphBoundsInCrop", rect(glyphs)).put("aboveArgb", JSONArray(above.distinct().map(::argb)))
                .put("belowArgb", JSONArray(below.distinct().map(::argb))).put("observedInkArgb", JSONArray(ink.distinct().map(::argb)))
                .put("upperGlyphBoundsInCrop", rect(upperGlyphs)).put("upperInkHorizontalBins", JSONArray(bins.sorted()))
                .put("upperInkPositions", JSONArray(inkPositions.take(128).map { (x, y, color) ->
                    JSONArray(listOf(x, y, argb(color), listOf(0, 8, 16).maxOf {
                        kotlin.math.abs(((color ushr it) and 255) - ((probe.ink ushr it) and 255)) }))
                })).put("inkPositionListTruncated", inkPositions.size > 128)
                .put("observedUpperInkPixelCount", ink.size).put("minimumObservedContrast", contrast)
                .put("minimumDeclaredContrast", declaredContrast)
                .put("aboveMatchesLightSurface", above.all { near(it, probe.surface, 24) })
                .put("belowMatchesLightField", below.all { near(it, probe.field, 24) })
        }

        private fun assertLightHomeObservation() {
            val metrics = requireNotNull(lightHomeObservation)
            assertEquals("Invalid LIGHT label observation: $lightHomeErrors", 0, lightHomeErrors.length())
            assertTrue("LIGHT Home must paint the surface above its floating label", metrics.getBoolean("aboveMatchesLightSurface"))
            assertTrue("LIGHT Home must paint the field below its floating label", metrics.getBoolean("belowMatchesLightField"))
            assertTrue("LIGHT label geometry and color must stay stable across committed frames and PixelCopy",
                metrics.getBoolean("committedFramesStable") && metrics.getBoolean("copySnapshotStable"))
            assertTrue("Actual upper Find documents ink must span the captured label, not just its readable lower half",
                metrics.getInt("observedUpperInkPixelCount") >= 8 && metrics.getJSONArray("upperInkHorizontalBins").length() == 3)
            assertTrue("Declared label ink must contrast against both captured backdrops", metrics.getDouble("minimumDeclaredContrast") >= 4.5)
            assertTrue("Actual floating label must contrast against both captured backdrops",
                metrics.getDouble("minimumObservedContrast") >= 4.5)
            metrics.put("status", "PASS_ACTIVITY_SURFACE_LABEL_PIXEL_ORACLE_PARENT_REVIEW_PENDING")
        }

        fun focus(view: View): JSONObject {
            val focused = view.findFocus()
            return JSONObject().put("class", focused?.javaClass?.name ?: JSONObject.NULL)
                .put("identity", focused?.let(System::identityHashCode) ?: JSONObject.NULL)
                .put("description", focused?.contentDescription?.toString() ?: JSONObject.NULL)
                .put("inTouchMode", view.isInTouchMode)
                .put("defaultHighlight", focused?.defaultFocusHighlightEnabled ?: JSONObject.NULL)
                .put("drawableState", focused?.let { JSONArray(it.drawableState.toList()) } ?: JSONObject.NULL)
                .put("pressed", focused?.isPressed ?: JSONObject.NULL).put("hovered", focused?.isHovered ?: JSONObject.NULL)
                .put("boundsInWindow", focused?.let { v ->
                    val xy = IntArray(2).also(v::getLocationInWindow)
                    rect(Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height))
                } ?: JSONObject.NULL)
        }

        fun capture(view: View, phase: Int, role: String): IntArray {
            val commit = CountDownLatch(1)
            val callback = Runnable { commit.countDown() }
            lateinit var token: android.os.IBinder
            lateinit var root: View
            lateinit var crop: Rect
            var focusBefore: View? = null
            var labelBefore: HomeLabelProbe? = null
            var committedLabelStable = false
            fun verify() {
                popupOwner()
                assertTrue(view.isAttachedToWindow && view.isShown && view.isHardwareAccelerated)
                assertEquals(0, view.display.displayId)
            }
            main {
                verify(); token = requireNotNull(view.windowToken); root = view.rootView
                focusBefore = popup.contentView.findFocus()
                val xy = IntArray(2).also(view::getLocationInWindow)
                crop = Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
                check(crop.width() > 0 && crop.height() > 0 && crop.width().toLong() * crop.height() <= 16_777_216)
                view.viewTreeObserver.registerFrameCommitCallback(callback); view.invalidate()
            }
            fun remaining() = (minOf(end, deadline.conditionDeadline(2_000)) - SystemClock.elapsedRealtime()).coerceAtLeast(1)
            try { assertTrue("Owned $role frame commit", commit.await(remaining(), TimeUnit.MILLISECONDS)) }
            finally { scenario.onActivity { view.viewTreeObserver.unregisterFrameCommitCallback(callback) } }
            if (phase == 0 && role == "activity") {
                val secondCommit = CountDownLatch(1)
                val secondCallback = Runnable { secondCommit.countDown() }
                main {
                    labelBefore = observedLabelProbe()
                    view.viewTreeObserver.registerFrameCommitCallback(secondCallback); view.invalidate()
                }
                try { assertTrue("Second owned LIGHT Activity frame commit", secondCommit.await(remaining(), TimeUnit.MILLISECONDS)) }
                finally { scenario.onActivity { view.viewTreeObserver.unregisterFrameCommitCallback(secondCallback) } }
                main {
                    val now = observedLabelProbe()
                    committedLabelStable = labelBefore != null && labelBefore == now
                    labelBefore = now
                }
            }
            val copied = CompletableFuture<Bitmap>()
            try {
                main {
                    verify(); assertSame(token, view.windowToken); assertSame(root, view.rootView)
                    PixelCopy.request(PixelCopy.Request.Builder.ofWindow(view).setSourceRect(Rect(crop)).build(),
                        Executor { it.run() }) { result ->
                        if (result.status == PixelCopy.SUCCESS) {
                            if (!copied.complete(result.bitmap)) result.bitmap.recycle()
                        } else copied.completeExceptionally(AssertionError("$role PixelCopy status ${result.status}"))
                    }
                }
                val bitmap = copied.get(remaining(), TimeUnit.MILLISECONDS)
                try {
                    val file = File(directory, "phase-$phase-$role.png")
                    check(file.createNewFile())
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
                    val row = JSONObject().put("phase", phase).put("role", role).put("png", file.name).put("sha256", hash)
                        .put("cropInWindow", rect(crop)).put("method", "PixelCopy.ofWindow(View), after frame commit; not display composition")
                    receipt.getJSONArray("captures").put(row)
                    // Retain returned bytes even when the subsequent ownership/stability oracle fails.
                    main {
                        verify(); assertSame(token, view.windowToken); assertSame(root, view.rootView)
                        val xy = IntArray(2).also(view::getLocationInWindow)
                        assertEquals(crop, Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height))
                        row.put("focusAfter", focus(popup.contentView))
                        assertSame("Focus changed during capture", focusBefore, popup.contentView.findFocus())
                    }
                    assertEquals(crop.width(), bitmap.width); assertEquals(crop.height(), bitmap.height)
                    if (phase == 0 && role == "activity") {
                        val probe = labelBefore
                        var copyStable = false
                        main { copyStable = probe != null && probe == observedLabelProbe() }
                        if (probe != null) labelObservation("label pixel geometry/contrast") { observeLightHome(bitmap, crop, probe, row) }
                        val metrics = requireNotNull(lightHomeObservation)
                        metrics.put("committedFramesStable", committedLabelStable).put("copySnapshotStable", copyStable)
                        row.put("lightHomeSurfaceLabel", metrics)
                    }
                    if (role != "popup") return IntArray(0)
                    val sampleRect = Rect(bitmap.width / 2 - 32, controls.context.readerDp(4),
                        bitmap.width / 2 + 32, controls.context.readerDp(4) + 2)
                    val pixels = IntArray(128)
                    bitmap.getPixels(pixels, 0, 64, sampleRect.left, sampleRect.top, 64, 2)
                    row.put("sampleBoundsInCrop", rect(sampleRect)).put("sampleArgb", JSONArray(pixels.map(::argb)))
                    return pixels
                } finally { bitmap.recycle() }
            } catch (failure: Throwable) {
                copied.whenComplete { bitmap, _ -> bitmap?.takeUnless { it.isRecycled }?.recycle() }
                copied.cancel(false)
                throw failure
            }
        }
    }

    /** Independent role oracle for this fixed DARK, tint=false AMOLED fixture.
     * Shared sRGB Color.copy quantizes .04 alpha to10/255 BEFORE source-over.
     * Use integer rounded channel math, not the popup recipe under test.
     */
    private fun darkPopupFromForeground(foreground: Int): Int {
        require(foreground ushr 24 == 255)
        val alpha = (.04f * 255f).roundToInt()
        fun channel(shift: Int): Int {
            val base = (foreground ushr shift) and 255
            return (base * (255 - alpha) + 255 * alpha + 127) / 255
        }
        return (0xff shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private data class HomeLabelProbe(val owner: NativeLabeledTextField, val cutout: RectF, val body: Rect,
        val ink: Int, val surface: Int, val field: Int, val padding: Float, val radius: Int)

    private fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
    private fun argb(value: Int) = "%08x".format(value)
}
