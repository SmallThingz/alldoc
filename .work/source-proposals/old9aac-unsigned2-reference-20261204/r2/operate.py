# Unexecuted SOURCE proposal. Turing is the sole eventual operator.
import argparse, datetime, fcntl, hashlib, json, os, selectors, signal
import stat, subprocess, sys, time, traceback
from pathlib import Path
sys.dont_write_bytecode = True
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
SRC = B/'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2'
OUT = B/'old9aac-unsigned2-reference-operator-20261204-01'
KEEP = Path('/workspace/alldoc/.work/qualification/old9aac-unsigned2-reference-retained-20261204-01')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SCOPE = 'old9aac-unsigned2-reference-retirement'
FRAME_CAP = 65536
META_CAP = 65536
RESERVE = 65536
ROOT_PLAN = 274432
SHM_PLAN = 41943040
RSS_PLAN = 268435456


def need(ok, message):
    if not ok:
        raise RuntimeError(message)

def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()

def load(path):
    return json.loads(Path(path).read_bytes())

def sig(s):
    return (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns,
            stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid, s.st_nlink, s.st_blocks * 512)

def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required: ' + str(p))
    fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, 'rb') as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode), 'Regular file required: ' + str(p))
        h = hashlib.file_digest(f, 'sha256').hexdigest()
        need(sig(s) == sig(os.fstat(f.fileno())) == sig(p.lstat()), 'Changed during hash: ' + str(p))
    return dict(path=str(p), bytes=s.st_size, sha256=h)

def verify(row):
    actual = pin(row['path'])
    need(actual == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Pin differs: ' + row['path'])
    return actual

def emit(parent, name, data):
    raw = (json.dumps(data, indent=2, sort_keys=True) + '\n').encode()
    p = parent/name
    fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(raw)
        f.flush()
        os.fsync(f.fileno())
    fd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    os.fsync(fd)
    os.close(fd)
    return pin(p)

def directory(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Directory alias: ' + str(p))
    s = p.lstat()
    need(stat.S_ISDIR(s.st_mode) and s.st_uid == 1000, 'Physical owned directory required')
    return dict(path=str(p), device=s.st_dev, inode=s.st_ino,
                uid=s.st_uid, gid=s.st_gid, mode=stat.S_IMODE(s.st_mode))

def availability():
    d = {'freeBytes': {p: os.statvfs(p).f_bavail * os.statvfs(p).f_frsize
                       for p in ['/workspace/alldoc', '/dev/shm']}}
    for name in ['memory.current', 'memory.max']:
        p = Path('/sys/fs/cgroup')/name
        if p.exists():
            d[name] = p.read_text().strip()
    return d

def visibility(paths):
    seen, jvms, unreadable = [], [], 0
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name) == os.getpid():
            continue
        try:
            argv = (proc/'cmdline').read_bytes().decode(errors='replace').split('\0')
            if argv and Path(argv[0]).name == 'java' and any(
                    word in a for a in argv for word in ['org.gradle.', 'GradleDaemon', 'KotlinCompileDaemon', 'kotlin.daemon']):
                jvms.append(int(proc.name))
            for entry in (proc/'fd').iterdir():
                try:
                    target = os.readlink(entry).removesuffix(' (deleted)')
                except OSError:
                    continue
                if target in paths:
                    seen.append(dict(pid=int(proc.name), kind='fd', path=target))
            for line in (proc/'maps').read_text().splitlines():
                if any(p in line for p in paths):
                    seen.append(dict(pid=int(proc.name), kind='map', line=line))
        except (OSError, ProcessLookupError):
            unreadable += 1
    return dict(utc=now(), selectedFDOrMaps=seen, visibleGradleKotlinPids=jvms,
                unreadableProcesses=unreadable, universalAbsenceClaimed=False)

def exact_raw(row):
    p = Path(row['path'])
    directory(p.parent)
    s = p.lstat()
    need(stat.S_ISREG(s.st_mode), 'Candidate must be regular')
    expected = (row['device'], row['inode'], row['bytes'], row['mtimeNs'], row['ctimeNs'],
                row['mode'], row['uid'], row['gid'], row['links'], row['allocatedBytes'])
    need(sig(s) == expected and s.st_nlink == 1 and s.st_uid == 1000, 'Exact candidate identity differs: ' + str(p))
    verify(row)
    need(sig(p.lstat()) == expected, 'Candidate changed after SHA')
    return expected

def snapshot_tree(root, expected=None):
    root = Path(root)
    dirs, rows, physical = [], {}, {}
    for folder, children, files in os.walk(root, followlinks=False):
        dirs.append(directory(folder))
        for child in children:
            directory(Path(folder)/child)
        for name in files:
            p = Path(folder)/name
            r = pin(p)
            rel = str(p.relative_to(root))
            rows[rel] = {k:r[k] for k in ['bytes', 'sha256']}
            physical[rel] = sig(p.lstat())
    if expected is not None:
        need(rows == expected, 'Qualified class bytes/membership differ: ' + str(root))
    def digest(obj):
        return hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    return dict(path=str(root), files=len(rows), canonicalSha256=digest(rows),
                physicalIdentitySha256=digest(physical), directories=dirs)


def fsync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)

