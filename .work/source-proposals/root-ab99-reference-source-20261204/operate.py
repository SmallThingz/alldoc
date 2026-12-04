"""One exact Root ab99 reference; SOURCE ONLY until Turing's fresh admitted turn."""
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
HERE = Path(__file__).resolve().parent


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required')
    fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, 'rb') as f:
        s = os.fstat(f.fileno())
        signature = lambda x: (x.st_dev, x.st_ino, x.st_size, x.st_mtime_ns, x.st_ctime_ns,
                               x.st_mode, x.st_uid, x.st_gid, x.st_nlink, x.st_blocks)
        need(stat.S_ISREG(s.st_mode), 'Regular file required')
        sha = hashlib.file_digest(f, 'sha256').hexdigest()
        need(signature(s) == signature(os.fstat(f.fileno())) == signature(p.lstat()), 'Changed during hash')
    return dict(path=str(p), bytes=s.st_size, sha256=sha)


def checked(row, local=None):
    actual = pin(local or row['path'])
    need(all(actual[k] == row[k] for k in ('bytes', 'sha256')) and
         (local is not None or actual['path'] == row['path']), 'Exact pin differs')
    return actual


def inputs(args):
    b = json.loads((HERE / 'BINDINGS.json').read_bytes())
    source_pin = pin(HERE / 'SOURCE-PINS.json')
    need(source_pin['sha256'] == args.source_sha256, 'Exact source hash required')
    source = json.loads((HERE / 'SOURCE-PINS.json').read_bytes())
    for row in source['bundle']:
        relative = Path(row['path']).relative_to(Path(b['sourceRoot']))
        checked(row, HERE / relative)
    council_pin = pin(args.acceptance)
    need(council_pin['sha256'] == args.acceptance_sha256, 'Council bytes differ')
    council = json.loads(Path(args.acceptance).read_bytes())
    need(pin(args.acceptance) == council_pin and council['decision'] == 'ACCEPT' and
         council['scope'] == b['scope'] and council['findings'] == [] and
         council['sourceManifest'] == dict(path=b['sourceRoot'] + '/SOURCE-PINS.json',
                                        bytes=source_pin['bytes'], sha256=source_pin['sha256']),
         'Exact independent source council required')
    modules = {}
    for role, row in b['definitions'].items():
        retained = HERE / ('maintained-' + role + '.py')
        path = retained if retained.exists() else Path(row['path'])
        checked(row, path if retained.exists() else None)
        modules[role] = runpy.run_path(str(path))  # Definitions only; neither maintained main is called.
    memory_council = json.loads((HERE / 'SHARED-MEMORY-COUNCIL.json').read_bytes())
    need(pin(HERE / 'SHARED-MEMORY-COUNCIL.json')['sha256']==b['sharedMemoryCouncil']['sha256'] and
         memory_council['decision']=='ACCEPT' and b['definitions']['memory'] in memory_council['code'],
         'Operative council must bind the exact shared memory module')
    return b, source_pin, council_pin, modules['mapping'], modules['r2'], modules['memory'], memory_council


