#!/usr/bin/env python3
"""One APP failed-output lifecycle: preserve opaque directory; adopt exact derived policy."""
import argparse
import ast
import ctypes
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import time

HERE=Path(__file__).resolve().parent
B=Path('/dev/shm/alldoc-control8a-build-c64cc5a')
APP=B/'primary-toolbar-r4-current-app-output-20261204-01'
CHECKOUT=B/'app-only-primary-0fe-current-20261204-01'
OLD=APP/'outputs/apk/debug'
KEEP_PARENT=B/'current71-failed-output-keepers-20261204-01'
KEEP=KEEP_PARENT/'app-debug'
R3=Path('/workspace/alldoc/.work/source-proposals/toolbar-r4-current-app-test-staged-packager-20261204/revision-03-20261204')
Q=B/'app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204'
INTAKE=Path('/workspace/alldoc/.work/qualification/current71-package-operator-intake-20261204-01')
SUPPORT=INTAKE/'retire-daemon-raw-after-custody.py'
MODEL=B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/run-package.py'
MODEL_CNL=B/'source-reviews/pdf-r4-app-test-apk-packager-20261204/memory-cache-planning-01/COUNCIL-CODE-ACCEPT.json'
MAPPING=B/'resource-root-recovery-20261204/release-mapping-root-reference-source-20261204/mapping_keeper.py'
POLICY=HERE/'DERIVED-OVERWRITE-POLICY-01.json'
SCOPE='current71-failed-output-lifecycle-procedure'
ROOT_COST=401408
SHM_COST=16384
RSS=268435456

def need(ok,text):
    if not ok:raise RuntimeError(text)

def ident(s):
    return dict(dev=s.st_dev,inode=s.st_ino,bytes=s.st_size,mtimeNs=s.st_mtime_ns,ctimeNs=s.st_ctime_ns,
        uid=s.st_uid,gid=s.st_gid,mode=stat.S_IMODE(s.st_mode),nlink=s.st_nlink)

def pin(p):
    p=Path(p);need(p.resolve(strict=True)==p,'Physical pin required')
    with p.open('rb') as f:
        before=os.fstat(f.fileno());h=hashlib.file_digest(f,'sha256').hexdigest()
        need(stat.S_ISREG(before.st_mode) and ident(before)==ident(os.fstat(f.fileno()))==ident(p.stat()),'Pinned file changed')
    return dict(path=str(p),bytes=before.st_size,sha256=h)

def verify(row):need(pin(row['path'])==row,'Exact pin differs: '+row['path'])

def read(row):
    raw=Path(row['path']).read_bytes();need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'],'Exact JSON buffer differs')
    return json.loads(raw)

