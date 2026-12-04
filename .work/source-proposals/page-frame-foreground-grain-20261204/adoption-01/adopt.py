"""Source-only adoption of the two Zeno-reviewed AllDoc page-frame files."""
import argparse
import contextlib
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import secrets
import stat
import time


HERE = Path(__file__).resolve().parent
ROOT = Path("/workspace/alldoc")
B = Path("/dev/shm/alldoc-control8a-build-c64cc5a")
READ = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOATIME
WRITE = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
TARGETS = (
    "app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderPages.kt",
    "app/src/androidTest/java/app/smallthingz/alldoc/ui/NativePageDecorationTest.kt",
)


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def node(s):
    return s.st_dev, s.st_ino


def ownership(s):
    return stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid


def identity(s):
    return dict(dev=s.st_dev, ino=s.st_ino, nlink=s.st_nlink, mode=stat.S_IMODE(s.st_mode),
                uid=s.st_uid, gid=s.st_gid, size=s.st_size, mtimeNs=s.st_mtime_ns,
                ctimeNs=s.st_ctime_ns)


def pin(path, data):
    return dict(path=str(path), bytes=len(data), sha256=hashlib.sha256(data).hexdigest())


def read(path, directory=None):
    path = Path(path)
    name = str(path) if directory is None else path.name
    if directory is None:
        require(path.resolve(strict=True) == path, f"Aliased input path: {path}")
    fd = os.open(name, READ, dir_fd=directory)
    with os.fdopen(fd, "rb") as stream:
        before = os.fstat(fd)
        require(stat.S_ISREG(before.st_mode), f"Expected a regular file: {path}")
        data = stream.read()
        named = os.stat(name, dir_fd=directory, follow_symlinks=False)
        require(identity(before) == identity(os.fstat(fd)) == identity(named)
                and len(data) == before.st_size, f"File generation changed: {path}")
    return data, before


def verify(row):
    path = Path(row["path"])
    data, state = read(path)
    require(pin(path, data) == row, f"Exact pin differs: {path}")
    return data, state


def verify_council(pins):
    review = json.loads(verify(pins["council"])[0])
    require(review["decision"] == "ACCEPT" and review["reviewedAtUtc"].startswith("2026-12-04T21:31:")
            and review["sourcePins"] == pins["sourcePins"] and review["patch"] == pins["patch"],
            "Zeno's existing exact page-frame Source ACCEPT differs")
    require(review["approvedCandidates"] == [
        dict(repositoryPath=row["repositoryPath"], candidate=row["candidate"],
             canonicalPreimage=row["canonical"]) for row in pins["targets"]
    ], "Accepted target/preimage/candidate association differs")


def guards(pins):
    require(len(pins["protectedNine"]) == 9, "Expected protected nine")
    for key in ("sourcePins", "patch", "protectedReceipt", "codeOnlyMap"):
        verify(pins[key])
    verify_council(pins)
    for row in pins["protectedNine"] + pins["frozenGuards"]:
        verify(row)
    for target in pins["targets"]:
        frozen = target["frozenMirror"]
        require(identity(verify(frozen["pin"])[1]) == frozen["identity"],
                f"Frozen private mirror generation differs: {frozen['pin']['path']}")


