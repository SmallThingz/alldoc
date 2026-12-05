"""Streamed historical class storage. Import performs no input or filesystem work."""
import gzip
import hashlib
import io
import json
import os
import stat
import tarfile
from contextlib import contextmanager
from pathlib import Path, PurePosixPath

KIND = 'HISTORICAL_CLASS_STORAGE_RECEIPT_V1'
SCOPE = 'historical-standalone-class-lossless-custody'
SLOTS = {'RESULT': 65536, 'TERMINAL': 16384, 'RELEASE': 16384}
CHUNK = 65536
ROOTS = (
    ('OLD_APP', 'full-current-app-compile-source-20261204/full-app-actual-01/classes', 'b5847cab27d851118ce89176446d92759f3f42481fd1a00f8e77935e69a3265d', 2011),
    ('APP_POST_UI_SAVE', 'source-proposals/post-ui71-save-route-full-app-compile-20261205/full-app-actual-01/classes', '242b39bae695a4e32659d0aa6a3f005d3895460f75aba48ddc014a8a98c885da', 2012),
    ('TEST137', 'source-proposals/post-ui71-save-route-full-test-compile-20261205/successor-02-reader-control-label-closure-20261205/full-test-actual-02/classes', '7a5557881f4a71cf1d51f980e0fd3e08175fc3cdfb597bd579c58ac071da4c6c', 669),
)
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')


def need(value, message):
    if not value:
        raise ValueError(message)


def encoded(value):
    return (json.dumps(value, sort_keys=True, separators=(',', ':')) + '\n').encode()


def gen(st):
    return [st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns,
            st.st_uid, st.st_gid, stat.S_IMODE(st.st_mode), st.st_nlink]


def fd_hash(fd):
    h = hashlib.sha256(); size = 0
    while True:
        block = os.pread(fd, CHUNK, size)
        if not block:
            break
        size += len(block); h.update(block)
    return size, h.hexdigest()


def pin(path):
    path = Path(path)
    need(path.is_absolute() and path.resolve(strict=True) == path, 'Nonphysical pin')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        before = os.fstat(fd); need(stat.S_ISREG(before.st_mode), 'Not regular')
        size, digest = fd_hash(fd)
        need(gen(before) == gen(os.fstat(fd)) == gen(path.lstat()) and size == before.st_size,
             'Changed pin generation')
        return dict(path=str(path), bytes=size, sha256=digest)
    finally:
        os.close(fd)


