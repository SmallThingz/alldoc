"""Fixed closed daemon-1614 log: separately admitted gzip COUNT_ONLY, no keeper."""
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


def pin(path):
    p=Path(path)
    need(p.resolve(strict=True)==p,'Physical Source/record path required')
    with os.fdopen(os.open(p,os.O_RDONLY|os.O_NOFOLLOW),'rb') as f:
        before=os.fstat(f.fileno())
        need(stat.S_ISREG(before.st_mode),'Regular Source/record required')
        sha=hashlib.file_digest(f,'sha256').hexdigest()
        generation=lambda s:(s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,s.st_ctime_ns,s.st_mode,s.st_nlink)
        need(generation(before)==generation(os.fstat(f.fileno()))==generation(p.lstat()),
             'Source/record changed during pin')
    return dict(path=str(p),bytes=before.st_size,sha256=sha)


def read(row):
    need(pin(row['path'])==row,'Frozen Source/record pin differs')
    data=Path(row['path']).read_bytes()
    need(len(data)==row['bytes'] and hashlib.sha256(data).hexdigest()==row['sha256']
         and pin(row['path'])==row,'Source changed while parsing')
    return json.loads(data)


class Counter:
    def __init__(self,cap):
        self.total,self.cap=0,cap

    def write(self,data):
        need(self.total+len(data)<=self.cap,'Count cap exceeded; keep raw/no retry')
        self.total+=len(data)
        return len(data)

    def flush(self):
        pass

    def tell(self):
        return self.total


