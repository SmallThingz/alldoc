package app.smallthingz.alldoc.ui

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppTheme
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeChip
import smallthingz.ui.components.NativeLabeledTextField
import smallthingz.ui.components.NativeText
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.text.view.ParagraphView

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class NativeReaderErrorsTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun shortErrorSheetUsesNaturalHeightWithinItsCapAtLargeFont() = withErrors(fontScale = 2f) { fixture ->
        val message = "Try again."
        fixture.onMain {
            fixture.model.showError(message)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        val sheet = fixture.read { fixture.sheet() }
        val panel = sheet.contentView
        val (viewport, originalScroll) = fixture.read { (panel.parent as View) to fixture.scroll(sheet) }
        fun bounds(): Pair<Rect, Rect>? {
            if (fixture.currentSheet() !== sheet || !sheet.isShowing || !sheet.hasCurrentWindowFocus ||
                !panel.isAttachedToWindow || panel.parent !== viewport || panel.width != 320 ||
                viewport.height !in 1..640 || viewport.rootView.isLayoutRequested ||
                viewport.isLayoutRequested || panel.isLayoutRequested) return null
            val rootRect = Rect()
            val panelRect = Rect()
            if (!viewport.getGlobalVisibleRect(rootRect) || !panel.getGlobalVisibleRect(panelRect) ||
                panelRect.width() != panel.width || panelRect.height() != panel.height) return null
            return rootRect to panelRect
        }
        fun geometry(): String {
            fun rect(view: View): String {
                val visible = Rect()
                val global = if (view.getGlobalVisibleRect(visible)) visible.toShortString() else "empty"
                return "${Rect(view.left, view.top, view.right, view.bottom).toShortString()}/$global"
            }
            val scroll = originalScroll
            val close = descendants(panel).filterIsInstance<NativeChip>().firstOrNull { it.text.toString() == "Close" }
            val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
            return "same=${fixture.currentSheet() === sheet} attached=${panel.isAttachedToWindow} " +
                "focus=${sheet.hasCurrentWindowFocus} insets=${ViewCompat.getRootWindowInsets(panel)?.getInsets(types)} " +
                "root=${rect(viewport)} panel=${rect(panel)} scroll=${rect(scroll)} body=${scroll.getChildAt(0)?.let(::rect)} " +
                "canScroll=${scroll.canScrollVertically(-1)}/${scroll.canScrollVertically(1)} " +
                "row=${(close?.parent as? View)?.let(::rect)} close=${close?.let(::rect)}"
        }

        val frames = fixture.read { android.view.Choreographer.getInstance() }
        var previous: Pair<Rect, Rect>? = null
        var stable: Pair<Rect, Rect>? = null
        val observer = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val current = bounds()
                stable = current?.takeIf { it == previous }
                previous = current
                frames.postFrameCallback(this)
            }
        }
        var assertionGeometry: String? = null
        try {
            fixture.onMain {
                // Controlled window bounds exercise sizing, not actual IME delivery.
                requireNotNull(sheet.window).setLayout(320, 640)
                frames.postFrameCallback(observer)
            }
            fixture.await("The compact error sheet settles in its narrow window") {
                if (stable == null || bounds() != stable) return@await false
                assertionGeometry = geometry()
                assertTrue("Short content wraps instead of filling its allowed height",
                    sheet.contentView.height in 1 until viewport.height)
                val scroll = fixture.scroll(sheet)
                assertFalse(scroll.canScrollVertically(-1))
                assertFalse(scroll.canScrollVertically(1))
                assertEquals(message, fixture.bodyNodes().filterIsInstance<NativeText>()
                    .single { it.text.toString() == message }.text.toString())
                val close = fixture.action("Close")
                assertTrue(isDescendant(scroll, close))
                assertCompleteAction(close, close.parent as ViewGroup)
                assertTrue(close.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                true
            }
        } catch (failure: AssertionError) {
            val detail = assertionGeometry ?: fixture.read { geometry() }
            throw AssertionError("${failure.message ?: "Compact error sheet assertion failed"}. $detail", failure)
        } finally {
            fixture.onMain { frames.removeFrameCallback(observer) }
        }
        fixture.await("The compact sheet retains its owned Close action") {
            fixture.model.error == null && fixture.currentSheet() == null
        }
    }

    @Test fun errorSheetKeepsCompleteMessageAndCloseReachableAtLargeFont() = withErrors(fontScale = 2f) { fixture ->
        val message = (1..12).joinToString("\n") {
            "Failure detail $it remains available with its original explanation."
        } + "\nFinal recovery detail."
        fixture.onMain {
            fixture.model.showError(message)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        fixture.onMain {
            val sheet = fixture.sheet()
            val scroll = fixture.scroll(sheet)
            assertSame("The shared sheet owns the only vertical scroller", scroll,
                descendants(requireNotNull(sheet.window).decorView).filterIsInstance<NativeVerticalViewport>().single())
            assertTrue("The official sheet is bounded to 640dp",
                sheet.contentView.width <= (640 * sheet.contentView.resources.displayMetrics.density).roundToInt())
            val title = fixture.bodyNodes().filterIsInstance<ParagraphView>().single { it.getText() == "Error" }
            val details = fixture.bodyNodes().filterIsInstance<NativeText>().single { it.text.toString() == message }
            val close = fixture.action("Close")
            assertEquals("Error", sheet.contentView.accessibilityPaneTitle)
            assertTrue(title.isScreenReaderFocusable)
            assertTrue("The title remains visible above the diagnostic viewport", fullyVisible(title))
            assertFalse(isDescendant(scroll, title))
            assertTrue(isDescendant(scroll, details))
            assertTrue("Recovery actions share the same scroll owner", isDescendant(scroll, close))
            assertEquals(message, details.text.toString())
            requireNotNull(sheet.window).setLayout(320, 480)
        }
        fixture.await("The long sheet leaves reading context visible in a constrained window") {
            val panel = fixture.sheet().contentView
            val root = panel.parent as View
            if (root.height != 480 || panel.width != 320 || !fullyVisible(panel) || panel.isLayoutRequested) false
            else {
                val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
                val insets = ViewCompat.getRootWindowInsets(root)?.getInsets(types)
                val safe = root.height - (insets?.top ?: 0) - (insets?.bottom ?: 0)
                panel.height <= root.height - (safe * .12f).roundToInt() && fixture.scroll().canScrollVertically(1)
            }
        }
        fixture.onMain {
            requireNotNull(fixture.sheet().window).setLayout(320, 240)
        }
        fixture.await("The short large-font sheet has a bounded scroll viewport") {
            val sheet = fixture.sheet()
            val scroll = fixture.scroll(sheet)
            fullyVisible(sheet.contentView) && !scroll.isLayoutRequested &&
                scroll.width in 1..320 && scroll.height in 1..240 && scroll.canScrollVertically(1)
        }
        fixture.onMain {
            val panel = fixture.sheet().contentView
            val viewport = panel.parent as View
            assertTrue(viewport.height > 0)
            assertTrue("Long diagnostics stay within the available window",
                panel.height in 1..viewport.height)
        }
        var acceptedScroll = false
        fixture.await("The complete Close action is reachable through the owned native scroll action") {
            val close = fixture.action("Close")
            if (fullyVisible(close)) true else {
                acceptedScroll = fixture.scroll()
                    .performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) || acceptedScroll
                false
            }
        }
        fixture.onMain {
            assertTrue("The long message requires actual scrolling", acceptedScroll)
            val close = fixture.action("Close")
            val density = close.resources.displayMetrics.density
            assertTrue("Close retains a 48dp target", close.width >= 48 * density - 1 && close.height >= 48 * density - 1)
            assertTrue(fullyVisible(close))
            val details = fixture.bodyNodes().filterIsInstance<NativeText>().single { it.text.toString() == message }
            assertEquals("The last error detail is not truncated", message, details.text.toString())
            val layout = requireNotNull(details.layout)
            assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
            assertTrue(close.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("Close dismisses only the displayed error") { fixture.model.error == null && fixture.currentSheet() == null }
    }

    @Test fun diagnosticDisclosureRetainsItsOwnersAndGenericErrorsClearIt() = withErrors { fixture ->
        val message = "Could not open the selected document."
        val diagnostic = "java.io.IOException: Owned document load failed\n" +
            "\tat owned.reader.DocumentLoader.open(DocumentLoader.kt:41)\n" +
            "Caused by: java.lang.IllegalStateException: The complete original cause remains available.\n"
        val presentation = ReaderModel.ErrorPresentation(message, diagnostic)
        fixture.onMain {
            fixture.model.showError(presentation)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        lateinit var retainedSheet: NativeActionSheet
        lateinit var retainedScroll: NativeVerticalViewport
        lateinit var retainedBody: View
        lateinit var details: NativeChip
        lateinit var diagnosticBody: NativeText
        lateinit var detailsLabel: String
        lateinit var hideDetailsLabel: String
        fixture.onMain {
            retainedSheet = fixture.sheet()
            retainedScroll = fixture.scroll(retainedSheet)
            detailsLabel = retainedSheet.context.getString(app.smallthingz.alldoc.R.string.action_details)
            hideDetailsLabel = retainedSheet.context.getString(app.smallthingz.alldoc.R.string.action_hide_details)
            details = fixture.action(detailsLabel)
            diagnosticBody = fixture.bodyNodes().filterIsInstance<NativeText>()
                .single { it.text.toString() == diagnostic }
            retainedBody = diagnosticBody.parent as View
            assertSame(presentation, fixture.model.errorPresentation)
            assertEquals(message, fixture.model.error)
            assertFalse("The full diagnostic is collapsed by default", diagnosticBody.isShown)
            assertEquals(View.GONE, diagnosticBody.visibility)
            assertEquals("Collapsed disclosure retains all original lines and its trailing newline",
                diagnostic, diagnosticBody.text.toString())
            assertTrue(isDescendant(retainedScroll, details))
            assertTrue(isDescendant(retainedScroll, diagnosticBody))
            assertTrue(details.requestFocusFromTouch())
            assertTrue(details.hasFocus())
            details.performClick()
            assertSame(details, fixture.action(hideDetailsLabel))
            assertTrue(details.hasFocus())
            assertTrue(diagnosticBody.isShown)
            assertEquals(diagnostic, diagnosticBody.text.toString())
        }
        fixture.awaitSheet()
        fixture.onMain {
            assertSame(retainedSheet, fixture.sheet())
            assertSame(retainedScroll, fixture.scroll())
            assertSame(retainedBody, diagnosticBody.parent)
            assertSame(details, fixture.action(hideDetailsLabel))
            assertTrue("Expanded layout retains the focused disclosure control", details.hasFocus())
            assertTrue(diagnosticBody.isShown)
            assertEquals(diagnostic, diagnosticBody.text.toString())
            fixture.model.updateAppTheme(if (fixture.model.appTheme == AppTheme.DARK) AppTheme.LIGHT else AppTheme.DARK)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        fixture.onMain {
            assertSame(presentation, fixture.model.errorPresentation)
            assertSame(retainedSheet, fixture.sheet())
            assertSame(retainedScroll, fixture.scroll())
            assertSame(retainedBody, diagnosticBody.parent)
            assertSame(details, fixture.action(hideDetailsLabel))
            assertSame(diagnosticBody, fixture.bodyNodes().filterIsInstance<NativeText>()
                .single { it.text.toString() == diagnostic })
            assertTrue("Palette binding retains the focused disclosure control", details.hasFocus())
            assertTrue(diagnosticBody.isShown)
            assertEquals(diagnostic, diagnosticBody.text.toString())
            details.performClick()
            assertSame(details, fixture.action(detailsLabel))
            assertTrue(details.hasFocus())
            assertFalse(diagnosticBody.isShown)
            assertEquals(View.GONE, diagnosticBody.visibility)
            assertSame(retainedSheet, fixture.sheet())
        }
        fixture.awaitSheet()
        fixture.onMain {
            assertSame(retainedSheet, fixture.sheet())
            assertSame(retainedScroll, fixture.scroll())
            assertSame(retainedBody, diagnosticBody.parent)
            assertSame(details, fixture.action(detailsLabel))
            assertTrue("Collapsed layout retains the focused disclosure control", details.hasFocus())
            assertFalse(diagnosticBody.isShown)
            assertEquals(View.GONE, diagnosticBody.visibility)
            assertEquals(diagnostic, diagnosticBody.text.toString())
            fixture.model.showError(message)
            val generic = requireNotNull(fixture.model.errorPresentation)
            assertNotSame("A generic error cannot retain a previous diagnostic incident", presentation, generic)
            assertNull(generic.diagnostic)
            fixture.model.showError(message)
            assertSame("An unchanged generic error retains its admitted identity", generic, fixture.model.errorPresentation)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        fixture.onMain {
            assertNotSame(retainedSheet, fixture.sheet())
            assertEquals(message, fixture.model.error)
            assertNull(requireNotNull(fixture.model.errorPresentation).diagnostic)
            assertTrue(fixture.bodyNodes().filterIsInstance<NativeText>().none { it.text.toString() == diagnostic })
            assertTrue(fixture.bodyNodes().filterIsInstance<NativeChip>().none {
                it.isShown && it.text.toString() in listOf(detailsLabel, hideDetailsLabel)
            })
            assertTrue(fixture.action("Close").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("The current generic Close still dismisses its admitted incident") {
            fixture.model.errorPresentation == null && fixture.model.error == null && fixture.currentSheet() == null
        }
    }

    @Test fun sameSummaryNewIncidentRejectsShownStaleDisclosureCloseAndCancel() = withErrors { fixture ->
        val message = "The selected document could not be read."
        val first = ReaderModel.ErrorPresentation(message, "Original incident\nOriginal cause retained verbatim.\n")
        val replacement = ReaderModel.ErrorPresentation(message, "Replacement incident\nA different complete cause.\n")
        fixture.onMain {
            fixture.model.showError(first)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        lateinit var retired: NativeActionSheet
        lateinit var retiredDetails: NativeChip
        lateinit var retiredClose: NativeChip
        lateinit var retiredDiagnostic: NativeText
        lateinit var detailsLabel: String
        lateinit var hideDetailsLabel: String
        fixture.onMain {
            retired = fixture.sheet()
            detailsLabel = retired.context.getString(app.smallthingz.alldoc.R.string.action_details)
            hideDetailsLabel = retired.context.getString(app.smallthingz.alldoc.R.string.action_hide_details)
            retiredDetails = fixture.action(detailsLabel)
            retiredClose = fixture.action("Close")
            retiredDiagnostic = fixture.bodyNodes().filterIsInstance<NativeText>()
                .single { it.text.toString() == first.diagnostic }
            assertFalse(retiredDiagnostic.isShown)
            fixture.model.showError(replacement)
            assertSame(replacement, fixture.model.errorPresentation)
            assertEquals(first.message, fixture.model.error)
            assertSame("No UI rebind has replaced the old shown sheet yet", retired, fixture.sheet())
            assertTrue(retired.isShowing)
            assertTrue(retiredDetails.isShown)
            assertTrue(retiredClose.isShown)

            retiredDetails.performClick()
            assertSame(replacement, fixture.model.errorPresentation)
            assertEquals(detailsLabel, retiredDetails.text.toString())
            assertEquals(View.GONE, retiredDiagnostic.visibility)
            assertFalse("A stale shown control cannot disclose the old incident", retiredDiagnostic.isShown)
            assertTrue(fixture.bodyNodes().filterIsInstance<NativeText>().none {
                it.text.toString() == replacement.diagnostic
            })
            retiredClose.performClick()
            assertSame(replacement, fixture.model.errorPresentation)
            assertTrue("Rejected Close must not dismiss the still-shown old sheet", retired.isShowing)
            retired.requestAnimatedDismiss()
        }
        // A native dismissal request for the former incident must not clear the new one.
        instrumentation.waitForIdleSync()
        fixture.onMain {
            assertSame(replacement, fixture.model.errorPresentation)
            assertEquals(message, fixture.model.error)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        fixture.onMain {
            assertNotSame(retired, fixture.sheet())
            assertSame(replacement, fixture.model.errorPresentation)
            assertTrue(fixture.bodyNodes().filterIsInstance<NativeText>().none { it.text.toString() == first.diagnostic })
            val currentDiagnostic = fixture.bodyNodes().filterIsInstance<NativeText>()
                .single { it.text.toString() == replacement.diagnostic }
            assertFalse(currentDiagnostic.isShown)
            val currentDetails = fixture.action(detailsLabel)
            currentDetails.performClick()
            assertSame(currentDetails, fixture.action(hideDetailsLabel))
            assertTrue(currentDiagnostic.isShown)
            assertEquals(replacement.diagnostic, currentDiagnostic.text.toString())
            assertSame(replacement, fixture.model.errorPresentation)
            assertTrue(fixture.action("Close").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("Current Close dismisses the replacement incident after stale callbacks were rejected") {
            fixture.model.errorPresentation == null && fixture.model.error == null && fixture.currentSheet() == null
        }
    }

    @Test fun retainedActionsCannotDismissAReopenedSheetWithTheSameErrorKey() = withErrors { fixture ->
        val message = "The current request still owns this failure."
        fixture.onMain {
            fixture.model.showError(message)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        lateinit var retired: NativeActionSheet
        lateinit var retiredClose: NativeChip
        fixture.onMain {
            retired = fixture.sheet()
            retiredClose = fixture.action("Close")
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
            assertSame("An ordinary rebind keeps the displayed sheet", retired, fixture.sheet())
            assertSame("An ordinary rebind keeps its action node", retiredClose, fixture.action("Close"))
            val ownedWindow = requireNotNull(retired.window)
            for (immersive in listOf(true, false, true)) {
                fixture.errors.bind(active = true, readerRoute = false, panelVisible = false, immersive = immersive)
                assertSame("Immersive rebinding keeps the existing error sheet", retired, fixture.sheet())
                assertSame(ownedWindow, fixture.sheet().window)
                assertEquals(fixture.activityDisplayId, requireNotNull(ownedWindow.decorView.display).displayId)
                val cutout = when {
                    !immersive -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    Build.VERSION.SDK_INT >= 30 -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else -> WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                assertEquals("The owned window updates its requested cutout mode", cutout,
                    ownedWindow.attributes.layoutInDisplayCutoutMode)
                assertEquals("This checks requested behavior, not compositor bar visibility",
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
                    WindowCompat.getInsetsController(ownedWindow, ownedWindow.decorView).systemBarsBehavior)
            }
            fixture.errors.bind(active = false, readerRoute = false, panelVisible = false)
            assertNull(fixture.currentSheet())
            assertEquals("An inactive surface does not clear the model error", message, fixture.model.error)
            fixture.errors.bind(active = true, readerRoute = false, panelVisible = false)
        }
        fixture.awaitSheet()
        lateinit var replacement: NativeActionSheet
        fixture.onMain {
            replacement = fixture.sheet()
            assertNotSame(retired, replacement)
            assertFalse(retiredClose.performClick())
            retired.requestAnimatedDismiss()
        }
        instrumentation.waitForIdleSync()
        fixture.onMain {
            assertEquals("A stale action must not clear an identical later error key", message, fixture.model.error)
            assertSame("A stale cancellation must not retire the replacement sheet", replacement, fixture.sheet())
            assertTrue(replacement.isShowing)
            val currentClose = fixture.action("Close")
            assertTrue(currentClose.isEnabled)
            assertTrue(fullyVisible(currentClose))
            assertTrue(currentClose.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("The current action still dismisses its owner") { fixture.model.error == null && fixture.currentSheet() == null }
    }

    @Test
    @SdkSuppress(minSdkVersion = 35)
    fun passwordDraftRetainsItsEditorSelectionAndLimitAcrossThemeRebind() = withErrors(fontScale = 2f, prepare = { state ->
        val file = File(state.context.root, "native-error-password.pdf")
        instrumentation.context.assets.open("encrypted.pdf").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        state.act { it.open(Uri.fromFile(file), mimeHint = "application/pdf") }
        state.await(allowError = true) { !it.loading && it.error != null && it.passwordRequired }
    }) { fixture ->
        lateinit var retainedEditor: android.widget.EditText
        lateinit var retainedEditable: android.text.Editable
        lateinit var retainedCancel: NativeChip
        lateinit var retainedOpen: NativeChip
        lateinit var retainedActions: ViewGroup
        var narrowWidth = 0
        var requiredActionsWidth = 0
        fixture.onMain { fixture.errors.bind(active = true, readerRoute = true, panelVisible = false) }
        fixture.awaitSheet()
        fixture.onMain {
            val sheet = fixture.sheet()
            val field = fixture.bodyNodes().filterIsInstance<NativeLabeledTextField>().single()
            val editor = field.editor
            val open = fixture.action("Open")
            val identity = fixture.model.documentId
            val message = fixture.model.error
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, editor.inputType and InputType.TYPE_MASK_VARIATION)
            assertTrue("The retained native editor masks the password", editor.transformationMethod is PasswordTransformationMethod)
            assertFalse(open.isEnabled)
            assertFalse("Empty Open rejects accessibility activation",
                open.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            open.performClick()
            assertEquals(identity, fixture.model.documentId)
            assertEquals(message, fixture.model.error)
            assertFalse(fixture.model.loading)

            editor.setText("x".repeat(255) + "\uD83D\uDE00")
            assertEquals("The 256-unit draft limit does not split a supplementary pair", "x".repeat(255), editor.text.toString())
            val draft = "retained \uD83D\uDE00 draft"
            editor.setText(draft)
            editor.setSelection(2, 5)
            val editable = editor.text
            assertTrue(open.isEnabled)
            fixture.model.updateAppTheme(if (fixture.model.appTheme == AppTheme.DARK) AppTheme.LIGHT else AppTheme.DARK)
            fixture.errors.bind(active = true, readerRoute = true, panelVisible = false)

            assertSame(sheet, fixture.sheet())
            val retainedField = fixture.bodyNodes().filterIsInstance<NativeLabeledTextField>().single()
            assertSame(field, retainedField)
            assertSame(editor, retainedField.editor)
            assertSame("Theme binding must not replace the admitted Editable", editable, retainedField.editor.text)
            assertEquals(draft, retainedField.editor.text.toString())
            assertEquals(2, retainedField.editor.selectionStart)
            assertEquals(5, retainedField.editor.selectionEnd)
            assertTrue("Theme binding preserves password masking",
                retainedField.editor.transformationMethod is PasswordTransformationMethod)
            assertSame(open, fixture.action("Open"))
            assertEquals(identity, fixture.model.documentId)
            assertEquals(message, fixture.model.error)
            assertTrue(fixture.model.passwordRequired)
            assertFalse(fixture.model.loading)
            retainedEditor = editor; retainedEditable = editable
            retainedCancel = fixture.action("Cancel"); retainedOpen = open
            retainedActions = open.parent as ViewGroup
            val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            listOf(retainedCancel, retainedOpen).forEach { it.measure(free, free) }
            val individualWidth = maxOf(retainedCancel.measuredWidth, retainedOpen.measuredWidth)
            requiredActionsWidth = individualWidth + retainedActions.paddingLeft + retainedActions.paddingRight
            narrowWidth = requiredActionsWidth + sheet.contentView.width - retainedActions.width
        }
        for (direction in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            fixture.onMain {
                fixture.sheet().contentView.layoutDirection = direction
                retainedActions.requestLayout()
                requireNotNull(fixture.sheet().window).setLayout(narrowWidth, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            fixture.awaitSheet()
            fixture.await("Password actions reflow without replacing their owners") {
                !retainedActions.isLayoutRequested && !retainedCancel.isLayoutRequested && !retainedOpen.isLayoutRequested &&
                    retainedActions.layoutDirection == direction && retainedActions.width == requiredActionsWidth
            }
            fixture.onMain {
                val field = fixture.bodyNodes().filterIsInstance<NativeLabeledTextField>().single()
                assertSame(retainedEditor, field.editor); assertSame(retainedEditable, field.editor.text)
                assertEquals(2, field.editor.selectionStart); assertEquals(5, field.editor.selectionEnd)
                assertSame(retainedCancel, fixture.action("Cancel")); assertSame(retainedOpen, fixture.action("Open"))
                assertTrue(retainedOpen.isEnabled)
                assertTrue("Open remains above Cancel in the constrained stack", retainedOpen.bottom <= retainedCancel.top)
                val scroll = fixture.scroll()
                assertTrue(isDescendant(scroll, retainedActions))
                assertSame(scroll, descendants(requireNotNull(fixture.sheet().window).decorView).filterIsInstance<NativeVerticalViewport>().single())
            }
            for (button in listOf(retainedOpen, retainedCancel)) {
                fixture.await("The complete password action is reachable through the existing scroll owner") {
                    button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
                    fullyVisible(button) && !button.isLayoutRequested
                }
                fixture.onMain {
                    assertCompleteAction(button, retainedActions)
                    if (direction == View.LAYOUT_DIRECTION_RTL) assertEquals(retainedActions.paddingLeft, button.left)
                    else assertEquals(retainedActions.width - retainedActions.paddingRight, button.right)
                }
            }
        }
        fixture.onMain {
            retainedEditor.setText("")
            assertFalse(retainedOpen.isEnabled)
            assertFalse(retainedOpen.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertTrue(fixture.model.passwordRequired)
            assertFalse(fixture.model.loading)
        }
        fixture.await("Password cancellation remains reachable after the draft is cleared") {
            val cancel = fixture.action("Cancel")
            if (cancel.isEnabled && fullyVisible(cancel)) true else {
                cancel.requestRectangleOnScreen(Rect(0, 0, cancel.width, cancel.height), true)
                false
            }
        }
        fixture.onMain {
            assertTrue(fixture.action("Cancel").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        fixture.await("Cancel retires the displayed password challenge") {
            fixture.model.error == null && !fixture.model.passwordRequired && fixture.currentSheet() == null
        }
    }

    private fun assertCompleteAction(button: NativeChip, container: ViewGroup) {
        val minimum = (48 * button.resources.displayMetrics.density + .5f).toInt()
        assertTrue(button.width >= minimum && button.height >= minimum)
        assertTrue(button.left >= container.paddingLeft && button.right <= container.width - container.paddingRight)
        assertTrue(button.top >= container.paddingTop && button.bottom <= container.height - container.paddingBottom)
        val bounds = Rect()
        assertTrue(button.getGlobalVisibleRect(bounds))
        assertTrue("Visible action must retain its minimum target", bounds.width() >= minimum && bounds.height() >= minimum)
        assertFullActionBounds(button, bounds)
        val layout = requireNotNull(button.layout)
        assertTrue(layout.lineCount > 0)
        assertEquals(button.text.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
        val contentWidth = button.width - button.compoundPaddingLeft - button.compoundPaddingRight
        // Text Layout keeps fractional glyph positions; allow one physical pixel of rounding only.
        assertTrue((0 until layout.lineCount).all {
            layout.getLineLeft(it) >= -1f && layout.getLineRight(it) <= contentWidth + 1f
        })
        assertTrue(button.compoundPaddingTop + layout.height + button.compoundPaddingBottom <= button.height)
    }

    /** Compare the complete local touch target with clips in their own coordinate spaces. */
    private fun assertFullActionBounds(button: View, globalVisible: Rect) {
        val full = RectF(0f, 0f, button.width.toFloat(), button.height.toFloat())
        var node = button
        while (true) {
            assertTrue("Hidden action ancestor: ${node.javaClass.simpleName}", node.visibility == View.VISIBLE && node.alpha > 0f)
            node.clipBounds?.let { clip ->
                assertTrue("Action $full outside explicit clip $clip", RectF(clip).contains(full))
            }
            val parent = node.parent as? ViewGroup
            // A clipping parent bounds its child's layer. The reader also clips input to its
            // scrolling viewport even where the drawing outline permits horizontal overspill.
            if (parent == null || parent.clipChildren || node is NativeVerticalViewport) {
                val frame = RectF(0f, 0f, node.width.toFloat(), node.height.toFloat())
                assertTrue("Action $full outside ${node.javaClass.simpleName} $frame", frame.contains(full))
            }
            if (node is ViewGroup && node.clipToPadding &&
                (node.paddingLeft != 0 || node.paddingTop != 0 || node.paddingRight != 0 || node.paddingBottom != 0)) {
                val padded = RectF(node.paddingLeft.toFloat(), node.paddingTop.toFloat(),
                    (node.width - node.paddingRight).toFloat(), (node.height - node.paddingBottom).toFloat())
                assertTrue("Action $full outside padded clip $padded", padded.contains(full))
            }
            if (parent == null) break
            assertTrue("Expected a nonempty axis-aligned action", node.matrix.mapRect(full) && !full.isEmpty)
            full.offset((node.left - parent.scrollX).toFloat(), (node.top - parent.scrollY).toFloat())
            node = parent
        }
        assertSame(button.rootView, node)
        assertTrue("Expected an untransformed window root", node.matrix.isIdentity)
        assertTrue("Global visible bounds $globalVisible must contain the whole mapped action $full",
            RectF(globalVisible).contains(full))
    }

    private fun withErrors(
        fontScale: Float = 1f,
        prepare: (ReaderPersistenceTest.Fixture) -> Unit = {},
        action: (ErrorFixture) -> Unit,
    ) = ReaderPersistenceTest().Fixture().use { state ->
        state.launch(width = 0)
        state.await { it.compoundSettingsReady }
        prepare(state)
        launchReaderTestActivity().use { scenario ->
            var errors: NativeReaderErrors? = null
            try {
                scenario.onActivity { activity ->
                    activity.verifyTestDisplay()
                    val scaled = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                        this.fontScale = fontScale
                        densityDpi = 160
                    })
                    val context = object : ContextWrapper(activity) {
                        override fun getResources(): Resources = scaled.resources
                    }
                    val anchor = FrameLayout(context)
                    activity.setContentView(anchor)
                    errors = NativeReaderErrors(anchor, state.reader)
                }
                action(ErrorFixture(scenario, state.reader, requireNotNull(errors)))
            } finally {
                scenario.onActivity { errors?.dispose() }
            }
        }
    }

    private inner class ErrorFixture(
        private val scenario: ActivityScenario<ReaderTestActivity>,
        val model: ReaderModel,
        val errors: NativeReaderErrors,
    ) {
        private val dialogField = NativeReaderErrors::class.java.getDeclaredField("dialog").apply { isAccessible = true }
        var activityDisplayId: Int = -1
            private set
        fun currentSheet() = dialogField.get(errors) as? NativeActionSheet
        fun sheet() = requireNotNull(currentSheet())
        fun bodyNodes() = descendants(sheet().contentView)
        fun scroll(sheet: NativeActionSheet = sheet()) = descendants(sheet.contentView)
            .filterIsInstance<NativeVerticalViewport>().single()
        fun action(label: String) = bodyNodes().filterIsInstance<NativeChip>().single { it.text.toString() == label }
        fun <T> read(action: () -> T): T {
            var result: Result<T>? = null
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                activityDisplayId = requireNotNull(activity.window.decorView.display).displayId
                result = runCatching(action)
            }
            return requireNotNull(result).getOrThrow()
        }
        fun onMain(action: () -> Unit) = read(action)
        fun awaitSheet() = await("The shared error sheet settles on its owned window") {
            val sheet = currentSheet() ?: return@await false
            val scroll = scroll(sheet)
            sheet.isShowing && sheet.hasCurrentWindowFocus && fullyVisible(sheet.contentView) &&
                scroll.isAttachedToWindow && scroll.width > 0 && scroll.height > 0 &&
                !scroll.isLayoutRequested && scroll.getChildAt(0)?.isLayoutRequested == false
        }
        fun await(message: String, ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (read(ready)) return
                SystemClock.sleep(20)
            }
            fail(message)
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun isDescendant(parent: View, child: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    private fun fullyVisible(view: View): Boolean {
        val visible = Rect()
        return view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(visible) &&
            visible.width() >= view.width - 1 && visible.height() >= view.height - 1
    }
}