def closed_finance(finance, pins):
    phase_times = []
    for name, tool_pin in finance["outsideCoreToolClosures"].items():
        require(name in ("coreCustody", "coreRetire"), "Unexpected outside Core closure role")
        if tool_pin is not None:
            verify(tool_pin)
    for name, definition in pins["closurePhases"].items():
        entries = finance["closures"][name]
        paths = {key: str(Path(definition["directory"]) / leaf) for key, leaf in (
            ("result", "RESULT.json"), ("release", "LOCK-RELEASED.json"), ("terminal", "TERMINAL.json"))}
        if "keeper" in definition:
            paths["keeper"] = definition["keeper"]
        require(paths == {key: row["path"] for key, row in entries.items()}, f"Wrong {name} receipt paths")
        records = {}
        for key, row in entries.items():
            body, state = verify(row)
            records[key] = json.loads(body)
            if key == "terminal":
                phase_times.append(state.st_mtime_ns)
        result, release, terminal = (records[key] for key in ("result", "release", "terminal"))
        require(result["status"] == definition["status"] and result["exitCode"] == terminal["exitCode"] == 0
                and result["guardsMatch"] is True and not result["errors"]
                and terminal["status"] == "CLOSED0" and not terminal["errors"] and not terminal["closureErrors"]
                and release["released"] is True and not release["closureErrors"]
                and terminal["release"] == entries["release"]
                and terminal["result"] == release["result"] == entries["result"],
                f"{name} does not have joined successful terminal and release")
        if "keeper" in definition:
            require(result[definition["keeperField"]] == entries["keeper"], f"Wrong {name} durable keeper")
        if name == "fixed64":
            require(result["selectedRemoved"] == terminal["removedCount"] == 192,
                    "Fixed64 actual did not retire all 192 members")
        elif name == "coreCustody":
            require(result["rawUnlinked"] is False and result["rawPresentUnchanged"] is True,
                    "Core custody did not retain the raw member for subsequent retirement")
        else:
            require(result["rawUnlinked"] is True and result["rootFramePublished"] is True
                    and records["keeper"]["originalCustody"]["result"] == finance["closures"]["coreCustody"]["result"],
                    "Core retirement did not publish the keeper for the exact custody result")
    require(phase_times == sorted(phase_times) and type(finance["observedAtNs"]) is int
            and phase_times[-1] <= finance["observedAtNs"] <= time.time_ns(),
            "Finance must follow Fixed64 and both Core closures")
    fixed = json.loads(verify(pins["fixed64OutsideToolClosure"])[0])
    require(fixed["status"] == "ORIGINAL_FIXED64_CLOSED0_DURABLE_ROOT_ARCHIVE_VERIFIED"
            and fixed["toolExitCode"] == 0 and fixed["allSelectedAbsent"] is True
            and {key: fixed["records"][leaf] for key, leaf in (
                ("result", "RESULT.json"), ("release", "LOCK-RELEASED.json"), ("terminal", "TERMINAL.json"))
            } == {key: row for key, row in finance["closures"]["fixed64"].items() if key != "keeper"}
            and fixed["rootIntent"] == finance["closures"]["fixed64"]["keeper"],
            "Independent Fixed64 tool closure differs from the admitted operator records")
    for key in ("availableBytes", "retainedForOtherWorkBytes"):
        amounts = finance[key]
        require(set(amounts) == {"root", "B"} and all(type(n) is int and n >= 0 for n in amounts.values()),
                f"Expected exact nonnegative byte counters for Root/B in {key}")


def lock_matches(fd, spec):
    named = os.stat(spec["path"], follow_symlinks=False)
    held = os.fstat(fd)
    expected = spec["identity"]
    for entry in (named, held):
        require(stat.S_ISREG(entry.st_mode)
                and {key: identity(entry)[key] for key in expected} == expected,
                "EXNB existing lock FD/name generation differs")


def available(pins):
    rows = {}
    for key, path in (("root", ROOT), ("B", HERE)):
        state = os.statvfs(path)
        require(state.f_frsize == pins["bill"][key]["allocationUnitBytes"],
                f"{key} allocation unit changed")
        rows[key] = state.f_bavail * state.f_frsize
    return rows


def admit(pins, finance):
    live = available(pins)
    for key, value in live.items():
        required = pins["bill"][key]["additionalBytesRequired"] + finance["retainedForOtherWorkBytes"][key]
        require(min(value, finance["availableBytes"][key]) >= required,
                f"{key} does not fit: observed={finance['availableBytes'][key]} live={value} required={required}")
    return live