def resource_admission(args, b, source_pin, M, memory_module, result):
    row = pin(args.resource_admission)
    need(row['sha256'] == args.resource_admission_sha256, 'Admission bytes differ')
    a = json.loads(Path(args.resource_admission).read_bytes())
    need(pin(args.resource_admission) == row and a['decision'] == 'ACCEPT' and a['scope'] == b['scope'] and
         a['sourcePinsSha256'] == source_pin['sha256'] and a['mode'] == args.mode and
         a['phase'] == str(Path(b['phaseRoot']) / (args.mode + '-01')) and
         a['keeper'] == b['keeper'] and a['consumersReleased'] is True and a['allLiveOutputsCharged'] is True,
         'Fresh exact phase/source/resource/reader association required')
    now = M['utc']()
    import datetime
    issued = datetime.datetime.fromisoformat(a['issuedAt'])
    expires = datetime.datetime.fromisoformat(a['expiresAt'])
    current = datetime.datetime.fromisoformat(now)
    need(issued.tzinfo is not None and expires.tzinfo is not None and
         issued <= current < expires and 0 < (expires - issued).total_seconds() <= 300,
         'Fresh bounded UTC resource window required')
    for name in ('additionalBytesRequired', 'reserveBytes'):
        need(set(a[name]) == {'/workspace/alldoc', '/dev/shm'} and
             all(M['amount'](v) for v in a[name].values()), 'Exact typed two-filesystem ledger required')
    limits = b['limits']
    for name in ('recordMaxBytes', 'directoryMaxBytes', 'temporaryBytes', 'frameMaxBytes',
                 'frameAllocationAllowanceBytes', 'closureReserveBytes', 'childStderrMaxBytes'):
        need(a[name] == limits[name], 'Reviewed fixed cap differs: ' + name)
    for name in ('rssBudgetBytes', 'codecAddressSpaceLimitBytes', 'childTimeoutSeconds'):
        need(M['amount'](a[name]) and a[name] > 0, 'Positive RSS/AS/time budget required')
    need(a['childTimeoutSeconds'] <= 45 and a['rssBudgetIncludesPythonCodecAndBuffers'] is True,
         'Bounded maintained codec time and full RSS allowance required')
    need(a['codec'] == b['codec'], 'Qualified standard zstd tool differs')
    checked(a['codec'])
    root = limits['recordMaxBytes']['root'] + limits['directoryMaxBytes']['root']
    if args.mode == 'retire':
        root += limits['frameMaxBytes'] + limits['frameAllocationAllowanceBytes']
    else:
        root += b['candidate']['identity']['allocatedBytes']
    shm = limits['recordMaxBytes']['shm'] + limits['directoryMaxBytes']['shm']
    need(a['additionalBytesRequired']['/workspace/alldoc'] >= root and
         a['additionalBytesRequired']['/dev/shm'] >= shm and
         a['reserveBytes']['/workspace/alldoc'] >= b['rootReserveBytes'], 'Full implemented cost/reserve omitted')
    available = M['free_bytes']()
    for path in available:
        need(available[path] >= a['additionalBytesRequired'][path] + a['reserveBytes'][path], 'Fresh filesystem budget does not fit')
    need(isinstance(a['preservationPins'], list) and isinstance(a['currentConsumers'], list), 'Explicit existing roles/readers required')
    for guard in a['preservationPins']:
        need(guard['path'] != b['candidate']['pin']['path'], 'Selected raw belongs to explicit storage transition, not an absent-file fake guard')
        checked(guard)
    full_cost = a['rssBudgetBytes'] + sum(a['additionalBytesRequired'].values())
    need(type(a['additionalMemoryBytesRequired']) is int and a['additionalMemoryBytesRequired']==full_cost and
         type(a['memoryMaxBytes']) is int and a['memoryMaxBytes']>0,
         'Shared model must receive unchanged full RSS plus both filesystem growth costs and actual finite max')
    memory = memory_module['memory_plan'](a)  # Exact Gibbs-owned operative function; no local model fork.
    result['memoryAdmission'] = memory  # Original tool stdout retains a rejected witness before any phase exists.
    available['memoryPlan'] = memory
    need(memory['fits'] is True and memory['additionalMemoryBytesRequired']==full_cost,
         'Shared full-cost cache-aware memory plan does not fit')
    return a, row, available


