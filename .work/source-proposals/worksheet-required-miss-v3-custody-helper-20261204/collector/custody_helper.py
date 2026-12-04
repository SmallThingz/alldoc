#!/usr/bin/python3 -I
"""Read-only, per-turn Main custody witness for the exact V3 collector."""

from contextlib import ExitStack, contextmanager
import hashlib
import json
import math
import os
from pathlib import Path
import re
import selectors
import shlex
import signal
import stat
import subprocess
import sys
import time
from types import ModuleType


COLLECT_SHA = "31fcb71e050c1ad4f72f2bbe2995e55868472aed083a778b211d4725a32b10f1"
REPORT_SHA = "d78efd67531ff3b255d8a2eddb03a24cc42fbb8fb5a6d0a7bffead943cbbe41d"
# Read-only scene, package and broker patterns from current39 run.py:
# 4b680c4c73e424c1d785ec819c7f7c6ab12c5705b9b9a393caf7180897483c3b
APP = "app.smallthingz.alldoc"
TEST = APP + ".test"
BROKER_REQUEST = b'{"action":"read","topic":"device/phone","limit":1}\n'
GUARD_NS = 6_800_000_000
RECEIPT_LIMIT = 65536
SOURCE_LIMIT = 1024 * 1024
EXEC_LIMIT = 64 * 1024 * 1024
DEVICE_LIMIT = 2 * 1024 * 1024
MAX_PROTECTED_FILES = 1024
BOOT_ID = Path("/proc/sys/kernel/random/boot_id")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def exact_keys(value, keys):
    require(type(value) is dict and set(value) == set(keys), "Unexpected object shape")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def hex_id(value, width=64):
    require(type(value) is str and re.fullmatch(rf"[0-9a-f]{{{width}}}", value), "Invalid hex identity")
    return value


def number(value, low, high):
    require(type(value) is int and low <= value <= high, "Integer outside bounds")
    return value


def compact(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def strict_json(raw):
    def pairs(items):
        row = {}
        for key, value in items:
            require(key not in row, "Duplicate JSON member")
            row[key] = value
        return row

    def finite(value):
        value = float(value)
        require(math.isfinite(value), "Nonfinite JSON number")
        return value

    return json.loads(raw.decode("utf-8"), object_pairs_hook=pairs, parse_float=finite, parse_constant=finite)


def local_path(value):
    require(type(value) is str, "Expected local path")
    path = Path(value)
    require(path.is_absolute() and str(path.resolve(strict=True)) == value, "Expected canonical local path")
    return path


def file_stamp(info):
    return (info.st_dev, info.st_ino, info.st_mode, info.st_uid, info.st_size,
            info.st_mtime_ns, info.st_ctime_ns)


@contextmanager
def local_file(path, limit, main_owned=False, allow_empty=False):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and (0 if allow_empty else 1) <= info.st_size <= limit,
                "Unbounded local file")
        if main_owned:
            require(info.st_uid == os.geteuid() and info.st_mode & 0o022 == 0,
                    "Expected a Main-owned local receipt")
        yield stream, info


def read_local(path, limit, main_owned=False, allow_empty=False):
    with local_file(path, limit, main_owned, allow_empty) as (stream, info):
        raw = stream.read(limit + 1)
        require(len(raw) == info.st_size and file_stamp(os.fstat(stream.fileno())) == file_stamp(info),
                "Local file changed during read")
        return raw


def sealed_json(pin, main_owned=False):
    exact_keys(pin, ("path", "sha256"))
    raw = read_local(local_path(pin["path"]), RECEIPT_LIMIT, main_owned)
    require(digest(raw) == hex_id(pin["sha256"]), "Local receipt hash differs")
    return strict_json(raw)


def pinned_contract(directory):
    names = (("worksheet_report", REPORT_SHA), ("collect", COLLECT_SHA))
    sources = []
    for name, expected in names:
        path = local_path(str(directory / (name + ".py")))
        raw = read_local(path, SOURCE_LIMIT)
        require(digest(raw) == expected, "Adjacent V3 source differs")
        sources.append((name, path, raw))
    # Execute the verified bytes directly, without a bytecode-cache lookup or write.
    for name, path, raw in sources:
        module = ModuleType(name)
        module.__file__ = str(path)
        sys.modules[name] = module
        exec(raw, module.__dict__)
    return sys.modules["collect"]


@contextmanager
def executable(pin):
    path = local_path(pin["path"])
    expected = hex_id(pin["sha256"])
    with local_file(path, EXEC_LIMIT) as (stream, info):
        require(info.st_mode & 0o111, "Pinned file is not executable")
        hasher = hashlib.sha256()
        left = info.st_size
        while left:
            block = stream.read(min(left, 65536))
            require(block, "Pinned executable is incomplete")
            hasher.update(block)
            left -= len(block)
        fd = stream.fileno()
        require(not stream.read(1) and hasher.hexdigest() == expected
                and file_stamp(os.fstat(fd)) == file_stamp(info), "Pinned executable differs")
        os.lseek(fd, 0, os.SEEK_SET)
        yield str(path), fd


def budget(deadline):
    left = deadline - time.monotonic_ns()
    require(left > 0, "Guard deadline expired")
    return left / 1_000_000_000


