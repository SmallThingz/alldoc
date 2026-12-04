"""One Main-owned current39 maintenance attempt for the retained Reader task 41270."""
import argparse
import ast
import hashlib
import json
import math
import os
from contextlib import ExitStack
from pathlib import Path
import re
import select
import shlex
import subprocess
import sys
import time
from types import SimpleNamespace

STATIC_SHA = "55985d3d0352a5f3d5b6a6e5efd7b4e2c2225ba58021978bee65a16d17680c88"
KEEPER_SHA = "7c8480e365a890a6d2ef0528c37482e2e293e25ba58a61c533303bc05c55519c"
TASK = 41270
TASK_ID = str(TASK)
AFFINITY = "10906:app.smallthingz.alldoc.reader.fixture"
DESCRIPTOR = f"Task{{9d08146 #{TASK} type=standard A={AFFINITY}}}"
MAX_OUTPUT = 4 * 1024 * 1024
CLAIM_CAP = 120
RELEASE_RESERVE = 15
READBACK_RESERVE = 20
MUTATION_WAIT = 25
READ_WAIT = 8
FRESH_SECONDS = 5
RECENT_BOUNDARY = re.compile(
    r"(?m)^[ \t]*(?:\* (?:Recent #\d+: [^\n]+|RecentTaskInfo #\d+:[ \t]*)"
    r"|Visible recent tasks \(most recent first\):)[ \t]*$"
)
TASK_REFERENCE = re.compile(r"(?<![\w])(?:#41270|t41270|(?:taskId|rootTaskId|id)=41270)\b")
DUMP_ERROR = re.compile(
    r"permission den(?:ial|ied)|securityexception|remoteexception|dump timeout|timed out|truncated"
    r"|unknown command|can.t find service|^\s*error:", re.I | re.M,
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def absolute(value):
    require(isinstance(value, str) and Path(value).is_absolute(), "Expected absolute bound path")
    path = Path(value)
    require(".." not in path.parts and not path.is_symlink(), "Unsafe bound path")
    return path


def read_bytes(path, expected=None, limit=MAX_OUTPUT):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= limit,
            f"Missing or oversized regular input: {path.name}")
    with path.open("rb") as stream:
        raw = stream.read(limit + 1)
    require(len(raw) <= limit, f"Input exceeded limit: {path.name}")
    if expected is not None:
        require(digest(raw) == expected, f"Changed input bytes: {path.name}")
    return raw


def bundle_slot(root, slot):
    path = root / slot
    require(path.resolve() == path, f"Bundle slot traverses a symlink: {slot}")
    return path


def definitions(path, raw, names, dependencies):
    wanted = set(names.split())
    selected = []
    for node in ast.parse(raw, filename=str(path)).body:
        if isinstance(node, ast.FunctionDef) and node.name in wanted:
            selected.append(node)
            wanted.remove(node.name)
        elif (isinstance(node, ast.Assign) and len(node.targets) == 1
              and isinstance(node.targets[0], ast.Name) and node.targets[0].id in wanted):
            selected.append(node)
            wanted.remove(node.targets[0].id)
    require(not wanted, f"Missing pinned definitions in {path.name}")
    namespace = dict(dependencies)
    exec(compile(ast.Module(body=selected, type_ignores=[]), str(path), "exec"), namespace)
    return SimpleNamespace(**namespace)


