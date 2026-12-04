"""SOURCE ONLY: one exact recoverable Cargo-member retirement, after independent council and fresh fit."""
import argparse
import ast
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import tarfile
import time

HERE = Path(__file__).resolve().parent
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
FRAME_BYTES = 16384
PROTECTED = re.compile(r'(?:^|[._-])(?:credentials?|secrets?|id_rsa|id_ed25519|certificates?|certs?)(?:[._-]|$)|\.(?:pem|key|p12|pfx|jks|keystore|crt|cer|der)$', re.I)


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def generation(s):
    return (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns, s.st_mode, s.st_nlink)


def hashed(path):
    path = Path(path)
    before = path.lstat()
    require(stat.S_ISREG(before.st_mode) and before.st_nlink == 1 and path.resolve(strict=True) == path,
            'Physical single-link regular file required: '+str(path))
    with path.open('rb') as stream:
        first = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        last = os.fstat(stream.fileno())
    require(generation(before) == generation(first) == generation(last) == generation(path.lstat()),
            'File generation changed: '+str(path))
    return dict(path=str(path), bytes=before.st_size, sha256=digest), generation(before), before.st_blocks*512


def checked(row):
    actual, identity, allocated = hashed(row['path'])
    require(actual == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Whole pin differs: '+row['path'])
    return identity, allocated


def read(row):
    path = Path(row['path'])
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno()); raw = stream.read(1048577); after = os.fstat(stream.fileno())
    require(path.resolve(strict=True) == path and len(raw) <= 1048576 and
            generation(before) == generation(after) == generation(path.lstat()), 'Changed/oversized JSON source')
    require(dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest()) == row,
            'Exact matched JSON buffer differs')
    return json.loads(raw)


def authenticate(fd):
    a, b = os.fstat(fd), LOCK.lstat()
    require(LOCK.resolve(strict=True) == LOCK and stat.S_ISREG(a.st_mode) and stat.S_ISREG(b.st_mode)
            and (a.st_dev, a.st_ino, a.st_nlink) == (b.st_dev, b.st_ino, b.st_nlink) == (26, 952175, 1),
            'Existing named shared lock generation differs')


def frame(fd, state):
    raw = json.dumps(state, sort_keys=True, separators=(',', ':')).encode('utf-8')
    require(len(raw) <= FRAME_BYTES-40, 'Bounded control record exceeded')
    payload = len(raw).to_bytes(8, 'big') + hashlib.sha256(raw).digest() + raw
    payload += b'\0'*(FRAME_BYTES-len(payload))
    offset = 0
    while offset < len(payload):
        wrote = os.pwrite(fd, payload[offset:], offset)
        require(wrote > 0, 'Control record short write')
        offset += wrote
    os.fsync(fd)


