"""Literal old2010 Root proof JSON current71 lossless reference; SOURCE ONLY, Turing operates."""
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
    need(b['kind']=='rootproofjson' and b['sourceRoot']==str(HERE),'Literal reviewed role/root required')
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
    for k in ('rssBudgetBytes', 'codecAddressSpaceLimitBytes', 'childTimeoutSeconds'):
        need(M['amount'](a[k]) and a[k] > 0, 'Positive full RSS/AS/time allowance required')
    need(a['childTimeoutSeconds'] <= 45 and a['rssBudgetIncludesPythonCodecAndBuffers'] is True, 'Bounded codec/full memory costs required')
    need(a['codec'] == b['codec'], 'Codec pin differs')
    M['verify'](b['codec'])
    root = a['recordMaxBytes']['root'] + a['directoryMaxBytes']['root'] + a['temporaryBytes']['root']
    shm = a['recordMaxBytes']['shm'] + a['directoryMaxBytes']['shm'] + a['temporaryBytes']['shm']
    if args.mode == 'retire':
        root += a['frameMaxBytes'] + a['frameAllocationAllowanceBytes']
    if args.mode == 'restore':
        root += b['futureRestoreRawAllocationBytes']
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
    plan = M['read'](b['protection'], HERE / 'PROTECTION.json')
    pins = [M['verify'](r) for r in plan['pins'] + a['preservationPins']]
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
    return dict(frozenSource=frozen_pins,pins=pins,trees=trees,retiredRoles=retired,watch=[M['pin'](p) for p in plan['watchAtEntry']])


def bind_entry_generation(M,b,args):
    expected=b['selected'][0];criteria=b['selectionCriteria']
    if args.mode=='retire':
        p=Path(expected['path']);need(p.resolve(strict=True)==p,'Literal physical selected proof required')
        before=p.lstat();identity=M['signature'](before)
        need(stat.S_ISREG(before.st_mode) and before.st_uid==os.getuid()==criteria['uid'] and
             before.st_gid==os.getgid()==criteria['gid'] and before.st_dev==criteria['device'] and
             before.st_nlink==criteria['links'] and stat.S_IMODE(before.st_mode)==criteria['mode'] and
             before.st_size==expected['bytes'],'Fresh owned single-link proof generation required')
        M['verify']({k:expected[k] for k in ('path','bytes','sha256')})
        need(identity==M['signature'](p.lstat()),'Selected generation changed during authenticated binding')
        row=dict(expected,device=before.st_dev,inode=before.st_ino,uid=before.st_uid,gid=before.st_gid,
                 mode=stat.S_IMODE(before.st_mode),links=before.st_nlink,mtimeNs=before.st_mtime_ns,
                 ctimeNs=before.st_ctime_ns,allocatedBytes=before.st_blocks*512)
    else:
        cp=M['pin'](Path(b['keeper'])/'RETIREMENT.json')
        need(args.custody_sha256 and cp['sha256']==args.custody_sha256,'Exact original retirement generation required')
        rows=M['read'](cp)['source'];need(len(rows)==1,'Literal single proof role required');row=rows[0]
    need(all(row[k]==v for k,v in expected.items()) and all(row[k]==v for k,v in criteria.items()) and
         all(type(row[k]) is int and row[k]>0 for k in ('inode','mtimeNs','ctimeNs','allocatedBytes')),
         'Observed/original retired generation differs from the frozen literal proof contract')
    resolved=dict(b);resolved['selected']=[row]
    return resolved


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
    need(known + 65536 <= a['recordMaxBytes']['root'], 'All source/code/council/admission plus dynamic records exceed Root cap')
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