def syncdir(p):
    fd=os.open(p,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try:os.fsync(fd)
    finally:os.close(fd)

def emit(p,value,cap):
    raw=(json.dumps(value,indent=2,sort_keys=True)+'\n').encode();need(len(raw)<=cap,'Root record cap exceeded')
    with p.open('xb') as f:f.write(raw);f.flush();os.fsync(f.fileno())
    syncdir(p.parent);return pin(p)

def defs(row,names,env):
    verify(row);nodes=[n for n in ast.parse(Path(row['path']).read_text()).body if isinstance(n,ast.FunctionDef) and n.name in names]
    need({n.name for n in nodes}==set(names),'Maintained definitions missing')
    exec(compile(ast.Module(body=nodes,type_ignores=[]),row['path'],'exec'),env)

def verify_policy(policy):
    need(policy['status']=='PROPOSED_PER_MEMBER_ORDINARY_AGP_REGENERATION_POLICY_NOT_EXECUTED' and
        policy['appOutput']==str(APP) and not policy['unsafeRows'],'Exact derived policy schema differs')
    for g,relative,size,sha,dev,ino,mtime,ctime,mode,nlink in policy['records']:
        root=Path(policy['groups'][g]['root']);p=root/relative
        need(root.is_relative_to(APP) and not Path(relative).is_absolute() and '..' not in Path(relative).parts,'Unsafe derived member')
        if g in (2,3):
            suffix='AndroidTest' if g==3 else ''
            need(Path(relative).parts[0] in {'mergeExtDexDebug'+suffix,'mergeLibDexDebug'+suffix,'mergeProjectDexDebug'+suffix},'Unknown per-member DEX producer')
        row=pin(p);s=p.stat()
        need(row['bytes']==size and row['sha256']==sha and
            (s.st_dev,s.st_ino,s.st_mtime_ns,s.st_ctime_ns,stat.S_IMODE(s.st_mode),s.st_nlink,s.st_uid,s.st_gid)==
            (dev,ino,mtime,ctime,mode,nlink,1000,1000),'Per-member policy changed before adoption')

def main():
    p=argparse.ArgumentParser();p.add_argument('--council',type=Path,required=True);p.add_argument('--council-sha256',required=True)
    p.add_argument('--admission',type=Path,required=True);p.add_argument('--admission-sha256',required=True);a=p.parse_args()
    own=pin(Path(__file__).resolve());cnl=pin(a.council);ad=pin(a.admission)
    need(cnl['sha256']==a.council_sha256 and cnl['bytes']<=16384 and ad['sha256']==a.admission_sha256 and ad['bytes']<=16384,'Council/admission pin or cap differs')
    policy_pin=dict(path=str(POLICY),bytes=655278,sha256='39dda02f812d6e4998f3a967c1b4c418becdeec73fbe15f902f3b4a92ba96eff')
    package_source=dict(path=str(R3/'PINS.json'),bytes=6875,sha256='8d546afded295bd5146ec9bb2c41cc1518c201614e9bbf036293ec6cc018e143')
    auth=read(cnl);need(auth['decision']=='ACCEPT' and auth['scope']==SCOPE and auth['findings']==[] and
        auth['procedure']==own and auth['derivedPolicy']==policy_pin and auth['packageSourcePins']==package_source,'Exact lifecycle procedure authority differs')
    support=dict(path=str(SUPPORT),bytes=13390,sha256='23a3dcc344c570e60457724e36f779e2198841f4152e3efd035707d1c84cd432')
    model=dict(path=str(MODEL),bytes=23105,sha256='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32')
    mapping=dict(path=str(MAPPING),bytes=35862,sha256='fd049575221eb616a886e8de79c5b92251725afad87ba593a9f35cc172f4a61e')
    qualifier=dict(path=str(Q/'run-package.py'),bytes=23614,sha256='8551456ef7ceb2050c5cfc07e9840093beda6ea2f02717c85a519bbf56e5eb43')
    bindings=dict(path=str(Q/'BINDINGS.json'),bytes=35376,sha256='5e0a7bdde7bae9e417a2b78c5ce308f2a15c11cf1042d6e960b3bd1788a87cc0')
    model_cnl=dict(path=str(MODEL_CNL),bytes=6653,sha256='f44c77fcb663bf225674318000bd42bd5964e3b09e3ba9866519ffbeff11f3f5')
    class_data=dict(path=str(CHECKOUT/'.work/qualification/toolbar-r4-current-app-test-compile-20261204-02/CLASSDATA.json'),bytes=4176,sha256='746cb74b1782ce23a4daf54d85818da8105995604b29229ccd80cef00580d003')
    consumer_meta=dict(path='/workspace/alldoc/.work/qualification/r6-needed-capacity-proposal-20261203/current71-native12-source-20261204/CURRENT-CONSUMERS-AND-PRODUCERS.json',bytes=42790,sha256='8c50bb8a84f8b426e41c9733e4528da43b71a27d5b8a2c668d20fae48f509a7a')
    failure_recovery=dict(path=str(INTAKE/'ORIGINAL-FAILURE-RECOVERY.json'),bytes=4497,sha256='9f14e579c273caa564f81aec7104f06d5735c84fc6872b95e4c998a62568504d')
    failed_allocation=dict(path=str(INTAKE/'GENERATED-ALLOCATION-ACTUAL01.json'),bytes=44078,sha256='c99cf900b28b5db72209f7beda079605bf9d4e2a65661e45bc6309a8e37c6760')
    failed_meta=dict(path='/workspace/alldoc/.work/qualification/r6-needed-capacity-proposal-20261203/current71-native12-source-20261204/FAILED-PHASE-RECEIPT-PINS.json',bytes=32720,sha256='70b46489697e83a98d1989ef6d1d3c4d72202f628910710be7727d6520e59d9c')
    frozen=[own,cnl,ad,policy_pin,package_source,support,model,mapping,qualifier,bindings,failed_meta,model_cnl,class_data,consumer_meta,failure_recovery,failed_allocation]
    lock=os.open('/dev/shm/alldoc-prod-combined-debug-build.lock',os.O_RDWR|os.O_NOFOLLOW)
    acquired=False;released=False;phase_owned=False;moved=False;handles=[];phase=HERE/'APP-01';verify_lock=None
    result=dict(status='FAIL',errors=[],moved=False,actualFreedBytes=0);result_pin=release_pin=terminal_pin=None
    try:
        for row in frozen:verify(row)
        declared=read(consumer_meta);by_path={r['path']:r for r in frozen}
        for row in declared['sourcePins']:
            if Path(row['path']).suffix=='.py':
                need(row['path'] not in by_path or by_path[row['path']]==row,'Definition authority conflict')
                by_path[row['path']]=row
        frozen=list(by_path.values())
        for row in frozen:verify(row)
        env=dict(Path=Path,os=os,stat=stat,need=need);defs(support,('verify_lock',),env);verify_lock=env['verify_lock']
        verify_lock(lock);fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);acquired=True;verify_lock(lock)
        for row in frozen:verify(row)
        policy=read(policy_pin);verify_policy(policy);data=read(ad)
        need(data['scope']==SCOPE and data['procedure']==own and data['council']==cnl and data['derivedPolicy']==policy_pin,'Admission association differs')
        for k in ('rootAdditionalBytes','shmAdditionalBytes','rssBudgetBytes','additionalMemoryBytesRequired','memoryMaxBytes'):need(type(data[k]) is int,'Integer resource fields required')
        need(data['rootAdditionalBytes']>=ROOT_COST and data['shmAdditionalBytes']>=SHM_COST and data['rssBudgetBytes']>=RSS and
            data['additionalMemoryBytesRequired']>=sum(data[k] for k in ('rootAdditionalBytes','shmAdditionalBytes','rssBudgetBytes')),'Full lifecycle resource bill required')
        menv=dict(Path=Path,time=time,os=os);defs(model,('require','memory_plan'),menv);memory=menv['memory_plan'](data);need(memory['fits'],'Fresh full memory plan refused')
        for location,k in [(HERE,'rootAdditionalBytes'),(B,'shmAdditionalBytes')]:
            v=os.statvfs(location);need(v.f_bavail*v.f_frsize>=data[k],'Fresh lifecycle filesystem budget refused')
        visibility=dict(Path=Path,os=os);defs(mapping,('process_visibility',),visibility)
        def readers():
            v=visibility['process_visibility'](str(OLD));need(not v['observed'] and not v['activeOwnJvms'],'Selected output reader/owned JVM present');return v
        reader_before=readers();verify(qualifier);q=runpy.run_path(qualifier['path']);bound=read(bindings)
        failed=read(failed_meta);before_row=next(x['pin'] for x in failed['records'] if Path(x['pin']['path']).name=='GUARDS-BEFORE.json');before_guard=read(before_row)
        def check_protected():
            for row in frozen:verify(row)
            for row in failed['records']:verify(row['pin'])
            need(q['qualify'](bound)==before_guard,'Current class/source/native-input bookend differs')
        check_protected()
        need(OLD.resolve(strict=True)==OLD and not KEEP_PARENT.exists(),'Physical source and exclusive keeper parent required')
        srcparent=os.open(OLD.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);srcfd=os.open(OLD,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);handles += [srcparent,srcfd]
        original_dir=ident(os.fstat(srcfd));need(original_dir['dev']==26 and original_dir['uid']==1000,'Owned SHM source directory required')
        members=[]
        for name in sorted(os.listdir(srcfd)):
            need(Path(name).name==name,'Unsafe adjacent member')
            fd=os.open(name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=srcfd);handles.append(fd);s=os.fstat(fd)
            need(stat.S_ISREG(s.st_mode) and s.st_uid==s.st_gid==1000 and s.st_nlink==1,'Unexpected adjacent member; preserve source')
            row=pin(OLD/name);need(ident(s)==ident(os.stat(name,dir_fd=srcfd,follow_symlinks=False)),'Adjacent FD/name changed')
            members.append(dict(name=name,original=row,identity=ident(s),fd=fd))
        need(any(x['name']=='app-debug-unsigned.apk' and x['original']['bytes']==15187968 for x in members),'Recorded opaque failed APK required')
        libc=ctypes.CDLL(None,use_errno=True);rename=libc.renameat2;rename.argtypes=[ctypes.c_int,ctypes.c_char_p,ctypes.c_int,ctypes.c_char_p,ctypes.c_uint];rename.restype=ctypes.c_int
        phase.mkdir(mode=0o700);phase_owned=True;syncdir(HERE)
        KEEP_PARENT.mkdir(mode=0o700);syncdir(B);dstparent=os.open(KEEP_PARENT,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);handles.append(dstparent)
        need(os.fstat(dstparent).st_dev==original_dir['dev'] and stat.S_IMODE(os.fstat(dstparent).st_mode)==0o700,'Same-FS private keeper parent required')
        def last_source():
            verify_lock(lock)
            need(OLD.parent.resolve(strict=True)==OLD.parent and (OLD.parent.stat().st_dev,OLD.parent.stat().st_ino)==(os.fstat(srcparent).st_dev,os.fstat(srcparent).st_ino),'Source parent identity differs')
            need(KEEP_PARENT.resolve(strict=True)==KEEP_PARENT and (KEEP_PARENT.stat().st_dev,KEEP_PARENT.stat().st_ino)==(os.fstat(dstparent).st_dev,os.fstat(dstparent).st_ino),'Keeper parent identity differs')
            need(ident(os.fstat(srcfd))==original_dir==ident(os.stat(OLD.name,dir_fd=srcparent,follow_symlinks=False)),'Opaque source directory CAS differs')
            need(set(os.listdir(srcfd))=={x['name'] for x in members},'Opaque adjacent membership changed')
            for x in members:need(ident(os.fstat(x['fd']))==x['identity']==ident(os.stat(x['name'],dir_fd=srcfd,follow_symlinks=False)),'Opaque member final FD/name CAS differs')
        last_source();check_protected();verify_policy(policy)
        # Existing Root policy/source and all frozen authority buffers remain full and durable.
        retained=[];copy_cost=0;authority=phase/'authorities';authority.mkdir(mode=0o700);syncdir(phase)
        for index,row in enumerate(frozen):
            verify(row)
            if Path(row['path']).stat().st_dev==27:
                fd=os.open(row['path'],os.O_RDONLY|os.O_NOFOLLOW);os.fsync(fd);os.close(fd);syncdir(Path(row['path']).parent);retained.append(row);continue
            raw=Path(row['path']).read_bytes();need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'],'Authority buffer differs')
            copy_cost+=((len(raw)+4095)//4096)*4096;need(copy_cost<=196608,'Authority-copy cap exceeded')
            dst=authority/('%02d-%s'%(index,Path(row['path']).name))
            with dst.open('xb') as f:f.write(raw);f.flush();os.fsync(f.fileno())
            syncdir(authority);rp=pin(dst);need((rp['bytes'],rp['sha256'])==(row['bytes'],row['sha256']),'Retained authority differs');verify(row);retained.append(rp)
        manifest=emit(phase/'MANIFEST-AND-INTENT.json',dict(scope=SCOPE,procedure=own,council=cnl,admission=ad,packageSourcePins=package_source,sourceDirectory=str(OLD),originalDirectoryIdentity=original_dir,keeperDirectory=str(KEEP),members=[{k:v for k,v in x.items() if k!='fd'} for x in members],derivedPolicy=policy_pin,derivedPolicyAdoption='Per-member ordinary AGP overwrite/regeneration policy; no current derived-file mutation or space credit',RootAuthorityPins=retained,originalClassBookend=before_row,readers=reader_before,memoryPlan=memory,restoreContract='Whole original APK and every adjacent member/mode/UID/GID at the original absolute directory before historical readers. CREATE_NEW/absent-only; do not overwrite a later successful APP. Preserve existing/partial targets; no old physical inode/time continuity claim.',preserveOriginal55AndFourPartials=True),32768)
        verify(manifest)
        for row in retained:verify(row)
        readers();last_source()
        rc=rename(srcparent,os.fsencode(OLD.name),dstparent,os.fsencode(KEEP.name),1)
        if rc!=0:raise OSError(ctypes.get_errno(),os.strerror(ctypes.get_errno()))
        moved=True;result['moved']=True
        os.fsync(srcparent);os.fsync(dstparent)
        need(not OLD.exists() and KEEP.resolve(strict=True)==KEEP,'Opaque directory transition differs')
        keeper_pins=[]
        for x in members:
            row=pin(KEEP/x['name']);need((row['bytes'],row['sha256'])==(x['original']['bytes'],x['original']['sha256']) and ident((KEEP/x['name']).stat())==x['identity'],'Kept opaque member changed')
            os.fsync(x['fd']);keeper_pins.append(row)
        syncdir(KEEP);verify_policy(policy);check_protected();verify_lock(lock)
        result.update(status='CLOSED_FAILED_OUTPUT_LIFECYCLE',released=False,stage='APP',classData=class_data,sourcePins=bound['sourcePins'],originalFailureRecovery=failure_recovery,failedAllocation=failed_allocation,opaqueApkAndAdjacentSidecarsPreserved=True,derivedOverwriteLifecycleComplete=True,derivedLifecycleMeaning='Exact policy adopted; no derived file deleted, rewritten, or claimed reclaimed here',protectedInputsUnchanged=True,keeperPins=keeper_pins,manifest=manifest,appOutput=str(APP),checkout=str(CHECKOUT),appCheckpoint=None,actualFreedBytes=0)
    except Exception as e:
        result['errors'].append(type(e).__name__+': '+str(e))
    finally:
        try:
            if acquired and verify_lock is not None:verify_lock(lock)
        except Exception as e:result['status']='FAIL';result['errors'].append('Lock closure: '+str(e))
        try:
            for fd in handles:
                try:os.close(fd)
                except OSError as e:result['status']='FAIL';result['errors'].append('Data FD closure: '+str(e))
        finally:
            try:
                if acquired:fcntl.flock(lock,fcntl.LOCK_UN);released=True
            except OSError as e:result['status']='FAIL';result['errors'].append('Acquired lock release: '+str(e))
            finally:os.close(lock)
        result['released']=released;result['phaseCreatedByInvocation']=phase_owned;result['lockAcquiredByInvocation']=acquired
        try:
            if phase_owned:
                result_pin=emit(phase/'RESULT.json',result,16384)
                release_pin=emit(phase/'LOCK-RELEASED.json',dict(released=released,result=result_pin,errors=result['errors']),4096)
                terminal_pin=emit(phase/'ACTUAL-TERMINAL.json',dict(exitCode=0 if result['status']=='CLOSED_FAILED_OUTPUT_LIFECYCLE' else 1,result=result_pin,release=release_pin,moved=moved,errors=result['errors']),4096)
        except Exception as e:result['status']='FAIL';result['errors'].append('Root closure: '+str(e))
        print(json.dumps(dict(status=result['status'],result=result_pin,release=release_pin,terminal=terminal_pin,moved=moved,released=released,errors=result['errors'])))
    return 0 if result['status']=='CLOSED_FAILED_OUTPUT_LIFECYCLE' and terminal_pin else 1

if __name__=='__main__':raise SystemExit(main())
