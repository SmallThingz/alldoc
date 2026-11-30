package app.smallthingz.alldoc.sources

import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONObject
import org.junit.runner.Description
import org.junit.runner.Result
import org.junit.runner.notification.RunListener
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Used only by the separately admitted exact engine-only attempt. */
class OwnedHeadlessRunListener : RunListener() {
    // AndroidJUnitRunner constructs listeners on main; run-start precedes test work on its worker.
    override fun testRunStarted(description: Description) {
        OwnedHeadlessGuard.install()
    }
    override fun testStarted(description: Description) {
        OwnedHeadlessGuard.testStarted(description.className + "#" + description.methodName)
    }
    override fun testRunFinished(result: Result) {
        OwnedHeadlessGuard.finished(result.runCount)
    }
}

internal object OwnedHeadlessGuard {
    const val SELECTOR = "app.smallthingz.alldoc.sources.BundledExamplesTest#everyBundledExampleOpensAsReadablePagesThroughTheRealEngine"
    const val HEAVY_PDF = "app.smallthingz.alldoc.engine.HeavyPageQualificationTest#layeredPdfKeepsSharpTextDarkPaperAndPhotos"
    const val HEAVY_PRESENTATION = "app.smallthingz.alldoc.engine.HeavyPageQualificationTest#layeredPresentationKeepsSharpTextDarkPaperAndPhotos"
    const val NEW_WORD_CAPTURE = "app.smallthingz.alldoc.engine.AutoRenderQualificationTest#stagedDocumentRendersOriginalAndActualAuto"
    const val WORD_FIRST = "app.smallthingz.alldoc.engine.AutoRenderQualificationTest#stagedWordFirstPageRetainsNativeLayoutAndCompleteText"
    const val WORD_MIDDLE = "app.smallthingz.alldoc.engine.AutoRenderQualificationTest#stagedWordMiddlePageRetainsNativeLayoutAndCompleteText"
    const val WORD_LAST = "app.smallthingz.alldoc.engine.AutoRenderQualificationTest#stagedWordLastPageRetainsNativeLayoutAndCompleteText"
    const val NEW_SHEET_CAPTURE = "app.smallthingz.alldoc.engine.SheetRenderQualificationTest#stagedWorkbookRendersGridChartAndFarCellsWithoutPrintLayout"
    const val PDF_SOURCE_ELIGIBILITY_PERFORMANCE = "app.smallthingz.alldoc.pdf.PdfSourceEligibilityPerformanceTest#fiveSourceColorPagesAndRepeatedBackscrollPreserveAuthoredContent"
    const val STAGED_SHEET_MODEL_CACHE = "app.smallthingz.alldoc.ui.ReaderWorksheetModelTest#stagedXlsxPanZoomKeepsNativePixelsAndRejectsStaleOwner"
    const val SERVICE_LIFECYCLE = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#serviceDestructionBeforeCallbackRegistrationDoesNotLinkOrLeakInput"
    const val EXPLICIT_SELECTION_PRIORITY = "app.smallthingz.alldoc.ui.ReaderAllocationTest#explicitSelectionPreemptsOptionalPixelsAndResumesAfterSuccessFailureOrCancellation"
    const val OFFICE_WARNING_SCOPE = "app.smallthingz.alldoc.engine.OfficeDetailTest#xlsxVisualMetadataKeepsExportWarningsOutOfPageAndWorksheetStates"
    const val PPTX_PAGE_TIMING = "app.smallthingz.alldoc.engine.PptxPageTimingTest#sampleOpenFirstRepeatNextAndRevisit"
    const val OFFICE_DETAIL_CACHE = "app.smallthingz.alldoc.engine.OfficeDetailTest#officeDetailRerendersNativelyAndReusesItsBoundedCache"
    const val WORD_FIT_DIMENSIONS = "app.smallthingz.alldoc.engine.OfficeDetailTest#wordFitDimensionsSurviveRasterEvictionWithoutCrossingSessionOrCancel"
    const val WORD_MIXED_PAGE_ASPECT = "app.smallthingz.alldoc.engine.OfficeDetailTest#wordMixedPageAspectSurvivesFitEvictionZoomAndReaderPaletteChanges"
    const val LARGE_WORKSHEET_EXCERPT = "app.smallthingz.alldoc.engine.EngineRenderingTest#largeWorksheetOpensWithExplicitBoundedTextExcerpt"
    const val PRINT_NULL_ADMISSION = "app.smallthingz.alldoc.ui.DocumentPrintAdapterTest#nullAdmissionReleasesAndNormalFinishDetachesNextAdapter"
    const val PRINT_THROWN_ADMISSION = "app.smallthingz.alldoc.ui.DocumentPrintAdapterTest#thrownAdmissionPreservesFailureAndReleasesItsObserver"
    const val PRINT_DESTROYED_OWNER = "app.smallthingz.alldoc.ui.DocumentPrintAdapterTest#destroyedOwnerRejectsAdmissionWithoutCallingThePrintService"
    const val PRINT_OWNER_DRAIN = "app.smallthingz.alldoc.ui.DocumentPrintAdapterTest#ownerDestructionCancelsEveryAdapterAndDrainsActiveWorkBeforeRelease"
    const val SHEET_VIEWPORT_RECOVERY = "app.smallthingz.alldoc.ui.ReaderWorksheetModelTest#failedViewportOnlyRetriesWhenTheViewportChanges"
    const val SERVICE_WARNING_EOF = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#renderedWarningsCommitBeforeEofAndOnlyPublishNewVisualMetadata"
    const val SERVICE_WARNING_CALLBACKS = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#warningCallbacksCoalesceWithoutBlockingAnotherOutputOrReorderingState"
    const val SERVICE_WARNING_ORDER = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#outOfOrderPngCompletionUnionsWarningsAndRetainsTheNewestState"
    const val SERVICE_WARNING_RENDER_WAIT = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#completedProducerEofAndWarningsDoNotWaitForAnotherRender"
    const val SERVICE_WARNING_FAILURE = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#failedOrCancelledPngDoesNotPublishUntilASuccessfulProducerCompletes"
    const val SERVICE_WARNING_SESSION = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#closedOrReplacedSessionCannotPublishAnEarlierProducerWarning"
    const val SERVICE_WARNING_BOUNDS = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#renderedWarningMetadataRetainsExistingBoundsAndScalarSafety"
    const val SERVICE_WARNING_DUPLICATES = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#repeatedAndTruncatedWarningsDoNotHideLaterUniqueRenderNotes"
    const val CLIENT_WARNING_EOF = "app.smallthingz.alldoc.clienttest.DocumentApiTest#laterSlideGradientWarningIsVisibleInSdkStatusImmediatelyAfterPngEof"
    const val OFFICE_WARNING_COMPLETION = "app.smallthingz.alldoc.engine.OfficeDetailTest#failedBitmapThenSuccessfulPagePublishesOnlyTheSuccessfulNote"
    const val READER_WARNING_SUCCESS = "app.smallthingz.alldoc.ui.ReaderAllocationTest#acceptedLaterSlideAndRegionPublishSessionWarningsOnce"
    const val READER_WARNING_FAILURE = "app.smallthingz.alldoc.ui.ReaderAllocationTest#failedPageAndRegionDoNotPublishSessionWarnings"
    const val READER_WARNING_LIFECYCLE = "app.smallthingz.alldoc.ui.ReaderAllocationTest#cancelledOrReplacedPageAndRegionDoNotPublishLateWarnings"
    const val INPUT_DELAYED_SUCCESS = "app.smallthingz.alldoc.engine.DocumentInputTest#emptyNonblockingSourceRetriesUntilProviderWrites"
    const val INPUT_DELAYED_CANCEL = "app.smallthingz.alldoc.engine.DocumentInputTest#emptyNonblockingSourceRemainsCancellable"
    const val INPUT_FRAGMENTED_SUCCESS = "app.smallthingz.alldoc.engine.StreamingInputTest#fragmentedPdfPrefixPreservesBytesAndHash"
    const val INPUT_FRAGMENTED_CANCEL = "app.smallthingz.alldoc.engine.StreamingInputTest#incompletePrefixRemainsCancellable"
    const val SERVICE_DISCOVERY = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#discoveryIsBoundedIsolatedAndDoesNotAdmitDocumentWork"
    const val CLIENT_DISCOVERY = "app.smallthingz.alldoc.clienttest.DocumentApiTest#capabilityDiscoveryRejectsStaleAndMalformedRepliesWithoutOpening"
    const val CLIENT_PROTOCOL = "app.smallthingz.alldoc.clienttest.DocumentApiTest#sdkRejectsUnsupportedProtocolBeforeOpeningAndConsumesInput"
    const val CLIENT_OPEN_CURRENT = "app.smallthingz.alldoc.clienttest.DocumentApiTest#sdkRechecksRequestAfterVersionReplyBeforeOpening"
    const val SERVICE_PAGE_IMAGES = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#pageImagePoliciesAreStrictAndReachTheRendererWithoutBooleanFallback"
    const val CLIENT_PAGE_IMAGES = "app.smallthingz.alldoc.clienttest.DocumentApiTest#pageAutoPolicyPreservesPhotoAndAdaptsVectorPaperAcrossUid"
    const val SERVICE_PAGE_REGION = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#pageRegionBoundsGeometryAndWarningsAreCommittedBeforeEof"
    const val SERVICE_PAGE_REGION_CANCEL = "app.smallthingz.alldoc.ipc.DocumentServiceMemoryTest#pageRegionCancellationAndFailedOutputRetainWarningsUntilSuccess"
    const val CLIENT_PAGE_REGION = "app.smallthingz.alldoc.clienttest.DocumentApiTest#pageRegionMatchesAuthoredPresentationAndPreservesPhotoAcrossUid"
    const val CLIENT_WORD_REGION = "app.smallthingz.alldoc.clienttest.DocumentApiTest#wordPageRegionRendersDetailAtTwoAndAHalfTimesBaseAcrossUid"
    const val SDK_INPUT_ASYNC = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#providerCloseListenerSourceSurvivesAsynchronousOpen"
    const val SDK_INPUT_INLINE_CALLBACK = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#callbackBeforeOpenReturnsReleasesSourceAndKeepsDocumentOwner"
    const val SDK_INPUT_PRODUCER_ERROR = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#reliableProducerFailureSurvivesTheInputHandoff"
    const val SDK_INPUT_CANCEL_CLOSE_ERROR = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#cancelledDocumentReleasesInputEvenWhenRemoteCloseFails"
    const val SDK_INPUT_CLIENT_CLOSE = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#closingClientReleasesPendingInputAndSuppressesLateCallback"
    const val SDK_INPUT_DISCONNECT = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#disconnectReleasesPendingInputAndSuppressesLateCallback"
    const val SDK_INPUT_DISCONNECT_RETURN = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#disconnectBeforeOpenReturnsClosesReturnedSessionAndInput"
    const val SDK_INPUT_REJECTED = "app.smallthingz.alldoc.api.AllDocClientInputOwnershipTest#rejectedOpenConsumesInputWithoutStartingSession"
    const val READER_CONTINUOUS_VIEW = "app.smallthingz.alldoc.ui.ReaderAllocationTest#continuousDocumentsRejectPresentAndKeepTextUntilNormalIsSelected"
    const val READER_INACTIVE_CACHE = "app.smallthingz.alldoc.ui.ReaderAllocationTest#stoppingReleasesAdjacentPageReferencesWithoutDowngradingTheVisibleWindow"
    const val READER_SEARCH_RASTER = "app.smallthingz.alldoc.ui.ReaderAllocationTest#temporarySearchRetainsCurrentRasterButAppearanceAndExplicitTextStillInvalidate"
    private const val PDF_POSITIVE_BACKSCROLL = "app.smallthingz.alldoc.pdf.PdfPositiveBackscrollPerformanceTest#appliedPagesRevisitAfterLiveRendererEviction"
    private const val PDF_DERIVATIVES_CLASS = "app.smallthingz.alldoc.pdf.PdfReaderDerivativesTest"
    private val pdfPositiveSelectors = setOf(
        "backscrollReopensUnlinkedBackingWithoutWorkerAndInvalidatesOldToken",
        "thirteenthBackingEvictsLeastRecentAndCloseDrainsBothTiers",
        "oneByteBudgetCountsEachBackingOnceAndEvictsBeforeAnotherOpen",
        "externalSessionsKeepNoDormantDescriptor",
        "pagePaperInkAndOwnerDoNotShareLiveSelections",
        "cancellationBeforeAndDuringColdAdmissionClosesUnpublishedDescriptors",
        "cancelledReopenKeepsBackingButAnOpenErrorDropsItAndAllowsWorkerRetry",
        "unknownProducerFailureAndDiscardedRasterStayRetryable",
    ).map { "$PDF_DERIVATIVES_CLASS#$it" }.toSet() + PDF_POSITIVE_BACKSCROLL
    private val readerModelSelectors = setOf(READER_CONTINUOUS_VIEW, READER_INACTIVE_CACHE, READER_SEARCH_RASTER)
    private val sdkInputOwnershipSelectors = setOf(
        SDK_INPUT_ASYNC, SDK_INPUT_INLINE_CALLBACK, SDK_INPUT_PRODUCER_ERROR, SDK_INPUT_CANCEL_CLOSE_ERROR,
        SDK_INPUT_CLIENT_CLOSE, SDK_INPUT_DISCONNECT, SDK_INPUT_DISCONNECT_RETURN, SDK_INPUT_REJECTED)
    private val capabilityClientSelectors = setOf(CLIENT_DISCOVERY, CLIENT_PROTOCOL, CLIENT_OPEN_CURRENT, CLIENT_PAGE_IMAGES,
        CLIENT_PAGE_REGION, CLIENT_WORD_REGION)
    private val capabilitySelectors = capabilityClientSelectors + setOf(SERVICE_DISCOVERY, SERVICE_PAGE_IMAGES, SERVICE_PAGE_REGION, SERVICE_PAGE_REGION_CANCEL)
    private val inputSelectors = setOf(
        INPUT_DELAYED_SUCCESS, INPUT_DELAYED_CANCEL, INPUT_FRAGMENTED_SUCCESS, INPUT_FRAGMENTED_CANCEL)
    private val warningSelectors = setOf(
        SERVICE_WARNING_EOF, SERVICE_WARNING_CALLBACKS, SERVICE_WARNING_ORDER,
        SERVICE_WARNING_RENDER_WAIT, SERVICE_WARNING_FAILURE, SERVICE_WARNING_SESSION,
        SERVICE_WARNING_BOUNDS, SERVICE_WARNING_DUPLICATES, CLIENT_WARNING_EOF,
        OFFICE_WARNING_COMPLETION, READER_WARNING_SUCCESS, READER_WARNING_FAILURE,
        READER_WARNING_LIFECYCLE)
    private val selectors = setOf(SELECTOR, HEAVY_PDF, HEAVY_PRESENTATION, NEW_WORD_CAPTURE, WORD_FIRST, WORD_MIDDLE, WORD_LAST, NEW_SHEET_CAPTURE, STAGED_SHEET_MODEL_CACHE, PDF_SOURCE_ELIGIBILITY_PERFORMANCE, SERVICE_LIFECYCLE, EXPLICIT_SELECTION_PRIORITY,
        OFFICE_WARNING_SCOPE, PPTX_PAGE_TIMING, OFFICE_DETAIL_CACHE, WORD_FIT_DIMENSIONS, WORD_MIXED_PAGE_ASPECT, LARGE_WORKSHEET_EXCERPT,
        PRINT_NULL_ADMISSION, PRINT_THROWN_ADMISSION, PRINT_DESTROYED_OWNER, PRINT_OWNER_DRAIN, SHEET_VIEWPORT_RECOVERY) + warningSelectors + inputSelectors + capabilitySelectors + sdkInputOwnershipSelectors + readerModelSelectors + pdfPositiveSelectors
    private lateinit var selector: String
    private const val LISTENER = "app.smallthingz.alldoc.sources.OwnedHeadlessRunListener"
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val queue = ArrayBlockingQueue<String>(128)
    private val sequence = AtomicInteger()
    @Volatile private var installed = false
    @Volatile private var started = false
    @Volatile private var dispatched = false
    @Volatile private var fault: String? = null
    @Volatile private var deliveredSequence = 0
    private lateinit var nonce: String
    private lateinit var goFile: File
    private lateinit var stopFile: File
    private var deadline = 0L
    private var birth = 0L

