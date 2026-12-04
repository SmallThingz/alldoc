#!/usr/bin/env python3
"""SOURCE_ONLY_UNBOUND signed69 static admission. Declared schema is source only; no artifacts/install/device claim."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import zipfile

APP = 'app.smallthingz.alldoc'
TESTS = 'app.smallthingz.alldoc.test'
UIQA = 'app.smallthingz.alldoc.uiqa'
MOUNTED_SELECTORS = ('app.smallthingz.alldoc.ui.NativeWorksheetCopyUiTest#populatedLightLandscapePanSelectionCopiesExactTsv', 'app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest#ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#localStyleDisablesNativeHistoryInDayAndNight', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#firstAttachedReversedSelectionRetainsOrderedEndpointsThroughHistory', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#reversedSelectionRepairPublishesOnlyItsFinalOrderedEndpoints', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerPublicSelectionRequestsSupersedeAnInFlightReversedRequest', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#laterBoundarySelectionRequestsAndRawSpanWritesRemainLast', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#availabilityCallbacksWaitForSelectionRepairAndKeepNewerIntent', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#textBufferOwnerAndConnectionChangesCancelAnOlderSelectionRepair', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairDistinguishesLiveAdmissionReplayAndStaleOwnership', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerImeSelectionSupersedesAnInFlightProgrammaticRequest', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairLeavesAnUnrelatedNativePostStateAlone', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#compositionAndOuterBatchSettleOneActualDeltaWithFinalSelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#separatelyTypedSelectionReplacementRestoresWholePhraseAndSelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#hardwareKeySelectionReplacementKeepsOperationEntrySelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#bulkCompositionAndCaretBoundaryKeepReplacementSeparateFromLaterTyping', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#disabledAndRetiredConnectionsCannotStartAnotherReplacement', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#historyCallbackFailureCannotBlockAcceptedTextPublication', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#currentSdkTextOverloadsKeepTheSameAcceptedMutationObserver', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#accessibilityReplacementKeepsTheAcceptedBufferAndFreshInputUsable', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#admissionAndReconnectDrainOnlyTheirOldAcceptedBatches', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#recoverableBatchFailureRefusesPublicLifecycleAndBindingWithoutRetry', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#fatalBatchErrorsStillEscapeThePublicConnectionCallback', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#focusedMiddleLineRemainsWholeInOneLineViewportWithoutChangingDraftOrHistory', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#horizontalRevealKeepsNativeXWhileTheFittingLineRemainsWhole', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#oversizedAndIneligibleRevealsKeepNativeScrolling', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretRetainsArtworkAndLiveInputAcrossPaletteBinds', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#publicNativeTextFieldConstructorsKeepStockCaretPaletteBehavior', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretBlinkFollowsStockInCommittedWindowFrames', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeApi28MarkdownCaretReusesStockArtworkAndRetainsLiveInput', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#markdownCaretKeepsApi28ConstructionThemeInkAcrossPaletteBinds', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#selectionEdgeScrollPublishesAndSavesItsPlacedAnchor', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#blockedAndRetiredSelectionEdgesPreserveTheCurrentIntent', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#searchPublishedDuringSelectionYieldsOnlyToAnAdmittedEdge', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#lateSelectionQueryCannotOverwriteNewerNavigationOrMovement', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#enabledAlphaTransitionPaintsReadableLabelAndIconFromFirstFrameThroughRetarget', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#opaqueDisabledStatusKeepsReadableFirstPaintAfterInterruptedEnabledTransition', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#disabledAndIntentionalTranslucencyKeepTheirPaintAndOpaqueEndpointsStayExact', 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#falsePublicationRestoresReturnAndHistoryBeforeRetry', 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#throwingPublicationRestoresReturnAndHistoryBeforeRetry', 'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest#normalCopiesAcrossScanAndRetainsHebrewEndThroughPinch', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#intentDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#payloadFileFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#resultDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#mixedWidthColumnsStayAlignedAcrossParserBatchesAndTextSizes', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#oneScanMeasuresEveryLogicalLineIncludingTheLateAdditionalColumn', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#clippedFragmentAndRtlFractionUseTheirOwnNativeLayout', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#reusedProjectionChecksCancellationAtEntryAndRejectsInvalidGroupCells', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#cancellationStopsInsideMeasurementAndProjectionCellTraversal', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#sourceAnchorsSurviveCaptureAndRestoreAcrossTextSizes', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#rightToLeftSourceGlyphRemainsAnchoredWhenTableWidthChanges', 'app.smallthingz.alldoc.ui.NativeMarkdownTablePanLifecycleTest#panFollowsTableFragmentsThroughRecyclingAndZoom', 'app.smallthingz.alldoc.ui.NativeMarkdownTablePanLifecycleTest#newlyBoundSiblingRestoresThePannedGlyphAndCopiesProjectedCells', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#currentAndReboundTextSelectionUsesAppRolesWithoutReplacingStyledSource', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#textSelectionColorsSurviveDocumentPaperAndTextZoomChanges', 'smallthingz.ui.alldoc.AllDocSelectionHandlePainterTest#selectedRichTextDrawsOnceAndGrainStaysInsideItsNativeSelectionCoverage', 'smallthingz.ui.alldoc.AllDocSelectionHandlePainterTest#selectedTextPendingAndUnsupportedFramesKeepOneNativeDraw', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#scrolledRowGrainMatchesNativeSelectionCoverageAndDrawsRichContentOnce', 'app.smallthingz.alldoc.ui.PhysicalWorksheetGestureTest#populatedWorksheetReportsRequiredMissAndFirstCommittedCoverage', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#droppedFalseBitsRecoverWithoutChangingAnyNativePayload', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#mixedNeutralDigitsControlsAndUnresolvedGeometryKeepRawDirections', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#externalBidiControlsOrIncompleteMetadataPreventSelectedWordGuessing', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#unavailableOptionalMetadataKeepsNativeSelectionWithoutSwallowingCancellation', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#trustedTrueAndCancellationRemainAuthoritative', 'app.smallthingz.alldoc.pdf.PdfDocumentTest#hebrewStopKeepsNativePayloadAndRecordsRawDirection', 'app.smallthingz.alldoc.pdf.PdfDocumentTest#pointSelectionPreservesNativeSelectionAndRotatedBounds', 'app.smallthingz.alldoc.ui.FixtureTaskTeardownTest#closingAlreadyRetiringDebugFixtureAcceptsItsAbsentTask', 'app.smallthingz.alldoc.ui.MountedReaderRetryTest#malformedPdfRetryRecoversTheSameUriInTheMountedReader', 'app.smallthingz.alldoc.ui.NativeReaderTextViewTest#horizontalGutterRetainsForegroundGrainAcrossDocumentPaperInWindow')
PDF_MEMO_SELECTORS = MOUNTED_SELECTORS
PACKAGES = {'app.smallthingz.alldoc': (None, None), 'app.smallthingz.alldoc.test': (None, None), 'app.smallthingz.alldoc.uiqa': (None, None)}
TESTS_SIGN_JOIN_SHA256 = None
TESTS_DEX_METADATA_SHA256 = None
SOURCE_CHECKPOINT = None
SOURCE_TREE = None
APP_CHECKPOINT = None
APP_TREE = None
PUBLIC_UI_COMMIT = None
PROJECTION_TREE = None
CERTIFICATE_SHA256 = None
LOCAL_APKS = {'app.smallthingz.alldoc': {'path': None, 'bytes': None, 'sha256': None}, 'app.smallthingz.alldoc.test': {'path': None, 'bytes': None, 'sha256': None}}
AAPT = {'path': None, 'bytes': None, 'sha256': None}
PROOF_FILES = {'metadata': None, 'signedCarry': None}
DECLARED_SCHEMA = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-sdk69-sourceprep-20261204/METADATA-SCHEMA.json', 'bytes': 34281, 'sha256': '01da12e09beee1505ae2f0bed13f6a0700b769cdb182df7a6b4bd87b2cd2f20a'}
SOURCE_PINS = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-app-test-successor-20261204-attempt-02/test-consumer/TEST-SOURCE-PINS.json', 'bytes': 45305, 'sha256': '9e198cec310aeb6bead0b912cfc0f87fe8d0732557295bac065e25551d5127e5'}
SELECTOR_MANIFEST = None
CANONICAL_ASSOCIATION = None
CANONICAL_ASSOCIATION_HELPER = None
SHARED_CARRIER_EVIDENCE = None
SHARED_CARRIER_HELPER = None
SHARED_CARRIER_PROOF_PATH = None
EXPECTED_SOURCE = (None, None)
EXPECTED_UI = ('0c89035943edd2177c7bbef1669957468fec11bc', '0fe35364d787cd7c2fff03fed11d73f0821031b7')
EXPECTED_CERTIFICATE_SHA256 = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
TEST_REGISTRATIONS = (('androidx.test.runner.AndroidJUnitRunner', 'app.smallthingz.alldoc'),
 ('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader', 'app.smallthingz.alldoc'),
 ('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX', 'app.smallthingz.alldoc.test'))
SERVICE_SHA256 = None
PACKAGE = APP
FIXTURE_ACTIVITY = APP + ".ReaderTestActivity"
MAIN_ACTIVITY = APP + ".MainActivity"
HELPER_ACTIVITY = "androidx.test.core.app.InstrumentationActivityInvoker$EmptyActivity"
INVOKER_SERVICE = "META-INF/services/androidx.test.internal.platform.app.ActivityInvoker"
INVOKER_CLASS = "androidx.test.core.app.OwnedReaderActivityInvoker"

COMPILED_BINDINGS = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-app-test-successor-20261204-attempt-02/BINDINGS.json', 'bytes': 33604, 'sha256': 'ff2fc0991393c4dc5d47611326a1a04904bd329b99e400d139743fffcce1311b'}
COMPILED_RESULT = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-02/RESULT.json', 'bytes': 16692, 'sha256': '9b1d344f3a411f663b6dacbf6537216ffcec27e52d6474cf6d3b41fad2f0a59d'}
COMPILED_RELEASE = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-02/LOCK-RELEASED.json', 'bytes': 356, 'sha256': '6d89a7a36d94f5b77b1c23096d8f5cef30d1ced3e3355df32bb1c6a654321dec'}
SHARED_CARRIER_PROOF = None
SDK69_INSPECTOR_SOURCE = None
MATCHING_CLASS_CONTEXT = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/pdf-r4-test69-operator-20261204-02/MATCHING-CLASS-CONTEXT.json', 'bytes': 15792, 'sha256': '8fa39dab04dd1691ad6b135267106348d3a166bf0b6ca401d970398af8befb60'}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)

def strict_json(payload):
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError(f"Duplicate JSON member: {key}")
            result[key] = value
        return result

    def constant(value):
        raise ValueError(f"Non-finite JSON number: {value}")

    return json.loads(payload, object_pairs_hook=pairs, parse_constant=constant)

def require_bound_pair():
    for label, digest in (("installed APP", PACKAGES[APP][1]),
                          ("installed TEST", PACKAGES[TESTS][1]),
                          ("successful sign join", TESTS_SIGN_JOIN_SHA256),
                          ("exact selector DEX metadata", TESTS_DEX_METADATA_SHA256)):
        require(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest) is not None,
                "UNBOUND " + label + "; parent must seal the coherent APP/TEST and same-APK sign/DEX binding first")

def need(ok, message):
    require(ok, message)

def check_fixture_manifest(text):
    blocks = re.findall(r'(?ms)^      E: activity ([^\n]*\n.*?)(?=^      E: |^    E: |\Z)', text)
    selected = {}
    for block in blocks:
        names = re.findall(r'^        A: android:name\(0x01010003\)="([^"\n]+)"', block, re.M)
        need(len(names)==1, 'Activity name malformed')
        if names[0] in (PACKAGE+'.ReaderTestActivity',PACKAGE+'.MainActivity'): selected[names[0]]=block
    need(len(selected)==2, 'Main/Reader fixture components missing')
    reader=selected[PACKAGE+'.ReaderTestActivity'];main=selected[PACKAGE+'.MainActivity']
    affinity=re.findall(r'^        A: android:taskAffinity\(0x[0-9a-fA-F]+\)="([^"\n]+)"',reader,re.M)
    need(affinity==[PACKAGE+'.reader.fixture'],'Packaged dedicated fixture affinity differs')
    exported=re.findall(r'^        A: android:exported\(0x[0-9a-fA-F]+\)=(.*)$',reader,re.M)
    need(len(exported)==1 and re.fullmatch(r'\(type 0x12\)0x0\s*',exported[0]),'Fixture must remain nonexported')
    main_affinity=re.findall(r'^        A: android:taskAffinity\(0x[0-9a-fA-F]+\)="([^"\n]+)"',main,re.M)
    need(main_affinity in ([],[PACKAGE]),'Main affinity changed')
    return dict(component=PACKAGE+'.ReaderTestActivity',affinity=affinity[0],exported=False,mainAffinityDefaultOrPackage=True,runtimeIsolationQualified=False)

def file_sha256(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def bound_local_inputs():
    def checked(raw, pin):
        require(len(raw) == pin["bytes"] and hashlib.sha256(raw).hexdigest() == pin["sha256"],
                "Changed pinned bytes: " + pin["path"])
        return raw

    def read(pin):
        path = Path(pin['path'])
        with path.open('rb') as stream:
            before = os.fstat(stream.fileno()); raw = stream.read(pin['bytes'] + 1); after = os.fstat(stream.fileno())
        fields = ('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
        named = path.stat()
        require(all(getattr(before,k) == getattr(after,k) == getattr(named,k) for k in fields), 'Static input changed during read')
        return checked(raw, pin)

    def record(pin):
        return strict_json(read(pin))

    require_bound_pair()
    require(all(isinstance(row,dict) for row in (SELECTOR_MANIFEST,SHARED_CARRIER_EVIDENCE,SHARED_CARRIER_HELPER,SHARED_CARRIER_PROOF)),
            'UNBOUND actual69 SDK selector/carrier source pins')
    for uid, digest in PACKAGES.values():
        require(type(uid) is int and uid > 0 and isinstance(digest, str)
                and re.fullmatch(r"[0-9a-f]{64}", digest), "UNBOUND observed installed package")
    require((SOURCE_CHECKPOINT, SOURCE_TREE) == (APP_CHECKPOINT, APP_TREE) == EXPECTED_SOURCE
            and (PUBLIC_UI_COMMIT, PROJECTION_TREE) == EXPECTED_UI,
            "UNBOUND or different APP/TEST/UI source identity")
    require(all(isinstance(PROOF_FILES[key], dict) for key in ("metadata", "signedCarry")),
            "UNBOUND actual SDK metadata and signed payload carry")
    read(DECLARED_SCHEMA)  # Contract identity, not an SDK report or a new schema engine.
    metadata = record(PROOF_FILES["metadata"])
    carry = record(PROOF_FILES["signedCarry"])
    require(TESTS_DEX_METADATA_SHA256 == PROOF_FILES["metadata"]["sha256"]
            and TESTS_SIGN_JOIN_SHA256 == PROOF_FILES["signedCarry"]["sha256"],
            "Collector metadata/sign join differs")
    require(metadata["schemaVersion"] == 1 and metadata["status"] == "PASS_UNSIGNED_PDF_R4_MATCHING69_METADATA"
            and metadata["scope"] == "PDF_R4_MATCHING69_SDK_METADATA" and metadata["errors"] == [],
            "Unsigned matching69 metadata did not qualify")
    require(metadata["qualification"] == {"testsExecuted": False, "installedStateClaimed": False,
            "runtime": "PENDING", "compatibility": "PENDING", "api28PhysicalResults": None},
            "Unsigned metadata claims runtime/install credit")
    require(metadata["signing"] == {"state": "PENDING_ACTUAL_SIGNING",
            "expectedCertificateSha256": EXPECTED_CERTIFICATE_SHA256, "verifiedCertificateSha256": None,
            "signedRoles": None, "fullZipPayloadCarry": None}
            and metadata["artifacts"]["signedRoles"] is None,
            "Unsigned metadata claims observed signing credit")
    require(carry["schemaVersion"] == 1 and carry["status"] == "PASS_ACTUAL_SIGNED_ROLE_PAYLOAD_CARRY"
            and carry["unsignedMetadata"] == PROOF_FILES["metadata"] and carry["runtime"] == "PENDING"
            and set(carry["roles"]) == {"target", "tests"}
            and CERTIFICATE_SHA256 == EXPECTED_CERTIFICATE_SHA256,
            "Actual signed carry or verified certificate differs")
    for role, package in (("target", APP), ("tests", TESTS)):
        signed = carry["roles"][role]
        require(signed["unsigned"] == metadata["artifacts"]["unsignedRoles"][role]
                and signed["signed"] == LOCAL_APKS[package]
                and signed["signed"]["sha256"] == PACKAGES[package][1]
                and signed["certificateSha256"] == CERTIFICATE_SHA256
                and signed["fullZipPayloadEquality"] is True,
                "Signed/unsigned role, installed digest or payload carry differs")
        for key in ("unsigned", "signed", "signResult", "signTerminal", "signRelease"):
            read(signed[key])

    source = metadata['source']
    pins = record(SOURCE_PINS)
    compiled = record(COMPILED_BINDINGS)
    matching = record(COMPILED_RESULT)
    release = record(COMPILED_RELEASE)
    require(source['publicationCommit'] is None and source['publicationTree'] is None
            and source['publicationEvidence'] == 'MIXED_PINNED_SOURCE_CLOSURE_NOT_SINGLE_GIT_SNAPSHOT'
            and source['sourcePins'] == compiled['sourcePins'] == SOURCE_PINS
            and source['selectorManifest'] == SELECTOR_MANIFEST,
            'Mixed pinned69 source provenance differs; no old9aac Git retag')
    selectors = record(SELECTOR_MANIFEST)
    require(source['appSourceOverlay'] == compiled['appProduction']['sourceOverlay']
            and source['matchingClassResult'] == COMPILED_RESULT
            and source['matchingClassTerminal'] == matching['terminal']
            and source['matchingClassGuards'] == matching['guardsAfter']
            and source['matchingClassRelease'] == COMPILED_RELEASE,
            'Declared current matching69 class/source closure differs')
    terminal = record(source['matchingClassTerminal']); guard = record(source['matchingClassGuards'])
    require(matching['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME'
            and matching['exitCode'] == matching['gradleExitCode'] == terminal['exitCode'] == 0
            and guard['matches'] is True and release['released'] is True and release['result'] == COMPILED_RESULT
            and matching['originalMatchingCommandPassed'] is False and matching['appClassProductionRepeated'] is False,
            'Actual matching class success and failed originAPP facts differ')
    require(matching['selectedMethods'] == list(MOUNTED_SELECTORS) and matching['selectedMethodCount'] == 69
            and matching['sourceExpectedTestDeclarations'] == 139,
            'Selected69 versus source139 declarations differ (not a DEX count)')
    require(source['matchingClassContext'] == MATCHING_CLASS_CONTEXT
            and source['supportProjections'] == SOURCE_PINS,
            'Matching context and support projections must name the actual compiled69 records')
    context = record(MATCHING_CLASS_CONTEXT)
    require(context['schema'] == 1 and context['status'] == 'ACTUAL_MATCHING_PDFR4_APP_TEST69_CLASSDATA_NOT_APK_NOT_RUNTIME'
            and context['bindings'] == COMPILED_BINDINGS and context['sourcePins'] == SOURCE_PINS
            and context['rootResult'] == COMPILED_RESULT and context['rootTerminal'] == matching['terminal']
            and context['rootGuardsAfter'] == matching['guardsAfter'] and context['rootRelease'] == COMPILED_RELEASE
            and all(context[key] is None for key in ('APK','JUnit','SDK','device','runtime','signing')),
            'Actual matching context source/closed class-only result differs')
    require(context['APP']['originalProvisionalProof'] == matching['provisionalAppClassData']
            and context['APP']['partialDescriptor'] == matching['completedAppOrigin']
            and context['APP']['wholeOriginalCommandPassed'] is False
            and context['APP']['normalAppProductionRepeated'] is False
            and context['APP']['sameCompletedAppClassDataBeforeAfter'] is True
            and context['APP']['qaProfile'] == {'debug': True, 'readerTiming': True, 'variant': 'debug'}
            and context['TEST']['observedConsumerBindings'] == matching['observedConsumerBindings']
            and context['TEST']['classInventory'] == matching['testClassInventory']
            and (context['TEST']['selectedMethods'], context['TEST']['selectedAPP'], context['TEST']['selectedUI'],
                 context['TEST']['selectedOwners'], context['TEST']['sourceFiles'], context['TEST']['sourceDeclaredTestAnnotations'])
                == (69,64,5,18,42,139)
            and context['TEST']['selectedMethodsExecuted'] is False,
            'Actual APP failed-origin/QA and successful TEST69 class context differs')
    overlay = record(source['appSourceOverlay'])
    require(len(overlay['selectedSources']) == overlay['kotlinSourceCount'] == 246,
            'Actual APP246 source overlay differs')
    require(context['APP']['sourceIdentity'] == overlay['sourceIdentity']
            and context['UI']['role'] == 'IMMUTABLE_UI_ONLY_NO_OLD_APP_AUTHORITY'
            and context['UI']['tree'] == EXPECTED_UI[1], 'APP overlay/UI-only context identity differs')
    allowed = pins['kotlinSources'] + pins['javaSources'] + overlay['selectedSources']
    button = next(row for row in pins['kotlinSources'] if Path(row['path']).name == 'NativeMaterialButtonContrastIntegrationTest.kt')
    require(source['privateButton'] == {k:button[k] for k in ('path','bytes','sha256')}, 'Private button source differs')
    for row in source['canonicalRows'] + [source['privateButton']] + list(source['hostSources'].values()):
        read(row)
    for row in allowed:
        read(row)
    for projection in pins['attempt02SupportProjections']:
        require(projection['bodyByteEqual'] is True and projection['forwardReconstructionByteEqual'] is True,
                'Actual support projection source flags differ')
        original = read(projection['donor']); projected = read(projection['projection'])
        a,z = projection['byteRangeHalfOpen']; body = original[a:z]
        require(len(body) == projection['bodyBytes'] and hashlib.sha256(body).hexdigest() == projection['bodySha256']
                and projected.count(body) == 1, 'Exact original support body no longer joins its compiled projection')
    owners = {selector.split("#", 1)[0]: 0 for selector in MOUNTED_SELECTORS}
    for selector in MOUNTED_SELECTORS:
        owners[selector.split("#", 1)[0]] += 1
    selection = metadata["selection"]
    require(selection["selectedTotal"] == 69 and selection["appNamespace"] == 64
            and selection["uiComponent"] == 5 and selection["ownerCounts"] == owners
            and set(selection["ownerDefinitions"]) == set(owners)
            and selection["selectors"] == selectors["selectors"] == list(MOUNTED_SELECTORS),
            "Exact ordered69, namespaces or eighteen owners differ")
    closure = metadata["closure"]
    require((closure["sourceFileCount"], closure["kotlinSourceCount"], closure["javaSourceCount"],
             closure["sourceBytes"]) == (42, 39, 3, 1018308)
            and closure['sourceTestDeclarations'] == 139
            and closure["generatedTestBuildConfig"]["bytes"] > 0,
            "Matching69 source42/139 declarations or normal generated BuildConfig differs")
    read(closure["generatedTestBuildConfig"])
    observed = record(matching['observedConsumerBindings'])
    require(closure['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'],
            'Actual generated TEST BuildConfig does not join successful observed bindings')
    require(set(closure["sourceAudits"]) == {"graph", "kotlin", "java", "argumentsAfter"},
            "Compiler closure audit set differs")
    require(closure['sourceAudits'] == {key:context['TEST']['compilerAudits'][key] for key in closure['sourceAudits']},
            'SDK source audits do not join actual successful TEST compiler context')
    for row in list(closure["sourceAudits"].values()) + list(metadata["inputs"].values()):
        read(row)

    ui = metadata["ui"]
    compiler = metadata["compiler"]
    require(compiler['matchingClassCommandPassed'] is True and compiler['originAppProducerWholeCommandPassed'] is False
            and compiler['matchingClassContext'] == source['matchingClassContext']
            and compiler['originAppProducerProof'] == matching['provisionalAppClassData']
            and compiler['partialAppDescriptor'] == matching['completedAppOrigin'],
            'Current matching69/failed original APP typed compiler provenance differs')
    read(compiler['originAppProducerProof']); read(compiler['partialAppDescriptor'])
    require((ui["publicUiCommit"], ui["projectionTree"]) == EXPECTED_UI
            and ui["argumentEvidenceKind"] == "RECONSTRUCTED_ALL_KGP_CONTRIBUTORS"
            and compiler["actualInvocationObserved"] is False
            and ui["uiFriendRoot"] == ui["classpathRoot"] and ui["normalAppFriends"],
            "Fresh UI module/friend union or reconstructed argument qualification differs")
    for row in (ui["sourceEvidence"] + ui["argumentEvidence"] + compiler["testArgumentEvidence"]
                + [ui["compilerInputs"], ui["compilerOutputs"], compiler["appInputs"],
                   compiler["appOutputs"], compiler["appCompileJar"]]):
        read(row)
    output = compiler["outputByteProof"]
    require(set(output) == {"actualUiCompileJar", "actualUiModuleMetadata", "actualAppCompileJar",
            "actualUiOwnR", "actualAppOwnR", "actualAppRuntimeR", "uiDestination", "appDestination"}
            and output["actualAppCompileJar"] == compiler["appCompileJar"],
            "Actual output-byte proof roles differ")
    require(output['actualAppCompileJar'] == context['APP']['actualCompileJar']
            and output['actualAppOwnR'] == context['APP']['actualOwnR']
            and output['actualAppRuntimeR'] == context['APP']['actualRuntimeR']
            and output['actualUiCompileJar'] == context['UI']['compileJar']
            and output['actualUiModuleMetadata'] == context['UI']['module']
            and output['actualUiOwnR'] == context['UI']['ownR']
            and output['appDestination']['path'] == context['APP']['kotlinDestination']
            and output['uiDestination']['path'] == context['UI']['kotlinDestination'],
            'Eight output roles do not join actual APP/UI class context')
    for key in ("actualUiCompileJar", "actualUiModuleMetadata", "actualAppCompileJar", "actualUiOwnR", "actualAppOwnR", "actualAppRuntimeR"):
        read(output[key])
    require(metadata["inputs"].get(SHARED_CARRIER_EVIDENCE["path"]) == SHARED_CARRIER_EVIDENCE and
            metadata["sdk"]["helperSources"].get("sharedCarrier") == SHARED_CARRIER_HELPER,
            "Shared carrier evidence/helper pins differ")
    require(isinstance(SHARED_CARRIER_PROOF,dict) and metadata['inputs'].get(SHARED_CARRIER_PROOF['path']) == SHARED_CARRIER_PROOF,
            'UNBOUND actual69 shared-carrier record; never reuse old196d/4808 exception')
    shared_record = record(SHARED_CARRIER_PROOF)
    require(shared_record["unsignedRoles"] == metadata["artifacts"]["unsignedRoles"], "Shared carrier record and metadata unsigned roles differ")
    roots = [ui["classpathRoot"]] + ui["normalAppFriends"] + [output["uiDestination"], output["appDestination"]] + shared_record["ownedRRoots"]
    for root in roots:
        require(root["kind"] in ("jar", "directory") and root["files"], "Missing actual compiler root inventory")
        names = [entry["name"] for entry in root["files"]]
        require(len(names) == len(set(names)) and all(not Path(name).is_absolute()
                and ".." not in Path(name).parts for name in names), "Invalid compiler root entry")
        if root["kind"] == "jar":
            require(root["artifact"]["path"] == root["path"], "Jar root identity differs")
            read(root["artifact"])
            with zipfile.ZipFile(root["path"]) as jar:
                for entry in root["files"]:
                    require(jar.namelist().count(entry["name"]) == 1, "Missing/duplicate compiler jar entry")
                    raw = jar.read(entry["name"])
                    require(len(raw) == entry["bytes"] and hashlib.sha256(raw).hexdigest() == entry["sha256"],
                            "Changed compiler jar entry")
        else:
            require(root["artifact"] is None, "Directory root has an ambiguous artifact")
            for entry in root["files"]:
                read({"path": str(Path(root["path"]) / entry["name"]),
                      "bytes": entry["bytes"], "sha256": entry["sha256"]})
    module = ui["moduleMetadata"]
    require(module in ui["classpathRoot"]["files"] and module["name"].endswith(".kotlin_module")
            and (module["bytes"], module["sha256"]) ==
                (output["actualUiModuleMetadata"]["bytes"], output["actualUiModuleMetadata"]["sha256"])
            and (ui["classpathRoot"]["artifact"] == output["actualUiCompileJar"]
                 or ui["classpathRoot"] == output["uiDestination"]),
            "Fresh UI artifact/module bytes do not join its classpath/friend root")

    exclusion = metadata["productionExclusion"]
    app_types = set(metadata["app"]["definedTypes"])
    test_types = set(metadata["tests"]["definedTypes"])
    ui_types = set(exclusion["uiProductionTypes"])
    shared_namespace = {"__name__": "fixture_shared_carrier", "__file__": SHARED_CARRIER_HELPER["path"]}
    exec(compile(read(SHARED_CARRIER_HELPER), SHARED_CARRIER_HELPER["path"], "exec"), shared_namespace)
    shared_types = shared_namespace["qualify_common_carrier"](record(SHARED_CARRIER_EVIDENCE), shared_record,
        app_types, test_types, {"target": metadata["app"]["dexInventory"]["files"],
        "tests": metadata["tests"]["dexInventory"]["files"]}, owners, read, require)
    require(set(exclusion["appProductionTypes"]) == app_types
            and exclusion["appProductionTypeCount"] == len(app_types)
            and exclusion["uiProductionTypeCount"] == len(ui_types)
            and set(exclusion["testDefinedTypes"]) == test_types
            and not ((test_types & app_types) - shared_types) and not (test_types & ui_types) and not (set(owners) & app_types)
            and exclusion["testShadowedProductionTypes"] == [] and exclusion["appContainsSelectedTestOwners"] == [],
            "TEST shadows APP/UI production or APP contains a selected test owner")
    read(exclusion["agpProductionExclusionProof"])
    require(metadata["native"]["testsHaveNoNativePayload"] is True
            and len(metadata["native"]["appNative4"]) == 4
            and all(row["elf16KiB"] is True for row in metadata["native"]["appNative4"]),
            "Actual APP native4 or TEST native absence did not qualify")
    require(metadata["sdk"]["aapt"] == AAPT, "Qualified manifest reader differs")
    read(AAPT)
    for row in metadata["sdk"]["helperSources"].values():
        read(row)
    commands = metadata["sdk"]["commands"]
    require(len(commands) >= 4 and all(row["exitCode"] == 0 for row in commands),
            "SDK manifest/badging commands did not qualify")
    texts = {}
    proofs = {}
    require(set(metadata["qualifiedManifests"]) == {APP, TESTS}, "Qualified manifest package set differs")
    for role, package, label in (("target", APP, "app"), ("tests", TESTS, "tests")):
        qualified = metadata["qualifiedManifests"][package]
        inspected = metadata[label]
        require(inspected["packageId"] == package and inspected["minSdkVersion"] == 28
                and inspected["targetSdkVersion"] == 37 and inspected["badging"]
                and qualified["artifact"] == metadata["artifacts"]["unsignedRoles"][role]
                and qualified["tool"] == AAPT and qualified["exitCode"] == 0
                and {"argv": qualified["command"], "exitCode": 0} in commands
                and qualified["command"][0] == AAPT["path"]
                and qualified["artifact"]["path"] in qualified["command"]
                and "AndroidManifest.xml" in qualified["command"]
                and qualified["text"] == inspected["manifestXml"],
                "Qualified manifest unsigned artifact/tool/command/text differs")
        require(checked(qualified["text"].encode("utf-8"), qualified["pin"]) == read(qualified["pin"]),
                "Qualified manifest UTF-8 file differs")
        texts[package] = qualified["text"]
        proofs[package] = qualified["pin"]
        inventory = inspected["dexInventory"]
        dex = {row["name"]: row for row in inventory["files"]}
        require(inventory["count"] == len(dex) == len(inventory["files"]) > 0,
                "Dynamic DEX inventory count differs")
        with zipfile.ZipFile(LOCAL_APKS[package]["path"]) as apk:
            names = apk.namelist()
            entries = [name for name in names if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name)]
            require(len(entries) == len(dex) and set(entries) == set(dex)
                    and names.count("AndroidManifest.xml") == 1, "Signed manifest/DEX entries differ")
            for name, row in dex.items():
                raw = apk.read(name)
                require(len(raw) == row["bytes"] and hashlib.sha256(raw).hexdigest() == row["sha256"],
                        "Signed DEX payload differs")
            if package == APP:
                native = {row["name"]: row for row in metadata["native"]["appNative4"]}
                entries = [name for name in names if name.startswith("lib/") and not name.endswith("/")]
                require(len(native) == len(entries) == 4 and set(entries) == set(native),
                        "Actual signed APP native4 inventory differs")
                for name, row in native.items():
                    raw = apk.read(name)
                    require(len(raw) == row["bytes"] and hashlib.sha256(raw).hexdigest() == row["sha256"],
                            "Actual signed APP native payload differs")
            if package == TESTS:
                require(not any(name.startswith("lib/") and not name.endswith("/") for name in names)
                        and names.count(INVOKER_SERVICE) == 1, "TEST native payload or invoker entry differs")
                service = apk.read(INVOKER_SERVICE)
                require(hashlib.sha256(service).hexdigest() == SERVICE_SHA256
                        and service.decode("utf-8", "strict") == metadata["tests"]["activityInvokerService"]
                        and service.decode("utf-8", "strict").strip() == INVOKER_CLASS,
                        "Actual signed invoker service differs")
    require(tuple(tuple(pair) for pair in metadata["tests"]["instrumentation"]) == TEST_REGISTRATIONS,
            "Qualified TEST registrations differ")
    blocks = re.findall(r"(?ms)^    E: instrumentation(?: [^\n]*)?\n(.*?)(?=^    E: |\Z)", texts[TESTS])
    attrs = [manifest_attributes(block, 6) for block in blocks]
    require(tuple((manifest_string(row["name"]), manifest_string(row["targetPackage"])) for row in attrs)
            == TEST_REGISTRATIONS, "Signed TEST registrations differ")
    return {"sourceCheckpoint": SOURCE_CHECKPOINT, "sourceTree": SOURCE_TREE,
            "apks": LOCAL_APKS, "proofs": PROOF_FILES, "aapt": AAPT,
            "declaredSchema": DECLARED_SCHEMA, "manifestTexts": texts, "manifestProofs": proofs}



def manifest_attributes(block, indent):
    values = {}
    for key, value in re.findall(r"^" + " " * indent + r"A: android:([A-Za-z0-9_]+)\(0x[0-9a-fA-F]+\)=(.*)$", block, re.M):
        require(key not in values, "Duplicate manifest attribute " + key)
        values[key] = value.strip()
    return values

def manifest_string(value):
    match = re.fullmatch(r'"([^"\r\n]*)"(?: \(Raw: "[^"\r\n]*"\))?', value)
    require(match is not None, "Unresolved/invalid manifest string")
    return match[1]

def manifest_boolean(attrs, key, default=None):
    if key not in attrs:
        require(default is not None, "Missing manifest boolean " + key)
        return default
    match = re.fullmatch(r"\(type 0x12\)0x(0|1|ffffffff)", attrs[key])
    require(match is not None, "Unresolved/invalid manifest boolean " + key)
    return int(match[1], 16) != 0

def manifest_zero(attrs, key):
    if key in attrs:
        require(re.fullmatch(r"\(type 0x1[01]\)0x0", attrs[key]) is not None,
                "Nondefault or unresolved activity " + key)

def activity_attributes(manifest, component):
    blocks = re.findall(r"(?ms)^      E: activity ([^\n]*\n.*?)(?=^      E: |^    E: |\Z)", manifest)
    rows = []
    for block in blocks:
        attrs = manifest_attributes(block, 8)
        if "name" in attrs and manifest_string(attrs["name"]) == component:
            rows.append(attrs)
    require(len(rows) == 1, "Exact activity missing/ambiguous: " + component)
    return rows[0]

def application_attributes(manifest, package):
    require(re.findall(r'^    A: package="([^"\n]+)"', manifest, re.M) == [package], "Manifest package differs")
    blocks = re.findall(r"(?ms)^    E: application ([^\n]*\n.*?)(?=^    E: |\Z)", manifest)
    require(len(blocks) == 1 and not re.search(r"^      E: activity-alias ", manifest, re.M),
            "Application missing/ambiguous or unexpected activity alias")
    attrs = manifest_attributes(blocks[0], 6)
    require(manifest_boolean(attrs, "enabled", True) and not manifest_boolean(attrs, "allowTaskReparenting", False),
            "Disabled or reparenting application")
    if "taskAffinity" in attrs:
        require(manifest_string(attrs["taskAffinity"]) == package, "Unexpected application affinity")
    return attrs

def qualify_activity_manifests(target, tests):
    retained = check_fixture_manifest(target)
    app = application_attributes(target, APP)
    application_attributes(tests, TESTS)
    require(manifest_boolean(app, "debuggable"), "Target is not the installed debug fixture application")
    reader = activity_attributes(target, FIXTURE_ACTIVITY)
    main = activity_attributes(target, MAIN_ACTIVITY)
    helper = activity_attributes(tests, HELPER_ACTIVITY)
    for attrs in (reader, main, helper):
        require(manifest_boolean(attrs, "enabled", True) and "targetActivity" not in attrs,
                "Disabled activity or alias target")
    require(not manifest_boolean(reader, "allowTaskReparenting", False), "Fixture can reparent")
    manifest_zero(reader, "launchMode")
    manifest_zero(reader, "documentLaunchMode")
    require(manifest_boolean(helper, "autoRemoveFromRecents"), "AndroidX helper must auto-remove from Recents")
    helper_affinity = manifest_string(helper["taskAffinity"]) if "taskAffinity" in helper else TESTS
    require(helper_affinity != APP + ".reader.fixture", "AndroidX helper shares fixture affinity")
    return {"retainedPredicate": retained, "fixtureStandardNonDocument": True,
            "fixtureEnabledNoReparentNoAlias": True, "helperAutoRemove": True,
            "helperAffinity": helper_affinity, "targetDebuggable": True}

def local_fixture_admission(root, record):
    pins = bound_local_inputs()
    manifests = pins["manifestTexts"]
    for package, label in ((APP, "fixture-target-manifest"), (TESTS, "fixture-tests-manifest")):
        with (root / (label + ".stdout")).open("xb") as output:
            output.write(manifests[package].encode("utf-8"))
    record["carriedManifestEvidence"] = pins["manifestProofs"]
    policy = qualify_activity_manifests(manifests[APP], manifests[TESTS])
    with zipfile.ZipFile(LOCAL_APKS[TESTS]["path"]) as apk:
        entries = [info for info in apk.infolist() if info.filename == INVOKER_SERVICE]
        require(len(entries) == 1 and 0 < entries[0].file_size <= 4096, "Invoker service missing/duplicate/oversized")
        service = apk.read(entries[0])
        require(service.decode("utf-8", "strict").strip() == INVOKER_CLASS, "Wrong or multiple ActivityInvoker service")
    require(bound_local_inputs() == pins, "Local fixture proof inputs changed during admission")
    (root / "fixture-invoker-service.txt").write_bytes(service)
    return {"inputs": pins, "manifestPolicy": policy, "service": INVOKER_CLASS,
            "serviceSha256": hashlib.sha256(service).hexdigest()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path, help="Fresh Cloud-only static evidence directory")
    args = parser.parse_args()
    require(args.out.is_absolute(), "Use an absolute Cloud evidence directory")
    args.out.mkdir(mode=0o700)  # Exclusive; never overwrite an earlier inspection.
    record = {"status": "FAIL", "commands": [], "deviceExecution": False, "testsExecuted": False}
    try:
        require_bound_pair()
        result = local_fixture_admission(args.out, record)
        receipt = {
            "schema": 1, "kind": "ALLDOC_READER_FIXTURE_STATIC_ADMISSION",
            "status": "PASS_STATIC_FIXTURE_ADMISSION",
            "sourceCheckpoint": SOURCE_CHECKPOINT, "sourceTree": SOURCE_TREE,
            "packages": {package: {"uid": PACKAGES[package][0], "sha256": PACKAGES[package][1]}
                         for package in (APP, TESTS)},
            "signJoinSha256": TESTS_SIGN_JOIN_SHA256,
            "selectorMetadataSha256": TESTS_DEX_METADATA_SHA256,
            "selectors": list(MOUNTED_SELECTORS),
            "manifestPolicy": result["manifestPolicy"],
            "manifests": {package: file_sha256(args.out / (label + ".stdout")) for package, label in
                          ((APP, "fixture-target-manifest"), (TESTS, "fixture-tests-manifest"))},
            "service": {"entry": INVOKER_SERVICE, "provider": INVOKER_CLASS, "sha256": result["serviceSha256"]},
            "sdkToolSha256": AAPT["sha256"], "producerSha256": file_sha256(__file__),
            "deviceExecution": False, "testsExecuted": False,
        }
        raw = (json.dumps(receipt, indent=2) + "\n").encode()
        require(len(raw) <= 65536 and b"/workspace/" not in raw and b"/dev/shm/" not in raw,
                "Portable receipt must not carry Cloud paths or large payloads")
        path = args.out / "FIXTURE-ADMISSION.json"
        with path.open("xb") as stream:
            stream.write(raw)
        record.update(status="PASS_STATIC_FIXTURE_ADMISSION", receipt=path.name,
                      receiptSha256=hashlib.sha256(raw).hexdigest(), receiptBytes=len(raw))
    except Exception as error:
        record["error"] = str(error)
    finally:
        (args.out / "INSPECTION.json").write_text(json.dumps(record, indent=2) + "\n")
        (args.out / "SHA256SUMS").write_text("".join(file_sha256(path) + "  " + path.name + "\n"
            for path in sorted(args.out.iterdir()) if path.is_file() and path.name != "SHA256SUMS"))
    print(json.dumps(record))
    return 0 if record["status"] == "PASS_STATIC_FIXTURE_ADMISSION" else 1


if __name__ == "__main__":
    raise SystemExit(main())
