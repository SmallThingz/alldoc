"""ONE daemon-1614 log: qualified durable ROOT custody before separate retirement."""
import sys
sys.dont_write_bytecode=True
import argparse
import ast
import datetime
import fcntl
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import stat
import time
import traceback

HERE=Path(__file__).resolve().parent


def need(ok,message):
    if not ok:raise RuntimeError(message)


def pin(path):
    p=Path(path)
    need(p.resolve(strict=True)==p,'Physical input required')
    with os.fdopen(os.open(p,os.O_RDONLY|os.O_NOFOLLOW),'rb') as f:
        s=os.fstat(f.fileno());need(stat.S_ISREG(s.st_mode),'Regular input required')
        digest=hashlib.file_digest(f,'sha256').hexdigest()
        sig=lambda x:(x.st_dev,x.st_ino,x.st_size,x.st_mode,x.st_nlink,x.st_mtime_ns,x.st_ctime_ns)
        need(sig(s)==sig(os.fstat(f.fileno()))==sig(p.lstat()),'Input generation changed')
    return dict(path=str(p),bytes=s.st_size,sha256=digest)


def read(row):
    need(pin(row['path'])==row,'Frozen pin differs')
    d=Path(row['path']).read_bytes()
    need(len(d)==row['bytes'] and hashlib.sha256(d).hexdigest()==row['sha256']
         and pin(row['path'])==row,'Frozen bytes changed during parse')
    return json.loads(d)


class CappedWriter:
    def __init__(self,stream,cap):self.stream,self.cap=stream,cap
    def write(self,d):
        need(self.stream.tell()+len(d)<=self.cap,'Root gzip cap exceeded; KEEP raw/partials')
        n=self.stream.write(d);need(n==len(d),'Short Root gzip write');return n
    def flush(self):self.stream.flush()


