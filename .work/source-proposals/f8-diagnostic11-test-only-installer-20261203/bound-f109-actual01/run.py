#!/usr/bin/env python3
"""Preserving f8/diagnostic11 TEST-only installer; exact predecessors and coherent pair join required."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import re
import subprocess
import tempfile

APP = "app.smallthingz.alldoc"

TESTS = APP + ".test"

UIQA = APP + ".uiqa"

PACKAGES = {'app.smallthingz.alldoc': (10906, '4a7629a5933cdb771de644b17197673c0dc023f526af48f4c20dc143397d1599'), 'app.smallthingz.alldoc.test': (10907, '79ec4885703221142dc9d0bc134a091e005dee8a2093c404b99c48285227635c'), 'app.smallthingz.alldoc.uiqa': (11617, '6f42a3aceb7a2225e2207369a4bf718c3bb320abd969eaa71516fc73c796d5a1')}

def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def field_rows(text, prefix):
    return [line.strip().removeprefix(prefix).strip()
            for line in text.splitlines() if line.strip().startswith(prefix)]


def live_activity_text(activities):
    # Skip only historical source rows in the attributed DisplayRotation section.
    # Check the active tree and all other text, including later display sections.
    display_rotation = False
    history = False
    for line in activities.splitlines():
        if line.strip():
            indent = len(line) - len(line.lstrip())
            if indent <= 2:
                display_rotation = line == "  DisplayRotation"
            if indent <= 4:
                history = display_rotation and line == "    RotationHistory"
            if line == "        RotationLockHistory":
                history = False
        if history and re.fullmatch(
            r"        source=ActivityRecord\{[^{}]+\} SCREEN_ORIENTATION_[A-Z_]+", line
        ):
            continue
        yield line


def bind_external_caller(activity_record, window_token, task_id):
    activity = re.fullmatch(
        r"ActivityRecord\{[0-9a-f]+ u0 ([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)/"
        r"[A-Za-z0-9_.$]+ t([1-9][0-9]*)\}", activity_record)
    require(activity is not None, "Expected one exact user-0 ActivityRecord")
    package, embedded_task = activity.groups()
    require(package != APP and not package.startswith(APP + "."), "AllDoc-family caller is forbidden")
    require(type(task_id) is int and int(embedded_task) == task_id,
            "Caller task ID differs from the supplied ActivityRecord")
    require(re.fullmatch(r"[0-9a-f]+", window_token) is not None, "Expected the exact focused window token")
    return activity_record, window_token, task_id


def app_data(read, phase):
    # Hash bytes in existing app-owned files, databases and preferences on the device.
    # The host gets filenames and digests only.
    data = read(phase + "-app-data", "shell", "run-as", APP, "find",
                "files", "databases", "shared_prefs", "-type", "f",
                "-exec", "sha256sum", "{}", "+")
    rows = data.splitlines()
    require(rows and all(re.fullmatch(r"[0-9a-f]{64}  (?:files|databases|shared_prefs)/.+", row)
                         for row in rows), "App-data hash output incomplete or malformed")
    return sorted(rows)


def require_instrumentation_idle(processes):
    require(processes.startswith("ACTIVITY MANAGER RUNNING PROCESSES"),
            "Missing activity manager process inventory")
    # ProcessList includes the active instrumentation section only while a session exists.
    # Cached UIQA processes do not have that section.
    require(not re.search(r"^[ 	]*(?:Active instrumentation:|Instrumentation #\d+:)",
                          processes, re.M), "An instrumentation session is active")


def caller_scene(read, phase, caller_binding):
    expected_activity, expected_window, caller_task = caller_binding
    activities = read(phase + "-activities", "shell", "dumpsys", "activity", "activities")
    recents = read(phase + "-recents", "shell", "dumpsys", "activity", "recents")
    processes = read(phase + "-processes", "shell", "dumpsys", "activity", "processes")
    input_state = read(phase + "-input", "shell", "dumpsys", "input")
    ime = read(phase + "-ime", "shell", "dumpsys", "input_method")
    live_activities = "\n".join(live_activity_text(activities))
    require(field_rows(live_activities, "topResumedActivity=") == [expected_activity],
            "Exact admitted caller activity/task is not foreground")
    require(not FAMILY.search(live_activities) and not FAMILY.search(recents),
            "An AllDoc-family active task or recent is present")
    require_instrumentation_idle(processes)
    for key, value in {
        "FocusedDisplayId:": "0",
        "TouchStatesByDisplay:": "<no displays touched>",
        "CursorStatesByDisplay:": "<no displays touched by cursor>",
        "Current Window with Pointer Capture:": "None",
        "PendingEvent:": "<none>",
    }.items():
        require(field_rows(input_state, key) == [value], f"Input differs at {key}")
    apps = input_state.split("FocusedApplications:", 1)[1].split("FocusedWindows:", 1)[0]
    focus = input_state.split("FocusedWindows:", 1)[1].split("FocusRequests:", 1)[0]
    require(re.findall(r"displayId=(\d+), name='([^']+)'", apps) == [("0", expected_activity)],
            "Focused input application is not the caller")
    windows = re.findall(r"displayId=(\d+), name='([^']+)'", focus)
    require(len(windows) == 1 and windows[0][0] == "0"
            and windows[0][1].split(maxsplit=1)[0] == expected_window,
            "Exact admitted caller window is not focused")
    rows = re.findall(r"^\s*\* Recent #\d+: (Task\{[^\n]+\})\s*$", recents, re.M)
    caller_row = re.compile(r"Task\{[0-9a-f]+ #" + str(caller_task) + r"(?=[ }])")
    require(sum(caller_row.match(row) is not None for row in rows) == 1,
            "Admitted caller recent task is ambiguous or missing")
    viewport = display0_viewport(input_state)
    require(viewport == PORTRAIT_VIEWPORT, f"Display 0 differs from the restored portrait viewport: {viewport}")
    window_name = re.escape(windows[0][1])
    frame_rows = re.findall(rf"^[ \t]*\d+: name={window_name}, [^\r\n]*$", input_state, re.M)
    require(len(frame_rows) == 1 and ", displayId=0," in frame_rows[0]
            and f", applicationInfo.name={expected_activity}," in frame_rows[0],
            "Exact focused caller window record is missing or ambiguous")
    frame = re.search(r", frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\],", frame_rows[0])
    require(frame is not None, "Focused caller window frame is missing")
    left, top, right, bottom = map(int, frame.groups())
    require(left < right and top < bottom, "Focused caller window has invalid bounds")
    return {"activity": expected_activity, "window": windows[0][1], "recents": rows,
            "viewport": viewport, "windowFrame": [left, top, right, bottom],
            "ime": cleanup_ime_state(ime, frame_rows[0], input_state)}


def packages(read, phase):
    inventory = {}
    for name, (uid, _) in PACKAGES.items():
        label = f"{phase}-{name}"
        paths = read(label + "-path", "shell", "pm", "path", "--user", "0", name).strip()
        base = re.fullmatch(r"package:(/data/app/[A-Za-z0-9_~+=./-]+/base\.apk)", paths)
        require(base and ".." not in Path(base[1]).parts, f"Ambiguous base APK for {name}")
        path = base[1]
        digest_row = read(label + "-hash", "shell", "sha256sum", path).split()
        require(len(digest_row) == 2 and digest_row[1] == path and re.fullmatch(r"[0-9a-f]{64}", digest_row[0]),
                f"Invalid installed APK digest for {name}")
        dump = read(label + "-package", "shell", "dumpsys", "package", name)
        require(re.findall(r"^\s*(?:appId|userId)=(\d+)\s*$", dump, re.M) == [str(uid)], f"UID differs for {name}")
        user = re.search(r"^([ \t]*)User 0: ([^\n]*\binstalled=true\b[^\n]*)$", dump, re.M)
        require(user, f"Missing installed user-0 package state for {name}")
        user_rows = []
        for row in dump[user.end():].splitlines()[1:]:
            if row.strip() and not row.startswith(user[1] + "  "):
                break
            user_rows.append(row)
        data_dirs = field_rows("\n".join(user_rows), "dataDir=")
        require(data_dirs == [f"/data/user/0/{name}"], f"Unexpected user-0 dataDir for {name}")
        inodes = re.findall(r"\b(?:ceDataInode|deDataInode)=\d+\b", user[2])
        require(len(inodes) == 2, f"Missing user-0 data inodes for {name}")
        signatures = re.findall(
            r"^\s*signatures=PackageSignatures\{[0-9a-f]+ (version:\d+, signatures:\[[^]\n]+\], past signatures:\[[^]\n]*\])\}\s*$",
            dump, re.M)
        require(len(signatures) == 1, f"Missing package signer readback for {name}")
        grants = sorted(line.strip() for line in dump.splitlines() if "granted=" in line)
        inventory[name] = {"path": path, "digest": digest_row[0], "uid": uid, "state": user[2],
                           "dataDir": data_dirs[0], "grants": grants, "signatures": signatures[0]}
    return inventory


PAIR_CERT = "451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd"
ROLES = (("tests", TESTS, "tests-signed.apk"),)
RD_TMP = Path("/home/a/.tmp/alldoc")


def validate_apk(path, pin):
    require(path.is_file() and not path.is_symlink(), f"Expected a staged regular APK: {path.name}")
    require(path.stat().st_size == pin["bytes"], f"Wrong APK size: {path.name}")
    with path.open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == pin["sha256"], f"Wrong APK hash: {path.name}")


FAMILY = re.compile(r"(?<![\w.])app\.smallthingz\.alldoc(?:[.:/\s}]|$)")

PORTRAIT_VIEWPORT = {"rotation": 0, "logicalFrame": [0, 0, 1080, 2400],
                     "physicalFrame": [0, 0, 1080, 2400], "deviceSize": [1080, 2400]}

LEASE_ACTOR = "alldoc-production-20261202"

LEASE_CLI = "/home/a/.local/bin/agent-topics"

LEASE_REQUEST = {"action": "read", "topic": "device/phone", "limit": 1}

def cleanup_ime_state(ime, caller_frame, input_state):
    """Cleanup-only stable IME binding; no input, focus or IME action is performed."""
    blocks = re.findall(r"^  UserId=0\n(.*?)(?=^    Input Methods:)", ime, re.M | re.S)
    require(len(blocks) == 1, "Missing or ambiguous current user-0 IME state")
    block = blocks[0]
    keys = (
        "mSelectedMethodId", "mCurrentSubtype", "mCurSeq", "mCurId",
        "mHasMainConnection", "mVisibleBound", "mCurToken", "mCurTokenDisplayId",
        "mCurHostInputToken", "mCurMethod", "mImeWindowVis", "mBackDisposition",
        "mDisplayIdToShowIme", "mDeviceIdToShowIme", "mCurClient",
        "mFocusedWindow", "mFocusedWindowSoftInputMode", "mFocusedWindowClient",
        "mBoundToMethod", "mEnabledSession", "mImeHiddenByDisplayPolicy",
        "mInputShown", "mLastImeTargetWindow", "mInFullscreenMode",
    )
    state = {}
    for key in keys:
        values = field_rows(block, key + "=")
        require(len(values) == 1 and values[0], f"Missing or ambiguous active IME field: {key}")
        state[key] = values[0]
    require((state["mInputShown"], state["mImeWindowVis"]) in (("false", "0"), ("true", "3")),
            "IME visibility is neither fully hidden nor shown")
    require(state["mCurTokenDisplayId"] == state["mDisplayIdToShowIme"] == "0",
            "IME is not bound to display 0")
    require(state["mImeHiddenByDisplayPolicy"] == state["mInFullscreenMode"] == "false",
            "Unsupported IME policy or fullscreen state")
    require(state["mSelectedMethodId"] == state["mCurId"] and
            re.fullmatch(r"[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+", state["mCurId"]),
            "IME method binding is unavailable or changing")
    require(state["mHasMainConnection"] == state["mBoundToMethod"] == "true",
            "IME client is not bound")
    require(state["mCurClient"] == state["mFocusedWindowClient"], "IME current/focused clients differ")
    client = re.fullmatch(r"ClientState\{[0-9a-f]+ mUid=([1-9][0-9]*) mPid=([1-9][0-9]*) mSelfReportedDisplayId=0\}",
                          state["mCurClient"])
    owner = re.findall(r", ownerPid=([1-9][0-9]*), ownerUid=([1-9][0-9]*),", caller_frame)
    require(client is not None and len(owner) == 1 and
            (client[2], client[1]) == owner[0], "IME client does not own the exact focused caller window")
    session = re.fullmatch(r"SessionState\{uid=" + client[1] + " pid=" + client[2] +
                           r" method=[0-9a-f]+ session=[0-9a-f]+ channel=" +
                           re.escape(state["mCurClient"]) + r" userId=0\}", state["mEnabledSession"])
    require(session is not None, "IME session does not match the caller client")
    require(re.fullmatch(r"android\.os\.BinderProxy@[0-9a-f]+", state["mFocusedWindow"]) and
            state["mFocusedWindow"] == state["mLastImeTargetWindow"], "IME focused and target windows differ")
    require(re.fullmatch(r"android\.os\.Binder@[0-9a-f]+", state["mCurToken"]), "IME token is unavailable")
    require(state["mVisibleBound"] == ("true" if state["mInputShown"] == "true" else "false"),
            "IME visible binding disagrees with visibility")
    ime_windows = re.findall(r"^[ 	]*[0-9]+: (name=[0-9a-f]+ InputMethod, [^\r\n]*)$", input_state, re.M)
    if state["mInputShown"] == "true":
        require(len(ime_windows) == 1 and ", displayId=0," in ime_windows[0] and
                "NOT_FOCUSABLE" in ime_windows[0] and "NOT_VISIBLE" not in ime_windows[0],
                "Shown IME input window is missing, ambiguous or on another display")
    else:
        require(not ime_windows, "Hidden IME still has an input window")
    state["inputWindows"] = ime_windows
    return state

def display0_viewport(input_dump):
    lines = re.findall(r'^[ \t]*Viewport INTERNAL: displayId=0,[^\r\n]*$', input_dump, re.M)
    require(lines, 'Display 0 internal viewport is missing from the input dump')
    viewports = []
    for line in lines:
        rotation = re.search(r', orientation=([0-3]),', line)
        require(rotation is not None and line.endswith(', isActive=[1]'), 'Invalid or inactive Display 0 viewport')
        viewport = {'rotation': int(rotation[1])}
        for field, count in (('logicalFrame', 4), ('physicalFrame', 4), ('deviceSize', 2)):
            match = re.search(r', ' + field + r'=\[(-?\d+(?:, -?\d+){' + str(count - 1) + r'})\]', line)
            require(match is not None, f'Display 0 viewport lacks {field}')
            viewport[field] = [int(value) for value in match[1].split(', ')]
        viewports.append(viewport)
    require(all(viewport == viewports[0] for viewport in viewports), 'Display 0 input viewport rows disagree')
    return viewports[0]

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

def validate_expected_lease(lease):
    require(isinstance(lease, dict) and set(lease) == {
        "actor", "started_at", "expires_at", "remaining_seconds", "wire"},
        "Expected the parent claim's lease object only, without a secret token")
    require(isinstance(lease["actor"], str) and re.fullmatch(r"[0-9a-f]{64}", lease["actor"]) is not None,
            "Expected the parent own-claim native 64-hex actor, not the CLI query label")
    for key in ("started_at", "expires_at", "remaining_seconds"):
        require(type(lease[key]) in (int, float) and math.isfinite(lease[key]), "Non-finite or invalid expected lease " + key)
    require(lease["expires_at"] > lease["started_at"] and lease["remaining_seconds"] > 0,
            "Expected claim lease is expired or invalid")
    require(isinstance(lease["wire"], dict) and lease["wire"], "Expected opaque lease wire identity is missing")

def validate_live_lease(expected, exit_code, stdout, stderr):
    """Validate a fresh documented broker response; no local clock, minimum reserve or mutation."""
    validate_expected_lease(expected)
    require(type(exit_code) is int and exit_code == 0 and not stderr and stdout,
            "Fresh broker read failed, was empty, or reported stderr")
    response = strict_json(stdout)
    require(isinstance(response, dict) and isinstance(response.get("coordination"), dict),
            "Fresh broker read lacks coordination")
    coordination = response["coordination"]
    require(coordination.get("state") == "ACTIVE_LEASE", "Fresh broker state is not ACTIVE_LEASE")
    lease = coordination.get("lease")
    require(isinstance(lease, dict) and lease.get("actor") == expected["actor"],
            "Fresh lease owner changed")
    wire = lease.get("wire")
    require(isinstance(wire, dict) and wire and
            json.dumps(wire, sort_keys=True, separators=(",", ":"), allow_nan=False) ==
            json.dumps(expected["wire"], sort_keys=True, separators=(",", ":"), allow_nan=False),
            "Fresh opaque lease wire identity changed")
    for key in ("started_at", "expires_at"):
        require(type(lease.get(key)) in (int, float) and math.isfinite(lease[key]) and lease[key] == expected[key],
                "Fresh lease " + key + " differs from the claim")
    remaining = lease.get("remaining_seconds")
    require(type(remaining) in (int, float) and math.isfinite(remaining) and remaining > 0,
            "Fresh lease has no positive finite remaining time")
    return lease

def assert_live_lease(root, expected, record):
    """One ordinary coordination read, immediately before the sole instrument dispatch."""
    argv = [LEASE_CLI, "--actor", LEASE_ACTOR]
    request = (json.dumps(LEASE_REQUEST, separators=(",", ":")) + "\n").encode()
    check = record["leaseCheck"] = {"passed": False, "argv": argv, "request": LEASE_REQUEST,
                                     "stdout": "lease-read.stdout", "stderr": "lease-read.stderr",
                                     "exitCode": None}
    try:
        (root / "lease-read.request.json").write_bytes(request)
        with (root / check["stdout"]).open("xb") as out, (root / check["stderr"]).open("xb") as err:
            result = subprocess.run(argv, input=request, stdout=out, stderr=err, check=False)
        check["exitCode"] = result.returncode
        lease = validate_live_lease(expected, result.returncode,
                                    (root / check["stdout"]).read_bytes(), (root / check["stderr"]).read_bytes())
        check["observedLease"] = lease
        check["passed"] = True
    except Exception as error:
        check["error"] = str(error)
        raise

# The APP is Cloud proof and an installed predecessor. Only TEST is staged.
# Main binds the future TEST and reviewed Cloud join. CLI hashes cannot bind them.
NEXT_SIGNED_PAIR = {
    "target": {"sha256": PACKAGES[APP][1], "bytes": 34339064},
    "tests": {'sha256': 'f109c09bf924164f47f9d7cf0b431eae2977d730c78b12f9981358621f364cac', 'bytes': 2452353},
}
COHERENT_PAIR_JOIN = {'path': '/workspace/alldoc/.work/source-proposals/f8-diagnostic11-test-only-installer-20261203/bound-f109-actual01/COHERENT-PAIR-JOIN.json', 'sha256': 'b979b4a039c2bf262c14525c0ecccd539dddd517e84517f23475e10e38cef5be'}

def require_bound_pair(pins=None):
    require(isinstance(COHERENT_PAIR_JOIN, dict) and set(COHERENT_PAIR_JOIN) == {"path", "sha256"}
            and isinstance(COHERENT_PAIR_JOIN["path"], str) and COHERENT_PAIR_JOIN["path"].startswith("/")
            and isinstance(COHERENT_PAIR_JOIN["sha256"], str)
            and re.fullmatch(r"[0-9a-f]{64}", COHERENT_PAIR_JOIN["sha256"]),
            "UNBOUND: parent-verified coherent native/build/sign join is missing")
    require(set(NEXT_SIGNED_PAIR) == {"target", "tests"}, "Invalid bound pair roles")
    for role, pin in NEXT_SIGNED_PAIR.items():
        require(isinstance(pin, dict) and set(pin) == {"sha256", "bytes"}
                and isinstance(pin["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", pin["sha256"])
                and type(pin["bytes"]) is int and pin["bytes"] > 0,
                f"UNBOUND: exact new signed {role} pin is missing")
    require(NEXT_SIGNED_PAIR["target"] == {"sha256": PACKAGES[APP][1], "bytes": 34339064},
            "Target proof differs from the fixed installed APP")
    require(NEXT_SIGNED_PAIR["tests"]["sha256"] not in (PACKAGES[APP][1], PACKAGES[TESTS][1]),
            "New signed TEST must differ from the fixed APP and installed TEST")
    if pins is not None:
        require(pins == {"tests": NEXT_SIGNED_PAIR["tests"]},
                "Supplied TEST pin differs from the reviewed immutable binding")


def run(adb, serial, binding, stage, pins, root, expected_lease_json):
    record = {"caller": binding, "stage": str(stage), "pairCertificateSha256": PAIR_CERT,
              "signedPins": pins, "coherentPairJoin": COHERENT_PAIR_JOIN, "steps": {}, "errors": [], "commands": [], "passed": False}
    prefix = [adb, "-H", "127.0.0.1", "-P", "5037", "-s", serial]

    def save():
        temporary = root / "RESULT.json.tmp"
        temporary.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
        temporary.replace(root / "RESULT.json")

    def command(label, *argv):
        stdout = root / (label + ".stdout")
        stderr = root / (label + ".stderr")
        with stdout.open("xb") as out, stderr.open("xb") as err:
            result = subprocess.run(prefix + list(argv), stdout=out, stderr=err, check=False)
        record["commands"].append({"label": label, "argv": argv, "exitCode": result.returncode,
                                   "stdout": stdout.name, "stderr": stderr.name})
        return result.returncode, stdout.read_bytes(), stderr.read_bytes()

    def read(label, *argv):
        status, out, err = command(label, *argv)
        require(status == 0 and out and not err, f"Incomplete readback {label}")
        return out.decode("utf-8", "strict")

    def registration(phase):
        return {name: sorted(read(f"{phase}-{name}-registration", "shell", "pm", "list", "instrumentation", name).splitlines())
                for name in (APP, TESTS, UIQA)}

    def check(step, label, compare):
        try:
            step["checks"][label] = bool(compare())
        except Exception as error:
            step["checks"][label] = False
            record["errors"].append(f"{label}: {error}")

    try:
        require_bound_pair(pins)
        expected_lease = strict_json(expected_lease_json)
        validate_expected_lease(expected_lease)
        (root / "expected-lease.json").write_text(json.dumps(expected_lease, indent=2) + "\n", encoding="utf-8")
        for role, _, filename in ROLES:
            validate_apk(stage / filename, pins[role])
        scene = record["beforeScene"] = caller_scene(read, "before", binding)
        previous = packages(read, "before")
        for name, (_, digest) in PACKAGES.items():
            require(previous[name]["digest"] == digest, f"Installed predecessor differs for {name}")
        require(previous[APP]["signatures"] == previous[TESTS]["signatures"], "Installed app/test signers differ")
        data = app_data(read, "before")
        require(len(data) == 35, "Expected the current 35-file app-data snapshot")
        registrations = registration("before")
        record["beforeAppDataFiles"] = len(data)
        record["beforePackages"] = previous
        save()

        for role, package, filename in ROLES:
            apk = stage / filename
            validate_apk(apk, pins[role])
            preinstall = caller_scene(read, f"preinstall-{role}", binding)
            require(preinstall == scene, "Caller, ordered Recents, geometry or stable IME changed before install")
            step = {"dispatched": False, "installSuccess": False, "checks": {}, "preinstallScene": preinstall}
            lease_root = root / ("lease-" + role)
            lease_root.mkdir()
            step["leaseReceiptDirectory"] = lease_root.name
            record["steps"][role] = step
            save()
            phase = f"after-{role}"
            try:
                assert_live_lease(lease_root, expected_lease, step)
                step["dispatched"] = True
                save()
                status, stdout, _ = command(f"install-{role}", "install", "--no-streaming", "-r", "-t", "--user", "0", str(apk))
                step["installSuccess"] = status == 0 and stdout.decode("utf-8", "replace").strip().splitlines()[-1:] == ["Success"]
            finally:
                def package_check():
                    after = packages(read, phase)
                    step["packages"] = after
                    updated = dict(previous[package], path=after[package]["path"], digest=pins[role]["sha256"])
                    return after == previous | {package: updated}

                check(step, "packages", package_check)
                check(step, "appData", lambda: app_data(read, phase) == data)
                check(step, "registration", lambda: registration(phase) == registrations)
                def same_scene():
                    step["afterScene"] = caller_scene(read, phase, binding)
                    return step["afterScene"] == scene
                check(step, "callerAndRecents", same_scene)
                save()
            require(step["installSuccess"], f"{role} install did not report Success")
            require(all(step["checks"].values()), f"{role} preservation readback failed")
            previous = step["packages"]
        record["passed"] = True
    except Exception as error:
        record["errors"].append(str(error))
    finally:
        save()
        # Include each step's separate unchanged lease-helper receipts without overwriting either read.
        manifest = [f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.relative_to(root).as_posix()}"
                    for path in sorted(root.rglob("*")) if path.is_file() and path.name != "SHA256SUMS"]
        (root / "SHA256SUMS").write_text("\n".join(manifest) + "\n", encoding="utf-8")
    print(json.dumps({"receipts": str(root), "passed": record["passed"],
                      "steps": list(record["steps"]), "errors": record["errors"]}), flush=True)
    return 0 if record["passed"] else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("adb_path")
    parser.add_argument("serial")
    parser.add_argument("stage", type=Path, help="Fresh RD staging directory containing the new tests-signed.apk only")
    parser.add_argument("--expected-caller", required=True)
    parser.add_argument("--expected-window", required=True)
    parser.add_argument("--caller-task", type=int, required=True)
    for role, _, _ in ROLES:
        parser.add_argument(f"--{role}-sha256", required=True, help="Hash from the same-certificate signing receipt")
        parser.add_argument(f"--{role}-bytes", type=int, required=True)
    parser.add_argument("--expected-lease", required=True,
                        help="Exact fresh parent own native MCP coordination.lease JSON, no secret token")
    args = parser.parse_args()
    require_bound_pair()
    require(Path(args.adb_path).is_absolute() and Path(args.adb_path).is_file(), "Use the parent's existing absolute adb path")
    require(re.fullmatch(r"[A-Za-z0-9_-]+", args.serial), "Use the parent's existing device serial")
    binding = bind_external_caller(args.expected_caller, args.expected_window, args.caller_task)
    stage = args.stage
    require(stage.parent == RD_TMP and stage.is_dir() and not stage.is_symlink()
            and stage.resolve().parent == RD_TMP.resolve(), "Use an owned direct RD.tmp stage")
    pins = {}
    for role, _, _ in ROLES:
        digest, size = getattr(args, f"{role}_sha256"), getattr(args, f"{role}_bytes")
        require(re.fullmatch(r"[0-9a-f]{64}", digest) and size > 0, f"Invalid signed {role} pin")
        pins[role] = {"sha256": digest, "bytes": size}
    require_bound_pair(pins)
    root = Path(tempfile.mkdtemp(prefix="pair-install-receipts-", dir=stage))
    return run(args.adb_path, args.serial, binding, stage, pins, root, args.expected_lease)


if __name__ == "__main__":
    raise SystemExit(main())
