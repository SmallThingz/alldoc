"""Literal signed1382/inventory custody; SOURCE ONLY, Turing is the future operator."""
import argparse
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
HERE = Path(__file__).resolve().parent


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


def local_read(name):
    return json.loads((HERE / name).read_bytes())


def bootstrap_pin(path):
    p=Path(path);need(p.resolve(strict=True)==p,'Physical bootstrap file required')
    with os.fdopen(os.open(p,os.O_RDONLY|os.O_NOFOLLOW),'rb') as f:
        before=os.fstat(f.fileno());need(stat.S_ISREG(before.st_mode),'Regular bootstrap file required')
        sha=hashlib.file_digest(f,'sha256').hexdigest();after=os.fstat(f.fileno());last=p.lstat()
        sig=lambda x:(x.st_dev,x.st_ino,x.st_mode,x.st_size,x.st_mtime_ns,x.st_ctime_ns,x.st_nlink)
        need(sig(before)==sig(after)==sig(last),'Bootstrap file changed')
    return dict(path=str(p),bytes=before.st_size,sha256=sha)


def bootstrap_json(path):
    before=bootstrap_pin(path);raw=Path(path).read_bytes()
    need(len(raw)==before['bytes'] and hashlib.sha256(raw).hexdigest()==before['sha256'] and
         bootstrap_pin(path)==before,'Bootstrap JSON changed')
    return json.loads(raw),before


def initialize(args):
    # Authenticate the complete source and council BEFORE loading any definitions.
    source,sp=bootstrap_json(HERE/'SOURCE-PINS.json')
    need(sp['sha256']==args.source_sha256,'Exact frozen source required')
    b,bp=bootstrap_json(HERE/'BINDINGS.json')
    need(all(bp[k]==source['bindings'][k] for k in ('bytes','sha256')),'Bindings association differs')
    need(b['kind'] in ('signed1382','inventory3'),'Literal reviewed role required')
    for row in source['bundle']:
        rel=Path(row['path']).relative_to(Path(b['sourceRoot']));actual=bootstrap_pin(HERE/rel)
        need(all(actual[k]==row[k] for k in ('bytes','sha256')),'Frozen source leaf differs')
    council,council_pin=bootstrap_json(args.acceptance)
    need(council_pin['sha256']==args.acceptance_sha256,'Council SHA differs')
    logical=dict(path=b['sourceRoot']+'/SOURCE-PINS.json',bytes=sp['bytes'],sha256=sp['sha256'])
    need(council['decision']=='ACCEPT' and council['scope']==b['scope'] and council['findings']==[] and
         council['sourceManifest']==logical,'Exact source/restore council required')
    modules={}
    for role,row in b['definitions'].items():
        p=HERE/('maintained-'+role+'.py');actual=bootstrap_pin(p)
        need(all(actual[k]==row[k] for k in ('bytes','sha256')),'Maintained definitions differ')
        modules[role]=runpy.run_path(str(p))  # Definitions only; no maintained main.
    M,memory=modules['mapping'],modules['memory']
    mc=local_read('SHARED-MEMORY-COUNCIL.json')
    M['verify'](b['sharedMemoryCouncil'],HERE/'SHARED-MEMORY-COUNCIL.json')
    need(mc['decision']=='ACCEPT' and b['definitions']['memory'] in mc['code'],'Shared algorithm authority differs')
    return b,logical,council_pin,M,memory