def inventory(plan, proof):
    root, cache = Path(plan['target']), Path(plan['archiveRoot'])
    require(root.resolve(strict=True) == root and cache.resolve(strict=True) == cache, 'Physical fixed roots required')
    require(proof['target'] == str(root) and proof['keptArchiveRoot'] == str(cache)
            and proof['provenCrates'] == plan['crates'] == 240 and proof['keepUnprovedCrates'] == 0,
            'Exact fixed crate proof differs')
    require(sorted(p.name for p in root.iterdir()) == sorted(row['crate'] for row in proof['crateProofs']),
            'Fixed crate directory membership differs')
    targets, keepers, directories = [], [], {}
    for row in sorted(proof['crateProofs'], key=lambda value: value['crate']):
        require(row['status'] == 'EXACT_ARCHIVE_MEMBER_SOURCE_BYTES_PROVEN'
                and row['retainedCargoLockChecksumMatches'] is True, 'Unproved/mismatched crate remains KEEP')
        crate = root/row['crate']; archive = cache/(row['crate']+'.crate')
        require(crate.is_dir() and crate.resolve(strict=True) == crate, 'Physical crate directory required')
        archive_pin = dict(path=str(archive), bytes=row['archiveBytes'], sha256=row['archiveSha256'])
        archive_generation, _ = checked(archive_pin)
        keepers.append((archive_pin, archive_generation))
        members, seen, local = [], set(), []
        with tarfile.open(archive, 'r:gz') as tar:
            for member in tar.getmembers():
                name = member.name; parts = PurePosixPath(name)
                require(name not in seen and parts.parts and not parts.is_absolute() and '..' not in parts.parts
                        and '\\' not in name and ':' not in name and parts.parts[0] == crate.name,
                        'Unsafe or duplicate archive member')
                seen.add(name)
                if member.isdir():
                    continue
                require(member.isreg(), 'Only regular source members qualify')
                relative = '/'.join(parts.parts[1:])
                require(relative and not PROTECTED.search(PurePosixPath(relative).name)
                        and PurePosixPath(relative).name not in plan['keepGeneratedMetadata'],
                        'Protected/generated metadata cannot be a retirement member')
                with tar.extractfile(member) as stream:
                    digest = hashlib.file_digest(stream, 'sha256').hexdigest()
                path = crate/relative
                expected = dict(path=str(path), bytes=member.size, sha256=digest)
                identity, allocated = checked(expected)
                local.append(dict(pin=expected, identity=identity, allocated=allocated,
                                  archive=archive_pin, archiveIdentity=archive_generation))
                members.append([relative, member.size, digest])
                parent = path.parent
                while parent != root.parent:
                    require(parent.resolve(strict=True) == parent and parent.is_dir(), 'Physical parent directories required')
                    s = parent.stat()
                    directories[str(parent)] = (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink)
                    if parent == root:
                        break
                    parent = parent.parent
        names = [value[0] for value in members]
        require(len(names) == len(set(names)) == row['sourceFiles'] and
                hashlib.sha256(json.dumps(sorted(members), separators=(',', ':')).encode()).hexdigest() == row['memberInventorySha256']
                and sum(value['pin']['bytes'] for value in local) == row['sourceBytes']
                and sum(value['allocated'] for value in local) == row['sourceAllocatedBytes'], 'Exact member map/bytes/allocation differs')
        generated = {value['name'] for value in row['generatedMetadataKEEP']}
        require({p.relative_to(crate).as_posix() for p in crate.rglob('*') if p.is_file()} == set(names)|generated,
                'Unexplained or missing extracted file; KEEP instead')
        for value in row['generatedMetadataKEEP']:
            expected = dict(path=str(crate/value['name']), bytes=value['bytes'], sha256=value['sha256'])
            identity, _ = checked(expected); keepers.append((expected, identity))
        targets.extend(local)
    targets.sort(key=lambda value: value['pin']['path'])
    require(len(targets) == plan['files'] == 8931 and sum(value['pin']['bytes'] for value in targets) == plan['sourceBytes']
            and sum(value['allocated'] for value in targets) == plan['expectedAllocatedMemberBytes'], 'Fixed total prospect differs')
    for expected, identity in keepers:
        require(generation(Path(expected['path']).lstat()) == identity, 'Retained archive/marker changed during preflight')
    return targets, keepers, directories


