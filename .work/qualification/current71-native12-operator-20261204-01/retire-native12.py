#!/usr/bin/env python3
"""Fixed current71 twelve-leaf data retirement; no compiler, codec, or build."""
import argparse
import ast
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import time

HERE = Path(__file__).resolve().parent
SOURCE = Path('/workspace/alldoc/.work/qualification/r6-needed-capacity-proposal-20261203/current71-native12-source-20261204')
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
Q = B/'app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204'
APP = B/'primary-toolbar-r4-current-app-output-20261204-01'
UI = B/'primary-0fe-current-ui-output-20261204-01'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SUPPORT = Path('/workspace/alldoc/.work/qualification/current71-package-operator-intake-20261204-01/retire-daemon-raw-after-custody.py')
MODEL = B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/run-package.py'
MODEL_CNL = B/'source-reviews/pdf-r4-app-test-apk-packager-20261204/memory-cache-planning-01/COUNCIL-CODE-ACCEPT.json'
MAPPING = B/'resource-root-recovery-20261204/release-mapping-root-reference-source-20261204/mapping_keeper.py'
SCOPE = 'current71-failed-app-native12-exact-leaf-retirement'
ROOT_BILL = 671744
RSS = 268435456
NAMES = {'liballdoc.so','liballpdf.so','liballrender.so','liballrun.so'}
ROOTS = [APP/'intermediates/merged_jni_libs/debug/mergeDebugJniLibFolders/out/arm64-v8a',
         APP/'intermediates/merged_native_libs/debug/mergeDebugNativeLibs/out/lib/arm64-v8a',
         APP/'intermediates/stripped_native_libs/debug/stripDebugDebugSymbols/out/lib/arm64-v8a']

def need(ok, message):
    if not ok:
        raise RuntimeError(message)

def identity(s):
    return dict(dev=s.st_dev,inode=s.st_ino,bytes=s.st_size,mtimeNs=s.st_mtime_ns,
        ctimeNs=s.st_ctime_ns,uid=s.st_uid,gid=s.st_gid,mode=stat.S_IMODE(s.st_mode),
        nlink=s.st_nlink,allocatedBytes=s.st_blocks*512)

def pin(path):
    path = Path(path)
    need(path.resolve(strict=True) == path,'Physical file required: '+str(path))
    with path.open('rb') as f:
        before = os.fstat(f.fileno())
        digest = hashlib.file_digest(f,'sha256').hexdigest()
        need(stat.S_ISREG(before.st_mode) and identity(before) == identity(os.fstat(f.fileno())) == identity(path.stat()),'Pinned file changed')
    return dict(path=str(path),bytes=before.st_size,sha256=digest)

def verify(row):
    need(pin(row['path']) == row,'Exact source/receipt differs: '+row['path'])

