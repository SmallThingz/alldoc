"""Exact release-mapping standard-zstd custody; future Turing operation only."""
import argparse
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import resource
import stat
import subprocess
import sys
import threading
import time
import traceback

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
CHUNK = 1024 * 1024
STATE = {"commands": [], "created": [], "unlinked": [], "restored": [], "closureErrors": []}
WRITTEN = {"root": 0, "shm": 0}
RESERVED = {"root": 0, "shm": 0}
DIRECTORIES = {}


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def signature(s):
    return (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns,
            stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid, s.st_nlink, s.st_blocks)


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, "Physical path required: " + str(p))
    fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, "rb") as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode), "Regular file required: " + str(p))
        h = hashlib.file_digest(f, "sha256").hexdigest()
        need(signature(s) == signature(os.fstat(f.fileno())) == signature(p.lstat()),
             "File changed during full read: " + str(p))
    return {"path": str(p), "bytes": s.st_size, "sha256": h}


def verify(row, path=None):
    actual = pin(path or row["path"])
    need(all(actual[k] == row[k] for k in ("bytes", "sha256")), "Full pin differs: " + actual["path"])
    if path is None:
        need(actual["path"] == row["path"], "Literal path differs")
    return actual


def read(row, path=None):
    p = Path(path or row["path"])
    before = verify(row, p if path is not None else None)
    value = json.loads(p.read_bytes())
    need(pin(p) == before, "JSON changed during parse")
    return value


def directory(path, expected=None):
    p = Path(path)
    need(p.resolve(strict=True) == p, "Physical directory required: " + str(p))
    s = p.lstat()
    need(stat.S_ISDIR(s.st_mode) and s.st_uid == os.getuid(), "Owned directory required")
    row = dict(path=str(p), device=s.st_dev, inode=s.st_ino, uid=s.st_uid,
               gid=s.st_gid, mode=stat.S_IMODE(s.st_mode))
    if expected:
        need(row == expected, "Directory identity differs")
    return row


def fsync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def track_directory(path, new=False):
    p = Path(path)
    if str(p) not in DIRECTORIES:
        DIRECTORIES[str(p)] = 0 if new else p.lstat().st_blocks * 512


def directory_costs(b, a):
    costs = {"root": 0, "shm": 0}
    for name, before in DIRECTORIES.items():
        p = Path(name)
        area = "root" if p.is_relative_to(Path(b["rootFilesystem"])) else "shm"
        costs[area] += max(0, p.lstat().st_blocks * 512 - before)
    need(all(costs[k] <= a["directoryMaxBytes"][k] for k in costs),
         "Actual touched-directory allocation exceeds accepted cap; retain all output")
    return costs


