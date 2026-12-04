#!/usr/bin/python3 -I
"""Main's independent V3 brief-run supervisor. Signals only an exact local ADB client."""

import argparse
from contextlib import ExitStack, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import select
import shlex
import signal
import subprocess
import sys
import time
from types import ModuleType

CAP = 65536
NS = 1_000_000_000
DISPATCH_NS = 62 * NS
RELEASE_NS = 8 * NS
FENCE_NS = 2 * NS
CHILD = """
import ctypes, hashlib, os, signal, sys, time, types
parent, limit = map(int, sys.argv[1:3])
if ctypes.CDLL(None, use_errno=True).prctl(1, signal.SIGTERM, 0, 0, 0) != 0 or os.getppid() != parent:
    os._exit(125)
signal.signal(signal.SIGALRM, lambda *_: os._exit(124))
seconds = (limit - time.monotonic_ns()) / 1e9
if seconds <= 0:
    os._exit(124)
signal.setitimer(signal.ITIMER_REAL, seconds)
report_fd, collector_fd = map(int, sys.argv[3:5])
report_sha, collector_sha, directory = sys.argv[5:8]
args = sys.argv[8:]
def verified(fd, expected):
    with os.fdopen(fd, 'rb') as stream:
        data = stream.read(1024 * 1024 + 1)
    if len(data) > 1024 * 1024 or hashlib.sha256(data).hexdigest() != expected:
        os._exit(125)
    return data
report = types.ModuleType('worksheet_report')
report.__file__ = directory + '/worksheet_report.py'
sys.modules[report.__name__] = report
exec(compile(verified(report_fd, report_sha), report.__file__, 'exec'), report.__dict__)
collector = directory + '/collect.py'
sys.argv = [collector, *args]
exec(compile(verified(collector_fd, collector_sha), collector, 'exec'),
     {'__name__': '__main__', '__file__': collector})
"""


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode(obj):
    return (json.dumps(obj, sort_keys=True, separators=(",", ":"), allow_nan=False) + "\n").encode()


def read_small(path, limit=CAP):
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    require(len(data) <= limit, "Local observation exceeded its byte cap")
    return data


def pinned_helper(pin):
    path = Path(pin["path"])
    require(path.is_absolute() and path.resolve(strict=True) == path and path.parent == Path(__file__).resolve().parent,
            "Expected adjacent Main-pinned helper")
    raw = read_small(path, 1024 * 1024)
    require(sha(raw) == pin["sha256"], "Companion helper SHA-256 differs")
    module = ModuleType("v3_custody")
    module.__file__ = str(path)
    exec(raw, module.__dict__)
    return module


def load_config(path, config_sha):
    # The operator supplies this out-of-band SHA for its own private configuration.
    require(path.is_absolute() and path.resolve(strict=True) == path, "Expected canonical supervisor configuration")
    raw = read_small(path)
    require(sha(raw) == config_sha, "Supervisor configuration SHA-256 differs")
    config = json.loads(raw.decode("utf-8"))
    h = pinned_helper(config["helper"])
    h.exact_keys(config, ("schema", "kind", "helper", "guardConfig", "plan", "remoteReady"))
    v3 = h.pinned_contract(Path(__file__).resolve().parent)
    v3.fields(config, schema=1, kind="ALLDOC_V3_MAIN_WATCHDOG_CONFIG")
    guard = h.sealed_json(config["guardConfig"], main_owned=True)
    binding, turn, timing, fixture = (h.sealed_json(guard[key]) for key in ("binding", "turn", "timing", "fixture"))
    v3.fields(binding["custodyHelper"], **config["helper"])
    v3.fields(guard["timing"], sha256=binding["timingAdmissionSha256"])
    v3.fields(guard["fixture"], sha256=binding["fixtureReceiptSha256"])
    v3.validate_binding(binding, fixture)
    v3.validate_timing(timing, binding)
    v3.validate_turn(turn, "run", binding, guard["binding"]["sha256"])
    h.validate_uid_exclusivity(v3, guard["uidExclusivity"], guard, turn, binding)
    plan = h.sealed_json(config["plan"], main_owned=True)
    v3.fields(config["plan"], sha256=turn["watchdogPlanSha256"])
    v3.fields(plan, schema=1, kind="ALLDOC_V3_MAIN_EXACT_WATCHDOG_PLAN", authority="Main",
              runId=binding["runId"], nonce=binding["nonce"], bindingSha256=guard["binding"]["sha256"],
              lease=turn["lease"], noExistingAllDocUse=True, noOtherKnownAllDocJob=True,
              cancellationTraceSha256=timing["cancellationTraceSha256"])
    h.hex_id(plan["freshScopeEvidenceSha256"])
    return h, v3, config, guard, binding, turn, timing


