"""Fixed one-file local gzip custody, then separately admitted retire/publish. SOURCE."""
import sys
sys.dont_write_bytecode = True
import argparse
import ast
import datetime
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import time
import traceback

HERE = Path(__file__).resolve().parent


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def bootstrap(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical Source file required')
    with os.fdopen(os.open(p,os.O_RDONLY|os.O_NOFOLLOW),'rb') as f:
        before = os.fstat(f.fileno())
        need(stat.S_ISREG(before.st_mode),'Regular Source required')
        sha = hashlib.file_digest(f,'sha256').hexdigest()
        after = os.fstat(f.fileno())
        sig = lambda s:(s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,s.st_ctime_ns,s.st_mode,s.st_nlink)
        need(sig(before)==sig(after)==sig(p.lstat()),'Source changed during pin')
    return dict(path=str(p),bytes=before.st_size,sha256=sha)


def load(row):
    need(bootstrap(row['path'])==row,'Frozen Source pin differs')
    raw=Path(row['path']).read_bytes()
    need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256']
         and bootstrap(row['path'])==row,'Source changed during parse')
    return json.loads(raw)


def metadata_except(C, root, selected):
    rows=[]
    root=Path(root)
    for folder, children, names in os.walk(root,followlinks=False):
        children.sort()
        p=Path(folder)
        rows.append(dict(relative=p.relative_to(root).as_posix(),kind='dir',value=C['directory'](p)))
        for name in children:
            C['directory'](p/name)
        for name in sorted(names):
            q=p/name
            if str(q)==selected:
                continue
            s=q.lstat()
            need(stat.S_ISREG(s.st_mode) and q.resolve(strict=True)==q,'Unselected metadata type/path differs')
            rows.append(dict(relative=q.relative_to(root).as_posix(),kind='file',value=C['identity'](s)))
    return dict(files=sum(r['kind']=='file' for r in rows),directories=sum(r['kind']=='dir' for r in rows),
                sha256=hashlib.sha256(json.dumps(rows,sort_keys=True,separators=(',',':')).encode()).hexdigest())


def frame_pin(C, path):
    p=Path(path)
    row=C['pin'](p)
    s=p.lstat()
    need(stat.S_ISREG(s.st_mode) and s.st_uid==s.st_gid==1000 and s.st_nlink==1
         and stat.S_IMODE(s.st_mode)==0o600,'Owned single-link0600 frame required')
    return dict(pin=row,identity=C['identity'](s))


def compare_frame(C, frame, selected, rawfd=None):
    before=frame_pin(C,frame)
    digest=hashlib.sha256()
    total=0
    if rawfd is not None:
        os.lseek(rawfd,0,os.SEEK_SET)
    with os.fdopen(os.open(frame,os.O_RDONLY|os.O_NOFOLLOW),'rb') as packed:
        need(C['identity'](os.fstat(packed.fileno()))==before['identity'],'Opened frame differs')
        with gzip.GzipFile(fileobj=packed,mode='rb') as decoded:
            while True:
                a=decoded.read(65536)
                if rawfd is not None:
                    original=os.read(rawfd,65536)
                    need(a==original,'Full decoded frame/raw bytes differ')
                if not a:
                    break
                total+=len(a)
                need(total<=selected['identity']['bytes'],'Decoded frame exceeds exact original length')
                digest.update(a)
        need(C['identity'](os.fstat(packed.fileno()))==before['identity'],'Frame changed during decode')
    need(frame_pin(C,frame)==before and total==selected['identity']['bytes']
         and digest.hexdigest()==selected['recordedExpectedSha256'],'Independent whole EOF/size/SHA differs')
    if rawfd is not None:
        need(C['identity'](os.fstat(rawfd))==C['identity'](Path(selected['path']).lstat())
             ==selected['identity'],'Original FD/name changed during whole comparison')
    return dict(frame=before,decodedBytes=total,decodedSha256=digest.hexdigest(),
                independentEOF=True,fullRawByteCompare=rawfd is not None)


class CappedWriter:
    def __init__(self,stream,cap):
        self.stream,self.cap=stream,cap

    def write(self,data):
        need(self.stream.tell()+len(data)<=self.cap,'Measured frame cap exceeded; preserve original/partial')
        n=self.stream.write(data)
        need(n==len(data),'Short frame write')
        return n

    def flush(self):
        self.stream.flush()


