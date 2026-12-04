#!/usr/bin/env python3
"""One reviewed raw daemon-log role transition; no Gradle/cache/artifact cleanup."""
import argparse
import ast
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import stat
import time

BASE = Path('/workspace/alldoc/.work/qualification/current71-package-operator-intake-20261204-01')
KEEP = Path('/workspace/alldoc/.work/qualification/current71-package-daemon-failure-retained-20261204-01')
RAW = Path('/workspace/alldoc/.work/gradle-home/daemon/9.8.2/daemon-938983.out.log')
FRAME = KEEP/'daemon-938983.out.log.gz'
COPY = KEEP/'COPY-ONLY-RESULT.json'
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
MODEL = B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/run-package.py'
MAPPING = B/'resource-root-recovery-20261204/release-mapping-root-reference-source-20261204/mapping_keeper.py'
MODEL_CNL = B/'source-reviews/pdf-r4-app-test-apk-packager-20261204/memory-cache-planning-01/COUNCIL-CODE-ACCEPT.json'
ROOT_COST = 458752
RSS = 67108864
SCOPE = 'current71-failed-daemon-log-lossless-root-storage'

def need(ok, text):
    if not ok:
        raise RuntimeError(text)

def generation(s):
    return [s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns,
            s.st_uid, s.st_gid, stat.S_IMODE(s.st_mode), s.st_nlink]

def verify_lock(fd):
    held = os.fstat(fd)
    named = os.stat('/dev/shm/alldoc-prod-combined-debug-build.lock', follow_symlinks=False)
    need(stat.S_ISREG(held.st_mode) and stat.S_ISREG(named.st_mode) and
         (held.st_dev, held.st_ino, held.st_uid, held.st_nlink) ==
         (named.st_dev, named.st_ino, named.st_uid, named.st_nlink) ==
         (26, 952175, 1000, 1), 'Named physical lock generation differs from held FD')

def pin(path):
    path = Path(path)
    need(path.resolve(strict=True) == path, 'Physical file required')
    with path.open('rb') as f:
        before = os.fstat(f.fileno())
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
        need(generation(before) == generation(os.fstat(f.fileno())) == generation(path.stat()), 'File changed during pin')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)

def verify(row):
    need(pin(row['path']) == row, 'Frozen exact source/receipt differs: '+row['path'])

def read(row):
    data = Path(row['path']).read_bytes()
    need(len(data) == row['bytes'] and hashlib.sha256(data).hexdigest() == row['sha256'], 'Exact JSON buffer differs')
    return json.loads(data)

def syncdir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)

def write(path, data):
    with path.open('xb') as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    syncdir(path.parent)

def emit(path, value):
    data = (json.dumps(value, indent=2, sort_keys=True)+'\n').encode()
    need(len(data) <= 32768, 'Bounded Root record exceeded; preserve raw/keeper')
    write(path, data)
    return pin(path)

