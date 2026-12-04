#!/usr/bin/env python3
"""SOURCE_PREP_NOT_RUNTIME_BOUND. Published diagnostics ordinary fixture intake."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile

APP = 'app.smallthingz.alldoc'
TESTS = 'app.smallthingz.alldoc.test'
UIQA = 'app.smallthingz.alldoc.uiqa'
MOUNTED_SELECTORS = ('app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#queriedFixedBoundariesSurviveAnEmptyPageAndRegrabInBothDirections',
 'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#queriedMiddleMissRequiresCompleteBlankMetadataFromTheCurrentOwner',
 'app.smallthingz.alldoc.ui.PageTextSelectionTest#doubleTapZoomRetainsSelectionUntilASeparateConfirmedSingleTap',
 'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#queriedWordDragKeepsTheHeldWordAcrossTouchingLineBands',
 'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#queriedHandleDragKeepsItsGrabOffsetAndFixedEndpointAtPageEdge',
 'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#crossPageCopyPreservesContinuousSourceAndSeparatesIndependentPages',
 'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest#completeCacheHitAvoidsQueryAndNoQueryReadersKeepMeasuredHits',
 'app.smallthingz.alldoc.ui.PageTextSelectionTest#rootZoomActionsWorkAtMidzoomAndRejectInactiveOrRetiredOwnership',
 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#falsePublicationRestoresReturnAndHistoryBeforeRetry',
 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#throwingPublicationRestoresReturnAndHistoryBeforeRetry',
 'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest#normalCopiesAcrossScanAndRetainsHebrewEndThroughPinch')
PDF_MEMO_SELECTORS = MOUNTED_SELECTORS
PACKAGES = {'app.smallthingz.alldoc': (10906, '4a7629a5933cdb771de644b17197673c0dc023f526af48f4c20dc143397d1599'),
 'app.smallthingz.alldoc.test': (10907, 'f109c09bf924164f47f9d7cf0b431eae2977d730c78b12f9981358621f364cac'),
 'app.smallthingz.alldoc.uiqa': (11617, '6f42a3aceb7a2225e2207369a4bf718c3bb320abd969eaa71516fc73c796d5a1')}
TESTS_SIGN_JOIN_SHA256 = '5f1e4672cd3eb52f70ee3d70df11a8a50e6228f1a6c7aac9c5f0f6b7c74944aa'
TESTS_DEX_METADATA_SHA256 = 'b7261f89ac596768986fbca0a98b45c66fb9b627fb382feb1fe7928c58db6410'
SOURCE_CHECKPOINT = 'ed8e56dad9487e65b08fb040fa7b51fd7ea72eca'
SOURCE_TREE = '6a46f678385dd067569d83674df63b6d21a7652b'
APP_CHECKPOINT = 'f8e924662a50a14834f31ce77b688e803d82f128'
APP_TREE = '998aef17932a68ee4a261eac04c20bd40edf8ad6'
PUBLIC_UI_COMMIT = '88484a3e5e65c53e693f870ac7452d5ff2d2831c'
PROJECTION_TREE = '0ec232da4a34e6a359d91ee00463ce04a1cef7db'
CERTIFICATE_SHA256 = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
REPO = '/workspace/alldoc'
LOCAL_APKS = {'app.smallthingz.alldoc': {'path': '/workspace/alldoc/.work/qualification/selection-f8-app-signed-retained-01/target-signed.apk',
                            'bytes': 34339064,
                            'sha256': '4a7629a5933cdb771de644b17197673c0dc023f526af48f4c20dc143397d1599'},
 'app.smallthingz.alldoc.test': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/tests-signed.apk',
                                 'bytes': 2452353,
                                 'sha256': 'f109c09bf924164f47f9d7cf0b431eae2977d730c78b12f9981358621f364cac'}}
AAPT = {'path': '/workspace/android-sdk/build-tools/37.0.0/aapt',
 'sha256': '8cdf40b93e34c5aab518175e9738959f8e104a8f039eda3311f3ef6fb13ae992'}
PROOF_FILES = {'artifactHandoff': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/GIBBS-HANDOFF.md',
                     'bytes': 1823,
                     'sha256': '0bca2e57b1e8f5b457a541032b69a613a8837e2727e2c9f761bf3a924869aa37'},
 'durablePair': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/ARTIFACT-MANIFEST.json',
                 'bytes': 19506,
                 'sha256': '8b51b65ea3e196357a899cdf99cb5ac6d795dbe34ea2709c0b760e4f466677f9'},
 'signJoin': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/GIBBS-INSTALL-BINDING.json',
              'bytes': 12743,
              'sha256': '5f1e4672cd3eb52f70ee3d70df11a8a50e6228f1a6c7aac9c5f0f6b7c74944aa'},
 'metadata': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/sdk-sign/UNSIGNED-TEST-METADATA.json',
              'bytes': 48361,
              'sha256': 'b7261f89ac596768986fbca0a98b45c66fb9b627fb382feb1fe7928c58db6410'},
 'feynman': {'path': '/workspace/alldoc/.work/source-proposals/selection-return-pdf-focused11-doubletap-successor-20261203/COUNCIL-REVIEW.md',
             'bytes': 6369,
             'sha256': '3e74ee016005d6934c9cc223b8c9ed681ee089caf9e33200e56b8ce3dd8a55bb'},
 'maxwell': {'path': '/workspace/alldoc/.work/source-reviews/focused11-doubletap-source-20261203/COUNCIL-PDF-R2-JOIN-ACCEPT-MAXWELL.json',
             'bytes': 8614,
             'sha256': '40b689a0c6334d9e8adb1b1085b0d3a5c03650db2b67e11ef1e7d1e887ef906c'},
 'selectorManifest': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/source/SELECTORS.json',
                      'bytes': 20513,
                      'sha256': '4a3d903e549f534211392fec3fdc516a763c922fe517949991b83fe316728e4c'},
 'sourcePieceProof': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/source/SOURCE-PIECE-PROOF.json',
                      'bytes': 33245,
                      'sha256': '6d973dbaa322b19782b48d1bd4fd0b6920c24f0ddd1cc4088914affd9b8a23ee'},
 'graphSourceAudit': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/assembly/FOCUSED-SOURCES.json',
                      'bytes': 23348,
                      'sha256': 'e3dea862534ae576c765448e98ad8cfd4579122a492958b35404ae14b55419a9'},
 'kotlinCompilerAudit': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/assembly/FOCUSED-KOTLIN-SOURCES.json',
                         'bytes': 22257,
                         'sha256': '36b08d950ab4079c7e2dff9ca11665d037df9cc5202c0ec5861f9f675b01d7bd'},
 'javaCompilerAudit': {'path': '/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/proofs/assembly/FOCUSED-JAVA-SOURCES.json',
                       'bytes': 22257,
                       'sha256': '36b08d950ab4079c7e2dff9ca11665d037df9cc5202c0ec5861f9f675b01d7bd'},
 'appSignPair': {'path': '/workspace/alldoc/.work/qualification/selection-f8-app-signed-retained-01/proofs/pair.json',
                 'bytes': 592,
                 'sha256': '17345a515a160469c99fe43e53ed0326803472851f87f702fb112751537a766e'},
 'appManifestText': {'path': '/workspace/alldoc/.work/qualification/f8-final11-fixture-static-actual01/fixture-target-manifest.stdout',
                     'bytes': 27822,
                     'sha256': 'de35b9ce2c8f2b5a2c17d2d3e0b3e830d15e80f65b2c84b6eab797a227fbe82e'},
 'appManifestInspection': {'path': '/workspace/alldoc/.work/qualification/f8-final11-fixture-static-actual01/INSPECTION.json',
                           'bytes': 1229,
                           'sha256': 'cd6f95cafa0587b09cc3e47bbcf900cddad546e29321f9260928f6a49066d027'},
 'appFixtureReceipt': {'path': '/workspace/alldoc/.work/qualification/f8-final11-fixture-static-actual01/FIXTURE-ADMISSION.json',
                       'bytes': 3318,
                       'sha256': 'fa1f4d45a70501264b20dc2db6a2d83a5a1e91c2acc313bb0b4293564f3c7665'}}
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

    read(PROOF_FILES["artifactHandoff"])
    read(PROOF_FILES["feynman"])
    read(PROOF_FILES["maxwell"])
    durable = record(PROOF_FILES["durablePair"])
    binding = record(PROOF_FILES["signJoin"])
    metadata = record(PROOF_FILES["metadata"])
    require(binding["artifactManifest"] == PROOF_FILES["durablePair"]
            and binding["metadata"] == durable["unsignedTestMetadata"] == PROOF_FILES["metadata"]
            and TESTS_SIGN_JOIN_SHA256 == PROOF_FILES["signJoin"]["sha256"]
            and TESTS_DEX_METADATA_SHA256 == binding["metadata"]["sha256"]
            and binding["packageIds"] == durable["packageIds"] == {"app": APP, "tests": TESTS}
            and binding["certificateSha256"] == durable["certificateSha256"] == CERTIFICATE_SHA256,
            "Primary artifact, certificate or metadata binding differs")
    for row in (binding, durable):
        require((row["testSourceCheckpoint"], row["testSourceTree"]) == (SOURCE_CHECKPOINT, SOURCE_TREE)
                and (row["appSourceCheckpoint"], row["appSourceTree"]) == (APP_CHECKPOINT, APP_TREE)
                and (row["publicUiCommit"], row["projectionTree"]) == (PUBLIC_UI_COMMIT, PROJECTION_TREE),
                "APP, TEST or UI identity differs")

    reused = binding["reusedApp"]
    app_manifest = record(reused["manifest"])
    app_metadata = record(reused["metadata"])
    reuse = binding["currentR6UiReuse"]
    read(reuse["proof"])
    read(reuse["abi"])
    require(reused == durable["reusedApp"] and reuse == durable["currentR6UiReuse"]
            and reuse["outcome"] == metadata["nativeUiOutcome"] == "SKIPPED_VERIFIED_CURRENT_R6_REUSE"
            and reused["appRescanned"] is False and reused["appResigned"] is False
            and reused["payloadEqualityCarried"] is True and binding["nativeSource3Rebuilt"] is False
            and app_manifest["signedPayloadEquality"] is True and app_manifest["native4Verified"] is True
            and app_manifest["app"] == metadata["retainedSignedApp"] == LOCAL_APKS[APP]
            and app_manifest["unsignedMetadata"] == reused["metadata"]
            and app_manifest["unsignedApp"] == metadata["retainedUnsignedApp"]
            and app_metadata["native"] == app_manifest["archiveNativePins"] == binding["archiveNativePins"]
            and len(binding["archiveNativePins"]) == 4
            and (app_metadata["sourceCheckpoint"], app_metadata["sourceTree"]) == (APP_CHECKPOINT, APP_TREE)
            and (metadata["sourceCheckpoint"], metadata["sourceTree"]) == (SOURCE_CHECKPOINT, SOURCE_TREE)
            and metadata["nativeAbsent"] is True and metadata["installedStateClaimed"] is False
            and metadata["testsExecuted"] is False and metadata["certificateSha256"] == CERTIFICATE_SHA256
            and metadata["unsignedTest"] == durable["unsignedTest"] == binding["unsignedTest"]
            and app_metadata["unsignedApp"] == app_manifest["unsignedApp"]
            and binding["metadataCarriedBySignedPayloadEquality"] is True
            and binding["fullZipPayloadEquality"] is durable["fullZipPayloadEquality"] is True
            and metadata["appMetadataReusedViaSignedPayloadEquality"] is True
            and (metadata["minSdkVersion"], metadata["targetSdkVersion"]) == (28, 37),
            "Reused APP or unsigned metadata provenance differs")
    require(PROOF_FILES["appSignPair"] in app_manifest["proofs"], "APP sign-pair proof is not retained")
    for package, role, signed, unsigned, pair in (
            (APP, "target", binding["targetApk"], app_manifest["unsignedApp"], PROOF_FILES["appSignPair"]),
            (TESTS, "tests", binding["testsApk"], binding["unsignedTest"], binding["signPair"])):
        signer, = record(pair)
        uid, digest = PACKAGES[package]
        require(signed == LOCAL_APKS[package] == durable["app" if package == APP else "test"]
                and type(uid) is int and uid > 0 and digest == signed["sha256"]
                and signer["role"] == role and signer["sourceSha256"] == unsigned["sha256"]
                and signer["certificateSha256"] == CERTIFICATE_SHA256 and signer["payloadEquality"] is True
                and all(signer["apk"][k] == signed[k] for k in ("bytes", "sha256"))
                and Path(signed["path"]).stat().st_size == signed["bytes"]
                and file_sha256(signed["path"]) == digest, "Signed role binding differs: " + role)
    require(file_sha256(AAPT["path"]) == AAPT["sha256"], "Changed SDK manifest tool")

    source_pin = binding["sourceClosure"]
    pins = record(source_pin)
    selectors = record(PROOF_FILES["selectorManifest"])
    pieces = record(PROOF_FILES["sourcePieceProof"])
    require(source_pin == durable["sourceClosure"]
            and metadata["focusedSourceClosure"]["sha256"] == pieces["sourcePins"]["sha256"] == source_pin["sha256"]
            and metadata["selectorManifest"]["sha256"] == pieces["selectors"]["sha256"] == PROOF_FILES["selectorManifest"]["sha256"]
            and pieces["everyProjectionReconstructedFromOriginalBytes"] is True
            and pieces["everySelectedDeclarationAndBodyByteEqual"] is True
            and pieces["projectedFileCount"] == 4 and pieces["exactCopiedFileCount"] == 16
            and pieces["projectedPieces"] == 69 and len(pieces["phase02SyntheticPieces"]) == 5
            and pieces["exactSourceTestCount"] == 11
            and pins["testMethods"] == selectors["testMethods"]
            and [r["className"] + "#" + r["method"] for r in pins["testMethods"]] == selectors["selectors"],
            "Source projection proof differs")
    assembly = record(binding["assemblyResult"])
    frozen = record(binding["frozenPair"])
    require(assembly["status"] == "FOCUSED_TEST_ASSEMBLED" and assembly["exitCode"] == 0
            and frozen["test"] == assembly["test"] == metadata["unsignedTest"]
            and frozen["app"] == assembly["app"] == app_manifest["unsignedApp"]
            and frozen["sourceAudits"] == assembly["sourceAudits"], "Frozen assembly differs")
    kotlin = [row["path"] for row in pins["kotlinSources"]]
    kotlin_audit = record(PROOF_FILES["kotlinCompilerAudit"])
    generated = kotlin_audit["generatedTestBuildConfig"]
    java = [row["path"] for row in pins["javaSources"]] + [generated["path"]]
    require(len(kotlin) == 15 and len(java) == 4 and pins["sourceBytes"] == 234308
            and generated["bytes"] == 775 and generated["sha256"] ==
            "5753453b6b6dfac034d3af086c56685db3768a460e072b8c30b9782606874910", "Compiler inventory differs")
    for key, name in (("graphSourceAudit", "FOCUSED-SOURCES.json"),
                      ("kotlinCompilerAudit", "FOCUSED-KOTLIN-SOURCES.json"),
                      ("javaCompilerAudit", "FOCUSED-JAVA-SOURCES.json")):
        audit = record(PROOF_FILES[key])
        require(PROOF_FILES[key]["sha256"] == assembly["sourceAudits"][name]["sha256"]
                and audit["sourcePinsSha256"] == source_pin["sha256"], "Assembly audit differs")
        if key != "graphSourceAudit":
            require(audit["atCompile"] is True and audit["allowed"] is True
                    and audit["appCompileJar"] == kotlin_audit["appCompileJar"]
                    and audit["generatedTestBuildConfig"] == generated
                    and sorted(audit["kotlinSources"]) == sorted(kotlin)
                    and sorted(audit["kotlinJavaSources"]) == sorted(audit["javacSources"]) == sorted(java),
                    "Actual Kotlin/Java task inputs differ")

    git = ("git", "-C", REPO, "cat-file")
    commit = subprocess.check_output((*git, "commit", SOURCE_CHECKPOINT))
    require(commit.splitlines()[0] == ("tree " + SOURCE_TREE).encode(), "Checkpoint tree differs")
    originals = {}
    packets = {}
    for row in pins["wholeFileCopies"] + pins["projections"]:
        original, packet = row["original"], row["packet"]
        rel = Path(original["path"]).relative_to(REPO)
        blob = subprocess.check_output((*git, "blob", SOURCE_CHECKPOINT + ":" + str(rel)))
        originals[original["path"]] = checked(blob, original)
        packets[packet["path"]] = read(packet)
    for method in pins["testMethods"]:
        body = originals[method["original"]][method["originalByteStart"]:method["originalByteEnd"]]
        projected = packets[method["sourcePath"]][method["packetByteStart"]:method["packetByteEnd"]]
        require(body == projected and hashlib.sha256(body).hexdigest() == method["sha256"],
                "Projected method differs: " + method["method"])

    selected = metadata["selectedMethods"]
    junit = metadata["junit"]
    owners = metadata["ownerDefinitions"]
    dex = {row["name"]: row for row in metadata["dexFiles"]}
    require(metadata["status"] == "PASS_FOCUSED11_UNSIGNED_TEST_METADATA" and junit["status"] == "PASS"
            and junit["requiredSelectorCount"] == metadata["actualNamespaceJUnitTests"] == 11
            and junit["appTestClasses"] == len(owners) == 4 and junit["dexCount"] == len(dex) == 8
            and all(not junit[k] for k in ("classFailures", "methodFailures", "missingRequiredTests"))
            and junit["runtimeAnnotationCounts"] == {"Test": 11}
            and set(junit["annotatedTests"]) == set(selected) == set(MOUNTED_SELECTORS)
            and binding["selectors"] == metadata["selectors"] == selectors["selectors"] == list(MOUNTED_SELECTORS)
            and {owner: sum(row["owner"] == owner for row in selected.values()) for owner in owners}
            == binding["ownerCounts"] == selectors["sourceAnnotationCounts"], "JUnit discovery differs")
    for selector, row in selected.items():
        owner = selector.split("#")[0]
        definition = owners[owner]
        require(row["owner"] == owner and definition["descriptor"] == "L" + owner.replace(".", "/") + ";"
                and definition["access_flags"] & 1 and row["dex"] == definition["dex"] and row["dex"] in dex
                and row["descriptor"] == "()V" and row["method_kind"] == "virtual" and row["access_flags"] == 17
                and row["code_offset"] > 0 and row["instruction_units"] > 0, "DEX method differs: " + selector)

    app_text = read(PROOF_FILES["appManifestText"]).decode("utf-8", "strict")
    prior_receipt = record(PROOF_FILES["appFixtureReceipt"])
    prior_inspection = record(PROOF_FILES["appManifestInspection"])
    target_read, = [row for row in prior_inspection["commands"] if row["label"] == "fixture-target-manifest"]
    require(prior_receipt["status"] == prior_inspection["status"] == "PASS_STATIC_FIXTURE_ADMISSION"
            and prior_receipt["packages"][APP]["sha256"] == LOCAL_APKS[APP]["sha256"]
            and prior_receipt["manifests"][APP] == PROOF_FILES["appManifestText"]["sha256"]
            and prior_receipt["sdkToolSha256"] == AAPT["sha256"]
            and prior_inspection["receiptSha256"] == PROOF_FILES["appFixtureReceipt"]["sha256"]
            and prior_inspection["receiptBytes"] == PROOF_FILES["appFixtureReceipt"]["bytes"]
            and target_read["argv"] == [AAPT["path"], "dump", "xmltree", LOCAL_APKS[APP]["path"], "AndroidManifest.xml"]
            and target_read["exitCode"] == 0
            and target_read["stdout"] == Path(PROOF_FILES["appManifestText"]["path"]).name
            and metadata["badging"] and app_metadata["appBadging"],
            "Carried qualified SDK manifest evidence differs")
    blocks = re.findall(r"(?ms)^    E: instrumentation(?: [^\n]*)?\n(.*?)(?=^    E: |\Z)", metadata["manifestXml"])
    attrs = [manifest_attributes(block, 6) for block in blocks]
    require(tuple((manifest_string(row["name"]), manifest_string(row["targetPackage"])) for row in attrs)
            == TEST_REGISTRATIONS, "Signed TEST registrations differ")
    raw_manifests = {}
    for package, local in LOCAL_APKS.items():
        with zipfile.ZipFile(local["path"]) as apk:
            names = apk.namelist()
            require(names.count("AndroidManifest.xml") == 1, "Missing or duplicate raw packaged manifest")
            raw_manifests[package] = hashlib.sha256(apk.read("AndroidManifest.xml")).hexdigest()
            if package == TESTS:
                require(names.count(INVOKER_SERVICE) == 1 and hashlib.sha256(apk.read(INVOKER_SERVICE)).hexdigest()
                        == SERVICE_SHA256, "Signed TEST invoker service differs")
                entries = [name for name in names if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name)]
                require(len(entries) == 8 and set(entries) == set(dex), "Signed TEST DEX inventory differs")
                for name in entries:
                    raw = apk.read(name)
                    require(len(raw) == dex[name]["bytes"] and hashlib.sha256(raw).hexdigest() == dex[name]["sha256"],
                            "Signed DEX payload differs: " + name)
    return {"sourceCheckpoint": SOURCE_CHECKPOINT, "sourceTree": SOURCE_TREE, "rawManifests": raw_manifests,
            "apks": LOCAL_APKS, "proofs": PROOF_FILES, "aapt": AAPT,
            "manifestTexts": {APP: app_text, TESTS: metadata["manifestXml"]},
            "manifestProofs": {APP: PROOF_FILES["appManifestText"], TESTS: PROOF_FILES["metadata"]}}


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