def main(args):
    sp=bootstrap(HERE/'PINS.json')
    need(sp['sha256']==args.source_sha256,'Exact custody Source required')
    source=load(sp)
    for row in source['files']:
        need(bootstrap(row['path'])==row,'Source member differs')
    b=load(source['bindings'])
    cp=bootstrap(args.council)
    need(cp['sha256']==args.council_sha256,'Exact CODE council required')
    council=load(cp)
    need(council['decision']=='ACCEPT' and council['scope']==b['scope'] and council['findings']==[]
         and council['sourcePacketPins']==sp and council['parentIdeaPins']==b['parentIdeaPins'],
         'Custody/retire exact CODE/idea council association differs')
    for row in (b['counterHelper'],b['mappingHelper'],b['memoryModule']):
        need(bootstrap(row['path'])==row,'Maintained definitions differ')
    # Definitions only. Neither maintained __main__ is invoked.
    C=runpy.run_path(b['counterHelper']['path'])
    M=runpy.run_path(b['mappingHelper']['path'])
    authority=load(b['memoryAuthority'])
    need(authority['decision']=='ACCEPT' and
         [r for r in authority['code'] if r['path']==b['memoryModule']['path']]==[b['memoryModule']],
         'Exact shared5b source association differs')
    module_bytes=Path(b['memoryModule']['path']).read_bytes()
    need(hashlib.sha256(module_bytes).hexdigest()==b['memoryModule']['sha256'],'Memory definition bytes differ')
    nodes=[n for n in ast.parse(module_bytes).body if isinstance(n,ast.FunctionDef)
           and n.name in ('require','memory_plan')]
    need(sorted(n.name for n in nodes)==['memory_plan','require'],'Shared pure memory definitions missing')
    memory_scope=dict(Path=Path,time=time,os=os)
    exec(compile(ast.Module(body=nodes,type_ignores=[]),b['memoryModule']['path'],'exec'),memory_scope)
    parent=load(b['parentIdeaPins'])
    parent_source=load(parent['source'])
    original=load(parent_source['selected'])
    need(b['selected']=={k:original[k] for k in ('path','identity','recordedExpectedSha256')}
         and b['selected']['identity']['bytes']==67966594 and b['selected']['identity']['allocatedBytes']==67969024,
         'Exact one-host parent scope required')
    count={k:load(row) for k,row in b['countRecords'].items()}
    counter_source=load(b['counterSourcePins'])
    counter_council=load(b['counterCouncil'])
    need(counter_council['decision']=='ACCEPT' and counter_council['findings']==[]
         and counter_council['sourcePacketPins']==b['counterSourcePins']
         and counter_council['parentIdeaPins']==b['parentIdeaPins'],
         'Accepted original count Source/council association differs')
    need(count['result']['status']=='COUNT_ONLY_COMPLETE_ORIGINAL_KEPT_NO_CUSTODY'
         and count['result']['exitCode']==count['terminal']['exitCode']==0
         and count['terminal']['status']=='CLOSED0' and not count['terminal']['closureErrors']
         and count['release']['released'] and not count['release']['closureErrors']
         and count['release']['result']==b['countRecords']['result']
         and count['terminal']['result']==b['countRecords']['result']
         and count['terminal']['release']==b['countRecords']['release']
         and count['start']['source']==b['counterSourcePins']
         and count['start']['council']==b['counterCouncil']
         and count['result']['guardsMatch'] is True and not count['result']['errors']
         and count['result']['rawPresentUnchanged'] is True
         and count['result']['archiveFileCreated'] is False and count['result']['rawUnlinked'] is False
         and count['result']['countedGzipBytes']==b['frameBytes']==19153599
         and count['result']['countedGzipRoundedBytes']==b['frameAllocation']==19156992
         and count['result']['wholeRawSha256']==b['selected']['recordedExpectedSha256'],
         'Actual original CLOSED0 count join differs; never recount')
    ap=bootstrap(args.admission)
    need(ap['sha256']==args.admission_sha256,'Fresh admission SHA differs')
    a=load(ap)
    mode=args.mode
    phase=Path(b['phases'][mode])
    need(a['decision']=='ACCEPT' and a['scope']==b['scope'] and a['mode']==mode
         and a['sourcePinsSha256']==sp['sha256'] and a['phase']==str(phase)
         and a['operatorRole'] in ('Dirac','Mainparent') and a['consumersReleased'] is True
         and a['allLiveOutputsCharged'] is True,'Exact phase/Root-role admission required')
    issued,expires=(datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt','expiresAt'))
    now=datetime.datetime.now(datetime.timezone.utc)
    need(issued.tzinfo and expires.tzinfo and issued<=now<expires
         and 0<(expires-issued).total_seconds()<=300,'Fresh finite admission required')
    for key in ('additionalBytesRequired',):
        need(set(a[key])=={'/workspace/alldoc','/dev/shm'}
             and all(type(v) is int and v>=0 for v in a[key].values()),'Typed full two-FS costs required')
    limits=b['minimumBills'][mode]
    need(all(a['additionalBytesRequired'][fs]>=limits[fs] for fs in limits)
         and type(a['rssBudgetBytes']) is int and a['rssBudgetBytes']>=134217728
         and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes']>0
         and type(a['additionalMemoryBytesRequired']) is int
         and a['additionalMemoryBytesRequired']==a['rssBudgetBytes']+sum(a['additionalBytesRequired'].values()),
         'Full unchanged RSS/two-FS/max cost required')
    need(a['recordMaxBytes']==262144 and type(a['recordMaxBytes']) is int
         and a['closureReserveBytes']==65536 and type(a['closureReserveBytes']) is int
         and isinstance(a['phaseGuardPins'],list),'Exact compact record/phase guard bill required')
    custody_rows=[]
    custody_result=None
    if mode=='RETIRE_PUBLISH':
        need(set(a['custodyRecords'])=={'start','result','release','terminal'},'Exact custody record set required')
        expected={'start':'START.json','result':'RESULT.json','release':'LOCK-RELEASED.json','terminal':'TERMINAL.json'}
        for k,n in expected.items():
            need(a['custodyRecords'][k]['path']==str(Path(b['phases']['CUSTODY'])/n),'Custody path association differs')
        custody={k:load(row) for k,row in a['custodyRecords'].items()}
        need(custody['result']['status']=='LOCAL_GZIP_CUSTODY_VERIFIED_RAW_KEPT'
             and custody['result']['exitCode']==custody['terminal']['exitCode']==0
             and custody['terminal']['status']=='CLOSED0' and not custody['terminal']['closureErrors']
             and custody['release']['released'] and not custody['release']['closureErrors']
             and custody['release']['result']==a['custodyRecords']['result']
             and custody['terminal']['result']==a['custodyRecords']['result']
             and custody['terminal']['release']==a['custodyRecords']['release']
              and custody['start']['source']==sp and custody['result']['source']==sp
              and custody['result']['rawUnlinked'] is False and not custody['result']['errors']
              and not custody['terminal']['errors'] and custody['result']['guardsMatch'] is True
              and custody['result']['rawPresentUnchanged'] is True,
             'Actual same-Source CLOSED0 custody join differs')
        custody_rows=list(a['custodyRecords'].values())
        custody_result=custody['result']
    frozen=source['files']+[sp,cp,ap,b['parentIdeaPins'],b['counterSourcePins'],b['counterHelper'],
            b['mappingHelper'],b['memoryModule'],b['memoryAuthority']]+parent['files']
    frozen+=list(b['countRecords'].values())+custody_rows+[b['countToolClosure']]
    frozen+=counter_source['files']+[b['counterCouncil'],count['start']['admission']]
    raw=Path(b['selected']['path'])
    frame=Path(b['shmFrame'])
    root_keeper=Path(b['rootKeeper'])
    need(not phase.exists(),'Existing phase: collect only, never replay')
    lock=os.open(b['lock'],os.O_RDONLY|os.O_NOFOLLOW)
    acquired=phase_owned=False
    rawfd=keeperfd=None
    before=proof=None
    written=0
    directory_before={}
    result_pin=release_pin=None
    closing_errors=[]
    result=dict(status='PREFLIGHT_REFUSAL',exitCode=1,errors=[],rawUnlinked=False,
                actualRootAllocationRetired=0,rootFramePublished=False,noAutomaticRetry=True)

    def emit(parent,name,value,closing=False):
        nonlocal written
        data=(json.dumps(value,sort_keys=True,indent=2)+'\n').encode()
        charge=((len(data)+4095)//4096)*4096
        need(written+charge<=a['recordMaxBytes']-(0 if closing else a['closureReserveBytes']),
             'Root record cap exceeded; retain partials/keeper')
        written+=charge
        path=Path(parent)/name
        with os.fdopen(os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as f:
            need(f.write(data)==len(data),'Short metadata write')
            f.flush();os.fsync(f.fileno())
        C['syncdir'](path.parent)
        row=C['pin'](path)
        need(row['bytes']==len(data) and row['sha256']==hashlib.sha256(data).hexdigest(),'Metadata readback differs')
        return row

    def guards():
        C['lock_generation'](lock,b)
        return dict(frozen=[C['verify'](r) for r in frozen],
            protected=[C['verify'](r) for r in b['guardPins']+a['phaseGuardPins']],
            others=metadata_except(C,b['toolchainRoot'],str(raw)))

    def raw_cas():
        need(raw.resolve(strict=True)==raw and C['identity'](os.fstat(rawfd))==C['identity'](raw.lstat())
             ==b['selected']['identity'],'Raw original FD/name generation differs')

    def keeper_cas():
        need(keeperfd is not None and proof is not None,'Held custody keeper FD/proof required')
        need(frame.resolve(strict=True)==frame and
             C['identity'](os.fstat(keeperfd))==C['identity'](frame.lstat())==proof['frame']['identity'],
             'Held SHM keeper FD/name generation differs')
        need(frame_pin(C,frame)==proof['frame'],'Held SHM keeper whole bytes/SHA differ')
        need(C['identity'](os.fstat(keeperfd))==C['identity'](frame.lstat())==proof['frame']['identity'],
             'Held SHM keeper FD/name changed during authentication')

    def free():
        return {fs:os.statvfs(fs).f_bavail*os.statvfs(fs).f_frsize for fs in ('/workspace/alldoc','/dev/shm')}

    def track(path,new=False):
        p=Path(path)
        if str(p) not in directory_before:
            directory_before[str(p)]=0 if new else p.lstat().st_blocks*512

    def directory_costs():
        costs={'/workspace/alldoc':0,'/dev/shm':0}
        for path,old in directory_before.items():
            fs='/dev/shm' if path.startswith('/dev/shm/') else '/workspace/alldoc'
            costs[fs]+=max(0,Path(path).lstat().st_blocks*512-old)
        need(costs['/workspace/alldoc']<=16384 and costs['/dev/shm']<=8192,
             'Actual touched-directory growth exceeds admitted caps')
        return costs

    try:
        C['lock_generation'](lock,b)
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        acquired=True
        C['lock_generation'](lock,b)
        for row in frozen:C['verify'](row)
        available=free()
        C['directory'](phase.parent)
        track(phase.parent);track(phase,new=True)
        phase.mkdir(mode=0o700);phase_owned=True;C['syncdir'](phase.parent)
        memory=memory_scope['memory_plan'](a)
        emit(phase,'MEMORY-PLAN.json',memory)
        before=guards()
        need(memory['fits'] is True,'Shared5b full real memory plan refused')
        need(available['/workspace/alldoc']>=409600,'Pre-mutation Root records/reserve do not fit')
        need(available['/dev/shm']>=a['additionalBytesRequired']['/dev/shm'],'Full fresh SHM bill does not fit')
        if mode=='CUSTODY':
            need(available['/workspace/alldoc']>=a['additionalBytesRequired']['/workspace/alldoc'],
                 'Full custody Root bill does not fit')
            need(not frame.parent.exists(),'Custody frame namespace exists; do not replay')
        else:
            need(not root_keeper.exists(),'Root keeper namespace exists; do not replay')
            need(available['/workspace/alldoc']+67969024>=a['additionalBytesRequired']['/workspace/alldoc'],
                 'Measured conditional post-retirement Root frame/records bill does not fit')
        rawfd=os.open(raw,os.O_RDONLY|os.O_NOFOLLOW)
        need(stat.S_ISREG(os.fstat(rawfd).st_mode),'Selected payload must remain regular')
        raw_cas()
        emit(phase,'START.json',dict(utc=utc(),pid=os.getpid(),source=sp,parentIdea=b['parentIdeaPins'],
            council=cp,admission=ap,mode=mode,countRecords=b['countRecords'],before=before,available=available))
        print(json.dumps(dict(START=C['pin'](phase/'START.json'),pid=os.getpid(),mode=mode)),flush=True)
        if mode=='CUSTODY':
            C['directory'](frame.parent.parent)
            track(frame.parent.parent);track(frame.parent,new=True)
            frame.parent.mkdir(mode=0o700);C['syncdir'](frame.parent.parent)
            digest=hashlib.sha256();total=0
            with os.fdopen(os.open(frame,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as out:
                with gzip.GzipFile(filename='',fileobj=CappedWriter(out,b['frameBytes']),
                                   mode='wb',compresslevel=6,mtime=0) as archive:
                    while True:
                        chunk=os.read(rawfd,65536)
                        if not chunk:break
                        digest.update(chunk);total+=len(chunk);archive.write(chunk)
                out.flush();os.fsync(out.fileno())
            C['syncdir'](frame.parent)
            need(total==67966594 and digest.hexdigest()==b['selected']['recordedExpectedSha256'],
                 'Custody encode original size/SHA differs')
            raw_cas()
            proof=compare_frame(C,frame,b['selected'],rawfd)
            need(proof['frame']['pin']['bytes']==b['frameBytes'],'Actual frame differs from measured count')
            need(proof['frame']['identity']['allocatedBytes']<=b['frameAllocation'],
                 'Actual SHM frame allocation exceeds admitted rounded count')
            directory_costs()
            need(guards()==before,'Source/product/other-toolchain bookends changed')
            result.update(status='LOCAL_GZIP_CUSTODY_VERIFIED_RAW_KEPT',exitCode=0,
                source=sp,custodyProof=proof,rawPresentUnchanged=True,guardsMatch=True,
                frameKeeperType='VOLATILE_SHM_TYPED_KEEPER_ROOT_NOT_PUBLISHED')
        else:
            readers=M['process_visibility'](str(raw))
            need(not readers['observed'],'Selected raw has a visible reader/writer; defer')
            proof=compare_frame(C,frame,b['selected'],rawfd)
            need(proof==custody_result['custodyProof'],'Fresh full custody proof differs')
            keeperfd=os.open(frame,os.O_RDONLY|os.O_NOFOLLOW)
            keeper_cas()
            need(guards()==before,'Pre-unlink critical bookends changed')
            raw_cas();C['lock_generation'](lock,b)
            readers=M['process_visibility'](str(raw))
            need(not readers['observed'],'New selected raw reader/writer')
            memory=memory_scope['memory_plan'](a)
            emit(phase,'MEMORY-BEFORE-UNLINK.json',memory)
            need(memory['fits'] is True,'Fresh full pre-unlink memory plan refused')
            free_before=free()
            need(free_before['/workspace/alldoc']>=409600 and
                 free_before['/workspace/alldoc']+67969024>=a['additionalBytesRequired']['/workspace/alldoc'],
                 'Conditional Root publication bill no longer fits')
            emit(phase,'INTENT.json',dict(utc=utc(),source=sp,council=cp,admission=ap,selected=b['selected'],
                custodyRecords=a['custodyRecords'],custodyProof=proof,visibility=readers,
                keeper='SHM frame must stay through all Root publication/restore proofs',
                rootPending=True,allOtherFilesDirectoriesKeep=True,restoreContract=b['restoreContract']))
            raw_cas();C['lock_generation'](lock,b)
            keeper_cas()
            parent=os.open(raw.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try:
                raw_cas();C['lock_generation'](lock,b);keeper_cas()
                need(C['identity'](os.stat(raw.name,dir_fd=parent,follow_symlinks=False))==b['selected']['identity'],
                     'Last raw parent/name generation differs')
                os.unlink(raw.name,dir_fd=parent)
                result['rawUnlinked']=True  # Record success BEFORE fsync can fail.
                result['actualRootAllocationRetired']=67969024
                os.fsync(parent)
            finally:os.close(parent)
            os.close(rawfd);rawfd=None  # Old blocks can become free only after this FD closes.
            free_after_close=free()
            result.update(freeBeforeUnlink=free_before,freeAfterOldFdClose=free_after_close,
                observedRootFreeDeltaAfterFdClose=free_after_close['/workspace/alldoc']-free_before['/workspace/alldoc'])
            need(not os.path.lexists(raw),'Selected raw name reappeared')
            keeper_cas()
            need(guards()==before,'Other toolchain/source/phase bookends changed after literal unlink')
            need(free_after_close['/workspace/alldoc']>=a['additionalBytesRequired']['/workspace/alldoc'],
                 'Actual post-FD-close full Root publication bill does not fit; keep SHM keeper')
            C['directory'](root_keeper.parent)
            track(root_keeper.parent);track(root_keeper,new=True)
            root_keeper.mkdir(mode=0o700);C['syncdir'](root_keeper.parent)
            rootframe=root_keeper/'payload.gz'
            keeper_cas()
            os.lseek(keeperfd,0,os.SEEK_SET)
            with os.fdopen(os.open(rootframe,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as target:
                copied=0
                while True:
                    chunk=os.read(keeperfd,65536)
                    if not chunk:break
                    need(copied+len(chunk)<=b['frameBytes'],'Root compressed copy exceeds measured frame cap')
                    need(target.write(chunk)==len(chunk),'Short Root frame copy')
                    copied+=len(chunk)
                need(copied==b['frameBytes'] and
                     C['identity'](os.fstat(keeperfd))==proof['frame']['identity'],
                     'Root copy length/source FD generation differs')
                target.flush();os.fsync(target.fileno())
            keeper_cas()
            C['syncdir'](root_keeper)
            rootinfo=frame_pin(C,rootframe)
            need(all(rootinfo['pin'][k]==proof['frame']['pin'][k] for k in ('bytes','sha256')),
                 'Root frame bytes/SHA differ from verified SHM keeper')
            need(rootinfo['identity']['allocatedBytes']<=b['frameAllocation'],
                 'Actual Root frame allocation exceeds admitted rounded count')
            with rootframe.open('rb') as left,frame.open('rb') as right:
                while True:
                    x,y=left.read(65536),right.read(65536);need(x==y,'Whole Root/SHM frame comparison differs')
                    if not x:break
            rootproof=compare_frame(C,rootframe,b['selected'])
            keeper_cas()
            need(guards()==before,'Final critical Source/product/other-toolchain bookends differ')
            manifest=emit(root_keeper,'MANIFEST.json',dict(source=sp,selected=b['selected'],frame=rootinfo,
                originalCustody=a['custodyRecords'],rootIndependentDecode=rootproof,
                fullCompressedRootShmCompare=True,restoreContract=b['restoreContract'],
                shmKeeperStillKept=True,holdsUnchanged=True))
            directory_costs()
            result.update(status='ONE_RAW_RETIRED_ROOT_GZIP_PERSISTED_DATA_VERIFIED',exitCode=0,
                source=sp,rootFramePublished=True,rootFrame=rootinfo,rootProof=rootproof,
                rootManifest=manifest,shmFrameStillKept=True,guardsMatch=True,
                rootFrameAllocated=rootinfo['identity']['allocatedBytes'],
                nominalRetiredMinusRootFrame=67969024-rootinfo['identity']['allocatedBytes'],
                observedFreeAfterPublication=free())
    except BaseException as exc:
        result['exitCode']=1
        result['status']='PARTIAL_RETIREMENT_KEEP_ALL_KEEPERS' if result['rawUnlinked'] else 'REFUSED_OR_FAILED_RAW_KEPT'
        result['errors'].append(repr(exc));result['traceback']=traceback.format_exc()
    finally:
        try:
            if acquired and phase_owned:
                after=guards()
                need(before is not None or result['exitCode']!=0,'Successful closure requires baseline guards')
                if before is not None:
                    need(after==before,'Late frozen Source/protected/unselected closure bookends differ')
                if result['rawUnlinked']:
                    need(not os.path.lexists(raw),'Raw name reappeared before retired-state closure')
                elif rawfd is not None:
                    raw_cas()
                else:
                    need(raw.resolve(strict=True)==raw and
                         C['identity'](raw.lstat())==b['selected']['identity'],
                         'Kept raw generation differs at refusal closure')
                if keeperfd is not None:
                    keeper_cas()
                elif proof is not None:
                    need(frame_pin(C,frame)==proof['frame'],'Custody keeper changed at closure')
                if result['rootFramePublished']:
                    need(frame_pin(C,root_keeper/'payload.gz')==result['rootFrame'],
                         'Published Root keeper changed at closure')
                    C['verify'](result['rootManifest'])
                result['closureBookends']=dict(baselineEstablished=before is not None,
                    frozenProtectedAndUnselectedMatch=before is not None,
                    rawState='ABSENT_AFTER_OWN_UNLINK' if result['rawUnlinked'] else 'KEPT_EXACT',
                    authenticatedHeldKeeperFd=keeperfd is not None)
        except BaseException as exc:
            closing_errors.append(repr(exc))
            result['exitCode']=1
            result['guardsMatch']=False
            result['closureBookends']=dict(verified=False,error=repr(exc),
                                           baselineEstablished=before is not None)
            result['errors'].append('Closure: '+repr(exc))
            result['status']='PARTIAL_RETIREMENT_KEEP_ALL_KEEPERS' if result['rawUnlinked'] else 'REFUSED_OR_FAILED_RAW_KEPT'
        finally:
            for fd in (rawfd,keeperfd):
                if fd is not None:
                    try:os.close(fd)
                    except BaseException as exc:closing_errors.append(repr(exc))
            rawfd=keeperfd=None
            if result['rawUnlinked']:
                try:result['observedFreeAfterAllOldFdCleanup']=free()
                except BaseException as exc:closing_errors.append(repr(exc))
        result.update(utc=utc(),pid=os.getpid(),mode=mode,rawNamePresent=os.path.lexists(raw),
                      shmFramePresent=os.path.lexists(frame),holdsUnchanged=True)
        try:
            if acquired:C['lock_generation'](lock,b)
            if phase_owned:
                result['actualTouchedDirectoryGrowth']=directory_costs()
                result_pin=emit(phase,'RESULT.json',result,closing=True)
        except BaseException as exc:closing_errors.append(repr(exc))
        finally:
            try:
                if acquired:
                    C['lock_generation'](lock,b);fcntl.flock(lock,fcntl.LOCK_UN)
            except BaseException as exc:closing_errors.append(repr(exc))
            finally:
                try:os.close(lock)
                except BaseException as exc:closing_errors.append(repr(exc))
        if phase_owned:
            try:
                release_pin=emit(phase,'LOCK-RELEASED.json',dict(utc=utc(),pid=os.getpid(),released=acquired,
                    result=result_pin,closureErrors=list(closing_errors)),closing=True)
            except BaseException as exc:closing_errors.append(repr(exc))
            terminal=dict(utc=utc(),pid=os.getpid(),result=result_pin,release=release_pin,
                exitCode=1 if result['exitCode'] or closing_errors else 0,
                status='CLOSED1' if result['exitCode'] or closing_errors else 'CLOSED0',
                errors=result['errors'],closureErrors=list(closing_errors),rawUnlinked=result['rawUnlinked'])
            try:emit(phase,'TERMINAL.json',terminal,closing=True)
            except BaseException as exc:closing_errors.append(repr(exc))
        print(json.dumps(dict(result=result_pin,release=release_pin,status=result['status'],
            exitCode=1 if result['exitCode'] or closing_errors else 0,closureErrors=closing_errors,
            rawUnlinked=result['rawUnlinked'])),flush=True)
    return 1 if result['exitCode'] or closing_errors else 0


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('mode',choices=('CUSTODY','RETIRE_PUBLISH'))
    for name in ('source-sha256','council','council-sha256','admission','admission-sha256'):
        parser.add_argument('--'+name,required=True)
    raise SystemExit(main(parser.parse_args()))