def command(pin, arguments, deadline, cap, payload=None):
    path, fd = pin
    budget(deadline)
    # The executable is the same open inode whose bytes were hashed.
    child = subprocess.Popen([path, *arguments], executable=f"/proc/self/fd/{fd}", pass_fds=(fd,),
                             stdin=subprocess.PIPE if payload is not None else subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
    try:
        out = bytearray()
        offset = 0
        with selectors.DefaultSelector() as poll:
            for stream, mode, label in ((child.stdout, selectors.EVENT_READ, "out"),
                                        (child.stderr, selectors.EVENT_READ, "err")):
                os.set_blocking(stream.fileno(), False)
                poll.register(stream, mode, label)
            if payload is not None:
                os.set_blocking(child.stdin.fileno(), False)
                poll.register(child.stdin, selectors.EVENT_WRITE, "in")
            while poll.get_map():
                for event, _ in poll.select(budget(deadline)):
                    if event.data == "in":
                        try:
                            offset += os.write(event.fd, payload[offset:])
                        except BlockingIOError:
                            continue
                        if offset == len(payload):
                            poll.unregister(event.fileobj)
                            event.fileobj.close()
                        continue
                    try:
                        block = os.read(event.fd, 65536 if event.data == "out" else 1)
                    except BlockingIOError:
                        continue
                    if not block:
                        poll.unregister(event.fileobj)
                        continue
                    require(event.data == "out" and len(out) + len(block) <= cap,
                            "Observation transport error or output bound")
                    out.extend(block)
        require(child.wait(timeout=budget(deadline)) == 0 and out, "Observation transport failed")
        budget(deadline)
        return bytes(out)
    finally:
        if child.returncode is None:
            # Stop the helper's host transport group only.
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.poll()
        for stream in (child.stdin, child.stdout, child.stderr):
            if stream is not None:
                stream.close()


def require_reserve(raw, identity, sampled_at, minimum):
    response = strict_json(raw)
    coordination = response["coordination"]
    require(coordination["state"] == "ACTIVE_LEASE", "Broker has no active lease")
    live = coordination["lease"]
    wire = live["wire"]
    require(type(wire) is dict and wire and digest(compact(wire)) == identity["wireSha256"]
            and live["actor"] == identity["actor"], "Broker lease identity changed")
    for live_key, sealed_key in (("started_at", "startedAt"), ("expires_at", "expiresAt")):
        value = live[live_key]
        require(type(value) in (int, float) and math.isfinite(value) and value == identity[sealed_key],
                "Broker lease timestamp changed")
    duration = identity["expiresAt"] - identity["startedAt"]
    remaining = live["remaining_seconds"]
    require(type(remaining) in (int, float) and math.isfinite(remaining)
            and 0 < remaining <= duration + 1, "Invalid broker reserve")
    # Sample before starting the broker read. Allow a full second for wire rounding.
    elapsed_ms = (time.monotonic_ns() - sampled_at + 999999) // 1000000
    reserve = math.floor(min(remaining, duration) * 1000) - 1000 - elapsed_ms
    return number(reserve, minimum, 120000)


def live_lease(broker, actor, identity, minimum, deadline):
    sampled_at = time.monotonic_ns()
    raw = command(broker, ["--actor", actor], deadline, RECEIPT_LIMIT, BROKER_REQUEST)
    return require_reserve(raw, identity, sampled_at, minimum)


def validate_request(v3, request, config, binding, turn):
    purpose, phase = request["purpose"], request["phase"]
    allowed = {"run": ("before", "admission", "terminal", "after"), "harvest": ("before", "after")}
    require(purpose in allowed and phase in allowed[purpose], "Unrecognized guard phase")
    expected = {
        "schema": 2, "purpose": turn["purpose"], "bindingSha256": config["binding"]["sha256"],
        "turnAdmissionSha256": config["turn"]["sha256"], "runId": binding["runId"], "nonce": binding["nonce"],
        "turnId": turn["turnId"], "serial": binding["serial"], "user": 0,
    }
    extra = {}
    if phase == "admission":
        extra = {"dispatchId": binding["runId"], "watchdogPlanSha256": turn["watchdogPlanSha256"]}
    if phase == "terminal":
        require(type(request["junitSingletonObserved"]) is bool, "Invalid JUnit observation")
        extra = {"dispatchId": binding["runId"], "selector": v3.SELECTOR, "runner": v3.RUNNER,
                 "junitSingletonObserved": request["junitSingletonObserved"]}
    exact_keys(request, {*expected, *extra, "phase", "challenge", "minimumRemainingMs"})
    v3.fields(request, **expected, **extra)
    hex_id(request["challenge"], 32)
    number(request["minimumRemainingMs"], 8000, 120000)

    if purpose == "run":
        v3.validate_turn(turn, purpose, binding, config["binding"]["sha256"])
    else:
        # V3 checks the original run, release and previous harvest ledger before invocation.
        v3.fields(turn, schema=1, kind="ALLDOC_WORKSHEET_V3_MAIN_TURN", purpose=purpose,
                  bindingSha256=config["binding"]["sha256"], runId=binding["runId"],
                  nonce=binding["nonce"], serial=binding["serial"],
                  timingAdmissionSha256=binding["timingAdmissionSha256"])
        v3.lease_identity(turn["lease"])
        v3.caller_binding(turn["caller"])
        hex_id(turn["turnId"], 32)
        for key in ("runReceiptSha256", "runReleaseSha256", "manifestSha256"):
            hex_id(turn[key])
        files = turn["files"]
        require(type(files) is list and 1 <= len(files) <= 4 and all(v3.evidence_name(name) for name in files)
                and files == sorted(set(files)) and type(turn["priorReleases"]) is dict, "Invalid harvest scope")


def validate_certificate_join(v3, proof, binding):
    exact_keys(proof, ("schema", "kind", "status", "signJoinSha256", "packages"))
    v3.fields(proof, schema=1, kind="ALLDOC_V3_MAIN_VERIFIED_STATIC_CERT_JOIN", status="MAIN_VERIFIED_STATIC",
              signJoinSha256=binding["signJoinSha256"])
    exact_keys(proof["packages"], (APP, TEST))
    for package, pair in proof["packages"].items():
        exact_keys(pair, ("sha256", "certSha256"))
        apk = binding["packages"][package]
        v3.fields(pair, sha256=apk["sha256"], certSha256=apk["certSha256"])
    return proof["packages"]


def validate_uid_exclusivity(v3, premise, config, turn, binding):
    expected = {
        "schema": 1, "kind": "ALLDOC_V3_MAIN_ORDINARY_UID_EXCLUSIVITY", "authority": "Main",
        "turnAdmissionSha256": config["turn"]["sha256"], "lease": turn["lease"],
        "packages": {name: row["uid"] for name, row in binding["packages"].items()},
        "exclusiveOrdinaryAccess": True, "allEvidenceWorkersConfinedToPackageUids": True,
    }
    exact_keys(premise, expected)
    v3.fields(premise, **expected)
    require(len(set(premise["packages"].values())) == 2, "Package UIDs are not distinct")


def validate_process_id(identity):
    exact_keys(identity, ("pid", "startTicks"))
    number(identity["pid"], 2, (1 << 31) - 1)
    number(identity["startTicks"], 1, (1 << 63) - 1)


def proc_identity(identity):
    validate_process_id(identity)
    pid = identity["pid"]
    require(pid not in (os.getpid(), os.getppid()), "Watchdog is not independent")
    require(Path(f"/proc/{pid}").stat().st_uid == os.geteuid(), "Watchdog process owner differs")
    with open(f"/proc/{pid}/stat", "rb") as stream:
        row = stream.read(4097)
    require(len(row) <= 4096 and row.startswith(f"{pid} (".encode()), "Invalid watchdog process stat")
    end = row.rindex(b") ")
    fields = row[end + 2:].split()
    require(fields[0] in (b"R", b"S") and int(fields[19]) == identity["startTicks"],
            "Watchdog process is absent or changed")


def watchdog_common(v3, state, config, turn, boot):
    expected = {
        "schema": 1, "kind": "ALLDOC_V3_MAIN_WATCHDOG_STATE", "authority": "Main", "independent": True,
        "dispatchId": turn["runId"], "turnId": turn["turnId"],
        "turnAdmissionSha256": config["turn"]["sha256"], "lease": turn["lease"],
        "planSha256": turn["watchdogPlanSha256"], "runner": v3.RUNNER, "selector": v3.SELECTOR,
        "bootId": boot, "dispatchBudgetMs": 62000, "terminalBudgetMs": 7000, "releaseReserveMs": 8000,
    }
    v3.fields(state, **expected)
    validate_process_id(state["process"])
    number(state["observedMonotonicNs"], 1, time.monotonic_ns())
    return {*expected, "process", "observedMonotonicNs", "state"}


def watchdog_ready(v3, ready, config, turn, timing, boot, check_live=False):
    common = watchdog_common(v3, ready, config, turn, boot)
    exact_keys(ready, common | {"armedUntilMonotonicNs", "remoteControllerReadiness"})
    v3.fields(ready, state="ARMED")
    armed = ready["observedMonotonicNs"]
    until = number(ready["armedUntilMonotonicNs"], armed + 1, armed + 120_000_000_000)
    remote = sealed_json(ready["remoteControllerReadiness"], main_owned=True)
    expected = {key: ready[key] for key in (
        "authority", "dispatchId", "turnId", "turnAdmissionSha256", "lease", "planSha256",
        "runner", "selector", "bootId",
    )}
    expected.update(schema=1, kind="ALLDOC_V3_MAIN_REMOTE_CONTROLLER_READINESS",
                    status="MAIN_VERIFIED_REMOTE_CONTROLLER_ARMED",
                    controlScope="exact-android-instrumentation", localTransportOnly=False,
                    cancellationTraceSha256=timing["cancellationTraceSha256"])
    exact_keys(remote, {*expected, "process", "armedUntilMonotonicNs", "verifiedMonotonicNs",
                        "remoteReadinessEvidenceSha256"})
    v3.fields(remote, **expected)
    verified = number(remote["verifiedMonotonicNs"], 1, armed)
    number(remote["armedUntilMonotonicNs"], until, verified + 120_000_000_000)
    hex_id(remote["remoteReadinessEvidenceSha256"])
    validate_process_id(remote["process"])
    require(remote["process"]["pid"] != ready["process"]["pid"], "Remote controller is not independent")
    if check_live:
        proc_identity(remote["process"])


def run_archive(binding):
    output_parent = local_path(binding["outputParent"])
    root = local_path(str(output_parent / ("worksheet-required-miss-v3-" + binding["runId"])))
    info = root.stat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and info.st_mode & 0o077 == 0,
            "Expected the private V3 run root")

    def read(name, limit=RECEIPT_LIMIT, allow_empty=False):
        return read_local(local_path(str(root / name)), limit, main_owned=True, allow_empty=allow_empty)

    return read


