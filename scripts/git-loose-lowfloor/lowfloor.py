"""Stage, prove and retire up to four low-floor AllDoc loose-object batches.

Turing runs this during Main's publication pause. This entry point acquires
the existing shared AllDoc build/retirement lock and then the pack directory
lock. Run it directly, outside wrappers already holding either lock.

The new Root custody directory is one-shot. Each preallocated batch ledger
contains complete JSON lines followed by NUL padding or a torn final line.
Before a durable retirement-starting event, the loose copies remain. After
that event the published kept Root pair provides custody for all listed
OIDs. Turing reconciles the exact manifest and files before any recovery.
"""

from contextlib import ExitStack, contextmanager
from dataclasses import dataclass
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import shutil
import stat
import subprocess
import tempfile

from packproof import ProofError, decode_loose, verify_pair


REPO = Path("/workspace/alldoc")
ADMIN = REPO / ".git"
OBJECTS = ADMIN / "objects"
PACKDIR = OBJECTS / "pack"
CUSTODY = ".alldoc-lowfloor-20261204-v1"
SHM = Path("/dev/shm")
RESOURCE_LOCK = SHM / "alldoc-prod-combined-debug-build.lock"
RESOURCE_LOCK_IDENTITY = (26, 952175)
BATCH_COUNT = 4
OBJECTS_PER_BATCH = 254
INPUT_MAX = 64 * 1024
PAYLOAD_MAX = 64 * 1024
PACK_MAX = 32 * 1024
INDEX_MAX = 1072 + 28 * OBJECTS_PER_BATCH
LEDGER_MAX = 64 * 1024
ROOT_RESERVE = 64 * 1024
STAGING_ALLOWANCE = 32 * 1024
RETIREMENT_ALLOWANCE = 32 * 1024
KEEPER_ALLOWANCE = 32 * 1024
INODE_RESERVE = 8
STAGING_INODES = 8
SCAN_MAX = 16384
PROTECTED_READ_MAX = 16 * 1024 * 1024
KEEP = b"AllDoc low-floor loose-object retirement custody\n"
DIR_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
READ_FLAGS = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
CREATE_FLAGS = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
FAN = re.compile(r"[0-9a-f]{2}\Z")
TAIL = re.compile(r"[0-9a-f]{38}\Z")
PACK_TEMP = re.compile(r"\.tmp-[0-9]+-pack.*\Z")
# Pre-existing garbage recorded before the proposal. Only these identities are exempt.
STALE_PACK_TEMPS = {
    "tmp_idx_6lu4ip": (27, 338387, 33024, 1, 1240, 1795674945028876459, 1795674945028876459),
    "tmp_rev_zX621Z": (27, 338392, 33024, 1, 76, 1795674945028876459, 1795674945028876459),
}
ADMIN_NAMES = (
    "HEAD", "index", "config", "config.worktree", "packed-refs", "shallow",
    "FETCH_HEAD", "ORIG_HEAD", "MERGE_HEAD", "AUTO_MERGE", "CHERRY_PICK_HEAD",
    "REBASE_HEAD", "REVERT_HEAD", "commondir", "gitdir", "refs", "logs", "worktrees",
)


class Refusal(Exception):
    """An operational refusal with a fixed, printable reason."""


def identity(st):
    return (st.st_dev, st.st_ino, st.st_mode, st.st_nlink, st.st_size,
            st.st_mtime_ns, st.st_ctime_ns)


def directory_identity(st):
    return (st.st_dev, st.st_ino, st.st_mode)


def digest(data):
    return hashlib.sha256(data).hexdigest()


@dataclass(frozen=True)
class Source:
    oid: str
    fan_identity: tuple
    mount: int
    file_identity: tuple
    allocated: int

    @property
    def fan(self):
        return self.oid[:2]

    @property
    def name(self):
        return self.oid[2:]