def root_record(name, obj):
    raw = (json.dumps(obj, indent=2, sort_keys=True)+'\n').encode()
    rounded = lambda n: ((n+4095)//4096)*4096
    used = sum(rounded(p.stat().st_size) for p in KEEP.iterdir() if p.suffix == '.json')
    need(used+rounded(len(raw)) <= META_CAP, 'Compact Root record cap exceeded')
    need(availability()['freeBytes']['/workspace/alldoc'] >= rounded(len(raw))+RESERVE,
         'Root record and reserve do not fit')
    return emit(KEEP, name, obj)

def stream(argv, sink, cap, label):
    proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, start_new_session=True)
    sel = selectors.DefaultSelector()
    started = time.monotonic()
    count, error = 0, bytearray()
    for pipe in (proc.stdout, proc.stderr):
        os.set_blocking(pipe.fileno(), False)
        sel.register(pipe, selectors.EVENT_READ)
    try:
        while sel.get_map():
            need(time.monotonic()-started < 45, 'Owned zstd stage exceeded 45 seconds')
            for key, _ in sel.select(0.2):
                block = os.read(key.fileobj.fileno(), 65536)
                if not block:
                    sel.unregister(key.fileobj)
                elif key.fileobj is proc.stdout:
                    count += len(block)
                    need(count <= cap, 'Owned zstd output cap exceeded')
                    sink(block)
                else:
                    error.extend(block)
                    need(len(error) <= 65536, 'Owned zstd stderr cap exceeded')
        rc = proc.wait(timeout=max(0.01,45-(time.monotonic()-started)))
        record = dict(argv=argv,pid=proc.pid,exitCode=rc,stdoutBytes=count,
                      seconds=time.monotonic()-started,stderr=error.decode(errors='replace'))
        emit(OUT,label+'-COMMAND.json',record)
        need(rc == 0,'Owned zstd failed: '+label)
        return record
    except BaseException as exc:
        if proc.poll() is None:
            os.killpg(proc.pid,signal.SIGKILL)
        rc=proc.wait()
        emit(OUT,label+'-COMMAND-FAILURE.json',dict(argv=argv,pid=proc.pid,exitCode=rc,
             seconds=time.monotonic()-started,stdoutBytes=count,error=repr(exc),
             stderr=error.decode(errors='replace')))
        raise
    finally:
        sel.close()
        proc.stdout.close()
        proc.stderr.close()

def streamed_file(path,argv,cap,label,root=False):
    fd = os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
    with os.fdopen(fd,'wb',buffering=0) as out:
        def sink(block):
            if root:
                need(availability()['freeBytes']['/workspace/alldoc'] >= len(block)+RESERVE,
                     'Frame write and Root reserve do not fit')
            view = memoryview(block)
            while view:
                wrote = out.write(view)
                need(wrote is not None and wrote > 0,'Short/zero output write')
                view = view[wrote:]
        command = stream(argv,sink,cap,label)
        os.fsync(out.fileno())
    fsync_dir(path.parent)
    return pin(path),command

