"""Three fixed historical class trees. No action before exact Source/admission validation."""
import argparse
import ast
import fcntl
import hashlib
import importlib.util
import json
import os
import stat
import sys
import time
import types
from pathlib import Path

S = Path(__file__).absolute().parent
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')


def auth(row):
    p = Path(row['path'])
    if not p.is_absolute() or p.resolve(strict=True) != p:
        raise ValueError('Nonphysical authority')
    fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        before = os.fstat(fd); h = hashlib.sha256(); total = 0
        while True:
            data = os.read(fd, 65536)
            if not data:
                break
            total += len(data); h.update(data)
        keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
        if not stat.S_ISREG(before.st_mode) or any(getattr(before, k) != getattr(os.fstat(fd), k)
                or getattr(before, k) != getattr(p.lstat(), k) for k in keys):
            raise ValueError('Authority generation changed')
        if (total, h.hexdigest()) != (row['bytes'], row['sha256']):
            raise ValueError('Authority bytes changed')
    finally:
        os.close(fd)


def plain_pin(p):
    raw = Path(p).read_bytes()
    row = dict(path=str(Path(p).absolute()), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
    auth(row); return row


def auth_bytes(row,cap=8388608):
    p=Path(row['path'])
    if p.resolve(strict=True)!=p or row['bytes']>cap:raise ValueError('Physical bounded authority')
    fd=os.open(p,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        before=os.fstat(fd)
        with os.fdopen(os.dup(fd),'rb') as stream:data=stream.read(cap+1)
        keys=('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
        if not stat.S_ISREG(before.st_mode) or any(getattr(before,k)!=getattr(os.fstat(fd),k)
                or getattr(before,k)!=getattr(p.lstat(),k) for k in keys):raise ValueError('Authority generation')
        if len(data)!=row['bytes'] or hashlib.sha256(data).hexdigest()!=row['sha256']:raise ValueError('Authority same-buffer SHA')
        return data
    finally:os.close(fd)


def lock_check(fd):
    for st in (os.fstat(fd), LOCK.lstat()):
        if not stat.S_ISREG(st.st_mode) or (st.st_dev, st.st_ino, st.st_uid, st.st_gid, st.st_nlink,
                stat.S_IMODE(st.st_mode)) != (26, 952175, 1000, 1000, 1, 0o600):
            raise ValueError('Physical named lock changed')


def critical_write(path, data, size):
    raw = (json.dumps(data, sort_keys=True, separators=(',', ':')) + '\n').encode()
    if len(raw) > size - 40:
        raise ValueError('Critical frame payload cap')
    payload = len(raw).to_bytes(8, 'big') + hashlib.sha256(raw).digest() + raw
    payload += bytes(size - len(payload))
    fd = os.open(path, os.O_RDWR | os.O_NOFOLLOW)
    try:
        if os.fstat(fd).st_size != size:
            raise ValueError('Reserved frame length changed')
        if os.pwrite(fd, payload, 0) != size:
            raise OSError('Short critical frame write')
        os.fsync(fd)
    finally:
        os.close(fd)
    return plain_pin(path)


def allocated(root):
    return sum(p.lstat().st_blocks * 512 for p in [root] + list(root.rglob('*')))


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--mode', choices=['CUSTODY', 'RETIRE', 'RESTORE'], required=True)
    for name in ('source-sha256', 'council', 'council-sha256', 'admission', 'admission-sha256'):
        p.add_argument('--' + name, required=True)
    args = p.parse_args()
    source = plain_pin(S / 'PINS.json')
    if source['sha256'] != args.source_sha256:
        raise ValueError('Exact Source required')
    seal = json.loads(auth_bytes(source))
    for row in seal['files']:
        auth(row)
    council_pin = plain_pin(Path(args.council)); admission_pin = plain_pin(Path(args.admission))
    if council_pin['sha256'] != args.council_sha256 or admission_pin['sha256'] != args.admission_sha256:
        raise ValueError('Council/admission SHA')
    council = json.loads(auth_bytes(council_pin)); admission = json.loads(auth_bytes(admission_pin))
    if council['decision'] not in ('ACCEPT', 'ACCEPT_SOURCE_ONLY') or council['findings'] or council['sourceManifest'] != source:
        raise ValueError('Source council differs')
    # Authenticate the complete implementation before importing any candidate definitions.
    library_row=next(x for x in seal['files'] if x['path']==str(S/'class_custody.py'))
    r=types.ModuleType('fixed_class_storage');r.__file__=library_row['path']
    exec(compile(auth_bytes(library_row),library_row['path'],'exec'),r.__dict__)
    r.need(council['scope'] == r.SCOPE and r.pin(Path(__file__)) in seal['files'], 'Code/scope Source association')
    config_row = next(x for x in seal['files'] if x['path'] == str(S / 'INPUTS.json'))
    config = r.read(config_row); mode = args.mode
    r.need(admission['source'] == source and admission['council'] == council_pin and admission['mode'] == mode
           and admission['operator'] == 'Turing' and admission['operatorPid'] == os.getppid()
           and sys.dont_write_bytecode is True
           and admission['literalArgv'] == [sys.executable,'-B',str(Path(__file__).absolute())] + sys.argv[1:]
           and admission['knownConsumersReconciled'] is True and admission['lastReaderClosed'] is True,
           'Fresh actual operator/admission/consumer contract')
    r.need(admission['lastReaderClosures'] and admission['legacyRawReadersInactive'] is True,
           'Existing actual last-reader closure evidence required')
    authority = seal['files'] + [source, council_pin, admission_pin, config['model'], config['recordedCAS']]
    for item in config['maps']:
        authority += list(item['originalRecords'].values()) + [item['collection']]
    authority += admission['lastReaderClosures']
    tree = ast.parse(auth_bytes(config['model']))
    definitions = [x for x in tree.body if isinstance(x, ast.FunctionDef) and x.name in ('require', 'memory_plan')]
    r.need(len(definitions) == 2, 'Maintained memory authority definitions')
    ns = dict(Path=Path, os=os, time=time)
    exec(compile(ast.Module(body=definitions, type_ignores=[]), config['model']['path'], 'exec'), ns)
    bulk = Path(config['bulkRoot']); critical = Path(config['criticalRoot']) / (mode.lower() + '-01')
    area = bulk / (mode.lower() + '-01')
    lockfd = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    held = False; owned = False; critical_owned = False; keeperfd = None; manifestfd = None; error = None
    result_pin = None; terminal_pin = None; release_pin = None; detail = {}; removed = []; created = []
    bill = config['bill'][mode]; started = time.time_ns(); free_before = None
    epoch = {}
    def freeze_authority():
        for row in authority:
            auth(row); epoch[row['path']] = r.gen(Path(row['path']).lstat())
    def check_source(whole=True):
        for row in authority:
            if whole:
                auth(row)
            else:
                r.need(r.gen(Path(row['path']).lstat()) == epoch[row['path']], 'Frozen authority generation')
        lock_check(lockfd)
    def quota():
        r.need(allocated(area) <= config['bulkRecordCap'] + config['manifestCap'] + config['archiveBoundCap'],
               'Full own bulk quota; preserve all outputs')
    def progress(name, index):
        path = area / name
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND | os.O_NOFOLLOW, 0o600)
        try:
            raw = (str(index) + '\n').encode(); r.need(os.write(fd, raw) == len(raw), 'Progress short write'); os.fsync(fd)
        finally:
            os.close(fd)
        quota()
    def protect():
        record = r.read(config['recordedCAS']); rows = []
        for entry in record['pins']:
            path = entry['pin']['path']
            # Exact class/native anchors remain frozen; legitimate current docs/HEAD are fresh bookends.
            if path.endswith(('.class', '.kotlin_module', '.so')):
                r.verify(entry['pin'])
            rows.append(r.pin(path))
        return hashlib.sha256(r.encoded(rows)).hexdigest()
    try:
        lock_check(lockfd); fcntl.flock(lockfd, fcntl.LOCK_EX | fcntl.LOCK_NB); held = True; lock_check(lockfd)
        freeze_authority(); check_source(); r.need(not area.exists() and not critical.exists(), 'Existing phase: collect original only')
        if mode=='CUSTODY':r.need(not bulk.exists() and not Path(config['criticalRoot']).exists(),'Existing custody family: no replay')
        bulk.mkdir(mode=0o700, exist_ok=True); r.need(bulk.resolve(strict=True) == bulk, 'Bulk alias')
        area.mkdir(mode=0o700); owned = True; r.syncdir(bulk)
        gross = sum(bill.values())
        plan = ns['memory_plan'](dict(additionalMemoryBytesRequired=gross,
                                     memoryMaxBytes=int(Path('/sys/fs/cgroup/memory.max').read_text())))
        r.emit(area / 'MEMORY-PLAN.json', plan)
        r.need(plan['fits'], 'Full unchanged5b model does not fit')
        for root, key in [(Path('/workspace/alldoc'), 'RootBytes'), (r.B, 'SHMBytes')]:
            v = os.statvfs(root)
            r.need(v.f_bavail * v.f_frsize >= bill[key] + config['retainedFloors'][key], 'Actual full FS/floor fit')
        critical.parent.mkdir(mode=0o700, exist_ok=True)
        r.need(critical.parent.resolve(strict=True) == critical.parent, 'Critical parent alias')
        critical.mkdir(mode=0o700); critical_owned = True
        for name, size in r.SLOTS.items():
            fd = os.open(critical / (name + '.frame'), os.O_CREAT | os.O_EXCL | os.O_RDWR | os.O_NOFOLLOW, 0o600)
            try:
                os.posix_fallocate(fd, 0, size); os.fsync(fd)
            finally:
                os.close(fd)
            critical_write(critical / (name + '.frame'), dict(status='RESERVED'), size)
        r.syncdir(critical); r.syncdir(critical.parent)
        before = protect(); r.emit(area / 'START.json', dict(source=source, council=council_pin, admission=admission_pin,
               mode=mode, pid=os.getpid(), startedNs=started, protectionDigest=before))
        free_before = os.statvfs(r.B).f_bavail * os.statvfs(r.B).f_frsize
        if mode == 'CUSTODY':
            manifest = r.snapshot(config)
            manifest.update(source=source, council=council_pin, admission=admission_pin)
            manifest_pin = r.emit(area / 'MANIFEST.json', manifest, config['manifestCap'])
            detail=dict(manifest=manifest_pin,unqualifiedArchivePath=str(area/'classes.tar.gz'),archiveQualified=False)
            tar_bytes = r.tar_bound(manifest); bound = r.gzip_bound(tar_bytes)
            # This is an explicitly bounded attempt, not a promised compression ratio.
            # The sink fails before a write would exceed the complete gzip-byte cap.
            output_cap=min(bound,config['archiveWriteCap'])
            full = ((output_cap + 4095) // 4096) * 4096 + config['manifestCap'] + config['bulkRecordCap'] + config['sourceCheckpointCap'] + config['directoryAllowance'] + config['operationReserve']
            r.need(full <= bill['SHMBytes'], 'Full archive headers/padding/encoding/records budget')
            archive = r.build_archive(area / 'classes.tar.gz', manifest, output_cap)
            detail['archive']=archive
            keeperfd = os.open(archive['path'], os.O_RDONLY | os.O_NOFOLLOW)
            r.verify_archive(archive, manifest, r.compare_raw, keeperfd)
            detail = dict(archive=archive, manifest=manifest_pin, members=4692, tarBytes=tar_bytes,
                          uncappedGzipWorstCaseBytes=bound,archiveWriteHardCap=output_cap,
                          archiveQualified=True,compressionRatioCredit=False,rawUnlinked=False,actualFreedBytes=0)
        else:
            prior = r.read(admission['custody'])
            custody = r.closed(prior, 'CUSTODY')
            authority += [admission['custody']] + [prior[k] for k in ('result','terminal','release','collection')]
            r.need(custody['source'] == source, 'Same Source original custody only')
            archive = custody['archive']; manifest_pin = custody['manifest']; manifest = r.read(manifest_pin)
            detail=dict(archive=archive,manifest=manifest_pin)
            authority.append(manifest_pin)
            manifestfd = os.open(manifest_pin['path'], os.O_RDONLY | os.O_NOFOLLOW)
            manifestgen = r.gen(os.fstat(manifestfd))
            r.keeper_check(manifestfd, manifest_pin, manifestgen)
            r.need(r.fd_hash(manifestfd) == (manifest_pin['bytes'],manifest_pin['sha256']), 'Held manifest original')
            fixed = r.fixed_maps(config)
            r.need([{k: x[k] for k in ('role','name','archiveName','path','bytes','sha256')} for x in manifest['files']] == fixed,
                   'Original whole member maps differ')
            keeperfd = os.open(archive['path'], os.O_RDONLY | os.O_NOFOLLOW)
            r.verify_archive(archive, manifest, held_fd=keeperfd)
            if mode == 'RETIRE':
                # An unused wrapper is not an admission authority. It remains restore-required.
                transition_pin=admission.get('consumerTransition')
                if transition_pin is not None:
                    transition = r.read(transition_pin); tc = r.read(transition['council'])
                    r.need(transition['kind'] == 'ACCEPTED_HISTORICAL_CLASS_STORAGE_CONSUMER'
                           and transition['producerSource'] == source and transition['member_maps'] == manifest['member_maps']
                           and tc['decision'] in ('ACCEPT','ACCEPT_SOURCE_ONLY') and tc['findings'] == []
                           and tc['sourceManifest'] == transition['sourceManifest']
                           and tc['historyStorage'] == dict(producerSource=source, verifier=r.pin(Path(r.__file__)),
                                                           member_maps=manifest['member_maps']),
                           'Optional reviewed historical reader Source variant differs')
                    ts = r.read(transition['sourceManifest'])
                    for row in ts['files']:r.verify(row)
                    authority += [transition_pin,transition['council'],transition['sourceManifest']] + ts['files']
                freeze_authority()
                r.verify_archive(archive, manifest, r.compare_raw, keeperfd)
                net_cost = allocated(bulk) + allocated(Path(config['criticalRoot'])) + allocated(S) + config['netFutureHeadroomBytes']
                raw_alloc = sum(x['allocatedBytes'] for x in manifest['files'])
                r.need(raw_alloc - net_cost >= config['minimumNetSHMBytes'], 'Measured custody cost/net gate; raw KEEP')
                r.emit(area / 'INTENT.json', dict(source=source, custody=admission['custody'], transition=transition_pin,
                       archive=archive, manifest=manifest_pin, rawAllocated=raw_alloc, measuredNewCosts=net_cost,
                       requiredNet=config['minimumNetSHMBytes'],legacyRestoreRequired=True,mutationStarted=False))
                def retire_one(row, blocks, kfd, kgen):
                    fd = r.raw_fd(row); parent = Path(row['path']).parent
                    parentfd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
                    try:
                        h = hashlib.sha256(); n = 0
                        for data in blocks:
                            raw = os.read(fd, len(data)); r.need(raw == data, 'Last raw/archive compare')
                            n += len(raw); h.update(raw)
                        r.need(not os.read(fd, 1) and (n,h.hexdigest()) == (row['bytes'],row['sha256']), 'Last raw EOF/SHA')
                        check_source(False); r.keeper_check(kfd, archive, kgen)
                        r.keeper_check(manifestfd, manifest_pin, manifestgen)
                        r.need((os.fstat(parentfd).st_dev,os.fstat(parentfd).st_ino) == (parent.stat().st_dev,parent.stat().st_ino), 'Parent CAS')
                        r.need(r.gen(os.fstat(fd)) == r.gen(os.stat(Path(row['path']).name,dir_fd=parentfd,follow_symlinks=False)) == row['generation'], 'Last raw FD/name CAS')
                        os.unlink(Path(row['path']).name, dir_fd=parentfd)
                        removed.append(len(removed)); progress('REMOVED-INDICES.jsonl', removed[-1])
                        os.fsync(parentfd)
                    finally:
                        try:os.close(fd)
                        finally:os.close(parentfd)
                r.verify_archive(archive, manifest, retire_one, keeperfd)
                r.need(len(removed) == 4692 and all(not os.path.lexists(x['path']) for x in manifest['files']), 'Whole retirement state')
                r.tree_state(manifest, True)
                detail = dict(archive=archive, manifest=manifest_pin, removed=4692, rawAbsent=True,
                              legacyRestoreRequired=True,
                              observedFreeAfterRawFDsClosed=os.statvfs(r.B).f_bavail * os.statvfs(r.B).f_frsize,
                              freeBefore=free_before, preUnlinkMeasuredNetPlan=raw_alloc-net_cost)
            else:
                retirement = r.read(admission['retirement']); retired = r.closed(retirement, 'RETIRE')
                r.need(retired['source'] == source and retired['archive'] == archive and retired['manifest'] == manifest_pin
                       and retired['removed'] == 4692,'Actual original retirement required for restore')
                authority += [admission['retirement']] + [retirement[k] for k in ('result','terminal','release','collection')]
                freeze_authority(); r.tree_state(manifest, True)
                r.emit(area/'RESTORE-INTENT.json',dict(source=source,retirement=admission['retirement'],
                       archive=archive,manifest=manifest_pin,admission=admission_pin,absentOnly=True))
                def restore_one(row, blocks, kfd, kgen):
                    r.keeper_check(kfd, archive, kgen); check_source(False)
                    r.keeper_check(manifestfd, manifest_pin, manifestgen)
                    parent = Path(row['path']).parent
                    need_dirs = {x['path']: x for x in manifest['directories']}
                    r.need(str(parent) in need_dirs and parent.resolve(strict=True) == parent, 'Restore parent physical role')
                    parentfd = os.open(parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);fd=None
                    try:
                        r.need((os.fstat(parentfd).st_dev,os.fstat(parentfd).st_ino)==(parent.stat().st_dev,parent.stat().st_ino),'Restore parent CAS')
                        fd = os.open(Path(row['path']).name, os.O_RDWR | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600,dir_fd=parentfd)
                        created.append(len(created)); progress('CREATED-INDICES.jsonl',created[-1])
                        h=hashlib.sha256(); n=0
                        with os.fdopen(fd,'wb',closefd=False) as out:
                            for data in blocks:
                                out.write(data); h.update(data); n+=len(data)
                            out.flush()
                        r.need((n,h.hexdigest()) == (row['bytes'],row['sha256']), 'Restore member SHA')
                        os.fchmod(fd,row['generation'][7]); os.utime(fd,ns=(row['atimeNs'],row['generation'][3]))
                        r.need((os.fstat(fd).st_uid,os.fstat(fd).st_gid)==tuple(row['generation'][5:7]),'Restore ownership')
                        r.need(r.fd_hash(fd)==(row['bytes'],row['sha256']),'Independent restored FD readback')
                        os.utime(fd,ns=(row['atimeNs'],row['generation'][3]))
                        r.need(r.gen(os.fstat(fd))==r.gen(os.stat(Path(row['path']).name,dir_fd=parentfd,follow_symlinks=False)),'Restored FD/name CAS')
                        os.fsync(fd)
                    finally:
                        try:
                            if fd is not None:os.close(fd)
                        finally:
                            try:os.fsync(parentfd)
                            finally:os.close(parentfd)
                r.verify_archive(archive, manifest, restore_one, keeperfd)
                for directory in reversed(manifest['directories']):
                    st=Path(directory['path']).lstat()
                    r.need(stat.S_ISDIR(st.st_mode) and st.st_uid==st.st_gid==1000,'Restored directory ownership')
                    os.chmod(directory['path'],directory['generation'][7],follow_symlinks=False)
                    os.utime(directory['path'],ns=(directory['atimeNs'],directory['generation'][3]),follow_symlinks=False)
                    r.syncdir(directory['path'])
                r.need(len(created)==4692,'Whole restore count'); r.tree_state(manifest, False)
                detail=dict(archive=archive,manifest=manifest_pin,restored=4692,newPhysicalInodes=True)
        check_source(); r.need(protect() == before, 'Nonselected/frozen protection changed'); quota()
    except BaseException as exc:
        error = type(exc).__name__ + ': ' + str(exc)
    finally:
        failures = []
        if held:
            try:
                check_source()
                if owned and 'before' in locals():
                    r.need(protect() == before,'Closure nonselected/frozen protection changed')
                if keeperfd is not None and detail.get('archive'):
                    r.verify(detail['archive'])
            except BaseException as exc:
                failures.append('closure: '+str(exc)); error=error or str(exc)
        error_pin = None
        if owned and error:
            try:
                error_pin = r.emit(area/'FAILURE.json',dict(error=error,removedIndices=removed,createdIndices=created))
            except BaseException as exc:
                failures.append('failure-report: '+str(exc))
        if critical_owned:
            try:
                result_pin=critical_write(critical/'RESULT.frame',dict(status=mode+'_CLOSED0' if not error and not failures else mode+'_FAILED',
                    mode=mode,pid=os.getpid(),source=source,council=council_pin,admission=admission_pin,
                    externallyCollectedExitNotInferred=True,
                    errors=[] if not error and not failures else ['FAILURE; see bulk report'],failure=error_pin,
                    bulk=str(area),removed=len(removed),created=len(created),detail=detail,
                    **{k:v for k,v in detail.items() if k in ('archive','manifest','rawAbsent')}),r.SLOTS['RESULT'])
            except BaseException as exc:
                failures.append('result-frame: '+str(exc))
            try:
                terminal_pin=critical_write(critical/'TERMINAL.frame',dict(status='OBSERVED_LOCAL_DRIVER_TERMINAL',
                    pid=os.getpid(),mode=mode,result=result_pin,exitCode=0 if not error and not failures else 1,
                    externallyCollectedExitNotInferred=True,
                    errorCount=len(failures)+(1 if error else 0)),r.SLOTS['TERMINAL'])
            except BaseException as exc:
                failures.append('terminal-frame: '+str(exc))
        for ownedfd in (keeperfd,manifestfd):
            if ownedfd is not None:
                try:os.close(ownedfd)
                except BaseException as exc:failures.append('owned-fd-close: '+str(exc))
        unlocked=not held;lock_closed=False
        try:
            if held:
                try:
                    fcntl.flock(lockfd,fcntl.LOCK_UN);held=False;unlocked=True
                except BaseException as exc:failures.append('unlock: '+str(exc))
        finally:
            try:os.close(lockfd);lock_closed=True
            except BaseException as exc:failures.append('lock-fd-close: '+str(exc))
        if critical_owned:
            try:
                release_pin=critical_write(critical/'RELEASE.frame',dict(status='ACTUAL_UNLOCK_RECORDED',pid=os.getpid(),mode=mode,
                    released=unlocked,fdClosed=lock_closed,result=result_pin,terminal=terminal_pin,
                    errors=[] if not error and not failures else ['FAILED; preserve all raw/partials/keepers']),r.SLOTS['RELEASE'])
            except BaseException as exc:
                failures.append('release-frame: '+str(exc))
        ok=not error and not failures and bool(result_pin and terminal_pin and release_pin)
        print(json.dumps(dict(mode=mode,pid=os.getpid(),exitCode=0 if ok else 1,result=result_pin,terminal=terminal_pin,
                              release=release_pin,error=(error or '')[:512],closureErrors=[x[:256] for x in failures],
                              removed=len(removed),created=len(created),noAutomaticRetry=True)))
    return 0 if ok else 1


if __name__ == '__main__':
    raise SystemExit(main())