def main(args):
    source_pin=pin(HERE/'PINS.json')
    need(source_pin['sha256']==args.source_sha256,'Exact bridge Source required')
    source=read(source_pin)
    for row in source['files']:need(pin(row['path'])==row,'Source member differs')
    b=read(source['bindings'])
    council_pin=pin(args.council)
    need(council_pin['sha256']==args.council_sha256,'Exact bridge CODE council required')
    council=read(council_pin)
    need(council['decision']=='ACCEPT' and council['scope']==b['scope']
         and council['findings']==[] and council['sourcePacketPins']==source_pin,
         'Exact bridge CODE/contract acceptance differs')
    for row in (b['readonlyHelper'],b['visibilityHelper'],b['memoryModule']):
        need(pin(row['path'])==row,'Maintained definitions differ')
    # Definitions only; neither helper's main is invoked.
    C=runpy.run_path(b['readonlyHelper']['path'])
    V=runpy.run_path(b['visibilityHelper']['path'])
    authority=read(b['memoryAuthority'])
    need(authority['decision']=='ACCEPT' and
         [r for r in authority['code'] if r['path']==b['memoryModule']['path']]==[b['memoryModule']],
         'Exact accepted shared5b authority differs')
    memory_bytes=Path(b['memoryModule']['path']).read_bytes()
    need(hashlib.sha256(memory_bytes).hexdigest()==b['memoryModule']['sha256'],'Shared5b bytes differ')
    nodes=[n for n in ast.parse(memory_bytes).body if isinstance(n,ast.FunctionDef)
           and n.name in ('require','memory_plan')]
    need(sorted(n.name for n in nodes)==['memory_plan','require'],'Shared5b definitions missing')
    memory_scope=dict(Path=Path,time=time,os=os)
    exec(compile(ast.Module(body=nodes,type_ignores=[]),b['memoryModule']['path'],'exec'),memory_scope)
    admission_pin=pin(args.admission)
    need(admission_pin['sha256']==args.admission_sha256,'Exact fresh admission required')
    a=read(admission_pin)
    need(a['decision']=='ACCEPT' and a['scope']==b['scope'] and a['mode']=='COUNT_ONLY'
         and a['sourcePinsSha256']==source_pin['sha256'] and a['phase']==b['phase']
         and a['operatorRole'] in ('Dirac','Mainparent') and a['consumersReleased'] is True
         and a['allLiveOutputsCharged'] is True,'Exact finite count admission required')
    issued,expires=(datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt','expiresAt'))
    now=datetime.datetime.now(datetime.timezone.utc)
    need(issued.tzinfo and expires.tzinfo and issued<=now<expires
         and 0<(expires-issued).total_seconds()<=300,'Fresh finite count admission required')
    need(set(a['additionalBytesRequired'])=={'/workspace/alldoc','/dev/shm'}
         and all(type(v) is int and v>=0 for v in a['additionalBytesRequired'].values())
         and a['additionalBytesRequired']['/workspace/alldoc']==0
         and a['additionalBytesRequired']['/dev/shm']>=90112
         and type(a['rssBudgetBytes']) is int and a['rssBudgetBytes']>=67108864
         and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes']>0
         and type(a['additionalMemoryBytesRequired']) is int
         and a['additionalMemoryBytesRequired']==a['rssBudgetBytes']+sum(a['additionalBytesRequired'].values()),
         'Full typed Root0/SHM/RSS gross bill required')
    need(type(a['recordMaxBytes']) is int and a['recordMaxBytes']==65536
         and type(a['closureReserveBytes']) is int and a['closureReserveBytes']==24576
         and isinstance(a['phaseGuardPins'],list),'Exact record/closure cap required')
    need(a['sourceKeeperType']=='PROJECT_SHM_SOURCE_RAW_ALWAYS_KEPT'
         and a['durableRootCustodyRequiredBeforeAnyFutureRawRetirement'] is True,
         'Count-only volatile Source boundary differs')
    frozen=source['files']+[source_pin,council_pin,admission_pin,b['readonlyHelper'],
        b['visibilityHelper'],b['memoryModule'],b['memoryAuthority']]+b['guardPins']+a['phaseGuardPins']
    phase=Path(b['phase']);raw=Path(b['selected']['path'])
    need(not os.path.lexists(phase),'Existing phase: collect original only, never replay')
    lock=os.open(b['lock'],os.O_RDONLY|os.O_NOFOLLOW)
    acquired=phase_owned=False
    rawfd=None;before=None;written=0
    result_pin=release_pin=None
    closing=[]
    result=dict(status='REFUSED_OR_FAILED_RAW_KEPT',exitCode=1,errors=[],
        archiveCreated=False,rawUnlinked=False,actualFreedBytes=0,noAutomaticRetry=True)
    parent_before=phase.parent.lstat().st_blocks*512

    def guards():
        C['lock_generation'](lock,b)
        return [C['verify'](r) for r in frozen]

    def raw_cas():
        need(raw.resolve(strict=True)==raw and
             C['identity'](os.fstat(rawfd))==C['identity'](raw.lstat())==b['selected']['identity'],
             'Selected raw FD/name generation differs')

    def emit(name,value,closing_record=False):
        nonlocal written
        data=(json.dumps(value,sort_keys=True,indent=2)+'\n').encode()
        cost=((len(data)+4095)//4096)*4096
        need(written+cost<=a['recordMaxBytes']-(0 if closing_record else a['closureReserveBytes']),
             'Count SHM record cap exceeded')
        written+=cost
        p=phase/name
        with os.fdopen(os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600),'wb') as f:
            need(f.write(data)==len(data),'Short count record write')
            f.flush();os.fsync(f.fileno())
        C['syncdir'](phase)
        row=pin(p)
        need(row['bytes']==len(data) and row['sha256']==hashlib.sha256(data).hexdigest(),'Count record readback differs')
        return row

    try:
        C['lock_generation'](lock,b)
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);acquired=True
        C['lock_generation'](lock,b)
        C['directory'](phase.parent)
        available={p:os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in a['additionalBytesRequired']}
        phase.mkdir(mode=0o700);phase_owned=True;C['syncdir'](phase.parent)
        witness=memory_scope['memory_plan'](a)
        emit('MEMORY-PLAN.json',witness)
        before=guards()
        need(witness['fits'] is True,'Unchanged full shared5b plan refused')
        need(all(available[p]>=v for p,v in a['additionalBytesRequired'].items()),'Full count two-FS bill does not fit')
        visibility=V['process_visibility'](str(raw))
        need(not visibility['observed'],'Selected log has a visible reader/writer; defer')
        rawfd=os.open(raw,os.O_RDONLY|os.O_NOFOLLOW)
        need(stat.S_ISREG(os.fstat(rawfd).st_mode),'Regular selected raw log required')
        raw_cas()
        emit('START.json',dict(pid=os.getpid(),source=source_pin,council=council_pin,admission=admission_pin,
            raw=b['selected'],visibility=visibility,pid1614Present=Path('/proc/1614').exists(),
            processNumberAloneIsNotOwnership=True,before=before,available=available))
        print(json.dumps(dict(START=pin(phase/'START.json'),pid=os.getpid())),flush=True)
        digest=hashlib.sha256();total=0;sink=Counter(b['maxEncodedBytes'])
        with gzip.GzipFile(fileobj=sink,filename='',mode='wb',compresslevel=6,mtime=0) as packed:
            while True:
                chunk=os.read(rawfd,65536)
                if not chunk:break
                total+=len(chunk)
                need(total<=1211143,'Raw length grew during count')
                digest.update(chunk);packed.write(chunk)
        raw_cas();need(total==1211143,'Exact raw count length differs')
        need(guards()==before,'Count frozen Source/authority bookends differ')
        result.update(status='COUNT_ONLY_COMPLETE_LOG_KEPT_NO_CUSTODY',exitCode=0,
            source=source_pin,rawBytes=total,wholeRawSha256=digest.hexdigest(),
            countedGzipBytes=sink.total,countedGzipRoundedBytes=((sink.total+4095)//4096)*4096,
            rawPresentUnchanged=True,guardsMatch=True,method=b['gzipMethod'])
    except BaseException as exc:
        result['exitCode']=1;result['errors'].append(repr(exc));result['traceback']=traceback.format_exc()
    finally:
        try:
            if acquired and phase_owned:
                final=guards()
                need(before is not None or result['exitCode']!=0,'Success requires baseline guards')
                if before is not None:need(final==before,'Late count frozen Source/authority bookends differ')
                if rawfd is not None:raw_cas()
                else:need(C['identity'](raw.lstat())==b['selected']['identity'],'Kept raw changed at refusal closure')
                result['closureGuardsMatch']=before is not None
        except BaseException as exc:
            closing.append(repr(exc));result['exitCode']=1;result['guardsMatch']=False
            result['status']='REFUSED_OR_FAILED_RAW_KEPT'
            result['errors'].append('Closure: '+repr(exc))
        finally:
            if rawfd is not None:
                try:os.close(rawfd)
                except BaseException as exc:closing.append(repr(exc))
            try:
                if phase_owned:
                    directory_growth=max(0,phase.parent.lstat().st_blocks*512-parent_before)+phase.lstat().st_blocks*512
                    need(directory_growth<=8192,'Actual count directory growth exceeds bill')
                    result.update(pid=os.getpid(),recordAllocatedCharged=written,
                        directoryGrowth=directory_growth,rawNamePresent=os.path.lexists(raw))
                    result_pin=emit('RESULT.json',result,True)
            except BaseException as exc:closing.append(repr(exc))
            finally:
                try:
                    if acquired:
                        C['lock_generation'](lock,b);fcntl.flock(lock,fcntl.LOCK_UN)
                except BaseException as exc:closing.append(repr(exc))
                finally:
                    try:os.close(lock)
                    except BaseException as exc:closing.append(repr(exc))
        if phase_owned:
            try:release_pin=emit('LOCK-RELEASED.json',dict(pid=os.getpid(),released=acquired,
                result=result_pin,closureErrors=list(closing)),True)
            except BaseException as exc:closing.append(repr(exc))
            terminal=dict(status='CLOSED1' if result['exitCode'] or closing else 'CLOSED0',
                exitCode=1 if result['exitCode'] or closing else 0,result=result_pin,release=release_pin,
                errors=result['errors'],closureErrors=list(closing),rawUnlinked=False)
            try:emit('TERMINAL.json',terminal,True)
            except BaseException as exc:closing.append(repr(exc))
        print(json.dumps(dict(result=result_pin,release=release_pin,exitCode=1 if result['exitCode'] or closing else 0,
            closureErrors=closing,archiveCreated=False,rawUnlinked=False)),flush=True)
    return 1 if result['exitCode'] or closing else 0


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    for name in ('source-sha256','council','council-sha256','admission','admission-sha256'):
        parser.add_argument('--'+name,required=True)
    raise SystemExit(main(parser.parse_args()))
