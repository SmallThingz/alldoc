import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import sys
import traceback

sys.dont_write_bytecode = True
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
SRC = B / 'resource-root-recovery-20261204/old0fe-kotlin-state-source-20261204'
OUT = Path(__file__).resolve().parent
KEEP = Path('/workspace/alldoc/.work/qualification/old0fe-kotlin-state-retirement-20261204-01')
ROOT = B / 'primary-0fe-current-app-output-20261204-01/kotlin/compileDebugKotlin'
EXPECTED = {
    'PINS.json': 'aee8731125bc5af972078cc710f96c7261c7dcae37607a51c55142e6e55bd69e',
    'EXACT-STATE-MANIFEST.json': '8f51207a65db86782d6180715c564be4051bf019aac7c4db5761241c1351ccc5',
    'SOURCE-CONSUMERS-AND-REGENERATION.json': '59d680126ac669c73a34c2ab05ba687522f8ac42a5d815d28a8d5631adb2c187',
    'PROTOCOL.json': '3c146a7492a560b0dce6e6dcf5a36e6445d8040836a40ec9abbd4cbdcf5bfaad',
    'review-newton/COUNCIL-NEWTON.json': '8b9bb49d263b68acb0411e4c6896df73c8c101d19f72392437233303fc711be5',
}


def need(value, message):
    if not value:
        raise RuntimeError(message)


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def expected_sig(v):
    return tuple(v[k] for k in ['dev', 'inode', 'bytes', 'mtimeNs', 'ctimeNs',
                               'mode', 'uid', 'gid', 'nlink', 'allocatedBytes'])


def tree_check(manifest, helper, after=False):
    files = []
    directories = []
    specs = {r['relative']: r for r in manifest['directories']}
    for folder, children, names in os.walk(ROOT, followlinks=False):
        path = Path(folder)
        rel = path.relative_to(ROOT).as_posix()
        need(rel in specs, 'Unexpected state directory')
        s = path.lstat()
        old = specs[rel]['identity']
        need(stat.S_ISDIR(s.st_mode) and
             (s.st_dev, s.st_ino, stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid, s.st_nlink) ==
             tuple(old[k] for k in ['dev', 'inode', 'mode', 'uid', 'gid', 'nlink']),
             'KEEP directory identity changed')
        directories.append(rel)
        for child in children:
            need(stat.S_ISDIR((path / child).lstat().st_mode), 'Directory alias')
        files.extend((path / n).relative_to(ROOT).as_posix() for n in names)
    need(set(directories) == set(specs) and len(directories) == 10, 'Exact directory membership changed')
    need(set(files) == (set() if after else {r['relative'] for r in manifest['files']}),
         'Exact file membership changed')
    if not after:
        for row in manifest['files']:
            p = ROOT / row['relative']
            need(not Path(row['relative']).is_absolute() and '..' not in Path(row['relative']).parts,
                 'Unsafe state member')
            s = p.lstat()
            need(stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and s.st_uid == 1000 and
                 helper['sig'](s) == expected_sig(row['identity']), 'Exact state identity changed')
            helper['verify'](dict(path=str(p), bytes=row['identity']['bytes'], sha256=row['sha256']))
            need(helper['sig'](p.lstat()) == expected_sig(row['identity']), 'State changed after SHA')
    return dict(files=len(files), directories=len(directories), allDirectoriesKept=True)


