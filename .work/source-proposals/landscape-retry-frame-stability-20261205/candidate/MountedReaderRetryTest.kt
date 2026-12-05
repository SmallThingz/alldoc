package app.smallthingz.alldoc.ui

import android.app.ActivityManager
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.content.pm.ActivityInfo
import android.widget.TextView
import android.util.TypedValue
import androidx.core.view.WindowInsetsCompat
import app.smallthingz.alldoc.state.AppTheme
import kotlin.math.roundToInt
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.OwnedReaderActivityInvoker
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.internal.platform.ServiceLoaderWrapper
import androidx.test.internal.platform.app.ActivityInvoker
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.CopySettings
import app.smallthingz.alldoc.state.ViewportState
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.components.NativeActionSheet
import smallthingz.ui.components.NativeChip

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class MountedReaderRetryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test(timeout = 45_000)
    fun openingErrorRetryRecoversTheSameUriInTheMountedReader() = openingRetry(malformed = false)

    @Test(timeout = 45_000)
    fun malformedPdfRetryRecoversTheSameUriInTheMountedReader() = openingRetry(malformed = true)

    private fun openingRetry(malformed: Boolean) {
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("alldocEvidenceNonce")
        check(!malformed || nonce != null) { "The malformed PDF case requires owned-window evidence" }
        val evidence = nonce?.let { ownedNonce ->
            require(ownedNonce.matches(Regex("[0-9a-f]{32}")))
            check(args.getString("alldocDisplayId") == null)
            RetryEvidence(ownedNonce, malformed = malformed)
        }
        var primary: Throwable? = null
        try {
            exerciseRetry(evidence, malformed = malformed)
            evidence?.markComplete()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try { evidence?.publish(primary) }
            catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    @Test(timeout = 70_000)
    fun landscapeDoubleFontErrorRetryKeepsActionsReadableAndRecoversSameUri() {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("alldocEvidenceNonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        check(InstrumentationRegistry.getArguments().getString("alldocDisplayId") == null)
        check(android.os.Build.VERSION.SDK_INT >= 34) { "Resolved SP evidence requires API34" }
        checkFixtureAdmission()
        val evidence = RetryEvidence(nonce, landscapeDoubleFont = true)
        var failure: Throwable? = null
        workDeadline = SystemClock.uptimeMillis() + 45_000
        try {
            exerciseRetry(evidence, landscapeDoubleFont = true)
            evidence.markComplete()
        } catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            workDeadline = Long.MAX_VALUE
            try { evidence.publish(failure) }
            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private var workDeadline = Long.MAX_VALUE

    private fun exerciseRetry(evidence: RetryEvidence?, landscapeDoubleFont: Boolean = false, malformed: Boolean = false) {
        val bytes = instrumentation.context.assets.open("pdf-reader/mixed.pdf").use { it.readBytes() }
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val malformedBytes = if (malformed) "%PDF-1.7\n".toByteArray(Charsets.US_ASCII) else null
        assertEquals("15f4faf3ae859672ad85d598d9a745a9ff8e06f123cd412f4305d8be172e9c95", expectedHash)
        evidence?.receipt?.put("fixtureSha256", expectedHash)
        ReaderPersistenceTest().Fixture().use { fixture ->
            fixture.store.saveCopySettings(CopySettings(enabled = false))
            val source = File(fixture.context.filesDir, if (malformed) "retry-malformed.pdf" else "retry-original.pdf")
            assertFalse(source.exists())
            if (malformedBytes != null) {
                check(source.createNewFile())
                source.writeBytes(malformedBytes)
                evidence?.receipt?.put("malformedSha256",
                    MessageDigest.getInstance("SHA-256").digest(source.readBytes()).toHexString())
            }
            val uri = Uri.fromFile(source)
            fixture.launch(width = 0)
            fixture.act {
                it.setAppearance(ThemeSettings(ReadingMode.ORIGINAL))
                if (landscapeDoubleFont) it.updateAppTheme(AppTheme.LIGHT)
            }
            fixture.stateBarrier()
            val reader = fixture.reader
            checkFixtureAdmission()
            var materialized = false
            var primary: Throwable? = null
            try {
                launchReaderTestActivity().use { scenario ->
                    val orientation = if (landscapeDoubleFont) LandscapeOwner(scenario) else null
                    var host: NativeReaderHost? = null
                    var mountedFailure: Throwable? = null
                    var route: NativeReaderDocumentRoute? = null
                    try {
                        orientation?.enter()
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            evidence?.bind(activity)
                            val errorContext = if (!landscapeDoubleFont) activity else {
                                val configured = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                                    fontScale = 2f // Keep actual physical density; only the error host is scaled.
                                })
                                object : ContextWrapper(activity) { override fun getResources(): Resources = configured.resources }
                            }
                            val mounted = NativeReaderHost(errorContext, activity, reader, null, { false }, { name ->
                                when (name) {
                                    "home" -> object : NativeReaderRoute {
                                        override val view = FrameLayout(activity)
                                        override fun bind(active: Boolean) = Unit
                                        override fun dispose() = Unit
                                    }
                                    "reader" -> NativeReaderDocumentRoute(activity, reader, {}, {}, {}).also { route = it }
                                    else -> error("Unexpected Retry fixture route: $name")
                                }
                            }, null, {}, {}, { _, _ -> }, {})
                            host = mounted
                            activity.setContentView(mounted)
                            mounted.start()
                            reader.open(uri, mimeHint = "application/pdf")
                        }
                        lateinit var failure: ReaderModel.ErrorPresentation
                        lateinit var progress: View
                        lateinit var retry: NativeChip
                        var failedEpoch = -1L
                        await(scenario, "visible Retry for the failed owned PDF") { activity ->
                            val incident = reader.errorPresentation ?: return@await false
                            val current = route ?: return@await false
                            if (!reader.readerVisible || reader.loading) return@await false
                            val opening = nativeTestViews(current.view).firstOrNull {
                                it.contentDescription?.toString() == "Opening document"
                            } ?: return@await false
                            val action = retryAction(activity) ?: return@await false
                            // Large-font actions can start below the scroll viewport. Bind the authentic
                            // incident/attached action first, then reveal before demanding visibility.
                            if (landscapeDoubleFont) {
                                if (!action.isAttachedToWindow || !action.isEnabled || !action.rootView.hasWindowFocus()) return@await false
                            } else if (!visibleAction(action, namedRetry = malformed)) return@await false
                            assertEquals(uri, reader.source)
                            assertNull(reader.info)
                            assertNull(reader.documentHash)
                            assertTrue(reader.canRetryOpening)
                            assertFalse(reader.passwordRequired)
                            assertEquals("The settled failure must stop the opening indicator", View.GONE, opening.visibility)
                            failure = incident
                            progress = opening
                            retry = action
                            failedEpoch = reader.documentId
                            true
                        }
                        if (landscapeDoubleFont) evidence?.largeErrorActions(scenario, reader, failure, failedEpoch, retry)
                        if (!landscapeDoubleFont) evidence?.terminal(scenario, reader, uri, source, failure, failedEpoch, progress, retry)
                        // Repair only the fixture's working file. Retry must reuse the failed URI.
                        if (malformedBytes == null) check(source.createNewFile())
                        else {
                            assertArrayEquals("Opening changed the malformed input", malformedBytes, source.readBytes())
                            evidence?.receipt?.put("malformedBytesPreservedUntilRepair", true)
                        }
                        source.writeBytes(bytes)
                        materialized = true
                        scenario.onActivity { activity ->
                            activity.verifyTestDisplay()
                            assertEquals("The source becoming readable cannot replace the failed request", failedEpoch, reader.documentId)
                            assertEquals(uri, reader.source)
                            assertSame(failure, reader.errorPresentation)
                            assertSame(retry, retryAction(activity))
                            assertTrue("Retry remains an enabled visible accessibility action",
                                visibleAction(retry, namedRetry = malformed))
                            assertTrue("The real dialog Retry action must accept activation",
                                retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                        }
                        if (malformed) evidence?.receipt?.put("retryAccessibilityClickAccepted", true)
                        await(scenario, "the same admitted PDF and drawn page after Retry") { activity ->
                            assertNull("Same-source Retry failed", reader.error)
                            val current = route ?: return@await false
                            if (reader.loading || reader.pageLoading || reader.documentHash != expectedHash ||
                                !current.view.hasWindowFocus() || retry.isAttachedToWindow) return@await false
                            val pages = nativeTestViews(current.view).filterIsInstance<NativeReaderPages>()
                                .singleOrNull { it.isAttachedToWindow && it.isShown } ?: return@await false
                            val admitted = reader.pageImages[0]?.bitmap ?: return@await false
                            if (pages.displayedPageBitmap(0) !== admitted || pages.displayedPagePose(0) != reader.viewport)
                                return@await false
                            assertTrue("Retry must create a fresh request", reader.documentId > failedEpoch)
                            assertEquals(uri, reader.source)
                            assertEquals("application/pdf", reader.info?.mimeType)
                            assertEquals(1, reader.info?.pageCount)
                            assertEquals(source.name, reader.currentTitle)
                            assertFalse(reader.canRetryOpening)
                            assertEquals(View.GONE, progress.visibility)
                            assertNull(retryAction(activity))
                            true
                        }
                        evidence?.recovered(scenario, reader, uri, expectedHash, failedEpoch, progress, retry,
                            checkNotNull(route).view)
                    } catch (failure: Throwable) {
                        mountedFailure = failure
                        throw failure
                    } finally {
                        var cleanupFailure: Throwable? = null
                        try { scenario.onActivity { host?.dispose() } }
                        catch (cleanup: Throwable) { cleanupFailure = cleanup }
                        try { orientation?.restore() }
                        catch (cleanup: Throwable) {
                            if (cleanupFailure == null) cleanupFailure = cleanup else cleanupFailure!!.addSuppressed(cleanup)
                        }
                        cleanupFailure?.let { mountedFailure?.addSuppressed(it) ?: throw it }
                    }
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    if (materialized) {
                        assertArrayEquals("Retry changed the owned original", bytes, source.readBytes())
                        evidence?.receipt?.put("fixtureBytesPreserved", true)
                    }
                    assertFalse("Copy preferences changed within this fixture", fixture.store.copySettings().enabled)
                } catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
            }
        }
    }

    /** Same owned-Activity orientation pattern as NativeReaderHomeTest; never system settings. */
    private inner class LandscapeOwner(private val scenario: ActivityScenario<ReaderTestActivity>) {
        private var requested = 0
        private var configuration = 0
        private var task = -1
        private var display = -1
        private var captured = false
        private fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.taskId == task && activity.window.decorView.display?.displayId == display)
        }
        private fun settle(request: Int, referenceConfiguration: Int, restoring: Boolean) {
            val until = minOf(if (restoring) Long.MAX_VALUE else workDeadline, SystemClock.uptimeMillis() + 5_000)
            var last = ""
            do {
                var ready = false
                scenario.onActivity { activity ->
                    verify(activity)
                    val decor = activity.window.decorView
                    val observedRequest = activity.requestedOrientation
                    val observedConfiguration = activity.resources.configuration.orientation
                    val width = decor.width
                    val height = decor.height
                    val attached = decor.isAttachedToWindow
                    val focused = decor.hasWindowFocus()
                    val layoutPending = decor.isLayoutRequested
                    ready = observedRequest == request && attached && focused &&
                        matchesRetryOrientation(request, referenceConfiguration, observedConfiguration, width, height, layoutPending)
                    last = "request=$observedRequest configuration=$observedConfiguration " +
                        "window=${width}x$height attached=$attached focused=$focused layoutPending=$layoutPending"
                }
                if (ready) return
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < until)
            throw AssertionError("Owned Retry orientation did not settle (restoring=$restoring): " +
                "expectedRequest=$request referenceConfiguration=$referenceConfiguration; $last")
        }
        fun enter() {
            scenario.onActivity { activity ->
                activity.verifyTestDisplay()
                task = activity.taskId; display = requireNotNull(activity.window.decorView.display).displayId
                requested = activity.requestedOrientation; configuration = activity.resources.configuration.orientation
                captured = true
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            settle(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE, false)
        }
        fun restore() {
            if (!captured) return
            scenario.onActivity { verify(it); it.requestedOrientation = requested }
            settle(requested, configuration, true)
        }
    }

    private class RetryOwner(activity: ReaderTestActivity) {
        private val taskId = activity.taskId
        private val window = activity.window
        val orientation = activity.resources.configuration.orientation
        private val requestedOrientation = activity.requestedOrientation

        fun verify(activity: ReaderTestActivity) {
            activity.verifyTestDisplay()
            check(activity.window === window && activity.taskId == taskId && activity.isTaskRoot)
            check(window.decorView.display?.displayId == Display.DEFAULT_DISPLAY)
            check(activity.resources.configuration.orientation == orientation &&
                activity.requestedOrientation == requestedOrientation)
        }
    }

    private data class RetryFrame(
        val bounds: Rect, val epoch: Long, val content: View, val contentBounds: Rect, val exposed: Rect,
        val bitmap: Bitmap? = null, val generation: Int? = null, val pose: ViewportState? = null,
        val qualificationStamp: String? = null,
    )

    private inner class RetryEvidence(nonce: String, private val landscapeDoubleFont: Boolean = false,
        private val malformed: Boolean = false) {
        private val directory = File(instrumentation.targetContext.cacheDir, "reader-retry-$nonce").also { check(it.mkdir()) }
        private val captures = JSONArray()
        val receipt = JSONObject().put("schema", 1)
            .put("selector", "app.smallthingz.alldoc.ui.MountedReaderRetryTest#" + when {
                landscapeDoubleFont -> "landscapeDoubleFontErrorRetryKeepsActionsReadableAndRecoversSameUri"
                malformed -> "malformedPdfRetryRecoversTheSameUriInTheMountedReader"
                else -> "openingErrorRetryRecoversTheSameUriInTheMountedReader"
            })
            .put("nonce", nonce).put("captureStatus", "incomplete_or_failed").put("captures", captures)
        private lateinit var owner: RetryOwner
        private var encodedBytes = 0L

        fun largeErrorActions(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel,
            incident: ReaderModel.ErrorPresentation, failedEpoch: Long, retry: NativeChip) {
            lateinit var sheet: NativeActionSheet
            scenario.onActivity { activity ->
                owner.verify(activity)
                check(activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                check(activity.window.decorView.width > activity.window.decorView.height)
                sheet = retry.rootView.findViewTreeOnBackPressedDispatcherOwner() as NativeActionSheet
                check(sheet.contentView.resources.configuration.fontScale == 2f)
                check(sheet.contentView.resources.displayMetrics.densityDpi == activity.resources.displayMetrics.densityDpi)
                receipt.put("scope", "local2x error host on actual landscape; recovered reader retains Activity font")
                    .put("errorFontScale", 2.0).put("physicalDensityDpi", activity.resources.displayMetrics.densityDpi)
            }
            val texts = mutableListOf<TextView>()
            scenario.onActivity { texts += nativeTestViews(sheet.contentView).filterIsInstance<TextView>().filter {
                it.isShown && it.text.isNotBlank()
            } }
            check(texts.isNotEmpty()) { "No mounted error text" }
            lateinit var message: TextView
            scenario.onActivity { activity ->
                owner.verify(activity)
                message = texts.single { it.text.toString() == incident.message }
                val expected = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, message.resources.displayMetrics)
                check(kotlin.math.abs(message.textSize - expected) < .75f) { "Error message did not use actual local2x16sp metrics" }
                val normal = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 1f })
                val unscaled = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, normal.resources.displayMetrics)
                check(message.textSize > unscaled) { "Error message remained unscaled" }
            }
            val metrics = JSONArray()
            for (text in texts) scenario.onActivity { activity ->
                owner.verify(activity); check(reader.errorPresentation === incident && sheet.isShowing)
                check(text.resources.configuration.fontScale == 2f)
                if (text is NativeChip) {
                    val expected = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, text.resources.displayMetrics)
                    check(kotlin.math.abs(text.textSize - expected) < .75f) { "Recovery action did not use local2x14sp metrics" }
                }
                val layout = checkNotNull(text.layout)
                check(layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) >= text.text.length)
                check((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                val sp = TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, text.textSize, text.resources.displayMetrics)
                check(sp > 0f && text.textSize > 0f)
                metrics.put(JSONObject().put("text", text.text.toString()).put("textPx", text.textSize.toDouble())
                    .put("resolvedSp", sp.toDouble()).put("fontScale", text.resources.configuration.fontScale.toDouble()))
            }
            receipt.put("errorTextMetrics", metrics)
            val coveredLines = mutableSetOf<Int>()
            for ((phase, first) in listOf("body-first" to true, "body-last" to false)) {
                var capturedLines = emptyList<Int>()
                lateinit var line: Rect
                scenario.onActivity { activity ->
                    owner.verify(activity)
                    val layout = checkNotNull(message.layout)
                    val n = if (first) 0 else layout.lineCount - 1
                    line = Rect(message.totalPaddingLeft, message.totalPaddingTop + layout.getLineTop(n),
                        message.width - message.totalPaddingRight, message.totalPaddingTop + layout.getLineBottom(n))
                    message.requestRectangleOnScreen(Rect(line), true)
                }
                await(scenario, "landscape $phase visible") { activity ->
                    owner.verify(activity)
                    val local = Rect()
                    message.getLocalVisibleRect(local) && local.contains(line) && !message.isLayoutRequested
                }
                val window = checkNotNull(sheet.window)
                capture(scenario, "landscape-$phase", "reader-error-dialog", window, { checkNotNull(sheet.window) },
                    requireMatchingCommits = first) { activity, root ->
                    check(sheet.isShowing && reader.errorPresentation === incident && reader.documentId == failedEpoch &&
                        retryAction(activity) === retry && message.rootView === root && message.text.toString() == incident.message)
                    if (!sheet.canAcceptSensitiveAction) return@capture null
                    val local = Rect()
                    if (!message.getLocalVisibleRect(local) || !local.contains(line)) return@capture null
                    val safe = insetSafe(root) ?: return@capture null
                    val messageBounds = bounds(message)
                    val layout = checkNotNull(message.layout)
                    val observed = (0 until layout.lineCount).filter { index ->
                        val target = Rect(message.totalPaddingLeft, message.totalPaddingTop + layout.getLineTop(index),
                            message.width - message.totalPaddingRight, message.totalPaddingTop + layout.getLineBottom(index))
                        local.contains(target) && safe.contains(Rect(target).apply { offset(messageBounds.left, messageBounds.top) })
                    }
                    val targetLine = if (first) 0 else layout.lineCount - 1
                    if (targetLine !in observed) return@capture null
                    check(layout.getLineEnd(layout.lineCount - 1) >= message.text.length &&
                        (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    capturedLines = observed
                    val stamp = JSONObject().put("message", message.text.toString()).put("lineCount", layout.lineCount)
                        .put("visibleLines", JSONArray(observed)).put("safeInWindow", safe.toShortString())
                        .put("targetLineInMessage", line.toShortString()).put("textPx", message.textSize.toDouble())
                        .put("layoutLines", JSONArray((0 until layout.lineCount).map { index ->
                            "${layout.getLineStart(index)}:${layout.getLineEnd(index)}:${layout.getLineTop(index)}:${layout.getLineBottom(index)}"
                        })).toString()
                    val visible = exposed(message) ?: return@capture null
                    RetryFrame(bounds(root), reader.documentId, message, messageBounds, visible, qualificationStamp = stamp)
                }
                coveredLines.addAll(capturedLines)
            }
            scenario.onActivity { activity ->
                owner.verify(activity)
                check(coveredLines == (0 until checkNotNull(message.layout).lineCount).toSet()) {
                    "The two bounded body captures did not cover every rendered message line"
                }
                receipt.put("bodyCoveredLines", JSONArray(coveredLines.sorted()))
            }
            // Reveal/capture the complete actions using their owned viewport; never resize the dialog.
            for (label in listOf("Close", "Retry")) {
                lateinit var button: NativeChip
                scenario.onActivity { activity ->
                    owner.verify(activity)
                    button = nativeTestViews(sheet.contentView).filterIsInstance<NativeChip>().single {
                        it.text.toString() == label && it.isShown && it.isEnabled
                    }
                    button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)
                }
                await(scenario, "fully exposed landscape $label") { activity ->
                    owner.verify(activity)
                    val exposed = Rect()
                    if (button.isLayoutRequested || !button.getLocalVisibleRect(exposed) ||
                        exposed != Rect(0, 0, button.width, button.height)) return@await false
                    val dp48 = (48 * button.resources.displayMetrics.density).roundToInt()
                    check(button.width >= dp48 && button.height >= dp48 && visibleAction(button))
                    check(reader.errorPresentation === incident && sheet.isShowing && retryAction(activity) === retry)
                    true
                }
                val window = checkNotNull(sheet.window)
                capture(scenario, "landscape-${label.lowercase()}-action", "reader-error-dialog", window,
                    { checkNotNull(sheet.window) }) { activity, root ->
                    check(sheet.isShowing && reader.errorPresentation === incident && reader.documentId == failedEpoch &&
                        retryAction(activity) === retry && button.rootView === root && button.text.toString() == label)
                    if (!sheet.canAcceptSensitiveAction || !visibleAction(button)) return@capture null
                    val local = Rect()
                    if (!button.getLocalVisibleRect(local) || local != Rect(0, 0, button.width, button.height)) return@capture null
                    val area = exposed(button) ?: return@capture null
                    val safe = insetSafe(root) ?: return@capture null
                    if (!safe.contains(bounds(button))) return@capture null
                    val expectedPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, button.resources.displayMetrics)
                    val normal = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { fontScale = 1f })
                    val baselinePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, normal.resources.displayMetrics)
                    check(button.resources.configuration.fontScale == 2f &&
                        kotlin.math.abs(button.textSize - expectedPx) < .75f && button.textSize > baselinePx)
                    val layout = checkNotNull(button.layout)
                    check(layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) >= button.text.length &&
                        (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                    val stamp = JSONObject().put("label", button.text.toString()).put("textPx", button.textSize.toDouble())
                        .put("expected2xPx", expectedPx.toDouble()).put("baseline1xPx", baselinePx.toDouble())
                        .put("lineCount", layout.lineCount).put("safeInWindow", safe.toShortString()).toString()
                    RetryFrame(bounds(root), reader.documentId, button, bounds(button), area, qualificationStamp = stamp)
                }
            }
        }

        private fun insetSafe(root: View): Rect? {
            val insets = ViewCompat.getRootWindowInsets(root) ?: return null
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            return bounds(root).apply { left += edges.left; top += edges.top; right -= edges.right; bottom -= edges.bottom }
                .takeUnless { it.isEmpty }
        }

        fun bind(activity: ReaderTestActivity) {
            owner = RetryOwner(activity)
            owner.verify(activity)
        }

        fun terminal(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel, uri: Uri, source: File,
            failure: ReaderModel.ErrorPresentation, epoch: Long, progress: View, retry: NativeChip) {
            lateinit var sheet: NativeActionSheet
            lateinit var window: Window
            scenario.onActivity { activity ->
                owner.verify(activity)
                check(retryAction(activity) === retry)
                sheet = retry.rootView.findViewTreeOnBackPressedDispatcherOwner() as NativeActionSheet
                window = checkNotNull(sheet.window)
                check(window !== activity.window && window.decorView === retry.rootView)
            }
            capture(scenario, "terminal-error", "reader-error-dialog", window, {
                checkNotNull(sheet.window)
            }) { activity, root ->
                val surface = sheet.contentView
                if (!sheet.isShowing || !sheet.canAcceptSensitiveAction || root !in activity.testViewWindows(true) ||
                    retry.rootView !== root || retryAction(activity) !== retry || !visibleAction(retry, namedRetry = malformed) ||
                    reader.errorPresentation !== failure || reader.documentId != epoch || reader.source != uri ||
                    !reader.canRetryOpening || reader.passwordRequired || reader.loading || reader.info != null ||
                    reader.documentHash != null || progress.visibility != View.GONE ||
                    source.exists() != malformed || malformed && !source.isFile)
                    return@capture null
                if (malformed && nativeTestViews(surface).filterIsInstance<TextView>().none {
                        it.text.toString() == failure.message && exposed(it) != null
                    }) return@capture null
                val visible = exposed(surface) ?: return@capture null
                RetryFrame(bounds(root), epoch, surface, bounds(surface), visible)
            }
            if (malformed) receipt.put("visibleErrorAndAccessibleRetry", true)
        }

        fun recovered(scenario: ActivityScenario<ReaderTestActivity>, reader: ReaderModel, uri: Uri, hash: String,
            failedEpoch: Long, progress: View, retry: NativeChip, route: View) {
            lateinit var window: Window
            scenario.onActivity { activity -> owner.verify(activity); window = activity.window }
            capture(scenario, "recovered-page", "reader-activity", window, { it.window }) { activity, root ->
                if (!route.isShown || route.rootView !== root || retry.isAttachedToWindow || retryAction(activity) != null ||
                    reader.errorPresentation != null || reader.documentId <= failedEpoch || reader.source != uri ||
                    reader.documentHash != hash || reader.loading || reader.pageLoading || progress.visibility != View.GONE)
                    return@capture null
                val pages = nativeTestViews(route).filterIsInstance<NativeReaderPages>()
                    .singleOrNull { it.isAttachedToWindow && it.isShown }
                    ?: return@capture null
                if (pages.isLayoutRequested || pages.isComputingLayout || pages.hasPendingAdapterUpdates())
                    return@capture null
                val row = pages.layoutManager?.findViewByPosition(0)?.takeIf {
                    it.parent === pages && it.windowToken === root.windowToken && pages.getChildAdapterPosition(it) == 0
                } ?: return@capture null
                val bitmap = reader.pageImages[0]?.bitmap?.takeUnless { it.isRecycled } ?: return@capture null
                val pose = pages.displayedPagePose(0)
                if (pages.displayedPageBitmap(0) !== bitmap || pose != reader.viewport) return@capture null
                val visible = exposed(row) ?: return@capture null
                RetryFrame(bounds(root), reader.documentId, row, bounds(row), visible, bitmap, bitmap.generationId, pose)
            }
        }

        private fun capture(scenario: ActivityScenario<ReaderTestActivity>, phase: String, role: String,
            window: Window, currentWindow: (ReaderTestActivity) -> Window, requireMatchingCommits: Boolean = false,
            frame: (ReaderTestActivity, View) -> RetryFrame?) {
            val root = window.decorView
            val deadline = minOf(workDeadline, SystemClock.uptimeMillis() + 3_000)
            var epoch = -1L
            var qualification: String? = null
            val bitmap = copyOwnedCommittedWindow(scenario, root, phase, RetryFrame::bounds, deadline, {
                check(SystemClock.uptimeMillis() < deadline) { "$phase frame/copy deadline elapsed" }
                owner.verify(it)
                check(window.decorView === root && currentWindow(it) === window)
            }, captureWindow = currentWindow, requireMatchingCommits = requireMatchingCommits) { activity ->
                if (!root.isAttachedToWindow || !root.isHardwareAccelerated || !root.hasWindowFocus() || exposed(root) == null)
                    return@copyOwnedCommittedWindow null
                frame(activity, root)?.also { epoch = it.epoch; qualification = it.qualificationStamp }
            }
            val png = File(directory, "$phase.png")
            try {
                check(epoch >= 0)
                check(png.createNewFile())
                try {
                    png.outputStream().use { output ->
                        val bounded = if (!landscapeDoubleFont) output else object : java.io.FilterOutputStream(output) {
                            override fun write(b: Int) { check(encodedBytes < 24L * 1024 * 1024); out.write(b); encodedBytes++ }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                check(encodedBytes + len <= 24L * 1024 * 1024); out.write(b, off, len); encodedBytes += len
                            }
                        }
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bounded))
                    }
                    val bytes = png.readBytes()
                    check(bytes.isNotEmpty())
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
                    captures.put(JSONObject().put("phase", phase).put("windowRole", role)
                        .put("png", png.name).put("bytes", bytes.size).put("sha256", hash)
                        .put("width", bitmap.width).put("height", bitmap.height).put("documentEpoch", epoch)
                        .put("orientation", owner.orientation).put("method", "frame-commit/pixel-copy")
                        .also { row -> if (qualification != null) row.put("qualification", JSONObject(qualification!!)) })
                } catch (failure: Throwable) {
                    if (landscapeDoubleFont) {
                        try {
                            val failed = receipt.optJSONArray("failedArtifacts") ?: JSONArray().also { receipt.put("failedArtifacts", it) }
                            failed.put(JSONObject().put("phase", phase).put("png", png.name).put("bytes", png.length())
                                .put("status", "partial_or_failed_preserved").put("failure", readerQualificationFailure(failure)))
                        } catch (recordFailure: Throwable) { failure.addSuppressed(recordFailure) }
                    } else if (!png.delete()) failure.addSuppressed(IllegalStateException("Could not remove incomplete $phase PNG"))
                    throw failure
                }
            } finally { bitmap.recycle() }
        }

        private fun bounds(view: View): Rect {
            val at = IntArray(2).also(view::getLocationInWindow)
            return Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
        }

        private fun exposed(view: View): Rect? = Rect().takeIf {
            view.isShown && !view.isLayoutRequested && view.getGlobalVisibleRect(it) && !it.isEmpty
        }

        fun markComplete() {
            check(captures.length() == (if (landscapeDoubleFont) 5 else 2) && receipt.optBoolean("fixtureBytesPreserved"))
            if (malformed) check(receipt.optBoolean("visibleErrorAndAccessibleRetry") &&
                receipt.optBoolean("malformedBytesPreservedUntilRepair") && receipt.optBoolean("retryAccessibilityClickAccepted"))
            receipt.put("captureStatus", "captured")
        }

        fun publish(failure: Throwable?) {
            failure?.let {
                receipt.put("failureType", it.javaClass.name)
                if (landscapeDoubleFont) receipt.put("failure", readerQualificationFailure(it))
            }
            if (landscapeDoubleFont) receipt.put("fixtureAndOrientationClosureComplete", failure == null)
            val text = receipt.toString(2)
            if (landscapeDoubleFont) check(text.toByteArray().size < 1_048_576)
            File(directory, "receipt.json").also { check(it.createNewFile()); it.writeText(text) }
            instrumentation.addResults(Bundle().apply {
                putString("alldoc.retry.receipt", "cache/${directory.name}/receipt.json")
            })
        }
    }

    private fun retryAction(activity: ReaderTestActivity): NativeChip? {
        val decor = activity.window.decorView
        return activity.testViewWindows(includeDialogs = true).asSequence()
            .filter { it !== decor && it.hasWindowFocus() }
            .filter { window -> nativeTestViews(window).any {
                it.isShown && ViewCompat.getAccessibilityPaneTitle(it)?.toString() == "Couldn’t open document"
            } }
            .flatMap(::nativeTestViews).filterIsInstance<NativeChip>()
            .singleOrNull { it.text.toString() == "Retry" && it.isEnabled && it.isShown }
    }

    private fun visibleAction(button: NativeChip, namedRetry: Boolean = false): Boolean {
        val node = button.createAccessibilityNodeInfo()
        return try {
            node.isEnabled && node.isVisibleToUser && node.isClickable && (!namedRetry ||
                (node.text?.toString() == "Retry" || node.contentDescription?.toString() == "Retry") &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        }
        finally { @Suppress("DEPRECATION") node.recycle() }
    }

    private fun await(scenario: ActivityScenario<ReaderTestActivity>, phase: String,
        ready: (ReaderTestActivity) -> Boolean) {
        val end = minOf(workDeadline, SystemClock.uptimeMillis() + 7_000)
        while (SystemClock.uptimeMillis() < end) {
            var complete = false
            scenario.onActivity { activity -> activity.verifyTestDisplay(); complete = ready(activity) }
            if (complete) return
            SystemClock.sleep(25)
        }
        throw AssertionError("Timed out waiting for $phase")
    }

    private fun checkFixtureAdmission() {
        check(ServiceLoaderWrapper.loadSingleServiceOrNull(ActivityInvoker::class.java) is OwnedReaderActivityInvoker)
        if (InstrumentationRegistry.getArguments().getString("alldocDisplayId") != null) return
        // Match the existing ordinary launch guard before AndroidX can apply CLEAR_TASK.
        check(instrumentation.targetContext.getSystemService(ActivityManager::class.java).appTasks.isEmpty()) {
            "Existing target app task: fixture launch refused"
        }
        var idle = false
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            idle = Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }
        }
        check(idle) { "Existing target or test Activity: fixture launch refused" }
    }
}

internal fun matchesRetryOrientation(request: Int, referenceConfiguration: Int, configuration: Int,
    width: Int, height: Int, layoutPending: Boolean): Boolean = when (request) {
    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
    ActivityInfo.SCREEN_ORIENTATION_BEHIND,
    ActivityInfo.SCREEN_ORIENTATION_USER,
    ActivityInfo.SCREEN_ORIENTATION_FULL_USER,
    ActivityInfo.SCREEN_ORIENTATION_SENSOR,
    ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
    ActivityInfo.SCREEN_ORIENTATION_NOSENSOR -> !layoutPending && when (configuration) {
        Configuration.ORIENTATION_PORTRAIT -> width > 0 && height > width
        Configuration.ORIENTATION_LANDSCAPE -> height > 0 && width > height
        else -> false
    }
    // Keep the strict configuration check for fixed requests and LOCKED. Reapplying LOCKED
    // locks the current rotation, so a changed axis still fails this check.
    else -> configuration == referenceConfiguration &&
        (configuration != Configuration.ORIENTATION_LANDSCAPE || width > height)
}