def source_contracts(input_root):
    def pinned(slot, sha, names, dependencies):
        path = bundle_slot(input_root, slot)
        return definitions(path, read_bytes(path, sha), names, dependencies)

    current = pinned(
        "signed39-collector.py", "4b680c4c73e424c1d785ec819c7f7c6ab12c5705b9b9a393caf7180897483c3b",
        """APP TESTS UIQA RUNNER MOUNTED_SELECTORS CLEANUP_RUNNER PACKAGES FAMILY
        TESTS_SIGN_JOIN_SHA256 TESTS_DEX_METADATA_SHA256 LEASE_ACTOR LEASE_CLI LEASE_REQUEST
        PORTRAIT_VIEWPORT SOURCE_CHECKPOINT SOURCE_TREE STATIC_PRODUCER_SHA256 STATIC_SDK_TOOL_SHA256
        FIXTURE_ACTIVITY MAIN_ACTIVITY HELPER_ACTIVITY INVOKER_SERVICE INVOKER_CLASS
        require field_rows live_activity_text require_instrumentation_idle bind_external_caller
        display0_viewport require_single_caller_window scene package_state app_data valid_runner_registration
        strict_json validate_expected_lease validate_live_lease require_bound_pair fixture_receipt
        installed_fixture_admission""",
        {"re": re, "json": json, "math": math, "Path": Path, "shlex": shlex, "hashlib": hashlib},
    )
    contract = pinned(
        "source111/maintenance_contract.py", "1496c438ed6d95c14a950dd59f17f1114445408ff508622d0daffba4a08e8908",
        "ROOT ROLES PHASES require adb_tail parse_terminal", {"re": re, "shlex": shlex},
    )
    r3 = pinned(
        "source111/ordinary_fullscreen_contract.py",
        "3c530264114df1f3ea2bc15c217e66e8ea7678ced5f04fd660941f621ad28780",
        """TARGETS PACKAGE CALLER COMPONENT TASK ACTIVITY require task_descriptor activity_records
        active_tasks validate_supervisor_tasks component_name recent_tasks rotation_history_target_sources
        validate_task_dump""",
        {"re": re, "hashlib": hashlib},
    )
    install = pinned("source111/install_caller_contract.py",
                     "3efcf77196ab40bda195623c1219954e4a67fb594e99b4b9e01089b47e4250eb",
                     "validate_install_caller", {"re": re})
    topology_path = bundle_slot(input_root, "source111/current_topology_contract.py")
    topology_raw = read_bytes(topology_path, "fbd7cde43afa9f716b7a9145983eaa2d715428e2fc6fcb4c743866e070c94383")
    # Plain current39 activities does not print the optional preferred hint.
    # Keep every root/window/history join and check any preferred hint actually present.
    old_guard = (
        b"    require(one(slines, 'mPreferredTopFocusableRootTask=') == root and\n"
        b"            one(slines, 'mLastFocusedRootTask=') == root, 'Focus root hints disagree')\n"
    )
    new_guard = (
        b"    preferred = [line.strip().split('=', 1)[1] for line in slines\n"
        b"                 if line.strip().startswith('mPreferredTopFocusableRootTask=')]\n"
        b"    require(preferred in ([], [root]) and\n"
        b"            one(slines, 'mLastFocusedRootTask=') == root, 'Focus root hints disagree')\n"
    )
    require(topology_raw.count(old_guard) == 1, "Unknown pinned focus-root guard")
    topology = definitions(
        topology_path, topology_raw.replace(old_guard, new_guard),
        "_INSTALL_CALLER_CONTRACT FOCUSED_TOPOLOGY_SELECTOR FOCUSED_TOPOLOGY_SCHEMA focused_caller_topology",
        {**{name: getattr(r3, name) for name in (
            "require", "CALLER", "TARGETS", "ACTIVITY", "TASK", "COMPONENT", "PACKAGE",
            "validate_task_dump", "task_descriptor", "component_name")},
         "re": re, "SimpleNamespace": SimpleNamespace, "validate_install_caller": install.validate_install_caller},
    )

    revision = bundle_slot(input_root, "source111/process_observation_revision.py")
    tree = ast.parse(read_bytes(revision, "38a9e010d21632b7db753bd1b40be3d4bc4d4e9446c93e7ece1ef57f9292dd7e"),
                     filename=str(revision))
    names = {"complete_lines", "one", "intent", "recent_bindings"}
    retained_definitions = [node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name in names]
    controller = next(node for node in tree.body if isinstance(node, ast.ClassDef) and node.name == "Controller")
    retained_definitions.append(next(node for node in controller.body if isinstance(node, ast.FunctionDef)
                            and node.name == "no_instrumentation"))
    recents = {"re": re, "require": require, "r3": r3, "contract": contract, "TARGET": current.FAMILY,
               "FLAGS": {"reader": "0x10008000", "androidx": "0x10000000"}}
    exec(compile(ast.Module(body=retained_definitions, type_ignores=[]), str(revision), "exec"), recents)
    normalize = recents["complete_lines"]
    # Keep the prior presentation normalization and every actual lastActiveTime.
    recents["complete_lines"] = lambda block, task_id: normalize(block, "")
    return current, contract, r3, topology, SimpleNamespace(**recents)


def marked_dump(kind, text):
    marker = "ALLDOC_TASK_SCAN_COMPLETE_" + kind
    require(text.count(marker) == 1 and text.rstrip().endswith("\n" + marker),
            f"Incomplete {kind} observation")
    return text[:text.index(marker)].rstrip() + "\n"


def marked_tail(kind, *words):
    command = shlex.join(words)
    marker = "ALLDOC_TASK_SCAN_COMPLETE_" + kind
    return ["shell", command + " && printf '\\n" + marker + "\\n'"]


def data_rows(rows):
    require(len(rows) == 35 and len({row[66:] for row in rows}) == 35 and
            all(re.fullmatch(r"[0-9a-f]{64}  (?:files|databases|shared_prefs)/[^\r\n]+", row) for row in rows),
            "Expected exactly 35 unique path/digest pairs")
    return sorted(rows)


