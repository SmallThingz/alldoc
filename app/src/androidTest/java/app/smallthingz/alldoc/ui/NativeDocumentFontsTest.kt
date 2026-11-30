package app.smallthingz.alldoc.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.ImageView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.R
import app.smallthingz.alldoc.fonts.*
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.components.NativeSettingsRow

@RunWith(AndroidJUnit4::class)
class NativeDocumentFontsTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    // Controlled hierarchy bounds make all fixture actions available; this is not window/IME qualification.
    private fun layout(view: View, widthDp: Int = 360) {
        val density = view.resources.displayMetrics.density
        val width = (widthDp * density).toInt()
        val height = (1200 * density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
    private fun enter(view: View, action: Int, downTime: Long, repeat: Int = 0): Boolean =
        view.dispatchKeyEvent(KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_ENTER, repeat))

    private fun button(root: View, text: String) = descendants(root).filterIsInstance<NativeMaterialButtonView>()
        .single { it.isShown && it.label.getText() == text }
    private fun text(root: View) = descendants(root).filterIsInstance<TextView>()
        .filter { it.isShown }.joinToString("\n") { it.text.toString() }

    @Test fun downloadAndOperationActionsUseFreshOpaqueOwnersAndRetainProgressControl(): Unit = launchReaderTestActivity().use { scenario ->
        scenario.onActivity { activity ->
            val downloads = mutableListOf<String>()
            val cancelled = mutableListOf<String>()
            var imports = 0
            val summary = "Owned page 2 font report. Partial report."
            val fullDetails = "Owned full font explanation.\nIndividual character fallback is not included."
            val firstMatch = "Layout match · Noto Sans\nSHA-256 ${"a".repeat(64)}"
            val nextMatch = "Layout match · Carlito\nSHA-256 ${"b".repeat(64)}"
            val detailsLabel = activity.getString(R.string.action_details)
            val hideDetailsLabel = activity.getString(R.string.action_hide_details)
            val filename = "alldoc-office-rgba-78d6378c.docx"
            var state = DocumentFontSettingsState(ready = true, inventory = DocumentFontInventory("inventory", emptyList()),
                currentDocument = DocumentFontDocumentState("document-one", filename, DocumentFontReportStatus.AVAILABLE,
                    listOf(DocumentFontMissingFace("face-one", "Calibri", "Regular", "Noto Sans", "Regular",
                        DocumentFontMatch.SUBSTITUTE, DocumentFontMatch.SUBSTITUTE, "Carlito", "Regular")),
                    detail = fullDetails, reportSummary = summary, layoutMatchDetails = listOf(firstMatch)))
            val route = NativeDocumentFonts(activity, activity, DocumentFontSettingsAdapter({ state },
                DocumentFontSettingsActions({ imports++ }, {}, { downloads.add(it) }, { cancelled.add(it) }, {}, {})), {}, { AppAppearance() })
            try {
                activity.setContentView(route.view)
                route.bind(true); layout(route.view, widthDp = 412)
                val disclosure = text(route.view)
                assertTrue(disclosure.contains("Substitute: Noto Sans"))
                assertTrue(disclosure.contains("Substitute available: Carlito"))
                assertFalse(disclosure.contains("Exact font available"))
                assertTrue(disclosure.contains(summary))
                assertFalse(disclosure.contains(fullDetails))
                assertFalse(disclosure.contains(firstMatch))
                val emptyLabels = descendants(route.view).filterIsInstance<TextView>()
                    .filter { it.isShown }.map { it.text.toString() }.toList()
                assertEquals("An empty inventory has one concise summary", 1,
                    emptyLabels.count { it == "No document fonts installed" })
                assertFalse("The redundant numeric-zero storage row is absent", emptyLabels.contains("Installed fonts"))

                val details = button(route.view, detailsLabel)
                val reportRow = descendants(route.view).filterIsInstance<NativeSettingsRow>().single {
                    it.titleView.text.toString() == filename
                }
                fun titleGeometry() = Triple(reportRow.titleView.width,
                    requireNotNull(reportRow.titleView.layout).lineCount, details.width)
                fun reportState(): String? {
                    val node = requireNotNull(details.createAccessibilityNodeInfo())
                    return try { AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString() }
                    finally { @Suppress("DEPRECATION") node.recycle() }
                }
                val collapsed = titleGeometry()
                assertEquals("Collapsed", reportState())
                assertTrue(details.requestFocusFromTouch())
                assertTrue(details.hasFocus())
                details.performClick(); layout(route.view, widthDp = 412)
                assertSame("Details expands within the same retained action row", details, button(route.view, detailsLabel))
                assertEquals("Expanding Details keeps the filename and action widths", collapsed, titleGeometry())
                assertEquals(filename, reportRow.titleView.text.toString())
                assertEquals("Expanded", reportState())
                assertTrue(details.isSelected)
                assertEquals("$hideDetailsLabel $filename", nativeTestDescription(details))
                assertTrue("Expanding details keeps the focused action", details.hasFocus())
                val expanded = text(route.view)
                assertTrue(expanded.contains(summary))
                assertTrue("The partial-report qualifier stays visible while expanded", expanded.contains("Partial report."))
                assertTrue(expanded.contains(fullDetails))
                assertTrue(expanded.contains("Calibri"))
                assertTrue(expanded.contains("Substitute: Noto Sans"))
                assertTrue(expanded.contains("Substitute available: Carlito"))
                assertTrue(expanded.indexOf(firstMatch) > expanded.indexOf("Substitute available: Carlito"))
                details.performClick(); layout(route.view, widthDp = 412)
                assertSame(details, button(route.view, detailsLabel))
                assertEquals(collapsed, titleGeometry())
                assertEquals("Collapsed", reportState())
                assertFalse(details.isSelected)
                assertTrue("Hiding details keeps the focused action", details.hasFocus())
                assertTrue(text(route.view).contains(summary))
                assertFalse(text(route.view).contains(fullDetails))
                assertFalse(text(route.view).contains(firstMatch))
                assertTrue(downloads.isEmpty())

                val oldDownload = button(route.view, "Download")
                oldDownload.performClick()
                assertEquals(listOf("document-one"), downloads)
                val nextSummary = "Owned page 7 font report. Partial report."
                val nextDetails = "Owned explanation for the newer document snapshot."
                state = state.copy(currentDocument = requireNotNull(state.currentDocument).copy(snapshotId = "document-two",
                    reportSummary = nextSummary, detail = nextDetails, layoutMatchDetails = listOf(nextMatch)))
                details.performClick(); layout(route.view)
                assertSame(details, button(route.view, detailsLabel))
                assertTrue("A stale Details action does not publish a newer snapshot", text(route.view).contains(summary))
                assertFalse(text(route.view).contains(nextSummary))
                assertFalse(text(route.view).contains(fullDetails))
                assertFalse(text(route.view).contains(nextDetails))
                oldDownload.performClick()
                assertEquals("A rendered old document action cannot download for a newer snapshot", listOf("document-one"), downloads)
                route.bind(true); layout(route.view)
                assertTrue(text(route.view).contains(nextSummary))
                assertFalse(text(route.view).contains(nextDetails))
                val currentDetails = button(route.view, detailsLabel)
                currentDetails.performClick(); layout(route.view)
                assertSame(currentDetails, button(route.view, detailsLabel))
                assertTrue(text(route.view).contains(nextDetails))
                assertTrue(text(route.view).contains(nextMatch))
                assertFalse(text(route.view).contains(fullDetails))
                assertFalse(text(route.view).contains(firstMatch))
                currentDetails.performClick(); layout(route.view)
                assertFalse(text(route.view).contains(nextDetails))
                button(route.view, "Download").performClick()
                assertEquals(listOf("document-one", "document-two"), downloads)

                state = state.copy(operation = DocumentFontOperationState("operation-one", "Downloading fonts", true,
                    receivedBytes = 10, totalBytes = 100, canCancel = true))
                route.bind(true); layout(route.view)
                val cancel = button(route.view, "Cancel")
                assertTrue(cancel.requestFocusFromTouch())
                val cancelDown = SystemClock.uptimeMillis()
                assertTrue(enter(cancel, KeyEvent.ACTION_DOWN, cancelDown))
                state = state.copy(operation = requireNotNull(state.operation).copy(receivedBytes = 60))
                route.bind(true); layout(route.view)
                assertSame("Byte progress retains the existing Cancel control", cancel, button(route.view, "Cancel"))
                assertTrue(text(route.view).contains("60 B of 100 B"))
                assertTrue(enter(cancel, KeyEvent.ACTION_UP, cancelDown))
                assertEquals("Updating only byte progress preserves the held Cancel", listOf("operation-one"), cancelled)
                state = state.copy(operation = requireNotNull(state.operation).copy(id = "operation-two"))
                cancel.performClick()
                assertEquals("An old Cancel cannot cancel a newer operation", listOf("operation-one"), cancelled)
                route.bind(true); layout(route.view)
                val currentCancel = button(route.view, "Cancel")
                currentCancel.performClick()
                assertEquals(listOf("operation-one", "operation-two"), cancelled)
                route.bind(false)
                currentCancel.performClick()
                button(route.view, "Import").performClick()
                assertEquals(listOf("operation-one", "operation-two"), cancelled)
                assertEquals(0, imports)
                route.bind(true); layout(route.view)
                route.dispose()
                currentCancel.performClick()
                button(route.view, "Import").performClick()
                assertEquals(listOf("operation-one", "operation-two"), cancelled)
                assertEquals(0, imports)
            } finally { route.dispose() }
        }
        Unit
    }

    @Test fun equivalentRetrySuppressesOnlyItsDuplicateDownloadAndKeepsTheRetainedFocusOwner(): Unit = launchReaderTestActivity().use { scenario ->
        scenario.onActivity { activity ->
            val downloads = mutableListOf<String>()
            val retries = mutableListOf<String>()
            var imports = 0
            val document = DocumentFontDocumentState("document-one", "Owned document", DocumentFontReportStatus.AVAILABLE,
                listOf(DocumentFontMissingFace("face-one", "Calibri", "Regular", "Noto Sans", "Regular",
                    DocumentFontMatch.SUBSTITUTE, DocumentFontMatch.SUBSTITUTE, "Carlito", "Regular")))
            var state = DocumentFontSettingsState(ready = true, inventory = DocumentFontInventory("inventory", emptyList()),
                currentDocument = document,
                operation = DocumentFontOperationState("operation-one", "Font download failed", false,
                    canRetry = true, error = "Owned download failure"))
            val route = NativeDocumentFonts(activity, activity, DocumentFontSettingsAdapter({ state },
                DocumentFontSettingsActions({ imports++ }, {}, { downloads.add(it) }, {}, { retries.add(it) }, {})),
                {}, { AppAppearance() })
            try {
                activity.setContentView(route.view)
                route.bind(true); layout(route.view)
                val oldDownload = button(route.view, "Download")
                val retry = button(route.view, "Retry")
                assertTrue(retry.requestFocusFromTouch())
                assertTrue(retry.hasFocus())

                state = state.copy(currentDocument = document.copy(retryDownloadOperationId = "operation-one"))
                oldDownload.performClick()
                assertTrue("A retained Download checks the current equivalent retry before rebind", downloads.isEmpty())
                route.bind(true); layout(route.view)
                assertFalse("The equivalent action is offered once", descendants(route.view).filterIsInstance<NativeMaterialButtonView>()
                    .any { it.isShown && it.label.getText() == "Download" })
                assertSame(retry, button(route.view, "Retry"))
                assertTrue("Removing the duplicate row preserves the focused retained Retry", retry.hasFocus())
                assertTrue("Availability remains truthful despite action suppression", text(route.view).contains("Substitute available: Carlito"))
                retry.performClick()
                assertEquals(listOf("operation-one"), retries)

                val importControl = button(route.view, "Import")
                assertTrue(importControl.requestFocusFromTouch())
                state = state.copy(operation = requireNotNull(state.operation).copy(id = "operation-two"))
                route.bind(true); layout(route.view)
                assertTrue("A different operation cannot suppress this document's Download", button(route.view, "Download").isEnabled)
                assertTrue("Row changes must not steal newer Import focus", importControl.hasFocus())
                button(route.view, "Download").performClick()
                assertEquals(listOf("document-one"), downloads)

                state = state.copy(currentDocument = document.copy(snapshotId = "document-two",
                    retryDownloadOperationId = "operation-two"))
                route.bind(true); layout(route.view)
                assertFalse(descendants(route.view).filterIsInstance<NativeMaterialButtonView>()
                    .any { it.isShown && it.label.getText() == "Download" })
                assertTrue(importControl.hasFocus())
                state = state.copy(currentDocument = document.copy(snapshotId = "document-three"))
                route.bind(true); layout(route.view)
                assertTrue("A new document without an equivalent retry keeps its own action", button(route.view, "Download").isEnabled)
                assertTrue(importControl.hasFocus())
                button(route.view, "Download").performClick()
                assertEquals(listOf("document-one", "document-three"), downloads)
                assertEquals(listOf("operation-one"), retries)
                assertEquals("Focus changes do not import or change installed files", 0, imports)
            } finally { route.dispose() }
        }
        Unit
    }

    @Test fun installedCatalogSubstituteShowsItsActualMatchWithoutAnUnavailableDownload(): Unit = launchReaderTestActivity().use { scenario ->
        scenario.onActivity { activity ->
            val regular = DocumentFontMissingFace("regular", "Calibri", "Regular", "Carlito", "Regular",
                DocumentFontMatch.SUBSTITUTE, downloadFamily = "Carlito", downloadStyle = "Regular")
            val bold = regular.copy(id = "bold", requestedStyle = "Bold", downloadMatch = DocumentFontMatch.SUBSTITUTE, downloadStyle = "Bold")
            val unknown = DocumentFontMissingFace("unknown", "Unlisted", "Regular")
            val imported = InstalledDocumentFont("a".repeat(64), 512L, DocumentFontFormat.TTF,
                listOf(FontFaceMetadata("Carlito", "Regular", 400, false, 0)),
                listOf(DocumentFontOrigin("local", "Imported Carlito", "", "Fixture", imported = true)))
            val state = DocumentFontSettingsState(ready = true, inventory = DocumentFontInventory("owned", listOf(imported)),
                currentDocument = DocumentFontDocumentState("owned", "Owned document", DocumentFontReportStatus.AVAILABLE,
                    listOf(regular, bold, unknown)))
            val route = NativeDocumentFonts(activity, activity, DocumentFontSettingsAdapter({ state },
                DocumentFontSettingsActions({}, {}, {}, {}, {}, {})), {}, { AppAppearance() })
            try {
                activity.setContentView(route.view)
                route.bind(true); layout(route.view)
                val details = descendants(route.view).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }.toSet()
                assertTrue("Installed candidate shows actual substitute", "Substitute: Carlito · Regular" in details)
                assertTrue("Other available face remains actionable", "Substitute: Carlito · Regular\nSubstitute available: Carlito · Bold" in details)
                assertTrue("True catalog absence remains explicit", "Current font match is unknown\nNo download available" in details)
                assertTrue(button(route.view, "Download").isEnabled)
            } finally { route.dispose() }
        }
        Unit
    }

    @Test fun failedDownloadDisclosesFullCauseAndRejectsStaleOperationControls(): Unit = launchReaderTestActivity().use { scenario ->
        awaitReaderArtworkTexture()
        val dark = AppAppearance(AppTheme.DARK, paper = false, tint = false)
        val notice = "Owned font licence notice.\nThis source attribution must remain visible while another disclosure changes."
        val cause = java.io.IOException("Owned underlying DNS lookup failed and did not contact the font server.").apply {
            stackTrace = arrayOf(StackTraceElement("OwnedResolver", "lookup", "OwnedResolver.kt", 18))
        }
        val failure = java.net.UnknownHostException("owned-font-host.invalid").apply {
            initCause(cause)
            stackTrace = arrayOf(
                StackTraceElement("OwnedFontDownloader", "download", "OwnedFontDownloader.kt", 27),
                StackTraceElement("OwnedFontManager", "runDownload", "OwnedFontManager.kt", 44))
        }
        val diagnostic = failure.stackTraceToString()
        assertTrue("Exercise full disclosure beyond a short error excerpt", diagnostic.length > 240)
        assertTrue("This fixture intentionally uses one existing text chunk", diagnostic.length < 2400)
        val shortError = "Could not reach the font server. Check your connection, then retry."
        val installed = InstalledDocumentFont("a".repeat(64), 512L, DocumentFontFormat.TTF,
            listOf(FontFaceMetadata("Owned Font", "Regular", 400, false, 0)),
            listOf(DocumentFontOrigin("owned-source", "Owned font source", "fixture", notice, imported = true)))
        var state = DocumentFontSettingsState(ready = true,
            inventory = DocumentFontInventory("owned-inventory", listOf(installed)),
            operation = DocumentFontOperationState("operation-one", "Downloading document fonts", true,
                receivedBytes = 10, totalBytes = 100, canCancel = true))
        val retries = mutableListOf<String>()
        var route: NativeDocumentFonts? = null
        lateinit var operationAction: NativeMaterialButtonView
        lateinit var details: NativeMaterialButtonView
        var detailsLabel = ""
        var hideDetailsLabel = ""
        // Await off Main without a deadline; only observations/layout run on Main.
        fun awaitUi(message: String, condition: (NativeDocumentFonts) -> Boolean) {
            while (true) {
                var ready = false
                scenario.onActivity {
                    val current = requireNotNull(route)
                    layout(current.view)
                    ready = condition(current)
                }
                if (ready) return
                try {
                    Thread.sleep(20)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AssertionError(message, interrupted)
                }
            }
        }
        try {
            scenario.onActivity { activity ->
                detailsLabel = activity.getString(R.string.action_details)
                hideDetailsLabel = activity.getString(R.string.action_hide_details)
                val current = NativeDocumentFonts(activity, activity, DocumentFontSettingsAdapter({ state },
                    DocumentFontSettingsActions({}, {}, {}, {}, { retries.add(it) }, {})), {}, { dark })
                route = current
                activity.setContentView(current.view)
                current.bind(true); layout(current.view)
                assertTrue(text(current.view).contains("Downloading document fonts"))
                val oneFile = activity.resources.getQuantityString(R.plurals.font_file_count, 1, 1)
                val oneFace = activity.resources.getQuantityString(R.plurals.font_face_count, 1, 1)
                assertTrue(text(current.view).contains("$oneFile · $oneFace · 512 B"))
                assertTrue(text(current.view).contains("Imported · $oneFace · 512 B"))
                operationAction = button(current.view, "Cancel")
                val fontRow = descendants(current.view).filterIsInstance<NativeSettingsRow>()
                    .single { it.isShown && it.titleView.text.toString() == "Owned Font" }
                val arrow = descendants(fontRow).filterIsInstance<ImageView>().single { it.isShown }
                val ink = NativeControlStyle(NativeReaderTheme.palette(activity, dark)).palette.muted
                assertReaderArtworkGrained(arrow, R.drawable.ic_reader_chevron_right, ink, "Installed font accessory")
                fontRow.performClick(); layout(current.view)
                assertTrue(descendants(current.view).filterIsInstance<TextView>().any {
                    it.isShown && it.text.toString() == "TTF · 512 B · $oneFace" })
                button(current.view, "Notices").performClick(); layout(current.view)
            }
            awaitUi("The owned font notice must settle before opening a diagnostic") { text(it.view).contains(notice) }
            scenario.onActivity {
                val current = requireNotNull(route)
                assertTrue(operationAction.requestFocusFromTouch())
                val heldCancel = SystemClock.uptimeMillis()
                assertTrue(enter(operationAction, KeyEvent.ACTION_DOWN, heldCancel))
                state = state.copy(operation = DocumentFontOperationState("operation-one", "Font download failed", false,
                    canRetry = true, error = shortError, diagnostic = diagnostic))
                current.bind(true); layout(current.view)
                val failedText = text(current.view)
                assertTrue(failedText.contains("Font download failed"))
                assertFalse(failedText.contains("Downloading document fonts"))
                assertTrue(failedText.contains(shortError))
                assertFalse(failedText.contains(diagnostic))
                assertFalse(failedText.contains("UnknownHostException"))
                assertTrue(failedText.contains(notice))
                assertSame("The operation row retains its action across running and failed states",
                    operationAction, button(current.view, "Retry"))
                enter(operationAction, KeyEvent.ACTION_DOWN, heldCancel, repeat = 1)
                enter(operationAction, KeyEvent.ACTION_UP, heldCancel)
                assertTrue("A held Cancel and its key repeat cannot invoke the replacement Retry", retries.isEmpty())
                operationAction.performClick()
                assertEquals(listOf("operation-one"), retries)
                details = button(current.view, detailsLabel)
                assertTrue(details.requestFocusFromTouch())
                assertTrue(details.hasFocus())
                details.performClick(); layout(current.view)
                assertSame(details, button(current.view, hideDetailsLabel))
                assertTrue(details.hasFocus())
                assertTrue("Starting diagnostic parsing must not erase the already-loaded notice", text(current.view).contains(notice))
            }
            awaitUi("Details must publish the original complete diagnostic") { text(it.view).contains(diagnostic) }
            scenario.onActivity {
                val current = requireNotNull(route)
                assertSame(details, button(current.view, hideDetailsLabel))
                assertTrue("Async publication preserves the focused Details control", details.hasFocus())
                assertTrue(text(current.view).contains(notice))
                assertTrue(text(current.view).contains(diagnostic))
                details.performClick(); layout(current.view)
                assertSame(details, button(current.view, detailsLabel))
                assertTrue(details.hasFocus())
                assertFalse(text(current.view).contains(diagnostic))
                assertTrue("Hiding a diagnostic must not clear the independent font notice", text(current.view).contains(notice))

                val heldDetails = SystemClock.uptimeMillis()
                assertTrue(enter(details, KeyEvent.ACTION_DOWN, heldDetails))
                val correctedDiagnostic = "$diagnostic\nCorrected diagnostic for the same operation."
                state = state.copy(operation = requireNotNull(state.operation).copy(diagnostic = correctedDiagnostic))
                details.performClick()
                current.bind(true); layout(current.view)
                assertSame(details, button(current.view, detailsLabel))
                enter(details, KeyEvent.ACTION_UP, heldDetails)
                layout(current.view)
                assertSame("A held disclosure cannot open a replacement diagnostic for the same ID", details,
                    button(current.view, detailsLabel))

                val nextError = "Owned newer lookup failure."
                val nextDiagnostic = "Owned diagnostic for operation two.\nCaused by: owned newer resolver failure."
                state = state.copy(operation = DocumentFontOperationState("operation-two", "Font download failed", false,
                    canRetry = true, error = nextError, diagnostic = nextDiagnostic))
                operationAction.performClick()
                details.performClick(); layout(current.view)
                assertEquals("A stale Retry must not retry the newer eligible failure", listOf("operation-one"), retries)
                assertSame(details, button(current.view, detailsLabel))
                assertTrue("A stale Details action must not publish the newer operation", text(current.view).contains(shortError))
                assertFalse(text(current.view).contains(nextError))
                assertFalse(text(current.view).contains(nextDiagnostic))
                assertFalse(text(current.view).contains(diagnostic))
                assertTrue(text(current.view).contains(notice))
                current.bind(true); layout(current.view)
                assertTrue(text(current.view).contains(nextError))
                assertFalse(text(current.view).contains(nextDiagnostic))
                button(current.view, "Retry").performClick()
                assertEquals(listOf("operation-one", "operation-two"), retries)

                state = state.copy(operation = DocumentFontOperationState("operation-canceled", "Font download canceled", false,
                    canRetry = true, error = "Canceled. Any completed fonts remain installed.", diagnostic = null))
                current.bind(true); layout(current.view)
                val canceledText = text(current.view)
                assertTrue(canceledText.contains("Font download canceled"))
                assertTrue(canceledText.contains("Canceled. Any completed fonts remain installed."))
                assertFalse(canceledText.contains("Font download failed"))
                assertFalse(canceledText.contains(diagnostic))
                assertFalse(canceledText.contains(nextDiagnostic))
                assertTrue(canceledText.contains(notice))
                assertFalse("Canceled work has no diagnostic disclosure", descendants(current.view)
                    .filterIsInstance<NativeMaterialButtonView>().any { it.isShown && it.label.getText() in listOf(detailsLabel, hideDetailsLabel) })
            }
        } finally { scenario.onActivity { route?.dispose() } }
        Unit
    }

    @Test fun restoredFileDoesNotBecomeRemovedUntilInventoryActuallyLoads(): Unit = launchReaderTestActivity().use { scenario ->
        scenario.onActivity { activity ->
            var state = DocumentFontSettingsState()
            val route = NativeDocumentFonts(activity, activity, DocumentFontSettingsAdapter({ state },
                DocumentFontSettingsActions({}, {}, {}, {}, {}, {})), {}, { AppAppearance() })
            try {
                route.restoreState(Bundle().apply { putString("fontFile", "a".repeat(64)) })
                activity.setContentView(route.view)
                route.bind(true); layout(route.view)
                assertTrue(text(route.view).contains("Loading document fonts"))
                assertFalse(text(route.view).contains("Font no longer installed"))
                state = DocumentFontSettingsState(ready = true, error = "Owned inventory read failed")
                route.bind(true); layout(route.view)
                assertTrue(text(route.view).contains("Font details unavailable"))
                assertFalse(text(route.view).contains("Font no longer installed"))
                assertFalse(text(route.view).contains("No document fonts installed"))
                state = DocumentFontSettingsState(ready = true, inventory = DocumentFontInventory("loaded", emptyList()))
                route.bind(true); layout(route.view)
                assertTrue(text(route.view).contains("Font no longer installed"))
                assertTrue(route.handleBack())
                layout(route.view)
                assertTrue(text(route.view).contains("No document fonts installed"))
            } finally { route.dispose() }
        }
        Unit
    }
}