    fun install() {
        check(!installed) { "Duplicate headless observer" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "Headless setup requires the instrumentation worker" }
        selector = requireNotNull(args.getString("class"))
        require(selector in selectors && args.getString("listener") == LISTENER)
        require(args.getString("alldocHeadless") == "1" && !args.containsKey("alldocDisplayId"))
        nonce = requireNotNull(args.getString("alldocNonce"))
        require(nonce.matches(Regex("[a-f0-9]{32}")))
        requireCaseArguments()
        require(args.getString("alldocUid")?.toInt() == Process.myUid())
        deadline = requireNotNull(args.getString("alldocDeadlineElapsedMs")).toLong()
        require(deadline > SystemClock.elapsedRealtime() && deadline - SystemClock.elapsedRealtime() <= 21_000)
        birth = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')[19].toLong()
        val context = instrumentation.targetContext
        val targetPackage = if (selector == CLIENT_WARNING_EOF || selector in capabilityClientSelectors)
            "app.smallthingz.alldoc.clienttest" else "app.smallthingz.alldoc"
        require(context.packageName == targetPackage && context.applicationInfo.uid == Process.myUid())
        goFile = File(context.filesDir, "qa-owned-$nonce.go")
        stopFile = File(context.filesDir, "qa-owned-$nonce.stop")
        require(!goFile.exists() && !stopFile.exists()) { "Nonce was already used" }
        installed = true
        thread(name = "owned-headless-watchdog", isDaemon = true) {
            while (true) {
                val stop = runCatching { stopFile.takeIf { it.isFile && it.length() <= 64 }?.readText() == nonce }.getOrDefault(false)
                if (stop || fault != null || SystemClock.elapsedRealtime() >= deadline) {
                    Process.killProcess(Process.myPid())
                    return@thread
                }
                Thread.sleep(20)
            }
        }
        thread(name = "owned-headless-receipts", isDaemon = true) {
            while (true) {
                val receipt = queue.take()
                instrumentation.sendStatus(2, Bundle().apply { putString("stream", "[owned-headless] " + receipt + "\n") })
                deliveredSequence = JSONObject(receipt).getInt("seq")
            }
        }
        val register = Runnable {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(ActivityLifecycleCallback { _, _ ->
                lose("Unexpected Activity in engine-only process")
            })
            if (Stage.values().any { monitor.getActivitiesInStage(it).isNotEmpty() })
                lose("Activity already present in engine-only process")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) register.run() else instrumentation.runOnMainSync(register)
        check(fault == null)
        emit("process", mapOf("package" to context.packageName, "selector" to selector,
            "deadlineElapsedMs" to deadline))
    }

