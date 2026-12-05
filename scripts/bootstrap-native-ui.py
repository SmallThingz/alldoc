#!/usr/bin/env python3
"""Reconstruct the pinned AllDoc UI build inputs from local public-base objects.

No fetch, build, checkout, index update or dependency publication. The new SHM
destination is a source directory without .git. It does not create a UI commit.
"""
import resource  # Peak RSS is receipt-only telemetry, never admission.
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys

BASE = '88484a3e5e65c53e693f870ac7452d5ff2d2831c'
BASE_TREE = 'aae849eb4292b878a3728f019b0f8a4772af8c3a'
PUBLISHED_COMMIT = '0c89035943edd2177c7bbef1669957468fec11bc'
PUBLISHED_TREE = '46dda1b115350d6d0709c6ae3874a520d87bda97'
PUBLIC_UPDATE_SHA = '8ad0298d3926b7ea425fc70ea7621dd4fef3b7572af56217b07eefd5127d02ae'
PUBLIC_UPDATE_MANIFEST = 'public-updates/cbafb22/source-layer.json'
PUBLIC_UPDATE_NAMES = ('src/main/kotlin/smallthingz/ui/components/NativeAnchoredDropdown.kt', 'src/main/kotlin/smallthingz/ui/components/NativeBackPreview.kt', 'src/main/kotlin/smallthingz/ui/components/NativeDropdown.kt', 'src/main/kotlin/smallthingz/ui/components/NativeModalOverlay.kt', 'src/main/res/values/native_component_ids.xml', 'applications/email/src/main/kotlin/smallthingz/ui/email/EmailStorageChart.kt')
# Historical overlay provenance, not a new combined-source commit.
TARGET = '1c1f2f3b9dfaeb5842ca8695148584dbb1b44a6b'
TARGET_TREE = '969273e56acc2ccbab307b29f3217a7d4c414965'
PROJECTION_TREE = 'b88964486fbf04e111e9b81fa109a41108481413'
PIN_SHA = 'f78cefb1cb6e8198ce8af0b0c224527de5192395dbbfd04e92dee2eb3de789c0'  # Exact reviewed source manifest.
PATCH_SHA = 'cd8ac5ce745d8db009bf428901f25073390cf3c2e46f0f43cbecbc8defca9d94'
EXCLUDED = 'docs/appearance-controls.md'
EXCLUDED_BASE_SHA = '556c40f5344da3820d6d751dbb5d5348b1a63a90f3ee8fd3aed82cc3e98dbff0'
EXCLUDED_TARGET_BLOB = '9aff3802e3ba9019ab24404fac566f54a42386d4'
ATTRIBUTION_HELPER_SHA = '09f3450150b987b676058b9831c513bb08c5df598a4ae8e89ed9a99271f66e78'
def load_attribution():
    path=Path(__file__).resolve().with_name('native-ui-attribution.py')
    data=path.read_bytes()
    if hashlib.sha256(data).hexdigest()!=ATTRIBUTION_HELPER_SHA:
        raise ValueError('Pinned attribution helper changed')
    import types
    module=types.ModuleType('alldoc_native_ui_attribution')
    exec(compile(data,str(path),'exec'),module.__dict__)
    return module
attribution=load_attribution()

BUILD_INPUT_COUNT = 1388  # Exact composed build membership.
SOURCE_FILE_COUNT = 1442
CHUNK = 65536
DEST_CAP = 32 * 1024**2
RECEIPT = 'VERIFIED_BUILD_INPUTS.json'
DIRECTORIES = ('src', 'applications', 'scripts/foreground-resource-exporter', 'docs/resource-provenance')
EXPLICIT = ('build.gradle', 'gradle.properties')
GENERATOR = 'applications/reverb/scripts/generate_reverb_brand_plate.py'
GIT_ENV = dict(os.environ, GIT_NO_LAZY_FETCH='1', GIT_OPTIONAL_LOCKS='0',
               GIT_TERMINAL_PROMPT='0')