def verify(row):
    need(pin(row['path']) == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Pin differs: ' + row['path'])
    return row


def read(row, cap=8388608):
    path=Path(row['path']);need(path.resolve(strict=True)==path and row['bytes']<=cap,'Physical bounded JSON')
    fd=os.open(path,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        before=os.fstat(fd);need(stat.S_ISREG(before.st_mode),'Regular JSON')
        with os.fdopen(os.dup(fd),'rb') as stream:data=stream.read(cap+1)
        need(gen(before)==gen(os.fstat(fd))==gen(path.lstat()) and len(data)==row['bytes']
             and hashlib.sha256(data).hexdigest()==row['sha256'],'Same-buffer JSON identity')
        return json.loads(data)
    finally:os.close(fd)


def syncdir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def emit(path, value, cap=2097152):
    data = encoded(value); need(len(data) <= cap, 'Record cap')
    path = Path(path); fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, 'wb', closefd=False) as stream:
            stream.write(data); stream.flush(); os.fsync(fd)
    finally:
        os.close(fd)
    syncdir(path.parent)
    return pin(path)


def safe(name):
    p = PurePosixPath(name)
    need(isinstance(name, str) and name and not p.is_absolute() and '\\' not in name
         and all(x not in ('', '.', '..') for x in name.split('/')), 'Unsafe member name')
    return name


def fixed_maps(config):
    need(len(config['maps']) == 3, 'Exactly three maps')
    rows = []
    for item, (role, relative, digest, count) in zip(config['maps'], ROOTS):
        need(item['role'] == role and item['classesRoot'] == str(B / relative)
             and item['result']['sha256'] == digest and item['pointer'] == '/output/files'
             and item['count'] == count, 'Fixed scope differs')
        result = read(item['result']); files = result['output']['files']
        need(len(files) == count and result['guardsMatch'] and result['errors'] == [], 'Original output proof')
        collection = read(item['collection'])
        need(collection['actualToolExitCode'] == collection['compilerExitCode'] == 0
             and collection['result'] == item['result'] and collection['guardsMatch'], 'Original collection')
        for key, value in item['originalRecords'].items():
            verify(value)
            if key in ('terminal', 'release'):
                record = read(value)
                need(record['result'] == item['result'], 'Original lifecycle result')
                if key == 'terminal':
                    need(record['exitCode'] == 0, 'Original terminal')
                else:
                    need(record['released'] is True, 'Original release')
        for name, row in sorted(files.items()):
            safe(name)
            need(row['path'] == str(Path(item['classesRoot']) / name), 'Original relative path differs')
            rows.append(dict(role=role, name=name, archiveName=role + '/' + name,
                             path=row['path'], bytes=row['bytes'], sha256=row['sha256']))
    need(len(rows) == 4692 and len({r['path'] for r in rows}) == 4692, 'Complete unique scope')
    return rows


def snapshot(config):
    rows = fixed_maps(config); frozen = read(config['recordedCAS'])
    protected = {r['pin']['path'] for r in frozen['pins']}
    ids = {tuple(r['generation'][:2]) for r in frozen['pins']}
    directories = []; seen = set()
    for item in config['maps']:
        root = Path(item['classesRoot']); need(root.resolve(strict=True) == root, 'Class root alias')
        wanted = {r['path'] for r in rows if r['role'] == item['role']}
        actual = set()
        for p in [root] + sorted(root.rglob('*')):
            st = p.lstat()
            if stat.S_ISDIR(st.st_mode):
                need(st.st_uid == st.st_gid == 1000, 'Directory owner')
                directories.append(dict(path=str(p), generation=gen(st), atimeNs=st.st_atime_ns))
            else:
                need(stat.S_ISREG(st.st_mode), 'Class tree alias/nonregular')
                actual.add(str(p))
        need(actual == wanted, 'Exact class membership changed')
    for row in rows:
        p = Path(row['path']); st = p.lstat(); pair = (st.st_dev, st.st_ino)
        need(stat.S_ISREG(st.st_mode) and st.st_uid == st.st_gid == 1000 and st.st_nlink == 1
             and st.st_size == row['bytes'] and str(p) not in protected and pair not in ids
             and pair not in seen, 'Ownership, alias, frozen intersection or length')
        seen.add(pair); row.update(generation=gen(st), atimeNs=st.st_atime_ns, allocatedBytes=st.st_blocks * 512)
    return dict(kind='FIXED_CLASS_MEMBER_MANIFEST_V1', member_maps=[{k: x[k] for k in
                ('result', 'pointer', 'classesRoot', 'count')} for x in config['maps']],
                files=rows, directories=directories)


def header(name, size):
    item = tarfile.TarInfo(safe(name)); item.size = size; item.mode = 0o600
    item.uid = item.gid = 1000; item.mtime = 0
    return item


def tar_bound(manifest):
    raw = encoded(manifest)
    sizes = [('MANIFEST.json', len(raw))] + [(x['archiveName'], x['bytes']) for x in manifest['files']]
    total = sum(len(header(n, z).tobuf(format=tarfile.PAX_FORMAT)) + ((z + 511) // 512) * 512
                for n, z in sizes) + 1024
    return ((total + 10239) // 10240) * 10240


def gzip_bound(n):
    # Conservative generic DEFLATE bound, plus far more than the fixed empty-name gzip wrapper.
    return n + (n + 7) // 8 + (n + 63) // 64 + 65536


class CappedSink:
    def __init__(self, stream, cap):
        self.stream = stream; self.cap = cap; self.written = 0

    def write(self, data):
        need(len(data) <= self.cap - self.written, 'Archive byte cap')
        n = self.stream.write(data); need(n == len(data), 'Short archive write')
        self.written += n; return n

    def flush(self):
        self.stream.flush()


class CountedReader:
    def __init__(self, stream):
        self.stream = stream; self.count = 0

    def read(self, size=-1):
        data = self.stream.read(size); self.count += len(data); return data


def raw_fd(row):
    fd = os.open(row['path'], os.O_RDONLY | os.O_NOFOLLOW)
    try:
        need(gen(os.fstat(fd)) == gen(Path(row['path']).lstat()) == row['generation'], 'Raw generation changed')
        return fd
    except BaseException:
        os.close(fd); raise


@contextmanager
def raw_parent_fds(row):
    fd = raw_fd(row)
    parentfd = None
    try:
        parentfd = os.open(Path(row['path']).parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        yield fd, parentfd
    finally:
        try:
            if parentfd is not None:
                os.close(parentfd)
        finally:
            os.close(fd)


def build_archive(path, manifest, cap):
    raw = encoded(manifest)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, 'wb', closefd=False) as out:
            sink = CappedSink(out, cap)
            with gzip.GzipFile(filename='', mode='wb', fileobj=sink, compresslevel=6, mtime=0) as gz:
                with tarfile.open(fileobj=gz, mode='w|', format=tarfile.PAX_FORMAT) as archive:
                    archive.addfile(header('MANIFEST.json', len(raw)), io.BytesIO(raw))
                    for row in manifest['files']:
                        rawfd = raw_fd(row)
                        try:
                            with os.fdopen(os.dup(rawfd), 'rb') as stream:
                                archive.addfile(header(row['archiveName'], row['bytes']), stream)
                            need(gen(os.fstat(rawfd)) == row['generation'], 'Raw changed during encode')
                        finally:
                            os.close(rawfd)
            out.flush(); os.fsync(fd)
    finally:
        os.close(fd)
    syncdir(Path(path).parent)
    return pin(path)


def keeper_check(fd, row, generation):
    need(gen(os.fstat(fd)) == gen(Path(row['path']).lstat()) == generation, 'Held keeper generation changed')


def tree_state(manifest, absent):
    directories = {x['path'] for x in manifest['directories']}
    expected = set() if absent else {x['path'] for x in manifest['files']}
    found = set(); seen_dirs = set()
    for item in manifest['member_maps']:
        root = Path(item['classesRoot'])
        need(root.resolve(strict=True) == root, 'Historical root must remain physical')
        for path in [root] + list(root.rglob('*')):
            st = path.lstat()
            need(st.st_uid == st.st_gid == 1000, 'Historical tree owner changed')
            if stat.S_ISDIR(st.st_mode):
                seen_dirs.add(str(path))
            else:
                need(stat.S_ISREG(st.st_mode) and st.st_nlink == 1, 'Historical tree alias/nonregular')
                found.add(str(path))
    need(found == expected and seen_dirs == directories, 'Exact historical raw/absence membership differs')
    return True


def restored_metadata(manifest, require_atime=False):
    """Metadata-only: no directory listing or payload reads after final time writes."""
    for row, directory in [(x, False) for x in manifest['files']] + [(x, True) for x in manifest['directories']]:
        path = Path(row['path']); st = path.lstat(); old = row['generation']
        need(path.resolve(strict=True) == path
             and (stat.S_ISDIR(st.st_mode) if directory else stat.S_ISREG(st.st_mode) and st.st_nlink == 1)
             and (st.st_uid, st.st_gid, stat.S_IMODE(st.st_mode), st.st_mtime_ns) ==
                 (old[5], old[6], old[7], old[3]), 'Restored file/directory metadata differs')
        if not directory:
            need(st.st_size == row['bytes'], 'Restored file size differs')
        if require_atime:
            need(st.st_atime_ns == row['atimeNs'], 'Final restored access time differs')
    return True


def validate_restored_state(manifest):
    tree_state(manifest, False)
    for row in manifest['files']:
        verify(row)
    # Qualification reads may update atime; inode/ctime are deliberately not historical identity.
    return restored_metadata(manifest)


def finish_restore(manifest):
    # Complete all membership and payload reads BEFORE the final file/directory time writes.
    tree_state(manifest, False)
    for row in manifest['files']:
        verify(row)
    for row, directory in [(x, False) for x in manifest['files']] + [(x, True) for x in reversed(manifest['directories'])]:
        path = Path(row['path'])
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | (os.O_DIRECTORY if directory else 0))
        try:
            st = os.fstat(fd)
            need(path.resolve(strict=True) == path and gen(st) == gen(path.lstat())
                 and (stat.S_ISDIR(st.st_mode) if directory else stat.S_ISREG(st.st_mode) and st.st_nlink == 1)
                 and (st.st_uid, st.st_gid) == tuple(row['generation'][5:7]), 'Final restore FD/name/owner')
            os.fchmod(fd, row['generation'][7])
            os.utime(fd, ns=(row['atimeNs'], row['generation'][3]))
            need(gen(os.fstat(fd)) == gen(path.lstat()), 'Final restore timestamp FD/name CAS')
            os.fsync(fd)
        finally:
            os.close(fd)
    # This check performs only lstat/resolve, never rglob/readdir or a file-content read.
    return restored_metadata(manifest, require_atime=True)


def validate_history_raw_state(manifest, require_retired=True, restore_verified=False):
    absent = all(not os.path.lexists(x['path']) for x in manifest['files'])
    if absent:
        tree_state(manifest, True)
    else:
        need(not require_retired and restore_verified, 'Whole restored closure required for raw state')
        validate_restored_state(manifest)
    return absent


def verify_archive(archive_pin, manifest, callback=None, held_fd=None):
    owned = held_fd is None
    fd = os.open(archive_pin['path'], os.O_RDONLY | os.O_NOFOLLOW) if owned else held_fd
    try:
        generation = gen(os.fstat(fd)); keeper_check(fd, archive_pin, generation)
        need(fd_hash(fd) == (archive_pin['bytes'], archive_pin['sha256']), 'Keeper whole SHA differs')
        with os.fdopen(os.dup(fd), 'rb') as compressed:
            compressed.seek(0)
            with gzip.GzipFile(fileobj=compressed, mode='rb') as gz:
                counted = CountedReader(gz)
                with tarfile.open(fileobj=counted, mode='r|') as archive:
                    members = iter(archive); first = next(members, None)
                    need(first is not None and first.name == 'MANIFEST.json' and first.isfile()
                         and first.mode == 0o600 and first.uid == first.gid == 1000 and first.mtime == 0
                         and not first.pax_headers, 'Manifest member first/metadata')
                    raw = encoded(manifest); need(first.size == len(raw), 'Manifest length')
                    need(archive.extractfile(first).read() == raw, 'Manifest bytes')
                    for row in manifest['files']:
                        item = next(members, None)
                        need(item is not None and item.name == row['archiveName'] and item.isfile()
                             and not item.issparse() and item.size == row['bytes'] and item.mode == 0o600
                             and item.uid == item.gid == 1000 and item.mtime == 0
                             and set(item.pax_headers) <= {'path'}, 'Archive member identity/type/metadata')
                        payload = archive.extractfile(item)
                        h = hashlib.sha256(); size = 0
                        def blocks():
                            nonlocal size
                            while True:
                                data = payload.read(CHUNK)
                                if not data:
                                    break
                                h.update(data); size += len(data); yield data
                        if callback is None:
                            for unused in blocks():
                                pass
                        else:
                            callback(row, blocks(), fd, generation)
                        need(size == row['bytes'] and h.hexdigest() == row['sha256'], 'Full member SHA/EOF')
                    # Do not ask TarFile.next to swallow a terminator or invalid header.
                    # Read through the SAME live tar stream so its read-ahead buffer is checked too.
                    position = archive.fileobj.tell(); padding = 0
                    need(position <= archive.offset, 'Unexpected tar stream position')
                    while True:
                        tail = archive.fileobj.read(CHUNK)
                        if not tail:
                            break
                        padding += len(tail)
                        need(not any(tail), 'Nonpadding trailing tar data')
                    need(padding >= archive.offset - position + 1024, 'Both tar terminators required')
                    need(position + padding == counted.count == tar_bound(manifest), 'Whole decoded tar EOF/length')
        keeper_check(fd, archive_pin, generation)
        need(fd_hash(fd) == (archive_pin['bytes'], archive_pin['sha256']), 'Keeper changed after decode')
        return dict(completeEOF=True, members=len(manifest['files']), decodedBytes=tar_bound(manifest))
    finally:
        if owned:
            os.close(fd)


def compare_raw(row, blocks, keeperfd, keepergen):
    fd = raw_fd(row)
    try:
        h = hashlib.sha256(); total = 0
        for data in blocks:
            actual = os.read(fd, len(data)); need(actual == data, 'Independent raw/archive byte comparison')
            h.update(actual); total += len(actual)
        need(not os.read(fd, 1) and (total, h.hexdigest()) == (row['bytes'], row['sha256']), 'Raw full EOF/SHA')
        need(gen(os.fstat(fd)) == gen(Path(row['path']).lstat()) == row['generation'], 'Raw changed after compare')
    finally:
        os.close(fd)


def frame_read(row):
    verify(row); raw = Path(row['path']).read_bytes(); need(len(raw) in SLOTS.values(), 'Frame physical size')
    size = int.from_bytes(raw[:8], 'big')
    need(0 < size <= len(raw) - 40 and hashlib.sha256(raw[40:40+size]).digest() == raw[8:40]
         and not any(raw[40+size:]), 'Frame checksum/length/padding')
    value = json.loads(raw[40:40+size]); need(value.get('status') != 'RESERVED', 'Unwritten frame')
    return value


def pointer(value, path):
    need(isinstance(path, str) and path.startswith('/'), 'Explicit actual collection pointer')
    for part in path[1:].split('/'):
        part = part.replace('~1', '/').replace('~0', '~')
        value = value[int(part)] if isinstance(value, list) else value[part]
    return value


def closed(lifecycle, mode):
    result = frame_read(lifecycle['result']); terminal = frame_read(lifecycle['terminal']); release = frame_read(lifecycle['release'])
    need(result['status'] == mode + '_CLOSED0' and result['mode'] == mode and result['errors'] == []
         and terminal['exitCode'] == 0 and terminal['result'] == lifecycle['result']
         and terminal['mode'] == release['mode'] == mode
         and release['released'] is True and release['fdClosed'] is True and release['errors'] == []
         and release['result'] == lifecycle['result'] and release['terminal'] == lifecycle['terminal']
         and result['pid'] == terminal['pid'] == release['pid'], 'Independent closed lifecycle joins')
    expected = dict(driverPid=result['pid'], exitCode=0, mode=mode, result=lifecycle['result'],
                    terminal=lifecycle['terminal'], release=lifecycle['release'])
    record = read(lifecycle['collection']); mapping = lifecycle['mapping']
    need(set(mapping) == set(expected), 'Exact collection mapping keys')
    for key, value in expected.items():
        need(pointer(record, mapping[key]) == value, 'Original collection differs: ' + key)
    return result


def receipt_authorities(receipt):
    source = read(receipt['source']); council = read(receipt['council'])
    need(council['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY') and council['findings'] == []
         and council['scope'] == SCOPE and council['sourceManifest'] == receipt['source'], 'Producer Source council')
    files = source['files']; need(receipt['inputs'] in files, 'Inputs not in producer Source')
    need(pin(Path(__file__)) in files, 'Verifier not the authenticated implementation')
    for row in files:
        verify(row)
    return read(receipt['inputs'])


def verify_history_storage(receipt_pin, required_member_maps, require_retired=True):
    receipt = read(receipt_pin); need(receipt['kind'] == KIND, 'Typed storage receipt required')
    config = receipt_authorities(receipt); original = fixed_maps(config)
    expected_maps = [{k: x[k] for k in ('result', 'pointer', 'classesRoot', 'count')} for x in config['maps']]
    need(required_member_maps and all(x in expected_maps for x in required_member_maps)
         and len({x['classesRoot'] for x in required_member_maps}) == len(required_member_maps), 'Exact required map subset')
    custody = closed(receipt['custody'], 'CUSTODY'); retire = closed(receipt['retire'], 'RETIRE')
    need(custody['source'] == retire['source'] == receipt['source'] and custody['archive'] == retire['archive'] == receipt['archive']
         and custody['manifest'] == retire['manifest'] == receipt['manifest'] and retire['removed'] == 4692,
         'Custody/retirement/archive Source identity differs')
    manifest = read(receipt['manifest']); need(manifest['member_maps'] == expected_maps, 'Manifest map identity')
    need([{k: x[k] for k in ('role', 'name', 'archiveName', 'path', 'bytes', 'sha256')} for x in manifest['files']] == original,
         'Every original member must be preserved')
    verify_archive(receipt['archive'], manifest)
    absent = all(not os.path.lexists(x['path']) for x in original)
    restored_verified = False
    if not require_retired and not absent:
        need(receipt.get('restore') is not None, 'Restored raw state needs actual restore closure')
        restored = closed(receipt['restore'], 'RESTORE')
        need(restored['source'] == receipt['source'] and restored['archive'] == receipt['archive']
             and restored['manifest'] == receipt['manifest'] and restored['created'] == 4692,
             'Whole restore lifecycle differs')
        restored_verified = True
    absent = validate_history_raw_state(manifest, require_retired, restored_verified)
    rows = [receipt_pin, receipt['source'], receipt['council'], receipt['inputs'], receipt['archive'], receipt['manifest']]
    for life in (receipt['custody'], receipt['retire']):
        rows += [life[k] for k in ('result', 'terminal', 'release', 'collection')]
    if receipt.get('restore') is not None:
        closed(receipt['restore'], 'RESTORE')
        rows += [receipt['restore'][k] for k in ('result','terminal','release','collection')]
    for item in config['maps']:
        rows += list(item['originalRecords'].values()) + [item['collection']]
    for row in rows:
        verify(row)
    unique={}
    for row in rows:
        need(row['path'] not in unique or unique[row['path']]==row,'Conflicting returned pin')
        unique[row['path']]=row
    return dict(kind='VERIFIED_HISTORICAL_CLASS_STORAGE', rows=list(unique.values()), member_maps=expected_maps,
                archive=receipt['archive'], manifest=receipt['manifest'], source=receipt['source'],
                council=receipt['council'], custody=receipt['custody'], retire=receipt['retire'],
                restore=receipt.get('restore'),inputs=receipt['inputs'],legacyRestoreRequired=True,
                rawAbsent=absent, memberCount=4692)


def create_receipt(path, source, council, inputs, custody, retire, restore=None):
    c = closed(custody, 'CUSTODY'); q = closed(retire, 'RETIRE')
    need(c['source'] == q['source'] == source and c['archive'] == q['archive']
         and c['manifest'] == q['manifest'], 'Receipt lifecycle association')
    value = dict(kind=KIND, source=source, council=council, inputs=inputs,
                 archive=c['archive'], manifest=c['manifest'], custody=custody, retire=retire,
                 legacyRestoreRequired=True)
    if restore is not None:
        restored = closed(restore, 'RESTORE')
        need(restored['source'] == source and restored['archive'] == c['archive']
             and restored['manifest'] == c['manifest'] and restored['created'] == 4692,
             'Restore source/custody association')
        value['restore'] = restore
    config=receipt_authorities(value)
    manifest=read(c['manifest'])
    expected=fixed_maps(config)
    need([{k:x[k] for k in ('role','name','archiveName','path','bytes','sha256')}
          for x in manifest['files']]==expected,'Receipt original member map')
    verify_archive(c['archive'],manifest)
    if restore is None:
        tree_state(manifest, True)
    else:
        validate_restored_state(manifest)
    path=Path(path)
    need(path.parent.resolve(strict=True)==path.parent and
         path.is_relative_to(Path(config['bulkRoot'])),'Receipt must stay in dedicated B bulk')
    return emit(path, value)
