#!/usr/bin/env python3
"""Copy-only custody of the exact original failed Gradle daemon log. No unlink."""
import ast
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import stat
import time

RAW = Path('/workspace/alldoc/.work/gradle-home/daemon/9.8.2/daemon-938983.out.log')
KEEP = Path('/workspace/alldoc/.work/qualification/current71-package-daemon-failure-retained-20261204-01')
MODULE = Path('/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/run-package.py')
RECOVERY = Path('/workspace/alldoc/.work/qualification/current71-package-operator-intake-20261204-01/ORIGINAL-FAILURE-RECOVERY.json')
CAP = 262144
ROOT_COST = 524288
RSS = 67108864

def require(ok, message):
    if not ok:
        raise RuntimeError(message)

def generation(s):
    return [s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns,
            s.st_uid, s.st_gid, stat.S_IMODE(s.st_mode), s.st_nlink]

def pin(path):
    data = path.read_bytes()
    return dict(path=str(path), bytes=len(data), sha256=hashlib.sha256(data).hexdigest())

def syncdir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)

class CappedWriter:
    def __init__(self, stream):
        self.stream = stream
    def write(self, data):
        require(self.stream.tell() + len(data) <= CAP, 'Copy-only frame cap exceeded; retain partial and raw')
        return self.stream.write(data)
    def flush(self):
        self.stream.flush()

def main():
    code = pin(Path(__file__).resolve())
    require(pin(MODULE) == dict(path=str(MODULE), bytes=23105,
        sha256='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32'), 'Memory algorithm source differs')
    tree = ast.parse(MODULE.read_text())
    selected = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name in ('require', 'memory_plan')]
    require({n.name for n in selected} == {'require', 'memory_plan'}, 'Memory definitions missing')
    scope = dict(Path=Path, time=time, os=os)
    exec(compile(ast.Module(body=selected, type_ignores=[]), str(MODULE), 'exec'), scope)
    lock = os.open('/dev/shm/alldoc-prod-combined-debug-build.lock', os.O_RDWR | os.O_NOFOLLOW)
    rawfd = None
    try:
        ls = os.fstat(lock)
        require((ls.st_dev, ls.st_ino, ls.st_uid, ls.st_nlink) == (26, 952175, 1000, 1)
            and stat.S_ISREG(ls.st_mode), 'Physical EXNB differs')
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(not Path('/proc/938950').exists() and not Path('/proc/938951').exists(), 'Original process still present')
        recovery = pin(RECOVERY)
        require(recovery['sha256'] == '9f14e579c273caa564f81aec7104f06d5735c84fc6872b95e4c998a62568504d', 'Original closure pin differs')
        maximum = int(Path('/sys/fs/cgroup/memory.max').read_text())
        memory = scope['memory_plan'](dict(additionalMemoryBytesRequired=RSS+ROOT_COST, memoryMaxBytes=maximum))
        require(memory['fits'], 'Fresh full copy-only memory planning does not fit')
        fs = os.statvfs(RAW.parent)
        require(fs.f_bavail * fs.f_frsize >= ROOT_COST, 'Full copy-only Root envelope does not fit')
        rawfd = os.open(RAW, os.O_RDONLY | os.O_NOFOLLOW)
        original = os.fstat(rawfd)
        require(stat.S_ISREG(original.st_mode) and original.st_size == 4626841 and
            original.st_uid == os.getuid() and original.st_nlink == 1 and
            generation(original) == generation(os.stat(RAW, follow_symlinks=False)), 'Raw log generation/ownership differs')
        KEEP.mkdir(mode=0o700)
        syncdir(KEEP.parent)
        frame = KEEP / 'daemon-938983.out.log.gz'
        digest = hashlib.sha256()
        total = 0
        with os.fdopen(os.dup(rawfd), 'rb') as source, frame.open('xb') as target:
            os.fchmod(target.fileno(), 0o600)
            with gzip.GzipFile(filename='', fileobj=CappedWriter(target), mode='wb', compresslevel=6, mtime=0) as archive:
                while True:
                    chunk = source.read(65536)
                    if not chunk:
                        break
                    digest.update(chunk)
                    total += len(chunk)
                    archive.write(chunk)
            target.flush()
            os.fsync(target.fileno())
        syncdir(KEEP)
        require(total == original.st_size and generation(os.fstat(rawfd)) == generation(original) ==
            generation(os.stat(RAW, follow_symlinks=False)), 'Original log changed during copy')
        frame_pin = pin(frame)
        os.lseek(rawfd, 0, os.SEEK_SET)
        check = hashlib.sha256()
        decoded = 0
        with os.fdopen(os.dup(rawfd), 'rb') as source, gzip.open(frame, 'rb') as archive:
            while True:
                a = archive.read(65536)
                b = source.read(65536)
                require(a == b, 'Whole Root decoded stream/raw bytes differ')
                if not a:
                    break
                check.update(a)
                decoded += len(a)
        require(decoded == total and check.digest() == digest.digest(), 'Whole decode size/SHA differs')
        require(generation(os.fstat(rawfd)) == generation(original) ==
            generation(os.stat(RAW, follow_symlinks=False)), 'Raw generation changed at closure')
        result = dict(status='COPY_ONLY_LOSSLESS_ORIGINAL_DAEMON_LOG_RAW_STILL_KEPT',
            originalTool='bf7b9c', originalSession=8867, originalDriverExit=1,
            raw=dict(path=str(RAW), bytes=total, sha256=digest.hexdigest(), generation=generation(original)),
            frame=frame_pin, independentWholeRootDecodeEOF=True, decodedBytes=decoded,
            decodedSha256=check.hexdigest(), fullRawCompare=True, fileAndParentFsync=True,
            originalFailureRecovery=recovery, actualProcedure=code, memoryPlan=memory,
            rootCostEnvelope=ROOT_COST, frameCap=CAP, rssBudgetBytes=RSS,
            rawUnlinked=False, actualFreedBytes=0,
            restoreContract='Whole exact original-path bytes/mode/UID/GID must be restored before historical raw readers if any later separately reviewed storage transition retires the raw log. No removal or retry authority here.',
            failedPackagePhaseUntouched=True, nativeAndCompilerHoldUnchanged=True)
        record = KEEP / 'COPY-ONLY-RESULT.json'
        with record.open('x') as stream:
            stream.write(json.dumps(result, indent=2, sort_keys=True) + '\n')
            stream.flush()
            os.fsync(stream.fileno())
        syncdir(KEEP)
        require(pin(frame) == frame_pin and pin(Path(__file__).resolve()) == code, 'Retained frame/procedure changed')
        print(json.dumps(dict(result=pin(record), frame=frame_pin, rawStillKept=True, freedBytes=0,
            actualKeeperAllocated=sum(p.stat().st_blocks*512 for p in KEEP.iterdir()),
            freeRoot=os.statvfs(KEEP).f_bavail*os.statvfs(KEEP).f_frsize)))
    finally:
        if rawfd is not None:
            os.close(rawfd)
        fcntl.flock(lock, fcntl.LOCK_UN)
        os.close(lock)

if __name__ == '__main__':
    main()