def reserve_record(size, area, a, closing=False):
    base = "/workspace/alldoc" if area == "root" else "/dev/shm"
    block = os.statvfs(base).f_frsize
    charge = ((size + block - 1) // block) * block
    reserve = 0 if closing or area == "root" else a["closureReserveBytes"]
    need(RESERVED[area] + charge <= a["recordMaxBytes"][area] - reserve,
         "Allocated record budget exceeded")
    RESERVED[area] += charge  # Conservative reservation also retains partial/failed writes.
    return charge


def emit(parent, name, value, area, admission, closing=False):
    data = (json.dumps(value, indent=2, sort_keys=True) + "\n").encode()
    reserve_record(len(data), area, admission, closing)
    p = Path(parent) / name
    fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    STATE["created"].append(str(p))
    with os.fdopen(fd, "wb", buffering=0) as f:
        at = 0
        while at < len(data):
            written = f.write(data[at:])
            need(written and written > 0, "Short metadata write")
            at += written
            WRITTEN[area] += written
        os.fsync(f.fileno())
    fsync_dir(p.parent)
    result = pin(p)
    need(result["bytes"] == len(data) and result["sha256"] == hashlib.sha256(data).hexdigest(),
         "Independent metadata readback differs")
    return result


def copy_record(source, destination, admission):
    data = Path(source).read_bytes()
    reserve_record(len(data), "root", admission)
    p = Path(destination)
    if not p.parent.exists():
        track_directory(p.parent, new=True)
        p.parent.mkdir(mode=0o700)
        fsync_dir(p.parent.parent)
    directory(p.parent)
    fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    STATE["created"].append(str(p))
    with os.fdopen(fd, "wb", buffering=0) as f:
        at = 0
        while at < len(data):
            n = f.write(data[at:])
            need(n and n > 0, "Short Root source-copy write")
            at += n
            WRITTEN["root"] += n
        os.fsync(f.fileno())
    fsync_dir(p.parent)
    actual = pin(p)
    expected = pin(Path(source))
    need((actual["bytes"], actual["sha256"]) == (expected["bytes"], expected["sha256"]),
         "Durable source-copy readback differs")
    return {"original": expected, "retained": actual}


def source_inputs(args):
    b = json.loads((HERE / "BINDINGS.json").read_bytes())
    sp = pin(HERE / "SOURCE-PINS.json")
    source = json.loads((HERE / "SOURCE-PINS.json").read_bytes())
    original_root = Path(b["sourceRoot"])
    for row in source["bundle"]:
        relative = Path(row["path"]).relative_to(original_root)
        verify(row, HERE / relative)
    council_pin = verify(dict(path=args.acceptance, bytes=Path(args.acceptance).stat().st_size,
                              sha256=args.acceptance_sha256))
    council = read(council_pin)
    reported_source = council.get("sourceManifest")
    need(council["decision"] == "ACCEPT" and council["scope"] == b["scope"] and
         reported_source == dict(path=str(original_root / "SOURCE-PINS.json"),
                                 bytes=sp["bytes"], sha256=sp["sha256"]),
         "Exact source council association required")
    manifest = read(b["manifest"], HERE / "CURRENT-MAPPING-MANIFEST.json")
    return b, manifest, sp, council_pin


def source_row(row):
    actual = verify(row)
    s = Path(row["path"]).lstat()
    expected = (row["device"], row["inode"], row["bytes"], row["mtimeNs"], row["ctimeNs"],
                row["mode"], row["uid"], row["gid"], row["links"], row["allocatedBytes"] // 512)
    need(signature(s) == expected and s.st_nlink == 1 and s.st_uid == os.getuid() and s.st_gid == os.getgid(),
         "Exact owned single-link source identity differs")
    return actual


def source_tree(b, manifest, mode, successful_unlinks=()):
    root = Path(b["rawRoot"])
    directory(root, manifest["directory"])
    removed = {r["name"] for r in successful_unlinks}
    expected = {r["name"] for r in manifest["files"]}
    if mode == "restore":
        expected = {b["marker"]}
    else:
        expected -= removed
    need({p.name for p in root.iterdir()} == expected, "Literal source membership differs")
    for row in manifest["files"]:
        if row["name"] in expected:
            source_row(row)
    return sorted(expected)


def process_visibility(raw_root):
    seen, jvms, unreadable = [], [], 0
    for p in Path("/proc").iterdir():
        if not p.name.isdigit() or int(p.name) == os.getpid():
            continue
        try:
            argv = (p / "cmdline").read_bytes().decode(errors="replace").split("\0")
            if argv and Path(argv[0]).name == "java" and any(
                    x in a for a in argv for x in ("Gradle", "org.gradle.", "kotlin.daemon", "KotlinCompileDaemon")):
                jvms.append(int(p.name))
            for entry in (p / "fd").iterdir():
                try:
                    target = os.readlink(entry).removesuffix(" (deleted)")
                except OSError:
                    continue
                if target == raw_root or target.startswith(raw_root + "/"):
                    seen.append(dict(pid=int(p.name), kind="fd", target=target))
            for kind in ("cwd", "exe"):
                target = os.readlink(p / kind)
                if target == raw_root or target.startswith(raw_root + "/"):
                    seen.append(dict(pid=int(p.name), kind=kind, target=target))
            for line in (p / "maps").read_text().splitlines():
                if raw_root in line:
                    seen.append(dict(pid=int(p.name), kind="map", target=line))
        except (OSError, PermissionError):
            unreadable += 1
    return dict(observed=seen, activeOwnJvms=jvms, unreadableProcesses=unreadable,
                universalAbsenceClaimed=False)


def amount(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def free_bytes():
    return {p: os.statvfs(p).f_bavail * os.statvfs(p).f_frsize
            for p in ("/workspace/alldoc", "/dev/shm")}


def cgroup_admission(b, a):
    path = Path(b["cgroupDirectory"])
    need(path.resolve(strict=True) == path, "Physical source-bound cgroup directory required")
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC)
    try:
        before = os.fstat(fd)
        def value(name):
            entry = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC, dir_fd=fd)
            with os.fdopen(entry, "r", encoding="ascii") as stream:
                need(stat.S_ISREG(os.fstat(stream.fileno()).st_mode), "Cgroup regular control file required")
                return stream.read().strip()
        pid = str(os.getpid())
        need(pid in value("cgroup.procs").splitlines(), "Operator PID is not in the charged cgroup")
        current, maximum = value("memory.current"), value("memory.max")
        need(current.isdecimal() and maximum.isdecimal() and int(maximum) > 0,
             "Fresh finite cgroup v2 current/max required; no unbounded or cached fallback")
        growth = sum(a["additionalBytesRequired"].values())
        total = int(current) + a["rssBudgetBytes"] + growth
        need(total <= int(maximum), "Fresh cgroup current + RSS + both filesystem growth does not fit")
        need(pid in value("cgroup.procs").splitlines(), "Operator left the charged cgroup during admission")
        after, named = os.fstat(fd), path.lstat()
        need((before.st_dev, before.st_ino) == (after.st_dev, after.st_ino) ==
             (named.st_dev, named.st_ino) and stat.S_ISDIR(named.st_mode) and
             path.resolve(strict=True) == path, "Charged cgroup FD/path association changed")
        return dict(path=str(path), device=before.st_dev, inode=before.st_ino, operatorPid=os.getpid(),
                    ownPidMembership=True, memoryCurrentBytes=int(current), memoryMaxBytes=int(maximum),
                    additionalRssBudgetBytes=a["rssBudgetBytes"], filesystemGrowthBytes=a["additionalBytesRequired"],
                    admittedTotalBytes=total, headroomAfterBudgetBytes=int(maximum) - total, utc=utc())
    finally:
        os.close(fd)


def admission(args, b, sp):
    p = Path(args.admission)
    row = verify(dict(path=str(p), bytes=p.stat().st_size, sha256=args.admission_sha256))
    a = read(row)
    need(a["scope"] == b["scope"] and a["sourcePinsSha256"] == sp["sha256"] and
         a["mode"] == args.mode and a["phase"] == str(Path(b["phaseRoot"]) / (args.mode + "-01")) and
         a["keeper"] == b["keeper"] and a["rawRoot"] == b["rawRoot"] and a["consumersReleased"] is True and
         a["allLiveOutputsCharged"] is True and a["futureFullRestoreAllocatedBytes"] == b["fullRestoreAllocatedBytes"],
         "Fresh phase/resource/reader scope association differs")
    for key in ("additionalBytesRequired", "reserveBytes"):
        need(set(a[key]) == {"/workspace/alldoc", "/dev/shm"} and all(amount(v) for v in a[key].values()),
             "Exact Root and SHM nonnegative integer ledgers required")
    for key in ("recordMaxBytes", "directoryMaxBytes", "temporaryBytes"):
        need(set(a[key]) == {"root", "shm"} and all(amount(v) for v in a[key].values()), "Two-area cap differs")
    for key in ("frameMaxBytes", "frameAllocationAllowanceBytes", "closureReserveBytes",
                "rssBudgetBytes", "codecAddressSpaceLimitBytes", "childTimeoutSeconds", "childStderrMaxBytes"):
        need(amount(a[key]) and a[key] > 0, "Positive explicit resource field required: " + key)
    need(a["recordMaxBytes"]["shm"] > a["closureReserveBytes"], "Closure records must be funded")
    need(a["rssBudgetIncludesPythonCodecAndBuffers"] is True and
         a["temporaryBytes"] == {"root": 0, "shm": 0},
         "No raw/temp archive copies; explicit Python/codec/buffer RSS budget required")
    need(a["codec"]["path"] == b["codecPath"], "Maintained zstd path differs")
    verify(a["codec"])
    root_needed = a["recordMaxBytes"]["root"] + a["directoryMaxBytes"]["root"]
    if args.mode == "archive":
        root_needed += a["frameMaxBytes"] + a["frameAllocationAllowanceBytes"]
        block = os.statvfs("/workspace/alldoc").f_frsize
        need(a["frameAllocationAllowanceBytes"] >= 9 * (block - 1), "Nine-frame allocation rounding not funded")
    shm_needed = a["recordMaxBytes"]["shm"] + a["directoryMaxBytes"]["shm"]
    if args.mode == "restore":
        shm_needed += b["fullRestoreAllocatedBytes"]
    need(a["additionalBytesRequired"]["/workspace/alldoc"] >= root_needed and
         a["additionalBytesRequired"]["/dev/shm"] >= shm_needed,
         "Implemented frame/record/directory/whole-restore lifecycle not fully charged")
    available = free_bytes()
    for path in available:
        need(available[path] >= a["additionalBytesRequired"][path] + a["reserveBytes"][path],
             "Fresh filesystem budget does not fit: " + path)
    need(isinstance(a["preservationPins"], list), "Explicit bounded preservation rows required")
    for r in a["preservationPins"]:
        verify(r)
    available["cgroup"] = cgroup_admission(b, a)
    return a, row, available


def terminate(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)


def child(argv, phase, name, a, consume):
    log = phase / (name + ".stderr.log")
    reserve_record(a["childStderrMaxBytes"], "shm", a)
    started = time.monotonic()
    record = dict(name=name, pid=None, parentPid=os.getpid(), argv=argv, timedOut=False,
                  stderrPath=str(log), exitCode=None)
    STATE["commands"].append(record)
    proc, timer = None, None
    def limits():
        resource.setrlimit(resource.RLIMIT_AS, (a["codecAddressSpaceLimitBytes"], a["codecAddressSpaceLimitBytes"]))
        resource.setrlimit(resource.RLIMIT_FSIZE, (a["childStderrMaxBytes"], a["childStderrMaxBytes"]))
    def timeout():
        if proc is not None and proc.poll() is None:
            record["timedOut"] = True
            try:
                proc.kill()
            except ProcessLookupError:
                pass
    with log.open("xb", buffering=0) as stderr:
        STATE["created"].append(str(log))
        primary = None
        try:
            proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=stderr, cwd=phase, preexec_fn=limits)
            record["pid"] = proc.pid
            timer = threading.Timer(a["childTimeoutSeconds"], timeout)
            timer.daemon = True
            timer.start()
            value = consume(proc.stdout)
            need(proc.wait(timeout=5) == 0 and not record["timedOut"], "Codec failed/timed out: " + name)
            return value
        except BaseException as error:
            primary = error
            record["firstFailure"] = dict(type=type(error).__name__, message=str(error))
            raise
        finally:
            if timer is not None:
                timer.cancel()
            try:
                if proc is not None:
                    terminate(proc)
                    proc.stdout.close()
                record.update(exitCode=proc.returncode if proc else None,
                              seconds=time.monotonic() - started, stderrBytes=log.stat().st_size)
                WRITTEN["shm"] += record["stderrBytes"]
                os.fsync(stderr.fileno())
                fsync_dir(phase)
            except BaseException as error:
                record["closureFailure"] = dict(type=type(error).__name__, message=str(error))
                STATE["closureErrors"].append(record["closureFailure"])
                if primary is None:
                    raise