def main(args):
    b, source_pin, council_pin, M, H, memory_module, memory_council = inputs(args)
    raw = {**b['candidate']['pin'], **b['candidate']['identity'], 'name': 'target-signed.apk'}
    raw_path, keeper = Path(raw['path']), Path(b['keeper'])
    profile = json.loads((HERE / 'FROZEN-R2-PROTOCOL.json').read_bytes())
    need(pin(HERE / 'FROZEN-R2-PROTOCOL.json')['sha256'] == b['originalProfile']['sha256'], 'Original profile copy differs')
    selected = [r for r in profile['protectedPins'] if r['path'] == raw['path']]
    need(selected == [b['candidate']['pin']], 'Exactly the selected original raw guard row required')
    # Bind only legitimate packager SOURCE metadata to its exact operative council.
    # No admission-supplied override, compiled-source retag or on-disk frozen-profile edit.
    metadata = {}
    packager = Path(b['definitions']['memory']['path']).parent
    for field, basename in (('bindings','BINDINGS.json'),('command','ORDINARY-COMMAND.json'),
                            ('source','SOURCE.json'),('pins','PINS.json')):
        current = memory_council[field]
        need(current['path']==str(packager/basename) and current==b['currentSourceGuardPins'][field],
             'Exact operative-council source metadata association differs')
        original = [r for r in profile['protectedPins'] if r['path']==current['path']]
        need(original==[b['originalSourceGuardPins'][field]], 'Exact original metadata row required once')
        metadata[current['path']] = current
    need(len(metadata)==4 and raw['path'] not in metadata, 'Only four literal metadata paths allowed')
    storage_profile = dict(profile)
    storage_profile['protectedPins'] = [metadata.get(r['path'],r) for r in profile['protectedPins'] if r['path'] != raw['path']]
    need(len(storage_profile['protectedPins']) == len(profile['protectedPins']) - 1, 'Only literal selected guard transition permitted')
    state = M['STATE']
    result = dict(status='FAILED', scope=b['scope'], mode=args.mode, sourcePins=source_pin,
                  council=council_pin, firstFailure=None, operation=None, preservationMatched=None, state=state)
    phase, a, result_pin, released = None, None, None, False
    lock = os.fdopen(os.open(b['lock'], os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC), 'r+b')
    try:
        M['verify_shared_lock'](lock, b)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        return 75
    except BaseException:
        lock.close()
        raise
    before = None
    def guards():
        M['verify_shared_lock'](lock, b)
        checked(b['originalProfile'])
        for row in b['dictionariesKeep']:
            checked(row)
        return dict(profile=H['guards'](storage_profile), extra=[checked(r) for r in a['preservationPins']],
                    parent=H['directory'](raw_path.parent),
                    siblings={p.name:H['sig'](p.lstat()) for p in raw_path.parent.iterdir() if p.name != raw_path.name})
    try:
        M['verify_shared_lock'](lock, b)
        a, admission_pin, available = resource_admission(args, b, source_pin, M, memory_module, result)
        visible = H['visibility']([raw['path'], str(raw_path.parent)])
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'], 'Visible selected reader/JVM; defer')
        need(set(b['knownCurrentConsumerPaths']) <= {r['path'] for r in a['currentConsumers']}, 'Named current readers omitted')
        for row in a['currentConsumers']:
            checked(row)
            data = Path(row['path']).read_bytes()
            need(raw['path'].encode() not in data and str(raw_path.parent).encode() not in data,
                 'Current reader still requires original selected raw path; restore/consumer successor needed')
        if args.mode == 'retire':
            M['source_row'](raw)
            need(not keeper.exists(), 'Keeper exists; retain failed/unqualified output, never replay')
        else:
            need(not os.path.lexists(raw_path), 'Never overwrite an existing or partial raw restore')
        candidate_phase = Path(a['phase'])
        need(not candidate_phase.exists(), 'Original phase exists; no replay')
        M['directory'](candidate_phase.parent.parent)
        M['track_directory'](candidate_phase.parent.parent)
        if not candidate_phase.parent.exists():
            M['track_directory'](candidate_phase.parent, new=True)
            candidate_phase.parent.mkdir(mode=0o700)
            M['fsync_dir'](candidate_phase.parent.parent)
        M['track_directory'](candidate_phase.parent)
        M['track_directory'](candidate_phase, new=True)
        candidate_phase.mkdir(mode=0o700)
        phase = candidate_phase
        M['fsync_dir'](phase.parent)
        before = guards()
        memory = memory_module['memory_plan'](a)
        result['memoryBeforeRoot'] = memory
        M['emit'](phase,'MEMORY-PLAN.json',memory,'shm',a)
        need(memory['fits'] is True and memory['additionalMemoryBytesRequired']==a['additionalMemoryBytesRequired'],
             'Shared memory recheck does not fit')
        available['memoryPlan'] = memory
        result['observedFreeBytesBefore'] = {p:available[p] for p in ('/workspace/alldoc','/dev/shm')}
        M['emit'](phase, 'START.json', dict(pid=os.getpid(), utc=M['utc'](), source=source_pin, council=council_pin,
                   admission=admission_pin, available=available, visibility=visible), 'shm', a)
        M['emit'](phase, 'GUARDS-BEFORE.json', before, 'shm', a)
        frame_path = keeper / 'target-signed.apk.zst'
        if args.mode == 'retire':
            M['directory'](keeper.parent)
            M['track_directory'](keeper.parent)
            M['track_directory'](keeper, new=True)
            keeper.mkdir(mode=0o700)
            M['fsync_dir'](keeper.parent)
            source = json.loads((HERE / 'SOURCE-PINS.json').read_bytes())
            retained = []
            originals = [(HERE / Path(r['path']).relative_to(Path(b['sourceRoot'])), keeper / 'source' / Path(r['path']).name)
                         for r in source['bundle']]
            originals += [(HERE / 'SOURCE-PINS.json', keeper / 'source/SOURCE-PINS.json'),
                          (Path(council_pin['path']), keeper / 'source/CODE-COUNCIL.json'),
                          (Path(admission_pin['path']), keeper / 'ENTRY-ADMISSION.json')]
            for role, row in b['definitions'].items():
                local = HERE / ('maintained-' + role + '.py')
                originals.append((local if local.exists() else Path(row['path']), keeper / 'source' / ('maintained-' + role + '.py')))
            block = os.statvfs('/workspace/alldoc').f_frsize
            copied_cost = sum(((p.stat().st_size + block - 1)//block)*block for p,_ in originals)
            need(copied_cost + b['compactProofRecordAllowance'] <= a['recordMaxBytes']['root'], 'Known durable inputs and compact proof records exceed cap')
            for src, dst in originals:
                retained.append(M['copy_record'](src, dst, a))
            M['directory_costs'](b, a)
            frame = M['encode'](raw, frame_path, 0, b, a, phase)
            need(frame_path.lstat().st_blocks*512 <= a['frameMaxBytes'] + a['frameAllocationAllowanceBytes'], 'Actual frame allocation exceeds cap')
            proof = M['decode_stream'](raw, frame, b, a, phase)
            need(proof['fullRawCmp'] is True and proof['eof'] is True and not proof['materializedFullFile'], 'Full independent Root stream proof required')
            intent = M['emit'](keeper, 'MANIFEST-AND-INTENT.json', dict(scope=b['scope'], source=source_pin,
                         council=council_pin, raw=raw, dictionary=b['dictionary'], frame=frame, proof=proof,
                         retained=retained, restoreContract=pin(keeper / 'source/RESTORE-CONTRACT.json'),
                         oldRawReaderRestorationRequired=True, noFullFileRestoreClaim=True), 'root', a)
            need(guards() == before, 'Pre-unlink protected state changed')
            M['source_row'](raw)
            checked(frame)
            checked(b['dictionary'])
            M['directory_costs'](b, a)
            parent_fd = os.open(raw_path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                final = os.stat(raw_path.name, dir_fd=parent_fd, follow_symlinks=False)
                expected = (raw['device'],raw['inode'],raw['bytes'],raw['mtimeNs'],raw['ctimeNs'],
                            raw['mode'],raw['uid'],raw['gid'],raw['links'],raw['allocatedBytes'])
                need(H['sig'](final)==expected and stat.S_ISREG(final.st_mode), 'Last selected identity differs')
                os.unlink(raw_path.name, dir_fd=parent_fd)
                state['unlinked'].append(raw)  # Actual successful unlink BEFORE fsync or receipt failures.
                os.fsync(parent_fd)
            finally:
                os.close(parent_fd)
            need(not os.path.lexists(raw_path), 'Literal raw path not absent')
            custody = M['emit'](keeper, 'CUSTODY.json', dict(status='ROOT_AB99_FRAME_VERIFIED_RAW_ABSENT', raw=raw,
                          dictionary=b['dictionary'], frame=frame, intent=intent, source=source_pin,
                          rawRemoved=True, originalParentsKept=True, independentFullFileRestore=False), 'root', a)
            result['operation'] = dict(custody=custody, frame=frame, logicalRetired=raw['bytes'],
                                        originalAllocatedBytes=raw['allocatedBytes'], netFreeSpaceMustBeObserved=True)
        else:
            need(args.custody_sha256, 'Exact actual custody hash required')
            cp = pin(keeper / 'CUSTODY.json')
            need(cp['sha256'] == args.custody_sha256, 'Accepted actual custody differs')
            c = json.loads((keeper / 'CUSTODY.json').read_bytes())
            need(pin(keeper / 'CUSTODY.json') == cp and c['status'] == 'ROOT_AB99_FRAME_VERIFIED_RAW_ABSENT' and
                 c['raw'] == raw and c['dictionary'] == b['dictionary'] and c['frame']['path'] == str(frame_path), 'Exact recoverable role differs')
            checked(c['frame']); checked(c['intent'])
            intent = json.loads(Path(c['intent']['path']).read_bytes())
            checked(c['intent'])
            need(intent['raw']==raw and intent['dictionary']==b['dictionary'] and intent['frame']==c['frame'] and
                 intent['source']==dict(path=b['sourceRoot']+'/SOURCE-PINS.json',bytes=source_pin['bytes'],sha256=source_pin['sha256']) and
                 intent['proof']==dict(name=raw['name'],bytes=raw['bytes'],sha256=raw['sha256'],eof=True,
                                       fullRawCmp=True,materializedFullFile=False), 'Typed complete original stream proof differs')
            for retained in intent['retained']: checked(retained['retained'])
            checked(intent['restoreContract'])
            fd = os.open(raw_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, raw['mode'])
            state['created'].append(str(raw_path))
            with os.fdopen(fd, 'wb', buffering=0) as out:
                M['decode_stream'](raw, c['frame'], b, a, phase, output=out)
                os.fchmod(out.fileno(), raw['mode']); os.fsync(out.fileno())
            os.utime(raw_path, ns=(raw['mtimeNs'],raw['mtimeNs']), follow_symlinks=False)
            with raw_path.open('rb') as restored: os.fsync(restored.fileno())
            M['fsync_dir'](raw_path.parent)
            restored_pin = checked(b['candidate']['pin'])
            st=raw_path.lstat()
            need(stat.S_IMODE(st.st_mode)==raw['mode'] and st.st_uid==raw['uid'] and st.st_gid==raw['gid'] and st.st_nlink==1 and st.st_mtime_ns==raw['mtimeNs'], 'Restored mode/owner/mtime differs')
            state['restored'].append(restored_pin)
            result['operation'] = dict(custody=cp, wholeRawRestored=restored_pin, exactMode=True,
                                       inodeAndCtimeContinuityClaimed=False)
        result['status'] = 'PASS'
    except BaseException as error:
        result['firstFailure'] = dict(type=type(error).__name__,message=str(error),traceback=traceback.format_exc())
    finally:
        if before is not None:
            try:
                result['preservationMatched'] = guards() == before
                need(result['preservationMatched'], 'Final protected state changed')
                if args.mode=='retire':
                    if state['unlinked']: need(not os.path.lexists(raw_path), 'Successful unlink no longer absent')
                    else: M['source_row'](raw)
                if result['status']=='PASS' and args.mode=='restore': checked(b['candidate']['pin'])
                M['directory_costs'](b,a)
                M['emit'](phase,'GUARDS-AFTER.json',dict(matches=True,state=guards()),'shm',a)
            except BaseException as error:
                result['preservationMatched']=False;result['status']='FAILED'
                state['closureErrors'].append(dict(type=type(error).__name__,message=str(error)))
        if state['closureErrors']: result['status']='FAILED'
        try:
            result['observedFreeBytesAfter']=M['free_bytes']()
        except BaseException as error:
            result['status']='FAILED';state['closureErrors'].append(dict(step='free-space-readback',message=str(error)))
        result['rssIsNotMeasuredConcurrentPeak']=True
        if phase is not None:
            try:
                result_pin=M['emit'](phase,'RESULT.json',result,'shm',a,closing=True)
            except BaseException as error:
                result['status']='FAILED';state['closureErrors'].append(dict(step='result-write',message=str(error)))
        try:
            fcntl.flock(lock,fcntl.LOCK_UN);lock.close();released=True
        except BaseException as error:
            result['status']='FAILED';state['closureErrors'].append(dict(step='kernel-release',message=str(error)))
            try: lock.close()
            except BaseException: pass
        if phase is not None:
            try:
                M['emit'](phase,'LOCK-RELEASED.json',dict(released=released,result=result_pin,utc=M['utc'](),
                           closureErrors=state['closureErrors']),'shm',a,closing=True)
            except BaseException as error:
                result['status']='FAILED';state['closureErrors'].append(dict(step='release-receipt',message=str(error)))
        result['kernelReleased']=released
        print(json.dumps(result,sort_keys=True),flush=True)
    return 0 if result['status']=='PASS' and released else 1


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('mode',choices=('retire','restore'))
    for key in ('source-sha256','acceptance','acceptance-sha256','resource-admission','resource-admission-sha256'):
        parser.add_argument('--'+key,required=True)
    parser.add_argument('--custody-sha256')
    raise SystemExit(main(parser.parse_args()))
