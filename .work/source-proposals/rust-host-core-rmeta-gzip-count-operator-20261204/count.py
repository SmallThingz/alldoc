"""One bounded gzip COUNT_ONLY pass. No frame, unlink, native execution, or install."""
import sys
sys.dont_write_bytecode = True
import argparse
import ast
import datetime
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import stat
import time
import traceback

HERE = Path(__file__).resolve().parent


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size,
        allocatedBytes=s.st_blocks*512, mode=stat.S_IMODE(s.st_mode),
        uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
        mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns)


def pin(path):
    p = Path(path)
    require(p.resolve(strict=True) == p, 'Physical input required')
    with os.fdopen(os.open(p, os.O_RDONLY|os.O_NOFOLLOW), 'rb') as stream:
        before = os.fstat(stream.fileno())
        require(stat.S_ISREG(before.st_mode), 'Regular input required')
        sha = hashlib.file_digest(stream, 'sha256').hexdigest()
        require(identity(before) == identity(os.fstat(stream.fileno())) == identity(p.lstat()),
                'Input changed during pin read')
    return dict(path=str(p), bytes=before.st_size, sha256=sha)


def verify(row):
    actual = pin(row['path'])
    require(actual == row, 'Exact input pin differs: '+row['path'])
    return actual


def read(row):
    verify(row)
    raw = Path(row['path']).read_bytes()
    require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256']
            and pin(row['path']) == row, 'JSON parse generation differs')
    return json.loads(raw)


def directory(path):
    p = Path(path)
    require(p.resolve(strict=True) == p, 'Physical directory required')
    s = p.lstat()
    require(stat.S_ISDIR(s.st_mode) and s.st_uid == os.getuid(), 'Owned directory required')
    return dict(path=str(p), dev=s.st_dev, inode=s.st_ino, mode=stat.S_IMODE(s.st_mode),
                uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink)


