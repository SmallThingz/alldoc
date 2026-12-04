"""One-shot retirement of compile69's two obsolete generated init families."""

import sys

sys.dont_write_bytecode = True

import argparse
from contextlib import ExitStack, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import PurePosixPath
import re
import stat


REPO = "/workspace/alldoc"
CONTROL = "/dev/shm/alldoc-control8a-build-c64cc5a"
PROPOSAL = CONTROL + "/source-proposals/current69-obsolete-groovy-20261204-r2"
MANIFEST = PROPOSAL + "/MANIFEST.json"
MANIFEST_SHA256 = "1819d8ae69377b3140425e1e1f50c4765a6b8906b63f5d09657f3c992b83fac7"
CACHE = REPO + "/.work/gradle-home/caches"
QUALIFICATION = REPO + "/.work/qualification"
CUSTODY = "current69-groovy-retirement-20261204-r2"
SCOPE = "current69-closed-obsolete-private-groovy-init"
LOCK = "alldoc-prod-combined-debug-build.lock"
LOCK_ID = (26, 952175)
ROOT_PLAN = 4587520
RESERVE = 131072
CUSTODY_LIMIT = 65536
LEDGER_SIZE = 16384
MANIFEST_LIMIT = 4 * 1024 * 1024
CONTENT_LIMIT = 512 * 1024 * 1024
ENTRY_LIMIT = 300000
ROOT_GROUPS = {
    "jars-9/90c2355e93036c30e2096cd1837bb30b": (
        107, 2, 815104, "source_set_init_b98tpg3s8d0mjki20fkgei4uw"
    ),
    "jars-9/fcd386cc295367d8626504cbd8eda198": (
        28, 2, 196608, "compile_graph_init_3eqcxc6tg4xbbl9h9j5o573xu"
    ),
    "9.8.2/groovy-dsl/e281b21b898599a76a3de7db34c3e235": (212, 7, 1191936, None),
    "9.8.2/groovy-dsl/cc0816ab562840918fe6862d3b60415b": (54, 7, 286720, None),
}
SELECTED_ROOTS = {CACHE + "/" + group for group in ROOT_GROUPS}
NEIGHBOR_ROOTS = (CACHE + "/jars-9", CACHE + "/9.8.2/groovy-dsl")
COMPILE = CONTROL + "/app-build/source-proposals/pdf-r4-app-test-successor-20261204-attempt-02"
PACKAGE = CONTROL + "/app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204"
PHASE = (CONTROL + "/app-only-primary-0fe-current-20261204-01/.work/qualification/"
         "pdf-r4-app-test-compile-20261204-02")
TERMINAL = CONTROL + "/pdf-r4-test69-operator-20261204-02"
SOURCE_PINS = {
    REPO + "/.work/storage/source109-app-uiqa-build01/uiqa.init.gradle":
        "41eadbc5a8e8d481a1c9d8a944946f59162a5fab8a72e98578982b270652480f",
    "/dev/shm/alldoc-defb054-sequential-build-qq1hdpmc/package/no-native-compile.init.gradle":
        "bf91b1372ce544152f01ad627441bd2ed0b66838d32a501af349b32a77231ff6",
    REPO + "/scripts/native-ui-compile-trace.init.gradle":
        "9a9491170da03f640912c09f15744a9bcb7012437ceb0b62d89bc331b2a1d079",
    COMPILE + "/test-consumer/source-set.init.gradle":
        "438de02f61f88e98d967ecc876624deafc226909c57de5908ae8ea72bdc7486e",
    COMPILE + "/compile-graph.init.gradle":
        "8faa2fdf0bf39f657056b089847e04ae74faa67b4b616fa16cad10fcb0070d91",
    PACKAGE + "/app-packaging/app-unsigned.init.gradle":
        "b155446baedd6d6c9ac40970ca65322d83a59119abd69a2151dd4f79db4f39f1",
    PACKAGE + "/test-packaging/test-context.init.gradle":
        "2ef5bf9aa885ef49965e866064b51dd76ca0d94e912b3104c0417e4953aade5d",
    PACKAGE + "/app-context.init.gradle":
        "4afa72be8a4d986382d0253063ddaaf68b4b90cb2340d612a0fc1da32789e508",
    PACKAGE + "/assemble-graph.init.gradle":
        "0edd4ecf646b1128a019cc497a477e97614d86f16b34402b87342d100c8bd470",
    PACKAGE + "/ORDINARY-COMMAND.json":
        "3ab5e95827fab238b37c49875573a5ed0626bcaf4b3decfcf9b80cfb27440040",
    CONTROL + "/source-reviews/pdf-r4-app-test-apk-packager-20261204/COUNCIL-CODE-ACCEPT.json":
        "2372930925fd6a844c1bcbe9d252b7d6cfde6339346783bb23b9b24dc3c50370",
}
# Current terminal files are also guarded even when omitted from the manifest pins.
TERMINAL_PINS = (PHASE + "/START.json", PHASE + "/ACTUAL-TERMINAL.json",
                 PHASE + "/RESULT.json", TERMINAL + "/CLOSURE.json",
                 CONTROL + "/pdf-r4-matching68-operator-20261204-01/CLOSURE.json")
