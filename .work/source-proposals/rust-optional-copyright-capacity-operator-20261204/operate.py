"""SOURCE ONLY: optional COPYRIGHT text custody; never executes a Rust tool."""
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
SRC = B / 'resource-root-recovery-20261204/rust-optional-copyright-source-20261204'
OUT = B / 'rust-optional-copyright-operator-20261204-01'
KEEP = Path('/workspace/alldoc/.work/qualification/rust-optional-copyright-reference-retained-20261204-01')
DOC = Path('/workspace/alldoc/.tmp/native-rust-public-1.99.1/toolchain/share/doc/rust/COPYRIGHT.html')
FRAME = KEEP / 'COPYRIGHT.html.zst'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
HELPER = B / 'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2/operate.py'
PROFILE = HELPER.parent / 'PROTOCOL.json'
SCOPE = 'rust-optional-copyright-lossless-root-frame'
CAP = 1572864


def need(value, message):
    if not value:
        raise RuntimeError(message)


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size, allocatedBytes=s.st_blocks * 512,
                mode=stat.S_IMODE(s.st_mode), uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
                mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns,
                regular=stat.S_ISREG(s.st_mode), symlink=stat.S_ISLNK(s.st_mode))


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical metadata/text/code file required')
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as stream:
        s = os.fstat(stream.fileno())
        need(stat.S_ISREG(s.st_mode), 'Regular file required')
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        need(identity(s) == identity(os.fstat(stream.fileno())) == identity(p.lstat()), 'Changed during hash')
    return dict(path=str(p), bytes=s.st_size, sha256=digest)


def authenticate_lock(fd):
    before = os.fstat(fd)
    need(LOCK.resolve(strict=True) == LOCK, 'Nonphysical shared lock')
    named, after = LOCK.lstat(), os.fstat(fd)
    need(all(stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and
             (s.st_dev, s.st_ino) == (26, 952175) for s in (before, named, after)), 'Lock generation changed')
    need(identity(before) == identity(named) == identity(after), 'Lock FD/live-name mismatch')
    return dict(path=str(LOCK), identity=identity(named))


