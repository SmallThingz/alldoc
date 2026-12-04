"""SOURCE ONLY. Turing's separate, council-bound three-leaf retirement turn."""
import argparse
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
SRC = B / 'resource-root-recovery-20261204/three-signed-shm-root-duplicates-source-20261204'
OUT = B / 'three-signed-shm-root-duplicates-operator-20261204-01'
KEEP = Path('/workspace/alldoc/.work/qualification/three-signed-shm-root-duplicates-retirement-20261204-01')
HELPER = B / 'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2/operate.py'
PROFILE = HELPER.parent / 'PROTOCOL.json'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SCOPE = 'exact-three-signed-shm-root-duplicates'
EXPECTED = {
    'r4-target': ('markdown-caret-r4-stable-fullpair-20261203/signed/target-signed.apk',
                  '/workspace/alldoc/.work/qualification/markdown-caret-r4-stable-fullpair-20261203/signed-retained/target-signed.apk',
                  '49e045b829d1f5e66544354ee74660c915c9e42357aadc97c35e9ac5a0a2030b'),
    'r4-tests': ('markdown-caret-r4-stable-fullpair-20261203/signed/tests-signed.apk',
                 '/workspace/alldoc/.work/qualification/markdown-caret-r4-stable-fullpair-20261203/signed-retained/tests-signed.apk',
                 '2a17ab1110ddf21542c7ff6941bb25605ec77edd8187941b790af16315a93c09'),
    'c960-tests': ('held-save-keyboard-fixture-test-only-01/signed/tests-signed.apk',
                   '/workspace/alldoc/.work/qualification/held-save-keyboard-fixture-test-only-guard-corrected-20261203/durable/tests-signed.apk',
                   'c9604c82deb79df8a4d8530f707a4ec0ce993ae47122806c3e0a00247d46686c'),
}


def need(value, message):
    if not value:
        raise RuntimeError(message)


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size, allocatedBytes=s.st_blocks * 512,
                mode=stat.S_IMODE(s.st_mode), uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
                mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns)


def file_pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required: ' + str(p))
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as f:
        before = identity(os.fstat(f.fileno()))
        need(stat.S_ISREG(os.fstat(f.fileno()).st_mode), 'Regular file required')
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
        need(before == identity(os.fstat(f.fileno())) == identity(p.lstat()), 'File changed during hash')
    return dict(path=str(p), bytes=before['bytes'], sha256=digest)