@contextmanager
def opened(name, flags, *, parent=None, mode=0o600):
    fd = os.open(name, flags, mode, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


def list_bounded(directory):
    with opened(".", DIR_FLAGS, parent=directory) as scan_fd, os.scandir(scan_fd) as iterator:
        names = []
        for entry in iterator:
            if len(names) == SCAN_MAX:
                raise Refusal("directory scan exceeded its entry limit")
            names.append(entry.name)
        return sorted(names)


def lstat_at(parent, name):
    return os.stat(name, dir_fd=parent, follow_symlinks=False)


def exists_at(parent, name):
    try:
        lstat_at(parent, name)
    except FileNotFoundError:
        return False
    return True


def read_fd(fd, limit):
    if not stat.S_ISREG(os.fstat(fd).st_mode):
        raise Refusal("expected a regular file")
    with os.fdopen(os.dup(fd), "rb") as stream:
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise Refusal("file exceeded its read limit")
    return data


def mount_id(fd):
    # st_dev alone can vary for files within an overlay mount.
    with opened(f"/proc/self/fdinfo/{fd}", READ_FLAGS) as info:
        data = read_fd(info, 4096)
    fields = re.findall(rb"^mnt_id:[ \t]+([0-9]+)$", data, re.MULTILINE)
    if len(fields) != 1:
        raise Refusal("Linux mount identity unavailable")
    return int(fields[0])


def write_all(fd, data):
    remaining = memoryview(data)
    while remaining:
        written = os.write(fd, remaining)
        if written <= 0:
            raise Refusal("short Root write")
        remaining = remaining[written:]


def sync_file(parent, name, data):
    with opened(name, CREATE_FLAGS, parent=parent) as fd:
        write_all(fd, data)
        os.fsync(fd)


def usages(fd):
    fs = os.fstatvfs(fd)
    if fs.f_frsize <= 0:
        raise Refusal("invalid filesystem fragment size")
    return fs.f_bavail * fs.f_frsize, fs.f_frsize, fs.f_favail


def rounded_size(size, fragment):
    return ((size + fragment - 1) // fragment) * fragment


def pack_bound(expected):
    total = 32
    for _, payload in expected.values():
        size = len(payload)
        header = 1 + (max(0, size.bit_length() - 4) + 6) // 7
        total += header + size + (size >> 12) + (size >> 14) + (size >> 25) + 13
    return total


def keeper_budget(sizes, fragment):
    if not sizes:
        return None
    return sum(rounded_size(size, fragment) for size in sizes) + KEEPER_ALLOWANCE + ROOT_RESERVE


def keeper_status(space, sizes):
    available, fragment, inodes = space
    target = keeper_budget(sizes, fragment)
    if target is not None and available >= target and inodes >= len(sizes) + INODE_RESERVE:
        return {"result": "keeper-budget-fits", "keeper_budget": target,
                "root_available": available}
    return None


def retirement_inodes(remaining_objects):
    # Budget a whiteout and a fanout copy-up per possible removal.
    return 2 * remaining_objects + INODE_RESERVE


def check_space(space, pack_size, index_size, count):
    available, fragment, inodes = space
    files = sum(rounded_size(size, fragment) for size in
                (pack_size, index_size, len(KEEP), LEDGER_MAX))
    charged = files + STAGING_ALLOWANCE + RETIREMENT_ALLOWANCE + ROOT_RESERVE
    if available < charged or inodes < STAGING_INODES + retirement_inodes(count):
        raise Refusal("charged Root byte or inode budget does not fit")
    return available, files, charged


def check_no_lock(name):
    if name.endswith(".lock") or name in {"gc.pid", "maintenance.pid"}:
        raise Refusal("Git lock or maintenance marker observed")


def check_fanout_activity(objects, object_names):
    visited = 0
    for name in object_names:
        check_no_lock(name)
        if name.startswith(("tmp_obj_", "tmp_objdir-")):
            raise Refusal("Git loose-object temporary file observed")
        if not FAN.fullmatch(name):
            continue
        with opened(name, DIR_FLAGS, parent=objects) as directory:
            for entry in list_bounded(directory):
                visited += 1
                if visited > SCAN_MAX:
                    raise Refusal("loose activity inventory exceeded its limit")
                check_no_lock(entry)
                if entry.startswith("tmp_obj_"):
                    raise Refusal("Git loose-object temporary file observed")


def protected_snapshot(admin, objects, pack, exclude=()):
    """Compare bounded filesystem metadata for the common Git administration."""
    rows = []
    remaining = PROTECTED_READ_MAX

    def visit(parent, name, relative, depth):
        nonlocal remaining
        check_no_lock(name)
        st = lstat_at(parent, name)
        if len(rows) == SCAN_MAX or depth > 16:
            raise Refusal("protected metadata scan exceeded its limit")
        if not (stat.S_ISDIR(st.st_mode) or stat.S_ISREG(st.st_mode)):
            raise Refusal("unsupported protected metadata entry")
        parts = relative.split("/")
        logical = parts[2:] if parts[0] == "worktrees" else parts
        stamp = identity(st)
        content = None
        if stat.S_ISREG(st.st_mode) and logical and (
            logical[0] in {"HEAD", "index", "packed-refs", "refs", "shallow"}
            or logical[0].startswith("sharedindex.")
        ):
            if st.st_size > remaining:
                raise Refusal("protected file read budget exceeded")
            with opened(name, READ_FLAGS, parent=parent) as file:
                if identity(os.fstat(file)) != stamp:
                    raise Refusal("protected file identity changed")
                data = read_fd(file, st.st_size)
                if len(data) != st.st_size or identity(os.fstat(file)) != stamp:
                    raise Refusal("protected file changed while hashing")
                content = digest(data)
            remaining -= st.st_size
        rows.append((relative, stamp, content))
        if stat.S_ISDIR(st.st_mode):
            with opened(name, DIR_FLAGS, parent=parent) as child:
                if directory_identity(os.fstat(child)) != directory_identity(st):
                    raise Refusal("protected directory identity changed")
                for entry in list_bounded(child):
                    visit(child, entry, f"{relative}/{entry}", depth + 1)

    for name in list_bounded(admin):
        check_no_lock(name)
        if name in ADMIN_NAMES or name.startswith("sharedindex."):
            visit(admin, name, name, 0)
    check_fanout_activity(objects, list_bounded(objects))
    if exists_at(objects, "info"):
        with opened("info", DIR_FLAGS, parent=objects) as info:
            rows.append(("objects/info", directory_identity(os.fstat(info))))
            for name in list_bounded(info):
                if name in {"alternates", "http-alternates"}:
                    raise Refusal("alternate object database is unsupported")
                visit(info, name, f"objects/info/{name}", 0)
    for name in list_bounded(pack):
        if name in exclude:
            continue
        if name.endswith(".promisor"):
            raise Refusal("promisor packs are unsupported")
        # Preserve existing entries, including unknown temporary files.
        stamp = identity(lstat_at(pack, name))
        if name.startswith("tmp_") or PACK_TEMP.fullmatch(name):
            if STALE_PACK_TEMPS.get(name) != stamp:
                raise Refusal("Git pack temporary file observed")
        rows.append((f"objects/pack/{name}", stamp))
        check_no_lock(name)
    if any(exists_at(admin, name) for name in ("commondir", "gitdir")):
        raise Refusal("expected the common AllDoc administration directory")
    return digest(json.dumps(rows, separators=(",", ":")).encode("ascii"))


def check_layout(fds):
    for path, fd in zip((REPO, ADMIN, OBJECTS, PACKDIR), fds, strict=True):
        path_stat = path.stat(follow_symlinks=False)
        if directory_identity(path_stat) != directory_identity(os.fstat(fd)):
            raise Refusal("Git directory identity changed")
    with opened("/", DIR_FLAGS) as root:
        root_mount = mount_id(root)
    if any(mount_id(fd) != root_mount for fd in fds):
        raise Refusal("Git object store is on an unexpected filesystem")
    return root_mount


def check_bookend(fds, baseline, exclude=()):
    check_layout(fds)
    if protected_snapshot(*fds[1:], exclude) != baseline:
        raise Refusal("protected Git metadata changed")


def select_sources(objects, root_mount, fragment, prior_oids):
    candidates = []
    visited = 0
    for fan in list_bounded(objects):
        if not FAN.fullmatch(fan):
            continue
        with opened(fan, DIR_FLAGS, parent=objects) as directory:
            if mount_id(directory) != root_mount:
                raise Refusal("loose object directory is on an unexpected mount")
            fan_identity = directory_identity(os.fstat(directory))
            for name in list_bounded(directory):
                visited += 1
                if visited > SCAN_MAX:
                    raise Refusal("loose object inventory exceeded its limit")
                check_no_lock(name)
                if name.startswith("tmp_obj_"):
                    raise Refusal("Git loose-object temporary file observed")
                if not TAIL.fullmatch(name):
                    continue
                st = lstat_at(directory, name)
                oid = fan + name
                if (oid in prior_oids or not stat.S_ISREG(st.st_mode) or st.st_nlink != 1
                        or st.st_blocks * 512 != fragment):
                    continue
                if 0 < st.st_size <= fragment:
                    candidates.append(Source(oid, fan_identity, root_mount, identity(st),
                                             st.st_blocks * 512))
    total = 0
    selected = []
    for source in sorted(candidates, key=lambda item: (item.file_identity[4], item.oid)):
        size = source.file_identity[4]
        if len(selected) == OBJECTS_PER_BATCH or total + size > INPUT_MAX:
            break
        total += size
        selected.append(source)
    if len(selected) != OBJECTS_PER_BATCH:
        raise Refusal("fewer than 254 eligible disjoint loose objects fit")
    return selected, total


@contextmanager
def source_directory(objects, source):
    with opened(source.fan, DIR_FLAGS, parent=objects) as parent:
        if directory_identity(os.fstat(parent)) != source.fan_identity:
            raise Refusal("loose object directory identity changed")
        if mount_id(parent) != source.mount:
            raise Refusal("loose object directory mount changed")
        yield parent


def check_source(parent, source):
    if identity(lstat_at(parent, source.name)) != source.file_identity:
        raise Refusal("loose object identity changed")


def check_source_fd(fd, source):
    if identity(os.fstat(fd)) != source.file_identity or mount_id(fd) != source.mount:
        raise Refusal("loose file descriptor identity or mount changed")


def read_source(objects, source):
    with source_directory(objects, source) as parent:
        check_source(parent, source)
        with opened(source.name, READ_FLAGS, parent=parent) as fd:
            check_source_fd(fd, source)
            data = read_fd(fd, source.file_identity[4])
            if len(data) != source.file_identity[4]:
                raise Refusal("loose file changed during reading")
            check_source_fd(fd, source)
        check_source(parent, source)
    return data


def load_selected(objects, sources):
    expected = {}
    remaining = PAYLOAD_MAX
    for source in sources:
        kind, payload = decode_loose(source.oid, read_source(objects, source), remaining)
        remaining -= len(payload)
        expected[source.oid] = (kind, payload)
    return expected


class Git:
    def __init__(self, scratch):
        executable = shutil.which("git")
        if executable is None:
            raise Refusal("Git executable unavailable")
        self.command = (str(Path(executable).resolve()), "-C", str(REPO))
        self.environment = {
            "PATH": os.defpath,
            "LC_ALL": "C",
            "TMPDIR": str(scratch),
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_OPTIONAL_LOCKS": "0",
            "GIT_NO_REPLACE_OBJECTS": "1",
            "GIT_NO_LAZY_FETCH": "1",
            "GIT_TERMINAL_PROMPT": "0",
            "GIT_ALLOW_PROTOCOL": "",
        }

    def run(self, args, *, data=b"", capture=False, output=None, file_limit=None,
            object_view=None):
        # The apply process is single-threaded. This limit affects only the child.
        def limit_writes():
            resource.setrlimit(resource.RLIMIT_FSIZE, (file_limit, file_limit))

        stdout = subprocess.PIPE if capture else subprocess.DEVNULL
        if output is not None:
            stdout = output
        env = self.environment
        if object_view is not None:
            env = env | {"GIT_OBJECT_DIRECTORY": str(object_view)}
        result = subprocess.run(
            [*self.command, *args], input=data, stdout=stdout, stderr=subprocess.DEVNULL,
            env=env, preexec_fn=limit_writes if file_limit is not None else None,
            check=False,
        )
        if result.returncode:
            raise Refusal(f"Git {args[0]} refused or failed ({result.returncode})")
        return result.stdout

    def check_layout(self):
        fields = self.run(
            ("rev-parse", "--path-format=absolute", "--show-toplevel", "--absolute-git-dir",
             "--git-common-dir", "--show-object-format", "--show-ref-format"), capture=True,
        ).splitlines()
        expected = [os.fsencode(REPO), os.fsencode(ADMIN), os.fsencode(ADMIN), b"sha1", b"files"]
        if fields != expected:
            raise Refusal("expected the AllDoc SHA-1 files-backend repository")

    def head(self):
        value = self.run(("rev-parse", "--verify", "HEAD"), capture=True).strip()
        if re.fullmatch(rb"[0-9a-f]{40}", value) is None:
            raise Refusal("live HEAD did not resolve to one SHA-1 object")
        return value

    def check_resolves(self, objects, *, object_view=None, expect_missing=False):
        oid_input = oid_lines(objects)
        if expect_missing:
            expected = "".join(f"{oid} missing\n" for oid in objects).encode("ascii")
        else:
            expected = "".join(
                f"{oid} {kind} {len(payload)}\n" for oid, (kind, payload) in objects.items()
            ).encode("ascii")
        output = self.run(
            ("cat-file", "--batch-check"), data=oid_input, capture=True,
            object_view=object_view,
        )
        if output != expected:
            if expect_missing:
                raise Refusal("a selected loose object already resolves from the existing packs")
            raise Refusal("fresh Git object resolution did not match the selected set")


def oid_lines(objects):
    return "".join(f"{oid}\n" for oid in objects).encode("ascii")


def read_path(path, limit):
    with opened(path, READ_FLAGS) as fd:
        return read_fd(fd, limit)


def prepare_pair(git, scratch, expected, pack_limit):
    stage_pack = scratch / "candidate.pack"
    stage_index = scratch / "candidate.idx"
    with stage_pack.open("xb") as stream:
        git.run(
            ("pack-objects", "--stdout", "--window=0", "--depth=0", "--threads=1",
             "--no-reuse-delta", "--no-reuse-object", "--no-use-bitmap-index",
             "--no-delta-islands", "--no-include-tag", "--compression=6"),
            data=oid_lines(expected), output=stream, file_limit=pack_limit,
        )
    git.run(
        ("index-pack", "--strict", "--index-version=2", "--no-rev-index",
         "-o", str(stage_index), str(stage_pack)),
        file_limit=INDEX_MAX,
    )
    pack = read_path(stage_pack, pack_limit)
    index = read_path(stage_index, INDEX_MAX)
    pack_id, objects = verify_pair(pack, index, PAYLOAD_MAX)
    if objects != expected:
        raise Refusal("staged pack does not contain the exact selected payloads")
    return pack_id, pack, index


class Ledger:
    def __init__(self, fd):
        self.fd = fd
        self.size = 0

    def append(self, record):
        data = json.dumps(record, separators=(",", ":")).encode("ascii") + b"\n"
        if self.size + len(data) > LEDGER_MAX:
            raise Refusal("custody ledger exceeded its limit")
        write_all(self.fd, data)
        self.size += len(data)
        os.fsync(self.fd)


def read_published(pack_fd, names, identities, pack_id, pack, index, expected):
    root_mount = mount_id(pack_fd)
    files = {}
    for key, limit in (("pack", PACK_MAX), ("index", INDEX_MAX), ("keep", len(KEEP))):
        stamp = identities[key]
        with opened(names[key], READ_FLAGS, parent=pack_fd) as fd:
            if identity(os.fstat(fd)) != stamp or mount_id(fd) != root_mount:
                raise Refusal("Root replacement descriptor identity or mount changed")
            os.fsync(fd)
            files[key] = read_fd(fd, limit)
            if identity(os.fstat(fd)) != stamp or mount_id(fd) != root_mount:
                raise Refusal("Root replacement changed during reading")
    os.fsync(pack_fd)
    root_pack, root_index, root_keep = files["pack"], files["index"], files["keep"]
    root_id, root_objects = verify_pair(root_pack, root_index, PAYLOAD_MAX)
    if (root_id != pack_id or root_pack != pack or root_index != index
            or root_keep != KEEP or root_objects != expected):
        raise Refusal("Root pack, index or keep proof did not match")


def published_identities(pack_fd, names):
    return {key: identity(lstat_at(pack_fd, name)) for key, name in names.items()}


def check_published(pack_fd, names, identities):
    if published_identities(pack_fd, names) != identities:
        raise Refusal("verified Root pack, index or keep identity changed")


def publish(pack_fd, custody, names, stages, pack, index):
    for key, data in (("keep", KEEP), ("pack", pack), ("index", index)):
        sync_file(custody, stages[key], data)
    os.fsync(custody)
    for key in ("keep", "pack"):
        os.link(stages[key], names[key], src_dir_fd=custody, dst_dir_fd=pack_fd,
                follow_symlinks=False)
    os.fsync(pack_fd)
    os.link(stages["index"], names["index"], src_dir_fd=custody, dst_dir_fd=pack_fd,
            follow_symlinks=False)
    os.fsync(pack_fd)


def remove_stage_links(custody, pack_fd, names, stages):
    for key, name in names.items():
        left = lstat_at(custody, stages[key])
        right = lstat_at(pack_fd, name)
        if (left.st_dev, left.st_ino, left.st_nlink) != (right.st_dev, right.st_ino, 2):
            raise Refusal("published link identity changed")
        os.unlink(stages[key], dir_fd=custody)
    os.fsync(custody)


def pack_only_view(scratch):
    # Same Root pack directory and MIDX, with no loose objects to satisfy the query.
    view = scratch / "pack-only-objects"
    view.mkdir(mode=0o700)
    (view / "pack").symlink_to(PACKDIR, target_is_directory=True)
    return view



class Run:
    def __init__(self, fds, resource_fd, git):
        self.fds = fds
        self.resource_fd = resource_fd
        self.git = git
        self.root_mount = check_layout(fds)
        self.baseline = protected_snapshot(*fds[1:])
        self.head = git.head()
        self.custody_identity = None
        self.published = {}
        self.retired = set()

    @property
    def pack_fd(self):
        return self.fds[-1]

    @property
    def objects_fd(self):
        return self.fds[-2]

    def check(self):
        if identity(RESOURCE_LOCK.stat(follow_symlinks=False)) != identity(
            os.fstat(self.resource_fd)
        ):
            raise Refusal("shared AllDoc resource lock identity changed")
        exclude = tuple(self.published)
        if self.custody_identity is not None:
            exclude += (CUSTODY,)
            if directory_identity(lstat_at(self.pack_fd, CUSTODY)) != self.custody_identity:
                raise Refusal("successor custody directory identity changed")
        check_bookend(self.fds, self.baseline, exclude)
        self.check_published()
        if self.git.head() != self.head:
            raise Refusal("live HEAD changed")

    def check_published(self):
        for name, stamp in self.published.items():
            if identity(lstat_at(self.pack_fd, name)) != stamp:
                raise Refusal("a verified kept pack, index or keep identity changed")


def retire(run, selected, expected, ledger, before, file_budget, allocated_new):
    for source in selected:
        with source_directory(run.objects_fd, source) as parent:
            check_source(parent, source)
    run.check()
    retire_before, fragment, inodes = usages(run.pack_fd)
    observed_stage_cost = before - retire_before
    if not allocated_new <= observed_stage_cost <= file_budget + STAGING_ALLOWANCE:
        raise Refusal("observed Root staging charge is inconsistent with the owned files")
    if (retire_before < ROOT_RESERVE + RETIREMENT_ALLOWANCE
            or inodes < retirement_inodes(len(selected))):
        raise Refusal("Root retirement allowance and reserve do not fit")
    floor = retire_before - RETIREMENT_ALLOWANCE
    # Leave the whole retirement allowance above the observed floor for each
    # unlink and sync. Stop if an operation spends any of that headroom.
    step_headroom = rounded_size(RETIREMENT_ALLOWANCE, fragment)
    ledger.append({"event": "retirement-starting", "root_available": retire_before})
    retired = 0
    try:
        for source in selected:
            if retired and retired % 32 == 0:
                run.check()
            run.check_published()
            current, _, current_inodes = usages(run.pack_fd)
            if (current < floor + step_headroom
                    or current_inodes < retirement_inodes(len(selected) - retired)):
                raise Refusal("retirement budget has no byte or inode room for another unlink")
            with source_directory(run.objects_fd, source) as parent:
                with opened(source.name, READ_FLAGS, parent=parent) as fd:
                    check_source_fd(fd, source)
                    kind, payload = expected[source.oid]
                    raw = read_fd(fd, source.file_identity[4])
                    if (len(raw) != source.file_identity[4]
                            or decode_loose(source.oid, raw, len(payload)) != (kind, payload)):
                        raise Refusal("loose object no longer matches its durable pack payload")
                    check_source_fd(fd, source)
                    check_source(parent, source)
                    os.unlink(source.name, dir_fd=parent)
                    retired += 1
                os.fsync(parent)
            if usages(run.pack_fd)[0] < floor:
                raise Refusal("retirement crossed its charged Root budget")
    except (OSError, Refusal):
        ledger.append({"event": "retirement-interrupted", "unlinked": retired})
        raise
    ledger.append({"event": "loose-directories-synced", "unlinked": retired})
    run.git.check_resolves(expected)
    run.check()
    return retire_before


def prepare(run, scratch):
    run.check()
    _, fragment, _ = usages(run.pack_fd)
    view = pack_only_view(scratch)
    selected, total = select_sources(run.objects_fd, run.root_mount, fragment, run.retired)
    expected = load_selected(run.objects_fd, selected)
    pack_limit = rounded_size(pack_bound(expected), fragment)
    if pack_limit > PACK_MAX:
        raise Refusal("modeled pack exceeds the 32 KiB successor cap")
    run.git.check_resolves(expected, object_view=view, expect_missing=True)
    pack_id, pack, index = prepare_pair(run.git, scratch, expected, pack_limit)
    return selected, total, expected, view, pack_id, pack, index, pack_limit


def batch(run, scratch, number, keeper_sizes):
    selected, total, expected, view, pack_id, pack, index, pack_limit = prepare(run, scratch)
    prefix = f"pack-{pack_id}"
    names = {"pack": f"{prefix}.pack", "index": f"{prefix}.idx", "keep": f"{prefix}.keep"}
    stages = {key: f"batch-{number:02d}.stage.{key}" for key in names}
    pack_fd = run.pack_fd
    run.check()
    if any(exists_at(pack_fd, f"{prefix}{suffix}")
           for suffix in (".pack", ".idx", ".keep", ".rev", ".promisor", ".mtimes", ".bitmap")):
        raise Refusal("pack name already has an entry")
    space = usages(pack_fd)
    if (fit := keeper_status(space, keeper_sizes)) is not None:
        return fit
    before, file_budget, charged_budget = check_space(
        space, len(pack), len(index), len(selected)
    )
    manifest = {
        "event": "prepared", "format": 1, "batch": number, "pack": pack_id,
        "pack_sha256": digest(pack), "index_sha256": digest(index),
        "protected_snapshot": run.baseline, "head": run.head.decode("ascii"),
        "root_available_before": before, "root_file_budget": file_budget,
        "charged_root_budget": charged_budget, "shm_pack_limit": pack_limit,
        "loose_compressed_bytes": total,
        "loose_allocated_bytes": sum(source.allocated for source in selected),
        "objects": [
            [source.oid, expected[source.oid][0], len(expected[source.oid][1]),
             digest(expected[source.oid][1]), source.fan_identity, source.mount, source.file_identity]
            for source in selected
        ],
    }
    encoded_length = len(json.dumps(manifest, separators=(",", ":")).encode("ascii")) + 1
    if encoded_length + 4096 > LEDGER_MAX:
        raise Refusal("prepared manifest leaves insufficient ledger space")
    if number == 1:
        os.mkdir(CUSTODY, mode=0o700, dir_fd=pack_fd)
        run.custody_identity = directory_identity(lstat_at(pack_fd, CUSTODY))
        os.fsync(pack_fd)
    with opened(CUSTODY, DIR_FLAGS, parent=pack_fd) as custody:
        if (directory_identity(os.fstat(custody)) != run.custody_identity
                or mount_id(custody) != run.root_mount):
            raise Refusal("successor custody identity or mount changed")
        with opened(f"batch-{number:02d}.jsonl", CREATE_FLAGS, parent=custody) as ledger_fd:
            os.posix_fallocate(ledger_fd, 0, LEDGER_MAX)
            ledger = Ledger(ledger_fd)
            ledger.append(manifest)
            os.fsync(custody)
            publish(pack_fd, custody, names, stages, pack, index)
            ledger.append({"event": "published-and-synced"})
            remove_stage_links(custody, pack_fd, names, stages)
            published = published_identities(pack_fd, names)
            read_published(pack_fd, names, published, pack_id, pack, index, expected)
            run.git.run(("verify-pack", "--", str(PACKDIR / names["index"])))
            run.git.check_resolves(expected, object_view=view)
            check_published(pack_fd, names, published)
            if load_selected(run.objects_fd, selected) != expected:
                raise Refusal("loose object payload changed before retirement")
            run.published.update({names[key]: stamp for key, stamp in published.items()})
            run.check()
            ledger.append({"event": "Root-proof-complete"})
            allocated_new = 512 * (
                os.fstat(ledger_fd).st_blocks
                + sum(lstat_at(pack_fd, name).st_blocks for name in names.values())
            )
            retire_before = retire(run, selected, expected, ledger, before, file_budget, allocated_new)
            after = usages(pack_fd)[0]
            net = after - before
            retire_delta = after - retire_before
            ambiguous = (
                after != usages(pack_fd)[0]
                or net > manifest["loose_allocated_bytes"]
                or retire_delta > manifest["loose_allocated_bytes"]
                or (net > 0 and retire_delta <= 0)
            )
            outcome = "ambiguous" if ambiguous else (
                "positive-observed" if net > 0 else "no-positive-gain"
            )
            result = {
                "batch": number, "pack": pack_id, "objects_retired": len(selected),
                "loose_allocated_bytes_before": manifest["loose_allocated_bytes"],
                "new_file_allocated_bytes": allocated_new, "charged_root_budget": charged_budget,
                "root_available_before": before, "root_available_pre_retirement": retire_before,
                "root_available_after": after, "observed_root_net_bytes": net,
            }
            ledger.append({"event": "capacity-sample", **result})
            final_available = usages(pack_fd)[0]
            if final_available != after:
                outcome = "ambiguous"
                result["post_ledger_root_available"] = final_available
            result["capacity_outcome"] = outcome
            ledger.append({"event": "capacity-confirmed", **result})
    run.retired.update(expected)
    return result


def lock_exclusive(fd, reason):
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise Refusal(reason) from None


def apply(keeper_sizes):
    with ExitStack() as stack:
        shared = stack.enter_context(opened(RESOURCE_LOCK, READ_FLAGS))
        shared_stat = os.fstat(shared)
        if (not stat.S_ISREG(shared_stat.st_mode) or shared_stat.st_nlink != 1
                or (shared_stat.st_dev, shared_stat.st_ino) != RESOURCE_LOCK_IDENTITY):
            raise Refusal("expected the pinned AllDoc shared resource lock generation")
        lock_exclusive(shared, "another AllDoc capacity or build operation holds the shared lock")
        repo = stack.enter_context(opened(REPO, DIR_FLAGS))
        admin = stack.enter_context(opened(".git", DIR_FLAGS, parent=repo))
        objects = stack.enter_context(opened("objects", DIR_FLAGS, parent=admin))
        pack = stack.enter_context(opened("pack", DIR_FLAGS, parent=objects))
        fds = (repo, admin, objects, pack)
        lock_exclusive(pack, "another cooperating object operation holds the pack directory")
        if exists_at(pack, CUSTODY):
            raise Refusal("successor custody already exists and requires Turing inspection")
        root_mount = check_layout(fds)
        with opened(SHM, DIR_FLAGS) as shm:
            shm_mount = mount_id(shm)
            if (shm_mount == root_mount or mount_id(shared) != shm_mount
                    or os.fstat(shm).st_dev == os.fstat(pack).st_dev):
                raise Refusal("expected private scratch and shared resource lock on SHM")
            available, _, inodes = usages(shm)
            if available < PACK_MAX + INDEX_MAX + 65536 or inodes < 8:
                raise Refusal("private scratch capacity does not fit")
        space = usages(pack)
        _, fragment, _ = space
        target = keeper_budget(keeper_sizes, fragment)
        if (fit := keeper_status(space, keeper_sizes)) is not None:
            return {**fit, "batches": 0}
        with tempfile.TemporaryDirectory(prefix="alldoc-lowfloor-", dir=SHM) as temp:
            scratch = Path(temp)
            git = Git(scratch)
            git.check_layout()
            run = Run(fds, shared, git)
            for number in range(1, BATCH_COUNT + 1):
                with tempfile.TemporaryDirectory(prefix="stage-", dir=scratch) as stage:
                    result = batch(run, Path(stage), number, keeper_sizes)
                if result.get("result") == "keeper-budget-fits":
                    return {**result, "batches": number - 1}
                print(json.dumps(result, sort_keys=True), flush=True)
                if result["capacity_outcome"] != "positive-observed":
                    return {"result": result["capacity_outcome"], "batches": number}
                available = result["root_available_after"]
                if (fit := keeper_status(usages(pack), keeper_sizes)) is not None:
                    return {**fit, "batches": number}
    return {"result": "finite-limit-reached", "batches": BATCH_COUNT,
            "keeper_budget": target, "root_available": available}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply-lowfloor", action="store_true", required=True,
                        help="Turing-only operation during Main's publication pause")
    parser.add_argument("--keeper-bytes", type=int, action="append", required=True,
                        help="exact logical bytes of one separately retained keeper file")
    args = parser.parse_args()
    if (len(args.keeper_bytes) > 32
            or any(not 0 < size < 2**63 for size in args.keeper_bytes)):
        parser.error("supply at most 32 positive bounded keeper sizes")
    try:
        result = apply(args.keeper_bytes)
    except (Refusal, ProofError) as exc:
        print(json.dumps({"result": "stopped", "reason": str(exc), "custody": CUSTODY}))
        return 1
    except OSError as exc:
        print(json.dumps({"result": "stopped", "errno": exc.errno, "custody": CUSTODY}))
        return 1
    except subprocess.SubprocessError:
        print(json.dumps({"result": "stopped", "reason": "Git subprocess could not start",
                          "custody": CUSTODY}))
        return 1
    except KeyboardInterrupt:
        print(json.dumps({"result": "interrupted", "custody": CUSTODY}))
        return 1
    print(json.dumps(result, sort_keys=True))
    return int(result["result"] in {"ambiguous", "no-positive-gain"})


if __name__ == "__main__":
    raise SystemExit(main())