def encode(row, frame, used, b, a, phase):
    fd = os.open(frame, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    STATE["created"].append(str(frame))
    with os.fdopen(fd, "wb", buffering=0) as out:
        def write_stream(stream):
            h, count = hashlib.sha256(), 0
            while block := stream.read(CHUNK):
                need(used + count + len(block) <= a["frameMaxBytes"], "Aggregate frame byte cap reached")
                at = 0
                while at < len(block):
                    n = out.write(block[at:])
                    need(n and n > 0, "Short frame write")
                    at += n
                    count += n
                h.update(block)
            out.flush()
            os.fsync(out.fileno())
            return dict(bytes=count, sha256=h.hexdigest())
        encoded = child([b["codecPath"]] + b["encodeArguments"] + ["--", row["path"]],
                        phase, "encode-" + row["name"], a, write_stream)
    fsync_dir(frame.parent)
    observed = pin(frame)  # Independent Root read, not an encoder's output counter.
    need((observed["bytes"], observed["sha256"]) == (encoded["bytes"], encoded["sha256"]),
         "Full Root frame readback differs")
    source_row(row)
    return observed


def decode_stream(row, frame, b, a, phase, output=None):
    # A new decoder process reads the durable physical Root frame.
    verify(frame)
    raw = None if output is not None else open(row["path"], "rb", buffering=0)
    try:
        def compare(stream):
            h, count = hashlib.sha256(), 0
            while block := stream.read(CHUNK):
                count += len(block)
                need(count <= row["bytes"], "Decoded stream exceeds exact original size")
                if raw is not None:
                    need(raw.read(len(block)) == block, "Independent full decoded/raw comparison differs")
                if output is not None:
                    at = 0
                    while at < len(block):
                        n = output.write(block[at:])
                        need(n and n > 0, "Short whole-file restore write")
                        at += n
                h.update(block)
            need(count == row["bytes"] and h.hexdigest() == row["sha256"], "Decoded size/SHA/EOF differs")
            if raw is not None:
                need(raw.read(1) == b"", "Original has extra bytes")
            return dict(name=row["name"], bytes=count, sha256=h.hexdigest(), eof=True,
                        fullRawCmp=raw is not None, materializedFullFile=output is not None)
        proof = child([b["codecPath"]] + b["decodeArguments"] + ["--", frame["path"]],
                      phase, ("restore-" if output is not None else "stream-") + row["name"], a, compare)
    finally:
        if raw is not None:
            raw.close()
    verify(frame)
    if output is None:
        source_row(row)
    return proof


def durable_custody(args, b, manifest):
    need(args.custody_sha256, "Actual accepted keeper pin is required")
    p = Path(b["keeper"]) / "CUSTODY.json"
    cp = verify(dict(path=str(p), bytes=p.stat().st_size, sha256=args.custody_sha256))
    c = read(cp)
    need(c["status"] == "EXACT_ROOT_FRAMES_FULL_STREAM_VERIFIED_NOT_MATERIALIZED_RESTORE" and
         c["scope"] == b["scope"] and c["rawManifestIdentity"] == b["manifest"] and
         len(c["frames"]) == 9 and c["proof"]["all9SizeShaEofRawCmp"] is True,
         "Complete exact current keeper required, not old75 marker")
    durable_manifest = read(c["durableManifest"])
    need(durable_manifest == manifest, "Durable manifest differs")
    need([r["original"] for r in c["frames"]] == manifest["files"] and
         [r["name"] for r in c["frames"]] == [r["name"] for r in manifest["files"]],
         "Exact ordered current nine-file set required")
    proof = read(c["proof"]["pin"])
    need(proof["all9SizeShaEofRawCmp"] is True and len(proof["proofs"]) == 9 and
         all(p == dict(name=r["name"], bytes=r["bytes"], sha256=r["sha256"], eof=True,
                       fullRawCmp=True, materializedFullFile=False)
             for p, r in zip(proof["proofs"], manifest["files"])), "Full stream proof differs")
    for r in c["frames"]:
        need(r["frame"]["path"] == str(Path(b["keeper"]) / "frames" / r["original"]["frameName"]),
             "Literal durable frame path differs")
        verify(r["frame"])
    for r in c["retainedSource"]:
        verify(r["retained"])
    return cp, c


def operate(args, b, manifest, sp, council, a, admission_pin, phase):
    keeper = Path(b["keeper"])
    if args.mode == "archive":
        need(not keeper.exists(), "Keeper already exists; preserve failed/unqualified output")
        source_tree(b, manifest, "archive")
        directory(keeper.parent)
        track_directory(keeper.parent)
        track_directory(keeper, new=True)
        track_directory(keeper / "frames", new=True)
        keeper.mkdir(mode=0o700)
        STATE["created"].append(str(keeper))
        (keeper / "frames").mkdir(mode=0o700)
        fsync_dir(keeper.parent)
        fsync_dir(keeper)
        retained = []
        source = json.loads((HERE / "SOURCE-PINS.json").read_bytes())
        original_root = Path(b["sourceRoot"])
        for r in source["bundle"]:
            rel = Path(r["path"]).relative_to(original_root)
            retained.append(copy_record(HERE / rel, keeper / "source" / rel, a))
        retained.append(copy_record(HERE / "SOURCE-PINS.json", keeper / "source/SOURCE-PINS.json", a))
        retained.append(copy_record(council["path"], keeper / "source/COUNCIL.json", a))
        retained.append(copy_record(admission_pin["path"], keeper / "ARCHIVE-ADMISSION.json", a))
        frames, proofs, used = [], [], 0
        for row in manifest["files"]:
            frame = encode(row, keeper / "frames" / row["frameName"], used, b, a, phase)
            used += frame["bytes"]
            frames.append(dict(name=row["name"], original=row, frame=frame))
            need(sum(Path(f["frame"]["path"]).lstat().st_blocks * 512 for f in frames) <=
                 a["frameMaxBytes"] + a["frameAllocationAllowanceBytes"], "Actual frame allocation cap exceeded")
            proofs.append(decode_stream(row, frame, b, a, phase))
            directory_costs(b, a)
        source_tree(b, manifest, "archive")
        proof = emit(keeper, "FULL-STREAM-PROOF.json",
                     dict(all9SizeShaEofRawCmp=True, proofs=proofs,
                          kind="INDEPENDENT_ROOT_STREAM_NOT_FULL_MATERIALIZED_RESTORE"), "root", a)
        custody = emit(keeper, "CUSTODY.json",
                       dict(status="EXACT_ROOT_FRAMES_FULL_STREAM_VERIFIED_NOT_MATERIALIZED_RESTORE",
                            scope=b["scope"], rawManifestIdentity=b["manifest"],
                            durableManifest=pin(keeper / "source/CURRENT-MAPPING-MANIFEST.json"),
                            frames=frames, proof=dict(pin=proof, all9SizeShaEofRawCmp=True),
                            retainedSource=retained, codec=a["codec"],
                            markerKeptInPlace=True, independentOfOld75Archive=True), "root", a)
        return dict(custody=custody, frameBytes=used, potentialOnly=manifest["potentialRetiredAllocatedBytes"],
                    actualRetiredBytes=0)
    cp, c = durable_custody(args, b, manifest)
    track_directory(keeper)
    if args.mode == "retire":
        archive_result = read(a["archiveResult"])
        release = read(a["archiveRelease"])
        need(archive_result["status"] == "PASS" and archive_result["mode"] == "archive" and
             archive_result["scope"] == b["scope"] and
             all(archive_result["sourcePins"][k] == sp[k] for k in ("bytes", "sha256")) and
             a["archiveResult"]["path"] == str(Path(b["phaseRoot"]) / "archive-01/RESULT.json") and
             a["archiveRelease"]["path"] == str(Path(b["phaseRoot"]) / "archive-01/LOCK-RELEASED.json") and
             archive_result["boundedPreservationMatched"] is True and
             archive_result["operation"]["custody"] == cp and release["released"] is True and
             release["closureErrors"] == [] and release["result"] == a["archiveResult"], "Closed original archive result/release required")
        source_tree(b, manifest, "retire")
        # Repeat full Root pin/readback and independent stream/raw checks immediately before unlink.
        for r in c["frames"]:
            decode_stream(r["original"], r["frame"], b, a, phase)
        copy_record(a["archiveResult"]["path"], keeper / "ARCHIVE-RESULT.json", a)
        copy_record(a["archiveRelease"]["path"], keeper / "ARCHIVE-RELEASE.json", a)
        directory_costs(b, a)
        # All stream checks, durable records and bounded guards precede the first literal unlink.
        source_tree(b, manifest, "retire")
        for preservation in a["preservationPins"]:
            verify(preservation)
        verify(a["codec"])
        for row in manifest["files"]:
            if not row["retire"]:
                continue
            source_row(row)
            os.unlink(row["path"])
            STATE["unlinked"].append(row)  # Record actual success BEFORE fsync/receipt writes.
            fsync_dir(b["rawRoot"])
            emit(phase, "UNLINK-%02d.json" % len(STATE["unlinked"]), row, "shm", a)
        source_tree(b, manifest, "retire", STATE["unlinked"])
        retired = emit(keeper, "RETIREMENT.json",
                       dict(custody=cp, successfulLiteralUnlinks=STATE["unlinked"],
                            originalMarkerKept=True, all8PayloadPathsAbsent=True,
                            actualRetiredAllocatedBytes=sum(r["allocatedBytes"] for r in STATE["unlinked"])),
                       "root", a)
        return dict(custody=cp, retirement=retired, restored=False)
    source_tree(b, manifest, "restore")
    for r in c["frames"]:
        row = r["original"]
        if not row["retire"]:
            decode_stream(row, r["frame"], b, a, phase)
            continue
        fd = os.open(row["path"], os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, row["mode"])
        STATE["created"].append(row["path"])
        with os.fdopen(fd, "wb", buffering=0) as out:
            decode_stream(row, r["frame"], b, a, phase, output=out)
            os.fchmod(out.fileno(), row["mode"])
            os.fsync(out.fileno())
        os.utime(row["path"], ns=(row["mtimeNs"], row["mtimeNs"]), follow_symlinks=False)
        metadata_fd = os.open(row["path"], os.O_RDONLY | os.O_NOFOLLOW)
        try:
            os.fsync(metadata_fd)
        finally:
            os.close(metadata_fd)
        fsync_dir(b["rawRoot"])
        restored = verify(row)  # Full physical-file readback after materialization.
        s = Path(row["path"]).lstat()
        need(stat.S_IMODE(s.st_mode) == row["mode"] and s.st_nlink == 1 and
             s.st_uid == row["uid"] and s.st_gid == row["gid"] and s.st_mtime_ns == row["mtimeNs"],
             "Restored mode/owner/mtime differs")
        STATE["restored"].append(restored)
    return dict(custody=cp, materializedWholePayloadFiles=8, markerVerifiedNotOverwritten=True,
                restored=STATE["restored"], inodeAndCtimeContinuityClaimed=False)


def restore_closure(b, manifest, complete):
    root = Path(b["rawRoot"])
    expected = {b["marker"]} | {Path(p).name for p in STATE["created"] if Path(p).parent == root}
    need({p.name for p in root.iterdir()} == expected, "Restored/partial membership differs")
    if complete:
        need(expected == {r["name"] for r in manifest["files"]}, "Whole restore incomplete")
    for row in manifest["files"]:
        if row["name"] == b["marker"]:
            source_row(row)
        elif row["name"] in {Path(p["path"]).name for p in STATE["restored"]}:
            verify(row)
            st = Path(row["path"]).lstat()
            need(stat.S_IMODE(st.st_mode) == row["mode"] and st.st_nlink == 1 and
                 st.st_uid == row["uid"] and st.st_gid == row["gid"] and
                 st.st_mtime_ns == row["mtimeNs"], "Qualified restored metadata changed")
    return dict(names=sorted(expected), complete=complete, partialFilesRetained=True)


def verify_shared_lock(lock, b):
    path = Path(b["lock"])
    need(path.resolve(strict=True) == path, "Existing physical shared-lock path required")
    fd_stat, path_stat = os.fstat(lock.fileno()), path.lstat()
    need(stat.S_ISREG(fd_stat.st_mode) and stat.S_ISREG(path_stat.st_mode) and
         fd_stat.st_nlink == path_stat.st_nlink == 1 and
         (fd_stat.st_dev, fd_stat.st_ino) == (path_stat.st_dev, path_stat.st_ino),
         "Existing regular single-link shared-lock FD/path identity required")
    generation = dict(path=str(path), device=fd_stat.st_dev, inode=fd_stat.st_ino,
                      type="regular", links=fd_stat.st_nlink)
    need(generation == b["lockGeneration"], "Shared-lock generation differs; never create a replacement")
    return generation


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("archive", "retire", "restore"))
    for name in ("acceptance", "acceptance-sha256", "admission", "admission-sha256"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--custody-sha256")
    args = parser.parse_args()
    b, manifest, sp, council = source_inputs(args)
    lock_fd = os.open(b["lock"], os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC)
    lock = os.fdopen(lock_fd, "r+b")
    try:
        verify_shared_lock(lock, b)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        return 75
    except BaseException:
        lock.close()
        raise
    phase, result_pin, a, released = None, None, None, False
    result = dict(status="FAILED", scope=b["scope"], mode=args.mode, sourcePins=sp, sourceCouncil=council,
                  firstFailure=None, operation=None, started=utc(), state=STATE,
                  boundedPreservationMatched=None)
    try:
        result["lockGeneration"] = verify_shared_lock(lock, b)
        a, admitted, available = admission(args, b, sp)
        view = process_visibility(b["rawRoot"])
        need(not view["observed"] and not view["activeOwnJvms"], "Observed reader/own JVM still active")
        source_tree(b, manifest, "restore" if args.mode == "restore" else args.mode)
        candidate_phase = Path(a["phase"])
        need(not candidate_phase.exists(), "Phase exists; never replay/overwrite an old attempt")
        directory(candidate_phase.parent.parent)
        track_directory(candidate_phase.parent.parent)
        if not candidate_phase.parent.exists():
            track_directory(candidate_phase.parent, new=True)
            candidate_phase.parent.mkdir(mode=0o700)
            fsync_dir(candidate_phase.parent.parent)
        directory(candidate_phase.parent)
        track_directory(candidate_phase.parent)
        track_directory(candidate_phase, new=True)
        candidate_phase.mkdir(mode=0o700)
        phase = candidate_phase
        fsync_dir(phase.parent)
        directory_costs(b, a)
        emit(phase, "START.json", dict(pid=os.getpid(), utc=utc(), admission=admitted,
                                     sourcePins=sp, visibility=view, available=available), "shm", a)
        before = [verify(r) for r in a["preservationPins"]]
        emit(phase, "GUARDS-BEFORE.json", before, "shm", a)
        result["operation"] = operate(args, b, manifest, sp, council, a, admitted, phase)
        result["status"] = "PASS"
    except BaseException as error:
        result["firstFailure"] = dict(type=type(error).__name__, message=str(error),
                                     traceback=traceback.format_exc())
    finally:
        if a is not None:
            try:
                verify_shared_lock(lock, b)
                after = [verify(r) for r in a["preservationPins"]]
                verify(a["codec"])
                directory(b["rawRoot"], manifest["directory"])
                if args.mode == "restore":
                    result["sourceClosure"] = restore_closure(b, manifest, result["status"] == "PASS")
                else:
                    result["sourceClosure"] = source_tree(b, manifest, args.mode, STATE["unlinked"])
                result["boundedPreservationMatched"] = True
                result["observedFreeBytesAfter"] = free_bytes()
                if phase and phase.is_dir():
                    emit(phase, "GUARDS-AFTER.json", after, "shm", a)
                result["actualDirectoryGrowthBytes"] = directory_costs(b, a)
            except BaseException as error:
                result["boundedPreservationMatched"] = False
                STATE["closureErrors"].append(dict(type=type(error).__name__, message=str(error)))
                result["status"] = "FAILED"
        if STATE["closureErrors"]:
            result["status"] = "FAILED"
        result.update(finished=utc(), recordBytesWritten=WRITTEN, recordAllocationReserved=RESERVED,
                      rssSelfMaxKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
                      rssChildMaxKiB=resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
                      rssConcurrentPeakClaimed=False, failedOrPartialOutputsRetained=True)
        try:
            if phase and phase.is_dir() and a:
                result_pin = emit(phase, "RESULT.json", result, "shm", a, closing=True)
        except BaseException as error:
            STATE["closureErrors"].append(dict(step="result-write", type=type(error).__name__, message=str(error)))
            result["status"] = "FAILED"
        try:
            fcntl.flock(lock, fcntl.LOCK_UN)
            lock.close()
            released = True
        except BaseException as error:
            STATE["closureErrors"].append(dict(step="kernel-unlock-close", type=type(error).__name__, message=str(error)))
            result["status"] = "FAILED"
            try:
                lock.close()
            except BaseException:
                pass
        if phase and phase.is_dir() and a:
            try:
                emit(phase, "LOCK-RELEASED.json", dict(released=released, result=result_pin,
                     mode=args.mode, utc=utc(), closureErrors=STATE["closureErrors"]), "shm", a, closing=True)
            except BaseException as error:
                STATE["closureErrors"].append(dict(step="release-receipt-write", type=type(error).__name__, message=str(error)))
                result["status"] = "FAILED"
        result["kernelReleased"] = released
        # Original tool stdout retains primary failure and actual unlinks even if receipts fail.
        print(json.dumps(result, sort_keys=True), flush=True)
    return 0 if result["status"] == "PASS" and released else 1


if __name__ == "__main__":
    raise SystemExit(main())