def archived_readiness(v3, config, request, binding, turn, read):
    require(digest(read("MAIN-ADMISSION.json")) == config["binding"]["sha256"]
            and digest(read("RUN-TURN-ADMISSION.json")) == config["turn"]["sha256"],
            "Archived V3 run binding differs")
    admission = strict_json(read("admission-guard.request.json", 4096))
    require(admission["phase"] == "admission" and admission["challenge"] != request["challenge"],
            "Missing independent archived admission challenge")
    validate_request(v3, admission, config, binding, turn)
    require(read("admission-guard.stderr", 0, allow_empty=True) == b"", "Archived admission reported stderr")
    response = strict_json(read("admission-guard.stdout"))
    snapshot = v3.guard_snapshot(response, admission, binding, turn)
    v3.preservation_witness(snapshot, turn)
    require(snapshot["lease"]["remainingMs"] >= admission["minimumRemainingMs"], "Archived reserve is insufficient")
    return hex_id(snapshot["watchdog"]["readinessReceiptSha256"])


def supervised_state(v3, config, turn, phase):
    with BOOT_ID.open("rb") as stream:
        boot = stream.read(64).decode("ascii").strip()
    require(re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", boot), "Invalid host boot identity")
    path = local_path(config["watchdogStatePath"])
    raw = read_local(path, RECEIPT_LIMIT, main_owned=True)
    state = strict_json(raw)
    mode = state["state"]
    allowed = {
        "before": ("SUPERVISING", "ARMED"),
        "admission": ("ARMED",),
        "terminal": ("ARMED", "TERMINAL"),
        "after": ("SUPERVISING", "ARMED", "TERMINAL"),
    }
    require(mode in allowed[phase], "Main supervision is unavailable or revoked")
    extensions = {"SUPERVISING": set(), "ARMED": {"armedUntilMonotonicNs", "remoteControllerReadiness"},
                  "TERMINAL": {"readiness", "action", "actionProof"}}
    exact_keys(state, watchdog_common(v3, state, config, turn, boot) | extensions[mode])
    proc_identity(state["process"])
    return (path, raw, state, boot)


def watchdog_witness(v3, config, request, binding, turn, timing, started, supervision):
    path, raw, state, boot = supervision
    if request["phase"] == "admission":
        watchdog_ready(v3, state, config, turn, timing, boot, check_live=True)
        require(state["armedUntilMonotonicNs"] >= started + request["minimumRemainingMs"] * 1_000_000,
                "Watchdog does not cover the requested turn reserve")
        proc_identity(state["process"])
        require(read_local(path, RECEIPT_LIMIT, main_owned=True) == raw, "Main readiness changed during validation")
        return {"watchdog": {key: state[key] for key in (
            "independent", "authority", "dispatchId", "turnId", "lease", "planSha256",
            "dispatchBudgetMs", "terminalBudgetMs", "releaseReserveMs",
        )} | {"armed": True, "readinessReceiptSha256": digest(raw)}}

    v3.fields(state, state="TERMINAL", action="already-quiescent")
    read = run_archive(binding)
    require(state["readiness"]["sha256"] == archived_readiness(v3, config, request, binding, turn, read),
            "Terminal readiness differs from this V3 run's admission")
    ready = sealed_json(state["readiness"], main_owned=True)
    watchdog_ready(v3, ready, config, turn, timing, boot)
    observed = state["observedMonotonicNs"]
    require(ready["process"] == state["process"] and time.monotonic_ns() - observed <= 7_000_000_000,
            "Watchdog terminal receipt is stale or process differs")
    action = state["action"]
    proof = sealed_json(state["actionProof"], main_owned=True)
    expected = {
        "schema": 1, "kind": "ALLDOC_V3_MAIN_WATCHDOG_ACTION_PROOF", "authority": "Main",
        "action": action, "dispatchId": request["dispatchId"], "turnId": turn["turnId"],
        "turnAdmissionSha256": config["turn"]["sha256"], "lease": turn["lease"], "planSha256": turn["watchdogPlanSha256"],
        "runner": v3.RUNNER, "selector": v3.SELECTOR, "bootId": boot, "process": state["process"],
        "readinessReceiptSha256": state["readiness"]["sha256"],
    }
    exact_keys(proof, {*expected, "dispatchObservedMonotonicNs", "actionObservedMonotonicNs",
                       "dispatchEvidenceSha256", "actionEvidenceSha256"})
    v3.fields(proof, **expected)
    first = number(proof["dispatchObservedMonotonicNs"], ready["observedMonotonicNs"], observed)
    finished = number(proof["actionObservedMonotonicNs"], first,
                      min(observed, ready["armedUntilMonotonicNs"], first + 69_000_000_000))
    require(time.monotonic_ns() - finished <= 7_000_000_000, "Watchdog action proof is stale")
    hex_id(proof["dispatchEvidenceSha256"])
    require(request["junitSingletonObserved"] is True, "Terminal request lacks a successful JUnit singleton")
    junit = read("junit.stdout", v3.READ_LIMIT)
    require(read("junit.stderr", 0, allow_empty=True) == b"" and v3.junit_pass(junit.decode("utf-8")),
            "Archived JUnit singleton failed validation")
    action_evidence = {
        "terminalRequestSha256": digest(compact(request) + b"\n"),
        "junitStdoutSha256": digest(junit),
    }
    require(hex_id(proof["actionEvidenceSha256"]) == digest(compact(action_evidence) + b"\n"),
            "Watchdog action evidence differs from the current terminal request and archived JUnit")
    proc_identity(state["process"])
    require(read_local(path, RECEIPT_LIMIT, main_owned=True) == raw, "Main terminal state changed during validation")
    return {"terminalAction": action, "terminalReceiptSha256": digest(raw)}

# The private command reports the nonce directory state and the inventory count
# and aggregate. Inventory rows contain fixed-width path and content hashes,
# sorted and joined with LF and no final LF.
PRIVATE_SCRIPT = r"""
set -eu
set -o pipefail
export LC_ALL=C
cache=$1 real_cache=$2 uid=$3 nonce=$4 phase=$5 purpose=$6 expected=$7
[ "$(id -u)" = "$uid" ]
[ -d "$cache" ] && [ -r "$cache" ] && [ -x "$cache" ] || exit 1
[ "$(realpath "$cache")" = "$real_cache" ] && [ "$(stat -c %u "$cache")" = "$uid" ] || exit 1
root=$(realpath .)
[ "$root" = "${real_cache%/cache}" ]
owned="$cache/worksheet-physical-$nonce"
presence=absent
if [ -e "$owned" ] || [ -L "$owned" ]; then
    [ ! -L "$owned" ] && [ -d "$owned" ] || exit 1
    [ "$(realpath "$owned")" = "$real_cache/worksheet-physical-$nonce" ]
    [ "$(stat -c %u "$owned")" = "$uid" ]
    presence=directory
fi
for scope in files databases shared_prefs; do
    [ -d "$scope" ] && [ ! -L "$scope" ] && [ -r "$scope" ] && [ -x "$scope" ] || exit 1
    [ "$(realpath "$scope")" = "$root/$scope" ]
done
rows=$(
    find files databases shared_prefs -type f -exec sh -c '
        set -eu
        set -o pipefail
        root=$1 uid=$2
        shift 2
        for file do
            [ ! -L "$file" ] && [ -f "$file" ] || exit 1
            exec 3< "$file"
            fd=/proc/self/fd/3
            [ "$(readlink -n "$fd" && printf ".")" = "$root/$file." ] || exit 1
            [ -f "$fd" ] && [ "$(stat -Lc "%u %h" "$fd")" = "$uid 1" ] || exit 1
            path_hash=$(printf "%s" "$file" | sha256sum)
            content_hash=$(sha256sum <&3)
            exec 3<&-
            printf "%s %s\n" "${path_hash%% *}" "${content_hash%% *}"
        done
    ' digest-files "$root" "$uid" {} + |
    (
        count=0
        while IFS= read -r row; do
            count=$((count + 1))
            [ "$count" -le "$expected" ] && [ "${#row}" -eq 129 ] || exit 1
            printf '%s\n' "$row"
        done
        [ "$count" -eq "$expected" ]
    ) |
    sort
)
case "$purpose:$phase" in
    run:before|run:admission) [ "$presence" = absent ] ;;
    harvest:*) [ "$presence" = directory ] ;;
esac
if [ -n "$rows" ]; then
    count=$(printf '%s\n' "$rows" | wc -l)
    count=$((count))
else
    count=0
fi
[ "$count" -eq "$expected" ]
aggregate=$(printf '%s' "$rows" | sha256sum)
printf '%s %s %s\n' "$count" "${aggregate%% *}" "$presence"
"""

# Raw system observations are consumed inside the shell. No activity, task,
# process, editor or input-window row is returned in the transport sections.
DEVICE_PROJECTION = r"""
set -eu
set -f
set -o pipefail
export LC_ALL=C

trim_line() {
    trimmed=${line#"${line%%[![:blank:]]*}"}
    trimmed=${trimmed%"${trimmed##*[![:blank:]]}"}
}
uint() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    [ "${#1}" -le 10 ]
}
once() {
    case " $seen " in *" $1 "*) return 1 ;; esac
    seen="$seen $1"
}
all_seen() {
    for key do
        case " $seen " in *" $key "*) ;; *) return 1 ;; esac
    done
}
family_line() {
    remainder=$1
    while :; do
        case "$remainder" in *"$app"*) ;; *) return 1 ;; esac
        prefix=${remainder%%"$app"*}
        remainder=${remainder#*"$app"}
        case "$prefix" in
            *[[:alnum:]_.]) ;;
            *) case "$remainder" in ''|.*|:*|/*|[[:space:]]*|'}'*) return 0 ;; esac ;;
        esac
    done
}
dump_failure() {
    case "$1" in *'DUMP TIMEOUT'*|*'Permission Denial:'*) return 0 ;; *) return 1 ;; esac
}
scene_activities() {
    IFS= read -r line
    case "$line" in 'ACTIVITY MANAGER ACTIVITIES'*) ;; *) return 1 ;; esac
    rotation=0 history=0 caller_count=0
    while IFS= read -r line || [ -n "$line" ]; do
        if dump_failure "$line"; then return 1; fi
        trim_line
        [ -n "$trimmed" ] || continue
        unindented=${line#"${line%%[![:blank:]]*}"}
        indent=$((${#line} - ${#unindented}))
        if [ "$indent" -le 2 ]; then
            rotation=0
            [ "$line" != '  DisplayRotation' ] || rotation=1
        fi
        if [ "$indent" -le 4 ]; then
            history=0
            if [ "$rotation" = 1 ] && [ "$line" = '    RotationHistory' ]; then history=1; fi
        fi
        [ "$line" != '        RotationLockHistory' ] || history=0
        if [ "$history" = 1 ]; then
            case "$line" in '        source=ActivityRecord{'*)
                if printf '%s\n' "$line" |
                   grep -Eq '^        source=ActivityRecord\{[^{}]+\} SCREEN_ORIENTATION_[A-Z_]+$'; then
                    continue
                fi ;;
            esac
        fi
        if family_line "$line"; then return 1; fi
        case "$trimmed" in
            topResumedActivity=*)
                [ "${trimmed#topResumedActivity=}" = "$caller_activity" ] || return 1
                caller_count=$((caller_count + 1))
                ;;
        esac
    done
    [ "$caller_count" = 1 ] || return 1
    printf 'foreground\n'
}
recent_rows() {
    IFS= read -r line
    case "$line" in 'ACTIVITY MANAGER RECENT TASKS'*) ;; *) return 1 ;; esac
    previous=-1 caller_count=0
    while IFS= read -r line || [ -n "$line" ]; do
        if dump_failure "$line" || family_line "$line"; then return 1; fi
        trim_line
        case "$trimmed" in
            '* Recent #'*) ;;
            *) continue ;;
        esac
        recent=${trimmed#'* Recent #'}
        ordinal=${recent%%:*}
        uint "$ordinal" || return 1
        [ "$ordinal" -gt "$previous" ] || return 1
        previous=$ordinal
        task=${recent#"$ordinal: "}
        case "$task" in 'Task{'*'}') ;; *) return 1 ;; esac
        record=${task#'Task{'}
        record=${record%'}'}
        case "$record" in *'{'*|*'}'*) return 1 ;; esac
        instance=${record%% *}
        case "$instance" in ''|*[!a-f0-9]*) return 1 ;; esac
        id_rest=${record#"$instance #"}
        id=${id_rest%% *}
        [ "$id_rest" != "$record" ] && uint "$id" || return 1
        if [ "$id" -eq "$caller_task" ]; then
            recent_user=''
            for word in $id_rest; do
                case "$word" in
                    U=*) [ -z "$recent_user" ] && [ "$word" = U=0 ] || return 1; recent_user=$word ;;
                esac
            done
            [ "$recent_user" = U=0 ] || return 1
            caller_count=$((caller_count + 1))
        fi
        printf '%s\n' "$trimmed"
    done
    [ "$caller_count" = 1 ]
}
recents_projection() {
    aggregate=$(dumpsys activity recents 2>/dev/null | recent_rows | sha256sum) || return 1
    printf '%s\n' "${aggregate%% *}"
}
ime_projection() {
    seen=''
    while IFS= read -r line || [ -n "$line" ]; do
        if dump_failure "$line"; then return 1; fi
        trim_line
        case "$trimmed" in
            mInputShown=*) once shown && [ "$trimmed" = mInputShown=false ] || return 1 ;;
            mImeWindowVis=*) once vis && [ "$trimmed" = mImeWindowVis=0 ] || return 1 ;;
        esac
    done
    all_seen shown vis || return 1
    printf 'hidden\n'
}
input_clause() {
    tail=${line#*", $1="}
    [ "$tail" != "$line" ] || return 1
    case "$tail" in "$2, "*) ;; *) return 1 ;; esac
    case "$tail" in *", $1="*) return 1 ;; esac
}
focused_input() {
    seen='' phase=0 viewports=0 focus=''
    name_prefix="displayId=0, name='"
    while IFS= read -r line || [ -n "$line" ]; do
        if dump_failure "$line"; then return 1; fi
        trim_line
        case "$trimmed" in
            FocusedApplications:) [ "$phase" = 0 ] && once apps || return 1; phase=1 ;;
            FocusedWindows:) [ "$phase" = 1 ] && once windows || return 1; phase=2 ;;
            FocusRequests:) [ "$phase" = 2 ] && once requests || return 1; phase=3 ;;
            '') ;;
            *)
                if [ "$phase" = 1 ] || [ "$phase" = 2 ]; then
                    case "$trimmed" in "$name_prefix"*"'") ;; *) return 1 ;; esac
                    name=${trimmed#"$name_prefix"}
                    name=${name%"'"}
                    case "$name" in *"'"*) return 1 ;; esac
                    if [ "$phase" = 1 ]; then
                        once app && [ "$name" = "$caller_activity" ] || return 1
                    else
                        once window && [ "${name%%[[:blank:]]*}" = "$caller_window" ] || return 1
                        focus=$name
                    fi
                    continue
                fi
                case "$trimmed" in
                    FocusedDisplayId:*) once display && [ "${trimmed#FocusedDisplayId:}" = ' 0' ] || return 1 ;;
                    TouchStatesByDisplay:*) once touch && [ "${trimmed#TouchStatesByDisplay:}" = ' <no displays touched>' ] || return 1 ;;
                    CursorStatesByDisplay:*) once cursor && [ "${trimmed#CursorStatesByDisplay:}" = ' <no displays touched by cursor>' ] || return 1 ;;
                    'Current Window with Pointer Capture:'*) once capture && [ "$trimmed" = 'Current Window with Pointer Capture: None' ] || return 1 ;;
                    PendingEvent:*) once pending && [ "$trimmed" = 'PendingEvent: <none>' ] || return 1 ;;
                    InboundQueue:*) once inbound && [ "$trimmed" = 'InboundQueue: <empty>' ] || return 1 ;;
                    'Viewport INTERNAL: displayId=0,'*)
                        case "$trimmed" in *', isActive=[1]') ;; *) return 1 ;; esac
                        input_clause orientation "$rotation" && input_clause logicalFrame "$logical_frame" &&
                            input_clause physicalFrame "$physical_frame" && input_clause deviceSize "$device_size" || return 1
                        viewports=$((viewports + 1))
                        ;;
                esac
                ;;
        esac
    done
    all_seen apps windows requests app window display touch cursor capture pending inbound || return 1
    [ "$viewports" -gt 0 ] || return 1
    printf '%s\n' "$focus"
}
input_window_rows() {
    in_windows=0
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            '    Windows:') in_windows=1 ;;
            '      '*)
                if [ "$in_windows" = 1 ]; then
                    trim_line
                    case "$trimmed" in
                        [0-9]*) uint "${trimmed%%:*}" || return 1; printf '%s\n' "$trimmed" ;;
                    esac
                fi ;;
            '') ;;
            *) in_windows=0 ;;
        esac
    done
}
window_field() {
    tail=${row#*"$1$2="}
    [ "$tail" != "$row" ] || return 1
    value=${tail%%, *}
    rest=${tail#"$value"}
    case "$rest" in *", $2="*) return 1 ;; esac
}
select_focused_row() {
    found=0
    while IFS= read -r row; do
        window_field ': ' name || return 1
        if [ "$value" = "$focus" ]; then
            found=$((found + 1))
            printf '%s\n' "$row"
        fi
    done
    [ "$found" = 1 ]
}
window_visibility() {
    visible=1
    remaining=$1
    if [ "$remaining" != 0x0 ]; then
        while :; do
            flag=${remaining%%' | '*}
            case "$flag" in [A-Z]*) ;; *) return 1 ;; esac
            case "$flag" in *[!A-Z0-9_]*) return 1 ;; esac
            case "$flag" in NOT_VISIBLE|NOT_FOCUSABLE) visible=0 ;; esac
            [ "$remaining" != "$flag" ] || break
            remaining=${remaining#"$flag | "}
        done
    fi
    case "$2" in
        0) visible=0 ;;
        1) ;;
        0.*|1.*)
            fraction=${2#*.}
            case "$fraction" in ''|*[!0-9]*) return 1 ;; esac
            if [ "${2%%.*}" = 1 ]; then
                case "$fraction" in *[!0]*) return 1 ;; esac
            else
                case "$fraction" in *[1-9]*) ;; *) visible=0 ;; esac
            fi
            ;;
        *) return 1 ;;
    esac
}
verify_windows() {
    found=0
    newline='
'
    names=$newline
    while IFS= read -r row; do
        window_field ': ' name || return 1
        name=$value
        window_field ', ' applicationInfo.name || return 1
        owner=$value
        window_field ', ' applicationInfo.token || return 1
        token=$value
        owned=0
        if [ "$owner" = "$caller_activity" ] || [ "$token" = "$caller_token" ]; then
            [ "$owner" = "$caller_activity" ] && [ "$token" = "$caller_token" ] || return 1
            owned=1
            case "$names" in *"$newline$name$newline"*) return 1 ;; esac
            names="$names$name$newline"
        fi
        window_field ', ' displayId && uint "$value" || return 1
        display=$value
        window_field ', ' inputConfig || return 1
        config=$value
        window_field ', ' alpha && window_visibility "$config" "$value" || return 1
        if [ "$visible" = 1 ] && { [ "$display" = 0 ] || [ "$owned" = 1 ]; }; then
            [ "$display" = 0 ] && [ "$owned" = 1 ] && [ "$name" = "$focus" ] || return 1
            found=$((found + 1))
        fi
    done
    [ "$found" = 1 ]
}
input_projection() {
    raw=$(dumpsys input 2>/dev/null) || return 1
    focus=$(printf '%s\n' "$raw" | focused_input) || return 1
    rows=$(printf '%s\n' "$raw" | input_window_rows) || return 1
    row=$(printf '%s\n' "$rows" | select_focused_row) || return 1
    window_field ', ' applicationInfo.name && [ "$value" = "$caller_activity" ] || return 1
    window_field ', ' applicationInfo.token || return 1
    case "$value" in 0x*) ;; *) return 1 ;; esac
    token_hex=${value#0x}
    case "$token_hex" in ''|*[!a-f0-9]*) return 1 ;; esac
    case "$token_hex" in *[1-9a-f]*) ;; *) return 1 ;; esac
    caller_token=$value
    window_field ', ' frame && [ "$value" = "$window_frame" ] || return 1
    printf '%s\n' "$rows" | verify_windows || return 1
    printf 'quiet-caller-exact-geometry\n'
}
scoped_process_name() {
    case "$1" in "$app"|"$app:"*|"$test"|"$test:"*) return 0 ;; *) return 1 ;; esac
}
ps_projection() {
    IFS= read -r line
    set -- $line
    [ "$*" = 'PID UID RUID NAME' ] || return 1
    seen='' init=0 shell=0 uid_process=0 named_process=0 malformed=0
    while read -r pid uid ruid name; do
        if ! { uint "$pid" && uint "$uid" && uint "$ruid" && [ -n "$name" ] && once "$pid"; }; then
            malformed=1
            continue
        fi
        if [ "$pid" = 1 ] && [ "$uid:$ruid" = 0:0 ]; then init=1; fi
        if [ "$pid" = "$$" ] && [ "$uid:$ruid" = 2000:2000 ]; then shell=1; fi
        case "$uid" in "$app_uid"|"$test_uid") uid_process=1 ;; esac
        case "$ruid" in "$app_uid"|"$test_uid") uid_process=1 ;; esac
        if scoped_process_name "$name"; then named_process=1; fi
    done
    if [ "$uid_process" = 1 ]; then printf 'uid-process\n'
    elif [ "$named_process" = 1 ]; then printf 'named-process\n'
    elif [ "$init:$shell:$malformed" = 1:1:0 ]; then printf 'clear\n'
    else return 1; fi
}
am_projection() {
    IFS= read -r line
    case "$line" in 'ACTIVITY MANAGER RUNNING PROCESSES'*) ;; *) return 1 ;; esac
    roster=0 active=0 scoped=0 malformed=0
    while IFS= read -r line || [ -n "$line" ]; do
        if dump_failure "$line"; then malformed=1; continue; fi
        trim_line
        case "$trimmed" in
            'Active instrumentation:'*|'Instrumentation #'[0-9]*:*) active=1 ;;
        esac
        case "$line" in *'ProcessRecord{'*)
            if [ "$roster" = 0 ] && printf '%s\n' "$line" |
                grep -Eq 'ProcessRecord\{[a-f0-9]+ [1-9][0-9]*:[^/[:space:]{}]+/'; then roster=1; fi
            case "$line" in *"$app"*)
                if printf '%s\n' "$line" |
                   grep -Eq 'ProcessRecord\{[a-f0-9]+ [1-9][0-9]*:app\.smallthingz\.alldoc(\.test)?(:[^/[:space:]{}]+)?/'; then scoped=1; fi ;;
            esac ;;
        esac
    done
    if [ "$active:$scoped" = 1:1 ]; then printf 'instrumentation-and-named-process\n'
    elif [ "$active" = 1 ]; then printf 'instrumentation\n'
    elif [ "$scoped" = 1 ]; then printf 'named-process\n'
    elif [ "$roster:$malformed" = 1:0 ]; then printf 'clear\n'
    else return 1; fi
}
process_gate() {
    ps_state=$(ps -A -o PID,UID,RUID,NAME 2>/dev/null | ps_projection 2>/dev/null) || ps_state=unavailable
    am_state=$(dumpsys activity processes 2>/dev/null | am_projection 2>/dev/null) || am_state=unavailable
    section "ps-$1" printf '%s\n' "$ps_state"
    section "processes-$1" printf '%s\n' "$am_state"
}
"""

DEVICE_SCRIPT = DEVICE_PROJECTION + r"""
challenge=$1 app=$2 test=$3 app_uid=$4 test_uid=$5 app_apk=$6 test_apk=$7 private=$8
shift 8
caller_activity=$1 caller_window=$2 caller_task=$3 rotation=$4 logical_frame=$5 physical_frame=$6 device_size=$7 window_frame=$8
shift 8
mark() { printf '\n@%s:%s\n' "$challenge" "$1"; }
section() { mark "$1"; shift; "$@"; }
identity() {
    printf '%s\n' "$$"
    am get-current-user
    getprop ro.build.version.sdk
    getprop ro.build.fingerprint
    getprop ro.kernel.qemu
    getprop ro.boot.qemu
}
private_scope() { run-as "$app" --user 0 sh -c "$private" protected-scope "$@" 2>/dev/null; }
activities() { dumpsys activity activities 2>/dev/null | scene_activities 2>/dev/null; }
recents() { recents_projection 2>/dev/null; }
input() { input_projection 2>/dev/null; }
ime() { dumpsys input_method 2>/dev/null | ime_projection 2>/dev/null; }
section identity identity
process_gate open
if [ "$ps_state:$am_state" != clear:clear ]; then mark end; exit 0; fi
section app-owners cmd package list packages --user 0 --uid "$app_uid" -U
section test-owners cmd package list packages --user 0 --uid "$test_uid" -U
section app-path pm path --user 0 "$app"
section test-path pm path --user 0 "$test"
section app-hash sha256sum "$app_apk"
section test-hash sha256sum "$test_apk"
section app-package dumpsys package "$app"
section test-package dumpsys package "$test"
section reader cmd package resolve-activity --components --user 0 -n "$app/$app.ReaderTestActivity"
section main cmd package resolve-activity --components --user 0 -n "$app/$app.MainActivity"
section helper cmd package resolve-activity --components --user 0 -n "$test/androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity"
section registration pm list instrumentation "$app"
section protected private_scope "$@"
section activities activities
section recents recents
section input input
section ime ime
process_gate close
mark end
"""

DEVICE_SECTIONS = (
    "identity", "ps-open", "processes-open", "app-owners", "test-owners",
    "app-path", "test-path", "app-hash", "test-hash", "app-package", "test-package",
    "reader", "main", "helper", "registration", "protected", "activities", "recents",
    "input", "ime", "ps-close", "processes-close", "end",
)
OPENING_SECTIONS = ("identity", "ps-open", "processes-open", "end")


def device_sections(raw, challenge):
    blocks = raw.split(b"\n@" + challenge.encode("ascii") + b":")
    expected = OPENING_SECTIONS if len(blocks) == len(OPENING_SECTIONS) + 1 else DEVICE_SECTIONS
    require(blocks[0] == b"" and len(blocks) == len(expected) + 1, "Incomplete device scope")
    sections = {}
    for label, block in zip(expected, blocks[1:]):
        key, separator, body = block.partition(b"\n")
        require(separator and key == label.encode("ascii"), "Device section differs")
        sections[label] = body.decode("utf-8")
        require("\x00" not in sections[label] and "DUMP TIMEOUT" not in sections[label]
                and "Permission Denial:" not in sections[label], "Malformed or denied device output")
    require(sections["end"] == "", "Unexpected trailing device output")
    return sections


class ScopedProcessRefusal(ValueError):
    """A fixed, sanitized denial preserved in the V3 guard stderr."""


def process_blockers(sections):
    ps_states, am_states = [], []
    for ending in ("open", "close"):
        if "ps-" + ending not in sections:
            continue
        ps = sections["ps-" + ending]
        am = sections["processes-" + ending]
        require(ps in ("clear\n", "uid-process\n", "named-process\n", "unavailable\n")
                and am in ("clear\n", "instrumentation\n", "named-process\n",
                           "instrumentation-and-named-process\n", "unavailable\n"),
                "Malformed sanitized process observation")
        ps_states.append(ps)
        am_states.append(am)
    reasons = []
    if any(state.startswith("instrumentation") for state in am_states):
        reasons.append("active instrumentation observed")
    if "uid-process\n" in ps_states:
        reasons.append("APP/TEST UID process observed, exact owner unknown")
    elif any("named-process" in state for state in (*ps_states, *am_states)):
        reasons.append("evidence-scope process name observed, exact owner unknown")
    if reasons:
        raise ScopedProcessRefusal("REFUSED: " + " | ".join(reasons))
    require(ps_states == am_states == ["clear\n", "clear\n"], "Incomplete scoped process witness")


def scene(sections, caller):
    require(sections["activities"] == "foreground\n" and sections["ime"] == "hidden\n"
            and sections["input"] == "quiet-caller-exact-geometry\n", "Sanitized caller scene differs")
    recents = re.fullmatch(r"([0-9a-f]{64})\n", sections["recents"])
    require(recents, "Missing validated ordered Recents digest")
    return {
        "activity": caller["activity"], "window": caller["window"], "task": caller["task"],
        "viewport": caller["viewport"], "windowFrame": caller["windowFrame"], "recentsSha256": recents[1],
        "allDocTasksAbsent": True, "callerRecentPresent": True, "inputIdle": True,
        "imeHidden": True, "singleVisibleFocusableCallerWindow": True,
    }


def package_state(sections, label, package, apk, pair):
    uid, path = apk["uid"], apk["path"]
    require(sections[label + "-owners"].splitlines() == [f"package:{package} uid:{uid}"],
            "Package UID ownership differs")
    require(sections[label + "-path"].splitlines() == ["package:" + path], "Installed APK path differs")
    hash_row = re.fullmatch(r"([0-9a-f]{64})  ([^\r\n]+)\n", sections[label + "-hash"])
    require(hash_row and hash_row[2] == path and hash_row[1] == pair["sha256"], "Installed whole APK hash differs")

    dump = sections[label + "-package"]
    packages = re.findall(r"^[ \t]*Package \[([^\]]+)\] \([^()\r\n]+\):[ \t]*$", dump, re.M)
    require(packages == [package], "Ambiguous installed package block")
    uid_rows = re.findall(r"^[ \t]*(?:appId|userId)=(\d+)[ \t]*$", dump, re.M)
    require(uid_rows and len(uid_rows) <= 2 and all(value == str(uid) for value in uid_rows), "Package dump UID differs")
    users = list(re.finditer(r"^( +)User 0: ([^\r\n]+)$", dump, re.M))
    require(len(users) == 1, "Missing or duplicate user-0 package state")
    user = users[0]
    state = user[2]
    for key, expected in (("installed", "true"), ("hidden", "false"), ("suspended", "false")):
        require(re.findall(r"(?:^| )" + key + r"=([^ ]+)", state) == [expected], "Unavailable user-0 package")
    require(re.findall(r"(?:^| )enabled=(\d+)(?= |$)", state) in (["0"], ["1"]), "Disabled package")
    for line in dump[user.end():].splitlines():
        if line.strip() and len(line) - len(line.lstrip()) <= len(user[1]):
            break
        require(not re.match(r"\s*(?:enabledComponents|disabledComponents)\s*:", line), "Component override is present")
    if package == APP:
        state = re.sub(r"(?<!\S)(?:stopped|notLaunched)=(?:true|false)(?= |$)", "", state)
    grants = sorted(line.strip() for line in dump.splitlines() if "granted=" in line)
    return {"sha256": hash_row[1], "certSha256": pair["certSha256"], "uid": uid, "path": path,
            "userStateAndGrantsSha256": digest(compact([state, grants]))}


def fixture_components(sections):
    for label, package, component in (
        ("reader", APP, APP + ".ReaderTestActivity"),
        ("main", APP, APP + ".MainActivity"),
        ("helper", TEST, "androidx.test.core.app.InstrumentationActivityInvoker$EmptyActivity"),
    ):
        candidates = {package + "/" + component}
        if component.startswith(package + "."):
            candidates.add(package + "/" + component[len(package):])
        rows = sections[label].splitlines()
        require(len(rows) == 1 and rows[0] in candidates, "Installed fixture component differs")


def observe(v3, sections, request, binding, turn, pairs, file_count):
    identity = sections["identity"].splitlines()
    require(len(identity) == 6 and re.fullmatch(r"[1-9]\d*", identity[0])
            and identity[1:4] == ["0", str(binding["sdk"]), binding["fingerprint"]]
            and all(value in ("", "0") for value in identity[4:]), "Physical user-0 transport identity differs")

    installed = {
        package: package_state(sections, label, package, binding["packages"][package], pairs[package])
        for label, package in (("app", APP), ("test", TEST))
    }
    fixture_components(sections)
    protected = re.fullmatch(r"(\d{1,4}) ([0-9a-f]{64}) (absent|directory)\n", sections["protected"])
    require(protected and int(protected[1]) == file_count, "Protected inventory count differs")
    if request["purpose"] == "harvest":
        require(protected[3] == "directory", "Harvest nonce path is absent")
    elif request["phase"] in ("before", "admission"):
        require(protected[3] == "absent", "Run nonce path is already present")

    snapshot = {
        "device": {"displayId": 0, "physical": True, "sdk": int(identity[2]), "fingerprint": identity[3]},
        "fixture": {"staticReceiptSha256": binding["fixtureReceiptSha256"], "componentsEnabled": True,
                    "componentOverridesAbsent": True, "cacheDir": v3.CACHE, "cacheRealPath": binding["cacheRealPath"]},
        "installed": installed, "instrumentations": sections["registration"].splitlines(),
        "instrumentationIdle": True, "scene": scene(sections, turn["caller"]),
        "protectedData": {"scope": "complete-protected-app-data-names-and-content", "complete": True,
                          "fileCount": file_count, "sha256": protected[2]},
    }
    if request["phase"] in ("terminal", "after") or request["purpose"] == "harvest":
        snapshot["scopedCacheWritesQuiescent"] = True
    if request["phase"] == "after":
        snapshot["scopedCacheReadsIdle"] = True
    return snapshot


def adb_snapshot(v3, adb, request, binding, turn, file_count, deadline):
    app, test = (binding["packages"][package] for package in (APP, TEST))
    caller = turn["caller"]
    viewport = caller["viewport"]
    geometry = ["[" + ", ".join(map(str, viewport[key])) + "]"
                for key in ("logicalFrame", "physicalFrame", "deviceSize")]
    left, top, right, bottom = caller["windowFrame"]
    frame = f"[{left},{top}][{right},{bottom}]"
    remote = shlex.join([
        "sh", "-c", DEVICE_SCRIPT, "v3-custody", request["challenge"], APP, TEST,
        str(app["uid"]), str(test["uid"]), app["path"], test["path"], PRIVATE_SCRIPT,
        caller["activity"], caller["window"], str(caller["task"]), str(viewport["rotation"]), *geometry, frame,
        v3.CACHE, binding["cacheRealPath"], str(app["uid"]), binding["nonce"],
        request["phase"], request["purpose"], str(file_count),
    ])
    return command(adb, ["-H", "127.0.0.1", "-P", "5037", "-s", binding["serial"], "shell", "-T", remote],
                   deadline, DEVICE_LIMIT)


def guard(started):
    deadline = started + GUARD_NS
    require(len(sys.argv) == 1, "Unexpected arguments")
    raw = sys.stdin.buffer.read(4097)
    require(0 < len(raw) <= 4096, "Guard request byte bound")
    request = strict_json(raw)
    helper = Path(__file__).resolve(strict=True)
    v3 = pinned_contract(helper.parent)
    config = sealed_json({
        "path": os.environ["ALLDOC_V3_GUARD_CONFIG"],
        "sha256": os.environ["ALLDOC_V3_GUARD_CONFIG_SHA256"],
    }, main_owned=True)
    keys = {"schema", "kind", "binding", "turn", "fixture", "timing", "certJoin", "broker",
            "protectedFileCount", "uidExclusivity"}
    if request["purpose"] == "run":
        keys.add("watchdogStatePath")
    exact_keys(config, keys)
    v3.fields(config, schema=1, kind="ALLDOC_V3_CUSTODY_HELPER_CONFIG")
    exact_keys(config["broker"], ("path", "sha256", "readerActor"))
    reader = config["broker"]["readerActor"]
    require(type(reader) is str and re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", reader), "Invalid broker reader actor")
    count = number(config["protectedFileCount"], 0, MAX_PROTECTED_FILES)
    binding, turn, fixture, timing, join = (sealed_json(config[name]) for name in (
        "binding", "turn", "fixture", "timing", "certJoin",
    ))
    v3.fields(config["fixture"], sha256=binding["fixtureReceiptSha256"])
    v3.fields(config["timing"], sha256=binding["timingAdmissionSha256"])
    v3.validate_binding(binding, fixture)
    v3.validate_timing(timing, binding)
    validate_request(v3, request, config, binding, turn)
    pairs = validate_certificate_join(v3, join, binding)
    validate_uid_exclusivity(v3, config["uidExclusivity"], config, turn, binding)

    require(local_path(binding["custodyHelper"]["path"]) == helper
            and digest(read_local(helper, SOURCE_LIMIT)) == binding["custodyHelper"]["sha256"],
            "Helper source binding differs")
    minimum = request["minimumRemainingMs"]
    phase = request["phase"]
    supervision = None
    if request["purpose"] == "run":
        supervision = supervised_state(v3, config, turn, phase)
        if phase == "admission":
            watchdog_ready(v3, supervision[2], config, turn, timing, supervision[3], check_live=True)
    with ExitStack() as held:
        broker = held.enter_context(executable(config["broker"]))
        adb = held.enter_context(executable(binding["adb"]))
        live_lease(broker, reader, turn["lease"], minimum, deadline)
        raw_device = adb_snapshot(v3, adb, request, binding, turn, count, deadline)
        try:
            remaining = live_lease(broker, reader, turn["lease"], minimum, deadline)
        finally:
            sections = device_sections(raw_device, request["challenge"])
            process_blockers(sections)
        observed = observe(v3, sections, request, binding, turn, pairs, count)
        if supervision is not None:
            current = supervised_state(v3, config, turn, phase)
            require(current[2]["process"] == supervision[2]["process"] and current[3] == supervision[3],
                    "Local supervisor identity changed during observation")
            if phase in ("admission", "terminal"):
                observed.update(watchdog_witness(v3, config, request, binding, turn, timing, started, current))
    snapshot = {
        "kind": "ALLDOC_WORKSHEET_V3_MAIN_GUARD", **request, **observed,
        "lease": {**turn["lease"], "state": "ACTIVE_LEASE", "remainingMs": remaining},
    }
    v3.preservation_witness(v3.guard_snapshot(snapshot, request, binding, turn), turn)
    payload = compact(snapshot) + b"\n"
    require(len(payload) <= RECEIPT_LIMIT, "Guard receipt exceeds byte bound")
    budget(deadline)
    return payload


def expired(signum, frame):
    raise TimeoutError("Guard deadline expired")


def main():
    started = time.monotonic_ns()
    signal.signal(signal.SIGALRM, expired)
    signal.setitimer(signal.ITIMER_REAL, GUARD_NS / 1_000_000_000)
    try:
        payload = guard(started)
        sys.stdout.buffer.write(payload)
        sys.stdout.buffer.flush()
    except ScopedProcessRefusal as refusal:
        sys.stderr.write(str(refusal) + "\n")
        return 1
    except Exception:
        sys.stderr.write("REFUSED: custody guard unavailable\n")
        return 1
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
    return 0


if __name__ == "__main__":
    sys.exit(main())