def prepare_targets(pins, stack):
    require(tuple(item["repositoryPath"] for item in pins["targets"]) == TARGETS, "Wrong two target paths")
    prepared = []
    for item in pins["targets"]:
        target = ROOT / item["repositoryPath"]
        require(item["canonical"]["path"] == str(target)
                and Path(item["rollback"]["path"]) == HERE / "rollback" / item["repositoryPath"]
                and Path(item["candidate"]["path"]) == HERE.parent / "candidate" / item["repositoryPath"],
                f"Wrong target/candidate/rollback association: {target}")
        require(target.parent.resolve(strict=True) == target.parent, f"Aliased target parent: {target.parent}")
        fd = os.open(target.parent, DIRECTORY)
        stack.callback(os.close, fd)
        preimage, before = read(target, fd)
        candidate = verify(item["candidate"])[0]
        rollback = verify(item["rollback"])[0]
        require(pin(target, preimage) == item["canonical"] and preimage == rollback
                and identity(before) == item["identity"] and before.st_nlink == 1,
                f"Target preimage generation differs: {target}")
        prepared.append(dict(path=target, fd=fd, before=before, preimage=preimage, candidate=candidate))
    return prepared


def check_parent(row):
    require(row["path"].parent.resolve(strict=True) == row["path"].parent
            and node(row["path"].parent.lstat()) == node(os.fstat(row["fd"])),
            f"Target parent changed: {row['path'].parent}")


def stage(row, name, data, keep_mtime=False):
    path = row["path"].with_name(name)
    fd = os.open(name, WRITE, 0o600, dir_fd=row["fd"])
    row["stageNodes"][name] = node(os.fstat(fd))
    with os.fdopen(fd, "wb") as stream:
        require(stream.write(data) == len(data), f"Short stage write: {path}")
        mode, uid, gid = ownership(row["before"])
        if ownership(os.fstat(fd))[1:] != (uid, gid):
            os.fchown(fd, uid, gid)
        os.fchmod(fd, mode)
        stream.flush()
        if keep_mtime:
            os.utime(fd, ns=(row["before"].st_atime_ns, row["before"].st_mtime_ns))
        os.fsync(fd)
    actual, state = read(path, row["fd"])
    require(actual == data and ownership(state) == ownership(row["before"]) and state.st_nlink == 1
            and node(state) == row["stageNodes"][name], f"Staged readback differs: {path}")
    return state.st_blocks * 512


def replace(row, name, new_data, expected_data, expected_state):
    check_parent(row)
    live, state = read(row["path"], row["fd"])
    require(live == expected_data and identity(state) == identity(expected_state),
            f"Final target CAS differs: {row['path']}")
    staged_data, staged_name = read(row["path"].with_name(name), row["fd"])
    require(staged_data == new_data and owned_postimage(row, staged_name, name),
            f"Stage bytes or generation differ: {name}")
    require(identity(os.stat(row["path"].name, dir_fd=row["fd"], follow_symlinks=False))
            == identity(expected_state), f"Target changed before rename: {row['path']}")
    os.replace(name, row["path"].name, src_dir_fd=row["fd"], dst_dir_fd=row["fd"])


def owned_postimage(row, state, name):
    return (node(state) == row["stageNodes"].get(name)
            and ownership(state) == ownership(row["before"]) and state.st_nlink == 1)


