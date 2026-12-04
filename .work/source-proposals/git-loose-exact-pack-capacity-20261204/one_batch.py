"""Stage, prove and retire one finite batch of AllDoc loose Git objects."""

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
CUSTODY = ".alldoc-exact-onebatch"
SHM = Path("/dev/shm")
COUNT_MAX = 256
INPUT_MAX = 1024 * 1024
PAYLOAD_MAX = 4 * 1024 * 1024
PACK_MAX = 1280 * 1024
INDEX_MAX = 1072 + 28 * COUNT_MAX
LEDGER_MAX = 64 * 1024
ROOT_RESERVE = 2 * 1024 * 1024
SCAN_MAX = 16384
KEEP = b"AllDoc exact loose-object retirement custody\n"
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


def check_space(fd, pack_size=PACK_MAX, index_size=INDEX_MAX):
    available, fragment, inodes = usages(fd)
    rounded = sum(
        ((size + fragment - 1) // fragment) * fragment
        for size in (pack_size, index_size, len(KEEP), LEDGER_MAX)
    )
    if available < rounded + ROOT_RESERVE or inodes < 8:
        raise Refusal("Root staging budget or reserve does not fit")
    return available, rounded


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

    def visit(parent, name, relative, depth):
        check_no_lock(name)
        st = lstat_at(parent, name)
        if len(rows) == SCAN_MAX or depth > 16:
            raise Refusal("protected metadata scan exceeded its limit")
        if not (stat.S_ISDIR(st.st_mode) or stat.S_ISREG(st.st_mode)):
            raise Refusal("unsupported protected metadata entry")
        rows.append((relative, identity(st)))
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


def select_sources(objects, root_mount):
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
                if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1:
                    continue
                if 0 < st.st_size <= INPUT_MAX:
                    candidates.append(Source(fan + name, fan_identity, root_mount, identity(st),
                                             st.st_blocks * 512))
    total = 0
    selected = []
    for source in sorted(candidates, key=lambda item: (item.file_identity[4], item.oid)):
        size = source.file_identity[4]
        if len(selected) == COUNT_MAX or total + size > INPUT_MAX:
            break
        total += size
        selected.append(source)
    if not selected:
        raise Refusal("no eligible loose objects in the bounded inventory")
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


def prepare_pair(git, scratch, expected):
    stage_pack = scratch / "candidate.pack"
    stage_index = scratch / "candidate.idx"
    with stage_pack.open("xb") as stream:
        git.run(
            ("pack-objects", "--stdout", "--window=0", "--depth=0", "--threads=1",
             "--no-reuse-delta", "--no-reuse-object", "--no-use-bitmap-index",
             "--no-delta-islands", "--no-include-tag", "--compression=6"),
            data=oid_lines(expected), output=stream, file_limit=PACK_MAX,
        )
    git.run(
        ("index-pack", "--strict", "--index-version=2", "--no-rev-index",
         "-o", str(stage_index), str(stage_pack)),
        file_limit=INDEX_MAX,
    )
    pack = read_path(stage_pack, PACK_MAX)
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


def publish(pack_fd, custody, names, pack, index):
    for stage, data in (("stage.keep", KEEP), ("stage.pack", pack), ("stage.idx", index)):
        sync_file(custody, stage, data)
    os.fsync(custody)
    for stage, name in (("stage.keep", names["keep"]), ("stage.pack", names["pack"])):
        os.link(stage, name, src_dir_fd=custody, dst_dir_fd=pack_fd, follow_symlinks=False)
    os.fsync(pack_fd)
    os.link("stage.idx", names["index"], src_dir_fd=custody, dst_dir_fd=pack_fd,
            follow_symlinks=False)
    os.fsync(pack_fd)


def remove_stage_links(custody, pack_fd, names):
    for stage, name in (("stage.keep", names["keep"]), ("stage.pack", names["pack"]),
                        ("stage.idx", names["index"])):
        left = lstat_at(custody, stage)
        right = lstat_at(pack_fd, name)
        if (left.st_dev, left.st_ino, left.st_nlink) != (right.st_dev, right.st_ino, 2):
            raise Refusal("published link identity changed")
        os.unlink(stage, dir_fd=custody)
    os.fsync(custody)


def pack_only_view(scratch):
    # Same Root pack directory and MIDX, with no loose objects to satisfy the query.
    view = scratch / "pack-only-objects"
    view.mkdir(mode=0o700)
    (view / "pack").symlink_to(PACKDIR, target_is_directory=True)
    return view


def retire(selected, expected, git, fds, baseline, ignore, names, identities, ledger):
    _, _, objects, pack_fd = fds
    for source in selected:
        with source_directory(objects, source) as parent:
            check_source(parent, source)
    check_bookend(fds, baseline, ignore)
    if usages(pack_fd)[0] < ROOT_RESERVE:
        raise Refusal("Root reserve fell below the retirement floor")
    ledger.append({"event": "retirement-starting"})
    retired = 0
    try:
        for source in selected:
            check_published(pack_fd, names, identities)
            with source_directory(objects, source) as parent:
                with opened(source.name, os.O_PATH | os.O_NOFOLLOW, parent=parent) as fd:
                    check_source_fd(fd, source)
                    check_source(parent, source)
                    os.unlink(source.name, dir_fd=parent)
                    retired += 1
                os.fsync(parent)
    except (OSError, Refusal):
        ledger.append({"event": "retirement-interrupted", "unlinked": retired})
        raise
    ledger.append({"event": "loose-directories-synced", "unlinked": retired})
    check_published(pack_fd, names, identities)
    git.check_resolves(expected)
    check_bookend(fds, baseline, ignore)


def transaction(fds, git, scratch):
    _, _, objects, pack_fd = fds
    if exists_at(pack_fd, CUSTODY):
        raise Refusal("existing batch custody requires Turing inspection")
    baseline = protected_snapshot(*fds[1:])
    check_space(pack_fd)
    root_mount = check_layout(fds)
    selected, total = select_sources(objects, root_mount)
    expected = load_selected(objects, selected)
    view = pack_only_view(scratch)
    git.check_resolves(expected, object_view=view, expect_missing=True)
    pack_id, pack, index = prepare_pair(git, scratch, expected)
    prefix = f"pack-{pack_id}"
    names = {"pack": f"{prefix}.pack", "index": f"{prefix}.idx", "keep": f"{prefix}.keep"}
    ignore = (CUSTODY, *names.values())
    check_bookend(fds, baseline)
    if any(exists_at(pack_fd, f"{prefix}{suffix}")
           for suffix in (".pack", ".idx", ".keep", ".rev", ".promisor", ".mtimes", ".bitmap")):
        raise Refusal("pack name already has an entry")
    before, file_budget = check_space(pack_fd, len(pack), len(index))
    manifest = {
        "event": "prepared", "format": 1, "pack": pack_id, "pack_sha256": digest(pack),
        "index_sha256": digest(index), "protected_snapshot": baseline,
        "root_available_before": before, "rounded_root_file_budget": file_budget,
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
    os.mkdir(CUSTODY, mode=0o700, dir_fd=pack_fd)
    os.fsync(pack_fd)
    with opened(CUSTODY, DIR_FLAGS, parent=pack_fd) as custody:
        with opened("ledger.jsonl", CREATE_FLAGS, parent=custody) as ledger_fd:
            # Reserve the final measurement record's data blocks before the batch.
            os.posix_fallocate(ledger_fd, 0, LEDGER_MAX)
            ledger = Ledger(ledger_fd)
            ledger.append(manifest)
            os.fsync(custody)
            publish(pack_fd, custody, names, pack, index)
            ledger.append({"event": "published-and-synced"})
            remove_stage_links(custody, pack_fd, names)
            published = published_identities(pack_fd, names)
            read_published(pack_fd, names, published, pack_id, pack, index, expected)
            git.run(("verify-pack", "--", str(PACKDIR / names["index"])))
            git.check_resolves(expected, object_view=view)
            check_published(pack_fd, names, published)
            if load_selected(objects, selected) != expected:
                raise Refusal("loose object payload changed before retirement")
            check_bookend(fds, baseline, ignore)
            ledger.append({"event": "Root-proof-complete"})
            ledger.append({"event": "pre-retirement-space", "root_available": usages(pack_fd)[0]})
            retire(selected, expected, git, fds, baseline, ignore, names, published, ledger)
            after = usages(pack_fd)[0]
            result = {
                "objects_retired": len(selected),
                "loose_allocated_bytes_before": manifest["loose_allocated_bytes"],
                "new_file_allocated_bytes": 512 * (
                    os.fstat(ledger_fd).st_blocks
                    + sum(lstat_at(pack_fd, name).st_blocks for name in names.values())
                ),
                "root_available_before": before,
                "root_available_after": after,
                "observed_root_net_bytes": after - before,
                "capacity_outcome": "positive-observed" if after > before else "no-positive-gain",
                "pack": pack_id,
            }
            ledger.append({"event": "complete", **result})
    return result


def apply_one_batch():
    with ExitStack() as stack:
        repo = stack.enter_context(opened(REPO, DIR_FLAGS))
        admin = stack.enter_context(opened(".git", DIR_FLAGS, parent=repo))
        objects = stack.enter_context(opened("objects", DIR_FLAGS, parent=admin))
        pack = stack.enter_context(opened("pack", DIR_FLAGS, parent=objects))
        fds = (repo, admin, objects, pack)
        try:
            fcntl.flock(pack, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refusal("another cooperating object operation holds the pack directory") from None
        root_mount = check_layout(fds)
        with opened(SHM, DIR_FLAGS) as shm:
            available, _, inodes = usages(shm)
            if mount_id(shm) == root_mount or os.fstat(shm).st_dev == os.fstat(pack).st_dev:
                raise Refusal("private scratch is not on a separate filesystem")
            if available < PACK_MAX + INDEX_MAX + 65536 or inodes < 8:
                raise Refusal("private scratch capacity does not fit")
        with tempfile.TemporaryDirectory(prefix="alldoc-exact-", dir=SHM) as temp:
            scratch = Path(temp)
            git = Git(scratch)
            git.check_layout()
            return transaction(fds, git, scratch)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply-one-batch", action="store_true", required=True,
                        help="run the Turing-owned single batch during Main's publication pause")
    parser.parse_args()
    try:
        result = apply_one_batch()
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
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