def staged_reference(M,b,a,phase):
    row=b['selected'][0]
    need(b['dictionary'] is None,'Literal nondictionary reference required');physical_source(M,b)
    staged=M['encode'](row,phase/'staged-baseline-EXACT-RAW-JAR-RECOVERY.json.zst',0,b,a,phase)
    need(b['dictionary'] is None,'Literal nondictionary reference required');physical_source(M,b)
    need(Path(staged['path']).lstat().st_blocks*512<=a['temporaryBytes']['shm'],
         'Completed staging frame exceeds charged SHM allocation; retain output')
    M['emit'](phase,'STAGED-FRAME.json',dict(frame=staged,completeEncoderExit=True,
              recoveryQualified=False,durableRootFrame=False),'shm',a)
    identity=M['signature'](Path(staged['path']).lstat())
    need(M['verify'](staged)==staged and identity==M['signature'](Path(staged['path']).lstat()),
         'Completed staging generation changed')
    return staged,identity


def publication_fit(M,memory,b,a,phase,staged,staged_identity,frozen):
    frozen_source(M,frozen);M['verify'](staged)
    need(M['signature'](Path(staged['path']).lstat())==staged_identity,'Completed staging generation changed before Root publication')
    need(b['dictionary'] is None,'Literal nondictionary reference required');physical_source(M,b)
    block=os.statvfs(b['rootFilesystem']).f_frsize
    frame_allocation=((staged['bytes']+block-1)//block)*block+a['frameAllocationAllowanceBytes']
    need(frame_allocation<=a['frameMaxBytes']+a['frameAllocationAllowanceBytes'],
         'Actual staged frame exceeds the reviewed Root frame allocation cap')
    root_required=frame_allocation+a['recordMaxBytes']['root']+a['directoryMaxBytes']['root']+a['temporaryBytes']['root']
    free=M['free_bytes']();witness=memory['memory_plan'](a)
    need(witness['fits'] is True and witness['additionalMemoryBytesRequired']==a['additionalMemoryBytesRequired'],
         'Fresh full simultaneous staging/publication memory plan does not fit')
    need(free[b['rootFilesystem']]>=root_required+a['reserveBytes'][b['rootFilesystem']],
         'Completed staged frame plus all Source/council/admission/records/dirs/reserve does not fit Root')
    return M['emit'](phase,'ROOT-PUBLICATION-FIT.json',dict(frame=staged,frameAllocationBound=frame_allocation,
             additionalRootRequired=root_required,reserve=a['reserveBytes'][b['rootFilesystem']],
             available=free,memory=witness,allSourceAndDynamicRecordsCap=a['recordMaxBytes']['root'],
             existingStagingRemainsCharged=True,fullInitialMemoryBillRecheckedConservatively=True),'shm',a)


def new_root_reference(M,b,a,phase,keeper,staged,staged_identity):
    row=b['selected'][0]
    need(b['dictionary'] is None,'Literal nondictionary reference required');physical_source(M,b);M['verify'](staged)
    frame_path=keeper/'baseline-EXACT-RAW-JAR-RECOVERY.json.zst'
    source_fd=os.open(staged['path'],os.O_RDONLY|os.O_NOFOLLOW)
    try:
        initial=M['signature'](os.fstat(source_fd))
        need(initial==staged_identity==M['signature'](Path(staged['path']).lstat()),'Staging FD/path generation differs')
        fd=os.open(frame_path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
        M['STATE']['created'].append(str(frame_path))
        with os.fdopen(fd,'wb',buffering=0) as out:
            count=0;digest=hashlib.sha256()
            while block:=os.read(source_fd,65536):
                need(count+len(block)<=staged['bytes']<=a['frameMaxBytes'],'Root frame copy exceeds completed/capped staging size')
                at=0
                while at<len(block):
                    n=out.write(block[at:]);need(n and n>0,'Short cross-filesystem Root frame copy');at+=n
                count+=len(block);digest.update(block)
            need(count==staged['bytes'] and digest.hexdigest()==staged['sha256'],
                 'Whole staging copy size/SHA/EOF differs')
            need(initial==M['signature'](os.fstat(source_fd))==M['signature'](Path(staged['path']).lstat()),
                 'Staging frame changed during Root publication')
            os.fsync(out.fileno())
    finally:os.close(source_fd)
    M['fsync_dir'](keeper)
    frame=M['pin'](frame_path)
    need(all(frame[k]==staged[k] for k in ('bytes','sha256')),'Independent Root frame reopen/readback differs')
    need(frame_path.lstat().st_blocks*512<=a['frameMaxBytes']+a['frameAllocationAllowanceBytes'],
         'Actual published Root allocation exceeds cap; retain all output')
    M['verify'](staged);need(b['dictionary'] is None,'Literal nondictionary reference required')
    proof=M['decode_stream'](row,frame,b,a,phase)
    need(proof==dict(name=row['name'],bytes=row['bytes'],sha256=row['sha256'],eof=True,
                    fullRawCmp=True,materializedFullFile=False),'New independent full Root stream proof required')
    return frame,proof


def discard_qualified_staging(M,b,a,phase,staged,identity,frame,intent,retirement,frozen):
    need(b['discardQualifiedStagingOnSuccess'] is True and
         staged['path']==str(phase/'staged-baseline-EXACT-RAW-JAR-RECOVERY.json.zst'),'Only this attempt staging temporary may be discarded')
    frozen_source(M,frozen);M['verify'](frame)
    durable=M['read'](intent);retired=M['read'](retirement);row=b['selected'][0]
    need(durable['frame']==frame and durable['stagingFrame']==staged and durable['selected']==b['selected'] and
         durable['proof']==dict(name=row['name'],bytes=row['bytes'],sha256=row['sha256'],eof=True,
                               fullRawCmp=True,materializedFullFile=False) and
         retired['frame']==frame and retired['source']==b['selected'] and retired['allSelectedAbsent'] is True and
         all(not os.path.lexists(r['path']) for r in b['selected']),
         'Exact durable Root recovery and selected retirement required before temporary discard')
    M['verify'](staged);parent=M['directory'](phase)
    raw=os.open(staged['path'],os.O_RDONLY|os.O_NOFOLLOW)
    try:
        with os.fdopen(raw,'rb',closefd=False) as f:
            need(M['signature'](os.fstat(raw))==identity and hashlib.file_digest(f,'sha256').hexdigest()==staged['sha256'],
                 'Owned staging FD/generation/hash differs')
        d=os.open(phase,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
        try:
            directory=os.fstat(d)
            need(directory.st_dev==parent['device'] and directory.st_ino==parent['inode'] and
                 M['signature'](os.stat(Path(staged['path']).name,dir_fd=d,follow_symlinks=False))==identity==M['signature'](os.fstat(raw)),
                 'Last staging name/FD/parent generation differs')
            frozen_source(M,frozen);M['verify_shared_lock'](LOCK,b)
            os.unlink(Path(staged['path']).name,dir_fd=d)
            M['STATE'].setdefault('temporaryUnlinked',[]).append(dict(path=staged['path'],expectedIdentity=identity,
                        qualifiedFrame=frame,selectedRootUnlinkAttributionSeparate=True))  # BEFORE fsync.
            os.fsync(d)
        finally:os.close(d)
    finally:os.close(raw)
    return M['emit'](phase,'STAGING-TEMP-RETIREMENT.json',dict(stagingFrame=staged,qualifiedRootFrame=frame,
                    absent=not os.path.lexists(staged['path']),selectedRootRetirement=retirement,
                    measuredFreeBytesCreditClaimed=False),'shm',a)


def restored_frame(M,b,args,sp):
    keeper=Path(b['keeper']);cp=M['pin'](keeper/'RETIREMENT.json')
    need(args.custody_sha256 and cp['sha256']==args.custody_sha256,'Exact actual retirement custody required')
    custody=M['read'](cp);ip=M['pin'](keeper/'MANIFEST-AND-INTENT.json');intent=M['read'](ip)
    row=b['selected'][0];frame=custody['frame']
    need(custody['source']==b['selected'] and custody['allSelectedAbsent'] is True and
         frame['path']==str(keeper/'baseline-EXACT-RAW-JAR-RECOVERY.json.zst') and intent['source']==sp and
         intent['selected']==b['selected'] and intent['dictionary']==b['dictionary'] and intent['frame']==frame and
         intent['proof']==dict(name=row['name'],bytes=row['bytes'],sha256=row['sha256'],eof=True,
                               fullRawCmp=True,materializedFullFile=False),'Typed original new-frame custody/whole-stream proof differs')
    for retained in intent['retained']:M['verify'](retained['retained'])
    M['verify'](frame);need(b['dictionary'] is None,'Literal nondictionary reference required')
    return frame,cp


def remove_names(M,b,a,phase,keeper,before,frame,frozen):
    authenticated=physical_source(M,b);M['verify'](frame)
    raw_fd=os.open(b['selected'][0]['path'],os.O_RDONLY|os.O_NOFOLLOW)
    try:
        expected=M['signature'](os.fstat(raw_fd))
        need(expected==authenticated[0],'Acquired raw FD differs from authenticated original generation')
        remaining=list(b['selected'])
        while remaining:
            need(protect(M,b,a,frozen)==before['protection'] and siblings(M,b)==before['siblings'],'Pre-unlink preservation differs')
            M['verify_shared_lock'](LOCK,b);M['directory_costs'](b,a)
            row=remaining[0];parent=Path(row['path']).parent;parent_identity=before['siblings'][str(parent)]['identity'];M['directory'](parent,parent_identity)
            d=os.open(parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try:
                ds=os.fstat(d);need(ds.st_dev==parent_identity['device'] and ds.st_ino==parent_identity['inode'],'Parent directory FD generation differs')
                s=os.stat(Path(row['path']).name,dir_fd=d,follow_symlinks=False)
                need(M['signature'](s)==expected==M['signature'](os.fstat(raw_fd)) and s.st_nlink==len(remaining),'Last exact alias/FD generation differs')
                frozen_source(M,frozen)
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
    b,sp,cp,M,memory,frozen,admission_pin=initialize(args)
    need(args.mode in ('retire','restore'),'Literal Root role modes only')
    result=dict(status='FAILED',scope=b['scope'],mode=args.mode,source=sp,council=cp,firstFailure=None,closureErrors=[],operation=None)
    phase=None;rp=None;released=False;before=None;a=None
    LOCK=os.fdopen(os.open(b['lock'],os.O_RDWR|os.O_NOFOLLOW|os.O_CLOEXEC),'r+b')
    try:
        M['verify_shared_lock'](LOCK,b);fcntl.flock(LOCK,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:LOCK.close();return 75
    except BaseException:LOCK.close();raise
    try:
        M['verify_shared_lock'](LOCK,b)
        frozen_source(M,frozen)
        a,ap,available=admission(args,b,sp,M,memory,result,admission_pin)
        b=bind_entry_generation(M,b,args)  # Fresh under-EXNB facts, never invented historical identity.
        result['selectedGeneration']=b['selected']
        result['observedFreeBytesBefore']=available['filesystems']
        row=b['selected'][0];visibility=M['process_visibility'](row['path'])
        need(not visibility['observed'] and not visibility['activeOwnJvms'],'Observed selected reader/JVM; defer')
        if args.mode=='retire':physical_source(M,b)
        else:need(not os.path.lexists(row['path']),'Never overwrite an existing or partial raw restore')
        before=dict(protection=protect(M,b,a,frozen),siblings=siblings(M,b))
        keeper=Path(b['keeper']);frame=None
        if args.mode=='retire':need(not os.path.lexists(keeper),'Unqualified/original keeper exists; retain and refuse replay')
        else:frame,prior_custody=restored_frame(M,b,args,sp)
        witness=memory['memory_plan'](a);result['memoryBeforeMutation']=witness
        need(witness['fits'] is True and witness['additionalMemoryBytesRequired']==a['additionalMemoryBytesRequired'],'Fresh pre-mutation shared memory plan does not fit')
        M['verify_shared_lock'](LOCK,b)
        frozen_source(M,frozen)
        phase=Path(a['phase']);need(not os.path.lexists(phase),'Original attempt exists; no automatic replay')
        M['directory'](phase.parent.parent);M['track_directory'](phase.parent.parent)
        if not phase.parent.exists():M['track_directory'](phase.parent,new=True);phase.parent.mkdir(mode=0o700);M['fsync_dir'](phase.parent.parent)
        M['directory'](phase.parent);M['track_directory'](phase.parent);M['track_directory'](phase,new=True);phase.mkdir(mode=0o700);M['fsync_dir'](phase.parent)
        M['emit'](phase,'START.json',dict(pid=os.getpid(),utc=M['utc'](),source=sp,council=cp,admission=ap,available=available,visibility=visibility),'shm',a)
        M['emit'](phase,'GUARDS-BEFORE.json',before,'shm',a)
        if args.mode=='retire':
            staged,staged_identity=staged_reference(M,b,a,phase)
            need(protect(M,b,a,frozen)==before['protection'] and siblings(M,b)==before['siblings'],
                 'Preservation differs after staging; no Root publication')
            publication=publication_fit(M,memory,b,a,phase,staged,staged_identity,frozen)
            M['verify_shared_lock'](LOCK,b);frozen_source(M,frozen)
            M['directory'](keeper.parent);M['track_directory'](keeper.parent);M['track_directory'](keeper,new=True);keeper.mkdir(mode=0o700);M['fsync_dir'](keeper.parent)
            retained=retain_source(M,b,sp,cp,ap,a,keeper,frozen)
            frame,proof=new_root_reference(M,b,a,phase,keeper,staged,staged_identity)
            intent=M['emit'](keeper,'MANIFEST-AND-INTENT.json',dict(source=sp,council=cp,selected=b['selected'],frame=frame,
                dictionary=b['dictionary'],proof=proof,retained=retained,stagingFrame=staged,publicationFit=publication,
                restoreRequiresFreshAdmission=True),'root',a)
            retirement=remove_names(M,b,a,phase,keeper,before,frame,frozen)
            result['operation']=dict(intent=intent,frame=frame,stagingFrame=staged,publicationFit=publication,
                                     retirement=retirement,sourceAllocatedBytes=row['allocatedBytes'],
                                     netRootGainMustBeObserved=True,independentFullFileRestoreClaimed=False)
            result['operation']['stagingRetirement']=discard_qualified_staging(M,b,a,phase,staged,staged_identity,
                                                        frame,intent,retirement,frozen)
        else:
            frozen_source(M,frozen)
            result['operation']=restore_names(M,b,a,phase,frame)
            result['operation']['priorCustody']=prior_custody
            result['operation']['custody']=M['emit'](keeper,'RESTORE-CUSTODY.json',result['operation'],'root',a)
        M['directory_costs'](b,a)
        need(protect(M,b,a,frozen)==before['protection'] and siblings(M,b)==before['siblings'],'Final preservation differs')
        result['status']='SUCCESS'
    except BaseException as error:
        result['firstFailure']=dict(type=type(error).__name__,message=str(error));traceback.print_exc()
    finally:
        try:
            try:frozen_source(M,frozen)
            except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            if before is not None:
                try:
                    after=dict(protection=protect(M,b,a,frozen),siblings=siblings(M,b));matched=after==before;result['preservationMatched']=matched
                    need(matched,'Guard closure mismatch')
                    if phase:M['emit'](phase,'GUARDS-AFTER.json',dict(matches=matched,after=after),'shm',a,closing=True)
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
            result['state']=M['STATE']
            if a is not None:
                try:result['observedFreeBytesAfter']=M['free_bytes']()
                except BaseException as e:result['status']='FAILED';result['closureErrors'].append(str(e))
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
    p=argparse.ArgumentParser();p.add_argument('--mode',required=True,choices=['retire','restore'])
    for flag in ['source-sha256','acceptance','acceptance-sha256','resource-admission','resource-admission-sha256']:p.add_argument('--'+flag,required=True)
    p.add_argument('--custody-sha256')
    raise SystemExit(main(p.parse_args()))