def validate_remote_ready(h, v3, proof, guard, binding, turn, timing, boot, now):
    """The local pidfd supervisor alone cannot satisfy the remote action qualification."""
    v3.fields(proof, schema=1, kind="ALLDOC_V3_MAIN_REMOTE_CONTROLLER_READINESS", authority="Main",
              status="MAIN_VERIFIED_REMOTE_CONTROLLER_ARMED", controlScope="exact-android-instrumentation",
              localTransportOnly=False, bootId=boot, turnAdmissionSha256=guard["turn"]["sha256"], dispatchId=binding["runId"],
              turnId=turn["turnId"], lease=turn["lease"], planSha256=turn["watchdogPlanSha256"],
              selector=v3.SELECTOR, runner=v3.RUNNER, cancellationTraceSha256=timing["cancellationTraceSha256"])
    h.hex_id(proof["remoteReadinessEvidenceSha256"])
    h.exact_keys(proof["process"], ("pid", "startTicks"))
    require(proof["process"]["pid"] != os.getpid(), "Local-only watcher cannot qualify remote stop")
    observed = h.number(proof["verifiedMonotonicNs"], max(1, now - 7 * NS), now)
    h.number(proof["armedUntilMonotonicNs"], observed + 1, observed + 120 * NS)


def process_row(pid):
    raw = read_small(Path(f"/proc/{pid}/stat"), 4096)
    require(raw.startswith(f"{pid} (".encode()), "Unqualified local process")
    values = raw[raw.rindex(b") ") + 2:].split()
    return values[0], int(values[1]), int(values[19])


def process_args(pid):
    raw = read_small(Path(f"/proc/{pid}/cmdline"), 16384)
    require(raw.endswith(b"\x00"), "Unqualified local argv")
    return [os.fsdecode(arg) for arg in raw[:-1].split(b"\x00")]


def owned_identity(pid, parent, expected):
    require(Path(f"/proc/{pid}").stat().st_uid == os.geteuid(), "Local process owner differs")
    state, ppid, birth = process_row(pid)
    require(state not in (b"Z", b"X", b"x") and ppid == parent and process_args(pid) == expected,
            "Local process is not the bound collector child")
    return {"pid": pid, "parentPid": ppid, "startTicks": birth}


def client_argv(v3, binding):
    remote = ["am", "instrument", "--user", "0", "-w", "-r"]
    for key, value in {**v3.ARGS, "alldocEvidenceNonce": binding["nonce"]}.items():
        remote.extend(("-e", key, value))
    return [binding["adb"]["path"], "-H", "127.0.0.1", "-P", "5037", "-s", binding["serial"],
            "shell", "-T", shlex.join(remote + [v3.RUNNER])]


def child_pids(parent):
    path = Path(f"/proc/{parent}/task/{parent}/children")
    try:
        return [int(value) for value in read_small(path, 4096).split()]
    except FileNotFoundError:
        return []


def find_client(parent, expected):
    matches = []
    for pid in child_pids(parent):
        try:
            if process_args(pid) == expected:
                matches.append(pid)
        except (FileNotFoundError, ProcessLookupError, ValueError):
            continue
    require(len(matches) <= 1, "Multiple apparent instrumentation transports")
    if not matches:
        return None
    pid = matches[0]
    try:
        first = owned_identity(pid, parent, expected)
        fd = os.pidfd_open(pid)
    except (FileNotFoundError, ProcessLookupError):
        return None
    try:
        require(owned_identity(pid, parent, expected) == first, "Local transport birth identity changed")
    except BaseException:
        os.close(fd)
        raise
    return first, fd


