"""Literal SHM 800c whole-Root-backed duplicate; SOURCE ONLY, Turing operates."""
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
    need(b['kind']=='shm800cduplicate' and b['sourceRoot']==str(HERE),'Literal reviewed role/root required')
    bundle=[]
    for row in source['bundle']:
        rel=Path(row['path']).relative_to(HERE);actual=bootstrap_pin(HERE/rel)
        need(actual==row,'Frozen source leaf differs')
        bundle.append(dict(row))
    council,council_pin=bootstrap_json(args.acceptance)
    need(council_pin['sha256']==args.acceptance_sha256,'Council SHA differs')
    logical=dict(path=b['sourceRoot']+'/SOURCE-PINS.json',bytes=sp['bytes'],sha256=sp['sha256'])
    need(council['decision']=='ACCEPT' and council['scope']==b['scope'] and council['findings']==[] and
         council['sourceManifest']==logical,'Exact source/restore council required')
    admission_pin=bootstrap_pin(args.resource_admission)
    need(admission_pin['sha256']==args.resource_admission_sha256,'Exact frozen admission required')
    frozen=bundle+[dict(sp),dict(council_pin),dict(admission_pin)]
    modules={}
    for role,row in b['definitions'].items():
        p=HERE/('maintained-'+role+'.py');actual=bootstrap_pin(p)
        need(actual in bundle and all(actual[k]==row[k] for k in ('bytes','sha256')),
             'Loaded definition snapshot is not an authenticated frozen bundle leaf')
        modules[role]=runpy.run_path(str(p))  # Definitions only; no maintained main.
    M,memory=modules['mapping'],modules['memory']
    mc=local_read('SHARED-MEMORY-COUNCIL.json')
    M['verify'](b['sharedMemoryCouncil'],HERE/'SHARED-MEMORY-COUNCIL.json')
    need(mc['decision']=='ACCEPT' and b['definitions']['memory'] in mc['code'],'Shared algorithm authority differs')
    frozen_source(M,frozen)
    return b,logical,council_pin,M,memory,frozen,admission_pin


def frozen_source(M, rows):
    actual=[M['verify'](row) for row in rows]
    need(actual==rows,'Initial frozen source/bundle/council/admission/definitions changed')
    return actual


def admission(args, b, sp, M, memory, result, expected_admission):
    ap = M['pin'](args.resource_admission)
    need(ap == expected_admission and ap['sha256'] == args.resource_admission_sha256, 'Frozen admission row differs')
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
    need(M['amount'](a['rssBudgetBytes']) and a['rssBudgetBytes']>0 and
         a['rssBudgetIncludesPythonProofMapsAndBuffers'] is True,'Positive full proof/Python/buffer RSS required')
    root = a['recordMaxBytes']['root'] + a['directoryMaxBytes']['root']
    shm = a['recordMaxBytes']['shm'] + a['directoryMaxBytes']['shm']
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


def protect(M, b, a, frozen):
    frozen_pins=frozen_source(M,frozen)
    root_identity=root_keeper(M,b)
    plan = M['read'](b['protection'], HERE / 'PROTECTION.json')
    pins = [M['verify'](r) for r in plan['pins'] + a['preservationPins'] + a['currentConsumers']]
    app, tests, ui = (M['read'](plan[k]) for k in ('appProof', 'testFiles', 'uiProof'))
    trees = [tree(M, app['appDestination'], app['appFiles']), tree(M, app['appJavaDestination'], app['appJavaFiles']),
             tree(M, ui['uiDestination'], ui['uiFiles'])]
    for output in tests['outputs']:
        rows = {r['relativePath']:dict(bytes=r['bytes'], sha256=r['sha256']) for r in output['files']}
        trees.append(tree(M, output['path'], rows))
    authority=M['read'](b['operativePackageAuthority']['council'])
    need(authority['decision']=='ACCEPT' and authority['findings']==[] and
         all(authority[k]==b['operativePackageAuthority'][k] for k in ('bindings','command','source','pins')),
         'Operative current71 heap/source association differs; old algorithm is not old execution authority')
    retired=[]
    for role in plan['retiredStorageRoles']:
        absence=role['absence']
        if absence['kind']=='literal-paths':
            need(all(not os.path.lexists(p) for p in absence['paths']),'Retired literal role reappeared; reconcile storage state')
            retired.append(dict(role=role['role'],absent=absence['paths']))
        else:
            path=Path(absence['path']);identity=M['directory'](path);dirs=1
            for leaf in path.rglob('*'):
                need(not leaf.is_symlink() and leaf.is_dir(),'Retired2010 raw leaf reappeared; whole-role association needed')
                dirs+=1
            retired.append(dict(role=role['role'],root=identity,noFileLeaves=True,directoriesKept=dirs))
    return dict(rootKeeper=root_identity,frozenSource=frozen_pins,pins=pins,trees=trees,retiredRoles=retired,watch=[M['pin'](p) for p in plan['watchAtEntry']])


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


