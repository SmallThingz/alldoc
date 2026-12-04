"""Fixed 64 old telemetry groups: lossless durable Root archive BEFORE retirement."""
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
import tarfile
import time
import traceback

HERE=Path(__file__).resolve().parent


def need(ok,message):
    if not ok:raise RuntimeError(message)


def pin(path):
    p=Path(path);need(p.resolve(strict=True)==p,'Physical Source/record required')
    with os.fdopen(os.open(p,os.O_RDONLY|os.O_NOFOLLOW),'rb') as f:
        before=os.fstat(f.fileno());need(stat.S_ISREG(before.st_mode),'Regular input required')
        digest=hashlib.file_digest(f,'sha256').hexdigest()
        sig=lambda s:(s.st_dev,s.st_ino,s.st_size,s.st_mode,s.st_nlink,s.st_mtime_ns,s.st_ctime_ns)
        need(sig(before)==sig(os.fstat(f.fileno()))==sig(p.lstat()),'Input changed during pin')
    return dict(path=str(p),bytes=before.st_size,sha256=digest)


def read(row):
    need(pin(row['path'])==row,'Frozen Source pin differs')
    data=Path(row['path']).read_bytes()
    need(len(data)==row['bytes'] and hashlib.sha256(data).hexdigest()==row['sha256']
         and pin(row['path'])==row,'Input changed during parse')
    return json.loads(data)


class CappedWriter:
    def __init__(self,f,cap):self.f,self.cap=f,cap
    def write(self,data):
        need(self.f.tell()+len(data)<=self.cap,'Fixed archive cap exceeded; KEEP all originals/partials')
        n=self.f.write(data);need(n==len(data),'Short archive write');return n
    def flush(self):self.f.flush()