def main(args):
    sp=pin(HERE/'PINS.json');need(sp['sha256']==args.source_sha256,'Exact Source required')
    source=read(sp)
    for r in source['files']:need(pin(r['path'])==r,'Source member differs')
    b=read(source['bindings'])
    cp=pin(args.council);need(cp['sha256']==args.council_sha256,'Exact CODE council required')
    council=read(cp)
    need(council['decision']=='ACCEPT' and council['scope']==b['scope']
         and council['findings']==[] and council['sourcePacketPins']==sp,'Exact CODE/contract association differs')
    for r in (b['readonlyHelper'],b['visibilityHelper'],b['memoryModule']):
        need(pin(r['path'])==r,'Maintained definitions differ')
    # Definition loading only. No maintained operator main is invoked.
    C=runpy.run_path(b['readonlyHelper']['path'])
    V=runpy.run_path(b['visibilityHelper']['path'])
    authority=read(b['memoryAuthority'])
    need(authority['decision']=='ACCEPT' and
         [r for r in authority['code'] if r['path']==b['memoryModule']['path']]==[b['memoryModule']],
         'Accepted shared5b source association differs')
    memory_bytes=Path(b['memoryModule']['path']).read_bytes()
    need(hashlib.sha256(memory_bytes).hexdigest()==b['memoryModule']['sha256'],'Memory definition changed')
    nodes=[n for n in ast.parse(memory_bytes).body if isinstance(n,ast.FunctionDef)
           and n.name in ('require','memory_plan')]
    need(sorted(n.name for n in nodes)==['memory_plan','require'],'Memory definitions missing')
    memory_scope=dict(Path=Path,os=os,time=time)
    exec(compile(ast.Module(body=nodes,type_ignores=[]),b['memoryModule']['path'],'exec'),memory_scope)
    count={k:read(r) for k,r in b['countRecords'].items()}
    need(count['result']['status']=='COUNT_ONLY_COMPLETE_LOG_KEPT_NO_CUSTODY'
         and count['result']['exitCode']==count['terminal']['exitCode']==0
         and count['terminal']['status']=='CLOSED0' and not count['terminal']['closureErrors']
         and not count['terminal']['errors'] and not count['result']['errors']
         and count['result']['guardsMatch'] is True and count['result']['closureGuardsMatch'] is True
         and count['result']['rawPresentUnchanged'] is True and not count['result']['rawUnlinked']
         and not count['result']['archiveCreated'] and count['release']['released'] is True
         and not count['release']['closureErrors']
         and count['release']['result']==count['terminal']['result']==b['countRecords']['result']
         and count['terminal']['release']==b['countRecords']['release']
         and count['start']['source']==count['result']['source']==b['countSourcePins']
         and count['start']['council']==b['countCouncil']
         and count['result']['countedGzipBytes']==36980
         and count['result']['countedGzipRoundedBytes']==40960
         and count['result']['wholeRawSha256']==b['selected']['sha256'],
         'Actual distinct count CLOSED0 join differs; NEVER recount')
    ap=pin(args.admission);need(ap['sha256']==args.admission_sha256,'Fresh admission differs')
    a=read(ap);mode=args.mode;phase=Path(b['phases'][mode]);keeper=Path(b['keeper'])
    raw=Path(b['selected']['path']);logframe=keeper/'daemon-1614.out.log.gz';sourceframe=keeper/'source-recovery.json.gz'
    need(a['decision']=='ACCEPT' and a['scope']==b['scope'] and a['mode']==mode
         and a['sourcePinsSha256']==sp['sha256'] and a['phase']==str(phase)
         and a['operatorRole'] in ('Dirac','Mainparent') and a['consumersReleased'] is True
         and a['allLiveOutputsCharged'] is True,'Exact mode/scope/Root operator admission required')
    issued,expires=(datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt','expiresAt'))
    now=datetime.datetime.now(datetime.timezone.utc)
    need(issued.tzinfo and expires.tzinfo and issued<=now<expires
         and 0<(expires-issued).total_seconds()<=300,'Fresh finite admission required')
    need(set(a['additionalBytesRequired'])=={'/workspace/alldoc','/dev/shm'}
         and all(type(v) is int and v>=0 for v in a['additionalBytesRequired'].values())
         and all(a['additionalBytesRequired'][f]>=v for f,v in b['minimumBills'][mode].items())
         and type(a['rssBudgetBytes']) is int and a['rssBudgetBytes']>=67108864
         and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes']>0
         and type(a['additionalMemoryBytesRequired']) is int
         and a['additionalMemoryBytesRequired']==a['rssBudgetBytes']+sum(a['additionalBytesRequired'].values()),
         'Full typed RSS/both-FS gross bill required')
    need(a['shmRecordMaxBytes']==98304 and type(a['shmRecordMaxBytes']) is int
         and a['shmClosureReserveBytes']==24576 and type(a['shmClosureReserveBytes']) is int
         and isinstance(a['phaseGuardPins'],list),'Exact SHM record caps required')
    custody_rows=[];custody_result=None
    if mode=='RETIRE':
        need(set(a['custodyRecords'])=={'start','result','release','terminal'},'Exact custody record set required')
        names=dict(start='START.json',result='RESULT.json',release='LOCK-RELEASED.json',terminal='TERMINAL.json')
        for k,n in names.items():
            need(a['custodyRecords'][k]['path']==str(Path(b['phases']['ROOT_CUSTODY'])/n),
                 'Custody record path differs')
        custody={k:read(r) for k,r in a['custodyRecords'].items()}
        custody_result=custody['result']
        need(custody_result['status']=='DURABLE_ROOT_LOG_AND_SOURCE_CUSTODY_VERIFIED_RAW_KEPT'
             and custody_result['exitCode']==custody['terminal']['exitCode']==0
             and not custody_result['errors'] and not custody['terminal']['errors']
             and not custody['terminal']['closureErrors'] and not custody['release']['closureErrors']
             and custody['terminal']['status']=='CLOSED0' and custody['release']['released'] is True
             and custody['release']['result']==custody['terminal']['result']==a['custodyRecords']['result']
             and custody['terminal']['release']==a['custodyRecords']['release']
             and custody['start']['source']==custody_result['source']==sp
             and custody_result['rawUnlinked'] is False and custody_result['guardsMatch'] is True,
             'Exact actual same-Source durable custody CLOSED0 required')
        custody_rows=list(a['custodyRecords'].values())
    frozen=source['files']+[sp,cp,ap,b['readonlyHelper'],b['visibilityHelper'],b['memoryModule'],b['memoryAuthority']]
    frozen+=b['guardPins']+b['countSourceRows']+list(b['countRecords'].values())+custody_rows+a['phaseGuardPins']
    need(not os.path.lexists(phase),'Existing fixed phase: collect original, NEVER replay')
    lock=os.open(b['lock'],os.O_RDONLY|os.O_NOFOLLOW)
    acquired=phase_owned=False
    rawfd=logfd=sourcefd=None
    before=proof=None
    written=0;result_pin=release_pin=None;closing=[];directories={}
    result=dict(status='REFUSED_OR_FAILED_RAW_KEPT',exitCode=1,errors=[],rawUnlinked=False,
                actualRootAllocationRetired=0,noAutomaticRetry=True)

    def guards():
        C['lock_generation'](lock,b)
        return [C['verify'](r) for r in frozen]

    def raw_cas():
        need(raw.resolve(strict=True)==raw and
             C['identity'](os.fstat(rawfd))==C['identity'](raw.lstat())==b['selected']['identity'],
             'Raw FD/name generation differs')

    def info(path):
        row=pin(path);s=Path(path).lstat()
        need(stat.S_ISREG(s.st_mode) and s.st_uid==s.st_gid==1000 and s.st_nlink==1
             and stat.S_IMODE(s.st_mode)==0o600,'Owned singlelink0600 Root keeper required')
        return dict(pin=row,identity=C['identity'](s))

    def held(fd,path,expected):
        need(Path(path).resolve(strict=True)==Path(path) and
             C['identity'](os.fstat(fd))==C['identity'](Path(path).lstat())==expected['identity'],
             'Held durable keeper FD/name generation differs')
        need(info(path)==expected,'Durable keeper whole SHA differs')
        need(C['identity'](os.fstat(fd))==C['identity'](Path(path).lstat())==expected['identity'],
             'Durable keeper changed during authentication')

    def decode(path,maximum,expected_bytes=None,raw_compare=False):
        original=info(path);digest=hashlib.sha256();total=0;data=bytearray()
        if raw_compare:os.lseek(rawfd,0,os.SEEK_SET)
        with os.fdopen(os.open(path,os.O_RDONLY|os.O_NOFOLLOW),'rb') as packed:
            need(C['identity'](os.fstat(packed.fileno()))==original['identity'],'Decoded keeper FD differs')
            with gzip.GzipFile(fileobj=packed,mode='rb') as z:
                while True:
                    d=z.read(65536)
                    if raw_compare:need(d==os.read(rawfd,65536),'Independent full gzip/raw bytes differ')
                    if not d:break
                    total+=len(d);need(total<=maximum,'Decoded keeper exceeds bound');digest.update(d)
                    if expected_bytes is not None:data.extend(d)
            need(C['identity'](os.fstat(packed.fileno()))==original['identity'],'Keeper FD changed during decode')
        need(info(path)==original,'Keeper changed during independent EOF proof')
        if expected_bytes is not None:need(bytes(data)==expected_bytes,'Full recovered Source bytes differ')
        if raw_compare:
            raw_cas();need(total==1211143 and digest.hexdigest()==b['selected']['sha256'],
                           'Full raw size/SHA differs')
        return dict(frame=original,decodedBytes=total,decodedSha256=digest.hexdigest(),
                    independentEOF=True,fullRawByteCompare=raw_compare,
                    fullSourceByteCompare=expected_bytes is not None)

    def track(path,new=False):
        p=Path(path)
        if str(p) not in directories:directories[str(p)]=0 if new else p.lstat().st_blocks*512

    def dircost():
        costs={'/workspace/alldoc':0,'/dev/shm':0}
        for p,old in directories.items():
            fs='/dev/shm' if p.startswith('/dev/shm/') else '/workspace/alldoc'
            costs[fs]+=max(0,Path(p).lstat().st_blocks*512-old)
        need(all(v<=8192 for v in costs.values()),'Directory growth exceeds exact bill')
        return costs

    def root_records():
        return sum((keeper/n).lstat().st_blocks*512 for n in b['rootRecordNames'] if os.path.lexists(keeper/n))

    def emit(parent,name,value,root=False,closing_record=False):
        nonlocal written
        data=(json.dumps(value,sort_keys=True,indent=2)+'\n').encode()
        charge=((len(data)+4095)//4096)*4096
        if root:
            need(name in b['rootRecordNames'] and root_records()+charge<=32768,
                 'Root record pool leaves16384 for actual outside recovery/closure; KEEP raw on pre-unlink failure')
        else:
            need(written+charge<=a['shmRecordMaxBytes']-(0 if closing_record else a['shmClosureReserveBytes']),
                 'SHM record cap exceeded')
            written+=charge
        path=Path(parent)/name
        with os.fdopen(os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as f:
            need(f.write(data)==len(data),'Short evidence write');f.flush();os.fsync(f.fileno())
        C['syncdir'](path.parent)
        row=pin(path);need(row['bytes']==len(data) and row['sha256']==hashlib.sha256(data).hexdigest(),'Evidence readback differs')
        return row

    def free():
        return {p:os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in a['additionalBytesRequired']}

    try:
        C['lock_generation'](lock,b);fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);acquired=True
        C['lock_generation'](lock,b);C['directory'](phase.parent)
        available=free();track(phase.parent);track(phase,True)
        phase.mkdir(mode=0o700);phase_owned=True;C['syncdir'](phase.parent)
        memory=memory_scope['memory_plan'](a);emit(phase,'MEMORY-PLAN.json',memory)
        before=guards();need(memory['fits'] is True,'Unchanged full shared5b plan refused')
        need(all(available[f]>=v for f,v in a['additionalBytesRequired'].items()),'Full Root-first two-FS bill does not fit')
        visibility=V['process_visibility'](str(raw))
        need(not visibility['observed'] and not Path('/proc/1614').exists(),
             'Selected log has visible reader/writer or original PID is present; preserve raw/defer')
        rawfd=os.open(raw,os.O_RDONLY|os.O_NOFOLLOW)
        need(stat.S_ISREG(os.fstat(rawfd).st_mode),'Selected raw must remain regular')
        raw_cas()
        start=emit(phase,'START.json',dict(pid=os.getpid(),mode=mode,source=sp,council=cp,admission=ap,
            before=before,visibility=visibility,pid1614Present=False,available=available))
        print(json.dumps(dict(START=start,pid=os.getpid(),mode=mode)),flush=True)
        if mode=='ROOT_CUSTODY':
            need(not os.path.lexists(keeper),'Existing Root keeper: reconcile original, no replay')
            C['directory'](keeper.parent);track(keeper.parent);track(keeper,True)
            keeper.mkdir(mode=0o700);C['syncdir'](keeper.parent)
            digest=hashlib.sha256();total=0
            with os.fdopen(os.open(logframe,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as out:
                with gzip.GzipFile(fileobj=CappedWriter(out,36980),filename='',mode='wb',compresslevel=6,mtime=0) as z:
                    while True:
                        d=os.read(rawfd,65536)
                        if not d:break
                        total+=len(d);need(total<=1211143,'Raw grew during custody');digest.update(d);z.write(d)
                out.flush();os.fsync(out.fileno())
            C['syncdir'](keeper);raw_cas()
            need(total==1211143 and digest.hexdigest()==b['selected']['sha256'],'Encode full raw SHA differs')
            logproof=decode(logframe,1211143,raw_compare=True)
            need(logproof['frame']['pin']['bytes']==36980 and logproof['frame']['identity']['allocatedBytes']<=40960,
                 'Actual measured log frame size/allocation differs')
            # One bounded lossless private Source checkpoint, not executable payload.
            snapshot_rows=frozen+[pin(phase/'START.json'),pin(phase/'MEMORY-PLAN.json')]
            entries=[]
            for row in {r['path']:r for r in snapshot_rows}.values():
                need(pin(row['path'])==row,'Source recovery input differs')
                d=Path(row['path']).read_bytes()
                need(len(d)==row['bytes'] and hashlib.sha256(d).hexdigest()==row['sha256'],
                     'Source recovery bytes differ')
                if row['path'].startswith('/dev/shm/'):
                    entries.append(dict(pin=row,utf8=d.decode('utf-8')))
            bundle=(json.dumps(dict(entries=entries,existingRootPins=[r for r in snapshot_rows
                if not r['path'].startswith('/dev/shm/')],restoreContract=b['restoreContract']),
                sort_keys=True,separators=(',',':'))+'\n').encode()
            need(len(bundle)<=2097152,'Bounded source recovery body exceeds2MiB')
            with os.fdopen(os.open(sourceframe,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as out:
                with gzip.GzipFile(fileobj=CappedWriter(out,49152),filename='',mode='wb',compresslevel=6,mtime=0) as z:z.write(bundle)
                out.flush();os.fsync(out.fileno())
            C['syncdir'](keeper)
            sourceproof=decode(sourceframe,2097152,expected_bytes=bundle)
            need(sourceproof['frame']['identity']['allocatedBytes']<=49152,'Source recovery allocation exceeds cap')
            need(guards()==before,'Source/product/evidence changed during custody')
            raw_cas();dircost()
            proof=dict(log=logproof,recovery=sourceproof,raw=b['selected'],rootFileAndParentFsync=True)
            manifest=emit(keeper,'CUSTODY-MANIFEST.json',dict(source=sp,council=cp,admission=ap,
                proof=proof,countRecords=b['countRecords'],restoreContract=b['restoreContract'],
                durableRootBeforeAnyUnlink=True,rawStillKept=True),root=True)
            result.update(status='DURABLE_ROOT_LOG_AND_SOURCE_CUSTODY_VERIFIED_RAW_KEPT',exitCode=0,
                source=sp,custodyProof=proof,rootManifest=manifest,rawPresentUnchanged=True,guardsMatch=True)
        else:
            proof=custody_result['custodyProof'];C['verify'](custody_result['rootManifest'])
            logfd=os.open(logframe,os.O_RDONLY|os.O_NOFOLLOW)
            sourcefd=os.open(sourceframe,os.O_RDONLY|os.O_NOFOLLOW)
            held(logfd,logframe,proof['log']['frame']);held(sourcefd,sourceframe,proof['recovery']['frame'])
            need(decode(logframe,1211143,raw_compare=True)==proof['log'],'Fresh full Root log proof differs')
            recovered=decode(sourceframe,2097152)
            need(all(recovered[k]==proof['recovery'][k] for k in ('frame','decodedBytes','decodedSha256','independentEOF')),
                 'Fresh full source recovery proof differs')
            need(guards()==before,'Pre-unlink frozen Source/protected bookends changed')
            visibility=V['process_visibility'](str(raw))
            need(not visibility['observed'] and not Path('/proc/1614').exists(),'New selected reader/original PID present')
            memory=memory_scope['memory_plan'](a);emit(phase,'MEMORY-BEFORE-UNLINK.json',memory)
            need(memory['fits'] is True,'Fresh full memory plan refused')
            need(all(free()[f]>=v for f,v in a['additionalBytesRequired'].items()),'Full pre-unlink bill no longer fits')
            intent=emit(keeper,'RETIREMENT-INTENT.json',dict(source=sp,council=cp,admission=read(ap),
                custodyRecords={k:dict(pin=r,data=read(r) if k!='start' else None)
                    for k,r in a['custodyRecords'].items()},
                custodyStartAndMemoryAlreadyInDurableSourceRecovery=True,
                rootManifest=custody_result['rootManifest'],proof=proof,visibility=visibility,
                restoreContract=b['restoreContract'],rootDurableBeforeUnlink=True),root=True)
            # Reserve truthful retirement result + actual outside closure BEFORE mutation.
            need(root_records()+8192<=32768,'Root retirement evidence reserve does not fit')
            need(guards()==before,'Final pre-unlink frozen Source/protected bookends changed')
            raw_cas();C['lock_generation'](lock,b)
            held(logfd,logframe,proof['log']['frame']);held(sourcefd,sourceframe,proof['recovery']['frame'])
            before_free=free();parent=os.open(raw.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
            try:
                raw_cas();C['lock_generation'](lock,b)
                held(logfd,logframe,proof['log']['frame']);held(sourcefd,sourceframe,proof['recovery']['frame'])
                need(C['identity'](os.stat(raw.name,dir_fd=parent,follow_symlinks=False))==b['selected']['identity'],
                     'Final raw parent/name generation differs')
                os.unlink(raw.name,dir_fd=parent)
                result['rawUnlinked']=True  # Persist real partial state BEFORE fsync can fail.
                result['actualRootAllocationRetired']=1216512
                os.fsync(parent)
            finally:os.close(parent)
            os.close(rawfd);rawfd=None
            result.update(freeBeforeUnlink=before_free,freeAfterOldRawFdClose=free())
            need(not os.path.lexists(raw),'Raw name reappeared')
            held(logfd,logframe,proof['log']['frame']);held(sourcefd,sourceframe,proof['recovery']['frame'])
            need(guards()==before,'Post-unlink critical bookends changed')
            result.update(status='ONE_DAEMON1614_RAW_RETIRED_DURABLE_ROOT_KEEPERS_VERIFIED',exitCode=0,
                source=sp,custodyProof=proof,rootManifest=custody_result['rootManifest'],rootIntent=intent,
                guardsMatch=True,restoreContract=b['restoreContract'])
    except BaseException as exc:
        result['exitCode']=1;result['status']='PARTIAL_RETIREMENT_ROOT_KEEPERS_KEEP' if result['rawUnlinked'] else 'REFUSED_OR_FAILED_RAW_KEPT'
        result['errors'].append(repr(exc));result['traceback']=traceback.format_exc()
    finally:
        try:
            if acquired and phase_owned:
                final=guards();need(before is not None or result['exitCode']!=0,'Success needs baseline guards')
                if before is not None:need(final==before,'Late frozen Source/protected closure mismatch')
                if result['rawUnlinked']:need(not os.path.lexists(raw),'Raw name reappeared before closure')
                elif rawfd is not None:raw_cas()
                else:need(C['identity'](raw.lstat())==b['selected']['identity'],'Kept raw differs at refusal closure')
                if proof is not None:
                    if logfd is not None:held(logfd,logframe,proof['log']['frame'])
                    else:need(info(logframe)==proof['log']['frame'],'Root log keeper changed at closure')
                    if sourcefd is not None:held(sourcefd,sourceframe,proof['recovery']['frame'])
                    else:need(info(sourceframe)==proof['recovery']['frame'],'Root Source keeper changed at closure')
                if result.get('rootManifest'):C['verify'](result['rootManifest'])
                result['closureGuardsMatch']=before is not None
        except BaseException as exc:
            closing.append(repr(exc));result['exitCode']=1;result['guardsMatch']=False
            result['errors'].append('Closure: '+repr(exc))
            result['status']='PARTIAL_RETIREMENT_ROOT_KEEPERS_KEEP' if result['rawUnlinked'] else 'REFUSED_OR_FAILED_RAW_KEPT'
        finally:
            for fd in (rawfd,logfd,sourcefd):
                if fd is not None:
                    try:os.close(fd)
                    except BaseException as exc:closing.append(repr(exc))
            try:
                if phase_owned:
                    result.update(pid=os.getpid(),mode=mode,actualTouchedDirectoryGrowth=dircost(),rawNamePresent=os.path.lexists(raw))
                    if result['rawUnlinked']:
                        result['observedFreeAfterAllOldFdClose']=free()
                        emit(keeper,'RETIREMENT-BODY.json',dict(result=result,terminalPending=True,
                            note='Body evidence only. Actual SHM terminal/tool closure controls final success.'),root=True)
                    result_pin=emit(phase,'RESULT.json',result,closing_record=True)
            except BaseException as exc:closing.append(repr(exc))
            finally:
                try:
                    if acquired:C['lock_generation'](lock,b);fcntl.flock(lock,fcntl.LOCK_UN)
                except BaseException as exc:closing.append(repr(exc))
                finally:
                    try:os.close(lock)
                    except BaseException as exc:closing.append(repr(exc))
        if phase_owned:
            try:release_pin=emit(phase,'LOCK-RELEASED.json',dict(pid=os.getpid(),released=acquired,
                result=result_pin,closureErrors=list(closing)),closing_record=True)
            except BaseException as exc:closing.append(repr(exc))
            terminal=dict(status='CLOSED1' if result['exitCode'] or closing else 'CLOSED0',
                exitCode=1 if result['exitCode'] or closing else 0,result=result_pin,release=release_pin,
                errors=result['errors'],closureErrors=list(closing),rawUnlinked=result['rawUnlinked'])
            try:emit(phase,'TERMINAL.json',terminal,closing_record=True)
            except BaseException as exc:closing.append(repr(exc))
        print(json.dumps(dict(result=result_pin,release=release_pin,exitCode=1 if result['exitCode'] or closing else 0,
            rawUnlinked=result['rawUnlinked'],closureErrors=closing)),flush=True)
    return 1 if result['exitCode'] or closing else 0


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('mode',choices=('ROOT_CUSTODY','RETIRE'))
    for name in ('source-sha256','council','council-sha256','admission','admission-sha256'):
        parser.add_argument('--'+name,required=True)
    raise SystemExit(main(parser.parse_args()))