def keeper_evidence(current, input_root, static_path):
    keeper = current.strict_json(read_bytes(bundle_slot(input_root, "KEEPER.json"), KEEPER_SHA))
    retained = absolute(keeper["root"])
    require(retained.is_dir() and retained.resolve() == retained, "Exact DC actual08 original directory required")
    originals = {}
    for name, pin in keeper["files"].items():
        require(re.fullmatch(r"[A-Za-z0-9_.-]+", name) and name not in (".", ".."), "Unsafe keeper basename")
        raw = read_bytes(retained / name, pin["sha256"])
        require(len(raw) == pin["bytes"], "Keeper byte count changed")
        originals[name] = raw
    result = current.strict_json(originals["RESULT.json"])
    require(keeper["release"]["released"] is True and keeper["original"]["exitCode"] == 1
            and result["junitPass"] is False and result["preserved"] is False and result["appDataFileCount"] == 35
            and result["targetAppSha256"] == current.PACKAGES[current.APP][1]
            and result["testBinding"] == {"apkSha256": current.PACKAGES[current.TESTS][1],
                                         "signJoinSha256": current.TESTS_SIGN_JOIN_SHA256,
                                         "selectorMetadataSha256": current.TESTS_DEX_METADATA_SHA256}
            and result["staticFixtureAdmissionSha256"] == STATIC_SHA and result["preservationChecks"]["packages"]
            and result["preservationChecks"]["appData"] and result["preservationChecks"]["installedFixture"],
            "Keeper current39 failure or preservation binding differs")
    lease_check = result["leaseCheck"]
    require(lease_check["passed"] is True and lease_check["exitCode"] == 0
            and lease_check["argv"] == [current.LEASE_CLI, "--actor", current.LEASE_ACTOR]
            and lease_check["request"] == current.LEASE_REQUEST, "Keeper Main broker identity join differs")
    owner = lease_check["observedLease"]["actor"]
    require(isinstance(owner, str) and re.fullmatch(r"[0-9a-f]{64}", owner),
            "Keeper native Main actor is unavailable")
    static, _ = current.fixture_receipt(static_path, STATIC_SHA)
    require(static == result["staticFixtureAdmission"], "Keeper/static fixture receipt join differs")
    after_data = data_rows(originals["after-app-data.stdout"].decode("utf-8").splitlines())
    require(after_data == data_rows(originals["before-app-data.stdout"].decode("utf-8").splitlines()),
            "Keeper app data is inconsistent")

    pins = {}
    for row in originals["SHA256SUMS"].decode("utf-8").splitlines():
        sha, name = row.split("  ", 1)
        require(re.fullmatch(r"[0-9a-f]{64}", sha) and name not in pins, "Unknown keeper manifest row")
        pins[name] = sha

    def historical_read(label, *argv):
        rows = [row for row in result["commands"] if row["label"] == label]
        require(len(rows) == 1, "Missing/duplicate keeper package receipt")
        row = rows[0]
        require(row["argv"] == list(argv) and row["exitCode"] == 0
                and row["stdout"] == label + ".stdout" and row["stderr"] == label + ".stderr",
                "Keeper package command binding differs")
        require(not read_bytes(retained / row["stderr"], pins[row["stderr"]]), "Keeper package stderr present")
        return read_bytes(retained / row["stdout"], pins[row["stdout"]]).decode("utf-8")

    packages = current.package_state(historical_read, "after")
    return (retained, owner, static, packages, result["installedFixtureBefore"], after_data,
            originals["after-recents.stdout"].decode("utf-8"))


def require_main_channel(pty):
    require(os.isatty(0) and os.ttyname(0) == pty and os.tcgetpgrp(0) == os.getpgrp(),
            "Sealed Main PTY is not the foreground input channel")
    status = select.poll()
    status.register(0, select.POLLHUP | select.POLLERR | select.POLLNVAL)
    require(not status.poll(0), "Main PTY input channel disconnected")


def recents_sections(raw):
    full_header = "\n  Recent tasks:\n"
    visible_header = "\n  Visible recent tasks (most recent first):\n"
    require(raw.count(full_header) == raw.count(visible_header) == 1, "Unknown Recents section framing")
    preamble, sections = raw.split(full_header)
    require(sections.count(visible_header) == 1, "Recents sections out of order")
    _, visible = sections.split(visible_header)
    require(re.fullmatch(
        r"ACTIVITY MANAGER RECENT TASKS \(dumpsys activity recents\)\n"
        r"mRecentsUid=[0-9]+\nmRecentsComponent=[^\n]+\n"
        r"mFreezeTaskListReordering=(?:true|false)\n"
        r"mFreezeTaskListReorderingPendingTimeout=(?:true|false)\nmHiddenTasks=\[[^\n]*\]",
        preamble,
    ), "Unknown Recents preamble or hidden-task position")
    require(raw.count("mHiddenTasks=") == 1, "Duplicate or misplaced hidden-task list")
    rows = re.split(r"(?m)^[ \t]*\* RecentTaskInfo #[0-9]+:[ \t]*\n", visible)
    require(len(rows) > 1 and not rows[0].strip(), "Unknown visible Recents section framing")
    for block in rows[1:]:
        # Current39 plain dump has no visible footer. Validate the last row
        # exactly like every other row before anything can be cut from the view.
        fields = [line.strip() for line in block.splitlines() if line.strip()]
        require(fields, "Empty visible recent row")
        identity = re.fullmatch(r"id=[0-9]+ userId=[0-9]+ hasTask=(true|false) lastActiveTime=[0-9]+",
                                fields[0])
        require(identity is not None, "Unknown visible recent identity")
        patterns = [r"baseIntent=Intent \{ [^\n]+ \}"]
        if identity[1] == "true":
            patterns.extend((r"baseActivity=\{[^{}]+\}", r"topActivity=\{[^{}]+\}"))
        patterns.extend((r"realActivity=\{[^{}]+\}",
                         r"isExcluded=(?:true|false) activityType=[a-z_]+ windowingMode=[a-z_-]+ "
                         r"supportsMultiWindow=(?:true|false)",
                         r"taskDescription \{ [^{}\n]+ \}"))
        require(len(fields) == 1 + len(patterns)
                and all(re.fullmatch(pattern, row) for pattern, row in zip(patterns, fields[1:])),
                "Unknown visible recent fields or footer")