def full_stream_compare(argv,unsigned,label):
    digest,length = hashlib.sha256(),0
    path = Path(unsigned['path'])
    before = sig(path.lstat())
    fd = os.open(path,os.O_RDONLY|os.O_NOFOLLOW)
    with os.fdopen(fd,'rb') as raw:
        need(sig(os.fstat(raw.fileno())) == before,'Unsigned changed at comparison open')
        def compare(block):
            nonlocal length
            need(raw.read(len(block)) == block,'Decoded unsigned stream byte mismatch')
            digest.update(block)
            length += len(block)
        command = stream(argv,compare,unsigned['bytes'],label)
        need(raw.read(1) == b'','Comparison did not reach original EOF')
        need(before == sig(os.fstat(raw.fileno())) == sig(path.lstat()),
             'Unsigned identity changed during stream comparison')
    need(length == unsigned['bytes'] and digest.hexdigest() == unsigned['sha256'],
         'Decoded complete size/SHA mismatch')
    return dict(command=command,bytes=length,sha256=digest.hexdigest(),fullRawByteComparison=True,
                independentFullFileRestore=False,kind='FULL_STREAM_DECODE_NOT_SECOND_FILE_RESTORE')

def guards(protocol):
    flat={r['path']:r for r in protocol['protectedPins']}
    for path in protocol['watchPaths']:
        flat[path]=pin(path)
    checked=[]
    for row in flat.values():
        verify(row)
        checked.append(dict(pin=row,physicalIdentity=sig(Path(row['path']).lstat())))
    trees=[]
    for spec in protocol['treeProofs']:
        verify(spec['proof'])
        data=load(spec['proof']['path'])
        for rootkey,mapkey in spec['maps']:
            trees.append(snapshot_tree(data[rootkey],data[mapkey]))
    verify(protocol['testInventory'])
    for output in load(protocol['testInventory']['path'])['outputs']:
        expected={r['relativePath']:{k:r[k] for k in ('bytes','sha256')} for r in output['files']}
        trees.append(snapshot_tree(output['path'],expected))
    for path in protocol['absentSignedPaths']:
        need(not os.path.lexists(path),'Retired canonical signed path unexpectedly exists')
    kept=[]
    for path in protocol['directorySnapshots']:
        kept.append(snapshot_tree(path))
    oldroot=Path(protocol['old0feRawRoot'])
    olddirs=[]
    for folder,children,files in os.walk(oldroot,followlinks=False):
        need(not files,'Retired old0fe APP raw tree unexpectedly has files')
        olddirs.append(directory(folder))
        for child in children:
            directory(Path(folder)/child)
    need(len(olddirs)==17,'Retired old0fe directories changed')
    return dict(pins=checked,trees=trees,retainedKeeperDirectories=kept,retiredOld0feDirectories=olddirs,
                absentSignedPaths=protocol['absentSignedPaths'])

def consumers(admission,paths):
    rows=admission['currentConsumers']
    need(set(load(SRC/'PROTOCOL.json')['knownCurrentConsumerPaths']) <= {r['path'] for r in rows},
         'Known current source consumers omitted from fresh admission')
    result=[]
    for row in rows:
        verify(row)
        data=Path(row['path']).read_bytes()
        hits=[p for p in paths if p.encode() in data]
        need(not hits,'Current consumer still names unsigned raw candidate: '+row['path'])
        result.append(dict(pin=row,exactRawPathHits=hits))
    return result