def syncdir(path):
    fd = os.open(path, os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def lock_generation(fd, b):
    p = Path(b['lock'])
    require(p.resolve(strict=True) == p, 'Physical shared lock required')
    a, z = os.fstat(fd), p.lstat()
    require(stat.S_ISREG(a.st_mode) and stat.S_ISREG(z.st_mode)
            and a.st_nlink == z.st_nlink == 1 and a.st_uid == z.st_uid == 1000
            and (a.st_dev, a.st_ino) == (z.st_dev, z.st_ino) == (26, 952175),
            'Shared lock FD/name generation differs; never create a replacement')
    return dict(path=str(p), dev=a.st_dev, inode=a.st_ino, nlink=1)


def toolchain_metadata(root):
    """Metadata only for unselected payloads; no binary opens, hashing or imports."""
    root = Path(root)
    rows = []
    for folder, children, names in os.walk(root, followlinks=False):
        children.sort()
        p = Path(folder)
        rows.append(dict(relative=p.relative_to(root).as_posix(), kind='dir', value=directory(p)))
        for name in sorted(names):
            q = p/name
            s = q.lstat()
            require(stat.S_ISREG(s.st_mode) and q.resolve(strict=True) == q,
                    'Toolchain metadata member type/path changed')
            rows.append(dict(relative=q.relative_to(root).as_posix(), kind='file', value=identity(s)))
    raw = json.dumps(rows, sort_keys=True, separators=(',', ':')).encode()
    return dict(files=sum(r['kind']=='file' for r in rows),
                directories=sum(r['kind']=='dir' for r in rows),
                metadataSha256=hashlib.sha256(raw).hexdigest())


class CountingSink:
    def __init__(self, cap):
        self.cap = cap
        self.count = 0

    def write(self, data):
        require(self.count + len(data) <= self.cap,
                'Count-only gzip cap exceeded; original stays; no automatic retry')
        self.count += len(data)
        return len(data)

    def tell(self):
        return self.count

    def flush(self):
        pass


def main(args):
    sp = pin(HERE/'PINS.json')
    require(sp['sha256'] == args.source_sha256, 'Exact count Source required')
    source = read(sp)
    for row in source['files']:
        verify(row)
    b = read(source['bindings'])
    parent_pin = b['parentIdeaPins']
    parent = read(parent_pin)
    for row in parent['files']:
        verify(row)
    parent_source = read(parent['source'])
    selected = read(parent_source['selected'])
    require(b['scope'] == 'rust-host-core-rmeta-gzip-count-only'
            and b['selected'] == {k:selected[k] for k in ('path','identity','recordedExpectedSha256')}
            and b['maxEncodedBytes'] == 100663296
            and b['gzipMethod'] == dict(format='gzip',level=6,filename='',mtime=0,chunkBytes=65536),
            'Exact parent one-file/count-method scope required')
    cp = pin(args.council)
    require(cp['sha256'] == args.council_sha256, 'Exact counter council required')
    council = read(cp)
    require(council['decision'] == 'ACCEPT' and council['scope'] == b['scope']
            and council['sourcePacketPins'] == sp and council['parentIdeaPins'] == parent_pin
            and council['findings'] == [], 'Counter CODE/parent-idea council association differs')
    ap = pin(args.admission)
    require(ap['sha256'] == args.admission_sha256, 'Exact fresh ledger required')
    a = read(ap)
    require(a['decision'] == 'ACCEPT' and a['scope'] == b['scope']
            and a['sourcePinsSha256'] == sp['sha256'] and a['phase'] == b['phase']
            and a['mode'] == 'COUNT_ONLY' and a['operatorRole'] in ('Dirac', 'Mainparent')
            and a['consumersReleased'] is True and a['allLiveOutputsCharged'] is True,
            'Fresh count-only Root-lane admission required')
    issued, expires = (datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt','expiresAt'))
    now = datetime.datetime.now(datetime.timezone.utc)
    require(issued.tzinfo and expires.tzinfo and issued <= now < expires
            and 0 < (expires-issued).total_seconds() <= 300, 'Fresh finite ledger required')
    require(set(a['additionalBytesRequired']) == {'/workspace/alldoc','/dev/shm'}
            and all(type(v) is int and v >= 0 for v in a['additionalBytesRequired'].values())
            and a['additionalBytesRequired']['/workspace/alldoc'] >= 270336
            and a['additionalBytesRequired']['/dev/shm'] == 0
            and type(a['rssBudgetBytes']) is int and a['rssBudgetBytes'] >= 134217728
            and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes'] > 0,
            'Full count-only two-FS/RSS/max bill required')
    full = a['rssBudgetBytes'] + sum(a['additionalBytesRequired'].values())
    require(type(a['additionalMemoryBytesRequired']) is int
            and a['additionalMemoryBytesRequired'] == full, 'Full unchanged RSS+both FS costs required')
    require(type(a['recordMaxBytes']) is int and a['recordMaxBytes'] == 131072
            and type(a['directoryMaxBytes']) is int and a['directoryMaxBytes'] == 8192
            and type(a['closureReserveBytes']) is int and a['closureReserveBytes'] == 32768,
            'Fixed compact record/dir/closing caps differ')
    require(isinstance(a['phaseGuardPins'], list), 'Accepted/uncertain phase guard list required')
    verify(b['memoryModule'])
    authority = read(b['memoryAuthority'])
    require(authority['decision'] == 'ACCEPT' and
            [r for r in authority['code'] if r['path']==b['memoryModule']['path']]
            == [b['memoryModule']], 'Shared5b singleton source association differs')
    module_raw = Path(b['memoryModule']['path']).read_bytes()
    require(hashlib.sha256(module_raw).hexdigest() == b['memoryModule']['sha256'],
            'Shared5b definitions bytes changed')
    tree = ast.parse(module_raw)
    nodes = [n for n in tree.body if isinstance(n, ast.FunctionDef)
             and n.name in ('require','memory_plan')]
    require(sorted(n.name for n in nodes)==['memory_plan','require'], 'Exact pure definitions missing')
    memory_scope = dict(Path=Path, time=time, os=os)
    exec(compile(ast.Module(body=nodes,type_ignores=[]),str(b['memoryModule']['path']),'exec'),memory_scope)
    frozen = source['files'] + [sp,cp,ap,parent_pin,b['memoryModule'],b['memoryAuthority']]
    frozen += parent['files']
    phase, raw = Path(b['phase']), Path(b['selected']['path'])
    require(not phase.exists(), 'Original count phase exists; collect only, never replay')
    lock = os.open(b['lock'],os.O_RDONLY|os.O_NOFOLLOW)
    acquired = False
    phase_owned = False
    rawfd = None
    written = 0
    parent_directory_allocated = None
    sink = None
    decoded = 0
    closing_errors = []
    result = dict(status='COUNT_NOT_ADMITTED',exitCode=1,errors=[],actualFreedBytes=0,
                  archiveFileCreated=False,rawUnlinked=False,compilerExecuted=False)
    result_pin = release_pin = None

    def emit(name,value,closing=False):
        nonlocal written
        data = (json.dumps(value,sort_keys=True,indent=2)+'\n').encode()
        charge = ((len(data)+4095)//4096)*4096
        limit = a['recordMaxBytes'] - (0 if closing else a['closureReserveBytes'])
        require(written+charge <= limit,'Count metadata cap exceeded; preserve all outputs')
        written += charge
        p = phase/name
        with os.fdopen(os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as stream:
            require(stream.write(data)==len(data),'Short record write')
            stream.flush()
            os.fsync(stream.fileno())
        syncdir(phase)
        actual = pin(p)
        require(actual['bytes']==len(data) and actual['sha256']==hashlib.sha256(data).hexdigest(),
                'Count metadata readback differs')
        return actual

    def guards():
        lock_generation(lock,b)
        return dict(frozen=[verify(r) for r in frozen],
                    protected=[verify(r) for r in b['guardPins']+a['phaseGuardPins']],
                    toolchain=toolchain_metadata(b['toolchainRoot']))

    try:
        lock_generation(lock,b)
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        acquired = True
        lock_generation(lock,b)
        for row in frozen:
            verify(row)
        fs = os.statvfs(phase.parent)
        require(fs.f_bavail*fs.f_frsize >= a['additionalBytesRequired']['/workspace/alldoc'],
                'Fresh Root count bill does not fit')
        directory(phase.parent)
        parent_directory_allocated = phase.parent.lstat().st_blocks*512
        phase.mkdir(mode=0o700)
        phase_owned = True
        syncdir(phase.parent)
        memory = memory_scope['memory_plan'](a)
        emit('MEMORY-PLAN.json',memory)
        require(memory['fits'] is True and memory['additionalMemoryBytesRequired']==full,
                'Exact shared5b full memory bill refused')
        before = guards()
        rawfd = os.open(raw,os.O_RDONLY|os.O_NOFOLLOW)
        require(raw.resolve(strict=True)==raw and stat.S_ISREG(os.fstat(rawfd).st_mode)
                and identity(os.fstat(rawfd)) == identity(raw.lstat()) == b['selected']['identity'],
                'Selected fixed generation differs')
        emit('START.json',dict(utc=utc(),pid=os.getpid(),source=sp,parentIdea=parent_pin,
            council=cp,admission=ap,mode='COUNT_ONLY',selected=b['selected'],before=before,
            gzipMethod=b['gzipMethod'],maxEncodedBytes=b['maxEncodedBytes']))
        print(json.dumps(dict(START=pin(phase/'START.json'),pid=os.getpid())),flush=True)
        sink = CountingSink(b['maxEncodedBytes'])
        digest = hashlib.sha256()
        with gzip.GzipFile(filename='',fileobj=sink,mode='wb',compresslevel=6,mtime=0) as archive:
            while True:
                chunk = os.read(rawfd,65536)
                if not chunk:
                    break
                digest.update(chunk)
                decoded += len(chunk)
                archive.write(chunk)
        require(decoded == b['selected']['identity']['bytes']
                and digest.hexdigest() == b['selected']['recordedExpectedSha256'],
                'Whole original size/SHA differs from recorded provenance')
        require(identity(os.fstat(rawfd)) == identity(raw.lstat()) == b['selected']['identity'],
                'Selected FD/name changed across count')
        after = guards()
        require(after == before,'Frozen source/toolchain/accepted-uncertain phase guard changed')
        require(phase.lstat().st_blocks*512 + max(0,phase.parent.lstat().st_blocks*512
                - parent_directory_allocated) <= a['directoryMaxBytes'],
                'Touched directory growth exceeds fixed count allowance')
        result.update(status='COUNT_ONLY_COMPLETE_ORIGINAL_KEPT_NO_CUSTODY',exitCode=0,
            wholeRawSha256=digest.hexdigest(),rawBytes=decoded,
            countedGzipBytes=sink.count,countedGzipRoundedBytes=((sink.count+4095)//4096)*4096,
            wholeOriginalIdentity=b['selected']['identity'],gzipMethod=b['gzipMethod'],
            rawPresentUnchanged=True,guardsMatch=True,after=after,
            compressionCreatesNoKeeper=True,countAloneDoesNotAuthorizeRetirement=True)
    except BaseException as exc:
        result['status']='COUNT_FAILED_OR_REFUSED_ORIGINAL_NOT_MUTATED'
        result['errors'].append(repr(exc))
        result['traceback']=traceback.format_exc()
    finally:
        result.update(utc=utc(),pid=os.getpid(),noAutomaticRetry=True)
        result.update(rawBytesRead=decoded,partialCountedGzipBytes=sink.count if sink else 0)
        if rawfd is not None:
            os.close(rawfd)
        try:
            if acquired:
                lock_generation(lock,b)
            if phase_owned:
                result_pin=emit('RESULT.json',result,closing=True)
        except BaseException as exc:
            closing_errors.append(repr(exc))
        finally:
            try:
                if acquired:
                    lock_generation(lock,b)
                    fcntl.flock(lock,fcntl.LOCK_UN)
            except BaseException as exc:
                closing_errors.append(repr(exc))
            finally:
                os.close(lock)
        if phase_owned:
            try:
                release_pin=emit('LOCK-RELEASED.json',dict(utc=utc(),pid=os.getpid(),
                    released=acquired,result=result_pin,closureErrors=list(closing_errors)),closing=True)
            except BaseException as exc:
                closing_errors.append(repr(exc))
            terminal=dict(utc=utc(),pid=os.getpid(),result=result_pin,release=release_pin,
                exitCode=1 if closing_errors or result['exitCode'] else 0,
                status='CLOSED1' if closing_errors or result['exitCode'] else 'CLOSED0',
                errors=result['errors'],closureErrors=list(closing_errors),noAutomaticRetry=True)
            try:
                emit('TERMINAL.json',terminal,closing=True)
            except BaseException as exc:
                closing_errors.append(repr(exc))
        print(json.dumps(dict(result=result_pin,release=release_pin,
            status=result['status'],exitCode=1 if closing_errors or result['exitCode'] else 0,
            closureErrors=closing_errors,archiveFileCreated=False,rawUnlinked=False)),flush=True)
    return 1 if closing_errors or result['exitCode'] else 0


if __name__ == '__main__':
    parser=argparse.ArgumentParser()
    for name in ('source-sha256','council','council-sha256','admission','admission-sha256'):
        parser.add_argument('--'+name,required=True)
    raise SystemExit(main(parser.parse_args()))