def compare_role(row):
    a, z = Path(row['candidate']['path']), Path(row['rootKeeper']['path'])
    need(a.resolve(strict=True) == a and z.resolve(strict=True) == z, 'APK alias')
    with os.fdopen(os.open(a, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as f, \
            os.fdopen(os.open(z, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as g:
        sa, sz = identity(os.fstat(f.fileno())), identity(os.fstat(g.fileno()))
        need(all(stat.S_ISREG(os.fstat(x.fileno()).st_mode) for x in (f, g)), 'Nonregular APK')
        need(sa == row['candidate']['identity'] and sz == row['rootKeeper']['identity'], 'APK identity changed')
        need(sa['nlink'] == sz['nlink'] == 1 and sa['mode'] == sz['mode'] == 0o600 and
             sa['uid'] == sz['uid'] == sa['gid'] == sz['gid'] == 1000, 'APK ownership/mode/links')
        ah, zh = hashlib.sha256(), hashlib.sha256()
        while True:
            x, y = f.read(1048576), g.read(1048576)
            need(x == y, 'Whole raw APK differs from Root keeper')
            if not x:
                break
            ah.update(x)
            zh.update(y)
        need(ah.hexdigest() == zh.hexdigest() == row['candidate']['sha256'] == row['rootKeeper']['sha256'],
             'Whole APK SHA differs')
        need(sa == identity(os.fstat(f.fileno())) == identity(a.lstat()) and
             sz == identity(os.fstat(g.fileno())) == identity(z.lstat()), 'APK changed during comparison')
    return dict(role=row['role'], wholeRawCmp=True, source=sa, keeper=sz)


def main(args):
    need(not OUT.exists() and not KEEP.exists(), 'No replay: an original output/keeper stage already exists')
    need(file_pin(HELPER)['sha256'] == 'da8835de71dcfb02ac7a6078cab438cf60a1ba179d525dbfaf86b199f995257a',
         'Maintained readonly guard helper changed')
    H = runpy.run_path(str(HELPER))  # Only definitions; its run/codec entry is never called.
    need(file_pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136',
         'Maintained product guard profile changed')
    emit, verify, load = H['emit'], H['verify'], H['load']
    source_pin = file_pin(SRC / 'PINS.json')
    need(source_pin['sha256'] == args.pins_sha256, 'Exact source seal required')
    packet = load(SRC / 'PINS.json')
    for row in packet['files']:
        need(Path(row['path']).parent == SRC, 'Unexpected source member location')
        verify(row)
    code = next(r for r in packet['files'] if Path(r['path']).name == 'operate.py')
    need(file_pin(__file__)['sha256'] == code['sha256'], 'Running code differs from reviewed code')
    council_pin = verify(dict(path=args.council, bytes=Path(args.council).stat().st_size,
                              sha256=args.council_sha256))
    council = load(args.council)
    need(council['decision'].startswith('ACCEPT') and council['findings'] == [] and
         council['scope'] == SCOPE and council['sourcePacketPins'] == source_pin,
         'Independent exact code/contract council required')
    admission_pin = verify(dict(path=args.admission, bytes=Path(args.admission).stat().st_size,
                                sha256=args.admission_sha256))
    admission = load(args.admission)
    need(admission['decision'] == 'ACCEPT' and admission['scope'] == SCOPE and
         admission['sourcePinsSha256'] == source_pin['sha256'],
         'Fresh source-bound resource/consumer admission required')
    required = {'rootAdditionalBytes': 196608, 'shmAdditionalBytes': 1048576, 'additionalRssBytes': 268435456}
    need(all(type(admission[k]) is int and admission[k] >= v for k, v in required.items()),
         'Full compact records/directory/reserve/streaming cost must be charged')
    proof = load(SRC / 'WHOLE-RAW-KEEPER-PROOF.json')
    reader = load(SRC / 'CURRENT-READERS-AND-GUARDS.json')
    contract = load(SRC / 'EXACT-RESTORE-CONTRACT.json')
    roles = proof['roles']
    need(len(roles) == 3 and {r['role'] for r in roles} == set(EXPECTED), 'Exactly three roles required')
    for row in roles:
        relative, keeper, sha = EXPECTED[row['role']]
        need(row['candidate']['path'] == str(B / 'app-build/qualification-retained' / relative) and
             row['rootKeeper']['path'] == keeper and
             row['candidate']['sha256'] == row['rootKeeper']['sha256'] == sha, 'Literal role differs')
    need(sum(r['candidate']['identity']['allocatedBytes'] for r in roles) == 58851328 and
         sum(r['candidate']['bytes'] for r in roles) == 58847913, 'Exact three-role totals required')
    paths = [r['candidate']['path'] for r in roles]
    parent_paths = sorted({str(Path(p).parent) for p in paths})
    need(set(reader['knownCurrentConsumerPaths']) <= {r['path'] for r in admission['currentConsumers']},
         'Fresh known consumer source set omitted')

    def consumers():
        return H['consumers'](admission, paths + parent_paths)

    def parents_and_other_leaves():
        directories = [H['directory'](d['path']) for d in proof['parentsKeep']]
        for directory in directories:
            directory['dev'] = directory.pop('device')
        need(directories == proof['parentsKeep'], 'A KEEP parent changed')
        siblings = {}
        for parent in parent_paths:
            for entry in os.scandir(parent):
                if entry.path not in paths:
                    siblings[entry.path] = H['sig'](entry.stat(follow_symlinks=False))
        return dict(directories=directories, unselectedSiblingMetadata=siblings)

    def guards():
        keepers = []
        for row in roles:
            verify(row['rootKeeper'])
            need(identity(Path(row['rootKeeper']['path']).lstat()) == row['rootKeeper']['identity'],
                 'Root keeper physical identity changed')
            keepers.append(row['rootKeeper'])
            verify(row['sourcePairMetadata'])
        return dict(products=H['guards'](load(PROFILE)), rootKeepers=keepers,
                    newUnsignedRootCustody=H['snapshot_tree']('/workspace/alldoc/.work/qualification/old9aac-unsigned2-reference-retained-20261204-01'),
                    closedKotlinRootCustody=H['snapshot_tree']('/workspace/alldoc/.work/qualification/old0fe-kotlin-state-retirement-20261204-01'),
                    jar2fd=verify(dict(path=str(B / 'primary-0fe-current-app-output-20261204-01/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar'),
                                      bytes=15022133, sha256='2fdffa9332a4830dbaa27347adcc4bee44e06d6d08cf205044c621f8bd84f342')),
                    packet=[verify(r) for r in packet['files']])

    OUT.mkdir(mode=0o700)
    removed, errors = [], []
    locked, root_intent, before, result_pin = False, False, None, None
    outcome = dict(status='PREFLIGHT_NOT_ADMITTED', exitCode=1, errors=errors)
    lock = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        ls = os.fstat(lock)
        need(stat.S_ISREG(ls.st_mode) and ls.st_nlink == 1 and (ls.st_dev, ls.st_ino) == (26, 952175),
             'Existing shared lock generation changed')
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        available = H['availability']()
        need(available['freeBytes']['/workspace/alldoc'] >= admission['rootAdditionalBytes'] and
             available['freeBytes']['/dev/shm'] >= admission['shmAdditionalBytes'] and
             int(available['memory.current']) + admission['additionalRssBytes'] +
             admission['rootAdditionalBytes'] + admission['shmAdditionalBytes'] <= int(available['memory.max']),
             'Fresh two-filesystem/cgroup plan does not fit')
        visible = H['visibility'](paths)
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'], 'Visible reader/JVM; defer')
        current = consumers()
        comparisons = [compare_role(row) for row in roles]
        parent_before = parents_and_other_leaves()
        before = guards()
        gb = emit(OUT, 'GUARDS-BEFORE.json', before)
        start = emit(OUT, 'START.json', dict(pid=os.getpid(), utc=H['now'](), source=source_pin,
                     council=council_pin, admission=admission_pin, available=available, visibility=visible,
                     consumers=current, comparisons=comparisons, guardsBefore=gb))
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        KEEP.mkdir(mode=0o700)
        keep_parent = os.open(KEEP.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(keep_parent)
        finally:
            os.close(keep_parent)
        intent_data = dict(status='EXACT_THREE_LEAF_INTENT_ROOT_KEEPERS_AND_RESTORE_REQUIRED',
                           source=source_pin, council=council_pin, roles=roles, parentsKeep=proof['parentsKeep'],
                           restoreContract=contract, start=start, guardsBefore=gb, actualRemoved=[])
        intent = emit(OUT, 'INTENT.json', intent_data)
        root_intent_pin = emit(KEEP, 'INTENT.json', intent_data)
        need(root_intent_pin['sha256'] == intent['sha256'], 'Root intent raw readback differs')
        root_intent = True  # emit has fsynced file/parent and authenticated full readback.
        current = consumers()
        visible = H['visibility'](paths)
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'], 'Reader/JVM appeared')
        need(parents_and_other_leaves() == parent_before and guards() == before, 'Pre-unlink bookends changed')
        free_before = H['availability']()
        for row in roles:
            p = Path(row['candidate']['path'])
            parent = os.open(p.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                compare_role(row)  # Full Root/SHM raw comparison and both SHA/CAS immediately before this leaf.
                need(identity(os.stat(p.name, dir_fd=parent, follow_symlinks=False)) == row['candidate']['identity'],
                     'Last candidate identity differs')
                need(identity(Path(row['rootKeeper']['path']).lstat()) == row['rootKeeper']['identity'],
                     'Last Root keeper identity differs')
                os.unlink(p.name, dir_fd=parent)
                removed.append(dict(role=row['role'], path=str(p), allocatedBytes=row['candidate']['identity']['allocatedBytes']))
                os.fsync(parent)  # A failure AFTER unlink remains a real partial removal, never a success.
            finally:
                os.close(parent)
        free_after = H['availability']()  # All candidate/keeper streaming FDs have closed before the counter.
        need(all(not os.path.lexists(p) for p in paths) and len(removed) == 3, 'Exact three absences required')
        need(parents_and_other_leaves() == parent_before and guards() == before, 'Post-unlink bookends changed')
        ga = emit(OUT, 'GUARDS-AFTER.json', dict(matches=True, state=before))
        outcome.update(status='THREE_DUPLICATES_RETIREMENT_DATA_VERIFIED', exitCode=0,
                       guardsMatch=True, guardsAfter=ga, allParentsKept=True,
                       freeBeforeUnlinks=free_before, freeAfterUnlinks=free_after)
    except BaseException as error:
        outcome['status'] = 'FAILED_AFTER_INTENT_PARTIAL_IF_LISTED' if root_intent or removed else 'PREFLIGHT_REFUSED'
        errors.append(repr(error))
        outcome['traceback'] = traceback.format_exc()
        if before is not None:
            try:
                outcome['guardsMatchAfterFailure'] = guards() == before
            except BaseException as other:
                outcome['afterFailureGuardError'] = repr(other)
    finally:
        outcome.update(pid=os.getpid(), utc=H['now'](), actualRemoved=removed,
                       actualSHMAllocatedRetired=sum(r['allocatedBytes'] for r in removed),
                       observedAbsent=[p for p in paths if not os.path.lexists(p)],
                       rootIntentDurable=root_intent, noAutomaticRestoreRetry=True,
                       wholeRestoreBeforeFutureSHMRead=True, rootKeepersAllKeep=True)
        try:
            custody = emit(OUT, 'CUSTODY.json', dict(status=outcome['status'], removed=removed,
                           roles=roles, restoreContract=contract, source=source_pin,
                           guardsMatch=outcome.get('guardsMatch'), rootIntentDurable=root_intent,
                           noPhysicalInodeTimeContinuityPromise=True, allOtherArtifactsKeep=True))
            outcome['custody'] = custody
            result_pin = emit(OUT, 'RESULT.json', outcome)
            if root_intent:
                for name in ['CUSTODY.json', 'RESULT.json']:
                    copied = emit(KEEP, name, load(OUT / name))
                    need(copied['sha256'] == file_pin(OUT / name)['sha256'], 'Root custody readback differs')
        except BaseException as error:
            outcome['exitCode'] = 1
            errors.append('Custody publication: ' + repr(error))
            emit(OUT, 'CUSTODY-FAILURE.json', dict(errors=errors, actualRemoved=removed,
                 observedAbsent=[p for p in paths if not os.path.lexists(p)], result=result_pin))
        finally:
            if locked:
                fcntl.flock(lock, fcntl.LOCK_UN)
            os.close(lock)
        release = emit(OUT, 'LOCK-RELEASED.json', dict(released=locked, pid=os.getpid(), utc=H['now'](),
                       result=result_pin, exitCode=outcome['exitCode'], errors=errors))
        if root_intent:
            try:
                copied = emit(KEEP, 'LOCK-RELEASED.json', load(OUT / 'LOCK-RELEASED.json'))
                need(copied['sha256'] == release['sha256'], 'Root release readback differs')
                closure = emit(KEEP, 'CLOSURE.json', dict(result=file_pin(KEEP / 'RESULT.json'),
                               custody=file_pin(KEEP / 'CUSTODY.json'), release=copied,
                               rawKeepersAllKeep=True, actualRemoved=removed, source=source_pin,
                               finalExitCode=outcome['exitCode'], errors=errors))
                emit(OUT, 'ROOT-CLOSURE-READBACK.json', dict(closure=closure, fullReadbackPassed=True))
            except BaseException as error:
                outcome['exitCode'] = 1
                errors.append('Post-release Root custody: ' + repr(error))
                emit(OUT, 'POST-RELEASE-CUSTODY-FAILURE.json', dict(errors=errors, actualRemoved=removed,
                     observedAbsent=[p for p in paths if not os.path.lexists(p)], release=release))
        emit(OUT, 'TERMINAL-STATUS.json', dict(exitCode=outcome['exitCode'], errors=errors,
             result=result_pin, release=release, actualRemoved=removed,
             status='CLOSED0' if outcome['exitCode'] == 0 else 'FAILED_OR_PARTIAL_NO_REPLAY'))
        print(json.dumps(dict(RESULT=result_pin, RELEASE=release, exitCode=outcome['exitCode'], errors=errors)), flush=True)
    return outcome['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ['pins-sha256', 'council', 'council-sha256', 'admission', 'admission-sha256']:
        parser.add_argument('--' + name, required=True)
    raise SystemExit(main(parser.parse_args()))