def recents_view(current, recent, text, selected):
    filtered = marked_dump("recents", text)
    recents_sections(filtered)
    view = recent.recent_bindings(text)
    present = TASK_ID in view["full"] or TASK_ID in view["visible"]
    require(view["owned"] == ({TASK_ID: "reader"} if present else {}), "Unexpected recent fixture identity")
    if present:
        full, visible = view["full"][TASK_ID], view["visible"][TASK_ID]
        metadata = [row for row in full["completeLines"] if row.startswith("userId=")]
        require(full["descriptor"] == DESCRIPTOR and full["user"] == visible["user"] == "0"
                and full["activities"] == "[]" and visible["hasTask"] == "false"
                and [line for line in full["completeLines"] if line.startswith("affinity=")] == [f"affinity={AFFINITY}"]
                and [line for line in full["completeLines"] if line.startswith("taskId=")] == [
                    f"taskId={TASK} rootTaskId={TASK}"]
                and len(metadata) == 1 and re.fullmatch(
                    r"userId=0 effectiveUid=u0a906 mCallingUid=u0a906 mUserSetupComplete=true "
                    r"mCallingPackage=app\.smallthingz\.alldoc mCallingFeatureId=null", metadata[0]),
                "Reader task token, UID, caller, affinity or root differs")
        if selected is not None:
            require((full, visible) == selected, "Reader full or visible row differs from keeper")
        spans = []
        boundaries = list(RECENT_BOUNDARY.finditer(filtered))
        for index, start in enumerate(boundaries):
            end = boundaries[index + 1].start() if index + 1 < len(boundaries) else len(filtered)
            chunk = filtered[start.start():end]
            if start[0].lstrip().startswith("* ") and TASK_REFERENCE.search(chunk):
                require(DESCRIPTOR in start[0] or (
                    "RecentTaskInfo #" in start[0] and re.search(r"(?m)^\s*id=41270 userId=0 hasTask=false ", chunk)),
                    "Reader identity referenced by another row")
                spans.append((start.start(), end))
        require(len(spans) == 2, "Could not isolate exact Reader row pair")
        for start, end in reversed(spans):
            filtered = filtered[:start] + filtered[end:]
    require(not current.FAMILY.search(filtered) and not TASK_REFERENCE.search(filtered),
            "Unexpected AllDoc-family or selected task reference in remaining Recents")
    others = (view["preamble"], view["hidden"],
              [(key, view["full"][key]) for key in view["fullOrder"] if key != TASK_ID],
              [(key, view["visible"][key]) for key in view["visibleOrder"] if key != TASK_ID])
    return view, present, filtered, others


def require_owned_process_idle(current, raw):
    packages = {name: current.PACKAGES[name][0] for name in (current.APP, current.TESTS)}
    owner = re.compile(r"(?<![\w.])(?:" + "|".join(map(re.escape, packages)) + r")(?=[:/\s,}]|$)")
    app_ids = {str(uid) for uid in packages.values()}
    user_uids = {f"u0a{uid - 10000}" for uid in packages.values()}
    section_end = r"(?m)^  (?=[^ \t*\n])"
    sections = raw.split("\n  All known processes:\n")
    require(len(sections) == 2, "Complete known-process section required")
    known_parts = re.split(section_end, sections[1], maxsplit=1)
    require(len(known_parts) == 2, "Unterminated known-process section")
    known = known_parts[0]
    heads = list(re.finditer(r"(?m)^  \*[^\n]+$", known))
    require(heads and not known[:heads[0].start()].strip(), "Unknown ProcessRecord boundary")

    owned_pids = set()
    for index, head in enumerate(heads):
        end = heads[index + 1].start() if index + 1 < len(heads) else len(known)
        block = known[head.end():end]
        listed = re.findall(r"(?m)^    packageList=\{([^{}\n]+)\}$", block)
        header = re.fullmatch(r"  \*(?:APP|PERS)\* UID ([0-9]+) ProcessRecord\{[0-9a-f]+ "
                              r"([0-9]+):([^/\s{}]+)/([^\s{}]+)\}", head[0])
        require(header is not None, "Unrecognized process identity header")
        uid, pid, name, user_uid = header.groups()
        if uid not in app_ids and user_uid not in user_uids and not owner.search(name) and not any(
                owner.search(row) for row in listed):
            continue
        package = name.split(":", 1)[0]
        require(package in packages and listed == [package] and pid != "0" and pid not in owned_pids
                and uid == str(packages[package]) and user_uid == f"u0a{packages[package] - 10000}"
                and re.findall(r"(?m)^    user #([0-9]+) uid=([0-9]+)(?: |$)", block) == [("0", uid)],
                "Ambiguous APP/TEST process ownership or pending start")
        owned_pids.add(pid)
        states = [re.findall(rf"(?<![\w]){key}=([^\s]+)", block)
                  for key in ("curProcState", "mRepProcState", "setProcState")]
        require(states in ([["18"]] * 3, [["19"]] * 3)
                and re.findall(r"(?m)^    cached=(\S+) empty=(?:true|false)$", block) == ["true"]
                and re.findall(r"(?m)^    mIsReceivingBroadcast=(\S+)$", block) == ["false"]
                and re.findall(r"(?m)^    scheduleServiceTimeoutPending=(\S+)$", block) == ["false"]
                and not re.search(r"(?m)^    (?:Services|Executing Services|Activities|Broadcast Receivers):", block)
                and not re.search(
                    r"\b(?:pendingStart|hasForegroundActivities|hasForegroundServices|hasTopUi|"
                    r"hasOverlayUi|runningJob|executingJob)=true\b", block),
                "APP/TEST process is active or cached-idle work state is ambiguous")

    for title in ("Isolated process list (sorted by uid):", "All Active App Child Processes:", "mPendingStarts:"):
        sections = re.split(r"(?m)^  " + re.escape(title) + r"[ \t]*\n", raw)
        require(len(sections) <= 2, "Duplicate process work section")
        if len(sections) == 2:
            block = re.split(section_end, sections[1], maxsplit=1)[0]
            named_uid = re.findall(r"(?<![\w])(?:uid[= ]|/)([0-9]+|u0a[0-9]+)\b", block)
            parents = re.findall(r"\bppid=([0-9]+)\b", block)
            require(not owner.search(block) and not (set(named_uid) & (app_ids | user_uids))
                    and not (set(parents) & owned_pids), "APP/TEST pending or child process work observed")


