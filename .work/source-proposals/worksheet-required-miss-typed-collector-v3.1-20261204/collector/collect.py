#!/usr/bin/env python3
"""One short worksheet run, independent short read-only harvests, and offline reconciliation."""

import argparse
from contextlib import contextmanager
import fcntl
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
RUN_STAGES = {"before": 7, "nonce": 2, "admission": 7, "junit": 62, "terminal": 7, "manifest": 10, "after": 7}
HARVEST_STAGES = {"before": 7, "batch": 48, "after": 7}
RELEASE_SECONDS = 8
BROKER_SECONDS = 120
HARDWARE_SECONDS = 300
MAX_DEVICE_EVIDENCE_BYTES = 17 * MAX_PNG + 2 * MAX_REPORT
EVIDENCE_BYTES = MAX_DEVICE_EVIDENCE_BYTES + 16 * 1024 * 1024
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
            and 0 < expiry - start <= BROKER_SECONDS and start > 0, "Invalid or overlong native lease")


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
    fields(binding, schema=4, kind="ALLDOC_R4_WORKSHEET_REQUIRED_MISS_QA", admission="MAIN_SEALED_PHYSICAL_SINGLETON",
           sourceCheckpoint=APP_SOURCE_CHECKPOINT, uiLibraryProjection=UI_LIBRARY_PROJECTION,
           canonicalAppAdoptionReceiptSha256=CANONICAL_APP_ADOPTION_SHA256,
           selector=SELECTOR, runner=RUNNER, user=0, displayId=0, cacheDir=CACHE,
           instrumentationArgs=ARGS)
    fields(binding["diagnosticSource"], **SOURCE_PINS)
    fields(binding["fixture"], placement="generated-in-owned-target-cache", name="generated-numeric-10001x12.xlsx",
           sha256=INPUT_SHA, bytes=INPUT_BYTES)
    for key in ("sourceBuildConfigReceiptSha256", "nativeClosureReceiptSha256", "testSourceOverlayReceiptSha256",
                "signJoinSha256", "selectorMetadataSha256", "fixtureReceiptSha256", "resourceAdmissionSha256",
                "timingAdmissionSha256"):
        hex_id(binding[key])
    for key in ("appSourceTree", "testSourceTree"):
        hex_id(binding[key], 40)
    hex_id(binding["nonce"], 32)
    require(hex_id(binding["runId"], 32) != binding["nonce"], "Run ID and device nonce must be distinct")
    require("lease" not in binding and "caller" not in binding, "Run identity cannot carry a reusable lease or caller")
    require(binding["cacheRealPath"] in (CACHE, "/data/data/" + APP + "/cache"), "Unbound canonical target cache")
    require(isinstance(binding["serial"], str) and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", binding["serial"]),
            "Unbound device serial")
    integer(binding["sdk"], "API", 29, 100)
    require(isinstance(binding["fingerprint"], str) and binding["fingerprint"], "Unbound Android fingerprint")
    integer(binding["hostEvidenceBytes"], "host evidence capacity", EVIDENCE_BYTES)
    packages = binding["packages"]
    require(set(packages) == {APP, TESTS}, "Only the admitted APP/TEST pair is supported")
    for name, apk in packages.items():
        fields(apk, debug=True, readerTiming=True)
        for key in ("sha256", "certSha256", "compiledConfigSha256"):
            hex_id(apk[key])
        integer(apk["uid"], "user-0 APK UID", 10000, 99999)
        install_path(apk["path"])
    require(packages[APP]["sha256"] != OLD_APP and packages[APP]["sha256"] != packages[TESTS]["sha256"]
            and packages[APP]["path"] != packages[TESTS]["path"], "Ineligible APP or ambiguous installed pair")
    test = packages[TESTS]
    require(not {"inlinedAppDebug", "inlinedAppReaderTiming"} & test.keys(),
            "Legacy TEST inline booleans cannot supply DEX guard provenance")
    proof = test["appBuildConfigGuards"]
    require(isinstance(proof, dict) and set(proof) == {"className", "classSha256", "DEBUG", "READER_TIMING"},
            "Separate APP BuildConfig proof for DEBUG and READER_TIMING is required")
    fields(proof, className=APP + ".BuildConfig", classSha256=packages[APP]["compiledConfigSha256"])
    for flag in ("DEBUG", "READER_TIMING"):
        evidence = proof[flag]
        require(isinstance(evidence, dict) and set(evidence) == {"value", "access", "dexProofSha256"},
                "Missing exact TEST DEX provenance for " + flag)
        fields(evidence, value=True)
        require(evidence["access"] in ("inlined-true", "getstatic-exact-app"), "Unsupported guard access for " + flag)
        hex_id(evidence["dexProofSha256"])
    fields(binding["nativeRenderer"], mode="normal")
    hex_id(binding["nativeRenderer"]["sha256"])
    for key in ("adb", "custodyHelper"):
        hex_id(binding[key]["sha256"])
    fixture_receipt(receipt, binding)


class StreamOverflow(ValueError):
    def __init__(self, label, stream):
        super().__init__(label + " exceeded " + stream + " bound")
        self.stream = stream