def retain_source(M, b, sp, cp, ap, a, keeper, frozen):
    need(frozen[-3:]==[sp,cp,ap],'Custody authority differs from the initial frozen rows')
    frozen_source(M,frozen)
    originals=[(row,keeper/'source'/Path(row['path']).name) for row in frozen[:-2]]
    originals += [(cp,keeper/'source/CODE-COUNCIL.json'),(ap,keeper/'ENTRY-ADMISSION.json')]
    need(len({str(d) for _,d in originals})==len(originals),'Frozen custody destination collision')
    block = os.statvfs('/workspace/alldoc').f_frsize
    known = sum(((row['bytes']+block-1)//block)*block for row,_ in originals)
    need(known + 65536 <= a['sourceRecordMaxBytes'], 'All source/code/council/admission plus dynamic records exceed Root cap')
    retained=[]
    for row,destination in originals:
        need(M['verify'](row)==row,'Expected frozen source row changed before custody copy')
        copied=M['copy_record'](row['path'],destination,a)
        expected=dict(path=str(destination),bytes=row['bytes'],sha256=row['sha256'])
        need(copied['original']==row and copied['retained']==expected and M['verify'](expected)==expected,
             'Durable custody differs from the expected initial frozen source row')
        retained.append(copied)
    frozen_source(M,frozen)
    return retained


def root_keeper(M,b):
    row=b['rootKeeper'];p=Path(row['path'])
    need(p.resolve(strict=True)==p,'Physical whole Root keeper required')
    s=p.lstat();identity=M['signature'](s)
    need(stat.S_ISREG(s.st_mode) and s.st_dev==27 and s.st_uid==os.getuid()==1000 and
         s.st_gid==os.getgid()==1000 and s.st_nlink==1 and stat.S_IMODE(s.st_mode)==0o600,
         'Whole Root keeper ownership/mode/link/filesystem differs')
    M['verify'](row)
    need(identity==M['signature'](p.lstat()),'Root keeper generation changed during full SHA')
    return dict(pin=row,identity=identity)


def compare_duplicate(M,b):
    row=b['selected'][0];authenticated=physical_source(M,b)[0];keeper=root_keeper(M,b)
    with os.fdopen(os.open(row['path'],os.O_RDONLY|os.O_NOFOLLOW),'rb') as source, \
         os.fdopen(os.open(b['rootKeeper']['path'],os.O_RDONLY|os.O_NOFOLLOW),'rb') as root:
        s=M['signature'](os.fstat(source.fileno()));k=M['signature'](os.fstat(root.fileno()))
        need(s==authenticated and k==keeper['identity'],'Compared FD generation differs from authenticated source/keeper')
        sh,rh=hashlib.sha256(),hashlib.sha256();count=0
        while True:
            x,y=source.read(65536),root.read(65536)
            need(x==y,'Whole SHM/Root keeper bytes differ')
            if not x:break
            count+=len(x);need(count<=row['bytes'],'Compared input exceeds expected full size');sh.update(x);rh.update(y)
        need(count==row['bytes']==b['rootKeeper']['bytes'] and
             sh.hexdigest()==rh.hexdigest()==row['sha256']==b['rootKeeper']['sha256'],
             'Whole SHM/Root size/SHA/EOF differs')
        need(s==M['signature'](os.fstat(source.fileno()))==M['signature'](Path(row['path']).lstat()) and
             k==M['signature'](os.fstat(root.fileno()))==M['signature'](Path(b['rootKeeper']['path']).lstat()),
             'Source or Root keeper changed during whole comparison')
        os.fsync(root.fileno())
    M['fsync_dir'](Path(b['rootKeeper']['path']).parent)
    return dict(source={key:row[key] for key in ('path','bytes','sha256')},rootKeeper=b['rootKeeper'],
                sourceIdentity=s,rootIdentity=k,bytes=count,sha256=sh.hexdigest(),eof=True,fullRawCmp=True,
                keeperFileAndParentFsynced=True,newPayloadCopy=False)


def original_custody(M,b,args,sp):
    keeper=Path(b['keeper']);cp=M['pin'](keeper/'RETIREMENT.json')
    need(args.custody_sha256 and cp['sha256']==args.custody_sha256,'Exact actual single-leaf retirement custody required')
    c=M['read'](cp);ip=M['pin'](keeper/'MANIFEST-AND-INTENT.json');intent=M['read'](ip);row=b['selected'][0]
    proof=intent['proof']
    need(c['source']==b['selected'] and c['rootKeeper']==b['rootKeeper'] and c['allSelectedAbsent'] is True and
         intent['source']==sp and intent['selected']==b['selected'] and intent['rootKeeper']==b['rootKeeper'] and
         proof['source']=={key:row[key] for key in ('path','bytes','sha256')} and
         proof['rootKeeper']==b['rootKeeper'] and proof['bytes']==row['bytes'] and proof['sha256']==row['sha256'] and
         proof['eof'] is True and proof['fullRawCmp'] is True and proof['keeperFileAndParentFsynced'] is True,
         'Typed original whole Root duplicate proof/custody differs')
    for retained in intent['retained']:M['verify'](retained['retained'])
    root_keeper(M,b)
    return cp


def remove_names(M,b,a,phase,keeper,before,frozen):
    row=b['selected'][0];authenticated=physical_source(M,b)[0]
    root_initial=before['protection']['rootKeeper']['identity']
    raw_fd=os.open(row['path'],os.O_RDONLY|os.O_NOFOLLOW)
    root_fd=None
    try:
        root_fd=os.open(b['rootKeeper']['path'],os.O_RDONLY|os.O_NOFOLLOW)
        expected=M['signature'](os.fstat(raw_fd))
        need(expected==authenticated and M['signature'](os.fstat(root_fd))==root_initial,
             'Acquired source/Root FD differs from authenticated original generation')
        compare_duplicate(M,b)
        visibility=dict(selected=M['process_visibility'](row['path']),
                        parent=M['process_visibility'](str(Path(row['path']).parent)))
        M['emit'](phase,'READERS-BEFORE-UNLINK.json',visibility,'root',a)
        need(all(not item['observed'] and not item['activeOwnJvms'] for item in visibility.values()),
             'Selected/parent reader or JVM appeared; defer')
        need(protect(M,b,a,frozen)==before['protection'] and siblings(M,b)==before['siblings'],'Pre-unlink preservation differs')
        M['verify_shared_lock'](LOCK,b);M['directory_costs'](b,a)
        parent=Path(row['path']).parent;parent_identity=before['siblings'][str(parent)]['identity'];M['directory'](parent,parent_identity)
        d=os.open(parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
        try:
            ds=os.fstat(d);need(ds.st_dev==parent_identity['device'] and ds.st_ino==parent_identity['inode'],'Parent FD generation differs')
            s=os.stat(Path(row['path']).name,dir_fd=d,follow_symlinks=False)
            need(M['signature'](s)==expected==M['signature'](os.fstat(raw_fd)) and s.st_nlink==1 and
                 root_initial==M['signature'](os.fstat(root_fd))==M['signature'](Path(b['rootKeeper']['path']).lstat()),
                 'Last source name/FD or whole Root keeper generation differs')
            frozen_source(M,frozen)
            os.unlink(Path(row['path']).name,dir_fd=d)
            M['STATE']['unlinked'].append(dict(path=row['path'],expectedIdentity=expected,rootKeeperIdentity=root_initial))  # BEFORE fsync.
            os.fsync(d)
        finally:os.close(d)
        need(os.fstat(raw_fd).st_nlink==0 and not os.path.lexists(row['path']),'Selected single name absence incomplete')
    finally:
        os.close(raw_fd)
        if root_fd is not None:os.close(root_fd)
    return M['emit'](keeper,'RETIREMENT.json',dict(source=b['selected'],rootKeeper=b['rootKeeper'],
                    unlinked=M['STATE']['unlinked'],allSelectedAbsent=True,rootWholeRawKeep=True,
                    actualFreedBytesNotClaimed=True,restoreBeforeFrozenReaders=True),'root',a)


def restore_names(M,b,a,phase):
    row=b['selected'][0];p=Path(row['path'])
    need(not os.path.lexists(p),'Never overwrite any existing or partial SHM recovery')
    keeper=root_keeper(M,b);M['directory'](p.parent);M['track_directory'](p.parent)
    raw=os.open(b['rootKeeper']['path'],os.O_RDONLY|os.O_NOFOLLOW)
    try:
        need(M['signature'](os.fstat(raw))==keeper['identity'],'Root restore FD generation differs')
        fd=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
        M['STATE']['created'].append(str(p));M['STATE']['restored'].append(str(p))
        count=0;digest=hashlib.sha256()
        with os.fdopen(fd,'wb',buffering=0) as out:
            while block:=os.read(raw,65536):
                need(count+len(block)<=row['bytes'],'Root recovery exceeds exact selected size')
                at=0
                while at<len(block):
                    n=out.write(block[at:]);need(n and n>0,'Short whole SHM restore write');at+=n
                count+=len(block);digest.update(block)
            need(count==row['bytes'] and digest.hexdigest()==row['sha256'],'Whole Root recovery EOF/size/SHA differs')
            need(keeper['identity']==M['signature'](os.fstat(raw))==M['signature'](Path(b['rootKeeper']['path']).lstat()),
                 'Whole Root keeper changed during SHM restore')
            os.fchmod(out.fileno(),row['mode']);os.fsync(out.fileno())
    finally:os.close(raw)
    M['fsync_dir'](p.parent);actual=M['pin'](p);s=p.lstat()
    need(all(actual[k]==row[k] for k in ('bytes','sha256')) and s.st_dev==26 and
         s.st_blocks*512<=b['futureRestoreRawAllocationBytes'] and stat.S_ISREG(s.st_mode) and
         stat.S_IMODE(s.st_mode)==row['mode'] and s.st_uid==row['uid'] and s.st_gid==row['gid'] and s.st_nlink==1,
         'Independent whole restored SHM readback/ownership/mode/link/allocation differs; retain partial state')
    return dict(fullFilePin=actual,bytes=count,eof=True,sourceRootKeeper=b['rootKeeper'],newDevice=s.st_dev,
                newInode=s.st_ino,mode=stat.S_IMODE(s.st_mode),links=s.st_nlink,
                oldInodeTimestampContinuityClaimed=False)


def main(args):
    global LOCK
    b,sp,cp,M,memory,frozen,admission_pin=initialize(args)
    need(args.mode in ('retire','restore'),'Literal SHM duplicate modes only')
    result=dict(status='FAILED',scope=b['scope'],mode=args.mode,source=sp,council=cp,firstFailure=None,closureErrors=[],operation=None)
    phase=None;rp=None;released=False;before=None;a=None;full_admission=None
    LOCK=os.fdopen(os.open(b['lock'],os.O_RDWR|os.O_NOFOLLOW|os.O_CLOEXEC),'r+b')
    try:
        M['verify_shared_lock'](LOCK,b);fcntl.flock(LOCK,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:LOCK.close();return 75
    except BaseException:LOCK.close();raise
    try:
        M['verify_shared_lock'](LOCK,b)
        frozen_source(M,frozen)
        a,ap,available=admission(args,b,sp,M,memory,result,admission_pin)
        full_admission=a
        # Root phase preserves the same full closure reserve, independent of filesystem.
        need(a['recordMaxBytes']['root']>a['closureReserveBytes'],'Root closure reservation exceeds pool')
        a=dict(a,recordMaxBytes=dict(a['recordMaxBytes'],root=a['recordMaxBytes']['root']-a['closureReserveBytes']))
        result['observedFreeBytesBefore']=available['filesystems']
        row=b['selected'][0];visibility=dict(selected=M['process_visibility'](row['path']),
                        parent=M['process_visibility'](str(Path(row['path']).parent)))
        need(all(not item['observed'] and not item['activeOwnJvms'] for item in visibility.values()),
             'Observed selected/parent reader or JVM; defer')
        if args.mode=='retire':physical_source(M,b)
        else:need(not os.path.lexists(row['path']),'Never overwrite an existing or partial raw restore')
        before=dict(protection=protect(M,b,a,frozen),siblings=siblings(M,b))
        keeper=Path(b['keeper'])
        if args.mode=='retire':need(not os.path.lexists(keeper),'Unqualified/original keeper exists; retain and refuse replay')
        else:prior_custody=original_custody(M,b,args,sp)
        witness=memory['memory_plan'](a);result['memoryBeforeMutation']=witness
        need(witness['fits'] is True and witness['additionalMemoryBytesRequired']==a['additionalMemoryBytesRequired'],'Fresh pre-mutation shared memory plan does not fit')
        M['verify_shared_lock'](LOCK,b)
        frozen_source(M,frozen)
        phase=Path(a['phase']);need(not os.path.lexists(phase),'Original attempt exists; no automatic replay')
        M['directory'](phase.parent.parent);M['track_directory'](phase.parent.parent)
        if not phase.parent.exists():M['track_directory'](phase.parent,new=True);phase.parent.mkdir(mode=0o700);M['fsync_dir'](phase.parent.parent)
        M['directory'](phase.parent);M['track_directory'](phase.parent);M['track_directory'](phase,new=True);phase.mkdir(mode=0o700);M['fsync_dir'](phase.parent)
        M['emit'](phase,'START.json',dict(pid=os.getpid(),utc=M['utc'](),source=sp,council=cp,admission=ap,available=available,visibility=visibility),'root',a)
        M['emit'](phase,'GUARDS-BEFORE.json',before,'root',a)
        if args.mode=='retire':
            M['directory'](keeper.parent);M['track_directory'](keeper.parent);M['track_directory'](keeper,new=True);keeper.mkdir(mode=0o700);M['fsync_dir'](keeper.parent)
            retained=retain_source(M,b,sp,cp,ap,a,keeper,frozen)
            proof=compare_duplicate(M,b)
            intent=M['emit'](keeper,'MANIFEST-AND-INTENT.json',dict(source=sp,council=cp,selected=b['selected'],rootKeeper=b['rootKeeper'],
                proof=proof,retained=retained,restoreRequiresFreshAdmission=True),'root',a)
            retirement=remove_names(M,b,a,phase,keeper,before,frozen)
            result['operation']=dict(intent=intent,rootKeeper=b['rootKeeper'],retirement=retirement,
                                     sourceAllocatedBytes=row['allocatedBytes'],actualSHMGainMustBeObserved=True,
                                     newPayloadCopy=False)
        else:
            frozen_source(M,frozen)
            result['operation']=restore_names(M,b,a,phase)
            result['operation']['priorCustody']=prior_custody
            result['operation']['custody']=M['emit'](keeper,'RESTORE-CUSTODY.json',result['operation'],'root',a)
        M['directory_costs'](b,a)
        need(protect(M,b,a,frozen)==before['protection'] and siblings(M,b)==before['siblings'],'Final preservation differs')
        result['status']='SUCCESS'
    except BaseException as error:
        result['firstFailure']=dict(type=type(error).__name__,message=str(error));traceback.print_exc()
    finally:
        if full_admission is not None:a=full_admission  # Restore the reserved Root closure quota.
        try:
            try:frozen_source(M,frozen)
            except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            if before is not None:
                try:
                    after=dict(protection=protect(M,b,a,frozen),siblings=siblings(M,b));matched=after==before;result['preservationMatched']=matched
                    need(matched,'Guard closure mismatch')
                    if phase:M['emit'](phase,'GUARDS-AFTER.json',dict(matches=matched,after=after),'root',a,closing=True)
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            result['state']=M['STATE']
            if a is not None:
                try:result['observedFreeBytesAfter']=M['free_bytes']()
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            if phase:
                try:rp=M['emit'](phase,'RESULT.json',result,'root',a,closing=True)
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
        finally:
            try:fcntl.flock(LOCK,fcntl.LOCK_UN);released=True
            finally:LOCK.close()
        if phase and rp:
            try:M['emit'](phase,'LOCK-RELEASED.json',dict(released=released,result=rp,closureErrors=result['closureErrors']),'root',a,closing=True)
            except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
        print(json.dumps(dict(result=result,resultPin=rp,released=released),sort_keys=True))
    return 0 if result['status']=='SUCCESS' else 1


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--mode',required=True,choices=['retire','restore'])
    for flag in ['source-sha256','acceptance','acceptance-sha256','resource-admission','resource-admission-sha256']:p.add_argument('--'+flag,required=True)
    p.add_argument('--custody-sha256')
    raise SystemExit(main(p.parse_args()))
