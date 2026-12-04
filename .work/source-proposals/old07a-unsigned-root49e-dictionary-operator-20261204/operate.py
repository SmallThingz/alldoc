"""Unexecuted SOURCE: one capped direct Root49e reference frame; Turing only."""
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
SRC = B / 'resource-root-recovery-20261204/old07a-unsigned-root49e-reference-source-20261204/dictionary-only-v1'
OUT = B / 'old07a-root49e-dictionary-operator-20261204-01'
KEEP = Path('/workspace/alldoc/.work/qualification/old07a-unsigned-root49e-reference-retained-20261204-01')
HELPER = B / 'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2/operate.py'
PROFILE = HELPER.parent / 'PROTOCOL.json'
A = B / 'app-only-07a92b7/.work/qualification/app-only-consumer-07a92b7-20261203/partial-app-retained/app-unsigned.apk'
DICT = Path('/workspace/alldoc/.work/qualification/markdown-caret-r4-stable-fullpair-20261203/signed-retained/target-signed.apk')
FRAME = KEEP / 'unsigned-4d94-from-root49e.apk.zst'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SCOPE = 'old07a-unsigned-root49e-dictionary-only'
CAP = 2097152  # Unproved attempt limit, not a prediction of frame size.


def need(value, message):
    if not value:
        raise RuntimeError(message)


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size, allocatedBytes=s.st_blocks * 512,
                mode=stat.S_IMODE(s.st_mode), uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
                mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns)


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required')
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode), 'Regular file required')
        sha = hashlib.file_digest(f, 'sha256').hexdigest()
        need(identity(s) == identity(os.fstat(f.fileno())) == identity(p.lstat()), 'File changed during hash')
    return dict(path=str(p), bytes=s.st_size, sha256=sha)


def authenticate_lock(fd):
    before = os.fstat(fd)
    need(LOCK.resolve(strict=True) == LOCK, 'Shared lock pathname is not physical')
    named = LOCK.lstat()
    after = os.fstat(fd)
    need(all(stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and
             (s.st_dev, s.st_ino) == (26, 952175) for s in (before, named, after)),
         'Shared lock live pathname or FD generation changed')
    need(identity(before) == identity(named) == identity(after), 'Shared lock FD/name association differs')
    return dict(path=str(LOCK), identity=identity(named))


