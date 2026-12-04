"""Proposed ONE fixed ten-APK read-only DATA entry. UNEXECUTED; no archive/retirement.
Requires later exact council + actual full Root/SHM/RSS fit. Root0 refuses before mkdir/read.
"""
import ast
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import time

HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent))
from range_codec import generation
from inspect_ranges import index_payloads,measure_target

def pin(path):
    path=Path(path);data=path.read_bytes()
    return dict(path=str(path),bytes=len(data),sha256=hashlib.sha256(data).hexdigest())

def main():
    plan=json.loads((HERE/'PLAN.json').read_bytes())
    source=pin(HERE/'PINS.json')
    for row in json.loads((HERE/'PINS.json').read_bytes())['files']:assert pin(row['path'])==row
    for row in plan['sourceInputs']:assert pin(row['path'])==row
    council=pin(HERE/'council/REVIEW.json');verdict=json.loads(Path(council['path']).read_bytes())
    assert verdict['decision']=='ACCEPT_FIXED_RANGE_DATA_ONCE' and verdict['sourcePins']==source
    phase=Path(plan['dataRoot']);output=Path(plan['dataOutput'])
    assert not phase.exists() and not output.exists(), 'One attempt; no retry or reuse'
    lockpath=Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
    lock=os.open(lockpath,os.O_RDONLY|os.O_NOFOLLOW);held=False;files={};code=1;result=None;error=None
    def auth():
        a,b=os.fstat(lock),lockpath.lstat()
        assert lockpath.resolve(strict=True)==lockpath and stat.S_ISREG(a.st_mode) and stat.S_ISREG(b.st_mode)
        assert (a.st_dev,a.st_ino,a.st_nlink)==(b.st_dev,b.st_ino,b.st_nlink)==(26,952175,1)
    def emit(name,obj):
        path=phase/name;raw=(json.dumps(obj,sort_keys=True,indent=2)+'\n').encode()
        with path.open('xb') as f:f.write(raw);f.flush();os.fsync(f.fileno())
        fd=os.open(phase,os.O_RDONLY|os.O_DIRECTORY)
        try:os.fsync(fd)
        finally:os.close(fd)
        return pin(path)
    try:
        auth();fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);held=True;auth()
        resource=plan['dataResource']
        available={p:os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in resource['filesystems']}
        assert all(available[p]>=n for p,n in resource['filesystems'].items()), 'Full two-FS cost does not fit; no DATA entry'
        module=Path(plan['memoryDefinition']['module']['path']).read_text()
        defs=[n for n in ast.parse(module).body if isinstance(n,ast.FunctionDef) and n.name in ('require','memory_plan')]
        assert [n.name for n in defs]==['require','memory_plan']
        namespace=dict(Path=Path,time=time,os=os)
        exec(compile(ast.Module(body=defs,type_ignores=[]),'<accepted-memory-definitions-only>','exec'),namespace)
        maximum=int(Path('/sys/fs/cgroup/memory.max').read_text())
        memory=namespace['memory_plan'](dict(memoryMaxBytes=maximum,additionalMemoryBytesRequired=resource['grossAdditionalBytes']))
        assert memory['fits'], 'Full DATA memory cost does not fit'
        phase.mkdir(mode=0o700)
        emit('ADMISSION.json',dict(sourcePins=source,council=council,resource=resource,available=available,memory=memory))
        emit('START.json',dict(pid=os.getpid(),argv=sys.argv,wholeApkHashRepeated=False,archive=False))
        identity=json.loads(Path(plan['identityPlan']['path']).read_bytes())
        rows=[]
        for item in identity['inputs']:
            row=dict(item['sourceMetadataIdentity'],path=item['wholePin']['path'],sha256=item['wholePin']['sha256'])
            fd=os.open(row['path'],os.O_RDONLY|os.O_NOFOLLOW|os.O_NOATIME);files[row['path']]=fd
            generation(fd,row);rows.append(row)
        base=identity['base']['path'];base_row=next(r for r in rows if r['path']==base)
        base_index=index_payloads(files[base],base_row)
        results=[]
        for row in rows:
            if row['path']==base:continue
            index=index_payloads(files[row['path']],row)
            results.append(measure_target(files[row['path']],index,files[base],base_index))
        for row in rows:generation(files[row['path']],row)
        raw=(json.dumps(dict(status='READ_ONLY_MEASUREMENT_NOT_ARCHIVE_NOT_RETIREMENT',base=base_row,
            results=results,netAllocatedGain=None,sourcePins=source),sort_keys=True)+'\n').encode()
        assert len(raw)<=plan['maxReportBytes'], 'Bounded report exceeded; KEEP all'
        assert output.parent.resolve(strict=True)==output.parent
        with output.open('xb') as f:f.write(raw);f.flush();os.fsync(f.fileno())
        fd=os.open(output.parent,os.O_RDONLY|os.O_DIRECTORY)
        try:os.fsync(fd)
        finally:os.close(fd)
        assert output.read_bytes()==raw
        result=emit('RESULT.json',dict(status='DATA_READ_CLOSED_NO_ARCHIVE_NO_RETIREMENT',exitCode=0,
            report=pin(output),baseRemains=True,allInputsKeep=True,netAllocatedGain=None,errors=[]))
        code=0
    except BaseException as exc:
        error=type(exc).__name__+': '+str(exc)
        if phase.exists():result=emit('RESULT-FAILURE.json',dict(exitCode=1,error=error,allInputsKeep=True))
        else:print(error,file=sys.stderr)
    finally:
        for fd in files.values():os.close(fd)
        try:
            if held:auth();fcntl.flock(lock,fcntl.LOCK_UN);held=False
        finally:os.close(lock)
        if phase.exists():emit('LOCK-RELEASED.json',dict(released=True,result=result,error=error))
    return code

if __name__=='__main__':raise SystemExit(main())