def main(args):
    need(not OUT.exists() and not KEEP.exists(), 'Original turn already exists; no replay')
    need(pin(HELPER)['sha256'] == 'da8835de71dcfb02ac7a6078cab438cf60a1ba179d525dbfaf86b199f995257a', 'Guard/codec donor changed')
    H = runpy.run_path(str(HELPER))
    need(pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136', 'Readonly profile changed')
    namespace = H['stream'].__globals__
    need(all(H[n].__globals__ is namespace for n in ['streamed_file', 'full_stream_compare']), 'Unexpected codec namespace')
    need(namespace['OUT'] == B / 'old9aac-unsigned2-reference-operator-20261204-01', 'Unexpected donor output')
    namespace['OUT'] = OUT  # Only this process's codec log destination; no old source/phase write.
    emit, verify, load = H['emit'], H['verify'], H['load']
    seal = pin(SRC / 'PINS.json')
    need(seal['sha256'] == args.pins_sha256, 'Source seal differs')
    packet = load(SRC / 'PINS.json')
    for row in packet['files']:
        need(Path(row['path']).parent == SRC, 'Unexpected source member')
        verify(row)
    code = next(r for r in packet['files'] if Path(r['path']).name == 'operate.py')
    need(pin(__file__)['sha256'] == code['sha256'], 'Running code differs')
    council_pin = verify(dict(path=args.council, bytes=Path(args.council).stat().st_size, sha256=args.council_sha256))
    council = load(args.council)
    need(council['decision'].startswith('ACCEPT') and council['scope'] == SCOPE and
         council['findings'] == [] and council['sourcePacketPins'] == seal, 'Exact independent CODE/contract council required')
    admission_pin = verify(dict(path=args.admission, bytes=Path(args.admission).stat().st_size, sha256=args.admission_sha256))
    data = load(args.admission)
    need(data['decision'] == 'ACCEPT' and data['scope'] == SCOPE and data['sourcePinsSha256'] == seal['sha256'],
         'Fresh source-bound admission required')
    minimum = dict(rootAdditionalBytes=1777664, shmAdditionalBytes=1048576, additionalRssBytes=268435456)
    need(all(type(data[k]) is int and data[k] >= value for k, value in minimum.items()), 'Full declared costs omitted')
    need(type(data['additionalMemoryBytesRequired']) is int and data['additionalMemoryBytesRequired'] >= sum(data[k] for k in minimum),
         'Shared memory model must receive full RSS plus both filesystem growth costs')
    need(type(data['memoryMaxBytes']) is int and data['memoryMaxBytes'] > 0, 'Integer actual memory maximum required')
    inputs = load(SRC / 'INPUTS.json')
    verify(inputs['assessment'])
    assessment = load(inputs['assessment']['path'])
    selected = assessment['selectedOptionalDoc']
    raw = dict(path=selected['path'], bytes=selected['bytes'], sha256=selected['recordedSourceHash'])
    need(raw == dict(path=str(DOC), bytes=14423589, sha256='d518ae2d76bc7a1f0cbf0069b8deafb56efc39c2614cab74a859ef0b467f8373') and
         selected['dev'] == 27 and selected['inode'] == 401642 and selected['allocatedBytes'] == 14426112 and
         selected['mode'] == 0o644 and selected['uid'] == selected['gid'] == 1000 and selected['nlink'] == 1,
         'Only exact installed optional COPYRIGHT document allowed')
    verify(inputs['sharedMemoryModule'])
    verify(inputs['sharedMemorySourceReview'])
    verify(inputs['sharedMemoryOperativeCouncil'])
    memory_module = runpy.run_path(inputs['sharedMemoryModule']['path'])
    memory_plan = memory_module['memory_plan']  # Exact Gibbs-owned reviewed function; no copied/forked memory algorithm.
    tool = load(PROFILE)['tool']
    need(set(load(PROFILE)['knownCurrentConsumerPaths']) <= {r['path'] for r in data['currentConsumers']},
         'Known current app consumer source omitted')

    def exact_doc():
        need(DOC.resolve(strict=True) == DOC, 'Selected document alias')
        need(identity(DOC.lstat()) == {k: selected[k] for k in identity(DOC.lstat())}, 'Selected document identity changed')
        verify(raw)  # TEXT only. No Rust binary/archive is opened or hashed.
        need(identity(DOC.lstat()) == {k: selected[k] for k in identity(DOC.lstat())}, 'Selected text changed after SHA')

    def toolchain_metadata():
        core, manifest_files = {}, {}
        for field, target, count in [('other149ReceiptFileMetadata', core, 149),
                                     ('allNonselectedManifestFileMetadata', manifest_files, 201)]:
            rows = assessment[field]
            need(len(rows) == count, 'Finite toolchain metadata scope differs')
            for relative, expected in rows.items():
                p = Path(expected['path'])
                need(p != DOC and p.is_absolute() and '..' not in p.parts, 'Core metadata scope error')
                actual = identity(p.lstat())  # Ordinary lstat only; never read/hash/execute core payloads.
                need(actual == {k: expected[k] for k in actual}, 'Preserved core/manifest-file metadata changed: ' + str(p))
                target[relative] = actual
        return dict(core149=core, manifestFile201=manifest_files)

    def consumers():
        return H['consumers'](data, [str(DOC)])

    def current_guard_view():
        need(pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136',
             'Original disk donor changed')
        original = load(PROFILE)
        verify(inputs['sharedMemoryOperativeCouncil'])
        authority = load(inputs['sharedMemoryOperativeCouncil']['path'])
        need(authority['decision'] == 'ACCEPT' and authority['scope'] == 'pdf-r4-app-test-unsigned-packaging',
             'Exact current packaging source authority required')
        need([r for r in authority['code'] if r['path'] == inputs['sharedMemoryModule']['path']] ==
             [inputs['sharedMemoryModule']], 'Source association does not bind the reviewed memory code')
        package = B / 'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204'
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
                 'Exact original source-metadata preimage differs')
            replacements[row['path']] = verify(row)  # Pinned council, never unverified admission overrides.
        need(len(replacements) == 4 and
             all(sum(row['path'] == path for row in original['protectedPins']) == 1 for path in replacements),
             'Exact four source-association rows required')
        view = json.loads(json.dumps(original))
        view['protectedPins'] = [dict(replacements[row['path']]) if row['path'] in replacements else row
                                 for row in view['protectedPins']]
        need({k: v for k, v in view.items() if k != 'protectedPins'} ==
             {k: v for k, v in original.items() if k != 'protectedPins'} and
             [r for r in view['protectedPins'] if r['path'] not in replacements] ==
             [r for r in original['protectedPins'] if r['path'] not in replacements],
             'A non-source guard/profile row changed')
        return view, dict(authority=inputs['sharedMemoryOperativeCouncil'],
                          originalDiskProfile=pin(PROFILE), replacementRows=list(replacements.values()),
                          otherProtectedPinCount=len(original['protectedPins']) - 4,
                          unchangedWatchPathCount=len(original['watchPaths']),
                          allOtherProtectedPinsAndAllProfileKeysUnchanged=True)

    def guards():
        lock_generation = authenticate_lock(lock)
        guard_view, association = current_guard_view()
        return dict(lockGeneration=lock_generation, rustMetadata=toolchain_metadata(),
                    receipt=verify(assessment['packageReceipt']),
                    manifests=[verify(r) for r in assessment['componentManifests']],
                    heldPrerequisite=verify(assessment['heldRustPrerequisite']),
                    packet=[verify(r) for r in packet['files']],
                    memorySource=verify(inputs['sharedMemoryModule']), memorySourceReview=verify(inputs['sharedMemorySourceReview']),
                    operativeMemoryCouncil=verify(inputs['sharedMemoryOperativeCouncil']),
                    currentSourceAssociation=association, productGuards=H['guards'](guard_view))

    def parents():
        return dict(parent=H['directory'](DOC.parent),
                    siblings={e.path: H['sig'](e.stat(follow_symlinks=False))
                              for e in os.scandir(DOC.parent) if e.path != str(DOC)})

    def root_capacity(raw_length):
        rounded = lambda n: ((n + 4095) // 4096) * 4096
        used = sum(rounded(p.stat().st_size) for p in KEEP.iterdir() if p.is_file() and p != FRAME)
        need(used + rounded(raw_length) <= 131072, 'Compact Root records/code/council cap exceeded')
        need(H['availability']()['freeBytes']['/workspace/alldoc'] >= rounded(raw_length) + 65536,
             'Root record and actual reserve do not fit')

    def root_record(name, obj):
        raw_bytes = (json.dumps(obj, sort_keys=True, indent=2) + '\n').encode()
        root_capacity(len(raw_bytes))
        return emit(KEEP, name, obj)

    def root_copy(row, name):
        verify(row)
        blob = Path(row['path']).read_bytes()
        root_capacity(len(blob))
        fd = os.open(KEEP / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, 'wb') as stream:
            stream.write(blob)
            stream.flush()
            os.fsync(stream.fileno())
        H['fsync_dir'](KEEP)
        copied = pin(KEEP / name)
        need(copied['bytes'] == row['bytes'] and copied['sha256'] == row['sha256'] and
             (KEEP / name).read_bytes() == blob, 'Root code/council byte readback differs')
        return dict(original=row, retained=copied, rawByteCmp=True)

    OUT.mkdir(mode=0o700)
    lock = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    locked, created, removed, before, result_pin = False, False, [], None, None
    errors = []
    result = dict(status='PREFLIGHT_NOT_ADMITTED', exitCode=1, errors=errors)
    try:
        first_lock = authenticate_lock(lock)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        under_lock = authenticate_lock(lock)
        available = H['availability']()
        need(available['freeBytes']['/workspace/alldoc'] >= data['rootAdditionalBytes'] and
             available['freeBytes']['/dev/shm'] >= data['shmAdditionalBytes'], 'Fresh full two-filesystem plan does not fit')
        memory = memory_plan(data)
        need(memory['fits'] and memory['additionalMemoryBytesRequired'] == data['additionalMemoryBytesRequired'],
             'Exact shared cache-aware full-cost memory plan does not fit')
        mp = emit(OUT, 'MEMORY-PLAN.json', memory)
        visibility = H['visibility']([str(DOC)])
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'], 'Visible selected reader/JVM')
        current = consumers()
        exact_doc()
        verify(tool)
        parent_before, before = parents(), guards()
        gb = emit(OUT, 'GUARDS-BEFORE.json', before)
        start = emit(OUT, 'START.json', dict(pid=os.getpid(), utc=H['now'](), source=seal, council=council_pin,
                     admission=admission_pin, available=available, memoryPlan=mp, visibility=visibility,
                     currentConsumers=current, lockBefore=first_lock, lockUnder=under_lock, guardsBefore=gb))
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        KEEP.mkdir(mode=0o700)
        created = True
        H['fsync_dir'](KEEP.parent)
        source_custody = root_copy(code, 'operate.py')
        council_custody = root_copy(council_pin, 'CODE-COUNCIL.json')
        frame, encode = H['streamed_file'](FRAME, [tool['path'], '-q', '-T1', '-3', str(DOC), '-c'],
                                             CAP, 'optional-doc-encode', root=True)
        verify(frame)
        exact_doc()
        decode_argv = [tool['path'], '-q', '-d', '-T1', str(FRAME), '-c']
        restored = H['full_stream_compare'](decode_argv, raw, 'optional-doc-independent-root-decode')
        exact_doc()
        verify(frame)
        need(guards() == before and parents() == parent_before, 'Codec-time preserved metadata/product bookends changed')
        digest = lambda obj: hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
        manifest_data = dict(status='OPTIONAL_DOC_FRAME_FULL_ROOT_STREAM_RECOVERY_VERIFIED', original=raw,
                             originalIdentity=selected, frame=frame, tool=tool, encode=encode,
                             independentRootStreamRestore=restored, decodeArgv=decode_argv,
                             restoreContract=load(SRC / 'RESTORE-CONTRACT.json'), source=seal,
                             sourceCustody=source_custody, councilCustody=council_custody,
                             metadataAssessment=inputs['assessment'], core149Digest=digest(before['rustMetadata']['core149']),
                             hostAndroid201Digest=digest(before['rustMetadata']['manifestFile201']),
                             originalReceipt=assessment['packageReceipt'], originalComponentEntry=assessment['originalReceiptEntry'],
                             heldPrerequisiteUnchanged=assessment['heldRustPrerequisite'], memoryPlan=memory,
                             sharedMemorySource=inputs['sharedMemoryModule'],
                             sharedMemoryReview=inputs['sharedMemorySourceReview'],
                             operativeMemoryCouncil=inputs['sharedMemoryOperativeCouncil'])
        manifest = root_record('MANIFEST.json', manifest_data)
        verify(manifest)
        need(load(KEEP / 'MANIFEST.json') == manifest_data, 'Root recovery manifest readback differs')
        visibility = H['visibility']([str(DOC)])
        need(not visibility['selectedFDOrMaps'] and not visibility['visibleGradleKotlinPids'], 'Selected reader/JVM appeared')
        consumers()
        exact_doc()
        verify(frame)
        need(guards() == before and parents() == parent_before, 'Pre-unlink metadata/product bookends changed')
        intent_data = dict(status='ONE_OPTIONAL_ROOT_DOC_UNLINK_INTENT', source=seal, original=raw,
                           originalIdentity=selected, durableRootManifest=manifest, frame=frame,
                           allCoreAndOtherDocsKeep=True, noRustExecutionOrPermissionChange=True)
        intent = emit(OUT, 'INTENT.json', intent_data)
        root_intent = root_record('INTENT.json', intent_data)
        need(root_intent['sha256'] == intent['sha256'], 'Root unlink intent readback differs')
        free_before = H['availability']()
        parent_fd = os.open(DOC.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            exact_doc()
            verify(frame)
            authenticate_lock(lock)
            need(identity(os.stat(DOC.name, dir_fd=parent_fd, follow_symlinks=False)) ==
                 {k: selected[k] for k in identity(DOC.lstat())}, 'Last named document CAS differs')
            os.unlink(DOC.name, dir_fd=parent_fd)
            removed.append(dict(path=str(DOC), allocatedBytes=14426112))
            os.fsync(parent_fd)
        finally:
            os.close(parent_fd)
        need(not os.path.lexists(DOC) and parents() == parent_before and guards() == before,
             'Post-unlink core/product/parent bookends changed')
        ga = emit(OUT, 'GUARDS-AFTER.json', dict(matches=True, state=before))
        result.update(status='OPTIONAL_ROOT_DOC_RETIRED_DATA_VERIFIED', exitCode=0, guardsMatch=True,
                      rootManifest=manifest, frame=frame, guardsAfter=ga, freeBeforeUnlink=free_before,
                      freeAfterUnlink=H['availability'](), noRustCorePayloadRead=True, heldWorkflowStillStopped=True)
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
                errors.append('Closure lock generation: ' + repr(error))
        result.update(pid=os.getpid(), utc=H['now'](), actualRemoved=removed,
                      actualRootFileAllocatedRetired=sum(x['allocatedBytes'] for x in removed),
                      candidateAbsent=not os.path.lexists(DOC), noAutomaticRetry=True,
                      originalReceiptManifestsAndHeldRustPrerequisiteKeep=True)
        try:
            result_pin = emit(OUT, 'RESULT.json', result)
            if created:
                copied = root_record('RESULT.json', result)
                need(copied['sha256'] == result_pin['sha256'], 'Root result readback differs')
        except BaseException as error:
            result['exitCode'] = 1
            errors.append('Custody publication: ' + repr(error))
            emit(OUT, 'CUSTODY-FAILURE.json', dict(errors=errors, actualRemoved=removed, candidateAbsent=not os.path.lexists(DOC)))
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
                       authenticatedNamedGeneration=result.get('lockGenerationBeforeRelease'), exitCode=result['exitCode'], errors=errors))
        if created:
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