    fun testStarted(actual: String) {
        if (!installed || started || actual != selector) {
            lose("Headless observer requires exactly one bound method")
            return
        }
        started = true
        emit("test-started", mapOf("selector" to actual))
    }

    /** Runs inside the original test body: listener exceptions cannot bypass this gate. */
    fun admitIfRequested(expectedSelector: String = SELECTOR) {
        val requested = args.getString("listener") == LISTENER ||
            listOf("alldocNonce", "alldocHeadless", "alldocUid", "alldocDeadlineElapsedMs", "alldocDisplayId").any(args::containsKey)
        if (!requested) return
        check(installed && started && !dispatched && fault == null) { "Headless listener not installed/admitted" }
        check(expectedSelector == selector && args.getString("class") == selector && args.getString("alldocHeadless") == "1")
        requireCaseArguments()
        check(Looper.myLooper() != Looper.getMainLooper())
        while (SystemClock.elapsedRealtime() < deadline) {
            check(fault == null) { "Headless ownership lost" }
            val go = runCatching { goFile.takeIf { it.isFile && it.length() <= 64 }?.readText() == nonce }.getOrDefault(false)
            if (go) {
                dispatched = true
                emit("dispatch", mapOf("selector" to selector))
                flush()
                check(fault == null && SystemClock.elapsedRealtime() < deadline)
                return
            }
            Thread.sleep(10)
        }
        error("Headless admission deadline expired")
    }