def run_command(root, record, label, args, seconds, cap=READ_LIMIT, request=None):
    """Retain bounded raw stdout/stderr even on a timeout or overflow."""
    require(seconds > 0, "Command deadline expired")
    stdout, stderr = root / (label + ".stdout"), root / (label + ".stderr")
    receipt = {"label": label, "argv": args, "stdout": stdout.name, "stderr": stderr.name, "exitCode": None}
    record["commands"].append(receipt)
    deadline = time.monotonic() + seconds
    require(request is None or len(request) <= 4096, "Guard request exceeds pipe input bound")
    with stdout.open("xb") as out, stderr.open("xb") as err:
        child = subprocess.Popen(args, stdin=subprocess.PIPE if request is not None else subprocess.DEVNULL,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            if request is not None:
                child.stdin.write(request)
                child.stdin.close()
            with selectors.DefaultSelector() as streams:
                streams.register(child.stdout, selectors.EVENT_READ, (out, cap, "stdout"))
                streams.register(child.stderr, selectors.EVENT_READ, (err, READ_LIMIT, "stderr"))
                while streams.get_map():
                    left = deadline - time.monotonic()
                    require(left > 0, label + " exceeded timeout")
                    for event, _ in streams.select(left):
                        block = os.read(event.fd, 65536)
                        if not block:
                            streams.unregister(event.fileobj)
                            continue
                        target, limit, channel = event.data
                        room = limit - target.tell()
                        target.write(block[:room])
                        if len(block) > room:
                            raise StreamOverflow(label, channel)
            receipt["exitCode"] = child.wait(timeout=max(0, deadline - time.monotonic()))
        except BaseException as failure:
            receipt["error"] = str(failure)
            if isinstance(failure, StreamOverflow):
                receipt["overflowStream"] = failure.stream
            if child.poll() is None:
                child.kill()
            receipt["exitCode"] = child.poll()
            receipt["hostTransportInterrupted"] = True
            if isinstance(failure, subprocess.TimeoutExpired):
                raise ValueError(receipt["error"]) from failure
            raise
        finally:
            for pipe in (child.stdin, child.stdout, child.stderr):
                if pipe is not None:
                    pipe.close()
            receipt["elapsedMs"] = round((time.monotonic() - (deadline - seconds)) * 1000, 3)
    require(receipt["exitCode"] == 0 and stderr.stat().st_size == 0, label + " failed transport")
    return stdout, receipt


def guard_snapshot(snapshot, request, binding, turn):
    fields(snapshot, kind="ALLDOC_WORKSHEET_V3_MAIN_GUARD", **request)
    lease = snapshot["lease"]
    require(isinstance(lease, dict) and set(lease) == set(turn["lease"]) | {"state", "remainingMs"},
            "Unexpected live lease fields")
    fields(lease, state="ACTIVE_LEASE", **turn["lease"])
    integer(lease["remainingMs"], "live lease reserve", 1, BROKER_SECONDS * 1000)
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
    if request["phase"] == "admission":
        watchdog = snapshot["watchdog"]
        fields(watchdog, armed=True, independent=True, authority="Main", dispatchId=binding["runId"],
               turnId=turn["turnId"], lease=turn["lease"], planSha256=turn["watchdogPlanSha256"],
               dispatchBudgetMs=62000, terminalBudgetMs=7000, releaseReserveMs=8000)
        hex_id(watchdog["readinessReceiptSha256"])
    if request["phase"] in ("terminal", "after") or turn["purpose"] == "harvest":
        fields(snapshot, scopedCacheWritesQuiescent=True)
    if request["phase"] == "terminal":
        require(snapshot["terminalAction"] in ("already-quiescent", "owned-cancellation"), "Unproven run termination")
        hex_id(snapshot["terminalReceiptSha256"])
    if request["phase"] == "after":
        fields(snapshot, scopedCacheReadsIdle=True)
    return snapshot


def preservation_witness(snapshot, turn):
    scene = snapshot["scene"]
    caller = turn["caller"]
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


def require_on_time(deadline, stage):
    require(time.monotonic() <= deadline, stage + " exceeded its host deadline")


class TurnClock:
    """Bound every operation by a step cap and the absolute end of its phone turn."""

    def __init__(self, purpose, clock=time.monotonic):
        self.clock = clock
        self.started = clock()
        self.stages = RUN_STAGES if purpose == "run" else HARVEST_STAGES
        elapsed = 0
        self.cutoffs = {}
        for stage, cap in self.stages.items():
            elapsed += cap
            self.cutoffs[stage] = self.started + elapsed
        self.release_by = self.started + elapsed + RELEASE_SECONDS
        require(elapsed + RELEASE_SECONDS <= BROKER_SECONDS < HARDWARE_SECONDS, "Overlong phone-turn schedule")

    def deadline(self, phase):
        deadline = min(self.clock() + self.stages[phase], self.cutoffs[phase])
        require(deadline > self.clock(), phase + " has no remaining time")
        return deadline

    def admit_lease(self, request_started, remaining_ms):
        # The fresh lease sample is taken after invocation. Measuring from invocation
        # gives a conservative lower bound on the expiry without comparing wall clocks.
        require(request_started + remaining_ms / 1000 >= self.release_by,
                "Exact live lease cannot cover the remaining turn and release reserve")


def evidence_name(name):
    return isinstance(name, str) and (name in (*REPORT_FILES, "ready.png") or RAW_NAME.fullmatch(name) is not None)


def evidence_cap(name):
    return MAX_REPORT if name in REPORT_FILES else MAX_PNG


def validate_timing(timing, binding):
    fields(timing, schema=1, kind="ALLDOC_WORKSHEET_V3_MEASURED_TURN_ADMISSION",
           status="MAIN_ADMITTED_MEASURED", serial=binding["serial"], sdk=binding["sdk"],
           fingerprint=binding["fingerprint"], adbSha256=binding["adb"]["sha256"],
           helperSha256=binding["custodyHelper"]["sha256"], fixtureReceiptSha256=binding["fixtureReceiptSha256"],
           packageHashes={name: apk["sha256"] for name, apk in binding["packages"].items()},
           brokerMaxSeconds=BROKER_SECONDS, hardwareMaxSeconds=HARDWARE_SECONDS, authoredTestTimeoutMs=55000,
           fixtureDeadlineMs=42000, exactCancellationQualified=True, ordinaryReleaseQualified=True)
    bounds = timing["measuredBoundsMs"]
    for key, ceiling in {
        "fullGuard": 7000, "nonceProbe": 2000, "junitOutsideAuthoredTimeout": 7000,
        "terminalOrOwnedCancellation": 7000, "manifestSweep": 10000, "readOnlyBatch": 48000, "exactRelease": 8000,
    }.items():
        integer(bounds[key], key, 1, ceiling)
    integer(timing["manifestBytesCovered"], "measured manifest bytes", MAX_DEVICE_EVIDENCE_BYTES)
    integer(timing["batchBytesCovered"], "measured harvest bytes", 1, 4 * MAX_REPORT)
    for key in ("guardTraceSha256", "junitEnvelopeSha256", "cancellationTraceSha256", "manifestTraceSha256",
                "batchTraceSha256", "releaseTraceSha256"):
        hex_id(timing[key])


def validate_turn(turn, purpose, binding, binding_sha, original=None, run_sha=None, release_sha=None, released_at=None):
    fields(turn, schema=1, kind="ALLDOC_WORKSHEET_V3_MAIN_TURN", purpose=purpose, bindingSha256=binding_sha,
           runId=binding["runId"], nonce=binding["nonce"], serial=binding["serial"], timingAdmissionSha256=binding["timingAdmissionSha256"])
    hex_id(turn["turnId"], 32)
    lease_identity(turn["lease"])
    caller_binding(turn["caller"])
    if purpose == "harvest":
        fields(turn, runReceiptSha256=run_sha, runReleaseSha256=release_sha, manifestSha256=original["manifestSha256"])
        require(turn["lease"] != original["lease"] and turn["turnId"] != original["turnId"],
                "Harvest requires a fresh lease and turn ID")
        require(turn["lease"]["startedAt"] >= released_at, "Harvest lease started before the run release")
        names = turn["files"]
        require(isinstance(names, list) and 1 <= len(names) <= 4 and all(evidence_name(name) for name in names)
                and names == sorted(set(names)) and set(names) <= set(original["manifest"]),
                "Harvest batch is outside the anchored manifest")
        require(isinstance(turn["priorReleases"], dict), "Harvest requires the exact prior-release ledger")
    else:
        hex_id(turn["watchdogPlanSha256"])
        require("files" not in turn and "runReceiptSha256" not in turn, "Run admission cannot request a harvest")


def release_receipt(release, result, result_sha):
    fields(release, schema=1, kind="ALLDOC_WORKSHEET_V3_EXACT_RELEASE", runId=result["runId"],
           turnId=result["turnId"], turnPurpose=result["purpose"], turnAdmissionSha256=result["turnAdmissionSha256"],
           phaseReceiptSha256=result_sha, lease=result["lease"], exactReleased=True)
    hex_id(release["brokerReleaseReceiptSha256"])
    released = release["releasedAt"]
    require(type(released) in (int, float) and math.isfinite(released)
            and result["lease"]["startedAt"] <= released < result["lease"]["expiresAt"],
            "No exact release inside the original lease")
    return released


def manifest_digest(manifest):
    return hashlib.sha256(json_bytes(manifest)).hexdigest()


def parse_manifest(payload):
    """Parse the bounded before/after inventories and on-device byte/SHA rows."""
    require(payload.endswith(b"\x00"), "Incomplete scoped device inventory")
    before, after, files = set(), set(), {}
    last_phase = b"B"
    for row in payload.split(b"\x00")[:-1]:
        parts = row.split(b"\t")
        kind = parts[0]
        require(kind in (b"B", b"F", b"A") and (last_phase != b"A" or kind == b"A"),
                "Invalid scoped manifest ordering")
        last_phase = kind
        require(len(parts) == (4 if kind == b"F" else 2), "Malformed scoped inventory record")
        name = parts[1].decode("ascii")
        require(evidence_name(name), "Unexpected or unscoped cache entry")
        if kind == b"F":
            require(name in before and name not in files and re.fullmatch(rb"[0-9]{1,10}", parts[2]),
                    "Missing, duplicate or malformed scoped size entry")
            files[name] = {"bytes": integer(int(parts[2]), "evidence bytes", 1, evidence_cap(name)),
                           "sha256": hex_id(parts[3].decode("ascii"))}
        else:
            inventory = before if kind == b"B" else after
            require(name not in inventory, "Duplicate cache inventory entry")
            inventory.add(name)
    require(before and before == after == set(files), "Scoped manifest changed or is incomplete")
    require(len(before - set(REPORT_FILES)) <= 17, "Too many PNGs in owned cache")
    return files


class IntegrityError(ValueError):
    """An exact anchored file or inventory failed identity verification."""


class ScopedDevice:
    CACHE_GUARD = (
        'set -e; mismatch() { printf "ALLDOC_V3_SCOPE_MISMATCH\\n" >&2; exit 91; }; '
        '[ "$(id -u)" = "$3" ] || mismatch; '
        '[ -d "$1" ] && [ -r "$1" ] && [ -x "$1" ] || mismatch; '
        '[ "$(realpath "$1")" = "$2" ] && [ "$(stat -c %u "$1")" = "$3" ] || mismatch; '
    )
    ROOT_GUARD = CACHE_GUARD + (
        '[ ! -L "$4" ] && [ -d "$4" ] && [ "$(realpath "$4")" = "$5" ] '
        '&& [ "$(stat -c %u "$4")" = "$3" ] || mismatch; '
    )
    OPEN_LEAF = (
        'file="$4/$name"; [ ! -L "$file" ] && [ -f "$file" ] || mismatch; '
        'exec 3< "$file" || mismatch; fd=/proc/self/fd/3; '
        '[ "$(readlink "$fd")" = "$5/$name" ] && [ -f "$fd" ] '
        '&& [ "$(stat -Lc "%u %h" "$fd")" = "$3 1" ] || mismatch; '
    )
    EACH_LEAF = ('for file in "$4"/* "$4"/.[!.]* "$4"/..?*; do '
                 'if [ ! -e "$file" ] && [ ! -L "$file" ]; then continue; fi; name=${file##*/}; ')
    MANIFEST_SCRIPT = (
        ROOT_GUARD + 'pngs=0; ' + EACH_LEAF + 'printf "B\\t%s\\0" "$name"; '
        'case "$name" in report.json|report.json.part) cap=' + str(MAX_REPORT) + ';; '
        'ready.png|miss-[0-7]-raw.png|miss-[0-7]-rejected.png|revisit-[0-7]-raw.png|revisit-[0-7]-rejected.png) '
        'pngs=$((pngs + 1)); [ "$pngs" -le 17 ]; cap=' + str(MAX_PNG) + ';; *) continue;; esac; '
        + OPEN_LEAF +
        'size=$(stat -Lc %s "$fd"); [ "$size" -gt 0 ]; [ "$size" -le "$cap" ]; '
        'hash=$(sha256sum <&3); '
        '[ "$(stat -Lc %s "$fd")" = "$size" ]; printf "F\\t%s\\t%s\\t%s\\0" "$name" "$size" "${hash%% *}"; '
        'exec 3<&-; done; ' + EACH_LEAF + 'printf "A\\t%s\\0" "$name"; done'
    )

    def __init__(self, root, record, binding, adb):
        self.root = root
        self.record = record
        self.binding = binding
        self.adb = [adb, "-H", "127.0.0.1", "-P", "5037", "-s", binding["serial"]]
        suffix = "/worksheet-physical-" + binding["nonce"]
        self.remote_root = CACHE + suffix
        self.real_root = binding["cacheRealPath"] + suffix

    def shell(self, label, argv, deadline, cap=READ_LIMIT):
        return run_command(self.root, self.record, label, self.adb + ["shell", "-T", shlex.join(argv)],
                           deadline - time.monotonic(), cap)

    def private(self, label, script, deadline, *args, cap=READ_LIMIT):
        try:
            return self.shell(label, ["run-as", APP, "--user", "0", "sh", "-c", script, "collector", CACHE,
                              self.binding["cacheRealPath"], str(self.binding["packages"][APP]["uid"]),
                              self.remote_root, self.real_root, *args], deadline, cap)[0]
        except ERRORS as error:
            stderr = self.root / (label + ".stderr")
            if stderr.is_file() and b"ALLDOC_V3_SCOPE_MISMATCH" in stderr.read_bytes().splitlines():
                raise IntegrityError("Scope or descriptor witness changed during " + label) from error
            raise

    def absent(self, deadline):
        path = self.private("fresh-cache", self.CACHE_GUARD + '[ ! -e "$4" ]; [ ! -L "$4" ]; printf "ABSENT\\n"', deadline)
        require(path.read_bytes() == b"ABSENT\n", "Owned nonce directory was not proven absent")
        require_on_time(deadline, "Nonce probe")

    def seal(self, deadline):
        path = self.private("sealed-manifest", self.MANIFEST_SCRIPT, deadline, cap=RECEIPT_LIMIT)
        manifest = parse_manifest(path.read_bytes())
        require_on_time(deadline, "Run manifest verification")
        return manifest

    def assert_listing(self, label, expected, deadline):
        missing = 'if [ ! -e "$4" ] && [ ! -L "$4" ]; then printf "MISSING\\0"; exit 0; fi; '
        path = self.private(label, self.CACHE_GUARD + missing + self.ROOT_GUARD
                            + self.EACH_LEAF + 'printf "%s\\0" "$name"; done',
                            deadline, cap=RECEIPT_LIMIT)
        data = path.read_bytes()
        entries = data.split(b"\x00")[:-1]
        if not data.endswith(b"\x00") or len(entries) != len(expected) or set(entries) != {n.encode() for n in expected}:
            raise IntegrityError("Current nonce inventory differs from the anchored manifest")
        require_on_time(deadline, "Nonce inventory verification")

    def copy_anchored(self, name, anchored, deadline):
        require(evidence_name(name), "Refused unscoped basename")
        opened = self.ROOT_GUARD + 'name="$6"; ' + self.OPEN_LEAF
        size = anchored["bytes"]
        meta = self.private("size-" + name, opened + 'stat -Lc %s "$fd"', deadline, name)
        if meta.read_bytes() != f"{size}\n".encode():
            raise IntegrityError(name + " differs from the anchored byte count")
        try:
            raw = self.private("read-" + name, opened + 'cat <&3', deadline, name, cap=size)
        except StreamOverflow as error:
            if error.stream == "stdout":
                raise IntegrityError(name + " exceeded its anchored byte count") from error
            raise
        digest = file_sha(raw)
        if raw.stat().st_size != size or digest != anchored["sha256"]:
            raise IntegrityError(name + " differs from the anchored SHA-256 or byte count")
        sha = self.private("sha-" + name, opened + 'sha256sum <&3', deadline, name)
        if not re.fullmatch(digest.encode() + rb"[ \t]+-\n", sha.read_bytes()):
            raise IntegrityError(name + " differs from independent remote SHA-256")
        require_on_time(deadline, "Anchored transfer verification")
        return {"stream": raw.name, "bytes": size, "sha256": digest}


@contextmanager
def locked_run(root):
    fd = os.open(root / ".turn.lock", os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def put_json(path, value):
    with path.open("xb") as target:
        target.write(json_bytes(value))


def start_record(purpose, binding, binding_sha, turn, turn_sha):
    return {
        "schema": 1, "kind": "ALLDOC_WORKSHEET_V3_PHASE_RECEIPT", "purpose": purpose,
        "runId": binding["runId"], "nonce": binding["nonce"], "bindingSha256": binding_sha,
        "turnId": turn["turnId"], "turnAdmissionSha256": turn_sha, "lease": turn["lease"],
        "commands": [], "errors": [], "preserved": False,
    }


class BriefTurn:
    def __init__(self, root, record, binding, turn, adb, helper):
        self.root = root
        self.record = record
        self.binding = binding
        self.turn = turn
        self.helper = helper
        self.device = ScopedDevice(root, record, binding, adb)
        self.clock = TurnClock(turn["purpose"])
        self.guard_deadlines = {}

    def guard(self, phase, **details):
        deadline = self.clock.deadline(phase)
        self.guard_deadlines[phase] = deadline
        request = {
            "schema": 2, "phase": phase, "challenge": secrets.token_hex(16), "purpose": self.turn["purpose"],
            "bindingSha256": self.record["bindingSha256"], "turnAdmissionSha256": self.record["turnAdmissionSha256"],
            "runId": self.binding["runId"], "nonce": self.binding["nonce"], "turnId": self.turn["turnId"],
            "serial": self.binding["serial"], "user": 0,
            "minimumRemainingMs": math.ceil((self.clock.release_by - time.monotonic()) * 1000), **details,
        }
        put_json(self.root / (phase + "-guard.request.json"), request)
        sent_at = time.monotonic()
        path, _ = run_command(self.root, self.record, phase + "-guard", [self.helper],
                              deadline - sent_at, cap=RECEIPT_LIMIT, request=json_bytes(request))
        snapshot = guard_snapshot(strict_json(path.read_bytes()), request, self.binding, self.turn)
        self.clock.admit_lease(sent_at, snapshot["lease"]["remainingMs"])
        require_on_time(deadline, phase + " guard")
        return snapshot

    def witness(self, phase, **details):
        witness = preservation_witness(self.guard(phase, **details), self.turn)
        require_on_time(self.guard_deadlines[phase], phase + " preservation")
        return witness

    def check_after(self, before):
        try:
            require(json_bytes(self.witness("after")) == json_bytes(before), "Turn caller, data, Recents or install changed")
            require_on_time(self.guard_deadlines["after"], "Final preservation")
            self.record["preserved"] = True
        except ERRORS as error:
            self.record["errors"].append("After: " + str(error))


def run_turn(root, binding, binding_sha, static_raw, binding_raw, turn, turn_sha, turn_raw, adb, helper):
    root.mkdir(mode=0o700)  # Consumes the run ID before any external action.
    with locked_run(root):
        record = start_record("run", binding, binding_sha, turn, turn_sha)
        record.update(dispatchAttempted=False, junitSingletonObserved=False, terminalAction=None,
                      terminalPreserved=False, manifest={})
        (root / "MAIN-ADMISSION.json").write_bytes(binding_raw)
        (root / "FIXTURE-ADMISSION.json").write_bytes(static_raw)
        (root / "RUN-TURN-ADMISSION.json").write_bytes(turn_raw)
        agent = BriefTurn(root, record, binding, turn, adb, helper)
        before = None
        try:
            before = agent.witness("before")
            agent.device.absent(agent.clock.deadline("nonce"))
            admission = agent.guard("admission", dispatchId=binding["runId"], watchdogPlanSha256=turn["watchdogPlanSha256"])
            require(json_bytes(preservation_witness(admission, turn)) == json_bytes(before),
                    "Predispatch preservation witness changed")
            require_on_time(agent.guard_deadlines["admission"], "Predispatch preservation")
            record["watchdogReadinessSha256"] = admission["watchdog"]["readinessReceiptSha256"]
            command = ["am", "instrument", "--user", "0", "-w", "-r"]
            for name, value in {**ARGS, "alldocEvidenceNonce": binding["nonce"]}.items():
                command.extend(["-e", name, value])
            deadline = agent.clock.deadline("junit")
            record["dispatchAttempted"] = True
            try:
                path, _ = agent.device.shell("junit", command + [RUNNER], deadline)
                data = path.read_bytes()
                record["junitStream"] = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                require(junit_pass(data.decode("utf-8")), "No ordered successful JUnit singleton")
                require_on_time(deadline, "JUnit verification")
                record["junitSingletonObserved"] = True
            except ERRORS as error:
                record["errors"].append("JUnit: " + str(error))
            finally:
                # Killing a local transport alone gives no remote termination or release proof.
                try:
                    terminal = agent.guard("terminal", dispatchId=binding["runId"], selector=SELECTOR, runner=RUNNER,
                                           junitSingletonObserved=record["junitSingletonObserved"])
                    record["terminalAction"] = terminal["terminalAction"]
                    if record["terminalAction"] != "already-quiescent":
                        record["errors"].append("Run required exact owned cancellation")
                    require(json_bytes(preservation_witness(terminal, turn)) == json_bytes(before),
                            "Terminal caller, data, Recents or install changed")
                    require_on_time(agent.guard_deadlines["terminal"], "Terminal preservation")
                    record["terminalPreserved"] = True
                except ERRORS as error:
                    record["errors"].append("Terminal: " + str(error))
            if record["terminalAction"]:
                try:
                    deadline = agent.clock.deadline("manifest")
                    manifest = agent.device.seal(deadline)
                    digest = manifest_digest(manifest)
                    require_on_time(deadline, "Run manifest commitment")
                    record.update(manifest=manifest, manifestSha256=digest)
                except ERRORS as error:
                    record["errors"].append("Run manifest: " + str(error))
        except ERRORS as error:
            record["errors"].append("Run: " + str(error))
        finally:
            if before is not None:
                agent.check_after(before)
            put_json(root / "RUN.json", record)
    return record


def validate_phase(result, purpose, binding, binding_sha):
    fields(result, schema=1, kind="ALLDOC_WORKSHEET_V3_PHASE_RECEIPT", purpose=purpose,
           runId=binding["runId"], nonce=binding["nonce"], bindingSha256=binding_sha)
    hex_id(result["turnId"], 32)
    hex_id(result["turnAdmissionSha256"])
    lease_identity(result["lease"])


def load_original(root, binding, binding_sha, run_sha, run_release, run_release_sha):
    original, _ = sealed_json(root / "RUN.json", run_sha)
    validate_phase(original, "run", binding, binding_sha)
    require(original["dispatchAttempted"] is True and original["terminalAction"] in ("already-quiescent", "owned-cancellation")
            and original["manifest"], "Run has no anchored nonce manifest")
    hex_id(original["watchdogReadinessSha256"])
    require(original["manifestSha256"] == manifest_digest(original["manifest"]), "Run manifest digest differs")
    for name, entry in original["manifest"].items():
        require(evidence_name(name), "Run manifest has an unscoped basename")
        integer(entry["bytes"], "anchored file bytes", 1, evidence_cap(name))
        hex_id(entry["sha256"])
    require(len(set(original["manifest"]) - set(REPORT_FILES)) <= 17, "Run manifest PNG bound exceeded")
    release, _ = sealed_json(run_release, run_release_sha)
    original_turn, _ = sealed_json(root / "RUN-TURN-ADMISSION.json", original["turnAdmissionSha256"])
    validate_turn(original_turn, "run", binding, binding_sha)
    fields(original, turnId=original_turn["turnId"], lease=original_turn["lease"])
    return original, release_receipt(release, original, run_sha)


def audit_dirs(root):
    turns = {}
    for path in root.glob("harvest-*"):
        turn_id = hex_id(path.name.removeprefix("harvest-"), 32)
        require(local_path(path).is_dir(), "Expected a local harvest directory")
        turns[turn_id] = path
    return turns


def lease_key(lease):
    lease_identity(lease)
    return lease["actor"], lease["wireSha256"], lease["startedAt"], lease["expiresAt"]


def known_harvests(root, expected, binding, binding_sha, original, run_sha, release_sha, released_at):
    turns = audit_dirs(root)
    require(set(turns) == set(expected), "Every attempted harvest needs a pinned result and exact release")
    earlier = []
    for turn_id, path in sorted(turns.items()):
        pins = expected[turn_id]
        result, _ = sealed_json(path / "HARVEST.json", pins["resultSha256"])
        release, _ = sealed_json(pins["releasePath"], pins["releaseSha256"])
        validate_phase(result, "harvest", binding, binding_sha)
        fields(result, turnId=turn_id, runReceiptSha256=run_sha, runReleaseSha256=release_sha,
               manifestSha256=original["manifestSha256"])
        turn, _ = sealed_json(path / "HARVEST-TURN-ADMISSION.json", result["turnAdmissionSha256"])
        validate_turn(turn, "harvest", binding, binding_sha, original, run_sha, release_sha, released_at)
        fields(turn, turnId=turn_id)
        fields(result, lease=turn["lease"], requestedFiles=turn["files"])
        closed_at = release_receipt(release, result, pins["resultSha256"])
        earlier.append((path, result, closed_at, turn["priorReleases"]))
    earlier.sort(key=lambda item: item[1]["lease"]["startedAt"])
    occupied_until = released_at
    seen = {lease_key(original["lease"])}
    preceding = {}
    for _, result, closed_at, prior in earlier:
        key = lease_key(result["lease"])
        require(key not in seen and result["lease"]["startedAt"] >= occupied_until,
                "Phone turns overlap an earlier exact release or reuse a claim")
        require(set(prior) == set(preceding), "Historical prior-release ledger has omitted or extra turns")
        for turn_id, pins in preceding.items():
            fields(prior[turn_id], resultSha256=pins["resultSha256"], releaseSha256=pins["releaseSha256"])
        preceding[result["turnId"]] = expected[result["turnId"]]
        seen.add(key)
        occupied_until = closed_at
    return [(path, result, closed_at) for path, result, closed_at, _ in earlier], occupied_until


def harvest_turn(root, binding, binding_sha, turn, turn_sha, turn_raw, original, run_sha, release_sha, released_at,
                 timing, adb, helper):
    manifest = original["manifest"]
    names = turn["files"]
    require(sum(manifest[name]["bytes"] for name in names) <= timing["batchBytesCovered"],
            "Batch exceeds measured read-only envelope")
    with locked_run(root):
        earlier, until = known_harvests(root, turn["priorReleases"], binding, binding_sha, original, run_sha,
                                       release_sha, released_at)
        require(turn["lease"]["startedAt"] >= until and all(
            lease_key(record["lease"]) != lease_key(turn["lease"]) for _, record, _ in earlier),
            "New harvest lease overlaps a prior turn or reuses its claim")
        stage = root / ("harvest-" + turn["turnId"])
        stage.mkdir(mode=0o700)
        record = start_record("harvest", binding, binding_sha, turn, turn_sha)
        record.update(runReceiptSha256=run_sha, runReleaseSha256=release_sha, manifestSha256=original["manifestSha256"],
                      requestedFiles=names, artifacts={}, integrityFailed=False, inventoryVerified=False)
        (stage / "HARVEST-TURN-ADMISSION.json").write_bytes(turn_raw)
        agent = BriefTurn(stage, record, binding, turn, adb, helper)
        before = None
        try:
            before = agent.witness("before")
            deadline = agent.clock.deadline("batch")
            agent.device.assert_listing("entries-before", manifest, deadline)
            try:
                for name in names:
                    record["artifacts"][name] = agent.device.copy_anchored(name, manifest[name], deadline)
            except IntegrityError:
                record["integrityFailed"] = True
                raise
            finally:
                agent.device.assert_listing("entries-after", manifest, deadline)
                record["inventoryVerified"] = True
        except IntegrityError as error:
            record["integrityFailed"] = True
            record["errors"].append("Integrity: " + str(error))
        except ERRORS as error:
            record["errors"].append("Harvest: " + str(error))
        finally:
            if before is not None:
                agent.check_after(before)
            put_json(stage / "HARVEST.json", record)
    return record


def pinned_stream(path, entry):
    path = local_path(path)
    require(path.is_file() and path.stat().st_size == entry["bytes"], "Retained stream length changed")
    with path.open("rb") as source:
        data = source.read(entry["bytes"] + 1)
    require(len(data) == entry["bytes"] and hashlib.sha256(data).hexdigest() == entry["sha256"],
            "Retained stream SHA-256 changed")
    return data


def reconcile(root, binding, binding_sha, original, run_sha, release_sha, released_at, index, index_sha):
    fields(index, schema=1, kind="ALLDOC_WORKSHEET_V3_MAIN_RECONCILIATION", runId=binding["runId"],
           bindingSha256=binding_sha, runReceiptSha256=run_sha, runReleaseSha256=release_sha)
    report = {"schema": 1, "runId": binding["runId"], "bindingSha256": binding_sha,
              "runReceiptSha256": run_sha, "indexSha256": index_sha, "diagnosticVerified": False, "errors": []}
    with locked_run(root):
        try:
            earlier, _ = known_harvests(root, index["harvestTurns"], binding, binding_sha, original, run_sha,
                                        release_sha, released_at)
            paths = {}
            report["harvestErrors"] = {}
            for path, result, _ in earlier:
                fields(result, preserved=True, integrityFailed=False)
                report["harvestErrors"][result["turnId"]] = result["errors"]
                require(set(result["artifacts"]) <= set(result["requestedFiles"]), "Harvest reports an unadmitted artifact")
                require(type(result["inventoryVerified"]) is bool, "Missing harvest inventory outcome")
                if not result["inventoryVerified"]:
                    continue
                for name, artifact in result["artifacts"].items():
                    anchor = original["manifest"][name]
                    fields(artifact, stream="read-" + name + ".stdout", **anchor)
                    paths.setdefault(name, []).append(path / artifact["stream"])
            fields(original, junitSingletonObserved=True, preserved=True, terminalPreserved=True,
                   terminalAction="already-quiescent", errors=[])
            integer(original["junitStream"]["bytes"], "JUnit bytes", 1, READ_LIMIT)
            junit = pinned_stream(root / "junit.stdout", original["junitStream"])
            require(junit_pass(junit.decode("utf-8")) and (root / "junit.stderr").stat().st_size == 0,
                    "Retained singleton JUnit evidence failed")
            manifest = original["manifest"]
            require(set(paths) == set(manifest) and "report.json" in paths and "report.json.part" not in paths,
                    "Complete anchored report and PNG bytes have not been recovered")
            apk = binding["packages"]
            typed = strict_json(pinned_stream(paths["report.json"][0], manifest["report.json"]))
            pngs, observation = validate_report(typed, binding["nonce"], apk[APP]["sha256"], apk[TESTS]["sha256"],
                                               binding["sdk"], binding["fingerprint"])
            require(set(manifest) == pngs | {"report.json"}, "Run manifest differs from the typed attempt PNG set")
            body = dimensions(typed)
            for name, retained in sorted(paths.items()):
                for path in retained:
                    data = pinned_stream(path, manifest[name])
                    if name in pngs:
                        verify_png(data, body)
            report.update(diagnosticVerified=True, observation=observation, artifacts=manifest)
        except ERRORS as error:
            report["errors"].append(str(error))
        put_json(root / ("FINAL-" + index_sha + ".json"), report)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--admission", type=Path, required=True)
    parser.add_argument("--admission-sha256", required=True)
    parser.add_argument("--fixture-admission", type=Path, required=True)
    parser.add_argument("--timing-admission", type=Path, required=True)
    commands = parser.add_subparsers(dest="mode", required=True)
    commands.add_parser("check", help="Validate static bindings offline")
    run = commands.add_parser("run", help="One ordinary phone turn, pending release and harvest")
    harvest = commands.add_parser("harvest", help="One independent read-only phone turn")
    final = commands.add_parser("finalize", help="Reconcile all released evidence offline")
    for command in (run, harvest):
        command.add_argument("--turn", type=Path, required=True)
        command.add_argument("--turn-sha256", required=True)
    for command in (harvest, final):
        command.add_argument("--run-sha256", required=True)
        command.add_argument("--run-release", type=Path, required=True)
        command.add_argument("--run-release-sha256", required=True)
    final.add_argument("--index", type=Path, required=True)
    final.add_argument("--index-sha256", required=True)
    args = parser.parse_args()
    try:
        binding, raw = sealed_json(args.admission, args.admission_sha256)
        fixture, static_raw = sealed_json(args.fixture_admission, binding["fixtureReceiptSha256"])
        validate_binding(binding, fixture)
        timing, _ = sealed_json(args.timing_admission, binding["timingAdmissionSha256"])
        validate_timing(timing, binding)
        if args.mode == "check":
            print(json.dumps({"staticBindingsValid": True, "runTurnSeconds": sum(RUN_STAGES.values()) + RELEASE_SECONDS,
                              "harvestTurnSeconds": sum(HARVEST_STAGES.values()) + RELEASE_SECONDS}))
            return 0
        output = local_path(binding["outputParent"])
        require(output.is_dir(), "Expected a local output directory")
        root = output / ("worksheet-required-miss-v3-" + binding["runId"])
        if args.mode == "run":
            turn, turn_raw = sealed_json(args.turn, args.turn_sha256)
            validate_turn(turn, "run", binding, args.admission_sha256)
            require(shutil.disk_usage(output).free >= binding["hostEvidenceBytes"], "Insufficient reserved evidence storage")
            adb, helper = executable(binding["adb"]), executable(binding["custodyHelper"])
            result = run_turn(root, binding, args.admission_sha256, static_raw, raw, turn, args.turn_sha256, turn_raw, adb, helper)
        else:
            root = local_path(root)
            original, released_at = load_original(root, binding, args.admission_sha256, args.run_sha256,
                                                  args.run_release, args.run_release_sha256)
            if args.mode == "harvest":
                turn, turn_raw = sealed_json(args.turn, args.turn_sha256)
                validate_turn(turn, "harvest", binding, args.admission_sha256, original, args.run_sha256,
                              args.run_release_sha256, released_at)
                adb, helper = executable(binding["adb"]), executable(binding["custodyHelper"])
                result = harvest_turn(root, binding, args.admission_sha256, turn, args.turn_sha256, turn_raw,
                                      original, args.run_sha256, args.run_release_sha256, released_at, timing, adb, helper)
            else:
                index, _ = sealed_json(args.index, args.index_sha256)
                result = reconcile(root, binding, args.admission_sha256, original, args.run_sha256,
                                   args.run_release_sha256, released_at, index, args.index_sha256)
        print(json.dumps({"mode": args.mode, "root": str(root), "diagnosticVerified": result.get("diagnosticVerified", False),
                          "errors": result["errors"]}), flush=True)
        return 1 if result["errors"] else 0
    except ERRORS as error:
        print(f"REFUSED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