def main(args):
    sp=pin(HERE/'PINS.json');need(sp['sha256']==args.source_sha256,'Exact fixed-family Source required')
    source=read(sp)
    for r in source['files']:need(pin(r['path'])==r,'Source member differs')
    b=read(source['bindings']);m=read(b['manifest']);rows=m['rows']
    need(m['scope']==b['scope'] and m['selectedFiles']==len(rows)==192
         and len(m['selectedGroups'])==64 and m['recordedAllocatedBytes']==524288
         and sum(r['identity']['allocatedBytes'] for r in rows)==524288,'Exact fixed64-family manifest required')
    names=[r['relative'] for r in rows];folder=Path(m['folder'])
    need(len(set(names))==len(names) and all(n not in ('.','..') and '/' not in n for n in names)
         and all(r['path']==str(folder/r['relative']) for r in rows),'Safe unique literal leaves required')
    cp=pin(args.council);need(cp['sha256']==args.council_sha256,'Exact CODE council required')
    council=read(cp)
    need(council['decision']=='ACCEPT' and council['scope']==b['scope']
         and council['findings']==[] and council['sourcePacketPins']==sp,'Exact Source/CODE association differs')
    for r in (b['readonlyHelper'],b['visibilityHelper'],b['memoryModule']):need(pin(r['path'])==r,'Maintained definitions differ')
    C=runpy.run_path(b['readonlyHelper']['path']);V=runpy.run_path(b['visibilityHelper']['path'])
    authority=read(b['memoryAuthority'])
    need(authority['decision']=='ACCEPT' and
         [r for r in authority['code'] if r['path']==b['memoryModule']['path']]==[b['memoryModule']],
         'Accepted shared5b source association differs')
    memory_bytes=Path(b['memoryModule']['path']).read_bytes()
    need(hashlib.sha256(memory_bytes).hexdigest()==b['memoryModule']['sha256'],'Memory definition changed')
    nodes=[n for n in ast.parse(memory_bytes).body if isinstance(n,ast.FunctionDef) and n.name in ('require','memory_plan')]
    need(sorted(n.name for n in nodes)==['memory_plan','require'],'Shared memory functions missing')
    memory_scope=dict(Path=Path,time=time,os=os)
    exec(compile(ast.Module(body=nodes,type_ignores=[]),b['memoryModule']['path'],'exec'),memory_scope)
    ap=pin(args.admission);need(ap['sha256']==args.admission_sha256,'Exact fresh admission required');a=read(ap)
    need(a['decision']=='ACCEPT' and a['scope']==b['scope'] and a['sourcePinsSha256']==sp['sha256']
         and a['phase']==b['phase'] and a['operatorRole'] in ('Dirac','Mainparent')
         and a['consumersReleased'] is True and a['allLiveOutputsCharged'] is True,'Exact one-family admission required')
    issued,expires=(datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt','expiresAt'))
    now=datetime.datetime.now(datetime.timezone.utc)
    need(issued.tzinfo and expires.tzinfo and issued<=now<expires
         and 0<(expires-issued).total_seconds()<=300,'Fresh finite admission required')
    need(set(a['additionalBytesRequired'])=={'/workspace/alldoc','/dev/shm'}
         and all(type(v) is int and v>=0 for v in a['additionalBytesRequired'].values())
         and a['additionalBytesRequired']['/workspace/alldoc']>=155648
         and a['additionalBytesRequired']['/dev/shm']>=327680
         and type(a['rssBudgetBytes']) is int and a['rssBudgetBytes']>=67108864
         and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes']>0
         and type(a['additionalMemoryBytesRequired']) is int
         and a['additionalMemoryBytesRequired']==a['rssBudgetBytes']+sum(a['additionalBytesRequired'].values()),
         'Full typed RSS/both-FS/gross cost required')
    need(a['shmRecordMaxBytes']==262144 and type(a['shmRecordMaxBytes']) is int
         and a['shmClosureReserveBytes']==65536 and type(a['shmClosureReserveBytes']) is int
         and isinstance(a['phaseGuardPins'],list),'Exact record reserve required')
    frozen=source['files']+[sp,cp,ap,b['readonlyHelper'],b['visibilityHelper'],b['memoryModule'],b['memoryAuthority']]
    frozen+=b['guardPins']+a['phaseGuardPins']
    phase=Path(b['phase']);keeper=Path(b['keeper']);archive=keeper/'profiles-and-source.tar.gz'
    need(not os.path.lexists(phase),'Existing fixed phase: collect original, NEVER replay')
    lock=os.open(b['lock'],os.O_RDONLY|os.O_NOFOLLOW)
    acquired=phase_owned=False;keeperfd=parentfd=None
    rawfds={};removed=[];before=None;archive_info=None;written=0;directories={}
    result_pin=release_pin=None;closing=[]
    result=dict(status='REFUSED_OR_FAILED_ORIGINALS_KEPT',exitCode=1,errors=[],removedIndices=removed,
        actualRootAllocationRetired=0,noAutomaticRetry=True)

    def raw_cas(i):
        r=rows[i];p=Path(r['path'])
        need(p.resolve(strict=True)==p and stat.S_ISREG(os.fstat(rawfds[i]).st_mode)
             and C['identity'](os.fstat(rawfds[i]))==C['identity'](p.lstat())==r['identity'],
             'Selected raw FD/name generation differs: '+r['relative'])

    def parent_cas():
        named=C['directory'](folder);held=os.fstat(parentfd)
        need(stat.S_ISDIR(held.st_mode) and
             (held.st_dev,held.st_ino,held.st_uid,held.st_gid)==
             (named['dev'],named['inode'],named['uid'],named['gid']),
             'Physical selected parent FD/name differs')

    def unselected():
        data=[]
        for p in sorted(folder.iterdir()):
            if p.name not in names:data.append(dict(name=p.name,identity=C['identity'](p.lstat())))
        return dict(count=len(data),sha256=hashlib.sha256(json.dumps(data,sort_keys=True,separators=(',',':')).encode()).hexdigest())

    def guards():
        C['lock_generation'](lock,b)
        return dict(frozen=[C['verify'](r) for r in frozen],unselected=unselected(),parent=C['directory'](folder))

    def visible():
        v=V['process_visibility'](str(folder))
        v['selectedObserved']=[r for r in v['observed'] if any(
            r['target']==p or (r['kind']=='map' and p in r['target']) for p in [x['path'] for x in rows])]
        return v

    def archive_pin():
        row=pin(archive);s=archive.lstat()
        need(stat.S_ISREG(s.st_mode) and s.st_uid==s.st_gid==1000 and s.st_nlink==1
             and stat.S_IMODE(s.st_mode)==0o600 and s.st_blocks*512<=98304,'Owned bounded Root archive required')
        return dict(pin=row,identity=C['identity'](s))

    def keeper_cas():
        need(keeperfd is not None and archive_info is not None,'Held qualified Root keeper required')
        need(C['identity'](os.fstat(keeperfd))==C['identity'](archive.lstat())==archive_info['identity']
             and archive_pin()==archive_info,'Held Root archive FD/name/SHA differs')
        need(C['identity'](os.fstat(keeperfd))==C['identity'](archive.lstat())==archive_info['identity'],
             'Archive generation changed during authentication')

    def track(p,new=False):
        p=Path(p)
        if str(p) not in directories:directories[str(p)]=0 if new else p.lstat().st_blocks*512

    def dircost():
        costs={'/workspace/alldoc':0,'/dev/shm':0}
        for p,old in directories.items():
            f='/dev/shm' if p.startswith('/dev/shm/') else '/workspace/alldoc'
            costs[f]+=max(0,Path(p).lstat().st_blocks*512-old)
        need(all(x<=8192 for x in costs.values()),'Directory growth exceeds admitted cap')
        return costs

    def root_records():
        return sum((keeper/n).lstat().st_blocks*512 for n in b['rootRecordNames'] if os.path.lexists(keeper/n))

    def emit(parent,name,value,root=False,closing_record=False):
        nonlocal written
        d=(json.dumps(value,sort_keys=True,indent=2)+'\n').encode();charge=((len(d)+4095)//4096)*4096
        if root:need(name in b['rootRecordNames'] and root_records()+charge<=16384,
                     'Root operator evidence cap exceeded; leave16384 outside-closure pool')
        else:
            need(written+charge<=a['shmRecordMaxBytes']-(0 if closing_record else a['shmClosureReserveBytes']),
                 'SHM record cap exceeded')
            written+=charge
        path=Path(parent)/name
        with os.fdopen(os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as f:
            need(f.write(d)==len(d),'Short record write');f.flush();os.fsync(f.fileno())
        C['syncdir'](path.parent)
        row=pin(path);need(row['bytes']==len(d) and row['sha256']==hashlib.sha256(d).hexdigest(),'Record readback differs')
        return row

    def free():return {p:os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in a['additionalBytesRequired']}

    try:
        C['lock_generation'](lock,b);fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);acquired=True
        C['lock_generation'](lock,b);C['directory'](phase.parent);C['directory'](folder)
        available=free();track(phase.parent);track(phase,True)
        phase.mkdir(mode=0o700);phase_owned=True;C['syncdir'](phase.parent)
        memory=memory_scope['memory_plan'](a);emit(phase,'MEMORY-PLAN.json',memory)
        before=guards();need(memory['fits'] is True,'Full actual shared5b plan refused')
        need(all(available[p]>=v for p,v in a['additionalBytesRequired'].items()),'Full initial two-FS bill does not fit')
        need(not os.path.lexists(keeper),'Existing keeper namespace: preserve/reconcile, no replay')
        visibility=visible();need(not visibility['selectedObserved'],'Actual selected visible reader/writer; defer')
        for i,r in enumerate(rows):
            rawfds[i]=os.open(r['path'],os.O_RDONLY|os.O_NOFOLLOW);raw_cas(i)
        emit(phase,'START.json',dict(pid=os.getpid(),source=sp,council=cp,admission=ap,manifest=b['manifest'],
            selectedFiles=192,selectedGroups=64,visibility=visibility,before=before,available=available))
        print(json.dumps(dict(START=pin(phase/'START.json'),pid=os.getpid())),flush=True)
        # Recovery Source is inside the SAME archive as the unique telemetry.
        metadata=[]
        for r in {r['path']:r for r in frozen}.values():
            if not r['path'].startswith('/dev/shm/'):continue
            need(pin(r['path'])==r,'Recovery Source input differs')
            data=Path(r['path']).read_bytes();need(hashlib.sha256(data).hexdigest()==r['sha256'],'Recovery bytes differ')
            metadata.append(dict(name='recovery/%04d.bin'%len(metadata),data=data,pin=r))
        need(sum(len(r['data']) for r in metadata)<=2097152,'Recovery Source exceeds2MiB bound')
        index=(json.dumps(dict(manifest=b['manifest'],entries=[dict(member=r['name'],pin=r['pin']) for r in metadata],
            existingRootPins=[r for r in frozen if not r['path'].startswith('/dev/shm/')],restoreContract=b['restoreContract']),
            sort_keys=True,separators=(',',':'))+'\n').encode()
        extras=metadata+[dict(name='recovery-index.json',data=index,pin=None)]
        expected=[dict(name='files/'+r['relative'],size=r['identity']['bytes'],mode=r['identity']['mode'],
            uid=r['identity']['uid'],gid=r['identity']['gid'],mtime=r['identity']['mtimeNs']//1000000000,
            sha256=r['sha256'],rawIndex=i) for i,r in enumerate(rows)]
        expected += [dict(name=r['name'],size=len(r['data']),mode=0o600,uid=1000,gid=1000,mtime=0,
            sha256=hashlib.sha256(r['data']).hexdigest(),data=r['data']) for r in extras]
        need(len({r['name'] for r in expected})==len(expected)
             and all(len(r['name'].encode())<=100 for r in expected),'Safe unique USTAR members required')
        C['directory'](keeper.parent);track(keeper.parent);track(keeper,True)
        keeper.mkdir(mode=0o700);C['syncdir'](keeper.parent)
        with os.fdopen(os.open(archive,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as out:
            with gzip.GzipFile(fileobj=CappedWriter(out,98304),filename='',mode='wb',compresslevel=6,mtime=0) as gz:
                with tarfile.open(fileobj=gz,mode='w|',format=tarfile.USTAR_FORMAT) as tar:
                    for e in expected:
                        ti=tarfile.TarInfo(e['name']);ti.size=e['size'];ti.mode=e['mode'];ti.uid=e['uid'];ti.gid=e['gid'];ti.mtime=e['mtime']
                        if 'rawIndex' in e:
                            i=e['rawIndex'];raw_cas(i);os.lseek(rawfds[i],0,os.SEEK_SET)
                            with os.fdopen(os.dup(rawfds[i]),'rb') as f:tar.addfile(ti,f)
                            raw_cas(i)
                        else:tar.addfile(ti,io.BytesIO(e['data']))
            out.flush();os.fsync(out.fileno())
        C['syncdir'](keeper);archive_info=archive_pin()
        keeperfd=os.open(archive,os.O_RDONLY|os.O_NOFOLLOW);keeper_cas()
        os.lseek(keeperfd,0,os.SEEK_SET);verified=0
        with os.fdopen(os.dup(keeperfd),'rb') as packed:
            with gzip.GzipFile(fileobj=packed,mode='rb') as gz:
                with tarfile.open(fileobj=gz,mode='r|') as tar:
                    for member in tar:
                        need(verified<len(expected),'Unexpected archive member');e=expected[verified]
                        need(member.isfile() and member.name==e['name'] and member.size==e['size']
                             and member.mode==e['mode'] and member.uid==e['uid'] and member.gid==e['gid']
                             and member.mtime==e['mtime'],'Archive member names/types/modes/metadata differ')
                        reader=tar.extractfile(member);need(reader is not None,'Missing regular archive payload')
                        digest=hashlib.sha256();total=0
                        if 'rawIndex' in e:os.lseek(rawfds[e['rawIndex']],0,os.SEEK_SET)
                        while True:
                            data=reader.read(65536)
                            if 'rawIndex' in e:other=os.read(rawfds[e['rawIndex']],65536)
                            else:other=e['data'][total:total+65536]
                            need(data==other,'Independent full archive/original byte compare differs')
                            if not data:break
                            total+=len(data);digest.update(data)
                        need(total==e['size'] and digest.hexdigest()==e['sha256'],'Archive whole member SHA/size differs')
                        if 'rawIndex' in e:raw_cas(e['rawIndex'])
                        verified+=1
                while gz.read(65536):pass  # Complete gzip EOF/trailer validation, never extraction.
        need(verified==len(expected),'Archive membership/count differs');keeper_cas()
        need(guards()==before,'Pre-unlink Source/protected/unselected bookends changed')
        visibility=visible();need(not visibility['selectedObserved'],'New actual selected reader/writer; defer')
        memory=memory_scope['memory_plan'](a);emit(phase,'MEMORY-BEFORE-UNLINK.json',memory)
        need(memory['fits'] is True,'Fresh full memory plan refused')
        costs=dircost();remaining_root=(32768-root_records())+(8192-costs['/workspace/alldoc'])+16384
        need(free()['/workspace/alldoc']>=remaining_root,'Actual remaining Root records/dirs/reserve do not fit')
        intent=emit(keeper,'MANIFEST-AND-INTENT.json',dict(source=sp,council=cp,admission=read(ap),manifest=b['manifest'],
            archive=archive_info,expectedMembers=verified,selectedFiles=192,selectedGroups=64,
            everyMemberSHAAndFullByteCompare=True,independentGzipEOF=True,visibility=visibility,
            restoreContract=b['restoreContract'],durableRootBeforeUnlink=True),root=True)
        need(root_records()+8192<=16384,'Root body evidence reserve does not fit before unlink')
        need(guards()==before,'Final frozen Source/protected bookends changed')
        before_unlink=free();parentfd=os.open(folder,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
        for i,r in enumerate(rows):
            parent_cas();raw_cas(i);C['lock_generation'](lock,b);keeper_cas()
            need(C['identity'](os.stat(r['relative'],dir_fd=parentfd,follow_symlinks=False))==r['identity'],
                 'Final raw parent/name generation differs')
            os.unlink(r['relative'],dir_fd=parentfd)
            removed.append(i)  # Successful unlink recorded BEFORE any parent fsync failure.
            result['actualRootAllocationRetired']+=r['identity']['allocatedBytes']
            os.fsync(parentfd)
        for fd in rawfds.values():os.close(fd)
        rawfds={}
        result.update(freeBeforeUnlink=before_unlink,freeAfterOldFdClose=free(),source=sp,archive=archive_info,
            rootIntent=intent,status='FIXED64_PROFILE_GROUPS_RETIRED_DURABLE_ROOT_BYTES_VERIFIED',exitCode=0,
            guardsMatch=True,verifiedArchiveMembers=verified,restoreContract=b['restoreContract'])
    except BaseException as exc:
        result['exitCode']=1;result['status']='PARTIAL_RETIREMENT_ROOT_ARCHIVE_KEEP' if removed else 'REFUSED_OR_FAILED_ORIGINALS_KEPT'
        result['errors'].append(repr(exc));result['traceback']=traceback.format_exc()
    finally:
        try:
            if acquired and phase_owned:
                final=guards();need(before is not None or result['exitCode']!=0,'Success needs baseline guards')
                if before is not None:need(final==before,'Late Source/protected/unselected closure mismatch')
                for i,r in enumerate(rows):
                    if i in removed:need(not os.path.lexists(r['path']),'Retired profile name reappeared')
                    elif i in rawfds:raw_cas(i)
                    else:need(C['identity'](Path(r['path']).lstat())==r['identity'],'Kept original changed at closure')
                if keeperfd is not None:keeper_cas()
                result['closureGuardsMatch']=before is not None
        except BaseException as exc:
            closing.append(repr(exc));result['exitCode']=1;result['guardsMatch']=False
            result['errors'].append('Closure: '+repr(exc))
        finally:
            for fd in list(rawfds.values())+[keeperfd,parentfd]:
                if fd is not None:
                    try:os.close(fd)
                    except BaseException as exc:closing.append(repr(exc))
            try:
                if phase_owned:
                    result.update(pid=os.getpid(),selectedRemoved=len(removed),actualDirectoryGrowth=dircost(),observedFreeAfterAllOldFdClose=free())
                    if removed:
                        emit(keeper,'RETIREMENT-BODY.json',dict(removedIndices=removed,allocatedRetired=result['actualRootAllocationRetired'],
                            archive=archive_info,manifest=b['manifest'],errors=result['errors'],closureErrors=list(closing),terminalPending=True),root=True)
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
            try:release_pin=emit(phase,'LOCK-RELEASED.json',dict(pid=os.getpid(),released=acquired,result=result_pin,closureErrors=list(closing)),closing_record=True)
            except BaseException as exc:closing.append(repr(exc))
            terminal=dict(status='CLOSED1' if result['exitCode'] or closing else 'CLOSED0',exitCode=1 if result['exitCode'] or closing else 0,
                result=result_pin,release=release_pin,errors=result['errors'],closureErrors=list(closing),removedCount=len(removed))
            try:emit(phase,'TERMINAL.json',terminal,closing_record=True)
            except BaseException as exc:closing.append(repr(exc))
        print(json.dumps(dict(result=result_pin,release=release_pin,exitCode=1 if result['exitCode'] or closing else 0,removedCount=len(removed),closureErrors=closing)),flush=True)
    return 1 if result['exitCode'] or closing else 0


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    for name in ('source-sha256','council','council-sha256','admission','admission-sha256'):parser.add_argument('--'+name,required=True)
    raise SystemExit(main(parser.parse_args()))