    private fun requireCaseArguments() {
        val heavyKeys = setOf("heavyToken", "heavyAppSha256", "heavyPage", "heavyTimeoutMs",
            "heavyProfile", "heavyThemeRows")
        val stagedKeys = args.keySet().filter {
            it.startsWith("heavy") || it.startsWith("autoRender") || it.startsWith("sheetRender")
        }.toSet()
        val pdfKeys = args.keySet().filter { it.startsWith("pdfEligibility") }.toSet()
        if (selector == PDF_SOURCE_ELIGIBILITY_PERFORMANCE) {
            require(stagedKeys.isEmpty()) { "PDF eligibility benchmark uses no staged inputs" }
            require(pdfKeys == setOf("pdfEligibilityPairId", "pdfEligibilityRunId", "pdfEligibilityVariant",
                "pdfEligibilityAppSha256", "pdfEligibilityTestSha256")) { "Expected exactly five PDF eligibility arguments" }
            require(args.getString("pdfEligibilityPairId")?.matches(Regex("[a-zA-Z0-9_-]{1,48}")) == true)
            require(args.getString("pdfEligibilityRunId")?.matches(Regex("[a-f0-9]{8,64}")) == true)
            require(args.getString("pdfEligibilityVariant") in setOf("baseline", "candidate"))
            require(args.getString("pdfEligibilityAppSha256")?.matches(Regex("[a-f0-9]{64}")) == true)
            require(args.getString("pdfEligibilityTestSha256")?.matches(Regex("[a-f0-9]{64}")) == true)
            return
        }
        require(pdfKeys.isEmpty()) { "PDF eligibility arguments require their exact method selector" }
        if (selector == SELECTOR || selector == SERVICE_LIFECYCLE || selector == EXPLICIT_SELECTION_PRIORITY ||
            selector == OFFICE_WARNING_SCOPE || selector == PPTX_PAGE_TIMING || selector == OFFICE_DETAIL_CACHE || selector == WORD_FIT_DIMENSIONS || selector == WORD_MIXED_PAGE_ASPECT || selector == LARGE_WORKSHEET_EXCERPT ||
            selector == PRINT_NULL_ADMISSION || selector == PRINT_THROWN_ADMISSION ||
            selector == PRINT_DESTROYED_OWNER || selector == PRINT_OWNER_DRAIN || selector == SHEET_VIEWPORT_RECOVERY ||
            selector in warningSelectors || selector in inputSelectors || selector in capabilitySelectors ||
            selector in sdkInputOwnershipSelectors || selector in readerModelSelectors || selector in pdfPositiveSelectors) {
            require(stagedKeys.isEmpty()) { "This method has no staged-input arguments" }
            return
        }
        if (selector == NEW_WORD_CAPTURE || selector == WORD_FIRST || selector == WORD_MIDDLE ||
            selector == WORD_LAST || selector == NEW_SHEET_CAPTURE || selector == STAGED_SHEET_MODEL_CACHE) {
            val prefix = if (selector == NEW_SHEET_CAPTURE || selector == STAGED_SHEET_MODEL_CACHE) "sheetRender" else "autoRender"
            require(stagedKeys == setOf(prefix + "Token", prefix + "RequestSha256")) {
                "Only the fixed NEW stress argument schema is admitted"
            }
            require(args.getString(prefix + "Token") == nonce)
            require(args.getString(prefix + "RequestSha256")?.matches(Regex("[a-f0-9]{64}")) == true)
            return
        }
        require(stagedKeys == heavyKeys) { "Only the fixed original heavy argument schema is admitted" }
        require(args.getString("heavyToken") == nonce)
        require(args.getString("heavyAppSha256")?.matches(Regex("[a-f0-9]{64}")) == true)
        require(args.getString("heavyPage") == "0" && args.getString("heavyTimeoutMs") == "15000")
        require(args.getString("heavyProfile") == "false" && args.getString("heavyThemeRows") == "off")
    }

    fun finished(count: Int) {
        emit("run-finished", mapOf("tests" to count, "dispatched" to dispatched, "noActivity" to (fault == null)))
        flush()
        // Watchdog remains armed until independently proved process termination.
    }

    @Synchronized private fun emit(kind: String, values: Map<String, Any?> = emptyMap()) {
        if (!installed) return
        val json = JSONObject().put("v", 1).put("nonce", nonce).put("seq", sequence.incrementAndGet())
            .put("kind", kind).put("elapsedMs", SystemClock.elapsedRealtime())
            .put("pid", Process.myPid()).put("uid", Process.myUid()).put("startTicks", birth)
        values.forEach { (key, value) -> json.put(key, value) }
        if (!queue.offer(json.toString())) fault = "Headless receipt queue exhausted"
    }

    private fun lose(message: String) {
        if (fault == null) {
            fault = message
            emit("ownership-lost", mapOf("reason" to message))
        }
    }

    private fun flush() {
        val through = sequence.get()
        while (deliveredSequence < through && SystemClock.elapsedRealtime() < deadline) Thread.sleep(1)
    }
}