def main():
    helper_path = B / 'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2/operate.py'
    need(hashlib.sha256(helper_path.read_bytes()).hexdigest() ==
         'da8835de71dcfb02ac7a6078cab438cf60a1ba179d525dbfaf86b199f995257a', 'Guard primitive changed')
    H = runpy.run_path(str(helper_path))
    pin, emit, verify = H['pin'], H['emit'], H['verify']
    for name, sha in EXPECTED.items():
        need(pin(SRC / name)['sha256'] == sha, 'Sealed source changed: ' + name)
    cn = H['load'](SRC / 'review-newton/COUNCIL-NEWTON.json')
    need(cn['decision'] == 'ACCEPT' and cn['scope'] == 'old0fe-kotlin-compileDebugKotlin-derived-state'
         and cn['findings'] == [], 'Exact finite council required')
    manifest = H['load'](SRC / 'EXACT-STATE-MANIFEST.json')
    need(manifest['root'] == str(ROOT) and len(manifest['files']) == 139 and
         manifest['potentialShmFileAllocatedBytes'] == 8290304 and manifest['logicalBytes'] == 7966453,
         'Wrong literal state scope')
    current = H['load'](helper_path.parent / 'RESOURCE-ADMISSION.template.json')
    profile = H['load'](helper_path.parent / 'PROTOCOL.json')
    paths = [str(ROOT / row['relative']) for row in manifest['files']]
    need(not (OUT / 'START.json').exists() and not KEEP.exists(), 'Never replay an existing turn')
    lock = os.open('/dev/shm/alldoc-prod-combined-debug-build.lock', os.O_RDWR | os.O_NOFOLLOW)
    locked = False
    started = False
    removed = []
    result = dict(status='PREFLIGHT_NOT_ADMITTED', exitCode=1, errors=[])
    before = None

    def guards():
        return dict(products=H['guards'](profile),
                    newUnsignedRootCustody=H['snapshot_tree'](
                        '/workspace/alldoc/.work/qualification/old9aac-unsigned2-reference-retained-20261204-01'),
                    packet=[verify(dict(path=str(SRC / n), **{k: pin(SRC / n)[k] for k in ['bytes', 'sha256']}))
                            for n in EXPECTED],
                    oldClassJar=verify(dict(path=str(B / 'primary-0fe-current-app-output-20261204-01/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar'),
                        bytes=15022133, sha256='2fdffa9332a4830dbaa27347adcc4bee44e06d6d08cf205044c621f8bd84f342')))

    try:
        s = os.fstat(lock)
        need(stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and (s.st_dev, s.st_ino) == (26, 952175),
             'Wrong shared-lock generation')
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        available = H['availability']()
        need(available['freeBytes']['/workspace/alldoc'] >= 327680 and
             available['freeBytes']['/dev/shm'] >= 1048576, 'Full metadata/reserve plan does not fit')
        need(int(available['memory.current']) + 268435456 + 1048576 + 65536 <=
             int(available['memory.max']), 'RSS and metadata cgroup plan does not fit')
        visibility = H['visibility']([str(ROOT)] + paths)
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'],
             'Visible state reader or compiler; defer')
        consumers = H['consumers'](current, [str(ROOT)])
        tree_check(manifest, H)
        before = guards()
        emit(OUT, 'GUARDS-BEFORE.json', before)
        start = emit(OUT, 'START.json', dict(utc=now(), pid=os.getpid(), council=pin(SRC / 'review-newton/COUNCIL-NEWTON.json'),
                    sourcePins={n: pin(SRC / n) for n in EXPECTED}, operator=pin(__file__),
                    resource=dict(available=available, rootCompactCustodyAndReserve=327680,
                                  shmMetadata=1048576, additionalRss=268435456),
                    visibility=visibility, consumers=consumers, exactFiles=139, directoriesKeep=10))
        started = True
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        emit(OUT, 'INTENT.json', dict(utc=now(), manifest=pin(SRC / 'EXACT-STATE-MANIFEST.json'),
                    literalRoot=str(ROOT), files=139, all10DirectoriesKeep=True,
                    recovery='Ordinary kept-source/dependency KGP regeneration, no exact raw state byte keeper or UTD guarantee'))
        tree_check(manifest, H)
        visibility = H['visibility']([str(ROOT)] + paths)
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'],
             'New visible state reader/compiler')
        H['consumers'](current, [str(ROOT)])
        free_before = H['availability']()
        for row in manifest['files']:
            p = ROOT / row['relative']
            need(p.parent.resolve(strict=True) == p.parent, 'Candidate parent alias')
            parent = os.open(p.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                s = os.stat(p.name, dir_fd=parent, follow_symlinks=False)
                need(stat.S_ISREG(s.st_mode) and H['sig'](s) == expected_sig(row['identity']), 'Last state identity changed')
                fd = os.open(p.name, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=parent)
                with os.fdopen(fd, 'rb') as stream:
                    need(H['sig'](os.fstat(stream.fileno())) == expected_sig(row['identity']), 'Last FD differs')
                    need(hashlib.file_digest(stream, 'sha256').hexdigest() == row['sha256'], 'Last state SHA changed')
                    need(H['sig'](os.fstat(stream.fileno())) == H['sig'](os.stat(p.name, dir_fd=parent, follow_symlinks=False)) == expected_sig(row['identity']), 'State FD/name drift')
                os.unlink(p.name, dir_fd=parent)
                removed.append(dict(path=str(p), allocatedBytes=row['identity']['allocatedBytes']))
                os.fsync(parent)
            finally:
                os.close(parent)
        after_tree = tree_check(manifest, H, after=True)
        after = guards()
        need(after == before, 'Critical product/source/keeper bookends changed')
        emit(OUT, 'GUARDS-AFTER.json', dict(state=after, matches=True))
        need(len(removed) == 139 and sum(x['allocatedBytes'] for x in removed) == 8290304, 'Exact retirement total differs')
        result.update(status='EXACT_OLD0FE_KOTLIN_STATE_139_RETIRED_CLOSED0', exitCode=0,
                      actualSHMAllocatedRetired=8290304, actualFilesRemoved=139,
                      all10DirectoriesKept=True, guardsMatch=True,
                      freeBeforeUnlinks=free_before, freeAfterUnlinks=H['availability'](), treeAfter=after_tree)
    except BaseException as exc:
        result['errors'].append(repr(exc))
        result['traceback'] = traceback.format_exc()
    finally:
        try:
            result.update(pid=os.getpid(), utc=now(), actualRemovedLeaves=removed,
                          observedAbsentLeaves=[p for p in paths if not os.path.lexists(p)],
                          rawStateByteKeeper=False, ordinaryRegenerationOnly=True,
                          futureRegrowthRecompileTemporaryCostsRequired=True,
                          frozenOld2009RestoreContractUnchanged=True, noAutomaticRetry=True)
            if started:
                custody = emit(OUT, 'CUSTODY.json', dict(status=result['status'], actualRemovedLeaves=removed,
                    manifest=pin(SRC / 'EXACT-STATE-MANIFEST.json'),
                    regenerationContract=pin(SRC / 'SOURCE-CONSUMERS-AND-REGENERATION.json'),
                    preservedProducts=bool(result.get('guardsMatch')), rawStateByteKeeper=False,
                    futureRegenerationMayRecompileAndInvalidateUTD=True, oldWhole2009Restore7a40Unchanged=True,
                    all10DirectoriesKeep=bool(result.get('all10DirectoriesKept')), wholeAPKFundingClaim=False))
                result['custody'] = custody
                KEEP.mkdir(mode=0o700)
                emit(KEEP, 'CUSTODY.json', H['load'](OUT / 'CUSTODY.json'))
                rp = emit(OUT, 'RESULT.json', result)
                emit(KEEP, 'RESULT.json', result)
            else:
                rp = emit(OUT, 'PREFLIGHT-REFUSAL.json', result)
        finally:
            if locked:
                fcntl.flock(lock, fcntl.LOCK_UN)
            os.close(lock)
        release = emit(OUT, 'LOCK-RELEASED.json', dict(utc=now(), pid=os.getpid(), released=locked,
                       result=rp, exitCode=result['exitCode'], guardsMatch=result.get('guardsMatch')))
        if started:
            emit(KEEP, 'LOCK-RELEASED.json', H['load'](OUT / 'LOCK-RELEASED.json'))
        print(json.dumps(dict(result=rp, release=release, status=result['status'], errors=result['errors'])), flush=True)
    return result['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
