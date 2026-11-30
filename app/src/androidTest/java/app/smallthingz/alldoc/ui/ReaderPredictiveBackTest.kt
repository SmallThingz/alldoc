package app.smallthingz.alldoc.ui

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.MainActivity
import app.smallthingz.alldoc.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30) // Public per-display accessibility resolves the exact owned window.
class ReaderPredictiveBackTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var ownedWindows: ReaderActivityWindows? = null
    private enum class Surface(val probe: String, val destination: String, val motionProbe: String = probe) {
        SETTINGS("Theme", "Open"),
        APP("Version ${BuildConfig.VERSION_NAME}", "About AllDoc"),
        READER("Find", "Open"),
        TEXT("Return to pages", "Document pages", "AllDoc PDF fixture"),
        SEARCH("Close search", "Document pages"),
        SHEET("Original", "Document pages"),
        INFO("Type", "Document pages"),
        EXPORT("JSON", "Document pages"),
    }

    @Test fun realSurfacesMoveCancelWithoutNavigatingAndCommitExactlyOneLevel() {
        for (surface in Surface.entries) {
            val file = File(instrumentation.targetContext.cacheDir, "back-${UUID.randomUUID()}.pdf")
            writeReaderPdf(file)
            val intent = Intent(instrumentation.targetContext, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            try { ReaderActivityDisplayScope.run(intent) { scenario ->
                ReaderActivityWindows(scenario).use { windows ->
                    ownedWindows = windows
                    try {
                        scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(file)) }
                        await("Loaded owned fixture") {
                            var ready = false
                            scenario.onActivity {
                                val model = ViewModelProvider(it)[ReaderModel::class.java]
                                assertNull(model.error)
                                ready = model.info != null && !model.loading
                            }
                            ready
                        }
                        scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                            model.setTextMode(false) }
                        await("Page surface") {
                            var rendered = false
                            scenario.onActivity { val model = ViewModelProvider(it)[ReaderModel::class.java]
                                rendered = model.bitmap != null && !model.pageLoading }
                            rendered && bounds("Document pages") != null
                        }
                        when (surface) {
                            Surface.SETTINGS -> { click("Home"); click("Settings") }
                            Surface.APP -> { click("Home"); click("About AllDoc") }
                            Surface.TEXT -> await("Accessible document text action") {
                                visit { node -> node.isVisibleToUser && node.actionList.firstOrNull {
                                    it.label?.toString() == "Read document text"
                                }?.let { node.performAction(it.id) } == true }
                            }
                            Surface.SEARCH -> click("Find")
                            Surface.SHEET -> {
                                scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].setAppearance(
                                    app.smallthingz.alldoc.theme.ThemeSettings(app.smallthingz.alldoc.theme.ReadingMode.SYSTEM,
                                        paper = false, tint = true)) }
                                click("Reading appearance")
                            }
                            Surface.INFO -> click("File info")
                            Surface.EXPORT -> click("Export") { diagnostic(scenario, surface) }
                            Surface.READER -> Unit
                        }
                        if (surface == Surface.SEARCH || surface == Surface.TEXT) await("Text body ready") {
                            var ready = false
                            scenario.onActivity {
                                val model = ViewModelProvider(it)[ReaderModel::class.java]
                                ready = !model.textLoading && model.text?.contains("AllDoc PDF fixture") == true
                            }
                            ready && bounds("AllDoc PDF fixture") != null
                        }
                        if (surface == Surface.SHEET) {
                            val modes = listOf("System", "Light", "Dark", "Original", "Contrast", "Invert")
                            await("Direct appearance choices") { modes.all { bounds(it) != null } }
                            val selected = modes.count { mode ->
                                visit { node -> node.isVisibleToUser && matches(node, mode) && selectedMode(node) }
                            }
                            assertEquals("Appearance exposes one selected mode without a nested menu", 1, selected)
                            var cards = emptyList<Rect>()
                            await("Appearance radio bounds", detail = {
                                modes.joinToString { "$it=${choiceBounds(it)}" } + "; " + activeWindowDiagnostic()
                            }) {
                                val found = modes.mapNotNull(::choiceBounds)
                                (found.size == modes.size).also { if (it) cards = found }
                            }
                            var target = 0f
                            scenario.onActivity { target = 48f * it.resources.displayMetrics.density }
                            cards.forEach { box ->
                                assertTrue("Theme controls retain accessible touch targets: $box", box.width() >= target - 2 && box.height() >= target - 2)
                                assertTrue("Theme cards must have equal widths", abs(box.width() - cards[0].width()) <= 2)
                                assertTrue("Theme cards must have equal heights", abs(box.height() - cards[0].height()) <= 2)
                            }
                            for (first in cards.indices) for (second in first + 1 until cards.size) {
                                assertFalse("Appearance choices must not overlap", Rect.intersects(cards[first], cards[second]))
                            }
                            val modifiers = linkedMapOf("Paper" to false, "Tint" to true)
                            val modifierBoxes = mutableListOf<Rect>()
                            val switchRole = instrumentation.targetContext.getString(smallthingz.ui.R.string.switch_role)
                            for ((label, checked) in modifiers) {
                                val scopedLabel = "Document ${label.lowercase(java.util.Locale.ROOT)}"
                                var box: Rect? = null
                                await("Independent $label switch with its own checked state") {
                                    visit { node ->
                                        val name = node.contentDescription?.toString()?.lineSequence()?.firstOrNull()
                                        val role = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).roleDescription
                                        if (node.isVisibleToUser && name == scopedLabel && node.isEnabled &&
                                            node.isCheckable && role?.toString() == switchRole && node.isChecked == checked) {
                                            box = Rect().also(node::getBoundsInScreen).takeUnless { it.isEmpty }
                                            box != null
                                        } else false
                                    }
                                }
                                val bounds = checkNotNull(box)
                                assertTrue("$label retains its own accessible touch target: $bounds",
                                    bounds.width() >= target - 2 && bounds.height() >= target - 2)
                                (cards + modifierBoxes).forEach { other ->
                                    assertFalse("Modifiers and mode cards must not overlap", Rect.intersects(bounds, other))
                                }
                                modifierBoxes += bounds
                            }
                            var compactWidth = false
                            scenario.onActivity { compactWidth = it.resources.configuration.run { screenWidthDp >= 360 && fontScale <= 1.2f } }
                            if (compactWidth) assertTrue("Compact theme cards share rows", cards.groupBy { it.top }.values.any { it.size >= 4 })
                            for (label in listOf("Images", "Auto", "Keep", "Dim", "Recolor")) {
                                assertFalse("PDF Appearance does not expose $label",
                                    visit { node -> matches(node, label) })
                            }
                        }
                        if (surface == Surface.EXPORT) await("Direct export formats") {
                            listOf("Text", "JSON", "Page image", "Print to PDF").all { bounds(it) != null }
                        }
                        if (surface == Surface.INFO || surface == Surface.EXPORT) {
                            var height = 0
                            scenario.onActivity { height = it.window.decorView.height }
                            if (surface == Surface.INFO) {
                                val heading = settledBounds("File info")
                                assertTrue("File info starts near the top edge", heading.top < height / 3)
                            } else {
                                val handle = settledBounds("Sheet controls")
                                val print = settledBounds("Print to PDF")
                                assertTrue("The active Export window exposes its sheet handle above the actions",
                                    handle.bottom <= print.top)
                                val lastAction = settledBounds("Page image")
                                assertTrue("Export actions extend toward the bottom controls", lastAction.bottom > height * 2 / 3)
                            }
                        }
                        // The fixed reader chrome is outside the Text transition. Measure its actual body,
                        // while retaining the separate route probe for the one-level commit assertion.
                        settledBounds(surface.probe) { diagnostic(scenario, surface) }
                        val original = settledBounds(surface.motionProbe) { diagnostic(scenario, surface) }
                        val initialState = state(scenario)
                        var owner = dispatcher(scenario, surface in listOf(Surface.SHEET, Surface.INFO, Surface.EXPORT, Surface.APP))
                        // A short progress step keeps the probe onscreen; disappearance is never motion evidence.
                        start(scenario, owner, .10f)
                        await("${surface.name}: partial progress must move actual content") {
                            bounds(surface.motionProbe)?.let { !near(it, original) } == true
                        }
                        assertEquals("${surface.name}: partial Back must not navigate", initialState, state(scenario))
                        scenario.onActivity { owner.dispatchOnBackCancelled() }
                        await("${surface.name}: cancellation must restore the visible surface") {
                            bounds(surface.motionProbe)?.let { near(it, original) } == true
                        }
                        assertEquals("${surface.name}: cancellation must preserve reader state", initialState, state(scenario))

                        owner = dispatcher(scenario, surface in listOf(Surface.SHEET, Surface.INFO, Surface.EXPORT, Surface.APP))
                        start(scenario, owner, .10f)
                        await("${surface.name}: second gesture must receive progress") {
                            bounds(surface.motionProbe)?.let { !near(it, original) } == true
                        }
                        scenario.onActivity { owner.onBackPressed() }
                        await("${surface.name}: commit must close exactly one surface",
                            detail = { diagnostic(scenario, surface) }) {
                            bounds(surface.probe) == null && bounds(surface.destination) != null
                        }
                        scenario.onActivity {
                            val model = ViewModelProvider(it)[ReaderModel::class.java]
                            assertNotNull(model.info)
                            assertEquals(surface !in listOf(Surface.READER, Surface.SETTINGS, Surface.APP), model.readerVisible)
                            assertFalse(model.textMode)
                            assertEquals(initialState[0], model.documentId)
                            if (surface == Surface.SHEET) assertEquals("Closing Appearance preserves its independent modifiers",
                                initialState[8], model.appearanceForControls)
                        }
                    } finally { ownedWindows = null }
                }
            } } finally { file.delete() }
        }
    }

    @Test fun exportSheetKeepsTheCompletedVisibleEquation() {
        val context = instrumentation.targetContext
        val source = File.createTempFile("export-equations-", ".tex", context.cacheDir)
        try {
            context.assets.open("examples/text/integral-and-series.tex").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            ReaderActivityDisplayScope.run(intent) { scenario ->
                ReaderActivityWindows(scenario).use { windows ->
                    ownedWindows = windows
                    try {
                        scenario.onActivity { ViewModelProvider(it)[ReaderModel::class.java].open(Uri.fromFile(source)) }
                        lateinit var image: MarkdownLabelImage
                        lateinit var bitmap: android.graphics.Bitmap
                        await("A visible equation has completed") {
                            var ready = false
                            scenario.onActivity { activity ->
                                val model = ViewModelProvider(activity)[ReaderModel::class.java]
                                if (model.loading || model.textLoading || model.markdown == null ||
                                    model.documentHash != "d7969358694e67c97aa09a80ccd7ff09f1f4683fccca2e8b4501c246cf97f09d") return@onActivity
                                val found = nativeTestViews(activity.window.decorView).filterIsInstance<MarkdownLabelImage>()
                                    .firstOrNull { it.getGlobalVisibleRect(Rect()) && it.drawable is android.graphics.drawable.BitmapDrawable }
                                if (found != null) {
                                    image = found
                                    bitmap = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                                    ready = true
                                }
                            }
                            ready
                        }
                        click("Export")
                        await("Export sheet is open") { bounds("JSON") != null }
                        fun assertRetained() = scenario.onActivity {
                            assertTrue(image.isShown && image.isAttachedToWindow && !bitmap.isRecycled)
                            assertSame(bitmap, (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap)
                        }
                        assertRetained()
                        val back = dispatcher(scenario, dialog = true)
                        scenario.onActivity { back.onBackPressed() }
                        await("Export sheet has closed") { bounds("JSON") == null && bounds("Export") != null }
                        assertRetained()
                    } finally { ownedWindows = null }
                }
            }
        } finally { source.delete() }
    }

    private fun choiceBounds(label: String): Rect? {
        var result: Rect? = null
        visit { node ->
            if (node.isVisibleToUser && matches(node, label)) result = choiceOwnerBounds(node)
            result != null
        }
        return result
    }
    @Suppress("DEPRECATION")
    private fun choiceOwnerBounds(node: AccessibilityNodeInfo, depth: Int = 0): Rect? {
        if (depth >= 16 || !node.refresh() || !node.isVisibleToUser || !node.isEnabled) return null
        // The native radio or its clickable owner defines the complete mode tile.
        if (node.isCheckable || node.isClickable) return Rect().also(node::getBoundsInScreen).takeUnless { it.isEmpty }
        val parent = node.parent ?: return null
        return try { choiceOwnerBounds(parent, depth + 1) } finally { parent.recycle() }
    }

    private fun start(scenario: ActivityScenario<MainActivity>, owner: OnBackPressedDispatcher, progress: Float) {
        scenario.onActivity { owner.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT)) }
        scenario.onActivity { owner.dispatchOnBackProgressed(BackEventCompat(100f, 100f, progress, BackEventCompat.EDGE_LEFT)) }
    }

    private fun dispatcher(scenario: ActivityScenario<MainActivity>, dialog: Boolean): OnBackPressedDispatcher {
        var result: OnBackPressedDispatcher? = null
        await("Expected focused ${if (dialog) "Dialog" else "Activity"} dispatcher", detail = { activeWindowDiagnostic() }) {
            result = checkNotNull(ownedWindows).dispatcher(dialog)
            result != null
        }
        return checkNotNull(result)
    }

    private fun state(scenario: ActivityScenario<MainActivity>): List<Any> {
        var value: List<Any>? = null
        scenario.onActivity {
            val model = ViewModelProvider(it)[ReaderModel::class.java]
            value = listOf(model.documentId, model.readerVisible, model.textMode, model.page, model.viewport, model.textPosition,
                model.notesVisible, model.horizontalPages, model.appearanceForControls)
        }
        return checkNotNull(value)
    }

    private fun settledBounds(label: String, detail: () -> String = { "" }): Rect {
        var previous: Rect? = null
        var stable = 0
        await("Settled $label", detail = detail) {
            val current = bounds(label)
            stable = if (current != null && current == previous) stable + 1 else 0
            previous = current
            stable >= 5
        }
        return checkNotNull(previous)
    }
    private fun near(a: Rect, b: Rect) = abs(a.left - b.left) <= 2 && abs(a.top - b.top) <= 2 &&
        abs(a.right - b.right) <= 2 && abs(a.bottom - b.bottom) <= 2
    private fun diagnostic(scenario: ActivityScenario<MainActivity>, surface: Surface): String {
        var modelState = ""
        var nativeWindows = ""
        scenario.onActivity {
            val model = ViewModelProvider(it)[ReaderModel::class.java]
            modelState = "reader=${model.readerVisible}, textMode=${model.textMode}, textLoading=${model.textLoading}, " +
                "textLength=${model.text?.length}, position=${model.textPosition}, page=${model.page}, " +
                "canExport=${model.canExport}, exporting=${model.exporting}, " +
                "supportsNotes=${model.info?.supportsNotes}, notesLoading=${model.notesLoading}, noteCount=${model.notes.entries.size}, " +
                "notes=${model.notes.entries.take(4).map { it.text.take(100) }}, " +
                "noteWarnings=${model.notes.warnings.take(4).map { it.take(100) }}, error=${model.error?.take(160)}"
            val windows = it.readerTestWindows()
            nativeWindows = "nativeWindows=${windows.size}:" + windows.take(12).joinToString { view ->
                "${view.findViewTreeOnBackPressedDispatcherOwner()?.javaClass?.simpleName}" +
                    "(focused=${view.hasWindowFocus()},attached=${view.isAttachedToWindow},shown=${view.isShown}," +
                    "size=${view.width}x${view.height})"
            }
        }
        return "probe=${bounds(surface.probe)}, motion=${bounds(surface.motionProbe)}, destination=${bounds(surface.destination)}, $modelState; " +
            "$nativeWindows; ${activeWindowDiagnostic()}"
    }
    private fun activeWindowDiagnostic(): String = checkNotNull(ownedWindows).diagnostic()

    private fun await(message: String, detail: () -> String = { "" }, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(40)
        }
        fail(listOf(message, detail()).filter(String::isNotEmpty).joinToString("; "))
    }
    private fun clickSettingsLink(label: String) {
        await("Reachable Settings link $label") {
            if (bounds(label) != null) true else {
                visit { it.isVisibleToUser && it.isScrollable &&
                    it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                false
            }
        }
        click(label)
    }
    // These are fixed chrome actions. Scrolling an unrelated document while waiting for its
    // accessibility tree can hide the very control this lookup is trying to find.
    private fun click(label: String, detail: () -> String = { activeWindowDiagnostic() }) =
        await("Clickable $label", detail = detail) {
            visit { node -> node.isVisibleToUser && matches(node, label) && clickNode(node) }
        }
    private fun bounds(label: String): Rect? {
        var result: Rect? = null
        visit { node ->
            if (node.isVisibleToUser && matches(node, label)) {
                val rectangle = Rect().also(node::getBoundsInScreen)
                if (!rectangle.isEmpty) result = rectangle
            }
            result != null
        }
        return result
    }
    private fun matches(node: AccessibilityNodeInfo, label: String) = node.contentDescription?.toString() == label ||
        node.text?.toString()?.let { if (label == "AllDoc PDF fixture") it.contains(label) else it.lineSequence().any { line -> line == label } } == true ||
        (label == "File info" && node.text != null && node.className == "android.widget.Button" &&
            node.contentDescription?.toString() == "${node.text}, File info")
    @Suppress("DEPRECATION")
    private fun visit(test: (AccessibilityNodeInfo) -> Boolean): Boolean {
        fun walk(node: AccessibilityNodeInfo, depth: Int, seen: IntArray): Boolean {
            if (depth > 24 || seen[0]++ >= 512 || !node.refresh()) return false
            if (node.packageName?.toString() == "app.smallthingz.alldoc" && test(node)) return true
            for (index in 0 until minOf(node.childCount, 64)) {
                val child = node.getChild(index) ?: continue
                try { if (walk(child, depth + 1, seen)) return true } finally { child.recycle() }
            }
            return false
        }
        return checkNotNull(ownedWindows).visitRoot { walk(it, 0, intArrayOf(0)) }
    }
    @Suppress("DEPRECATION")
    private fun selectedMode(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (depth >= 16 || !node.refresh() || !node.isVisibleToUser) return false
        if (node.isCheckable || node.isSelected) return node.isChecked || node.isSelected
        val parent = node.parent ?: return false
        return try { selectedMode(parent, depth + 1) } finally { parent.recycle() }
    }
    @Suppress("DEPRECATION")
    private fun clickNode(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (!node.refresh()) return false
        if (node.isClickable) return node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (depth >= 16) return false
        val parent = node.parent ?: return false
        return try { clickNode(parent, depth + 1) } finally { parent.recycle() }
    }
}