def run():
    ap=argparse.ArgumentParser()
    for name in ('source-sha256','acceptance','acceptance-sha256','resource-admission','resource-admission-sha256'):
        ap.add_argument('--'+name,required=True)
    args=ap.parse_args()
    source_pin=pin(SRC/'SOURCE.json')
    need(source_pin['sha256']==args.source_sha256,'Source seal changed')
    for row in load(SRC/'SOURCE.json')['files']:
        verify(row)
    acceptance=pin(args.acceptance)
    need(acceptance['sha256']==args.acceptance_sha256,'Council pin changed')
    council=load(args.acceptance)
    need(council['decision']=='ACCEPT' and council['scope']==SCOPE and council['source']==source_pin
         and not council['remainingFindings'],'Exact independent code/source council required')
    resource=pin(args.resource_admission)
    need(resource['sha256']==args.resource_admission_sha256,'Admission pin changed')
    admission=load(args.resource_admission)
    need(admission['scope']==SCOPE and admission['sourceSha256']==args.source_sha256,'Wrong source admission')
    for field,minimum in [('rootAdditionalBytes',ROOT_PLAN),('shmAdditionalBytes',SHM_PLAN),('additionalRssBytes',RSS_PLAN)]:
        need(type(admission[field]) is int and admission[field]>=minimum,'Missing full integer allowance: '+field)
    protocol=load(SRC/'PROTOCOL.json')
    candidates=protocol['candidates']
    paths=[r['unsigned']['path'] for r in candidates]
    literal=[str(B/'primary-r7-9aac9002-app-output-20261204/outputs/apk/debug/app-debug-unsigned.apk'),
             str(B/'app-only-primary-r7-9aac9002-20261204/.work/qualification/operations-test39-20261204-05/frozen-test/test-unsigned.apk')]
    need(paths==literal,'Only exact unsigned pair allowed')
    need(not OUT.exists() and not KEEP.exists(),'Existing attempt is never replayed')
    directory(OUT.parent);directory(KEEP.parent)
    lock=os.open(LOCK,os.O_RDWR|os.O_NOFOLLOW)
    locked=False
    started=False
    removed=[]
    temporary=[]
    result=None
    code=1
    outcome={}
    try:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        locked=True
        available=availability()
        need(available['freeBytes']['/workspace/alldoc']>=admission['rootAdditionalBytes'] and
             available['freeBytes']['/dev/shm']>=admission['shmAdditionalBytes'],'2FS full plan does not fit')
        maximum=available['memory.max']
        need(maximum!='max' and int(available['memory.current'])+admission['additionalRssBytes']+
             admission['rootAdditionalBytes']+admission['shmAdditionalBytes']<=int(maximum),
             'Cgroup full plan does not fit observed headroom')
        visible=visibility(paths)
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'],'Visible reader/compiler; defer')
        current=consumers(admission,paths)
        identities=[exact_raw(dict(r['unsigned'],**r['rawIdentity'])) for r in candidates]
        before=guards(protocol)
        OUT.mkdir(mode=0o700);KEEP.mkdir(mode=0o700)
        fsync_dir(OUT.parent);fsync_dir(KEEP.parent)
        started=True
        emit(OUT,'START.json',dict(utc=now(),pid=os.getpid(),source=source_pin,council=acceptance,
             admission=resource,available=available,visibility=visible,consumers=current))
        emit(OUT,'GUARDS-BEFORE.json',before)
        root_record('SOURCE-AND-CONTRACT.json',dict(source=source_pin,protocol=protocol,council=acceptance))
        tool=protocol['tool']['path']
        # BOTH full exact signed bases are materialized before encoding either unsigned role.
        for row in candidates:
            verify(row['signedFrame']);verify(row['signedDictionary'])
            path=OUT/(row['role']+'-OWN-TEMP-SIGNED-BASE.apk')
            fd_pin,command=streamed_file(path,[tool,'-q','-d','-T1',
                '--patch-from='+row['signedDictionary']['path'],row['signedFrame']['path'],'-c'],
                row['signed']['bytes'],row['role']+'-base')
            need((fd_pin['bytes'],fd_pin['sha256'])==(row['signed']['bytes'],row['signed']['sha256']),
                 'Full signed-base decode differs')
            temporary.append(fd_pin)
        frames=[]
        for row,base in zip(candidates,temporary):
            verify(row['unsigned'])
            frame,encode=streamed_file(KEEP/(row['role']+'-unsigned-from-signed.apk.zst'),
                [tool,'-q','-T1','-3','--patch-from='+base['path'],row['unsigned']['path'],'-c'],
                FRAME_CAP,row['role']+'-encode',root=True)
            verify(frame)
            proof=full_stream_compare([tool,'-q','-d','-T1','--patch-from='+base['path'],frame['path'],'-c'],
                row['unsigned'],row['role']+'-independent-root-decode')
            frames.append(dict(role=row['role'],unsigned=row['unsigned'],frame=frame,encode=encode,
                verification=proof,signedBase=row['signed'],signedFrame=row['signedFrame'],
                signedDictionary=row['signedDictionary'],restoreMode=384))
        need(guards(protocol)==before,'Pre-unlink protected bookends changed')
        current=consumers(admission,paths)
        visible=visibility(paths)
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'],'New visible reader/compiler')
        for row,identity in zip(candidates,identities):
            need(exact_raw(dict(row['unsigned'],**row['rawIdentity']))==identity,'Unsigned changed before unlink')
        manifest=root_record('MANIFEST.json',dict(status='DURABLE_ROOT_FRAMES_FULL_STREAM_VERIFIED',
            source=source_pin,tool=protocol['tool'],frames=frames,restoreContract=protocol['restoreContract'],
            proofKind='FULL_STREAM_SIZE_SHA_RAW_COMPARE_NOT_UNSIGNED_FILE_RESTORE',fixed2ContractUnchanged=True))
        verify(manifest)
        root_record('INTENT.json',dict(utc=now(),candidates=candidates,manifest=manifest,guardsMatch=True))
        used=sum(((p.stat().st_size+4095)//4096)*4096 for p in KEEP.iterdir() if p.suffix=='.json')
        need(used+16384<=META_CAP,'Reserve both absence records and final compact closure before unlink')
        need(availability()['freeBytes']['/workspace/alldoc']>=16384+RESERVE,
             'Both absence records, final closure and Root reserve must fit before unlink')
        emit(OUT,'PRE-UNLINK.json',dict(manifest=manifest,consumers=current,visibility=visible))
        for row,identity in zip(candidates,identities):
            path=Path(row['unsigned']['path'])
            need(sig(path.lstat())==identity,'Exact inode changed at unlink')
            path.unlink()
            removed.append(row['unsigned'])  # Unlink succeeded even if the following durability step fails.
            fsync_dir(path.parent)
            root_record(row['role']+'-ABSENT.json',dict(utc=now(),unsigned=row['unsigned'],
                absent=not os.path.lexists(path),parent=directory(path.parent),manifest=manifest))
        after=guards(protocol)
        need(after==before,'Final protected bookends changed')
        emit(OUT,'GUARDS-AFTER.json',after)
        code=0
        outcome=dict(status='EXACT_UNSIGNED_TWO_RETIRED_DURABLE_REFERENCE_RECOVERY',manifest=manifest,
             removed=removed,guardsMatch=True,exactTwoAbsent=all(not os.path.lexists(p) for p in paths),
             removedAllocatedBytes=sum(r['rawIdentity']['allocatedBytes'] for r in candidates),
             fullFutureBasePlusUnsignedRawBytes=protocol['futureWholeBasePlusUnsignedRawBytes'])
    except BaseException as exc:
        outcome=dict(status='FAILED_NO_AUTOMATIC_RETRY',error=repr(exc),traceback=traceback.format_exc(),removed=list(removed))
    finally:
        try:
            cleanup=[]
            for base in temporary:
                try:
                    verify(base)
                    Path(base['path']).unlink();fsync_dir(OUT)
                    cleanup.append(dict(path=base['path'],absent=True))
                except BaseException as exc:
                    code=1;cleanup.append(dict(path=base['path'],error=repr(exc)))
            outcome.update(temporaryBaseCleanup=cleanup,exitCode=code,utc=now(),availability=availability())
            if started:
                try:
                    closure=root_record('OPERATION-CLOSURE.json',dict(status=outcome['status'],exitCode=code,
                        exactRemovedPaths=[r['path'] for r in removed],manifest=outcome.get('manifest'),
                        temporaryBaseCleanup=cleanup,protectedBookendsMatch=outcome.get('guardsMatch')))
                    outcome['durableOperationClosure']=closure
                except BaseException as exc:
                    code=1
                    outcome['durableClosureError']=repr(exc)
                outcome['exitCode']=code
                result=emit(OUT,'RESULT.json',outcome)
            else:
                print(json.dumps(outcome,sort_keys=True))
        except BaseException as exc:
            code=1
            if started:
                try:emit(OUT,'FINALIZATION-ERROR.json',dict(error=repr(exc),actualResult=result,removed=removed))
                except BaseException:pass
        finally:
            try:
                if locked:fcntl.flock(lock,fcntl.LOCK_UN)
            finally:
                os.close(lock)
            if started:
                emit(OUT,'LOCK-RELEASED.json',dict(utc=now(),released=True,actualResult=result,
                    finalExitCode=code,protectedBookendsMatch=outcome.get('guardsMatch')))
    return code

if __name__=='__main__':
    raise SystemExit(run())