def load_definitions(row, names, scope):
    verify(row)
    tree = ast.parse(Path(row['path']).read_text())
    nodes = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name in names]
    need({n.name for n in nodes} == set(names), 'Exact named definitions missing')
    exec(compile(ast.Module(body=nodes, type_ignores=[]), row['path'], 'exec'), scope)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--council', type=Path, required=True)
    parser.add_argument('--council-sha256', required=True)
    parser.add_argument('--admission', type=Path, required=True)
    parser.add_argument('--admission-sha256', required=True)
    args = parser.parse_args()
    self_pin = pin(Path(__file__).resolve())
    council = pin(args.council)
    admission = pin(args.admission)
    need(council['sha256'] == args.council_sha256 and council['bytes'] <= 16384, 'Council pin/cap differs')
    need(admission['sha256'] == args.admission_sha256 and admission['bytes'] <= 16384, 'Admission pin/cap differs')
    auth = read(council)
    need(auth['decision'] == 'ACCEPT' and auth['scope'] == SCOPE and auth['findings'] == [] and
         auth['procedure'] == self_pin and auth['copyOnlyResult'] == dict(path=str(COPY), bytes=4769,
         sha256='c4a230ab6f0be0d94648d79f7a3fa28321f5b1b76201a92848104f2f6e3f5f00'), 'Exact one-log source authority differs')
    frozen = [self_pin, council, admission, auth['copyOnlyResult'],
        dict(path=str(MODEL), bytes=23105, sha256='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32'),
        dict(path=str(MAPPING), bytes=35862, sha256='fd049575221eb616a886e8de79c5b92251725afad87ba593a9f35cc172f4a61e'),
        dict(path=str(MODEL_CNL), bytes=6653, sha256='f44c77fcb663bf225674318000bd42bd5964e3b09e3ba9866519ffbeff11f3f5'),
        dict(path=str(BASE/'copy-daemon-log-losslessly.py'), bytes=7173, sha256='a5afe7ff84a394adc5a812793c75abb813fc9b0ba2ab8ad133c3069247f3640d'),
        dict(path=str(BASE/'ORIGINAL-FAILURE-RECOVERY.json'), bytes=4497, sha256='9f14e579c273caa564f81aec7104f06d5735c84fc6872b95e4c998a62568504d')]
    lock = os.open('/dev/shm/alldoc-prod-combined-debug-build.lock', os.O_RDWR | os.O_NOFOLLOW)
    rawfd = framefd = None
    phase = KEEP/'retire-01'
    result = dict(status='FAIL', removed=False, errors=[], packageOrSDKCredit=False)
    try:
        verify_lock(lock)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        verify_lock(lock)
        for row in frozen:
            verify(row)
        copy = read(auth['copyOnlyResult'])
        need(copy['status'] == 'COPY_ONLY_LOSSLESS_ORIGINAL_DAEMON_LOG_RAW_STILL_KEPT' and
            copy['independentWholeRootDecodeEOF'] and copy['fullRawCompare'] and copy['fileAndParentFsync'] and
            not copy['rawUnlinked'] and copy['actualFreedBytes'] == 0, 'Actual copy-only proof differs')
        need(copy['raw']['path'] == str(RAW) and copy['raw']['bytes'] == 4626841 and
            copy['raw']['sha256'] == '86b72fc8168ff57d9ccfd82e7f120eeb595b38e358e002df73f837aee57cbf6c' and
            copy['frame'] == dict(path=str(FRAME),bytes=90383,sha256='495a2d075f8eaecbce970ecd1464a35b81f93ec797aad0be714bdca4fb8eaff8'), 'Exact raw/frame role differs')
        verify(copy['frame'])
        data = read(admission)
        need(data['scope'] == SCOPE and data['procedure'] == self_pin and data['council'] == council and
            data['rootAdditionalBytes'] >= ROOT_COST and data['shmAdditionalBytes'] == 0 and
            data['rssBudgetBytes'] >= RSS and data['additionalMemoryBytesRequired'] >=
            data['rootAdditionalBytes']+data['shmAdditionalBytes']+data['rssBudgetBytes'], 'Full new copy/records/reserve/RSS bill required')
        scope = dict(Path=Path, time=time, os=os)
        load_definitions(frozen[4], ('require','memory_plan'), scope)
        memory = scope['memory_plan'](data)
        need(memory['fits'], 'Fresh full cache-aware memory planning refused')
        fs = os.statvfs(KEEP)
        need(fs.f_bavail*fs.f_frsize >= data['rootAdditionalBytes'], 'Fresh full Root bill does not fit')
        load_definitions(frozen[5], ('process_visibility',), scope)
        readers = scope['process_visibility'](str(RAW))
        need(not readers['observed'] and not readers['activeOwnJvms'], 'Selected reader/active JVM present')
        rawfd = os.open(RAW, os.O_RDONLY | os.O_NOFOLLOW)
        framefd = os.open(FRAME, os.O_RDONLY | os.O_NOFOLLOW)
        original = os.fstat(rawfd)
        frame_original = os.fstat(framefd)
        need(generation(original) == copy['raw']['generation'] == generation(os.stat(RAW,follow_symlinks=False)), 'Frozen raw generation differs')
        need(original.st_uid == os.getuid() and original.st_nlink == 1 and stat.S_ISREG(original.st_mode), 'Raw ownership/type/link differs')
        need(stat.S_ISREG(frame_original.st_mode) and frame_original.st_uid == os.getuid() and frame_original.st_nlink == 1,
             'Whole Root frame ownership/type/link differs')
        digest = hashlib.sha256()
        count = 0
        with os.fdopen(os.dup(rawfd),'rb') as raw, os.fdopen(os.dup(framefd),'rb') as packed:
            with gzip.GzipFile(fileobj=packed,mode='rb') as decoded:
                while True:
                    a,b = decoded.read(65536),raw.read(65536)
                    need(a == b, 'Independent complete Root decode/raw comparison differs')
                    if not a:
                        break
                    count += len(a)
                    digest.update(a)
        need(count == 4626841 and digest.hexdigest() == copy['raw']['sha256'], 'Whole Root decode size/SHA differs')
        os.fsync(framefd)
        syncdir(KEEP)
        phase.mkdir(mode=0o700)
        syncdir(KEEP)
        authorities = phase/'authorities'
        authorities.mkdir(mode=0o700)
        retained = []
        total = 0
        for i,row in enumerate(frozen):
            verify(row)
            target = authorities/('%02d-%s'%(i,Path(row['path']).name))
            payload = Path(row['path']).read_bytes()
            need(len(payload) == row['bytes'] and hashlib.sha256(payload).hexdigest() == row['sha256'], 'Frozen source copy buffer differs')
            total += ((len(payload)+4095)//4096)*4096
            need(total <= 196608, 'Source authority custody subcap exceeded; raw KEEP')
            write(target,payload)
            actual = pin(target)
            need(actual['bytes'] == row['bytes'] and actual['sha256'] == row['sha256'], 'Retained source bytes/SHA differ')
            verify(row)
            retained.append(dict(original=row,retained=actual))
        def check_last():
            verify_lock(lock)
            for row in frozen:
                verify(row)
            verify(copy['frame'])
            need(generation(os.fstat(rawfd)) == copy['raw']['generation'] == generation(os.stat(RAW,follow_symlinks=False)), 'Raw FD/name CAS differs')
            need(generation(os.fstat(framefd)) == generation(frame_original) == generation(os.stat(FRAME,follow_symlinks=False)), 'Root keeper FD/name CAS differs')
            need(RAW.resolve(strict=True) == RAW and FRAME.resolve(strict=True) == FRAME, 'Selected path alias differs')
        check_last()
        readers_last = scope['process_visibility'](str(RAW))
        need(not readers_last['observed'] and not readers_last['activeOwnJvms'], 'Selected last reader/active JVM present')
        intent = dict(scope=SCOPE, raw=copy['raw'],frame=copy['frame'],wholeEOFBytes=count,
            wholeSha256=digest.hexdigest(),wholeRawCompare=True,originalTool='bf7b9c',originalSession=8867,
            retainedAuthorities=retained,procedure=self_pin,council=council,admission=admission,memoryPlan=memory,
            readersBefore=readers,readersBeforeUnlink=readers_last,
            restoreContract=copy['restoreContract'],modeUidGid=copy['raw']['generation'][5:8],
            absentOnlyRestore=True,physicalIdentityContinuityClaimed=False,
            failedPackagePhaseAndAllArtifactsUntouched=True,oldABRawAndPartialUntouched=True)
        intent_pin = emit(phase/'MANIFEST-AND-INTENT.json',intent)
        result['intent'] = intent_pin
        verify(intent_pin)
        for row in retained:
            verify(row['retained'])
        check_last()
        os.unlink(RAW)
        result['removed'] = True
        result['observedOriginalAllocatedBytes'] = original.st_blocks*512
        syncdir(RAW.parent)
        verify_lock(lock)
        for row in frozen:
            verify(row)
        verify(copy['frame'])
        need(not RAW.exists(), 'Selected raw role unexpectedly present after unlink')
        result.update(status='SUCCESS',raw=copy['raw'],frame=copy['frame'],intent=intent_pin,
            rawAbsent=True,fullRootRecoveryVerified=True,sourceAuthoritiesMatch=True,
            freeRoot=os.statvfs(KEEP).f_bavail*os.statvfs(KEEP).f_frsize)
    except Exception as e:
        result['errors'].append(type(e).__name__+': '+str(e))
    finally:
        result_pin = None
        try:
            verify_lock(lock)
        except Exception as e:
            result['status'] = 'FAIL'
            result['errors'].append('Named lock closure: '+type(e).__name__+': '+str(e))
        try:
            if phase.is_dir():
                result_pin = emit(phase/'RESULT.json',result)
        except Exception as e:
            result['status'] = 'FAIL'
            result['errors'].append('Root result closure: '+type(e).__name__+': '+str(e))
        finally:
            if rawfd is not None:
                os.close(rawfd)
            if framefd is not None:
                os.close(framefd)
            fcntl.flock(lock,fcntl.LOCK_UN)
            os.close(lock)
        if phase.is_dir():
            try:
                release = emit(phase/'LOCK-RELEASED.json',dict(released=True,result=result_pin,errors=result['errors']))
                print(json.dumps(dict(result=result_pin,release=release,status=result['status'],removed=result['removed'])))
            except Exception as e:
                result['status'] = 'FAIL'
                result['errors'].append('Root release closure: '+type(e).__name__+': '+str(e))
                print(json.dumps(result))
        else:
            print(json.dumps(result))
    return 0 if result['status'] == 'SUCCESS' else 1

if __name__ == '__main__':
    raise SystemExit(main())