def admission(args, b, sp, M, memory, result):
    ap = M['pin'](args.resource_admission)
    need(ap['sha256'] == args.resource_admission_sha256, 'Admission SHA differs')
    a = M['read'](ap)
    need(a['decision'] == 'ACCEPT' and a['scope'] == b['scope'] and a['sourcePinsSha256'] == sp['sha256'] and
         a['mode'] == args.mode and a['phase'] == str(Path(b['phaseRoot']) / (args.mode + '-01')) and
         a['consumersReleased'] is True and a['allLiveOutputsCharged'] is True, 'Exact phase/source/mode/reader admission required')
    now = datetime.datetime.now(datetime.timezone.utc)
    issued, expires = (datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt', 'expiresAt'))
    need(issued.tzinfo is not None and expires.tzinfo is not None and issued <= now < expires and
         0 < (expires-issued).total_seconds() <= 300, 'Fresh bounded admission required')
    for k in ('additionalBytesRequired', 'reserveBytes'):
        need(set(a[k]) == {'/workspace/alldoc', '/dev/shm'} and all(M['amount'](v) for v in a[k].values()), 'Exact typed two-FS ledger required')
    limits = dict(b['limits']); limits.update(b['modeLimits'][args.mode])
    for k, v in limits.items():
        need(a[k] == v, 'Reviewed fixed cap differs: ' + k)
    for k in ('rssBudgetBytes', 'codecAddressSpaceLimitBytes', 'childTimeoutSeconds'):
        need(M['amount'](a[k]) and a[k] > 0, 'Positive full RSS/AS/time allowance required')
    need(a['childTimeoutSeconds'] <= 90 and a['rssBudgetIncludesPythonCodecAndBuffers'] is True, 'Bounded codec/full memory costs required')
    need(a['codec'] == b['codec'], 'Codec pin differs')
    M['verify'](b['codec'])
    root = a['recordMaxBytes']['root'] + a['directoryMaxBytes']['root']
    shm = a['recordMaxBytes']['shm'] + a['directoryMaxBytes']['shm']
    if args.mode == 'archive':
        root += a['frameMaxBytes'] + a['frameAllocationAllowanceBytes']
    if args.mode == 'restore':
        shm += b['futureRestoreRawAllocationBytes']
    need(a['additionalBytesRequired']['/workspace/alldoc'] >= root and a['additionalBytesRequired']['/dev/shm'] >= shm and
         a['reserveBytes']['/workspace/alldoc'] >= b['rootReserveBytes'], 'Implemented full peak/reserve omitted')
    available = M['free_bytes']()
    for fs in ('/workspace/alldoc', '/dev/shm'):
        need(available[fs] >= a['additionalBytesRequired'][fs] + a['reserveBytes'][fs], 'Fresh filesystem ledger does not fit')
    full = a['rssBudgetBytes'] + sum(a['additionalBytesRequired'].values())
    need(type(a['additionalMemoryBytesRequired']) is int and a['additionalMemoryBytesRequired'] == full and
         type(a['memoryMaxBytes']) is int and a['memoryMaxBytes'] > 0, 'Full unchanged RSS and both-FS costs required')
    witness = memory['memory_plan'](a)  # Exact Gibbs-owned model, no local algorithm fork.
    result['memoryAdmission'] = witness
    need(witness['fits'] is True and witness['additionalMemoryBytesRequired'] == full, 'Fresh authenticated aggregate memory plan does not fit')
    need(isinstance(a['currentConsumers'], list) and a['currentConsumers'] and isinstance(a['preservationPins'], list), 'Named current reader and additional keeper pins required')
    readers = {r['path'] for r in a['currentConsumers']}
    need(set(b['knownCurrentConsumerPaths']) <= readers, 'Closed current71 source readers omitted')
    for name in b['thenKnownConsumerNames']:
        path = Path(b['thenKnownConsumerRoot']) / name
        if path.exists():
            need(str(path) in readers, 'Then-present operative source reader omitted: ' + str(path))
    for row in a['currentConsumers']:
        M['verify'](row)
        data = Path(row['path']).read_bytes()
        for selected in b['selected']:
            need(selected['path'].encode() not in data, 'Current reader still requires selected raw; whole restore or reviewed storage successor required')
    return a, ap, dict(filesystems=available, memory=witness)


def tree(M, root, rows):
    root = Path(root)
    M['directory'](root)
    actual = set()
    for p in root.rglob('*'):
        need(not p.is_symlink(), 'Class tree alias refused')
        if p.is_file():
            rel = p.relative_to(root).as_posix()
            actual.add(rel)
            need(rel in rows, 'Unexpected class/module leaf')
            M['verify'](dict(path=str(p), **rows[rel]))
        else:
            need(p.is_dir(), 'Nonregular class tree leaf')
    need(actual == set(rows), 'Class/module membership differs')
    return dict(path=str(root), files=len(rows), mapSha256=hashlib.sha256(json.dumps(rows, sort_keys=True).encode()).hexdigest())


def protect(M, b, a):
    plan = M['read'](b['protection'], HERE / 'PROTECTION.json')
    pins = [M['verify'](r) for r in plan['pins'] + a['preservationPins']]
    app, tests, ui = (M['read'](plan[k]) for k in ('appProof', 'testFiles', 'uiProof'))
    trees = [tree(M, app['appDestination'], app['appFiles']), tree(M, app['appJavaDestination'], app['appJavaFiles']),
             tree(M, ui['uiDestination'], ui['uiFiles'])]
    for output in tests['outputs']:
        rows = {r['relativePath']:dict(bytes=r['bytes'], sha256=r['sha256']) for r in output['files']}
        trees.append(tree(M, output['path'], rows))
    return dict(pins=pins, trees=trees, watch=[M['pin'](p) for p in plan['watchAtEntry']])


def physical_source(M, b, remaining=None, strict_original=True):
    selected = b['selected'] if remaining is None else remaining
    observed = []
    for row in selected:
        p = Path(row['path']);need(p.resolve(strict=True) == p, 'Physical selected path required')
        s = p.lstat();dev = row.get('device', row.get('dev'));links = row.get('links', row.get('nlink'))
        need(stat.S_ISREG(s.st_mode) and s.st_uid == os.getuid() == row['uid'] and s.st_gid == os.getgid() == row['gid'] and
             s.st_dev == dev and s.st_ino == row['inode'] and s.st_size == row['bytes'] and
             stat.S_IMODE(s.st_mode) == row['mode'] and s.st_mtime_ns == row['mtimeNs'] and
             s.st_blocks*512 == row['allocatedBytes'] and s.st_nlink == (links if strict_original else len(selected)), 'Selected identity/link generation differs')
        if strict_original:
            need(s.st_ctime_ns == row['ctimeNs'], 'Original selected ctime differs')
        M['verify']({k:row[k] for k in ('path','bytes','sha256')})
        observed.append(M['signature'](s))
    return observed


def siblings(M, b):
    selected = {r['path'] for r in b['selected']}
    out = {}
    for parent in sorted({str(Path(r['path']).parent) for r in b['selected']}):
        M['directory'](parent)
        out[parent] = dict(identity=M['directory'](parent), entries={p.name:M['signature'](p.lstat()) for p in Path(parent).iterdir() if str(p) not in selected})
    return out


def archive_reference(M, b):
    ref = b['existingArchive']
    manifest = M['read'](ref['manifest'])
    # The complete historical manifest is authenticated by its exact hash. Associations
    # are additionally explicit in source, not inferred from a similar APK or dictionary.
    entries = [x for x in manifest['entries'] if x['patch']['path'] == ref['entry']['patch']['path']]
    proofs = [x for x in manifest['roundTrips'] if x['id'] == '1382' and x['independentDurableRestore'] is True]
    need(manifest['format'] == 'standard-zstd-reference-retention-v1' and entries == [ref['entry']] and
         proofs == [ref['restoreProof']] and proofs[0]['rawBytesShaMatch'] is True and
         proofs[0]['byteComparisonMatch'] is True and proofs[0]['sourceFrame'] == ref['entry']['patch'] and
         proofs[0]['base'] == b['dictionary'] and proofs[0]['restored']['sha256'] == b['selected'][0]['sha256'],
         'Typed historical independent full Root restore/rawcmp association differs')
    need(not os.path.lexists(ref['entry']['original']['path']), 'Historical loose Root1382 role changed; reconcile')
    M['verify'](ref['entry']['patch']);M['verify'](b['dictionary']);M['verify'](ref['sourcePayloadProof'])
    return ref['entry']['patch']


def retain_source(M, b, sp, cp, ap, a, keeper):
    source = local_read('SOURCE-PINS.json')
    originals = [(HERE / Path(r['path']).relative_to(Path(b['sourceRoot'])), keeper/'source'/Path(r['path']).name) for r in source['bundle']]
    originals += [(HERE/'SOURCE-PINS.json', keeper/'source/SOURCE-PINS.json'), (Path(cp['path']),keeper/'source/CODE-COUNCIL.json'),
                  (Path(ap['path']),keeper/'ENTRY-ADMISSION.json')]
    block = os.statvfs('/workspace/alldoc').f_frsize
    known = sum(((s.stat().st_size+block-1)//block)*block for s,_ in originals)
    need(known + 65536 <= a['recordMaxBytes']['root'], 'All source/code/council/admission plus dynamic records exceed Root cap')
    return [M['copy_record'](s,d,a) for s,d in originals]


def inventory_frame(M, b, a, phase, frame):
    # Same maintained streaming pattern; selected source has three links, so the
    # single-link mapping encoder's source_row must not be weakened or monkeypatched.
    row=b['selected'][0]
    fd=os.open(frame,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600);M['STATE']['created'].append(str(frame))
    with os.fdopen(fd,'wb',buffering=0) as out:
        def consume(stream):
            h=hashlib.sha256();count=0
            while chunk:=stream.read(1024*1024):
                need(count+len(chunk)<=a['frameMaxBytes'],'Unknown frame exceeded reviewed cap; retain failed output')
                at=0
                while at<len(chunk):
                    n=out.write(chunk[at:]);need(n and n>0,'Short Root frame write');at+=n;count+=n
                h.update(chunk)
            os.fsync(out.fileno());return dict(bytes=count,sha256=h.hexdigest())
        encoded=M['child']([b['codecPath']]+b['encodeArguments']+['--',row['path']],phase,'encode-inventory',a,consume)
    M['fsync_dir'](frame.parent);actual=M['pin'](frame)
    need(all(actual[k]==encoded[k] for k in ('bytes','sha256')) and frame.lstat().st_blocks*512<=a['frameMaxBytes']+a['frameAllocationAllowanceBytes'],'Independent Root frame hash/allocation differs')
    physical_source(M,b)
    return actual


def inventory_stream(M,b,a,phase,frame):
    row=b['selected'][0];M['verify'](frame)
    with open(row['path'],'rb',buffering=0) as original:
        def consume(stream):
            count=0;h=hashlib.sha256()
            while chunk:=stream.read(1024*1024):
                count+=len(chunk);need(count<=row['bytes'] and original.read(len(chunk))==chunk,'Full decoded/raw stream differs');h.update(chunk)
            need(original.read(1)==b'' and count==row['bytes'] and h.hexdigest()==row['sha256'],'Full EOF/size/SHA differs')
            return dict(bytes=count,sha256=h.hexdigest(),eof=True,fullRawCmp=True,materializedFullFile=False)
        proof=M['child']([b['codecPath']]+b['decodeArguments']+['--',frame['path']],phase,'stream-inventory',a,consume)
    M['verify'](frame);physical_source(M,b);return proof


def remove_names(M,b,a,phase,keeper,before,frame):
    authenticated=physical_source(M,b);M['verify'](frame)
    raw_fd=os.open(b['selected'][0]['path'],os.O_RDONLY|os.O_NOFOLLOW)
    try:
        expected=M['signature'](os.fstat(raw_fd))
        need(expected==authenticated[0],'Acquired raw FD differs from authenticated original generation')
        remaining=list(b['selected'])
        while remaining:
            need(protect(M,b,a)==before['protection'] and siblings(M,b)==before['siblings'],'Pre-unlink preservation differs')
            M['verify_shared_lock'](LOCK,b);M['directory_costs'](b,a)
            row=remaining[0];parent=Path(row['path']).parent;parent_identity=before['siblings'][str(parent)]['identity'];M['directory'](parent,parent_identity)
            d=os.open(parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try:
                ds=os.fstat(d);need(ds.st_dev==parent_identity['device'] and ds.st_ino==parent_identity['inode'],'Parent directory FD generation differs')
                s=os.stat(Path(row['path']).name,dir_fd=d,follow_symlinks=False)
                need(M['signature'](s)==expected==M['signature'](os.fstat(raw_fd)) and s.st_nlink==len(remaining),'Last exact alias/FD generation differs')
                os.unlink(Path(row['path']).name,dir_fd=d)
                M['STATE']['unlinked'].append(dict(path=row['path'],expectedIdentity=expected))  # BEFORE fsync.
                remaining.pop(0);expected=M['signature'](os.fstat(raw_fd))
                os.fsync(d)
            finally:os.close(d)
            need(expected[8]==len(remaining),'Unexpected hardlink count after unlink')
            if remaining:physical_source(M,b,remaining,strict_original=False)
    finally:os.close(raw_fd)
    need(all(not os.path.lexists(r['path']) for r in b['selected']),'Selected absence incomplete')
    return M['emit'](keeper,'RETIREMENT.json',dict(source=b['selected'],frame=frame,unlinked=M['STATE']['unlinked'],allSelectedAbsent=True,
                    freedAllocationNotMeasured=True,restoreBeforeFrozenReaders=True),'root',a)


def restore_names(M,b,a,phase,frame):
    need(all(not os.path.lexists(r['path']) for r in b['selected']),'Never overwrite full or partial raw recovery')
    row=b['selected'][0];p=Path(row['path']);M['directory'](p.parent);M['track_directory'](p.parent)
    fd=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600);M['STATE']['created'].append(str(p));M['STATE']['restored'].append(str(p))
    with os.fdopen(fd,'wb',buffering=0) as out:
        proof=M['decode_stream'](dict(row,name=p.name),frame,b,a,phase,output=out);os.fchmod(out.fileno(),row['mode']);os.fsync(out.fileno())
    M['fsync_dir'](p.parent);actual=M['pin'](p);need(all(actual[k]==row[k] for k in ('bytes','sha256')),'Independent full-file restore readback differs')
    for alias in b['selected'][1:]:
        target=Path(alias['path']);M['directory'](target.parent);M['track_directory'](target.parent)
        os.link(p,target,follow_symlinks=False);M['STATE']['restored'].append(str(target));M['fsync_dir'](target.parent)
    s=p.lstat();need(s.st_blocks*512<=b['futureRestoreRawAllocationBytes'],'Actual restored allocation exceeds funded baseline; retain partial recovery')
    for alias in b['selected']:
        t=Path(alias['path']).lstat();need(t.st_dev==s.st_dev and t.st_ino==s.st_ino and t.st_nlink==len(b['selected']) and
            stat.S_ISREG(t.st_mode) and stat.S_IMODE(t.st_mode)==alias['mode'] and t.st_uid==alias['uid'] and t.st_gid==alias['gid'],'Whole shared-inode/name/mode restore differs')
    final=M['pin'](p);need(all(final[k]==row[k] for k in ('bytes','sha256')),'Final linked-file full readback differs')
    return dict(fullFileProof=proof,pin=final,names=[r['path'] for r in b['selected']],newDevice=s.st_dev,newInode=s.st_ino,
                links=s.st_nlink,oldInodeTimestampContinuityClaimed=False)


def main(args):
    global LOCK
    b,sp,cp,M,memory=initialize(args)
    need(args.mode in (('retire','restore') if b['kind']=='signed1382' else ('archive','retire','restore')),'Mode outside literal role')
    result=dict(status='FAILED',scope=b['scope'],mode=args.mode,source=sp,council=cp,firstFailure=None,closureErrors=[],operation=None)
    phase=None;rp=None;released=False;before=None;a=None
    LOCK=os.fdopen(os.open(b['lock'],os.O_RDWR|os.O_NOFOLLOW|os.O_CLOEXEC),'r+b')
    try:
        M['verify_shared_lock'](LOCK,b);fcntl.flock(LOCK,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:LOCK.close();return 75
    except BaseException:LOCK.close();raise
    try:
        M['verify_shared_lock'](LOCK,b)
        a,ap,available=admission(args,b,sp,M,memory,result)
        visibility=[]
        for row in b['selected']:
            v=M['process_visibility'](row['path']);need(not v['observed'] and not v['activeOwnJvms'],'Observed selected consumer/JVM; defer');visibility.append(v)
        if args.mode in ('archive','retire'):physical_source(M,b)
        else:need(all(not os.path.lexists(r['path']) for r in b['selected']),'Restore target exists')
        before=dict(protection=protect(M,b,a),siblings=siblings(M,b))
        frame=archive_reference(M,b) if b['kind']=='signed1382' else None
        keeper=Path(b['keeper'])
        if b['kind']=='inventory3' and args.mode!='archive':
            need(args.archive_result and args.archive_result_sha256,'Exact closed archive result required')
            ar=M['pin'](args.archive_result);need(ar['sha256']==args.archive_result_sha256,'Archive result pin differs');closed=M['read'](ar)
            need(closed['status']=='SUCCESS' and closed['preservationMatched'] is True and closed['firstFailure'] is None and closed['mode']=='archive' and closed['scope']==b['scope'] and closed['source']==sp,'Closed exact archive authority differs')
            intent=M['read'](closed['operation']['intent']);need(intent['source']==sp and intent['proof']['eof'] and intent['proof']['fullRawCmp'],'Root complete stream proof required');frame=intent['frame'];M['verify'](frame)
            need(args.archive_release and args.archive_release_sha256,'Original archive release required')
            rel=M['pin'](args.archive_release);need(rel['sha256']==args.archive_release_sha256,'Archive release pin differs');release=M['read'](rel)
            need(release['released'] is True and release['closureErrors']==[] and release['result']==ar,'Exact original archive closure join required')
        elif args.mode=='restore':need(keeper.is_dir(),'Durable role keeper required')
        witness=memory['memory_plan'](a);result['memoryBeforeMutation']=witness
        need(witness['fits'] is True and witness['additionalMemoryBytesRequired']==a['additionalMemoryBytesRequired'],'Fresh pre-mutation shared memory plan does not fit')
        M['verify_shared_lock'](LOCK,b)
        phase=Path(a['phase']);need(not os.path.lexists(phase),'Original attempt exists; no automatic replay')
        M['directory'](phase.parent.parent);M['track_directory'](phase.parent.parent)
        if not phase.parent.exists():M['track_directory'](phase.parent,new=True);phase.parent.mkdir(mode=0o700);M['fsync_dir'](phase.parent.parent)
        M['directory'](phase.parent);M['track_directory'](phase.parent);M['track_directory'](phase,new=True);phase.mkdir(mode=0o700);M['fsync_dir'](phase.parent)
        M['emit'](phase,'START.json',dict(pid=os.getpid(),utc=M['utc'](),source=sp,council=cp,admission=ap,available=available,visibility=visibility),'shm',a)
        M['emit'](phase,'GUARDS-BEFORE.json',before,'shm',a)
        if args.mode=='archive' or (b['kind']=='signed1382' and args.mode=='retire'):
            need(not os.path.lexists(keeper),'Keeper/failed output exists; retain and refuse replay')
            M['directory'](keeper.parent);M['track_directory'](keeper.parent);M['track_directory'](keeper,new=True);keeper.mkdir(mode=0o700);M['fsync_dir'](keeper.parent)
            retained=retain_source(M,b,sp,cp,ap,a,keeper)
            if args.mode=='archive':frame=inventory_frame(M,b,a,phase,keeper/'INVENTORY.json.zst');proof=inventory_stream(M,b,a,phase,frame)
            else:proof=dict(existingIndependentDurableRootFullRestore=b['existingArchive']['restoreProof'],freshRawHash=physical_source(M,b),noNewCodec=True)
            intent=M['emit'](keeper,'MANIFEST-AND-INTENT.json',dict(source=sp,council=cp,selected=b['selected'],frame=frame,
                dictionary=b.get('dictionary'),proof=proof,retained=retained,restoreRequiresFreshAdmission=True),'root',a)
            result['operation']=dict(intent=intent,frame=frame)
        if args.mode=='retire':
            if b['kind']=='signed1382':archive_reference(M,b)
            result['operation']=dict(**(result['operation'] or {}),retirement=remove_names(M,b,a,phase,keeper,before,frame))
        if args.mode=='restore':
            result['operation']=restore_names(M,b,a,phase,frame)
            result['operation']['custody']=M['emit'](keeper,'RESTORE-CUSTODY.json',result['operation'],'root',a)
        M['directory_costs'](b,a);need(protect(M,b,a)==before['protection'] and siblings(M,b)==before['siblings'],'Final preservation differs')
        result['status']='SUCCESS'
    except BaseException as error:
        result['firstFailure']=dict(type=type(error).__name__,message=str(error));traceback.print_exc()
    finally:
        try:
            if before is not None:
                try:
                    after=dict(protection=protect(M,b,a),siblings=siblings(M,b));matched=after==before;result['preservationMatched']=matched
                    need(matched,'Guard closure mismatch')
                    if phase:M['emit'](phase,'GUARDS-AFTER.json',dict(matches=matched,after=after),'shm',a,closing=True)
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            result['state']=M['STATE']
            if phase:
                try:rp=M['emit'](phase,'RESULT.json',result,'shm',a,closing=True)
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
        finally:
            try:fcntl.flock(LOCK,fcntl.LOCK_UN);released=True
            finally:LOCK.close()
        if phase and rp:
            try:M['emit'](phase,'LOCK-RELEASED.json',dict(released=released,result=rp,closureErrors=result['closureErrors']),'shm',a,closing=True)
            except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
        print(json.dumps(dict(result=result,resultPin=rp,released=released),sort_keys=True))
    return 0 if result['status']=='SUCCESS' else 1


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--mode',required=True,choices=['archive','retire','restore'])
    for flag in ['source-sha256','acceptance','acceptance-sha256','resource-admission','resource-admission-sha256']:p.add_argument('--'+flag,required=True)
    for flag in ['archive-result','archive-result-sha256','archive-release','archive-release-sha256']:p.add_argument('--'+flag)
    raise SystemExit(main(p.parse_args()))
