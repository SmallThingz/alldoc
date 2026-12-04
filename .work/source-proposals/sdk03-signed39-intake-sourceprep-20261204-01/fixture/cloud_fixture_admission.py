#!/usr/bin/env python3
"""Signed39 static artifact/source qualification. Package UIDs/digests are EXPECTED postinstall identities; device/install observation is absent."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile

APP = 'app.smallthingz.alldoc'
TESTS = 'app.smallthingz.alldoc.test'
UIQA = 'app.smallthingz.alldoc.uiqa'
MOUNTED_SELECTORS = ('app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#localStyleDisablesNativeHistoryInDayAndNight',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#firstAttachedReversedSelectionRetainsOrderedEndpointsThroughHistory',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#reversedSelectionRepairPublishesOnlyItsFinalOrderedEndpoints',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerPublicSelectionRequestsSupersedeAnInFlightReversedRequest',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#laterBoundarySelectionRequestsAndRawSpanWritesRemainLast',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#availabilityCallbacksWaitForSelectionRepairAndKeepNewerIntent',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#textBufferOwnerAndConnectionChangesCancelAnOlderSelectionRepair',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairDistinguishesLiveAdmissionReplayAndStaleOwnership',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerImeSelectionSupersedesAnInFlightProgrammaticRequest',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairLeavesAnUnrelatedNativePostStateAlone',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#compositionAndOuterBatchSettleOneActualDeltaWithFinalSelection',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#separatelyTypedSelectionReplacementRestoresWholePhraseAndSelection',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#hardwareKeySelectionReplacementKeepsOperationEntrySelection',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#bulkCompositionAndCaretBoundaryKeepReplacementSeparateFromLaterTyping',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#disabledAndRetiredConnectionsCannotStartAnotherReplacement',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#historyCallbackFailureCannotBlockAcceptedTextPublication',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#currentSdkTextOverloadsKeepTheSameAcceptedMutationObserver',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#accessibilityReplacementKeepsTheAcceptedBufferAndFreshInputUsable',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#admissionAndReconnectDrainOnlyTheirOldAcceptedBatches',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#recoverableBatchFailureRefusesPublicLifecycleAndBindingWithoutRetry',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#fatalBatchErrorsStillEscapeThePublicConnectionCallback',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#focusedMiddleLineRemainsWholeInOneLineViewportWithoutChangingDraftOrHistory',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#horizontalRevealKeepsNativeXWhileTheFittingLineRemainsWhole',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#oversizedAndIneligibleRevealsKeepNativeScrolling',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretRetainsArtworkAndLiveInputAcrossPaletteBinds',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#publicNativeTextFieldConstructorsKeepStockCaretPaletteBehavior',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretBlinkFollowsStockInCommittedWindowFrames',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeApi28MarkdownCaretReusesStockArtworkAndRetainsLiveInput',
 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#markdownCaretKeepsApi28ConstructionThemeInkAcrossPaletteBinds',
 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#selectionEdgeScrollPublishesAndSavesItsPlacedAnchor',
 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#blockedAndRetiredSelectionEdgesPreserveTheCurrentIntent',
 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#searchPublishedDuringSelectionYieldsOnlyToAnAdmittedEdge',
 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#lateSelectionQueryCannotOverwriteNewerNavigationOrMovement',
 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#enabledAlphaTransitionPaintsReadableLabelAndIconFromFirstFrameThroughRetarget',
 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#opaqueDisabledStatusKeepsReadableFirstPaintAfterInterruptedEnabledTransition',
 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#disabledAndIntentionalTranslucencyKeepTheirPaintAndOpaqueEndpointsStayExact',
 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#falsePublicationRestoresReturnAndHistoryBeforeRetry',
 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#throwingPublicationRestoresReturnAndHistoryBeforeRetry',
 'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest#normalCopiesAcrossScanAndRetainsHebrewEndThroughPinch')
PDF_MEMO_SELECTORS = MOUNTED_SELECTORS
PACKAGES = {'app.smallthingz.alldoc': (10906, 'd2249f3d95753b3d6615d8052a0a9f53b2bd0fd072be63dbc1b6ba17930d7186'), 'app.smallthingz.alldoc.test': (10907, 'a0283619c18d8045893b7b5663147f0bceb08c14fccbf4d6f4115876da2109d1'), 'app.smallthingz.alldoc.uiqa': (11617, '6f42a3aceb7a2225e2207369a4bf718c3bb320abd969eaa71516fc73c796d5a1')}
TESTS_SIGN_JOIN_SHA256 = 'a772cb89f28d4ad8645c695f1719f2376bf40090f561e9fdf1c6b7de0b3f25a5'
TESTS_DEX_METADATA_SHA256 = '794186ab9fa419ec76677d2d8285f8c862010d57314fadf65b4a15840d9bd062'
SOURCE_CHECKPOINT = '9aac9002bf694bea50b103fb5ba82dd96a100ca5'
SOURCE_TREE = '1c88daa8211abb911ee8309d5dae895e6d662cbe'
APP_CHECKPOINT = '9aac9002bf694bea50b103fb5ba82dd96a100ca5'
APP_TREE = '1c88daa8211abb911ee8309d5dae895e6d662cbe'
PUBLIC_UI_COMMIT = 'cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51'
PROJECTION_TREE = '072c2d17dedabdf44f87952604f58e0bd1265538'
CERTIFICATE_SHA256 = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
LOCAL_APKS = {'app.smallthingz.alldoc': {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/primary-r7-9aac-test39-signed-20261204-01/target-signed.apk', 'sha256': 'd2249f3d95753b3d6615d8052a0a9f53b2bd0fd072be63dbc1b6ba17930d7186', 'bytes': 34343160}, 'app.smallthingz.alldoc.test': {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/primary-r7-9aac-test39-signed-20261204-01/tests-signed.apk', 'sha256': 'a0283619c18d8045893b7b5663147f0bceb08c14fccbf4d6f4115876da2109d1', 'bytes': 2509755}}
AAPT = {'path': '/workspace/android-sdk/build-tools/37.0.0/aapt', 'bytes': 1784432, 'sha256': '8cdf40b93e34c5aab518175e9738959f8e104a8f039eda3311f3ef6fb13ae992'}
PROOF_FILES = {'metadata': {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/primary-r7-9aac-test39-sdk-20261204-03/UNSIGNED-METADATA.json', 'bytes': 4276025, 'sha256': '794186ab9fa419ec76677d2d8285f8c862010d57314fadf65b4a15840d9bd062'}, 'signedCarry': {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/sdk03-signed39-intake-sourceprep-20261204-01/carry-actual01/SIGNED-CARRY.json', 'bytes': 3399, 'sha256': 'a772cb89f28d4ad8645c695f1719f2376bf40090f561e9fdf1c6b7de0b3f25a5'}}
DECLARED_SCHEMA = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/sdk-metadata/METADATA-SCHEMA.json', 'bytes': 27978, 'sha256': 'c1920452ac27e047d5f4f4e4e0b0392ba89eb3cfde4fcce768fd6e0712ad05c6'}
SOURCE_PINS = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/SOURCE-PINS.json', 'bytes': 20142, 'sha256': '319b39710761b42b0929476d54e983da1360aa193bef58b782cda0d03d5b7991'}
SELECTOR_MANIFEST = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/SELECTORS.json', 'bytes': 10654, 'sha256': '572ffb7b2bed438f71db074a4cbf58c6e309023c5ac193f8f9b2d2e00381e1b1'}
CANONICAL_ASSOCIATION = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/sdk-metadata/pair-actual02-canonical-association-20261204/CANONICAL-ASSOCIATION.json', 'bytes': 3800, 'sha256': '104cf61ce84d3843d9797e1231ec40d35fece227cfe49aea2ef1cf4ed85631dd'}
CANONICAL_ASSOCIATION_HELPER = {'path': '/workspace/alldoc/.work/source-proposals/alldoc-button-contrast-focused3-test-consumer-20261204/combined39/source-corrections-20261204/sdk-metadata/pair-actual02-canonical-association-20261204/canonical_association.py', 'bytes': 6055, 'sha256': '43e29669e0fa75c0f0a83e5f2759b80c2c6bed75b2f683e866ccae026b42a6c2'}
SHARED_CARRIER_EVIDENCE = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/sdk02-shared-carrier-sourceprep-20261204-01/SHARED-CARRIER-EVIDENCE.json', 'bytes': 2051, 'sha256': '6056ee1101596abdc858be947674198c8d66879dad9fafdf5ea0900a8bf977a5'}
SHARED_CARRIER_HELPER = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/sdk02-shared-carrier-sourceprep-20261204-01/shared_carrier.py', 'bytes': 6917, 'sha256': '189c805919a264dd6d4b88f01e8c56a627e7edceaab632f18bfe74b2f1956be5'}
SHARED_CARRIER_PROOF_PATH = '/dev/shm/alldoc-control8a-build-c64cc5a/primary-r7-9aac-test39-sdk-20261204-03/SHARED-GENERATED-CARRIER.json'
EXPECTED_SOURCE = ('9aac9002bf694bea50b103fb5ba82dd96a100ca5', '1c88daa8211abb911ee8309d5dae895e6d662cbe')
EXPECTED_UI = ('cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51', '072c2d17dedabdf44f87952604f58e0bd1265538')
EXPECTED_CERTIFICATE_SHA256 = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
TEST_REGISTRATIONS = (('androidx.test.runner.AndroidJUnitRunner', 'app.smallthingz.alldoc'),
 ('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader', 'app.smallthingz.alldoc'),
 ('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX', 'app.smallthingz.alldoc.test'))
SERVICE_SHA256 = 'bab273e64e9d1ecac0daa7c6d2e689074176c5ed7ea0eaa4638c465e55a05722'
PACKAGE = APP
FIXTURE_ACTIVITY = APP + ".ReaderTestActivity"
MAIN_ACTIVITY = APP + ".MainActivity"
HELPER_ACTIVITY = "androidx.test.core.app.InstrumentationActivityInvoker$EmptyActivity"
INVOKER_SERVICE = "META-INF/services/androidx.test.internal.platform.app.ActivityInvoker"
INVOKER_CLASS = "androidx.test.core.app.OwnedReaderActivityInvoker"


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
        return checked(Path(pin["path"]).read_bytes(), pin)

    def record(pin):
        return strict_json(read(pin))

    require_bound_pair()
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
    require(metadata["schemaVersion"] == 1 and metadata["status"] == "PASS_UNSIGNED_R7_COMBINED39_METADATA"
            and metadata["scope"] == "R7_COMBINED39_SDK_METADATA" and metadata["errors"] == [],
            "Unsigned SDK39 metadata did not qualify")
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

    source = metadata["source"]
    pins = record(SOURCE_PINS)
    selectors = record(SELECTOR_MANIFEST)
    require((source["publicationCommit"], source["publicationTree"]) == EXPECTED_SOURCE
            and source["publicationEvidence"] == pins["publication"]["evidence"]
            and source["sourcePins"] == SOURCE_PINS and source["selectorManifest"] == SELECTOR_MANIFEST
            and source["canonicalRows"] == pins["requiredCanonicalPostimages"]
            and source["hostSources"] == pins["hostSources"]
            and source["byteEqualRanges"] == pins["byteEqualRanges"]
            and source["fixtureProjectionProvenance"] == pins["fixtureProjectionProvenance"],
            "Mixed canonical/private/host/projection source provenance differs")
    button = next(row for row in pins["selectedSources"]
                  if row["owner"] == "smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest")
    require(source["privateButton"] == {key: button[key] for key in ("path", "bytes", "sha256")},
            "Accepted private button source differs")
    require(metadata["inputs"].get(CANONICAL_ASSOCIATION["path"]) == CANONICAL_ASSOCIATION and
            metadata["sdk"]["helperSources"].get("canonicalAssociation") == CANONICAL_ASSOCIATION_HELPER,
            "Canonical association descriptor/helper pins differ")
    namespace = {"__name__": "fixture_canonical_association", "__file__": CANONICAL_ASSOCIATION_HELPER["path"]}
    exec(compile(read(CANONICAL_ASSOCIATION_HELPER), CANONICAL_ASSOCIATION_HELPER["path"], "exec"), namespace)
    canonical = namespace["resolve_history_canonical"](record(CANONICAL_ASSOCIATION), SOURCE_PINS, pins, read, require)
    for row in source["canonicalRows"] + [source["privateButton"]] + list(source["hostSources"].values()):
        read(canonical["current"] if row == canonical["historical"] else row)
    owners = {selector.split("#", 1)[0]: 0 for selector in MOUNTED_SELECTORS}
    for selector in MOUNTED_SELECTORS:
        owners[selector.split("#", 1)[0]] += 1
    selection = metadata["selection"]
    require(selection["selectedTotal"] == 39 and selection["appNamespace"] == 36
            and selection["uiComponent"] == 3 and selection["ownerCounts"] == owners
            and set(selection["ownerDefinitions"]) == set(owners)
            and selection["selectors"] == selectors["selectors"] == list(MOUNTED_SELECTORS),
            "Exact ordered39, namespaces or five owners differ")
    closure = metadata["closure"]
    require((closure["sourceFileCount"], closure["kotlinSourceCount"], closure["javaSourceCount"],
             closure["sourceBytes"]) == (20, 17, 3, 325041)
            and closure["generatedTestBuildConfig"]["bytes"] == 775,
            "Combined39 source closure or normal generated BuildConfig differs")
    read(closure["generatedTestBuildConfig"])
    require(set(closure["sourceAudits"]) == {"graph", "kotlin", "java", "argumentsAfter"},
            "Compiler closure audit set differs")
    for row in list(closure["sourceAudits"].values()) + list(metadata["inputs"].values()):
        read(row)

    ui = metadata["ui"]
    compiler = metadata["compiler"]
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
    for key in ("actualUiCompileJar", "actualUiModuleMetadata", "actualAppCompileJar", "actualUiOwnR", "actualAppOwnR", "actualAppRuntimeR"):
        read(output[key])
    require(metadata["inputs"].get(SHARED_CARRIER_EVIDENCE["path"]) == SHARED_CARRIER_EVIDENCE and
            metadata["sdk"]["helperSources"].get("sharedCarrier") == SHARED_CARRIER_HELPER,
            "Shared carrier evidence/helper pins differ")
    require(metadata["inputs"][SHARED_CARRIER_PROOF_PATH]["path"] == SHARED_CARRIER_PROOF_PATH, "Shared carrier record path differs")
    shared_record = record(metadata["inputs"][SHARED_CARRIER_PROOF_PATH])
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