def read(row):
    raw = Path(row['path']).read_bytes()
    need(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'],'Exact JSON buffer differs')
    return json.loads(raw)

def syncdir(path):
    fd = os.open(path,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)

def emit(path,value,cap):
    raw = (json.dumps(value,indent=2,sort_keys=True)+'\n').encode()
    need(len(raw) <= cap,'Bounded Root record exceeded')
    with path.open('xb') as f:
        f.write(raw);f.flush();os.fsync(f.fileno())
    syncdir(path.parent)
    return pin(path)

def definitions(row,names,scope):
    verify(row)
    nodes = [n for n in ast.parse(Path(row['path']).read_text()).body if isinstance(n,ast.FunctionDef) and n.name in names]
    need({n.name for n in nodes} == set(names),'Named maintained definitions missing')
    exec(compile(ast.Module(body=nodes,type_ignores=[]),row['path'],'exec'),scope)

def preservation_tree(root,excluded):
    rows = {}
    for p in sorted(root.rglob('*')):
        need(not p.is_symlink(),'Preservation-tree alias refused')
        if p.is_file() and str(p) not in excluded:
            row = pin(p);s = p.stat()
            rows[p.relative_to(root).as_posix()] = dict(bytes=row['bytes'],sha256=row['sha256'],identity=identity(s))
    raw = json.dumps(rows,sort_keys=True,separators=(',',':')).encode()
    return dict(path=str(root),files=len(rows),canonicalSha256=hashlib.sha256(raw).hexdigest(),selected12Excluded=bool(excluded))

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--council',type=Path,required=True)
    parser.add_argument('--council-sha256',required=True)
    parser.add_argument('--admission',type=Path,required=True)
    parser.add_argument('--admission-sha256',required=True)
    a = parser.parse_args()
    own = pin(Path(__file__).resolve());council = pin(a.council);admission = pin(a.admission)
    need(council['sha256'] == a.council_sha256 and council['bytes'] <= 16384,'Council exact pin/cap differs')
    need(admission['sha256'] == a.admission_sha256 and admission['bytes'] <= 16384,'Admission exact pin/cap differs')
    source_pin = dict(path=str(SOURCE/'PINS.json'),bytes=2715,sha256='c664583876f47ed8533e4cc38c329aa1ab0e9fe8362538e8a97b29bffefc8f59')
    metadata_cnl = dict(path=str(SOURCE/'review-newton/COUNCIL-METADATA-ACCEPT.json'),bytes=5439,sha256='15039114886fe22da8f06ab4f51629216d8182aac4a46cb94ccd9791d3b8a381')
    auth = read(council)
    need(auth['decision'] == 'ACCEPT' and auth['scope'] == SCOPE and auth['findings'] == [] and
        auth['procedure'] == own and auth['sourcePacketPins'] == source_pin and auth['metadataCouncil'] == metadata_cnl,
        'Exact native12 procedure/source authority differs')
    verify(source_pin);manifest = read(source_pin)
    source_rows = manifest['files']
    need(len(source_rows) == 8 and all(Path(r['path']).parent == SOURCE for r in source_rows),'Fixed eight-file source membership differs')
    support = dict(path=str(SUPPORT),bytes=13390,sha256='23a3dcc344c570e60457724e36f779e2198841f4152e3efd035707d1c84cd432')
    model = dict(path=str(MODEL),bytes=23105,sha256='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32')
    mapping = dict(path=str(MAPPING),bytes=35862,sha256='fd049575221eb616a886e8de79c5b92251725afad87ba593a9f35cc172f4a61e')
    qualifier_pin = dict(path=str(Q/'run-package.py'),bytes=23614,sha256='8551456ef7ceb2050c5cfc07e9840093beda6ea2f02717c85a519bbf56e5eb43')
    model_council = dict(path=str(MODEL_CNL),bytes=6653,sha256='f44c77fcb663bf225674318000bd42bd5964e3b09e3ba9866519ffbeff11f3f5')
    frozen = [own,council,admission,source_pin,metadata_cnl,support,model,mapping,qualifier_pin,model_council]+source_rows
    lock = os.open(LOCK,os.O_RDWR|os.O_NOFOLLOW)
    phase = HERE/'retire-01';handles=[];parents={};removed=[];result=dict(status='FAIL',removed=removed,errors=[])
    verify_lock = None;result_pin=release_pin=terminal_pin=None
    phase_owned=False;lock_acquired=False;lock_released=False
    try:
        for row in frozen:
            verify(row)
        env = dict(Path=Path,os=os,stat=stat,need=need)
        definitions(support,('verify_lock',),env);verify_lock=env['verify_lock']
        verify_lock(lock);fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB);lock_acquired=True;verify_lock(lock)
        for row in frozen:
            verify(row)
        by_name={Path(r['path']).name:r for r in source_rows}
        proof=read(by_name['EXACT-NATIVE12-PROOF.json']);consumers=read(by_name['CURRENT-CONSUMERS-AND-PRODUCERS.json'])
        failed=read(by_name['FAILED-PHASE-RECEIPT-PINS.json']);restore=read(by_name['RESTORE-OR-ORDINARY-REGENERATION-CONTRACT.json'])
        # Authenticate all dynamic definition modules before the maintained qualifier loads them.
        frozen_by_path={r['path']:r for r in frozen}
        for row in consumers['sourcePins']:
            if Path(row['path']).suffix=='.py':
                need(row['path'] not in frozen_by_path or frozen_by_path[row['path']]==row,'Definition authority conflict')
                frozen_by_path[row['path']]=row
        frozen=list(frozen_by_path.values())
        for row in frozen:verify(row)
        candidates=proof['candidates'];anchors=proof['anchors'];excluded={r['path'] for r in candidates}
        need(len(candidates)==12 and len(excluded)==12 and len(anchors)==4 and len(proof['directoriesKeep'])==20 and
            excluded=={str(r/n) for r in ROOTS for n in NAMES} and {Path(r['pin']['path']).name for r in anchors}==NAMES,
            'Exact twelve-target/four-keeper/twenty-directory scope differs')
        need(sum(r['identity']['allocatedBytes'] for r in candidates)==132440064,'Exact allocation reference differs')
        anchor_by_path={r['pin']['path']:r for r in anchors}
        need(len({(r['identity']['dev'],r['identity']['inode']) for r in candidates})==12 and all(r['identity']['nlink']==1 for r in candidates),'Selected outputs alias')
        data=read(admission)
        need(data['scope']==SCOPE and data['procedure']==own and data['council']==council and data['sourcePacketPins']==source_pin,'Exact admission associations differ')
        for key in ('rootAdditionalBytes','shmAdditionalBytes','rssBudgetBytes','additionalMemoryBytesRequired','memoryMaxBytes'):
            need(type(data[key]) is int,'Actual integer resource field required')
        need(data['rootAdditionalBytes']>=ROOT_BILL and data['shmAdditionalBytes']==0 and data['rssBudgetBytes']>=RSS and
            data['additionalMemoryBytesRequired']>=data['rootAdditionalBytes']+data['shmAdditionalBytes']+data['rssBudgetBytes'],'Full Root/SHM/RSS/reserve bill required')
        mem_env=dict(Path=Path,time=time,os=os);definitions(model,('require','memory_plan'),mem_env)
        memory=mem_env['memory_plan'](data);need(memory['fits'],'Fresh full memory planning refused')
        fs=os.statvfs(HERE);need(fs.f_bavail*fs.f_frsize>=data['rootAdditionalBytes'],'Fresh full Root bill refused')
        visibility=dict(Path=Path,os=os);definitions(mapping,('process_visibility',),visibility)
        def readers():
            rows=[visibility['process_visibility'](str(r)) for r in ROOTS]
            need(all(not r['observed'] and not r['activeOwnJvms'] for r in rows),'Selected readers/owned JVM present')
            return rows
        initial_readers=readers()
        def verify_directories():
            for r in proof['directoriesKeep']:
                p=Path(r['path']);s=p.stat();expected=r['identity']
                need(p.resolve(strict=True)==p and stat.S_ISDIR(s.st_mode) and all(identity(s)[k]==expected[k] for k in ('dev','inode','uid','gid','mode')),'Retained directory identity differs')
        verify_directories()
        for root in ROOTS:
            need({p.name for p in root.iterdir()}==NAMES,'Literal selected parent membership differs')
            fd=os.open(root,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);parents[str(root)]=fd
        for row in anchors:
            fd=os.open(row['pin']['path'],os.O_RDONLY|os.O_NOFOLLOW);handles.append(fd)
            need(stat.S_ISREG(os.fstat(fd).st_mode) and identity(os.fstat(fd))==row['identity']==identity(os.stat(row['pin']['path'],follow_symlinks=False)),'Kept anchor identity differs')
            verify(row['pin']);row['_fd']=fd
        for row in proof['stageInputPins']:
            verify(row)
        for row in candidates:
            p=Path(row['path']);parent=parents[str(p.parent)];fd=os.open(p.name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=parent);handles.append(fd);row['_fd']=fd
            need(stat.S_ISREG(os.fstat(fd).st_mode) and identity(os.fstat(fd))==row['identity']==identity(os.stat(p.name,dir_fd=parent,follow_symlinks=False)),'Selected generation differs')
            keeper=anchor_by_path[row['anchor']['path']]
            need(row['anchor']==keeper['pin'] and p.name==Path(keeper['pin']['path']).name,'Selected keeper association differs')
            os.lseek(fd,0,os.SEEK_SET);os.lseek(keeper['_fd'],0,os.SEEK_SET);h=hashlib.sha256();size=0
            with os.fdopen(os.dup(fd),'rb') as raw,os.fdopen(os.dup(keeper['_fd']),'rb') as saved:
                while True:
                    x,y=raw.read(65536),saved.read(65536);need(x==y,'Whole selected/kept byte comparison differs')
                    if not x:break
                    h.update(x);size+=len(x)
            need(size==row['identity']['bytes'] and h.hexdigest()==row['sha256']==keeper['pin']['sha256'],'Whole selected EOF/size/SHA differs')
        bindings=read(proof['currentBindings']);verify(proof['currentCouncil'])
        verify(qualifier_pin);qualifier=runpy.run_path(qualifier_pin['path'])
        before_original=next(r['pin'] for r in failed['records'] if Path(r['pin']['path']).name=='GUARDS-BEFORE.json')
        original_guard=read(before_original)
        def guarded_view():
            for row in frozen+consumers['sourcePins']+proof['stageInputPins']:
                verify(row)
            for row in failed['records']:
                verify(row['pin'])
            view=qualifier['qualify'](bindings)
            need(view==original_guard,'Current matching class/source/native-input preservation differs')
            return dict(qualifiedOriginalBeforePin=before_original,qualifierComparison=True,
                appExceptSelected12=preservation_tree(APP,excluded),uiComplete=preservation_tree(UI,set()),
                selectedCount=view['selectedCount'],sourceDeclarations=view['sourceDeclarations'])
        before=guarded_view()
        def check_remaining():
            verify_lock(lock)
            verify_directories()
            for row in frozen+consumers['sourcePins']+proof['stageInputPins']:
                verify(row)
            for row in failed['records']:verify(row['pin'])
            for row in anchors:
                need(identity(os.fstat(row['_fd']))==row['identity']==identity(os.stat(row['pin']['path'],follow_symlinks=False)),'Kept anchor CAS differs')
            for row in candidates:
                if row['path'] not in {r['path'] for r in removed}:
                    p=Path(row['path']);need(identity(os.fstat(row['_fd']))==row['identity']==identity(os.stat(p.name,dir_fd=parents[str(p.parent)],follow_symlinks=False)),'Remaining selected FD/name CAS differs')
        check_remaining();readers()
        phase.mkdir(mode=0o700);phase_owned=True;syncdir(HERE);authority=phase/'authorities';authority.mkdir(mode=0o700);syncdir(phase)
        retained=[];copy_cost=0
        # Root source/proofs already exist durably. Only volatile definition/code authorities are copied.
        for i,row in enumerate(frozen):
            verify(row)
            if Path(row['path']).stat().st_dev==27:
                f=os.open(row['path'],os.O_RDONLY|os.O_NOFOLLOW);os.fsync(f);os.close(f);syncdir(Path(row['path']).parent)
                retained.append(dict(original=row,retained=row,existingRootReused=True));continue
            payload=Path(row['path']).read_bytes();need(len(payload)==row['bytes'] and hashlib.sha256(payload).hexdigest()==row['sha256'],'Frozen authority buffer differs')
            copy_cost+=((len(payload)+4095)//4096)*4096;need(copy_cost<=393216,'Compact authority-copy subcap exceeded')
            target=authority/('%02d-%s'%(i,Path(row['path']).name))
            with target.open('xb') as f:f.write(payload);f.flush();os.fsync(f.fileno())
            syncdir(authority);saved=pin(target);need((saved['bytes'],saved['sha256'])==(row['bytes'],row['sha256']),'Root authority copy differs');verify(row)
            retained.append(dict(original=row,retained=saved,existingRootReused=False))
        check_remaining()
        intent=emit(phase/'MANIFEST-AND-INTENT.json',dict(scope=SCOPE,procedure=own,council=council,admission=admission,
            sourcePacketPins=source_pin,metadataCouncil=metadata_cnl,proof=by_name['EXACT-NATIVE12-PROOF.json'],
            targets=[{k:v for k,v in r.items() if k!='_fd'} for r in candidates],keepers=[{k:v for k,v in r.items() if k!='_fd'} for r in anchors],
            twentyDirectoriesKeep=proof['directoriesKeep'],retainedAuthorities=retained,compactPreservationBefore=before,
            readonlyVisibility=initial_readers,memoryPlan=memory,recoveryContract=by_name['RESTORE-OR-ORDINARY-REGENERATION-CONTRACT.json'],
            noRootELFClaim=True,ordinaryFutureStageBMinimumRegrowth=88293376,packageFundingClaimed=False),65536)
        verify(intent)
        for r in retained:verify(r['retained'])
        journal=phase/'REMOVED.jsonl'
        with journal.open('xb') as ledger:
            for index,row in enumerate(candidates):
                check_remaining();readers();p=Path(row['path']);parent=parents[str(p.parent)]
                named=os.stat(p.parent,follow_symlinks=False);held=os.fstat(parent)
                need(p.parent.resolve(strict=True)==p.parent and stat.S_ISDIR(named.st_mode) and (named.st_dev,named.st_ino)==(held.st_dev,held.st_ino),'Selected physical parent FD/name differs')
                keeper=anchor_by_path[row['anchor']['path']]
                need(identity(os.fstat(row['_fd']))==row['identity']==identity(os.stat(p.name,dir_fd=parent,follow_symlinks=False)),'Final selected FD/parent-name generation differs')
                need(identity(os.fstat(keeper['_fd']))==keeper['identity']==identity(os.stat(keeper['pin']['path'],follow_symlinks=False)),'Final corresponding keeper FD/path generation differs')
                os.unlink(p.name,dir_fd=parent)
                event=dict(index=index,path=row['path'],originalIdentity=row['identity'],allocatedBytes=row['identity']['allocatedBytes'])
                removed.append(event)
                ledger.write((json.dumps(event,sort_keys=True)+'\n').encode());ledger.flush();os.fsync(ledger.fileno())
                need(ledger.tell()<=16384,'Removed journal cap exceeded')
                os.fsync(parent)
        syncdir(phase)
        after=guarded_view();need(after==before,'Nonselected product/source/failure byte preservation differs')
        check_remaining()
        need(all(not Path(r['path']).exists() for r in candidates),'Selected native output unexpectedly remains')
        for r in proof['directoriesKeep']:need(Path(r['path']).is_dir(),'Retained directory missing')
        result.update(status='SUCCESS',intent=intent,removedCount=len(removed),observedAllocatedRetired=sum(r['allocatedBytes'] for r in removed),
            nonselectedPreservationMatch=True,compactPreservationAfter=after,twentyDirectoriesKept=True,
            anchorsKept=True,allOriginalFailureRecordsKept=True,wholeRestoreOrReviewedRegenerationRequired=True,
            nativeBuildSDKOrPackageCredit=False,rootAuthorityCopyAllocated=copy_cost)
    except Exception as e:
        result['errors'].append(type(e).__name__+': '+str(e))
    finally:
        result['phaseCreatedByInvocation']=phase_owned
        result['lockAcquiredByInvocation']=lock_acquired
        try:
            if lock_acquired and verify_lock is not None:verify_lock(lock)
        except Exception as e:
            result['status']='FAIL';result['errors'].append('Named-lock closure: '+str(e))
        try:
            if phase_owned:result_pin=emit(phase/'RESULT.json',result,16384)
        except Exception as e:
            result['status']='FAIL';result['errors'].append('Root result closure: '+str(e))
        finally:
            try:
                for fd in handles+list(parents.values()):
                    try:os.close(fd)
                    except OSError as e:
                        result['status']='FAIL';result['errors'].append('Held data FD closure: '+str(e))
            finally:
                try:
                    if lock_acquired:
                        fcntl.flock(lock,fcntl.LOCK_UN);lock_released=True
                except OSError as e:
                    result['status']='FAIL';result['errors'].append('Acquired lock release: '+str(e))
                finally:os.close(lock)
        try:
            if phase_owned:
                release_pin=emit(phase/'LOCK-RELEASED.json',dict(released=lock_released,acquiredByInvocation=lock_acquired,result=result_pin,errors=result['errors']),4096)
                terminal_pin=emit(phase/'ACTUAL-TERMINAL.json',dict(exitCode=0 if result['status']=='SUCCESS' else 1,
                    status=result['status'],result=result_pin,release=release_pin,removedCount=len(removed),
                    phaseCreatedByInvocation=phase_owned,lockAcquiredByInvocation=lock_acquired,lockReleased=lock_released,errors=result['errors']),4096)
        except Exception as e:
            result['status']='FAIL';result['errors'].append('Root release/terminal closure: '+str(e))
        print(json.dumps(dict(result=result_pin,release=release_pin,terminal=terminal_pin,status=result['status'],removedCount=len(removed),
            phaseCreatedByInvocation=phase_owned,lockAcquiredByInvocation=lock_acquired,lockReleased=lock_released,errors=result['errors'])))
    return 0 if result['status']=='SUCCESS' and terminal_pin is not None else 1

if __name__=='__main__':
    raise SystemExit(main())