class Attempt:
    """Main retains this object and its original Popen handles, including after a deadline."""

    def __init__(self):
        self.used = False
        self.root = None
        self.children = {}
        self.record = {"task": TASK, "role": "reader", "dispatch": "NOT_ATTEMPTED",
                       "outcome": "NOT_DISPATCHED", "release": "MAIN_OWNED_UNOBSERVED", "commands": {}}

    def save(self, name, payload):
        with (self.root / name).open("x", encoding="utf-8") as stream:
            json.dump(payload, stream, indent=2, allow_nan=False)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())

    def deadline(self):
        wall_deadline = time.monotonic() + self.lease["expires_at"] - time.time()
        return min(wall_deadline, self.expiry) - RELEASE_RESERVE

    def streams(self, stack, label, request):
        if request is None:
            stdin = subprocess.DEVNULL
        else:
            path = self.root / (label + ".request")
            with path.open("xb") as stream:
                stream.write(request)
            stdin = stack.enter_context(path.open("rb"))
        out = stack.enter_context((self.root / (label + ".stdout")).open("xb"))
        err = stack.enter_context((self.root / (label + ".stderr")).open("xb"))
        return stdin, out, err

    def spawn(self, label, argv, streams, deadline, fresh_samples=None):
        require(label not in self.record["commands"], "Command label already used")
        require_main_channel(self.pty)
        if fresh_samples is not None:
            self.fresh(fresh_samples)
        started = time.monotonic()
        require(started < min(deadline, self.deadline()), f"Command window closed: {label}")
        row = self.record["commands"][label] = {"startedMono": started, "state": "LAUNCH_UNKNOWN"}
        if label == "reader":
            self.record.update(dispatch="LAUNCH_UNKNOWN", outcome="TERMINAL_OR_OUTPUT_UNCERTAIN")
        stdin, out, err = streams
        handle = subprocess.Popen(argv, stdin=stdin, stdout=out, stderr=err, shell=False)
        self.children[label] = handle
        row.update(state="HANDLE_ATTACHED", pid=handle.pid)
        if label == "reader":
            self.record["dispatch"] = "HANDLE_ATTACHED"

    def observe(self, label):
        """Main may poll a known original even after return. This never dispatches or waits."""
        handle = self.children.get(label)
        return None if handle is None else handle.poll()

    def terminal(self, label, deadline):
        row = self.record["commands"][label]
        while True:
            remaining = min(deadline, self.deadline()) - time.monotonic()
            if remaining <= 0:
                row["state"] = "WAIT_WINDOW_EXPIRED"
                raise TimeoutError(f"Original handle retained: {label}")
            status = self.observe(label)
            if status is not None:
                row.update(state="HOST_TERMINAL", exitCode=status, endedMono=time.monotonic())
                if label == "reader":
                    self.record["dispatch"] = "HOST_TERMINAL"
                require(row["endedMono"] < min(deadline, self.deadline()), f"Late terminal: {label}")
                return status
            time.sleep(min(remaining, 0.025))

    def outputs(self, label):
        return tuple(read_bytes(self.root / (label + suffix)) for suffix in (".stdout", ".stderr"))

    def command(self, label, argv, deadline, request=None):
        deadline = min(deadline, time.monotonic() + READ_WAIT)
        with ExitStack() as stack:
            streams = self.streams(stack, label, request)
            self.spawn(label, argv, streams, deadline)
        status = self.terminal(label, deadline)
        return status, *self.outputs(label)

    def broker(self, label, deadline):
        current = self.current
        request = (json.dumps(current.LEASE_REQUEST, separators=(",", ":")) + "\n").encode()
        status, out, err = self.command(label, [current.LEASE_CLI, "--actor", current.LEASE_ACTOR], deadline, request)
        observed = current.validate_live_lease(self.lease, status, out, err)
        remaining = observed["remaining_seconds"]
        require(remaining <= self.lease["expires_at"] - self.lease["started_at"], "Broker remaining time exceeds claim")
        self.expiry = min(self.expiry, self.record["commands"][label]["startedMono"] + remaining)
        require(time.monotonic() < self.deadline(), "Broker reserve consumed")

    def read(self, label, *tail, deadline=None):
        limit = self.deadline() if deadline is None else deadline
        require(self.broker_admitted, "No live Main lease witness before ADB read")
        status, out, err = self.command(label, self.adb_prefix + list(tail), limit)
        require(status == 0 and out and not err, f"Failed, empty or diagnostic read: {label}")
        return out.decode("utf-8", "strict")

    def package_snapshot(self, phase):
        current = self.current
        packages = current.package_state(self.read, phase)
        fixture = current.installed_fixture_admission(self.read, phase + "-fixture")
        require(fixture["sdk"] >= 30, "Reader maintenance requires API30+")
        registration = self.read(phase + "-registration", "shell", "pm", "list", "instrumentation", current.APP)
        reader = f"instrumentation:{self.contract.ROLES['reader'][0]} (target={current.APP})"
        require(current.valid_runner_registration(registration) and registration.splitlines().count(reader) == 1,
                "Expected exactly one Reader registration targeting APP")
        rows = data_rows(current.app_data(self.read, phase))
        return packages, fixture, rows

    def scene(self, phase, cutoff):
        current = self.current
        tails = {
            "activities": marked_tail("activities", "dumpsys", "activity", "activities"),
            "recents": marked_tail("recents", "dumpsys", "activity", "recents"),
            "processes": marked_tail("processes", "dumpsys", "activity", "processes"),
            "input": marked_tail("input", "dumpsys", "input"),
            "ime": marked_tail("ime", "dumpsys", "input_method"),
        }
        capture_deadline = min(cutoff, time.monotonic() + FRESH_SECONDS)

        def sample(kind, label=None):
            return self.read(f"{phase}-{label or kind}", *tails[kind], deadline=capture_deadline)

        first = sample("activities", "activities-first")
        recents = sample("recents")
        last = sample("activities", "activities-last")
        processes = marked_dump("processes", sample("processes"))
        input_dump = marked_dump("input", sample("input"))
        ime = marked_dump("ime", sample("ime"))
        epoch = self.read(phase + "-clock", "shell", "date", "+%s", deadline=capture_deadline)
        require(re.fullmatch(r"[1-9][0-9]{9}\n?", epoch), "Invalid device epoch seconds")

        def project(text):
            result = self.topology.focused_caller_topology(
                self.topology.FOCUSED_TOPOLOGY_SELECTOR, text, expected_resumed=1)
            return result["topology"], current.field_rows(text, "mPreferredTopFocusableRootTask=")

        topology, preferred = project(first)
        require((topology, preferred) == project(last), "Active task bookends differ")
        expected_activity, token, _ = self.caller
        require(topology["focusedCaller"] == "topResumedActivity=" + expected_activity and
                topology["focusedWindow"].startswith("Window{" + token + " "),
                "Focused root/window joins a different caller")
        active = marked_dump("activities", last)
        live_first = "\n".join(current.live_activity_text(marked_dump("activities", first)))
        live_last = "\n".join(current.live_activity_text(active))
        require(all(not current.FAMILY.search(body) and not TASK_REFERENCE.search(body)
                    for body in (live_first, live_last)), "AllDoc-family or selected task in live activity tree")

        _, present, filtered, others = recents_view(current, self.recent, recents, self.selected)
        idle_observation = SimpleNamespace(read=lambda tail, label: processes,
                                          record={"commands": [{"terminalMonotonic": 0}]})
        self.recent.no_instrumentation(idle_observation)
        require_owned_process_idle(current, processes)
        require(input_dump.startswith("INPUT MANAGER (dumpsys input)\n") and
                "Input Manager Service (Java) State:" in input_dump and
                not DUMP_ERROR.search(input_dump) and not DUMP_ERROR.search(ime),
                "Incomplete input or IME observation")

        cached = {"activities": active, "recents": filtered, "processes": processes,
                  "input": input_dump, "ime": ime}
        caller = current.scene(lambda label, *tail: cached[label.removeprefix("admission-")],
                               "admission", self.caller)
        # Full ordered Recents are compared via others, including visible/hidden rows.
        del caller["recents"]
        focused_name = re.escape(caller["window"])
        app_tokens = re.findall(rf"(?m)^[ \t]*\d+: name={focused_name}, [^\n]*?"
                                r", applicationInfo\.token=(0x[0-9a-f]+)(?=, |$)", input_dump)
        require(len(app_tokens) == 1, "Missing or ambiguous caller app token")
        caller["applicationToken"] = app_tokens[0]
        labels = ("activities-first", "recents", "activities-last", "processes", "input", "ime", "clock")
        ages_from = [self.record["commands"][phase + "-" + label]["startedMono"] for label in labels]
        return present, (topology, preferred, caller, others), int(epoch) * 1000, ages_from

    @staticmethod
    def fresh(samples):
        now = time.monotonic()
        require(all(0 <= now - started <= FRESH_SECONDS for started in samples),
                "Actual scene or device-clock evidence exceeded five seconds")

    def prepare(self, binding_path, binding_sha):
        require(re.fullmatch(r"[0-9a-f]{64}", binding_sha), "Exact Main binding hash required")
        binding_file = absolute(binding_path)
        raw_binding = read_bytes(binding_file, binding_sha, 65536)
        preliminary = json.loads(raw_binding.decode("utf-8", "strict"))
        require(isinstance(preliminary, dict), "Expected a Main binding object")
        input_root = absolute(preliminary.get("input_root"))
        require(input_root.is_dir() and input_root.resolve() == input_root
                and input_root.stat().st_uid == os.geteuid() and input_root.stat().st_mode & 0o077 == 0,
                "Expected a private canonical Main input root")
        self.current, self.contract, self.r3, self.topology, self.recent = source_contracts(input_root)
        current = self.current
        supplied = current.strict_json(raw_binding)
        require(isinstance(supplied, dict) and set(supplied) == {
            "input_root", "main_pty", "main_scope", "adb_client", "adb_client_sha256", "serial",
            "caller", "lease", "receipt_dir"
        } and all(value is not None for value in supplied.values()), "Incomplete or unexpected Main binding")
        self.pty = supplied["main_pty"]
        require(isinstance(self.pty, str) and re.fullmatch(r"/dev/pts/[0-9]+", self.pty),
                "Exact retained Main PTY required")
        require_main_channel(self.pty)
        require(isinstance(supplied["caller"], dict) and set(supplied["caller"]) == {
            "activity_record", "window_token", "task_id"
        } and isinstance(supplied["caller"]["activity_record"], str) and
                isinstance(supplied["caller"]["window_token"], str), "Invalid sealed caller tuple")
        caller = supplied["caller"]
        self.caller = current.bind_external_caller(caller["activity_record"], caller["window_token"], caller["task_id"])
        caller_match = self.r3.CALLER.fullmatch("topResumedActivity=" + self.caller[0])
        require(caller_match is not None and caller_match["package"] not in ("android", "com.android.systemui")
                and self.caller[2] != TASK, "Invalid external caller")
        self.caller_package = caller_match["package"]

        self.lease = supplied["lease"]
        current.validate_expected_lease(self.lease)
        lifetime = self.lease["expires_at"] - self.lease["started_at"]
        require(lifetime <= CLAIM_CAP and self.lease["remaining_seconds"] <= lifetime,
                "Main claim exceeds the 120-second cap")
        wall_left = self.lease["expires_at"] - time.time()
        require(0 < wall_left <= lifetime, "Claim is expired or in the future")
        scope = supplied["main_scope"]
        require(isinstance(scope, dict) and set(scope) == {"observed_at", "phone_job_state"}
                and scope["phone_job_state"] == "IDLE" and type(scope["observed_at"]) in (int, float)
                and math.isfinite(scope["observed_at"])
                and self.lease["started_at"] <= scope["observed_at"] <= time.time(),
                "Fresh Main scope must report no active or ambiguous AllDoc phone job")
        self.scope_observed_at = scope["observed_at"]
        self.expiry = time.monotonic() + wall_left
        self.broker_admitted = False

        adb = absolute(supplied["adb_client"])
        sha = supplied["adb_client_sha256"]
        require(isinstance(sha, str) and re.fullmatch(r"[0-9a-f]{64}", sha) and os.access(adb, os.X_OK),
                "Exact executable ADB client identity required")
        read_bytes(adb, sha, 64 * 1024 * 1024)
        serial = supplied["serial"]
        require(isinstance(serial, str) and re.fullmatch(r"[A-Za-z0-9]+", serial), "Exact Main device serial required")
        self.adb_prefix = [str(adb), "-H", "127.0.0.1", "-P", "5037", "-s", serial]
        current.require_bound_pair()
        self.static_path = bundle_slot(input_root, "FIXTURE-ADMISSION.json")
        retained, owner, self.static, packages, fixture, data, historical = keeper_evidence(
            current, input_root, self.static_path)
        require(self.lease["actor"] == owner, "Claim actor differs from the pinned Main native owner")
        historical = historical.rstrip() + "\nALLDOC_TASK_SCAN_COMPLETE_recents\n"
        view, present, _, _ = recents_view(current, self.recent, historical, None)
        require(present, "Keeper selected row pair missing")
        self.selected = (view["full"][TASK_ID], view["visible"][TASK_ID])
        self.expected_packages = (packages, fixture, data)

        root = absolute(supplied["receipt_dir"])
        protected = (input_root, retained, Path(__file__).resolve().parent)
        resolved_root = root.resolve()
        require(not any(resolved_root.is_relative_to(path) for path in protected),
                "Receipt path overlaps frozen evidence or sources")
        root.mkdir(mode=0o700)
        self.root = root
        self.record["bindingSha256"] = binding_sha

    def _attempt(self, binding_path, binding_sha):
        self.prepare(binding_path, binding_sha)
        # No ADB observation precedes this broker read of Main's exact own claim.
        before_cutoff = self.deadline() - READBACK_RESERVE - MUTATION_WAIT
        self.broker("lease-initial", before_cutoff)
        require(0 <= time.time() - self.scope_observed_at <= FRESH_SECONDS, "Main scope evidence expired")
        self.broker_admitted = True
        require(self.package_snapshot("before") == self.expected_packages, "Initial installed/data baseline differs")
        require(self.current.fixture_receipt(self.static_path, STATIC_SHA)[0] == self.static, "Static fixture changed")
        self.save("DISPATCH-INTENT.json", {"role": "reader", "task": TASK, "bindingSha256": binding_sha})
        before_cutoff = self.deadline() - READBACK_RESERVE - MUTATION_WAIT
        with ExitStack() as stack:
            streams = self.streams(stack, "reader", None)
            present, baseline, admitted_ms, samples = self.scene("before", before_cutoff)
            require(present, "Exact Reader task no longer present")
            argv = self.adb_prefix + self.contract.adb_tail("reader", TASK, self.caller_package, admitted_ms)
            self.broker("lease-final-before", before_cutoff)
            require(self.deadline() - time.monotonic() >= MUTATION_WAIT + READBACK_RESERVE,
                    "Final broker reserve below mutation plus readback budget")
            mutation_end = min(time.monotonic() + MUTATION_WAIT, self.deadline() - READBACK_RESERVE)
            self.spawn("reader", argv, streams, mutation_end, fresh_samples=samples)
        exit_code = self.terminal("reader", mutation_end)
        out, err = self.outputs("reader")
        decoded = out.decode("utf-8", "replace")
        parsed = self.contract.parse_terminal(decoded, exit_code, "reader", TASK)
        clean = not err and exit_code == 0 and decoded.encode("utf-8") == out
        self.record["terminal"] = {
            **{key: parsed[key] for key in (
                "disposition", "reportedSuccess", "removalRequestObserved", "statusPhases", "instrumentationCodes")},
            "hostExit": exit_code,
            "strictUtf8": decoded.encode("utf-8") == out,
            "parserErrorCount": len(parsed["parserErrors"]),
            "streams": {name: {"bytes": len(raw), "sha256": digest(raw)}
                        for name, raw in (("stdout", out), ("stderr", err))},
        }
        if not clean or parsed["parserErrors"] or parsed["instrumentationCodes"] not in ([-1], [0]):
            return  # Retain uncertainty without sending another ADB command.
        self.record["outcome"] = parsed["disposition"]
        self.broker("lease-initial-after", self.deadline())
        require(self.package_snapshot("after") == self.expected_packages, "Post installed/data preservation failed")
        require(self.current.fixture_receipt(self.static_path, STATIC_SHA)[0] == self.static, "Post static fixture changed")
        remains, observed, _, after_samples = self.scene("after", self.deadline())
        require(observed == baseline, "Caller, live tasks or ordered foreign Recents changed")
        self.broker("lease-final-after", self.deadline())
        self.fresh(after_samples)
        self.record["readback"] = {"preserved": True, "selectedAbsent": not remains}
        if parsed["reportedSuccess"] and not remains:
            self.record["outcome"] = "REMOVAL_AND_PRESERVATION_PROVED"
        elif (parsed["reportedSuccess"] and remains or
              parsed["disposition"] == "REJECTED_BEFORE_REMOVAL" and not remains):
            self.record["outcome"] = "TERMINAL_READBACK_DISAGREEMENT"

    def run(self, binding_path, binding_sha):
        require(not self.used, "Attempt instance already used")
        self.used = True
        try:
            self._attempt(binding_path, binding_sha)
        except BaseException as error:
            self.record["error"] = f"{type(error).__name__}: {error}"
        if self.root is not None:
            try:
                self.save("RESULT.json", self.record)
            except BaseException as error:
                self.record["receiptError"] = f"{type(error).__name__}: {error}"
        return self.record


if __name__ == "__main__":
    if not sys.flags.interactive or not sys.flags.isolated:
        raise SystemExit("Main must retain the isolated original Python PTY session with -I -i")
    parser = argparse.ArgumentParser()
    parser.add_argument("--binding", required=True)
    parser.add_argument("--binding-sha256", required=True)
    args = parser.parse_args()
    os.umask(0o077)
    attempt = Attempt()
    result = attempt.run(args.binding, args.binding_sha256)
    print(result["outcome"], "Main release pending", flush=True)
