#!/usr/bin/env python3
"""SOURCE_PREP_NOT_RUNTIME_BOUND. Focused2 manifest/provenance consumer; actual data unbound."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile

APP = 'app.smallthingz.alldoc'
TESTS = 'app.smallthingz.alldoc.test'
UIQA = 'app.smallthingz.alldoc.uiqa'
MOUNTED_SELECTORS = ('app.smallthingz.alldoc.ui.NativeWorksheetCopyUiTest#populatedLightLandscapePanSelectionCopiesExactTsv', 'app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest#ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips')
PDF_MEMO_SELECTORS = MOUNTED_SELECTORS
PACKAGES = {'app.smallthingz.alldoc': (None, None),
 'app.smallthingz.alldoc.test': (None, None),
 'app.smallthingz.alldoc.uiqa': (None, None)}
TESTS_SIGN_JOIN_SHA256 = None
TESTS_DEX_METADATA_SHA256 = None
SOURCE_CHECKPOINT = None
SOURCE_TREE = None
APP_CHECKPOINT = None
APP_TREE = None
PUBLIC_UI_COMMIT = None
PROJECTION_TREE = None
CERTIFICATE_SHA256 = None
LOCAL_APKS = {'app.smallthingz.alldoc': {'path': None, 'bytes': None, 'sha256': None},
 'app.smallthingz.alldoc.test': {'path': None, 'bytes': None, 'sha256': None}}
AAPT = {'path': None, 'bytes': None, 'sha256': None}
PROOF_FILES = {'metadata': None, 'signedCarry': None, 'sdkProducer': None, 'sdkConfig': None, 'sdkCouncil': None}
DECLARED_SCHEMA = {'path': '/workspace/alldoc/.work/source-proposals/broader-focused2-source-intake-20261204/METADATA-INTERFACE.json', 'bytes': 2980, 'sha256': '8efa96727571394f4a2a7fbc966fbec88f5e19d871b91fbbb599238068d9ceb2'}
SOURCE_PINS = {'path': '/workspace/alldoc/.work/source-proposals/broader-focused2-source-intake-20261204/SOURCE-PINS.json', 'bytes': 7759, 'sha256': 'e54b0d70b88c582b42723da914432c221f4907285871b72ce19bcd39a38b9ac1'}
SELECTOR_MANIFEST = {'path': '/workspace/alldoc/.work/source-proposals/broader-focused2-source-intake-20261204/SELECTORS.json', 'bytes': 652, 'sha256': '086878f8c3f9ee3235f78aaeb5faa3fc10b1faea2b0a808a458fff84116a9b66'}
EXPECTED_SOURCE = None
EXPECTED_UI = None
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
    require(all(type(uid) is int and uid > 0 and isinstance(digest, str)
                and re.fullmatch(r"[0-9a-f]{64}", digest) for uid, digest in PACKAGES.values()),
            "UNBOUND actual installed package rows")
    require(all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value)
                for value in (SOURCE_CHECKPOINT, SOURCE_TREE, APP_CHECKPOINT, APP_TREE)),
            "UNBOUND actual focused2 TEST and separate APP source provenance")
    require(all(isinstance(PROOF_FILES[key], dict) for key in PROOF_FILES),
            "UNBOUND actual focused2 SDK producer/config/council/report/sign carry")
    interface = record(DECLARED_SCHEMA)
    source = record(SOURCE_PINS)
    metadata = record(PROOF_FILES["metadata"])
    carry = record(PROOF_FILES["signedCarry"])
    require(metadata["schemaVersion"] == 1 and metadata["status"] == "PASS_UNSIGNED_BROADER_FOCUSED2_METADATA"
            and metadata["errors"] == [] and metadata["interface"] == DECLARED_SCHEMA,
            "Exact focused2 metadata interface required; SDK39 is not applicable")
    require(metadata["selection"] == interface["selection"]
            and metadata["closure"] == interface["closure"]
            and metadata["selection"]["selectors"] == list(MOUNTED_SELECTORS)
            and metadata["source"]["sourcePins"] == SOURCE_PINS
            and (metadata["source"]["testCheckpoint"], metadata["source"]["testTree"]) == (SOURCE_CHECKPOINT, SOURCE_TREE)
            and (metadata["source"]["appCheckpoint"], metadata["source"]["appTree"]) == (APP_CHECKPOINT, APP_TREE),
            "Actual focused2 selection/source closure or APP provenance differs")
    for row in source["files"]:
        read(row)
    for key in ("sdkProducer", "sdkConfig", "sdkCouncil"):
        require(metadata["provenance"][key] == PROOF_FILES[key], "Qualified SDK provenance differs")
        read(PROOF_FILES[key])
    require(TESTS_DEX_METADATA_SHA256 == PROOF_FILES["metadata"]["sha256"]
            and TESTS_SIGN_JOIN_SHA256 == PROOF_FILES["signedCarry"]["sha256"]
            and carry["unsignedMetadata"] == PROOF_FILES["metadata"]
            and carry["schemaVersion"] == 1 and carry["status"] == "PASS_ACTUAL_SIGNED_ROLE_PAYLOAD_CARRY"
            and carry["runtime"] == "PENDING" and CERTIFICATE_SHA256 == EXPECTED_CERTIFICATE_SHA256,
            "Actual metadata/sign carry/certificate binding differs")
    require(metadata["artifacts"]["signedRoles"] is None
            and metadata["qualification"] == {"testsExecuted": False, "installedStateClaimed": False,
                "runtime": "PENDING", "compatibility": "PENDING", "api28PhysicalResults": None},
            "Unsigned metadata claims signed/install/runtime credit")
    require(metadata["sdk"]["aapt"] == AAPT, "Actual SDK manifest reader differs")
    read(AAPT)
    manifests = {}; proofs = {}
    require(set(metadata["qualifiedManifests"]) == {APP, TESTS} and set(carry["roles"]) == {"target", "tests"},
            "Exact APP/TEST roles required")
    for role, package, label in (("target", APP, "app"), ("tests", TESTS, "tests")):
        signed = carry["roles"][role]
        require(signed["unsigned"] == metadata["artifacts"]["unsignedRoles"][role]
                and signed["signed"] == LOCAL_APKS[package] and signed["signed"]["sha256"] == PACKAGES[package][1]
                and signed["certificateSha256"] == CERTIFICATE_SHA256 and signed["fullZipPayloadEquality"] is True,
                "Authoritative signed payload role/certificate differs")
        for key in ("unsigned", "signed", "signResult", "signTerminal", "signRelease"):
            read(signed[key])
        qualified = metadata["qualifiedManifests"][package]
        require(qualified["artifact"] == signed["unsigned"] and qualified["tool"] == AAPT
                and qualified["exitCode"] == 0 and qualified["text"] == metadata[label]["manifestXml"]
                and {"argv": qualified["command"], "exitCode": 0} in metadata["sdk"]["commands"]
                and qualified["command"][0] == AAPT["path"] and signed["unsigned"]["path"] in qualified["command"]
                and "AndroidManifest.xml" in qualified["command"], "Qualified unsigned manifest/tool join differs")
        require(checked(qualified["text"].encode("utf-8"), qualified["pin"]) == read(qualified["pin"]),
                "Saved qualified UTF-8 manifest differs")
        manifests[package] = qualified["text"]; proofs[package] = qualified["pin"]
        inventory = metadata[label]["dexInventory"]
        dex = {row["name"]: row for row in inventory["files"]}
        require(inventory["count"] == len(dex) == len(inventory["files"]) > 0, "Dynamic DEX count differs")
        with zipfile.ZipFile(LOCAL_APKS[package]["path"]) as apk:
            names = apk.namelist()
            entries = [name for name in names if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name)]
            require(len(entries) == len(dex) and set(entries) == set(dex), "Signed DEX inventory differs")
            for name, row in dex.items():
                raw = apk.read(name)
                require(len(raw) == row["bytes"] and hashlib.sha256(raw).hexdigest() == row["sha256"],
                        "Signed DEX bytes differ")
            if package == TESTS:
                require(not any(name.startswith("lib/") and not name.endswith("/") for name in names)
                        and names.count(INVOKER_SERVICE) == 1, "TEST native payload or service inventory differs")
                require(hashlib.sha256(apk.read(INVOKER_SERVICE)).hexdigest() == SERVICE_SHA256,
                        "Actual signed service digest differs")
    output = metadata["compiler"]["outputByteProof"]
    require(set(output) == set(interface["compilerOutputByteProofKeys"]), "Eight actual output roles required")
    for key in ("actualUiCompileJar", "actualUiModuleMetadata", "actualAppCompileJar", "actualUiOwnR", "actualAppOwnR", "actualAppRuntimeR"):
        read(output[key])
    require(tuple(tuple(pair) for pair in metadata["tests"]["instrumentation"]) == TEST_REGISTRATIONS,
            "Exact TEST registrations differ")
    return {"sourceCheckpoint": SOURCE_CHECKPOINT, "sourceTree": SOURCE_TREE, "apks": LOCAL_APKS,
            "proofs": PROOF_FILES, "aapt": AAPT, "manifestTexts": manifests, "manifestProofs": proofs}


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
    require(manifest_boolean(main, "exported") and not manifest_boolean(main, "allowTaskReparenting", False),
            "Ordinary MainActivity must be exported and nonreparenting")
    require(re.fullmatch(r"\(type 0x1[01]\)0x2", main.get("launchMode", "")) is not None,
            "Ordinary MainActivity must retain actual singleTask policy")
    return {"ordinaryMain": {"component": MAIN_ACTIVITY, "exported": True, "launchMode": "singleTask",
                             "enabledNoAliasNoReparent": True, "runtimeIsolationQualified": False},
            "retainedPredicate": retained, "fixtureStandardNonDocument": True,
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