def exited(fd):
    poll = select.poll()
    poll.register(fd, select.POLLIN)
    return bool(poll.poll(0))


def wait_exited(fd, deadline):
    poll = select.poll()
    poll.register(fd, select.POLLIN)
    return bool(poll.poll(max(0, (deadline - time.monotonic_ns()) // 1_000_000)))


def interrupt_client(h, v3, root, guard, binding, turn, ready_sha, identity, fd, parent, expected, deadline):
    admission_evidence(h, v3, root, guard, binding, turn, ready_sha)
    with h.executable(guard["broker"]) as broker:
        h.live_lease(broker, guard["broker"]["readerActor"], turn["lease"], 8000, deadline)
    if exited(fd):
        return False
    require(owned_identity(identity["pid"], parent, expected) == identity, "Original local ADB identity changed")
    require(time.monotonic_ns() < deadline, "Owned client containment deadline expired")
    signal.pidfd_send_signal(fd, signal.SIGTERM)
    return True


def stop_spawn_gate(fd, identity, launch, deadline):
    if exited(fd):
        return False
    require(owned_identity(identity["pid"], os.getpid(), launch) == identity, "Collector fence identity differs")
    signal.pidfd_send_signal(fd, signal.SIGSTOP)
    while time.monotonic_ns() < deadline and not exited(fd):
        if process_row(identity["pid"])[0] in (b"T", b"t"):
            return True
        time.sleep(0.01)
    return False


def unclassified_children(parent, client, fd, expected):
    unknown = []
    for pid in child_pids(parent):
        if client is not None and fd is not None and pid == client["pid"] and not exited(fd):
            try:
                if owned_identity(pid, parent, expected) == client:
                    continue
            except (OSError, ValueError):
                pass
        unknown.append(pid)
    return unknown


def fence(h, v3, root, guard, binding, turn, ready_sha, expected, launch, collector, collector_fd,
          client, client_fd, deadline, outcome):
    """Stop the owned collector's spawn gate, then contain a proven local transport."""
    acquired = None
    gate_closed = False
    uncertain_children = True
    try:
        if collector is not None and collector_fd is not None:
            gate_closed = stop_spawn_gate(collector_fd, collector, launch, min(deadline, time.monotonic_ns() + NS // 4))
        outcome["spawnGateStopped"] = gate_closed
        if gate_closed:
            if client_fd is None:
                acquired = find_client(collector["pid"], expected)
                if acquired is not None:
                    client, client_fd = acquired
                    outcome["observedLocalClient"] = client
            unknown = unclassified_children(collector["pid"], client, client_fd, expected)
            uncertain_children = bool(unknown)
            outcome["unclassifiedLocalChildCount"] = len(unknown)
        if client_fd is not None and not exited(client_fd) and not outcome["localClientInterrupted"]:
            outcome["observedOriginalClientRunningAtFence"] = True
            if interrupt_client(h, v3, root, guard, binding, turn, ready_sha, client, client_fd,
                                client["parentPid"], expected, min(deadline, time.monotonic_ns() + NS // 2)):
                outcome["localClientInterrupted"] = True
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        outcome["localFenceError"] = str(error)
    finally:
        # The collector is this supervisor's exact local child. A stopped
        # process cannot handle SIGTERM without being resumed.
        if collector is not None and collector_fd is not None and not exited(collector_fd):
            try:
                require(owned_identity(collector["pid"], os.getpid(), launch) == collector, "Collector fence identity differs")
                signal.pidfd_send_signal(collector_fd, signal.SIGKILL if gate_closed else signal.SIGTERM)
                outcome["ownedCollectorFenceRequested"] = True
            except (OSError, ValueError) as error:
                outcome["collectorFenceError"] = str(error)
        client_idle = client_fd is not None and wait_exited(client_fd, min(deadline, time.monotonic_ns() + NS // 4))
        collector_idle = collector_fd is not None and wait_exited(collector_fd, deadline)
        outcome["originalLocalClientExitVerified"] = client_idle
        outcome["collectorExitVerified"] = collector_idle
        outcome["unresolvedLocalFence"] = uncertain_children or not collector_idle or not client_idle
        if acquired is not None:
            os.close(acquired[1])


def request_pair(h, v3, root, phase, guard, binding, turn):
    req = h.strict_json(h.read_local(root / (phase + "-guard.request.json"), CAP, main_owned=True))
    h.validate_request(v3, req, guard, binding, turn)
    require(req["phase"] == phase, "Run phase file differs")
    reply = h.strict_json(h.read_local(root / (phase + "-guard.stdout"), CAP, main_owned=True))
    return req, v3.guard_snapshot(reply, req, binding, turn)


def admission_evidence(h, v3, root, guard, binding, turn, ready_sha):
    _, before = request_pair(h, v3, root, "before", guard, binding, turn)
    _, admitted = request_pair(h, v3, root, "admission", guard, binding, turn)
    require(v3.preservation_witness(before, turn) == v3.preservation_witness(admitted, turn),
            "Predispatch preservation differed")
    require(admitted["watchdog"]["readinessReceiptSha256"] == ready_sha, "Run used different readiness bytes")


def publish(path, value, replace=False):
    raw = encode(value)
    temp = path.with_name(path.name + "." + str(os.getpid()) + ".tmp")
    with os.fdopen(os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as stream:
        stream.write(raw)
    if replace:
        os.replace(temp, path)
    else:
        os.link(temp, path)
        temp.unlink()
    return sha(raw)


def terminal_proof(h, v3, root, guard, binding, turn, before, observed, ready_pin, identity, expected):
    request = h.strict_json(h.read_local(root / "terminal-guard.request.json", CAP, main_owned=True))
    h.validate_request(v3, request, guard, binding, turn)
    v3.fields(request, phase="terminal", junitSingletonObserved=True)
    raw = h.read_local(root / "junit.stdout", v3.READ_LIMIT, main_owned=True)
    require((root / "junit.stderr").stat().st_size == 0 and v3.junit_pass(raw.decode("utf-8")),
            "Ordered singleton terminal stdout is absent")
    scope = {key: before[key] for key in ("authority", "dispatchId", "turnId", "turnAdmissionSha256", "lease",
                                          "planSha256", "runner", "selector", "bootId", "process")}
    return {
        "schema": 1, "kind": "ALLDOC_V3_MAIN_WATCHDOG_ACTION_PROOF", **scope, "action": "already-quiescent",
        "readinessReceiptSha256": ready_pin["sha256"], "dispatchObservedMonotonicNs": observed,
        "actionObservedMonotonicNs": time.monotonic_ns(),
        "dispatchEvidenceSha256": sha(encode({"process": identity, "argvSha256": sha(encode(expected))})),
        "actionEvidenceSha256": sha(encode({"terminalRequestSha256": sha(encode(request)), "junitStdoutSha256": sha(raw)})),
    }


@contextmanager
def verified_fd(h, path, expected):
    require(sys.platform == "linux" and hasattr(os, "memfd_create"), "Linux sealed memory descriptors are required")
    raw = h.read_local(path, 1024 * 1024)
    require(sha(raw) == expected, "Child source changed")
    fd = os.memfd_create(path.name, os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
    try:
        with os.fdopen(os.dup(fd), "wb") as stream:
            stream.write(raw)
        # Linux UAPI values from linux/fcntl.h, for Python builds that omit
        # these symbols despite an available kernel fcntl implementation.
        add_seals = getattr(fcntl, "F_ADD_SEALS", 1033)
        get_seals = getattr(fcntl, "F_GET_SEALS", 1034)
        seals = (getattr(fcntl, "F_SEAL_WRITE", 0x0008) | getattr(fcntl, "F_SEAL_GROW", 0x0004)
                 | getattr(fcntl, "F_SEAL_SHRINK", 0x0002) | getattr(fcntl, "F_SEAL_SEAL", 0x0001))
        fcntl.fcntl(fd, add_seals, seals)
        require(fcntl.fcntl(fd, get_seals) & seals == seals, "Child source descriptor is missing required seals")
        os.lseek(fd, 0, os.SEEK_SET)
        yield fd
    finally:
        os.close(fd)


def collector_command(h, guard, directory, report_fd, collector_fd, deadline):
    args = [sys.executable, "-I", "-B", "-c", CHILD, str(os.getpid()), str(deadline), str(report_fd), str(collector_fd),
            h.REPORT_SHA, h.COLLECT_SHA, str(directory),
            "--admission", guard["binding"]["path"], "--admission-sha256", guard["binding"]["sha256"],
            "--fixture-admission", guard["fixture"]["path"], "--timing-admission", guard["timing"]["path"],
            "run", "--turn", guard["turn"]["path"], "--turn-sha256", guard["turn"]["sha256"]]
    return args


def supervise(h, v3, config, guard, binding, turn, timing):
    require(sys.platform == "linux" and hasattr(os, "pidfd_open") and hasattr(signal, "pidfd_send_signal"),
            "Linux pidfd supervision is required")
    boot = h.BOOT_ID.read_text().strip()
    proof = h.sealed_json(config["remoteReady"], main_owned=True)
    validate_remote_ready(h, v3, proof, guard, binding, turn, timing, boot, time.monotonic_ns())
    remote_pid = proof["process"]["pid"]
    state, _, birth = process_row(remote_pid)
    require(state in (b"R", b"S") and Path(f"/proc/{remote_pid}").stat().st_uid == os.geteuid()
            and birth == proof["process"]["startTicks"], "Independent remote controller is absent or changed")
    parent = h.local_path(binding["outputParent"])
    root = parent / ("worksheet-required-miss-v3-" + binding["runId"])
    require(not root.exists() and not root.is_symlink(), "Run identity was already consumed")
    state_path = Path(guard["watchdogStatePath"])
    require(state_path.is_absolute() and state_path.parent == h.local_path(str(state_path.parent))
            and state_path.name and not state_path.exists() and not state_path.is_symlink(), "Unfresh watchdog state path")
    ready_path = state_path.with_suffix(state_path.suffix + ".armed")
    action_path = state_path.with_suffix(state_path.suffix + ".action")
    outcome_path = state_path.with_suffix(state_path.suffix + ".outcome")
    require(all(not path.exists() and not path.is_symlink() for path in (ready_path, action_path, outcome_path)),
            "Existing watchdog evidence cannot be overwritten")

    started = time.monotonic_ns()
    read_deadline = started + 2 * NS
    with h.executable(guard["broker"]) as broker:
        remaining = h.live_lease(broker, guard["broker"]["readerActor"], turn["lease"], 113000, read_deadline)
    expires = min(proof["armedUntilMonotonicNs"], started + remaining * 1_000_000)
    require(expires - time.monotonic_ns() >= 111 * NS, "Insufficient independent exact-claim reserve")
    identity = {"pid": os.getpid(), "startTicks": process_row(os.getpid())[2]}
    common = {
        "schema": 1, "kind": "ALLDOC_V3_MAIN_WATCHDOG_STATE", "authority": "Main", "independent": True,
        "dispatchId": binding["runId"], "turnId": turn["turnId"], "turnAdmissionSha256": guard["turn"]["sha256"],
        "lease": turn["lease"], "planSha256": turn["watchdogPlanSha256"], "runner": v3.RUNNER, "selector": v3.SELECTOR,
        "bootId": boot, "dispatchBudgetMs": 62000, "terminalBudgetMs": 7000, "releaseReserveMs": 8000, "process": identity,
    }
    ready = common | {"state": "ARMED", "observedMonotonicNs": time.monotonic_ns(), "armedUntilMonotonicNs": expires,
                      "remoteControllerReadiness": config["remoteReady"]}
    ready_pin = {"path": str(ready_path), "sha256": publish(ready_path, ready)}
    require(publish(state_path, ready) == ready_pin["sha256"], "Readiness bytes differ")
    env = os.environ.copy()
    env.update(ALLDOC_V3_GUARD_CONFIG=config["guardConfig"]["path"], ALLDOC_V3_GUARD_CONFIG_SHA256=config["guardConfig"]["sha256"])
    expected = client_argv(v3, binding)
    client = None
    client_fd = None
    collector_fd = None
    collector_identity = None
    launch = None
    seen_at = None
    last_scan_without_client = time.monotonic_ns()
    outcome = {"schema": 1, "runId": binding["runId"], "turnId": turn["turnId"], "ordinaryRemoteStopIssued": False,
               "localClientInterrupted": False, "terminalEvidencePublished": False, "remoteStatus": "unverified"}
    try:
        directory = Path(__file__).resolve().parent
        with ExitStack() as held:
            report_fd = held.enter_context(verified_fd(h, directory / "worksheet_report.py", h.REPORT_SHA))
            source_fd = held.enter_context(verified_fd(h, directory / "collect.py", h.COLLECT_SHA))
            launch = collector_command(h, guard, directory, report_fd, source_fd, expires - RELEASE_NS)
            child = subprocess.Popen(launch, env=env, pass_fds=(report_fd, source_fd))
            collector_fd = os.pidfd_open(child.pid)
            collector_identity = owned_identity(child.pid, os.getpid(), launch)
        while time.monotonic_ns() < expires - RELEASE_NS - FENCE_NS:
            if client is None:
                found = find_client(child.pid, expected)
                if found is not None:
                    client, client_fd = found
                    admission_evidence(h, v3, root, guard, binding, turn, ready_pin["sha256"])
                    seen_at = time.monotonic_ns()
                    outcome["observedLocalClient"] = client
                else:
                    last_scan_without_client = time.monotonic_ns()
            elif exited(client_fd):
                outcome["observedLocalClientExit"] = True
                if not outcome["terminalEvidencePublished"] and not outcome["localClientInterrupted"]:
                    try:
                        action = terminal_proof(h, v3, root, guard, binding, turn, ready, seen_at, ready_pin, client, expected)
                    except (OSError, KeyError, ValueError):
                        pass
                    else:
                        action_pin = {"path": str(action_path), "sha256": publish(action_path, action)}
                        publish(state_path, common | {"state": "TERMINAL", "observedMonotonicNs": time.monotonic_ns(),
                                "readiness": ready_pin, "action": action["action"], "actionProof": action_pin}, replace=True)
                        outcome["terminalEvidencePublished"] = True
            elif time.monotonic_ns() >= min(last_scan_without_client + DISPATCH_NS, expires - RELEASE_NS - 7 * NS):
                outcome["observedOriginalClientRunningAtLimit"] = True
                if not outcome["localClientInterrupted"]:
                    if interrupt_client(h, v3, root, guard, binding, turn, ready_pin["sha256"], client, client_fd,
                                        child.pid, expected, min(expires - RELEASE_NS - FENCE_NS, time.monotonic_ns() + NS)):
                        outcome["localClientInterrupted"] = True
            if child.poll() is not None:
                outcome["collectorExitCode"] = child.returncode
                break
            time.sleep(0.025)
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        outcome["failure"] = str(error)
    finally:
        ordinary_done = outcome.get("collectorExitCode") == 0 and outcome["terminalEvidencePublished"]
        if not ordinary_done:
            try:
                publish(state_path, common | {"state": "REVOKED", "observedMonotonicNs": time.monotonic_ns()}, replace=True)
                outcome["readinessRevoked"] = True
            except (OSError, ValueError) as error:
                outcome["revocationError"] = str(error)
            fence(h, v3, root, guard, binding, turn, ready_pin["sha256"], expected, launch, collector_identity,
                  collector_fd, client, client_fd, expires - RELEASE_NS, outcome)
        if client_fd is not None:
            outcome["originalLocalClientStillRunning"] = not exited(client_fd)
            os.close(client_fd)
        if collector_fd is not None:
            outcome["collectorStillRunning"] = not exited(collector_fd)
            os.close(collector_fd)
        publish(outcome_path, outcome)
    return outcome


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("mode", choices=("check", "supervise"))
    args = parser.parse_args()
    try:
        bundle = load_config(args.config, args.sha256)
        if args.mode == "check":
            h, v3, config, guard, binding, turn, timing = bundle
            validate_remote_ready(h, v3, h.sealed_json(config["remoteReady"], main_owned=True), guard, binding, turn,
                                  timing, h.BOOT_ID.read_text().strip(), time.monotonic_ns())
            print(json.dumps({"staticJoinVerified": True, "remoteActionTaken": False}))
            return 0
        result = supervise(*bundle)
        print(json.dumps(result))
        return 0 if result.get("collectorExitCode") == 0 and result["terminalEvidencePublished"] else 1
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        print("REFUSED: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