HEX = re.compile(r"[0-9a-f]{64}\Z")
DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
SCAN = DIR | os.O_NOATIME
READ = os.O_RDONLY | os.O_NOFOLLOW | os.O_NOATIME | os.O_NONBLOCK
CREATE = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW


class Refusal(Exception):
    """A fixed-scope preflight or retirement refusal."""


def require(condition, reason):
    if not condition:
        raise Refusal(reason)


def encoded(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("ascii")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate manifest key")
        result[key] = value
    return result


def file_stamp(s):
    return (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink,
            s.st_size, s.st_mtime_ns, s.st_ctime_ns, s.st_blocks * 512)


def dir_stamp(s):
    return (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid)


def canonical(path, *, absolute=False, dot=False):
    require(isinstance(path, str) and 0 < len(path) <= 4096 and "\0" not in path,
            "invalid manifest pathname")
    pure = PurePosixPath(path)
    require(pure.is_absolute() == absolute and str(pure) == path
            and ".." not in pure.parts and (path != "." or dot)
            and (not absolute or pure.anchor == "/" and path != "/"),
            "noncanonical manifest pathname")
    return pure


@contextmanager
def opened(path, flags, parent=None, mode=0o600):
    fd = os.open(path, flags, mode, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


@contextmanager
def descend(parent, components):
    with ExitStack() as stack:
        for name in components:
            parent = stack.enter_context(opened(name, DIR, parent))
        yield parent


@contextmanager
def absolute_parent(root, path):
    parts = canonical(path, absolute=True).parts
    with descend(root, parts[1:-1]) as parent:
        yield parent, parts[-1]


def stat_at(parent, name):
    return os.stat(name, dir_fd=parent, follow_symlinks=False)


def absent_at(parent, name):
    try:
        stat_at(parent, name)
    except FileNotFoundError:
        return True
    return False


def under(path, parent):
    return path == parent or path.startswith(parent + "/")


def valid_leaf(relative, stem):
    if stem is None:
        return relative in {"metadata.bin", "metadata/metadata.bin"} or re.fullmatch(
            r"(?:classes|instrumented)/init/_BuildScript_(?:\$[^/]+)?\.class", relative
        ) is not None
    return relative in {"init.receipt", "init.lock"} or re.fullmatch(
        r"init/" + re.escape(stem) + r"(?:\$[^/]+)?\.class", relative
    ) is not None


def integer_row(values, count):
    require(isinstance(values, list) and len(values) == count
            and all(type(value) is int for value in values), "invalid manifest identity")
    return tuple(values)


def validate_groups(groups):
    require(isinstance(groups, list) and len(groups) == len(ROOT_GROUPS), "expected four groups")
    result = {}
    for group in groups:
        path = group["path"]
        relative = path.removeprefix(CACHE + "/") if isinstance(path, str) else None
        require(relative in ROOT_GROUPS and relative not in result, "unexpected cache group")
        nfiles, ndirs, allocation, stem = ROOT_GROUPS[relative]
        files, dirs = {}, {}
        require(len(group["files"]) == nfiles and len(group["directories"]) == ndirs,
                "unexpected compiled group shape")
        for row in group["files"]:
            name = str(canonical(row["relative"]))
            stamp = integer_row(row["identity"], 10)
            mode, uid, links, size, blocks = stamp[2], stamp[3], stamp[5], stamp[6], stamp[9]
            action = "KEEP" if name == "init.lock" else "UNLINK"
            require(name not in files and valid_leaf(name, stem) and row["action"] == action,
                    "file is outside the exact script-cache layout")
            require(stat.S_ISREG(mode) and uid == os.geteuid() and links == 1
                    and 0 <= size <= MANIFEST_LIMIT and blocks >= 0 and blocks % 512 == 0
                    and isinstance(row["sha256"], str) and HEX.fullmatch(row["sha256"]),
                    "unexpected cache leaf identity or digest")
            require(name != "init.receipt" or size == 0, "unexpected init receipt")
            files[name] = (stamp, row["sha256"], action)
        for row in group["directories"]:
            name = str(canonical(row["relative"], dot=True))
            stamp = integer_row(row["identity"], 5)
            require(name not in dirs and stat.S_ISDIR(stamp[2]) and stamp[3] == os.geteuid(),
                    "unexpected selected directory")
            dirs[name] = stamp
        require("." in dirs and all(str(PurePosixPath(name).parent) in dirs for name in files),
                "manifest omits an exact parent directory")
        markers = {"metadata.bin", "metadata/metadata.bin"} if stem is None else {
            "init.lock", "init.receipt"
        }
        require(markers <= files.keys(), "cache validity markers missing")
        require(group["allocatedUnlinkBytes"] == allocation
                and sum(r[0][9] for r in files.values() if r[2] == "UNLINK") == allocation,
                "unexpected allocated retirement charge")
        result[relative] = (dirs, files)
    return result


def path_list(rows):
    require(isinstance(rows, list) and len(rows) <= 20000, "invalid protected path list")
    result = tuple(str(canonical(path, absolute=True)) for path in rows)
    require(len(set(result)) == len(result), "duplicate protected path")
    return result


def validate_manifest(manifest):
    require(manifest["schema"] == 1 and manifest.get("repository", REPO) == REPO
            and manifest["scope"] == SCOPE,
            "incorrect retirement repository or scope")
    require((manifest["logicalPlanRootBytes"], manifest["rootReserveBytes"],
             manifest["custodyBudgetBytes"]) == (ROOT_PLAN, RESERVE, CUSTODY_LIMIT),
            "incorrect Root plan or reserve")
    require(isinstance(manifest["recovery"], dict) and manifest["recovery"],
            "missing source regeneration evidence")
    groups = validate_groups(manifest["groups"])
    protected = manifest["protectedContentPins"]
    require(isinstance(protected, list) and 0 < len(protected) <= 4096,
            "empty or oversized protected content set")
    pins = {}
    for row in protected:
        path = str(canonical(row["path"], absolute=True))
        size, sha = row["bytes"], row["sha256"]
        require(path not in pins and type(size) is int and 0 <= size <= CONTENT_LIMIT
                and isinstance(sha, str) and HEX.fullmatch(sha), "invalid protected content pin")
        pins[path] = (size, sha)
    for path, sha in SOURCE_PINS.items():
        if path in pins:
            require(pins[path][1] == sha, "reviewed source digest differs from manifest")
        else:
            pins[path] = (None, sha)
    stat_paths = path_list(manifest["protectedStatPaths"])
    roots = path_list(manifest["protectedCacheRoots"])
    implicit = path_list(manifest["implicitInitPathsAbsent"])
    require(stat_paths and roots and implicit, "missing protected state or implicit-init witnesses")
    require(all(not any(under(path, group) for group in SELECTED_ROOTS)
                for path in (*pins, *stat_paths, *roots, *implicit, *TERMINAL_PINS)),
            "protected path overlaps an exact retirement group")
    return groups, pins, stat_paths, roots, implicit


def hash_fd(fd, stamp):
    sha = hashlib.sha256()
    remaining = stamp[6]
    while remaining:
        block = os.read(fd, min(remaining, 1024 * 1024))
        require(block, "file shortened while hashing")
        sha.update(block)
        remaining -= len(block)
    require(not os.read(fd, 1) and file_stamp(os.fstat(fd)) == stamp,
            "file changed while hashing")
    return sha.hexdigest()


def checked_file(parent, name, expected=None):
    with opened(name, READ, parent) as fd:
        stamp = file_stamp(os.fstat(fd))
        require(stat.S_ISREG(stamp[2]) and 0 <= stamp[6] <= CONTENT_LIMIT,
                "expected bounded regular file")
        if expected is not None:
            require(stamp == expected, "cache descriptor identity changed")
        sha = hash_fd(fd, stamp)
        require(file_stamp(stat_at(parent, name)) == stamp, "file pathname changed")
        return stamp, sha


def read_manifest(root, expected):
    with absolute_parent(root, MANIFEST) as (parent, name), opened(name, READ, parent) as fd:
        stamp = file_stamp(os.fstat(fd))
        require(stat.S_ISREG(stamp[2]) and stamp[5] == 1 and 0 < stamp[6] <= MANIFEST_LIMIT,
                "invalid sibling manifest file")
        with os.fdopen(os.dup(fd), "rb") as stream:
            data = stream.read(MANIFEST_LIMIT + 1)
        require(len(data) == stamp[6] and file_stamp(os.fstat(fd)) == stamp
                and file_stamp(stat_at(parent, name)) == stamp and digest(data) == expected,
                "sibling manifest digest or identity changed")
    return data


def names(fd, limit=ENTRY_LIMIT):
    with opened(".", SCAN, fd) as scan, os.scandir(scan) as listing:
        result = []
        for entry in listing:
            require(len(result) < limit, "directory inventory bound exceeded")
            result.append(entry.name)
    return sorted(result)


def snapshot_tree(fd, path, excluded, budget, emit, *, depth=0):
    require(depth <= 24 and budget[0] > 0, "cache snapshot bound exceeded")
    budget[0] -= 1
    emit(path, os.fstat(fd))
    for name in names(fd, max(1, budget[0])):
        child = path + "/" + name
        if child in excluded:
            continue
        value = stat_at(fd, name)
        if stat.S_ISDIR(value.st_mode):
            with opened(name, DIR, fd) as child_fd:
                require(dir_stamp(os.fstat(child_fd)) == dir_stamp(value),
                        "cache directory changed while inventorying")
                snapshot_tree(child_fd, child, excluded, budget, emit, depth=depth + 1)
        else:
            require(budget[0] > 0, "cache entry bound exceeded")
            budget[0] -= 1
            emit(child, value)


def group_state(cache_fd, group, evidence, *, after=False):
    directories, files = evidence
    observed_dirs, observed_files = {}, {}
    base = CACHE + "/" + group

    def collect(path, value):
        relative = path[len(base) + 1:] if path != base else "."
        if stat.S_ISDIR(value.st_mode):
            observed_dirs[relative] = dir_stamp(value)
        else:
            observed_files[relative] = file_stamp(value)

    with descend(cache_fd, PurePosixPath(group).parts) as fd:
        snapshot_tree(fd, base, (), [512], collect)
        wanted = {name: row for name, row in files.items() if not after or row[2] == "KEEP"}
        require(observed_dirs == directories and
                observed_files == {name: row[0] for name, row in wanted.items()},
                "selected cache membership or physical identity changed")
        for name, (stamp, sha, _) in wanted.items():
            relative = PurePosixPath(name)
            with descend(fd, relative.parts[:-1]) as parent:
                require(checked_file(parent, relative.name, stamp)[1] == sha,
                        "selected cache leaf digest changed")


def bookends(root, pins, stat_paths, protected_roots, implicit):
    with descend(root, ("workspace", "tools", "gradle-9.8.2", "init.d")) as init_dir:
        for name in names(init_dir):
            if name.endswith((".gradle", ".gradle.kts")):
                mode = stat_at(init_dir, name).st_mode
                require(not (stat.S_ISREG(mode) or stat.S_ISLNK(mode)),
                        "unexpected implicit Gradle distribution init script")
    rows = {}
    content_total = 0
    for path in sorted(set(pins) | set(TERMINAL_PINS) | {REPO + "/.git/HEAD", REPO + "/.git/index"}):
        with absolute_parent(root, path) as (parent, name):
            here = stat_at(parent, name)
            content_total += here.st_size
            require(content_total <= CONTENT_LIMIT, "protected content read budget exceeded")
            stamp, sha = checked_file(parent, name, file_stamp(here))
        if path in pins:
            size, expected = pins[path]
            require((size is None or stamp[6] == size) and sha == expected,
                    "protected content pin changed")
        rows[path] = (stamp, sha)
    for path in stat_paths:
        with absolute_parent(root, path) as (parent, name):
            value = stat_at(parent, name)
            require(stat.S_ISREG(value.st_mode), "protected stat file is not regular")
            if path in rows:
                require(rows[path][0] == file_stamp(value), "protected file changed within bookend")
            else:
                rows[path] = (file_stamp(value), None)
    for path in implicit:
        try:
            with absolute_parent(root, path) as (parent, name):
                require(absent_at(parent, name), "unexpected implicit Gradle init input")
        except FileNotFoundError:
            continue

    snapshot = hashlib.sha256()
    budget = [ENTRY_LIMIT]

    def record(path, value):
        snapshot.update(encoded((path, file_stamp(value))) + b"\n")

    for path in sorted(set(NEIGHBOR_ROOTS) | set(protected_roots)):
        with absolute_parent(root, path) as (parent, name), opened(name, DIR, parent) as fd:
            snapshot_tree(fd, path, SELECTED_ROOTS, budget, record)
    return {"content_and_stat": digest(encoded(rows)), "cache_neighbors": snapshot.hexdigest(),
            "cache_entries": ENTRY_LIMIT - budget[0]}


def lock_current(shm_fd, lock_fd):
    attached = os.fstat(lock_fd)
    visible = stat_at(shm_fd, LOCK)
    require(stat.S_ISREG(attached.st_mode) and attached.st_nlink == 1
            and (attached.st_dev, attached.st_ino) == LOCK_ID
            and file_stamp(visible) == file_stamp(attached), "shared EXNB generation changed")


def anchors_current(root, paths):
    for path, fd in paths:
        with absolute_parent(root, path) as (parent, name):
            require(dir_stamp(stat_at(parent, name)) == dir_stamp(os.fstat(fd)),
                    "a retained directory anchor changed")


def proven_defunct(proc):
    """Exempt the own-JVM name check only after an anchored two-read kernel proof."""
    def kernel_stamp(parent):
        with opened("stat", os.O_RDONLY | os.O_NOFOLLOW, parent) as fd:
            with os.fdopen(os.dup(fd), "rb") as stream:
                raw = stream.read(16385)
        prefix = proc.name.encode("ascii") + b" ("
        closing = raw.rfind(b") ")
        if len(raw) > 16384 or not raw.startswith(prefix) or closing < len(prefix):
            return None
        fields = raw[closing + 2:].split()
        if (len(fields) < 20 or len(fields[0]) != 1 or not fields[19].isdigit()
                or int(fields[19]) <= 0):
            return None
        # /proc/PID/stat field 3 is state and field 22 is starttime.
        return int(proc.name), int(fields[19]), fields[0]

    try:
        with opened(proc.path, DIR) as process:
            stamp = dir_stamp(os.fstat(process))
            if stamp[3] != os.geteuid():
                return False
            first = kernel_stamp(process)
            if first is None or first[2] != b"Z":
                return False
            second = kernel_stamp(process)
            return (first == second
                    and dir_stamp(os.fstat(process)) == stamp
                    and dir_stamp(os.stat(proc.path, follow_symlinks=False)) == stamp)
    except OSError:
        return False


def visible_readers():
    scope = [os.fsencode(path) for path in sorted(SELECTED_ROOTS)]
    unreadable = 0
    map_limit = 8 * 1024 * 1024
    remaining_maps = 128 * 1024 * 1024

    def selected(target):
        target = target.removesuffix(b" (deleted)")
        return any(target == path or target.startswith(path + b"/") for path in scope)

    with os.scandir("/proc") as procs:
        for count, proc in enumerate(procs, 1):
            require(count <= 16384, "process visibility bound exceeded")
            if not proc.name.isdecimal() or int(proc.name) == os.getpid():
                continue
            try:
                owner = proc.stat(follow_symlinks=False).st_uid
                if owner == os.geteuid() and not proven_defunct(proc):
                    with open(proc.path + "/comm", "rb") as stream:
                        comm = stream.read(64).strip()
                    require(comm not in {b"java", b"javac", b"javaw"}, "active own JVM observed")
                    try:
                        executable = os.readlink(proc.path + "/exe").removesuffix(" (deleted)")
                    except OSError:
                        executable = ""
                    require(os.path.basename(executable) not in {"java", "javac", "javaw"},
                            "active own JVM observed")
                try:
                    cwd = os.readlink(proc.path + "/cwd")
                    require(not selected(os.fsencode(cwd)), "selected cache process cwd observed")
                except OSError:
                    pass
                with os.scandir(proc.path + "/fd") as descriptors:
                    for count_fd, entry in enumerate(descriptors, 1):
                        require(count_fd <= 16384, "descriptor visibility bound exceeded")
                        try:
                            target = os.fsencode(os.readlink(entry.path))
                        except FileNotFoundError:
                            continue
                        require(not selected(target), "selected cache reader fd observed")
                with open(proc.path + "/maps", "rb") as stream:
                    maps = stream.read(min(map_limit, remaining_maps) + 1)
                require(len(maps) <= min(map_limit, remaining_maps),
                        "mapping visibility bound exceeded")
                remaining_maps -= len(maps)
                for line in maps.splitlines():
                    fields = line.split(None, 5)
                    require(len(fields) < 6 or not selected(fields[5]),
                            "selected cache reader mapping observed")
            except FileNotFoundError:
                continue
            except (PermissionError, ProcessLookupError):
                unreadable += 1
    return unreadable


def free_root(fd):
    fs = os.fstatvfs(fd)
    require(fs.f_frsize > 0, "invalid Root fragment size")
    return fs.f_bavail * fs.f_frsize, fs.f_frsize, fs.f_favail


class Ledger:
    def __init__(self, fd):
        self.fd = fd
        self.used = 0

    def append(self, record):
        data = memoryview(encoded(record) + b"\n")
        require(self.used + len(data) <= LEDGER_SIZE, "compact custody ledger overflow")
        self.used += len(data)
        while data:
            wrote = os.write(self.fd, data)
            require(wrote > 0, "short custody write")
            data = data[wrote:]
        os.fsync(self.fd)


def custody_allocated(qualification, custody, ledger, original_parent):
    parent_growth = max(0, os.fstat(qualification).st_blocks * 512 - original_parent)
    own = (os.fstat(custody).st_blocks + os.fstat(ledger).st_blocks) * 512
    return own + parent_growth


def unlink_proved(cache, group, name, dirs, row, retired, counters):
    split = PurePosixPath(name)
    with descend(cache, PurePosixPath(group).parts) as group_fd:
        require(dir_stamp(os.fstat(group_fd)) == dirs["."], "selected group identity changed")
        with ExitStack() as stack:
            parent = group_fd
            for depth, part in enumerate(split.parts[:-1], 1):
                parent = stack.enter_context(opened(part, DIR, parent))
                key = "/".join(split.parts[:depth])
                require(dir_stamp(os.fstat(parent)) == dirs[key], "selected parent identity changed")
            stamp, sha, _ = row
            with opened(split.name, READ, parent) as fd:
                require(file_stamp(os.fstat(fd)) == stamp and hash_fd(fd, stamp) == sha
                        and file_stamp(stat_at(parent, split.name)) == stamp,
                        "immediate loose cache leaf proof failed")
                os.unlink(split.name, dir_fd=parent)
                retired.append((group, name))
                counters["allocatedUnlinkedBytes"] += stamp[9]
            os.fsync(parent)
            counters["syncedUnlinks"] += 1


def finish_retirement(root, repo, cache, shm, lock, qualification, custody, ledger, groups,
                      guards, initial, original_parent, outcome, retired):
    require(guards(), "protected state changed before retirement")
    before = free_root(repo)[0]
    outcome["rootBeforeUnlinks"] = before
    observed = initial - before
    own = custody_allocated(qualification, custody, ledger.fd, original_parent)
    require(own <= observed <= CUSTODY_LIMIT and before >= RESERVE,
            "observed custody charge conflicts with the allocated cap or reserve")
    outcome["custodyAllocatedBytes"] = own
    outcome["rootCustodyChargeBeforeUnlinks"] = observed
    rows = [(g, n) for g, (_, files) in groups.items()
            for n, row in files.items() if row[2] == "UNLINK"]
    # Invalidate both remapped receipts before any generated class disappears.
    rows.sort(key=lambda row: (0 if row[1] == "init.receipt" else
                               1 if row[1] == "metadata.bin" else 2, *row))
    require(len(rows) == 399 and [name for _, name in rows[:4]] ==
            ["init.receipt", "init.receipt", "metadata.bin", "metadata.bin"],
            "incorrect retirement count or validity marker ordering")
    outcome["unreadableProcessViews"] = visible_readers()
    anchors = ((REPO, repo), (CACHE, cache), (QUALIFICATION, qualification),
               (QUALIFICATION + "/" + CUSTODY, custody), ("/dev/shm", shm))
    for ordinal, (group, name) in enumerate(rows):
        if ordinal % 32 == 0:
            anchors_current(root, anchors)
            if ordinal:
                outcome["unreadableProcessViews"] = max(outcome["unreadableProcessViews"],
                                                         visible_readers())
        lock_current(shm, lock)
        available, fragment, inodes = free_root(repo)
        floor = max(RESERVE, initial - CUSTODY_LIMIT)
        require(available >= floor + fragment and inodes >= 8,
                "Root custody or retirement headroom exhausted")
        dirs, files = groups[group]
        unlink_proved(cache, group, name, dirs, files[name], retired, outcome)
        available = free_root(repo)[0]
        require(available >= floor, "observed Root reserve or total charge crossed")
    for group, evidence in groups.items():
        group_state(cache, group, evidence, after=True)
    require(guards(), "protected state changed")
    anchors_current(root, anchors)
    lock_current(shm, lock)
    require(len(retired) == outcome["syncedUnlinks"] == 399
            and outcome["allocatedUnlinkedBytes"] == 2490368, "retirement totals differ")
    after = free_root(repo)[0]
    outcome.update(status="VERIFIED_UNLINKS_AWAITING_CLOSURE",
                   rootAfterUnlinks=after, observedRootNetBeforeClosure=after - initial,
                   rootPlanObservedBeforeClosure=after >= ROOT_PLAN)


def apply(expected, outcome, retired):
    with ExitStack() as stack:
        root = stack.enter_context(opened("/", DIR))
        shm = stack.enter_context(descend(root, ("dev", "shm")))
        lock = stack.enter_context(opened(LOCK, READ, shm))
        lock_current(shm, lock)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refusal("shared EXNB already held") from None
        lock_current(shm, lock)
        repo = stack.enter_context(descend(root, ("workspace", "alldoc")))
        cache = stack.enter_context(descend(repo, (".work", "gradle-home", "caches")))
        qualification = stack.enter_context(descend(repo, (".work", "qualification")))
        require(os.fstat(repo).st_dev == os.fstat(cache).st_dev == os.fstat(qualification).st_dev
                and os.fstat(shm).st_dev != os.fstat(repo).st_dev, "unexpected Root and SHM layout")
        require(absent_at(qualification, CUSTODY), "existing custody requires reconciliation")
        raw = read_manifest(root, expected)
        manifest = json.loads(raw, object_pairs_hook=unique_object)
        groups, pins, stat_paths, roots, implicit = validate_manifest(manifest)
        outcome["unreadableProcessViews"] = visible_readers()
        for group, evidence in groups.items():
            group_state(cache, group, evidence)
        baseline = bookends(root, pins, stat_paths, roots, implicit)

        def guards():
            return (read_manifest(root, expected) == raw
                    and bookends(root, pins, stat_paths, roots, implicit) == baseline)

        outcome["unreadableProcessViews"] = max(outcome["unreadableProcessViews"], visible_readers())
        lock_current(shm, lock)
        anchors_current(root, ((REPO, repo), (CACHE, cache), (QUALIFICATION, qualification),
                                ("/dev/shm", shm)))
        initial, _, inodes = free_root(repo)
        require(initial >= RESERVE + CUSTODY_LIMIT and inodes >= 8, "Root custody cannot fit")
        require(initial < ROOT_PLAN, "the Root byte plan already fits")
        original_parent = os.fstat(qualification).st_blocks * 512
        outcome["rootBeforeCustody"] = initial
        os.mkdir(CUSTODY, mode=0o700, dir_fd=qualification)
        os.fsync(qualification)
        custody = stack.enter_context(opened(CUSTODY, DIR, qualification))
        ledger_fd = stack.enter_context(opened("LEDGER.jsonl", CREATE, custody))
        os.posix_fallocate(ledger_fd, 0, LEDGER_SIZE)
        ledger = Ledger(ledger_fd)
        ledger.append({
            "event": "prepared", "scope": SCOPE, "manifest": MANIFEST,
            "manifestSha256": expected, "recoveryField": "recovery",
            "recoverySha256": digest(encoded(manifest["recovery"])), "sources": SOURCE_PINS,
            "plannedUnlinks": 399, "plannedAllocatedBytes": 2490368,
            "oldRoutesRetained": True, "guards": baseline, "rootBeforeCustody": initial,
            "rootReserveBytes": RESERVE, "custodyBudgetBytes": CUSTODY_LIMIT,
        })
        os.fsync(custody)
        try:
            finish_retirement(root, repo, cache, shm, lock, qualification, custody, ledger,
                              groups, guards, initial, original_parent, outcome, retired)
            ledger.append({"event": "closure-sample", "unlinked": len(retired), **outcome})
            after = free_root(repo)[0]
            require(custody_allocated(qualification, custody, ledger_fd, original_parent)
                    <= CUSTODY_LIMIT and after >= max(RESERVE, initial - CUSTODY_LIMIT),
                    "final Root charge exceeded")
            outcome.update(status="EXACT_CURRENT69_GROOVY_RETIREMENT_CLOSED",
                           rootBeforeClosureRecord=after)
            ledger.append({"event": "closed", "unlinked": len(retired), **outcome})
            after = free_root(repo)[0]
            outcome.update(rootAfterCustody=after, observedRootNetAfterCustody=after - initial,
                           rootPlanObserved=after >= ROOT_PLAN)
            require(custody_allocated(qualification, custody, ledger_fd, original_parent)
                    <= CUSTODY_LIMIT and after >= max(RESERVE, initial - CUSTODY_LIMIT),
                    "post-closure Root charge exceeded")
        except (OSError, Refusal, KeyboardInterrupt):
            outcome["status"] = "INTERRUPTED_RECONCILE_CUSTODY"
            try:
                ledger.append({"event": "interrupted", "unlinked": len(retired), **outcome})
            except (OSError, Refusal):
                pass
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true", required=True)
    parser.add_argument("--manifest-sha256", required=True)
    args = parser.parse_args()
    if args.manifest_sha256 != MANIFEST_SHA256:
        parser.error("the exact frozen manifest SHA-256 is required")
    outcome = {"status": "PREFLIGHT_REFUSED", "manifestSha256": args.manifest_sha256,
               "custody": QUALIFICATION + "/" + CUSTODY, "syncedUnlinks": 0,
               "allocatedUnlinkedBytes": 0, "rootPlanBytes": ROOT_PLAN}
    retired = []
    try:
        require(os.path.abspath(__file__) == PROPOSAL + "/operate.py", "unexpected operator location")
        apply(args.manifest_sha256, outcome, retired)
    except (OSError, Refusal, ValueError, KeyError, TypeError, KeyboardInterrupt) as error:
        reason = str(error) if isinstance(error, Refusal) else type(error).__name__
        outcome.update(status="STOPPED_RECONCILE_IF_CUSTODY_EXISTS", reason=reason,
                       errno=getattr(error, "errno", None), unlinked=len(retired))
        print(encoded(outcome).decode("ascii"), flush=True)
        return 1
    outcome["unlinked"] = len(retired)
    print(encoded(outcome).decode("ascii"), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