def keep(keepers, directories):
    for expected, identity in keepers:
        observed, _ = checked(expected)
        require(observed == identity, 'Kept archive/marker generation changed')
    for path, identity in directories.items():
        s = Path(path).lstat()
        require(stat.S_ISDIR(s.st_mode) and (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink) == identity,
                'Directory parent changed')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-pins-sha256', required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--retire', action='store_true', required=True)
    args = parser.parse_args()
    source_pin, _, _ = hashed(HERE/'PINS.json')
    require(source_pin['sha256'] == args.source_pins_sha256, 'Exact source freeze required')
    source = read(source_pin)
    for row in source['files']:
        checked(row)
    plan = read(source['plan']); proof = read(plan['proof'])
    council_pin, _, _ = hashed(HERE/'council/REVIEW.json')
    require(council_pin['sha256'] == args.acceptance_sha256, 'Exact independent council required')
    council = read(council_pin)
    require(council['decision'] == 'ACCEPT_EXACT_CARGO_MEMBER_RETIRE_ONCE' and council['sourcePins'] == source_pin,
            'Independent exact member-retirement allowance absent')
    basis = council['consumerBasis']
    require(basis['target'] == plan['target'] and basis['nativeBuildHoldApplies'] is True
            and basis['identifiedActiveOwnReaderDependencies'] == [] and basis['restoreBeforeFutureReader'] is True,
            'Bounded current own-reader/hold/restore basis differs')
    actual = Path(plan['actualDirectory'])
    require(actual.parent.resolve(strict=True) == actual.parent and not actual.exists(),
            'Physical exact output parent and one absent attempt required; no automatic retry')
    lock = os.open(LOCK, os.O_RDONLY|os.O_NOFOLLOW)
    held = False; control = None; state = {}; code = 1; error = None
    try:
        authenticate(lock); fcntl.flock(lock, fcntl.LOCK_EX|fcntl.LOCK_NB); held = True; authenticate(lock)
        require(not any(Path('/proc', str(pid)).exists() for pid in plan['knownHistoricalPids']), 'A known old executor is present; stop')
        # No global FD scan, inaccessible-FD retry, argv/environment read or invented all-user clearance.
        resource = plan['resource']; fs = os.statvfs(resource['rootFilesystem'])
        require(fs.f_bavail*fs.f_frsize >= resource['additionalRootBytes'], 'Fresh full Root cost/reserve does not fit')
        b_fs = os.statvfs(HERE)
        require(b_fs.f_bavail*b_fs.f_frsize >= resource['additionalShmBytes'], 'Fresh full B capture cost does not fit')
        definition = plan['memoryDefinition']; raw = Path(definition['module']['path']).read_bytes()
        require(hashlib.sha256(raw).hexdigest() == definition['module']['sha256'], 'Maintained memory source differs')
        nodes = [node for node in ast.parse(raw).body if isinstance(node, ast.FunctionDef) and node.name in ('require', 'memory_plan')]
        require([node.name for node in nodes] == ['require', 'memory_plan'], 'Exact memory definitions required')
        namespace = dict(Path=Path, time=time, os=os)
        exec(compile(ast.Module(body=nodes, type_ignores=[]), '<maintained-memory-definitions>', 'exec'), namespace)
        maximum = int(Path('/sys/fs/cgroup/memory.max').read_text())
        admission = namespace['memory_plan'](dict(memoryMaxBytes=maximum, additionalMemoryBytesRequired=resource['grossAdditionalBytes']))
        require(admission['fits'], 'Fresh full memory bill does not fit')
        actual.mkdir(mode=0o700)
        control = os.open(actual/'CONTROL.frame', os.O_CREAT|os.O_EXCL|os.O_RDWR, 0o600)
        os.posix_fallocate(control, 0, FRAME_BYTES)
        state = dict(status='PREFLIGHT_ONLY_NO_MEMBER_REMOVED', sourcePins=source_pin, council=council_pin,
                     proof=plan['proof'], target=plan['target'], admission=admission, completedPrefix=0,
                     intent=None, released=False, exitCode=None, actualReclaimCreditBeforeClose=0,
                     pid=os.getpid(), startedUnixNs=time.time_ns(), rootFreeBefore=fs.f_bavail*fs.f_frsize,
                     shmFreeBefore=os.statvfs(plan['target']).f_bavail*os.statvfs(plan['target']).f_frsize)
        frame(control, state)
        for directory in (actual, actual.parent):
            directory_fd = os.open(directory, os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try: os.fsync(directory_fd)
            finally: os.close(directory_fd)
        targets, keepers, directories = inventory(plan, proof)
        keep(keepers, directories)
        for value in targets:
            identity, _ = checked(value['pin']); require(identity == value['identity'], 'Preflight source generation changed')
        state['candidateOrderSha256'] = hashlib.sha256(json.dumps([value['pin'] for value in targets], separators=(',', ':')).encode()).hexdigest()
        for i, value in enumerate(targets):
            expected = value['pin']; path = Path(expected['path'])
            identity, _ = checked(expected); require(identity == value['identity'], 'Member changed before intent')
            require(generation(Path(value['archive']['path']).lstat()) == value['archiveIdentity'],
                    'Kept archive generation changed before member retirement')
            state.update(status='EXACT_MEMBER_UNLINK_INTENT', intent=dict(index=i, member=expected))
            frame(control, state)  # At most this one intended leaf is uncertain after interruption.
            parent = os.open(path.parent, os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try:
                s = os.fstat(parent)
                require((s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink) == directories[str(path.parent)],
                        'Opened parent directory identity changed')
                require(generation(os.stat(path.name, dir_fd=parent, follow_symlinks=False)) == identity, 'Named member generation changed')
                os.unlink(path.name, dir_fd=parent)
                state['completedPrefix'] = i+1
                os.fsync(parent)
            finally:
                os.close(parent)
            state.update(status='EXACT_MEMBER_PREFIX_RETIRED', intent=None); frame(control, state)
        keep(keepers, directories)
        require(all(not os.path.lexists(value['pin']['path']) for value in targets), 'Chosen member remains')
        for row in source['files']:
            checked(row)
        code = 0
        state.update(status='MEMBERS_RETIRED_ARCHIVES_MARKERS_DIRS_KEPT_RESTORE_BEFORE_READER', removedFiles=len(targets),
                     retiredAllocatedLeafBytes=sum(value['allocated'] for value in targets))
    except BaseException as exc:
        error = type(exc).__name__+': '+str(exc)
        if control is not None:
            state.update(status='FAILED_KEEP_ALL_EVIDENCE_NO_AUTOMATIC_RETRY', error=error)
    finally:
        if control is not None:
            state['exitCode'] = code
            try: frame(control, state)
            except BaseException: code = 1
        try:
            if held:
                try: authenticate(lock)
                except BaseException as exc: code = 1; error = error or repr(exc)
                finally: fcntl.flock(lock, fcntl.LOCK_UN); held = False
        finally:
            os.close(lock)
        if control is not None:
            try:
                fs = os.statvfs(plan['resource']['rootFilesystem'])
                state.update(released=True, exitCode=code, error=error,
                             rootFreeAfter=fs.f_bavail*fs.f_frsize,
                             shmFreeAfter=os.statvfs(plan['target']).f_bavail*os.statvfs(plan['target']).f_frsize)
                state['observedShmFreeDelta'] = state['shmFreeAfter']-state['shmFreeBefore']
                frame(control, state)
            finally: os.close(control)
    if error:
        print(error)
    return code


if __name__ == '__main__':
    raise SystemExit(main())