# Ignore caller Git routing that could select another index/worktree/object store.
for _name in ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_OBJECT_DIRECTORY',
              'GIT_ALTERNATE_OBJECT_DIRECTORIES'):
    GIT_ENV.pop(_name, None)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def safe_name(name):
    p = PurePosixPath(name)
    require(name and not p.is_absolute() and str(p) == name and
            all(part not in ('.', '..', '.git') for part in p.parts) and
            '\\' not in name and '\x00' not in name, 'invalid source path: '+repr(name))
    return name


def digest_file(path):
    before = os.stat(path, follow_symlinks=False)
    require(stat.S_ISREG(before.st_mode) and before.st_nlink == 1, 'regular single-link file required')
    sha = hashlib.sha256()
    blob = hashlib.sha1(('blob %d\0' % before.st_size).encode())
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        first = os.fstat(fd)
        require((first.st_dev, first.st_ino) == (before.st_dev, before.st_ino), 'file replaced')
        size = 0
        while True:
            block = os.read(fd, CHUNK)
            if not block:
                break
            size += len(block)
            require(size <= before.st_size, 'file grew')
            sha.update(block)
            blob.update(block)
        after = os.fstat(fd)
    finally:
        os.close(fd)
    named = os.stat(path, follow_symlinks=False)
    fields = ('st_dev', 'st_ino', 'st_mode', 'st_nlink', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(size == before.st_size and all(getattr(before, f) == getattr(after, f) ==
            getattr(named, f) for f in fields), 'file changed during read')
    return {'bytes': size, 'sha256': sha.hexdigest(), 'blob': blob.hexdigest(),
            'mode': '100755' if before.st_mode & stat.S_IXUSR else '100644'}


def read_bound(path, sha, cap):
    require(os.stat(path, follow_symlinks=False).st_size <= cap, 'input size cap')
    first = digest_file(path)
    require(first['sha256'] == sha, 'input SHA mismatch: '+str(path))
    data = Path(path).read_bytes()
    require(len(data) <= cap and hashlib.sha256(data).hexdigest() == sha, 'input changed')
    require(digest_file(path) == first, 'input bookend changed')
    return data


def git_args(source, *args):
    return ['git', '-c', 'core.preloadIndex=false', '-c', 'core.packedGitWindowSize=1m',
            '-c', 'core.packedGitLimit=8m', '-C', str(source), *args]


def git_read(source, *args, cap=1024*1024):
    # Metadata commands only; no mutation, hooks, fetch or index access.
    p = subprocess.Popen(git_args(source, *args), stdout=subprocess.PIPE,
                         stderr=subprocess.DEVNULL, env=GIT_ENV)
    try:
        output = p.stdout.read(cap+1)
        require(len(output) <= cap, 'Git metadata cap')
        require(p.wait() == 0, 'local Git metadata command failed: '+args[0])
        return output
    finally:
        if p.poll() is None:
            p.terminate()
        p.wait()
        p.stdout.close()


def projection_tree(entries):
    """Hash a regular-file source projection as a Git tree; never write Git objects."""
    root = {}
    for name, entry in entries.items():
        safe_name(name)
        require(entry['mode'] in ('100644', '100755') and
                re.fullmatch('[0-9a-f]{40}', entry['blob']) is not None, 'projection entry identity')
        parts = name.split('/')
        current = root
        for part in parts[:-1]:
            child = current.setdefault(part, {})
            require(isinstance(child, dict), 'projection file/directory collision')
            current = child
        require(parts[-1] not in current, 'projection duplicate/file-directory collision')
        current[parts[-1]] = (entry['mode'], entry['blob'])
    def digest(node):
        rows = []
        for name, value in node.items():
            directory = isinstance(value, dict)
            mode, oid = ('40000', digest(value)) if directory else value
            encoded = name.encode('utf-8')
            rows.append((encoded + (b'/' if directory else b''),
                         mode.encode('ascii') + b' ' + encoded + b'\0' + bytes.fromhex(oid)))
        body = b''.join(row for _, row in sorted(rows))
        return hashlib.sha1(b'tree ' + str(len(body)).encode('ascii') + b'\0' + body).hexdigest()
    return digest(root)


def parse_tree(raw):
    entries = {}
    for item in raw.split(b'\0'):
        if not item:
            continue
        header, path = item.split(b'\t', 1)
        mode, kind, oid, size = header.decode('ascii').split()
        name = safe_name(path.decode('utf-8'))
        require(mode in ('100644', '100755') and kind == 'blob', 'nonregular source entry')
        require(re.fullmatch('[0-9a-f]{40}', oid) is not None, 'invalid blob')
        require(name not in entries and int(size) >= 0, 'duplicate/invalid tree row')
        entries[name] = dict(mode=mode, blob=oid, bytes=int(size))
    return entries


def parse_patch(data):
    """Only ordinary full-index text additions/modifications; no fuzzy application."""
    data.decode('utf-8')
    lines = data.splitlines(keepends=True)
    groups = []
    for line in lines:
        if line.startswith(b'diff --git '):
            groups.append([line])
        else:
            require(bool(groups), 'patch preamble unsupported')
            groups[-1].append(line)
    result = []
    for group in groups:
        first = group[0].decode().rstrip('\n')
        match = re.fullmatch(r'diff --git a/(\S+) b/(\S+)', first)
        require(match is not None and match[1] == match[2], 'rename/quoted path unsupported')
        name = safe_name(match[1])
        require(name != EXCLUDED, 'excluded documentation cannot be patched')
        header = []
        pos = 1
        while pos < len(group) and not group[pos].startswith(b'@@ '):
            header.append(group[pos])
            pos += 1
        addition = header and header[0] == b'new file mode 100644\n'
        if addition:
            header = header[1:]
        require(len(header) == 3, 'unsupported patch header')
        index = re.fullmatch(rb'index ([0-9a-f]{40})\.\.([0-9a-f]{40})(?: (100644|100755))?\n', header[0])
        require(index is not None, 'full-index text patch required')
        old, new = index[1].decode(), index[2].decode()
        mode = '100644' if addition else index[3].decode() if index[3] else None
        require(mode in ('100644', '100755'), 'missing mode')
        require((old == '0'*40) == bool(addition) and new != '0'*40, 'unsupported removal')
        require(header[1] == (b'--- /dev/null\n' if addition else ('--- a/'+name+'\n').encode()) and
                header[2] == ('+++ b/'+name+'\n').encode(), 'patch path header mismatch')
        hunks = []
        while pos < len(group):
            m = re.fullmatch(rb'@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@[^\n]*\n', group[pos])
            require(m is not None, 'invalid hunk')
            start, count, new_start, new_count = (
                int(m[1]), int(m[2] or b'1'), int(m[3]), int(m[4] or b'1'))
            pos += 1
            operations = []
            while pos < len(group) and not group[pos].startswith(b'@@ '):
                line = group[pos]
                if line == b'\\ No newline at end of file\n':
                    require(bool(operations) and operations[-1][1].endswith(b'\n'), 'bad newline marker')
                    tag, value = operations[-1]
                    operations[-1] = (tag, value[:-1])
                else:
                    require(line[:1] in (b' ', b'+', b'-'), 'non-text patch operation')
                    operations.append((line[:1], line[1:]))
                pos += 1
            require(sum(tag != b'+' for tag, _ in operations) == count and
                    sum(tag != b'-' for tag, _ in operations) == new_count, 'hunk count mismatch')
            hunks.append((start, count, new_start, new_count, operations))
        require(bool(hunks), 'empty patch')
        result.append(dict(path=name, old=old, new=new, mode=mode, hunks=hunks))
    require(len({p['path'] for p in result}) == len(result), 'duplicate patch path')
    return result


def blob_id(data):
    return hashlib.sha1(('blob %d\0' % len(data)).encode()+data).hexdigest()


def apply_text(before, patch):
    require(blob_id(before) == patch['old'] or
            patch['old'] == '0'*40 and before == b'', 'patch preimage mismatch')
    lines = before.splitlines(keepends=True)
    output = []
    cursor = 0
    for start, count, new_start, new_count, ops in patch['hunks']:
        at = start-1 if count else start
        target_at = new_start-1 if new_count else new_start
        require(cursor <= at <= len(lines), 'hunk range mismatch')
        output.extend(lines[cursor:at])
        require(len(output) == target_at, 'new hunk anchor mismatch')
        cursor = at
        for tag, value in ops:
            if tag in (b' ', b'-'):
                require(cursor < len(lines) and lines[cursor] == value, 'patch context mismatch')
                cursor += 1
            if tag in (b' ', b'+'):
                output.append(value)
    output.extend(lines[cursor:])
    after = b''.join(output)
    require(blob_id(after) == patch['new'], 'patch postimage mismatch')
    return after


def free(path):
    s = os.statvfs(path)
    return s.f_bavail*s.f_frsize


def space_guard(shm_reserve=0):
    # This helper writes only its new SHM destination, not the root filesystem.
    # Check the requested allocation; fixed historical free-space floors are not policy.
    require(type(shm_reserve) is int and shm_reserve >= 0, 'invalid SHM reservation')
    require(free('/dev/shm') >= shm_reserve, 'SHM allocation unavailable')


def list_files(root):
    found = {}
    for directory, dirs, files in os.walk(root, followlinks=False):
        for name in dirs:
            require(stat.S_ISDIR(os.lstat(Path(directory)/name).st_mode), 'linked directory')
        for name in files:
            p = Path(directory)/name
            require(stat.S_ISREG(os.lstat(p).st_mode), 'nonregular destination entry')
            found[p.relative_to(root).as_posix()] = p
    return found


def usage(root):
    total = os.lstat(root).st_blocks*512
    for directory, dirs, files in os.walk(root, followlinks=False):
        for name in dirs+files:
            s = os.lstat(Path(directory)/name)
            require(not stat.S_ISLNK(s.st_mode), 'linked destination entry')
            total += s.st_blocks*512
    return total


class Destination:
    def __init__(self, root, cap=DEST_CAP, guard=space_guard):
        self.root, self.cap, self.guard = Path(root), cap, guard
        self.guard(cap)
        require(not os.path.lexists(self.root), 'destination exists')
        # Require caller-created parent; no writes to ancestor/source trees.
        parent = self.root.parent.resolve(strict=True)
        require(str(parent) == str(self.root.parent), 'destination ancestor alias')
        require(parent == Path('/dev/shm') or Path('/dev/shm') in parent.parents, 'destination must be in SHM')
        self.root.mkdir(mode=0o700)
        self.charge = usage(self.root)

    def reserve(self, amount):
        self.guard(amount)
        require(self.charge+amount <= self.cap, 'destination allocation cap')

    def directories(self, name):
        current = self.root
        for part in PurePosixPath(name).parts[:-1]:
            current /= part
            if not current.exists():
                self.reserve(4096)
                current.mkdir(mode=0o755)
                self.charge += 4096
            require(current.is_dir() and not current.is_symlink(), 'destination directory changed')

    def write(self, name, chunks, size, mode, replace=False):
        safe_name(name)
        self.directories(name)
        allocated = ((size+4095)//4096)*4096
        self.reserve(allocated+4096)  # directory growth allowance
        path = self.root/name
        old_allocation = os.lstat(path).st_blocks*512 if replace else 0
        temp = path.with_name(path.name+'.alldoc-new') if replace else path
        fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        written = 0
        try:
            for block in chunks:
                self.guard()
                written += len(block)
                require(written <= size, 'write exceeds source size')
                view = memoryview(block)
                while view:
                    n = os.write(fd, view)
                    require(n > 0, 'short write')
                    view = view[n:]
            require(written == size, 'short source stream')
            os.fchmod(fd, 0o755 if mode == '100755' else 0o644)
            os.fsync(fd)
        finally:
            os.close(fd)
        self.charge += allocated+4096
        if replace:
            os.replace(temp, path)
            self.charge -= old_allocation
        # Refresh actual allocation after each complete file, including parent metadata.
        self.charge = usage(self.root)
        require(self.charge <= self.cap, 'destination allocation cap after write')


class Objects:
    """One read-only Git producer, synchronously settled on success or failure."""
    def __init__(self, source):
        self.p = subprocess.Popen(git_args(source, 'cat-file', '--batch'),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=GIT_ENV)

    def chunks(self, oid, size):
        self.p.stdin.write((oid+'\n').encode())
        self.p.stdin.flush()
        header = self.p.stdout.readline(256)
        require(header == ('%s blob %d\n' % (oid, size)).encode(), 'missing/wrong local blob')
        remaining = size
        h = hashlib.sha1(('blob %d\0' % size).encode())
        while remaining:
            b = self.p.stdout.read(min(CHUNK, remaining))
            require(bool(b), 'short Git blob')
            remaining -= len(b)
            h.update(b)
            yield b
        require(self.p.stdout.read(1) == b'\n' and h.hexdigest() == oid, 'Git blob mismatch')

    def close(self, failed=False):
        first = None
        try:
            self.p.stdin.close()
        except BaseException as e:
            first = e
        if failed and self.p.poll() is None:
            self.p.terminate()
        code = self.p.wait()
        self.p.stdout.close()
        if first:
            raise first
        require(failed or code == 0, 'local blob producer failed')

    def __enter__(self):
        return self

    def __exit__(self, typ, error, tb):
        try:
            self.close(failed=error is not None)
        except BaseException as closing:
            if error is None:
                raise
            error.add_note('producer close: '+repr(closing))
        return False


def build_membership(names):
    return set(EXPLICIT) | ({GENERATOR} if GENERATOR in names else set()) | {
        name for name in names if any(name.startswith(root+'/') for root in DIRECTORIES)}


def verify(root, pin, expected):
    files = list_files(root)
    require(set(files) == set(expected), 'destination file membership mismatch')
    require(build_membership(files) == set(pin['files']), 'exact build membership mismatch')
    checks = {}
    for name, path in files.items():
        safe_name(name)
        actual = digest_file(path)
        require(actual['mode'] == expected[name]['mode'] and
                actual['blob'] == expected[name]['blob'], 'source blob/mode mismatch: '+name)
        checks[name] = actual
    for group in ('files', 'notice_sources'):
        for name, sha in pin[group].items():
            require(name in checks and checks[name]['sha256'] == sha, group+' SHA mismatch: '+name)
    require(checks[EXCLUDED]['sha256'] == EXCLUDED_BASE_SHA, 'excluded documentation changed')
    return dict(buildInputs=len(pin['files']), attributionInputs=len(pin['notice_sources']),
                distinctPinnedInputs=len(set(pin['files']) | set(pin['notice_sources'])),
                allSourceFiles=len(files))


def load_public_update(pin_path, entries):
    """Exact public files remain a separate layer, never part of AllDoc's69 overlay."""
    layer_path = Path(pin_path).parent / PUBLIC_UPDATE_MANIFEST
    layer = json.loads(read_bound(layer_path, PUBLIC_UPDATE_SHA, 65536))
    require(layer['schema'] == 1 and layer['kind'] == 'immutable-public-six-file-update' and
            layer['baseCommit'] == BASE and layer['baseTree'] == BASE_TREE and
            layer['publishedCommit'] == PUBLISHED_COMMIT and layer['publishedTree'] == PUBLISHED_TREE and
            layer['overlayDisjoint'] is True, 'wrong public update provenance')
    require(tuple(row['path'] for row in layer['files']) == PUBLIC_UPDATE_NAMES,
            'exact six public update paths required')
    updated, payloads = {name:dict(row) for name,row in entries.items()}, {}
    for row in layer['files']:
        name = safe_name(row['path'])
        require(row['file'] == name, 'public payload path differs')
        before, current = row['before'], entries.get(name)
        require((before is None and current is None) or
                before is not None and current is not None and
                all(before[k] == current[k] for k in ('mode','blob','bytes')), 'public update preimage differs')
        after = row['after']
        require(after['mode'] == '100644', 'public update mode differs')
        data = read_bound(layer_path.parent / name, after['sha256'], 2*1024**2)
        require(len(data) == after['bytes'] and blob_id(data) == after['blob'], 'public update bytes differ')
        updated[name] = {k:after[k] for k in ('mode','blob','bytes')}
        payloads[name] = data
    require(projection_tree(updated) == PUBLISHED_TREE, 'published public tree differs')
    return updated, payloads


def load_bound_inputs(pin_path, patch_path):
    """Check the exact reviewed manifest and code delta before reading base objects."""
    require(isinstance(TARGET,str) and re.fullmatch('[0-9a-f]{40}',TARGET) and
            isinstance(TARGET_TREE,str) and re.fullmatch('[0-9a-f]{40}',TARGET_TREE) and
            isinstance(PIN_SHA,str) and re.fullmatch('[0-9a-f]{64}',PIN_SHA) and
            isinstance(EXCLUDED_TARGET_BLOB,str) and re.fullmatch('[0-9a-f]{40}',EXCLUDED_TARGET_BLOB) and
            type(BUILD_INPUT_COUNT) is int and BUILD_INPUT_COUNT>0,'Actual merge/manifest binding is pending')
    pin_data = read_bound(pin_path, PIN_SHA, 1024*1024)
    patch_data = read_bound(patch_path, PATCH_SHA, 1024*1024)
    pin = json.loads(pin_data)
    require(pin['schema'] == 1 and pin['base_commit'] == TARGET and pin['source_tree'] == TARGET_TREE and
            len(pin['files']) == BUILD_INPUT_COUNT and len(pin['notice_sources']) == 26, 'wrong source pin')
    require(pin['upstream_commit'] == PUBLISHED_COMMIT and
            pin['bootstrap']['public_base_commit'] == BASE and pin['bootstrap']['public_base_tree'] == BASE_TREE and
            pin['source_projection']['publicCommit'] == PUBLISHED_COMMIT and pin['source_projection']['publicTree'] == PUBLISHED_TREE and
            pin['source_projection']['tree'] == PROJECTION_TREE and pin['source_projection']['commit'] is None and
            pin['source_projection']['sourceFileCount'] == SOURCE_FILE_COUNT and
            pin['source_projection']['commitAncestryClaim'] is False and
            pin['source_projection']['overlayCommitProvenance'] == TARGET and
            pin['source_projection']['overlayTreeProvenance'] == TARGET_TREE and
            pin['source_projection']['overlayPatchSha256'] == PATCH_SHA, 'wrong source projection binding')
    require(pin['bootstrap']['mode'] == 'local-public-source-update-patch' and
            pin['bootstrap']['public_update'] == dict(manifest=PUBLIC_UPDATE_MANIFEST, sha256=PUBLIC_UPDATE_SHA,
                commit=PUBLISHED_COMMIT, tree=PUBLISHED_TREE), 'wrong public update binding')
    attribution.validate(pin)
    for name in set(pin['files']) | set(pin['notice_sources']):
        safe_name(name)
    patches = parse_patch(patch_data)
    require(len(patches) == 71 and all(p['path'] in pin['files'] and p['path'] not in PUBLIC_UPDATE_NAMES for p in patches), 'code71 scope/public overlap')
    return pin, patches


def reconstruct(source, destination, pin_path, patch_path, retained_destinations=()):
    source = Path(source).resolve(strict=True)
    destination = Path(destination)
    require(destination.is_absolute() and '..' not in destination.parts, 'absolute destination required')
    require(source != destination and source not in destination.parents, 'destination inside source')
    pin, patches = load_bound_inputs(pin_path, patch_path)
    require(git_read(source, 'rev-parse', BASE+'^{tree}').decode().strip() == BASE_TREE, 'wrong public base')
    raw = git_read(source, 'ls-tree', '-rlz', '--full-tree', BASE)
    entries = parse_tree(raw)
    require(entries and RECEIPT not in entries, 'base source inventory')
    published_entries, public_payloads = load_public_update(pin_path, entries)
    historical_raw = git_read(source, 'ls-tree', '-rlz', '--full-tree',
        attribution.HISTORICAL_COMMIT, '--', *sorted(attribution.HISTORICAL_NAMES))
    historical = attribution.historical_entries(pin, published_entries, parse_tree(historical_raw))
    expected = {name: dict(e) for name, e in published_entries.items()}
    expected.update(historical)
    for p in patches:
        require(p['path'] not in attribution.HISTORICAL_NAMES,'Historical attribution is not a code patch')
        previous = published_entries.get(p['path'])
        require((previous is None and p['old'] == '0'*40) or previous is not None and
                previous['blob'] == p['old'] and previous['mode'] == p['mode'], 'patch/base mismatch')
        expected[p['path']] = dict(blob=p['new'], mode=p['mode'])
    require(build_membership(expected) == set(pin['files']), 'base/patch build membership mismatch')
    require(set(pin['notice_sources']) <= set(expected), 'missing attribution sources')
    require(len(expected) == SOURCE_FILE_COUNT, 'full source membership count mismatch')
    require(projection_tree(expected) == PROJECTION_TREE, 'source projection tree mismatch')
    retained = [Path(p).resolve(strict=True) for p in retained_destinations]
    require(len(retained) <= 4 and len(set(retained)) == len(retained), 'retained destination list')
    for old in retained:
        require(Path('/dev/shm') in old.parents and old != destination and
                old not in destination.parents and destination not in old.parents and
                old != source and source not in old.parents, 'retained destination scope')
    retained_bytes = sum(usage(old) for old in retained)
    require(retained_bytes < DEST_CAP, 'retained destinations exhaust allocation cap')
    space_guard(DEST_CAP-retained_bytes)
    dest = Destination(destination, cap=DEST_CAP-retained_bytes)
    with Objects(source) as objects:
        for name, e in entries.items():
            dest.write(name, objects.chunks(e['blob'], e['bytes']), e['bytes'], e['mode'])
        for name, e in historical.items():
            dest.write(name, objects.chunks(e['blob'], e['bytes']), e['bytes'], e['mode'])
    for name, data in public_payloads.items():
        dest.write(name, (data,), len(data), published_entries[name]['mode'], replace=name in entries)
    for p in patches:
        path = destination/p['path']
        if p['old'] == '0'*40:
            before = b''
            require(not os.path.lexists(path), 'added file exists')
        else:
            require(path.stat().st_size <= 2*1024**2, 'changed source file cap')
            before = path.read_bytes()
        after = apply_text(before, p)
        require(hashlib.sha256(after).hexdigest() == pin['files'][p['path']], 'changed pin mismatch')
        dest.write(p['path'], (after,), len(after), p['mode'], replace=p['old'] != '0'*40)
    counts = verify(destination, pin, expected)
    attribution.read_texts(destination, pin)
    require(git_read(source, 'ls-tree', '-rlz', '--full-tree', attribution.HISTORICAL_COMMIT,
            '--', *sorted(attribution.HISTORICAL_NAMES)) == historical_raw,'Historical attribution bookend changed')
    require(git_read(source, 'rev-parse', BASE+'^{tree}').decode().strip() == BASE_TREE and
            git_read(source, 'ls-tree', '-rlz', '--full-tree', BASE) == raw, 'base bookend changed')
    require(load_public_update(pin_path, entries) == (published_entries, public_payloads), 'public layer bookend changed')
    read_bound(pin_path, PIN_SHA, 1024*1024)
    read_bound(patch_path, PATCH_SHA, 1024*1024)
    receipt = dict(state='VERIFIED_BUILD_INPUTS', **counts,
        baseCommit=BASE, baseTree=BASE_TREE, publishedCommit=PUBLISHED_COMMIT, publishedTree=PUBLISHED_TREE,
        publicUpdateManifestSha256=PUBLIC_UPDATE_SHA, publishedUpdatePaths=list(PUBLIC_UPDATE_NAMES),
        acquisitionMode='retained-local884-plus-exact-public-six-file-update', targetCommitProvenance=TARGET,
        targetProvenanceRole="retained-overlay-origin-only",
        sourceProjectionTree=PROJECTION_TREE, sourceProjectionCommit=None,
        sourceProjectionTreeVerified=True,
        fullTargetTreeProvenance=TARGET_TREE, exactFullTreeClaim=False, reconstructedCommitClaim=False,
        omittedDocumentationDelta=EXCLUDED, omittedDocumentationBaseSha256=EXCLUDED_BASE_SHA,
        omittedDocumentationTargetBlob=EXCLUDED_TARGET_BLOB,
        sourcePinSha256=PIN_SHA, codePatchSha256=PATCH_SHA, changedCodePaths=71,
        historicalAttributionCommit=attribution.HISTORICAL_COMMIT,
        historicalAttributionFiles=sorted(historical), historicalAttributionPaths=23,
        currentPublicAttributionFiles=sorted(attribution.CURRENT_NAMES),
        attributionHelperSha256=ATTRIBUTION_HELPER_SHA, attributionOrigins=pin['attribution'],
        sourceDirectory=str(destination), sourceRepositoryReadOnly=str(source),
        gitMetadataCopied=False, metadataFile=RECEIPT, buildOrRuntimeQualification=False,
        sourceAllocatedBytesBeforeReceipt=usage(destination),
        retainedDestinations=[str(p) for p in retained], retainedAllocatedBytes=retained_bytes,
        aggregateDestinationCapBytes=DEST_CAP, resourceLimitsChanged=False,
        peakRssIsInformationalOnly=True,
        childrenPeakRssBytes=resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss*1024,
        sourceProcessPeakRssBytes=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss*1024)
    require(sum(usage(old) for old in retained) == retained_bytes, 'retained allocation changed')
    space_guard()
    data=(json.dumps(receipt,indent=2)+'\n').encode()
    dest.write(RECEIPT, (data,), len(data), '100644')
    fd=os.open(destination,os.O_RDONLY|os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    return receipt


def main():
    root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path,
        help=f'Caller-owned local Git source containing public base {BASE}. Uses Git objects only.')
    parser.add_argument('--destination', required=True, type=Path, help='New absent source directory under /dev/shm.')
    parser.add_argument('--pin', type=Path, default=root/'third_party/native-ui/source.json')
    parser.add_argument('--patch', type=Path, default=root/'third_party/native-ui/patches/alldoc-owned-code67.patch')
    parser.add_argument('--retained-destination', type=Path, action='append', default=[],
        help='Prior failed source directory retained read-only; shares the same aggregate 32 MiB destination cap.')
    args=parser.parse_args()
    result=reconstruct(args.source,args.destination,args.pin,args.patch,args.retained_destination)
    print(json.dumps(result,sort_keys=True))


if __name__ == '__main__':
    try:
        main()
    except Exception as e:
        # Keep a failed new destination for inspection; never delete caller sources.
        print('BOOTSTRAP_FAILED: '+str(e),file=sys.stderr)
        sys.exit(1)