def main(args):
    need(not OUT.exists() and not KEEP.exists(), 'Original turn exists; no replay')
    need(pin(HELPER)['sha256'] == 'da8835de71dcfb02ac7a6078cab438cf60a1ba179d525dbfaf86b199f995257a',
         'Maintained primitive changed')
    H = runpy.run_path(str(HELPER))
    need(pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136',
         'Maintained readonly product profile changed')
    # A fresh isolated Python namespace: redirect ONLY maintained codec diagnostic logs.
    # No on-disk old helper/profile/phase changes, and its run()/root_record() are never called.
    namespace = H['stream'].__globals__
    need(all(H[n].__globals__ is namespace for n in ['streamed_file', 'full_stream_compare']),
         'Codec helper namespace differs')
    need(namespace['OUT'] == B / 'old9aac-unsigned2-reference-operator-20261204-01', 'Unexpected original log binding')
    namespace['OUT'] = OUT
    emit, verify, load = H['emit'], H['verify'], H['load']
    seal = pin(SRC / 'PINS.json')
    need(seal['sha256'] == args.pins_sha256, 'Source seal differs')
    packet = load(SRC / 'PINS.json')
    for row in packet['files']:
        need(Path(row['path']).parent == SRC, 'Unexpected source member')
        verify(row)
    code = next(r for r in packet['files'] if Path(r['path']).name == 'operate.py')
    need(pin(__file__)['sha256'] == code['sha256'], 'Code differs from sealed code')
    council_pin = verify(dict(path=args.council, bytes=Path(args.council).stat().st_size, sha256=args.council_sha256))
    council = load(args.council)
    need(council['decision'].startswith('ACCEPT') and council['findings'] == [] and
         council['scope'] == SCOPE and council['sourcePacketPins'] == seal, 'Independent exact CODE/contract council required')
    admission_pin = verify(dict(path=args.admission, bytes=Path(args.admission).stat().st_size, sha256=args.admission_sha256))
    admission = load(args.admission)
    need(admission['decision'] == 'ACCEPT' and admission['scope'] == SCOPE and
         admission['sourcePinsSha256'] == seal['sha256'], 'Fresh source-bound admission required')
    minimum = dict(rootAdditionalBytes=2301952, shmAdditionalBytes=1048576, additionalRssBytes=268435456)
    need(all(type(admission[k]) is int and admission[k] >= v for k, v in minimum.items()), 'Full bounded costs omitted')
    idea = load(SRC / 'IDEA.json')
    qualification = [verify(idea[k]) for k in ['qualificationPins', 'mismatchProof', 'sourceHistoryAndReaders']]
    original_records = load(idea['sourceHistoryAndReaders']['path'])['originalMetadataPins']
    for row in original_records:
        verify(row)
    raw, dictionary = idea['candidate'], idea['dictionary']
    need(raw['path'] == str(A) and raw['bytes'] == 34521877 and raw['identity']['allocatedBytes'] == 34525184 and
         raw['sha256'] == '4d94b886ccf00f97f0551da5d8f952b06b40e3e74ff1e46c2480c8fc71f0d4bd' and
         dictionary['path'] == str(DICT) and dictionary['sha256'] == '49e045b829d1f5e66544354ee74660c915c9e42357aadc97c35e9ac5a0a2030b',
         'Only literal unsigned4d94 and Root49e dictionary allowed')
    known = {r['path'] for r in idea['currentConsumers']}
    need(known <= {r['path'] for r in admission['currentConsumers']}, 'Known current consumers omitted')
    tool = load(PROFILE)['tool']

    def exact(row):
        p = Path(row['path'])
        verify(row)
        need(identity(p.lstat()) == row['identity'] and stat.S_ISREG(p.lstat().st_mode) and
             row['identity']['nlink'] == 1 and row['identity']['uid'] == row['identity']['gid'] == 1000,
             'Recorded exact physical role changed')

    def consumers():
        return H['consumers'](admission, [str(A), str(A.parent)])

    def current_guard_view():
        need(pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136',
             'Original disk donor changed')
        original = load(PROFILE)
        authority_path = B / 'source-reviews/pdf-r4-app-test-apk-packager-20261204/memory-cache-planning-01/COUNCIL-CODE-ACCEPT.json'
        authority_pin = verify(dict(path=str(authority_path), bytes=6653,
                                   sha256='f44c77fcb663bf225674318000bd42bd5964e3b09e3ba9866519ffbeff11f3f5'))
        authority = load(authority_path)
        need(authority['decision'] == 'ACCEPT' and authority['scope'] == 'pdf-r4-app-test-unsigned-packaging',
             'Exact current packaging source authority required')
        package = B / 'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204'
        memory_code = dict(path=str(package / 'run-package.py'), bytes=23105,
                           sha256='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32')
        need([r for r in authority['code'] if r['path'] == memory_code['path']] == [memory_code],
             'Current source council code association differs')
        fields = dict(bindings='BINDINGS.json', command='ORDINARY-COMMAND.json', source='SOURCE.json', pins='PINS.json')
        expected_old = {
            'BINDINGS.json': (24443, '2f2a4b5b3927558855a61ad5b9b930be77f1d5a5b6515acaab26ce628e0c93f5'),
            'ORDINARY-COMMAND.json': (3942, '84dc5b76f5fa889965f165418ec376ec3c40d54e6569a57a2eca6939b802db96'),
            'SOURCE.json': (13891, '74f9822441a83400a657d578c85758e3e4d58d32e1010477de5c94513f4ac58e'),
            'PINS.json': (10138, '1bbb24752977020536bb6c4d79a17cdaf76a9823d2c4e9e7cfcc93b7e81e0850'),
        }
        replacements = {}
        for field, name in fields.items():
            row = authority[field]
            need(row['path'] == str(package / name), 'Unexpected current-source metadata path')
            old_rows = [r for r in original['protectedPins'] if r['path'] == str(package / name)]
            old_bytes, old_sha = expected_old[name]
            need(old_rows == [dict(path=str(package / name), bytes=old_bytes, sha256=old_sha)],
                 'Exact original source metadata differs')
            replacements[row['path']] = verify(row)
        need(len(replacements) == 4, 'Exactly four source-association rows required')
        view = json.loads(json.dumps(original))
        view['protectedPins'] = [dict(replacements[r['path']]) if r['path'] in replacements else r
                                 for r in view['protectedPins']]
        need({k: v for k, v in view.items() if k != 'protectedPins'} ==
             {k: v for k, v in original.items() if k != 'protectedPins'} and
             [r for r in view['protectedPins'] if r['path'] not in replacements] ==
             [r for r in original['protectedPins'] if r['path'] not in replacements],
             'A non-source profile row changed')
        return view, dict(authority=authority_pin, originalDiskProfile=pin(PROFILE),
                          sharedMemoryModule=memory_code,
                          replacementRows=list(replacements.values()), otherProtectedPinCount=len(original['protectedPins']) - 4,
                          unchangedWatchPathCount=len(original['watchPaths']), allOtherProfileKeysUnchanged=True)

    def guards():
        lock_generation = authenticate_lock(lock)
        guard_view, association = current_guard_view()
        exact(dictionary)
        return dict(lockGeneration=lock_generation, currentSourceAssociation=association,
                    products=H['guards'](guard_view), dictionary=dictionary,
                    packet=[verify(r) for r in packet['files']],
                    originalQualification=[verify(r) for r in qualification + original_records],
                    signedReferenceKeep=verify(idea['signedReferenceNotCandidate']),
                    unsignedRootCustody=H['snapshot_tree']('/workspace/alldoc/.work/qualification/old9aac-unsigned2-reference-retained-20261204-01'),
                    kotlinRootCustody=H['snapshot_tree']('/workspace/alldoc/.work/qualification/old0fe-kotlin-state-retirement-20261204-01'),
                    threeDupRootCustody=H['snapshot_tree']('/workspace/alldoc/.work/qualification/three-signed-shm-root-duplicates-retirement-20261204-01'))

    def parents():
        return dict(parent=H['directory'](A.parent),
                    siblings={e.path: H['sig'](e.stat(follow_symlinks=False))
                              for e in os.scandir(A.parent) if e.path != str(A)})

    def root_record(name, data):
        rounded = lambda n: ((n + 4095) // 4096) * 4096
        raw = (json.dumps(data, sort_keys=True, indent=2) + '\n').encode()
        used = sum(rounded(p.stat().st_size) for p in KEEP.iterdir() if p.suffix == '.json')
        need(used + rounded(len(raw)) <= 131072, 'Compact Root metadata cap exceeded')
        need(H['availability']()['freeBytes']['/workspace/alldoc'] >= rounded(len(raw)) + 65536,
             'Root record and declared reserve do not fit')
        return emit(KEEP, name, data)

    OUT.mkdir(mode=0o700)
    lock = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    locked, root_created, removed, before, result_pin = False, False, [], None, None
    errors = []
    result = dict(status='PREFLIGHT_NOT_ADMITTED', exitCode=1, errors=errors)
    try:
        lock_before = authenticate_lock(lock)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        lock_under = authenticate_lock(lock)
        available = H['availability']()
        _guard_view, memory_binding = current_guard_view()
        verify(memory_binding['sharedMemoryModule'])
        memory_module = runpy.run_path(memory_binding['sharedMemoryModule']['path'])
        maximum = int(available['memory.max'])
        need(type(maximum) is int and maximum > 0, 'Actual positive finite memory maximum required')
        memory_data = dict(additionalMemoryBytesRequired=sum(admission[k] for k in minimum),
                           memoryMaxBytes=maximum)
        memory = memory_module['memory_plan'](memory_data)
        memory_witness = emit(OUT, 'MEMORY-PLAN.json', dict(sourceBinding=memory_binding,
                              fullDeclaredCosts=memory_data, witness=memory))
        need(available['freeBytes']['/workspace/alldoc'] >= admission['rootAdditionalBytes'] and
             available['freeBytes']['/dev/shm'] >= admission['shmAdditionalBytes'],
             'Actual complete two-filesystem plan does not fit')
        need(memory['fits'] and memory['additionalMemoryBytesRequired'] == memory_data['additionalMemoryBytesRequired'],
             'Exact shared cache-aware full-cost memory plan does not fit')
        visibility = H['visibility']([str(A)])
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'], 'Reader/compiler visible')
        current = consumers()
        exact(raw)
        exact(dictionary)
        verify(tool)
        parent_before, before = parents(), guards()
        gb = emit(OUT, 'GUARDS-BEFORE.json', before)
        start = emit(OUT, 'START.json', dict(pid=os.getpid(), utc=H['now'](), source=seal, council=council_pin,
                     admission=admission_pin, visibility=visibility, currentConsumers=current, available=available,
                     sharedMemoryPlan=memory_witness,
                     lockBefore=lock_before, lockUnder=lock_under,
                     frameCap=CAP, signedTemporaryApkBytes=0, guardsBefore=gb))
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        KEEP.mkdir(mode=0o700)
        root_created = True
        H['fsync_dir'](KEEP.parent)  # Publish keeper-directory name before any raw unlink.
        frame, encode = H['streamed_file'](FRAME, [tool['path'], '-q', '-T1', '-3', '--patch-from=' + str(DICT), str(A), '-c'],
                                             CAP, 'one-direct-encode', root=True)
        verify(frame)  # Root file is fsynced, directory fsynced, and freshly reopened/hash-checked.
        exact(raw)
        exact(dictionary)
        decode_argv = [tool['path'], '-q', '-d', '-T1', '--patch-from=' + str(DICT), str(FRAME), '-c']
        restored = H['full_stream_compare'](decode_argv, raw, 'independent-root-full-decode')
        exact(raw)
        exact(dictionary)
        verify(frame)
        need(guards() == before and parents() == parent_before, 'Codec-time protected bookends changed')
        manifest_data = dict(status='CAPPED_ROOT_FRAME_COMPLETE_FULL_STREAM_RAW_CMP_PASS', source=seal,
                             originalUnsigned=raw, dictionary=dictionary, tool=tool, frame=frame,
                             encode=encode, independentRootStreamRestore=restored,
                             sharedMemorySource=memory_binding, fullSharedMemoryWitness=memory,
                             decodeArgv=decode_argv, restoreContract=load(SRC / 'RESTORE-CONTRACT.json'),
                             signedReferenceNotDictionaryAndNotCandidate=idea['signedReferenceNotCandidate'])
        manifest = root_record('MANIFEST.json', manifest_data)
        verify(manifest)
        need(load(KEEP / 'MANIFEST.json') == manifest_data, 'Root manifest authenticated readback differs')
        visibility = H['visibility']([str(A)])
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'], 'Reader/compiler appeared')
        consumers()
        exact(raw)
        exact(dictionary)
        verify(frame)
        need(guards() == before and parents() == parent_before, 'Pre-unlink protected bookends changed')
        intent_data = dict(status='ONE_EXACT_UNSIGNED_UNLINK_INTENT', source=seal, raw=raw,
                           rootManifest=manifest, frame=frame, dictionary=dictionary, allParentsKeep=True,
                           noSignedRefOrPairRetirement=True, wholeExactRestoreRequired=True)
        intent = emit(OUT, 'INTENT.json', intent_data)
        root_intent = root_record('INTENT.json', intent_data)
        need(root_intent['sha256'] == intent['sha256'], 'Durable Root intent differs')
        free_before = H['availability']()
        parent_fd = os.open(A.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            exact(raw)
            exact(dictionary)
            verify(frame)
            need(identity(os.stat(A.name, dir_fd=parent_fd, follow_symlinks=False)) == raw['identity'], 'Last named candidate CAS differs')
            authenticate_lock(lock)
            os.unlink(A.name, dir_fd=parent_fd)
            removed.append(dict(path=str(A), allocatedBytes=34525184))
            os.fsync(parent_fd)  # Failure remains FAIL with real removal recorded above.
        finally:
            os.close(parent_fd)
        need(not os.path.lexists(A) and parents() == parent_before and guards() == before, 'Post-unlink bookends changed')
        ga = emit(OUT, 'GUARDS-AFTER.json', dict(matches=True, state=before))
        result.update(status='ONE_UNSIGNED_RETIRED_DATA_VERIFIED', exitCode=0, rootManifest=manifest,
                      frame=frame, independentRootStreamRestore=restored, guardsMatch=True, guardsAfter=ga,
                      freeBeforeUnlink=free_before, freeAfterUnlink=H['availability']())
    except BaseException as error:
        result['status'] = 'FAILED_PARTIAL_IF_REMOVED_LISTED'
        errors.append(repr(error))
        result['traceback'] = traceback.format_exc()
        if before is not None:
            try:
                result['guardsMatchAfterFailure'] = guards() == before
            except BaseException as other:
                result['afterFailureGuardError'] = repr(other)
    finally:
        if locked:
            try:
                result['lockGenerationAtClosure'] = authenticate_lock(lock)
            except BaseException as error:
                result['exitCode'] = 1
                result['status'] = 'LOCK_GENERATION_CLOSURE_FAILED_PARTIAL_IF_LISTED'
                errors.append('Closure lock generation: ' + repr(error))
        result.update(pid=os.getpid(), utc=H['now'](), actualRemoved=removed, actualSHMAllocatedRetired=sum(x['allocatedBytes'] for x in removed),
                      candidateAbsent=not os.path.lexists(A), noAutomaticRetry=True, noSignedReferenceRetirement=True)
        try:
            result_pin = emit(OUT, 'RESULT.json', result)
            if root_created:
                copied = root_record('RESULT.json', result)
                need(copied['sha256'] == result_pin['sha256'], 'Root result raw readback differs')
        except BaseException as error:
            result['exitCode'] = 1
            errors.append('Custody publication: ' + repr(error))
            emit(OUT, 'CUSTODY-FAILURE.json', dict(errors=errors, actualRemoved=removed, candidateAbsent=not os.path.lexists(A)))
        finally:
            if locked:
                try:
                    result['lockGenerationBeforeRelease'] = authenticate_lock(lock)
                except BaseException as error:
                    result['exitCode'] = 1
                    errors.append('Pre-release lock generation: ' + repr(error))
                fcntl.flock(lock, fcntl.LOCK_UN)
            os.close(lock)
        release = emit(OUT, 'LOCK-RELEASED.json', dict(released=locked, pid=os.getpid(), utc=H['now'](), result=result_pin,
                       authenticatedNamedGeneration=result.get('lockGenerationBeforeRelease'),
                       exitCode=result['exitCode'], errors=errors))
        if root_created:
            try:
                copied = root_record('LOCK-RELEASED.json', load(OUT / 'LOCK-RELEASED.json'))
                need(copied['sha256'] == release['sha256'], 'Root release readback differs')
            except BaseException as error:
                result['exitCode'] = 1
                errors.append('Post-release Root custody: ' + repr(error))
                emit(OUT, 'POST-RELEASE-CUSTODY-FAILURE.json', dict(errors=errors, actualRemoved=removed, release=release))
        emit(OUT, 'TERMINAL-STATUS.json', dict(status='CLOSED0' if result['exitCode'] == 0 else 'FAILED_NO_REPLAY',
             exitCode=result['exitCode'], errors=errors, result=result_pin, release=release, actualRemoved=removed))
        print(json.dumps(dict(RESULT=result_pin, RELEASE=release, exitCode=result['exitCode'], errors=errors)), flush=True)
    return result['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ['pins-sha256', 'council', 'council-sha256', 'admission', 'admission-sha256']:
        parser.add_argument('--' + name, required=True)
    raise SystemExit(main(parser.parse_args()))
