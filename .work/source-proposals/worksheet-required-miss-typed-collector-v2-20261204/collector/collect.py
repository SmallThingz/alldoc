#!/usr/bin/env python3
"""Guarded single-run collector. Future Main custody and signed R4 admission are mandatory."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path, PurePosixPath
import re
import secrets
import selectors
import shlex
import shutil
import stat
import subprocess
import sys
import time
import zlib

from worksheet_report import (
    APP, CASE, INPUT_BYTES, INPUT_SHA, MAX_PNG, MAX_REPORT, RAW_NAME, RUNNER, SELECTOR, TESTS,
    dimensions, fields, integer, junit_pass, require, strict_json, validate_report, verify_png,
)

APP_SOURCE_CHECKPOINT = "efeadcb2ceabab0c38d30af2a4df327fa180afa6"
UI_LIBRARY_PROJECTION = "0fe35364d787cd7c2fff03fed11d73f0821031b7"
CANONICAL_APP_ADOPTION_SHA256 = "f829d99e42eb36b9dbbe26b7e281ecfb7da7510232e6fb557b1444dc6555fa02"
OLD_APP = "d2249f3d95753b3d6615d8052a0a9f53b2bd0fd072be63dbc1b6ba17930d7186"
CACHE = "/data/user/0/" + APP + "/cache"
SOURCE_PINS = {
    "sourcePinsSha256": "2ed68520a9cf69da8d4a8250a83d4951b5dee1e45a44a872999b8b8087030052",
    "testCandidateSha256": "5d4d6887bab7a6246ef9f22d81f766c65d02f424b088fbe48a7433231dc06b78",
    "sourceCouncilSha256": "60d6a73f0f3f6cb4a40671420e998ce55b690bdb006521f617682dca94f9c0a2",
    "futureBindingsSha256": "72b711df2bd4e224dffb75e7c75c6779d2aa5ee9ea27b48e899926e47b842f6d",
}
ARGS = {"class": SELECTOR, "alldocWorksheetRequestTiming": "true", "alldocWorksheetChildTiming": "false"}
CLEANUP_RUNNER = TESTS + "/app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader"
READ_LIMIT = 512 * 1024
RECEIPT_LIMIT = 65536
JUNIT_SECONDS = 75
HARVEST_SECONDS = 240
GUARD_SECONDS = 30
EVIDENCE_BYTES = 17 * MAX_PNG + 2 * MAX_REPORT + 16 * 1024 * 1024
ERRORS = (ValueError, TypeError, KeyError, IndexError, OSError, OverflowError, RecursionError, zlib.error)
REPORT_FILES = ("report.json", "report.json.part")


def file_sha(path):
    with path.open("rb") as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(65536), b""):
            digest.update(block)
    return digest.hexdigest()


def hex_id(value, length=64):
    require(isinstance(value, str) and re.fullmatch(rf"[0-9a-f]{{{length}}}", value), "Missing exact hex binding")
    return value


def json_bytes(value):
    return (json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + "\n").encode()


def local_path(value):
    require(isinstance(value, (str, Path)), "Expected a local path")
    path = Path(value)
    require(path.is_absolute() and path.resolve(strict=True) == path, "Expected canonical absolute local path")
    return path


def sealed_json(path, sha):
    path = local_path(path)
    require(path.is_file() and 0 < path.stat().st_size <= RECEIPT_LIMIT, "Expected one small local JSON receipt")
    with path.open("rb") as source:
        raw = source.read(RECEIPT_LIMIT + 1)
    require(len(raw) <= RECEIPT_LIMIT and hashlib.sha256(raw).hexdigest() == hex_id(sha), "Receipt hash differs")
    return strict_json(raw), raw


def executable(pin):
    path = local_path(pin["path"])
    require(path.is_file() and os.access(path, os.X_OK) and file_sha(path) == hex_id(pin["sha256"]),
            "Bound executable identity differs")
    return str(path)


def install_path(value):
    require(isinstance(value, str) and re.fullmatch(r"/data/app/[A-Za-z0-9_~+=./-]+/base\.apk", value)
            and ".." not in PurePosixPath(value).parts and str(PurePosixPath(value)) == value,
            "Expected one exact installed base APK path")


def fixture_receipt(receipt, binding):
    fields(receipt, schema=1, kind="ALLDOC_READER_FIXTURE_STATIC_ADMISSION", status="PASS_STATIC_FIXTURE_ADMISSION",
           sourceCheckpoint=binding["sourceCheckpoint"], sourceTree=binding["testSourceTree"],
           signJoinSha256=binding["signJoinSha256"],
           selectorMetadataSha256=binding["selectorMetadataSha256"], deviceExecution=False, testsExecuted=False)
    packages = receipt["packages"]
    require(set(packages) == {APP, TESTS}, "Static fixture APK pair missing")
    for name in (APP, TESTS):
        bound = binding["packages"][name]
        require(set(packages[name]) == {"uid", "sha256"}, "Unexpected static fixture package fields")
        fields(packages[name], uid=bound["uid"], sha256=bound["sha256"])
    selected = receipt["selectors"]
    require(isinstance(selected, list) and all(isinstance(name, str) for name in selected)
            and len(set(selected)) == len(selected) and SELECTOR in selected, "Exact selector missing from static admission")
    policy = receipt["manifestPolicy"]
    fields(policy, fixtureStandardNonDocument=True, fixtureEnabledNoReparentNoAlias=True, helperAutoRemove=True,
           targetDebuggable=True)
    fields(policy["retainedPredicate"], component=APP + ".ReaderTestActivity", affinity=APP + ".reader.fixture",
           exported=False, mainAffinityDefaultOrPackage=True, runtimeIsolationQualified=False)
    require(isinstance(policy["helperAffinity"], str) and policy["helperAffinity"]
            and policy["helperAffinity"] != APP + ".reader.fixture", "Helper shares the reader fixture affinity")
    require(set(receipt["manifests"]) == {APP, TESTS}, "Static fixture manifest pins missing")
    for digest in receipt["manifests"].values():
        hex_id(digest)
    fields(receipt["service"], entry="META-INF/services/androidx.test.internal.platform.app.ActivityInvoker",
           provider="androidx.test.core.app.OwnedReaderActivityInvoker")
    for digest in (receipt["service"]["sha256"], receipt["producerSha256"], receipt["sdkToolSha256"]):
        hex_id(digest)


def lease_identity(lease):
    require(isinstance(lease, dict) and set(lease) == {"actor", "wireSha256", "startedAt", "expiresAt"},
            "Expected only the non-secret exact lease identity")
    hex_id(lease["actor"])
    hex_id(lease["wireSha256"])
    start, expiry = lease["startedAt"], lease["expiresAt"]
    require(all(type(value) in (int, float) and math.isfinite(value) for value in (start, expiry))
            and 0 < start < expiry, "Invalid native lease timestamps")


def frame(rect):
    require(isinstance(rect, list) and len(rect) == 4, "Expected an exact display or window rectangle")
    for value in rect:
        integer(value, "frame coordinate", -(1 << 31), (1 << 31) - 1)
    require(rect[0] < rect[2] and rect[1] < rect[3], "Invalid display or window rectangle")


def caller_binding(caller):
    activity = caller["activity"]
    window = caller["window"]
    require(isinstance(activity, str) and isinstance(window, str), "Missing caller activity or window")
    parsed = re.fullmatch(
        r"ActivityRecord\{[0-9a-f]+ u0 ([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)/"
        r"[A-Za-z0-9_.$]+ t([1-9][0-9]*)\}", activity,
    )
    require(parsed is not None and re.fullmatch(r"[0-9a-f]+", window), "Invalid user-0 caller or focused window token")
    package, task = parsed.groups()
    require(package != APP and not package.startswith(APP + "."), "Caller belongs to the AllDoc family")
    require(integer(caller["task"], "external caller task", 1) == int(task), "Caller task ID differs from ActivityRecord")
    viewport = caller["viewport"]
    fields(viewport, rotation=0)
    frame(viewport["logicalFrame"])
    frame(viewport["physicalFrame"])
    size = viewport["deviceSize"]
    require(isinstance(size, list) and len(size) == 2, "Missing physical device size")
    for value in size:
        integer(value, "physical device dimension", 1, (1 << 31) - 1)
    frame(caller["windowFrame"])


def validate_binding(binding, receipt):
    fields(binding, schema=2, kind="ALLDOC_R4_WORKSHEET_REQUIRED_MISS_QA", admission="MAIN_SEALED_PHYSICAL_SINGLETON",
           sourceCheckpoint=APP_SOURCE_CHECKPOINT, uiLibraryProjection=UI_LIBRARY_PROJECTION,
           canonicalAppAdoptionReceiptSha256=CANONICAL_APP_ADOPTION_SHA256,
           selector=SELECTOR, runner=RUNNER, user=0, displayId=0, cacheDir=CACHE,
           instrumentationArgs=ARGS)
    fields(binding["diagnosticSource"], **SOURCE_PINS)
    fields(binding["fixture"], placement="generated-in-owned-target-cache", name="generated-numeric-10001x12.xlsx",
           sha256=INPUT_SHA, bytes=INPUT_BYTES)
    for key in ("sourceBuildConfigReceiptSha256", "nativeClosureReceiptSha256", "testSourceOverlayReceiptSha256",
                "signJoinSha256", "selectorMetadataSha256", "fixtureReceiptSha256", "resourceAdmissionSha256"):
        hex_id(binding[key])
    for key in ("appSourceTree", "testSourceTree"):
        hex_id(binding[key], 40)
    hex_id(binding["nonce"], 32)
    require(binding["cacheRealPath"] in (CACHE, "/data/data/" + APP + "/cache"), "Unbound canonical target cache")
    require(isinstance(binding["serial"], str) and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", binding["serial"]),
            "Unbound device serial")
    integer(binding["sdk"], "API", 29, 100)
    require(isinstance(binding["fingerprint"], str) and binding["fingerprint"], "Unbound Android fingerprint")
    integer(binding["hostEvidenceBytes"], "host evidence capacity", EVIDENCE_BYTES)
    lease_identity(binding["lease"])
    packages = binding["packages"]
    require(set(packages) == {APP, TESTS}, "Only the admitted APP/TEST pair is supported")
    for name, apk in packages.items():
        fields(apk, debug=True, readerTiming=True)
        if name == TESTS:
            fields(apk, inlinedAppReaderTiming=True, inlinedAppDebug=True)
        for key in ("sha256", "certSha256", "compiledConfigSha256"):
            hex_id(apk[key])
        integer(apk["uid"], "user-0 APK UID", 10000, 99999)
        install_path(apk["path"])
    require(packages[APP]["sha256"] != OLD_APP and packages[APP]["sha256"] != packages[TESTS]["sha256"]
            and packages[APP]["path"] != packages[TESTS]["path"], "Ineligible APP or ambiguous installed pair")
    fields(binding["nativeRenderer"], mode="normal")
    hex_id(binding["nativeRenderer"]["sha256"])
    caller_binding(binding["caller"])
    fixture_receipt(receipt, binding)


def run_command(root, record, label, args, seconds, cap=READ_LIMIT, request=None):
    """Retain bounded raw stdout/stderr even on a timeout or overflow."""
    require(seconds > 0, "Command deadline expired")
    stdout, stderr = root / (label + ".stdout"), root / (label + ".stderr")
    receipt = {"label": label, "argv": args, "stdout": stdout.name, "stderr": stderr.name, "exitCode": None}
    record["commands"].append(receipt)
    deadline = time.monotonic() + seconds
    with stdout.open("xb") as out, stderr.open("xb") as err:
        with subprocess.Popen(args, stdin=subprocess.PIPE if request is not None else subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
            try:
                if request is not None:
                    child.stdin.write(request)
                    child.stdin.close()
                with selectors.DefaultSelector() as streams:
                    streams.register(child.stdout, selectors.EVENT_READ, (out, cap))
                    streams.register(child.stderr, selectors.EVENT_READ, (err, READ_LIMIT))
                    while streams.get_map():
                        left = deadline - time.monotonic()
                        require(left > 0, label + " exceeded timeout")
                        for event, _ in streams.select(left):
                            block = os.read(event.fd, 65536)
                            if not block:
                                streams.unregister(event.fileobj)
                                continue
                            target, limit = event.data
                            room = limit - target.tell()
                            target.write(block[:room])
                            require(len(block) <= room, label + " exceeded output bound")
                receipt["exitCode"] = child.wait(timeout=max(0, deadline - time.monotonic()))
            except (ValueError, OSError, subprocess.TimeoutExpired) as failure:
                receipt["error"] = str(failure)
                child.kill()
                receipt["exitCode"] = child.wait()
                raise ValueError(receipt["error"]) from failure
    require(receipt["exitCode"] == 0 and stderr.stat().st_size == 0, label + " failed transport")
    return stdout, receipt


def guard_snapshot(snapshot, challenge, phase, binding, binding_sha):
    fields(snapshot, schema=1, kind="ALLDOC_WORKSHEET_MAIN_GUARD", challenge=challenge, phase=phase,
           bindingSha256=binding_sha, nonce=binding["nonce"], serial=binding["serial"], user=0)
    lease = snapshot["lease"]
    require(isinstance(lease, dict) and set(lease) == set(binding["lease"]) | {"state", "remainingMs"},
            "Unexpected live lease fields")
    fields(lease, state="ACTIVE_LEASE", **binding["lease"])
    reserve = {
        "before": GUARD_SECONDS + 5,
        "admission": JUNIT_SECONDS + HARVEST_SECONDS + 2 * GUARD_SECONDS + 15,
        "collection": HARVEST_SECONDS + GUARD_SECONDS + 10,
        "after": 1,
    }[phase]
    integer(lease["remainingMs"], "live lease reserve", reserve * 1000)
    fields(snapshot["device"], displayId=0, physical=True, sdk=binding["sdk"], fingerprint=binding["fingerprint"])
    fields(snapshot["fixture"], staticReceiptSha256=binding["fixtureReceiptSha256"], componentsEnabled=True,
           componentOverridesAbsent=True, cacheDir=CACHE, cacheRealPath=binding["cacheRealPath"])
    installed = snapshot["installed"]
    require(set(installed) == {APP, TESTS}, "Unexpected live installed pair")
    for name, apk in binding["packages"].items():
        fields(installed[name], sha256=apk["sha256"], certSha256=apk["certSha256"], uid=apk["uid"], path=apk["path"])
        hex_id(installed[name]["userStateAndGrantsSha256"])
    registration = snapshot["instrumentations"]
    runner = f"instrumentation:{RUNNER} (target={APP})"
    cleanup = f"instrumentation:{CLEANUP_RUNNER} (target={APP})"
    require(registration in ([runner], [runner, cleanup], [cleanup, runner]), "Live instrumentation registration differs")
    fields(snapshot, instrumentationIdle=True)
    if phase == "collection":
        fields(snapshot, scopedCacheWritesQuiescent=True)
    return snapshot


def preservation_witness(snapshot, binding):
    scene = snapshot["scene"]
    caller = binding["caller"]
    caller_binding(scene)
    fields(scene, activity=caller["activity"], window=caller["window"], task=caller["task"], allDocTasksAbsent=True,
           callerRecentPresent=True, inputIdle=True, imeHidden=True, singleVisibleFocusableCallerWindow=True)
    require(json_bytes(scene["viewport"]) == json_bytes(caller["viewport"])
            and scene["windowFrame"] == caller["windowFrame"], "Display 0 viewport or caller window frame differs")
    hex_id(scene["recentsSha256"])
    data = snapshot["protectedData"]
    fields(data, scope="complete-protected-app-data-names-and-content", complete=True)
    hex_id(data["sha256"])
    witness = {key: snapshot[key] for key in ("device", "fixture", "installed", "scene", "protectedData")}
    witness["instrumentations"] = sorted(snapshot["instrumentations"])
    return witness


class Collection:
    def __init__(self, root, record, binding, adb):
        self.root = root
        self.record = record
        self.binding = binding
        self.adb = [adb, "-H", "127.0.0.1", "-P", "5037", "-s", binding["serial"]]
        self.device_root = CACHE + "/worksheet-physical-" + binding["nonce"]
        self.real_root = binding["cacheRealPath"] + "/worksheet-physical-" + binding["nonce"]
        self.deadline = None

    def shell(self, label, argv, seconds=30, cap=READ_LIMIT):
        if self.deadline is not None:
            seconds = min(seconds, self.deadline - time.monotonic())
        # Shell v2, no PTY. Quote the remote argv once and forward binary stdout unchanged.
        return run_command(self.root, self.record, label, self.adb + ["shell", "-T", shlex.join(argv)], seconds, cap)

    def private(self, label, script, *args, cap=READ_LIMIT):
        # Only the cache root and exact nonce descendants can enter these fixed scripts.
        return self.shell(label, [
            "run-as", APP, "--user", "0", "sh", "-c", script, "collector", CACHE,
            self.binding["cacheRealPath"], str(self.binding["packages"][APP]["uid"]),
            self.device_root, self.real_root, *args,
        ], cap=cap)

    CACHE_GUARD = (
        'set -e; [ "$(id -u)" = "$3" ]; [ -d "$1" ] && [ -r "$1" ] && [ -x "$1" ] || exit 1; '
        '[ "$(realpath "$1")" = "$2" ]; [ "$(stat -c %u "$1")" = "$3" ]; '
    )
    ROOT_GUARD = CACHE_GUARD + (
        '[ ! -L "$4" ]; [ -d "$4" ]; [ "$(realpath "$4")" = "$5" ]; [ "$(stat -c %u "$4")" = "$3" ]; '
    )
    FILE_GUARD = ROOT_GUARD + (
        'file="$4/$6"; [ ! -L "$file" ]; [ -f "$file" ]; exec 3< "$file"; fd=/proc/self/fd/3; '
        '[ "$(readlink "$fd")" = "$5/$6" ]; [ -f "$fd" ]; [ "$(stat -Lc "%u %h" "$fd")" = "$3 1" ]; '
    )

    def absent(self):
        path, _ = self.private("fresh-cache", self.CACHE_GUARD + '[ ! -e "$4" ]; [ ! -L "$4" ]; printf "ABSENT\\n"')
        require(path.read_bytes() == b"ABSENT\n", "Exact owned nonce cache directory was not proven absent")

    def listing(self, label):
        path, _ = self.private(label, self.ROOT_GUARD + 'find "$4" -mindepth 1 -maxdepth 1 -print0', cap=65536)
        raw = path.read_bytes()
        require(not raw or raw.endswith(b"\x00"), "Incomplete cache inventory")
        prefix = self.device_root.encode() + b"/"
        entries = raw.split(b"\x00")[:-1]
        require(all(entry.startswith(prefix) for entry in entries), "Unexpected cache inventory path")
        names = [os.fsdecode(entry[len(prefix):]) for entry in entries]
        require(len(names) == len(set(names)), "Duplicate cache entry")
        return set(names)

    def capture(self, name, expected_dimensions=None):
        report = name in REPORT_FILES
        require(report or name == "ready.png" or RAW_NAME.fullmatch(name), "Refused unscoped evidence basename")
        cap = MAX_REPORT if report else MAX_PNG
        slot = self.record["artifacts"][name] = {"verified": False}
        meta, _ = self.private("stat-" + name, self.FILE_GUARD + 'stat -Lc %s "$fd"', name)
        size_text = meta.read_bytes()
        require(re.fullmatch(rb"[0-9]{1,10}\n", size_text), "Malformed on-device byte count")
        size = integer(int(size_text), "remote evidence byte count", 1, cap)
        raw, command = self.private("read-" + name, self.FILE_GUARD + 'cat <&3', name, cap=size)
        payload = raw.read_bytes()
        digest = hashlib.sha256(payload).hexdigest()
        require(len(payload) == size, "Binary transfer differs from remote byte count")
        remote, _ = self.private("sha-" + name, self.FILE_GUARD + 'sha256sum <&3', name)
        expected = digest.encode() + rb"[ \t]+-\n"
        require(re.fullmatch(expected, remote.read_bytes()), "Binary transfer differs from remote SHA-256")
        if not report:
            require(expected_dimensions is not None, "Missing report body dimensions for PNG")
            verify_png(payload, expected_dimensions)
        raw.rename(self.root / name)
        command["stdout"] = name
        slot.update(verified=True, bytes=size, sha256=digest)
        return payload if report else None

    def collect(self):
        self.deadline = time.monotonic() + HARVEST_SECONDS
        present = self.listing("cache-entries")
        pngs = {name for name in present if name == "ready.png" or RAW_NAME.fullmatch(name)}
        allowed_reports = present.intersection(REPORT_FILES)
        if present != pngs | allowed_reports or len(pngs) > 17:
            self.record["errors"].append("Unexpected entries or PNG count in owned nonce directory")
        expected = None
        body = None
        observation = None
        for name in REPORT_FILES:
            if name not in present:
                continue
            try:
                payload = self.capture(name)
                if name == "report.json":
                    report = strict_json(payload)
                    fields(report, nonce=self.binding["nonce"])
                    body = dimensions(report)
                    apk = self.binding["packages"]
                    expected, observation = validate_report(report, self.binding["nonce"], apk[APP]["sha256"],
                                                            apk[TESTS]["sha256"], self.binding["sdk"],
                                                            self.binding["fingerprint"])
            except ERRORS as error:
                self.record["errors"].append(name + ": " + str(error))
        for name in sorted(pngs)[:17]:
            try:
                self.capture(name, body)
            except ERRORS as error:
                self.record["errors"].append(name + ": " + str(error))
        require(self.listing("cache-entries-after") == present, "Owned nonce directory changed during collection")
        require(expected is not None and present == expected | {"report.json"},
                "Missing typed report or on-device inventory differs from its actual attempts")
        require(all(self.record["artifacts"][name]["verified"] for name in expected),
                "Missing verified PNG evidence")
        return observation


def execute(binding, raw, binding_sha, static_raw, adb):
    output = local_path(binding["outputParent"])
    require(output.is_dir() and shutil.disk_usage(output).free >= binding["hostEvidenceBytes"],
            "Future host evidence capacity is insufficient")
    root = output / ("worksheet-required-miss-" + binding["nonce"])
    root.mkdir(mode=0o700)
    record = {"selector": SELECTOR, "case": CASE, "bindingSha256": binding_sha, "commands": [], "artifacts": {},
              "errors": [], "dispatchAttempted": False, "junitPass": False, "preserved": False,
              "preservationChecks": {"collection": False, "after": False}}
    collection = Collection(root, record, binding, adb)
    before = None

    def guard(phase):
        challenge = secrets.token_hex(16)
        request = {"schema": 1, "phase": phase, "challenge": challenge, "bindingSha256": binding_sha,
                   "nonce": binding["nonce"], "serial": binding["serial"], "user": 0}
        payload = json_bytes(request)
        (root / (phase + "-guard.request.json")).write_bytes(payload)
        helper = executable(binding["custodyHelper"])
        path, _ = run_command(root, record, phase + "-guard", [helper], GUARD_SECONDS, cap=RECEIPT_LIMIT, request=payload)
        return guard_snapshot(strict_json(path.read_bytes()), challenge, phase, binding, binding_sha)

    try:
        (root / "MAIN-ADMISSION.json").write_bytes(raw)
        (root / "FIXTURE-ADMISSION.json").write_bytes(static_raw)
        before = preservation_witness(guard("before"), binding)
        collection.absent()
        require(json_bytes(preservation_witness(guard("admission"), binding)) == json_bytes(before),
                "Caller, install or protected data changed before dispatch")
        command = ["am", "instrument", "--user", "0", "-w", "-r"]
        for name, value in {**ARGS, "alldocEvidenceNonce": binding["nonce"]}.items():
            command.extend(["-e", name, value])
        record["dispatchAttempted"] = True
        try:
            path, _ = collection.shell("junit", command + [RUNNER], seconds=JUNIT_SECONDS)
            record["junitPass"] = junit_pass(path.read_bytes().decode("utf-8"))
            require(record["junitPass"], "No ordered successful JUnit singleton for the pinned selector")
        except ERRORS as error:
            record["errors"].append("JUnit: " + str(error))
        try:
            collection_snapshot = guard("collection")
            try:
                require(json_bytes(preservation_witness(collection_snapshot, binding)) == json_bytes(before),
                        "Caller, Recents, display, installs or protected data changed")
                record["preservationChecks"]["collection"] = True
            except ERRORS as error:
                record["errors"].append("Collection preservation: " + str(error))
            record["typedObservation"] = collection.collect()
        except ERRORS as error:
            record["errors"].append("Collection: " + str(error))
    except ERRORS as error:
        record["errors"].append("Admission: " + str(error))
    finally:
        if record["dispatchAttempted"]:
            try:
                require(json_bytes(preservation_witness(guard("after"), binding)) == json_bytes(before),
                        "Caller, Recents, display, installs or protected data changed")
                record["preservationChecks"]["after"] = True
            except ERRORS as error:
                record["errors"].append("After: " + str(error))
        record["preserved"] = all(record["preservationChecks"].values())
        record["qualified"] = (record["junitPass"] and "typedObservation" in record and record["preserved"]
                               and not record["errors"])
        (root / "RESULT.json").write_bytes(json_bytes(record))
        with (root / "SHA256SUMS").open("x", encoding="utf-8") as sums:
            for path in sorted(root.iterdir()):
                if path.name != "SHA256SUMS":
                    sums.write(f"{file_sha(path)}  {path.name}\n")
        print(json.dumps({"root": str(root), "qualified": record["qualified"], "errors": record["errors"]}), flush=True)
    return 0 if record["qualified"] else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--admission", type=Path, required=True)
    parser.add_argument("--admission-sha256", required=True)
    parser.add_argument("--fixture-admission", type=Path, required=True)
    args = parser.parse_args()
    try:
        binding, raw = sealed_json(args.admission, args.admission_sha256)
        fixture, static_raw = sealed_json(args.fixture_admission, binding["fixtureReceiptSha256"])
        validate_binding(binding, fixture)
        adb = executable(binding["adb"])
        executable(binding["custodyHelper"])
        return execute(binding, raw, args.admission_sha256, static_raw, adb)
    except ERRORS as error:
        print(f"REFUSED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