def sync_dir(path):
    fd = os.open(path, DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def emit(path, record, limit):
    body = (json.dumps(record, indent=2) + "\n").encode()
    require(len(body) <= limit, f"Receipt exceeds its B allocation: {path.name}")
    with os.fdopen(os.open(path, WRITE, 0o600), "wb") as stream:
        require(stream.write(body) == len(body), f"Short receipt write: {path}")
        stream.flush()
        os.fsync(stream.fileno())
    sync_dir(path.parent)
    return pin(path, body)


def rollback(rows, lock_fd, pins):
    outcomes = []
    for row in reversed(rows):
        try:
            check_parent(row)
            data, state = read(row["path"], row["fd"])
            if not owned_postimage(row, state, row["next"]):
                if row.get("replaced"):
                    # Fail closed if somebody replaced or edited our newly installed inode.
                    raise RuntimeError("Installed candidate generation moved or was replaced")
                continue
            require(data == row["candidate"]
                    and ("installed" not in row or identity(state) == identity(row["installed"])),
                    "Installed candidate bytes or generation drifted before rollback")
            lock_matches(lock_fd, pins["lock"])
            replace(row, row["back"], row["preimage"], data, state)
            os.fsync(row["fd"])
            data, state = read(row["path"], row["fd"])
            require(data == row["preimage"] and owned_postimage(row, state, row["back"])
                    and state.st_mtime_ns == row["before"].st_mtime_ns, "Rollback readback differs")
            outcomes.append(dict(path=str(row["path"]), restored=pin(row["path"], data), identity=identity(state)))
        except BaseException as error:
            outcomes.append(dict(path=str(row["path"]), refusedOrFailed=repr(error)))
    return outcomes


def clean_stages(rows, preserve_rollback):
    errors = []
    for row in rows:
        for name, owned in row["stageNodes"].items():
            if preserve_rollback and name == row["back"]:
                continue
            try:
                check_parent(row)
                try:
                    current = os.stat(name, dir_fd=row["fd"], follow_symlinks=False)
                except FileNotFoundError:
                    continue
                require(node(current) == owned, f"Refusing to unlink foreign stage: {name}")
                os.unlink(name, dir_fd=row["fd"])
                os.fsync(row["fd"])
            except BaseException as error:
                errors.append(repr(error))
    return errors


def transact(pins, finance, pins_pin, finance_pin, lock_fd, stack):
    guards(pins)
    closed_finance(finance, pins)
    rows = prepare_targets(pins, stack)
    issued_free = admit(pins, finance)
    tag = secrets.token_hex(8)
    for row in rows:
        row.update(next=f".alldoc-page-frame-{tag}.new", back=f".alldoc-page-frame-{tag}.rollback",
                   stageNodes={})
    phase = HERE / "actual"
    phase.mkdir(mode=0o700)
    sync_dir(HERE)
    limit = pins["bill"]["B"]["perRecordBytes"]
    emit(phase / "START.json", dict(utc=utc(), pins=pins_pin, finance=finance_pin,
                                    underLockFreeBefore=issued_free,
                                    stagePaths=[str(row["path"].with_name(row[key]))
                                                for row in rows for key in ("next", "back")]), limit)
    failures = []
    rolled_back = []
    receipt = None
    try:
        allocated = 0
        directories = {node(os.fstat(row["fd"])): (row["fd"], os.fstat(row["fd"]).st_blocks)
                       for row in rows}
        for row in rows:
            allocated += stage(row, row["next"], row["candidate"])
            allocated += stage(row, row["back"], row["preimage"], keep_mtime=True)
            os.fsync(row["fd"])
        root_bill = pins["bill"]["root"]
        require(allocated <= root_bill["candidateStagingBytes"] + root_bill["rollbackStagingBytes"],
                "Actual sibling allocation exceeds the billed staging allowance")
        directory_growth = sum(max(0, os.fstat(fd).st_blocks - blocks) * 512
                               for fd, blocks in directories.values())
        require(directory_growth <= root_bill["directoryGrowthAllowanceBytes"],
                "Actual Root target-directory allocation exceeds the billed allowance")
        remaining = root_bill["freeReserveBytes"] + finance["retainedForOtherWorkBytes"]["root"]
        require(available(pins)["root"] >= remaining, "Root reserve does not fit after staging")
        for row in rows:
            check_parent(row)
            data, state = read(row["path"], row["fd"])
            require(data == row["preimage"] and identity(state) == identity(row["before"]),
                    f"Preimage differs before first replacement: {row['path']}")
        for row in rows:
            lock_matches(lock_fd, pins["lock"])
            replace(row, row["next"], row["candidate"], row["preimage"], row["before"])
            row["replaced"] = True
            os.fsync(row["fd"])
            data, state = read(row["path"], row["fd"])
            require(data == row["candidate"] and owned_postimage(row, state, row["next"]),
                    f"Canonical postimage readback differs: {row['path']}")
            row["installed"] = state
        guards(pins)
        lock_matches(lock_fd, pins["lock"])
        postimages = []
        for row in rows:
            check_parent(row)
            data, state = read(row["path"], row["fd"])
            require(data == row["candidate"] and identity(state) == identity(row["installed"]),
                    f"Final canonical postimage differs: {row['path']}")
            postimages.append(dict(pin=pin(row["path"], data), identity=identity(state)))
        receipt = emit(phase / "ADOPTION-RECEIPT.json",
                       dict(status="CANONICAL_SOURCE_READBACK_VERIFIED", utc=utc(), pins=pins_pin,
                            finance=finance_pin, underLockFreeBefore=issued_free, actualStagedBytes=allocated,
                            actualRootDirectoryGrowthBytes=directory_growth,
                            before=[item["canonical"] for item in pins["targets"]], postimages=postimages,
                            protectedNineMatch=True, frozenGuardsMatch=True, rollbackOutcomes=[],
                            testsRun=False, checkpointRun=False, packageConsumptionChanged=False), limit)
    except BaseException as error:
        failures.append(repr(error))
        rolled_back = rollback(rows, lock_fd, pins)
    failures.extend(clean_stages(rows, any("refusedOrFailed" in row for row in rolled_back)))
    return phase, receipt, failures, rolled_back


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pins-sha256", required=True)
    parser.add_argument("--finance", required=True, type=Path)
    parser.add_argument("--finance-sha256", required=True)
    args = parser.parse_args()
    pins_path = HERE / "PINS.json"
    raw = read(pins_path)[0]
    pins_pin = pin(pins_path, raw)
    require(pins_pin["sha256"] == args.pins_sha256, "PINS digest differs")
    pins = json.loads(raw)
    require(pins["root"] == str(ROOT) and pins["directory"] == str(HERE)
            and HERE.is_relative_to(B) and pins["entrypoint"] == pin(Path(__file__).resolve(), read(Path(__file__).resolve())[0]),
            "Pinned script or packet location differs")
    finance_path = args.finance.resolve(strict=True)
    require(finance_path.is_relative_to(B), "Expected the coordinator's finance binding under B")
    raw = read(finance_path)[0]
    finance_pin = pin(finance_path, raw)
    require(finance_pin["sha256"] == args.finance_sha256, "Finance binding digest differs")
    finance = json.loads(raw)
    closed_finance(finance, pins)
    admit(pins, finance)

    with contextlib.ExitStack() as stack:
        lock_fd = os.open(pins["lock"]["path"], os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK)
        stack.callback(os.close, lock_fd)
        lock_matches(lock_fd, pins["lock"])
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_matches(lock_fd, pins["lock"])
        phase, receipt, failures, outcomes = transact(pins, finance, pins_pin, finance_pin, lock_fd, stack)
        try:
            lock_matches(lock_fd, pins["lock"])
            fcntl.flock(lock_fd, fcntl.LOCK_UN)
        except BaseException as error:
            failures.append(repr(error))
    complete = receipt is not None and not failures
    terminal = dict(status="CLOSED0" if complete else "CLOSED1", exitCode=0 if complete else 1,
                    utc=utc(), receipt=receipt, errors=failures, rollbackOutcomes=outcomes,
                    availableBytes=available(pins))
    terminal_pin = emit(phase / "TERMINAL.json", terminal, pins["bill"]["B"]["perRecordBytes"])
    print(json.dumps(dict(terminal=terminal_pin, **terminal)), flush=True)
    return terminal["exitCode"]


if __name__ == "__main__":
    raise SystemExit(main())
