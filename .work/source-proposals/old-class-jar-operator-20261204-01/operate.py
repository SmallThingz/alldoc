import datetime, fcntl, hashlib, json, os, runpy, stat, sys, traceback, zipfile
from pathlib import Path, PurePosixPath
sys.dont_write_bytecode = True
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
OUT = Path(__file__).resolve().parent
SRC = B/'resource-root-recovery-20261204/old-class-jar-recovery-source-20261204'
KEEP = Path('/workspace/alldoc/.work/qualification/old-class-jar-recovery-custody-20261204-01')
ADOPT = Path('/workspace/alldoc/.work/coordination/production-20261204/OLDER-RAW-CLASS-RESTORE-CONTRACT-ADOPTION.json')
COUNCIL = SRC/'review/COUNCIL-NEWTON.json'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
EXPECTED = {'PROPOSAL.json':'c5305e3926412141fbe2612a942e09234e2a71e1c14c21b0345517e56ff19d99',
 'PLANNED-EXACT-RESTORE-CONTRACT.json':'72b1ff0694623352d89ea6d008d59e7d2ab4bacc89b8b99b54719d8a8f5cfbb0',
 'CURRENT-AND-FROZEN-CONSUMER-REVIEW.json':'6715f4710b97d9e1084536b27e89bf30ea7a28d460fd7b8ab86b13172b54be01'}
MUTATED=[]

def need(ok, message):
    if not ok: raise RuntimeError(message)
def now(): return datetime.datetime.now(datetime.timezone.utc).isoformat()
def signature(s): return (s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,s.st_ctime_ns,stat.S_IMODE(s.st_mode),s.st_uid,s.st_gid,s.st_nlink)
def pin(p):
    p=Path(p); need(p.resolve(strict=True)==p,'Physical file required: '+str(p))
    with p.open('rb') as f:
        s=os.fstat(f.fileno());need(stat.S_ISREG(s.st_mode),'Regular file required')
        h=hashlib.file_digest(f,'sha256').hexdigest();t=os.fstat(f.fileno())
    need(signature(s)==signature(t)==signature(p.stat()),'Changed while hashing: '+str(p))
    return dict(path=str(p),bytes=s.st_size,sha256=h)
def verify(r):
    a=pin(r['path']);need(a=={k:r[k] for k in ('path','bytes','sha256')},'Pin differs: '+r['path']);return a
def load(p): return json.loads(Path(p).read_bytes())
def emit(parent,name,d):
    p=parent/name;r=(json.dumps(d,indent=2,sort_keys=True)+'\n').encode()
    fd=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,'wb') as f:f.write(r);f.flush();os.fsync(f.fileno())
    fd=os.open(parent,os.O_DIRECTORY);os.fsync(fd);os.close(fd)
    return pin(p)
def free():
    return {str(p):os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in ['/workspace/alldoc','/dev/shm']}
def stable_dir(p):
    p=Path(p);need(p.resolve(strict=True)==p,'Directory alias: '+str(p));s=p.stat()
    need(stat.S_ISDIR(s.st_mode) and s.st_uid==1000,'Owned physical directory required')
    return dict(path=str(p),device=s.st_dev,inode=s.st_ino,mode=stat.S_IMODE(s.st_mode),uid=s.st_uid,gid=s.st_gid)
def copy_record(p,name=None):
    p=Path(p);before=pin(p);dst=KEEP/(name or p.name)
    fd=os.open(dst,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with p.open('rb') as f,os.fdopen(fd,'wb') as g:
        while chunk:=f.read(1048576):g.write(chunk)
        g.flush();os.fsync(g.fileno())
    fd=os.open(KEEP,os.O_DIRECTORY);os.fsync(fd);os.close(fd)
    after=pin(dst);need((after['bytes'],after['sha256'])==(before['bytes'],before['sha256']),'Durable readback differs')
    with p.open('rb') as f,dst.open('rb') as g:
        while chunk:=f.read(1048576):need(chunk==g.read(len(chunk)),'Durable raw comparison differs')
        need(g.read(1)==b'','Extra durable bytes')
    return dict(original=before,retained=after,fullRawCmp=True)
def visible_users(roots):
    observed=[];unreadable=0;jvms=[]
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name)==os.getpid():continue
        try:
            argv=(proc/'cmdline').read_bytes().decode(errors='replace').split('\0')
            if argv and Path(argv[0]).name=='java' and any(x in a for a in argv for x in ['org.gradle.','GradleDaemon','KotlinCompileDaemon','kotlin.daemon']):jvms.append(int(proc.name))
            for f in (proc/'fd').iterdir():
                try:target=os.readlink(f).removesuffix(' (deleted)')
                except (OSError,FileNotFoundError):continue
                if any(target==r or target.startswith(r+'/') for r in roots):observed.append(dict(pid=int(proc.name),kind='fd',path=target))
            for line in (proc/'maps').read_text().splitlines():
                if any(r in line for r in roots):observed.append(dict(pid=int(proc.name),kind='map',line=line))
        except (PermissionError,OSError,FileNotFoundError,ProcessLookupError):unreadable+=1
    return dict(observed=observed,unreadableProcesses=unreadable,activeJvms=jvms,universalAbsenceClaimed=False)
def validate_tree(c):
    root=Path(c['rawRoot']);stable_dir(root);proof=load(c['sourceProof']['path']);rows=proof['rawFiles']
    need(len(rows)==c['files'] and sum(r['allocatedBytes'] for r in rows)==c['allocatedBytes'],'Proof count/allocation differs')
    expected={r['path']:r for r in rows};need(len(expected)==len(rows),'Duplicate candidate')
    actual=set();dirs=[]
    for directory,children,files in os.walk(root,followlinks=False):
        dirs.append(stable_dir(directory))
        for name in children:stable_dir(Path(directory)/name)
        for name in files:actual.add(str(Path(directory)/name))
    need(actual==set(expected),'Candidate membership differs: '+c['name'])
    verify(c['retainedCompileJar']);verify(c['savedClassMap']);verify(c['sourceProof'])
    states={};members=set()
    with zipfile.ZipFile(c['retainedCompileJar']['path']) as jar:
        names=jar.namelist();need(len(names)==len(set(names)),'Duplicate JAR member')
        for row in rows:
            rel=row['relativePath'];pp=PurePosixPath(rel)
            need(not pp.is_absolute() and '..' not in pp.parts and str(pp)==rel and rel.endswith(('.class','.kotlin_module')),'Unsafe selected member')
            need(row['recoveryJarMember']==rel and row['path']==str(root/rel) and rel not in members,'Member/path differs');members.add(rel)
            p=Path(row['path']);need(p.resolve(strict=True)==p,'Candidate alias')
            fd=os.open(p,os.O_RDONLY|os.O_NOFOLLOW)
            with os.fdopen(fd,'rb') as f,jar.open(rel) as j:
                s=os.fstat(f.fileno());need(stat.S_ISREG(s.st_mode) and s.st_nlink==1 and s.st_uid==row['uid']==1000 and s.st_gid==row['gid'],'Owned singlelink regular required')
                need((s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,stat.S_IMODE(s.st_mode),s.st_blocks*512)==(row['device'],row['inode'],row['bytes'],row['mtimeNs'],row['mode'],row['allocatedBytes']),'Exact raw identity differs: '+str(p))
                h=hashlib.sha256()
                while chunk:=f.read(1048576):need(j.read(len(chunk))==chunk,'JAR/raw bytes differ');h.update(chunk)
                need(j.read(1)==b'' and h.hexdigest()==row['sha256'],'JAR/raw size/SHA differs')
                need(signature(s)==signature(os.fstat(f.fileno()))==signature(p.stat()),'Candidate changed during comparison')
                states[str(p)]=signature(s)
    verify(c['retainedCompileJar'])
    return dict(rows=rows,states=states,dirs=dirs,fullRawCmpToJar=True)

def unlink_exact(c,v):
    removed=[]
    for row in v['rows']:
        p=Path(row['path']);need(p.parent.resolve(strict=True)==p.parent,'Candidate parent alias')
        parent=os.open(p.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
        try:
            s=os.stat(p.name,dir_fd=parent,follow_symlinks=False);need(signature(s)==v['states'][str(p)] and stat.S_ISREG(s.st_mode),'Last identity differs')
            fd=os.open(p.name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=parent)
            with os.fdopen(fd,'rb') as f:
                need(signature(os.fstat(f.fileno()))==v['states'][str(p)],'Last FD identity differs')
                need(hashlib.file_digest(f,'sha256').hexdigest()==row['sha256'],'Last SHA differs')
                need(signature(os.fstat(f.fileno()))==signature(os.stat(p.name,dir_fd=parent,follow_symlinks=False))==v['states'][str(p)],'Last FD/name changed')
            os.unlink(p.name,dir_fd=parent);removed.append(row['allocatedBytes'])
            MUTATED.append(dict(path=str(p),storage=c['storage'],allocatedBytes=row['allocatedBytes']))
        finally:os.close(parent)
    need(all(not Path(r['path']).exists() for r in v['rows']),'Target not absent')
    need(all(stable_dir(d['path'])==d for d in v['dirs']),'Preserved directory identity differs')
    verify(c['retainedCompileJar']);verify(c['savedClassMap'])
    return dict(name=c['name'],storage=c['storage'],files=len(removed),allocatedBytes=sum(removed),allSelectedLeavesAbsent=True,allDirectoriesKept=True,directories=len(v['dirs']),keeper=c['retainedCompileJar'])

def run():
    need(pin(COUNCIL)['sha256']=='7fd5e0078f632de326bbc4215af4dc09ab9f6592752019e8e5aa5f660dc14a0b','Council bytes differ')
    cn=load(COUNCIL);need(cn['decision']=='ACCEPT' and cn['scope']=='older-raw-class-exact-jar-recovery-and-restore-before-resume-metadata' and cn['restoreContractAdopted'] is True and cn['findings']==[],'Exact council acceptance required')
    for n,h in EXPECTED.items():need(pin(SRC/n)['sha256']==h,'Source bytes differ: '+n)
    need(pin(ADOPT)['sha256']=='31655598f642f5cb25ac4b1a0d7dad27f7ae6c04a7e06215944d8cbc691bdd80','Main adoption differs')
    proposal=load(SRC/'PROPOSAL.json');consumer=load(SRC/'CURRENT-AND-FROZEN-CONSUMER-REVIEW.json');cohorts=proposal['cohorts']
    need([c['name'] for c in cohorts]==['R4-CANDIDATE','R5-CONTROL','OLDER-SHARED-F8-APP','R6-UI-ROOT'],'Exact four cohorts required')
    need(sum(c['files'] for c in cohorts)==7525 and sum(c['allocatedBytes'] for c in cohorts[:3])==54923264 and cohorts[3]['allocatedBytes']==11247616,'Exact totals required')
    need(load(ADOPT)['contract']==pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),'Adopted contract join differs')
    initial=[Path(cohorts[3]['sourceProof']['path']),Path(cohorts[3]['savedClassMap']['path']),SRC/'PROPOSAL.json',SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json',SRC/'CURRENT-AND-FROZEN-CONSUMER-REVIEW.json',COUNCIL,ADOPT,Path(__file__).resolve()]
    required=sum(((p.stat().st_size+4095)//4096)*4096 for p in initial)+131072
    gpath=B/'app-build/source-proposals/fresh-0fe-all59-test-ops-20261204/run-test.py'
    need(pin(gpath)['sha256']=='b051d43b723fb2a320d33b062195acd9b069f34b112ef3fc1cac7e52311a6f54','Read-only guard primitive differs')
    guards=runpy.run_path(str(gpath));binding=load(gpath.parent/'BINDINGS.json')
    oldproof=load('/workspace/alldoc/.work/source-proposals/r7-primary-ui-app-consumer-prep-20261204/post-enospc-proof-20261204/execution/proof-01/OUTPUT-BYTE-PROOF.json')
    protected=[]
    def artifact_rows(value):
        if isinstance(value,dict):
            if {'path','bytes','sha256'}<=set(value) and value['path'].endswith(('.apk','.tar.gz','.zst','.xz')):protected.append(value)
            for child in value.values():artifact_rows(child)
        elif isinstance(value,list):
            for child in value:artifact_rows(child)
    for c in cohorts:
        protected.extend([c['sourceProof'],c['savedClassMap'],c['retainedCompileJar']])
        proof=load(c['sourceProof']['path'])
        for key in ['producerResult','producerClosedR5Run']:
            if key in proof:
                protected.append(proof[key]);artifact_rows(load(proof[key]['path']))
    protected.extend(load(B/'source-proposals/primary-0fe-app-packager-20261204/BINDINGS.json')['historicalPreservationPins'])
    protected += [x['metadata'] for x in consumer['currentConsumers']]
    for p in [B/'primary-r7-9aac-test39-signed-20261204-01/target-signed.apk',B/'primary-r7-9aac-test39-signed-20261204-01/tests-signed.apk',B/'primary-r7-9aac-test39-signed-20261204-01/pair.json',B/'primary-r7-9aac-test39-sdk-20261204-03/UNSIGNED-METADATA.json']:
        protected.append(pin(p))
    for p in ['/workspace/alldoc/.work/qualification/selection-f8-app-signed-retained-01/target-signed.apk','/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/tests-signed.apk']:
        protected.append(pin(p))
    phase_dirs=[B/'app-only-primary-0fe-current-20261204-01/.work/qualification/primary-0fe-ui-app-01',B/'app-only-primary-0fe-current-20261204-01/.work/qualification/primary-0fe-ui-app-02',Path('/workspace/alldoc/.work/source-proposals/r7-primary-ui-app-consumer-prep-20261204/post-enospc-proof-20261204/execution/proof-01')]
    for folder in phase_dirs:
        protected += [pin(p) for p in sorted(folder.rglob('*')) if p.is_file()]
    def bookends():
        return dict(current0fe=guards['qualify'](binding,False),current9aacClassTrees=[guards['tree'](oldproof[key],oldproof[mapkey]) for key,mapkey in [('appDestination','appFiles'),('uiDestination','uiFiles')]],pins=[verify(r) for r in protected])
    result=dict(status='NO_MUTATION_PREFLIGHT',exitCode=1,errors=[],completedCohorts=[],signedRAMRetired=False,originalSHMProofNotesRetired=False)
    before=None;retention=[];root_before=None
    with LOCK.open('rb') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        try:
            need(not (OUT/'START.json').exists() and not KEEP.exists(),'Never replay an existing operation')
            roots=[c['rawRoot'] for c in cohorts];visibility=visible_users(roots)
            need(not visibility['observed'] and not visibility['activeJvms'],'Known active candidate user/JVM')
            available=free();need(available['/workspace/alldoc']>=required,'Root first-map retention does not fit')
            start=emit(OUT,'START.json',dict(status='ADMITTED_EXACT_OLD_CLASS_ROOT_FIRST_OPERATION',pid=os.getpid(),utc=now(),council=pin(COUNCIL),mainAdoption=pin(ADOPT),proposal=pin(SRC/'PROPOSAL.json'),operator=pin(__file__),resource=dict(free=available,RootFirstExactRecordsPlusBoundedReceipts=required,scope='ONLY_OPERATOR_METADATA_NOT_TEST_BUILD_BUDGET'),visibility=visibility))
            print(json.dumps(dict(START=start,pid=os.getpid())),flush=True)
            validated={c['name']:validate_tree(c) for c in cohorts}
            before=bookends();emit(OUT,'GUARDS-BEFORE.json',before)
            v=visible_users(roots);need(not v['observed'] and not v['activeJvms'],'Candidate active after validation')
            KEEP.mkdir(mode=0o700);root_before=free()
            for p in initial:retention.append(copy_record(p,('R6-UI-SAVED-CLASS-MAP.json' if p==Path(cohorts[3]['savedClassMap']['path']) else p.name)))
            emit(KEEP,'RETENTION-STAGE1.json',dict(records=retention,contract=pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),noDeletionYet=True))
            intent=emit(OUT,'INTENT.json',dict(status='FSYNCED_EXACT_LEAF_ONLY_ROOT_THEN_SHM_INTENT',start=start,cohorts=cohorts,modeMapsOnRoot=retention,originalProofNotesKeep=True,allDirectoriesKeep=True,noInodeTimeContinuityClaim=True,knownUsers=v))
            copy_record(OUT/'INTENT.json')
            result['status']='EXECUTING_EXACT_ROOT_FIRST_RETIREMENT'
            c=cohorts[3];pre=free();step=unlink_exact(c,validated[c['name']]);step.update(freeBefore=pre,freeAfter=free());result['completedCohorts'].append(step)
            need(bookends()==before,'Post Root-stage protection differs')
            print(json.dumps(dict(ROOT_RAW_RETIRED=step)),flush=True)
            pending=[]
            for c in cohorts[:3]:pending.extend([Path(c['sourceProof']['path']),Path(c['savedClassMap']['path'])])
            pending=[p for p in pending if p.is_relative_to(B)]
            remaining_required=sum(((p.stat().st_size+4095)//4096)*4096 for p in pending)+131072
            need(free()['/workspace/alldoc']>=remaining_required,'Remaining durable maps do not fit')
            for p in pending:
                name=p.name
                if name=='APP-CLASS-INVENTORY.json':name=('R4-CANDIDATE-' if 'candidate' in str(p) else 'R5-CONTROL-')+name
                retention.append(copy_record(p,name))
            retained=emit(KEEP,'RETENTION.json',dict(status='ALL_SELECTED_MEMBER_MODE_MAPS_DURABLE_READBACK_PASS',records=retention,originalSHMProofNotesKeep=True,JarKeepers=[c['retainedCompileJar'] for c in cohorts],restoreContract=pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),mainAdoption=pin(ADOPT),council=pin(COUNCIL),sourceNoteLogicalBytes=5796782))
            for c in cohorts[:3]:
                v=visible_users([c['rawRoot']]);need(not v['observed'] and not v['activeJvms'],'Known active cohort user')
                validate_tree(c)
                pre=free();step=unlink_exact(c,validated[c['name']]);step.update(freeBefore=pre,freeAfter=free());result['completedCohorts'].append(step)
            after=bookends();need(after==before,'Final protected bookends differ');emit(OUT,'GUARDS-AFTER.json',dict(state=after,matches=True))
            totals={kind:sum(c['allocatedBytes'] for c in result['completedCohorts'] if c['storage']==kind) for kind in ['Root','SHM']}
            need(totals==dict(Root=11247616,SHM=54923264),'Retired allocation totals differ')
            custody=emit(OUT,'CUSTODY.json',dict(status='EXACT_7525_RAW_CLASS_MODULE_LEAVES_ABSENT_JARS_MAPS_KEEP',cohorts=result['completedCohorts'],retention=retained,restoreContract=pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),mainAdoption=pin(ADOPT),council=pin(COUNCIL),preservationMatched=True,retiredAllocatedBytes=totals,allDirectoriesKept=True,physicalInodeTimeContinuityPromised=False,originalSHMProofNotesKept=True,currentAPKClassSourceNativeRolesKept=True,scopeVisibilityLimit=visibility))
            result.update(status='EXACT_OLD_CLASS_RETIREMENT_CLOSED',exitCode=0,custody=custody,retiredAllocatedBytes=totals,allProtectedBookendsMatch=True,freeAfter=free(),RootBeforeMetadataRetention=root_before,retention=retained)
        except BaseException as error:
            result['errors'].append(type(error).__name__+': '+str(error));result['traceback']=traceback.format_exc()
            if before is not None:
                try:result['allProtectedBookendsMatch']=bookends()==before
                except BaseException as post:result['postGuardError']=repr(post)
        finally:
            result['pid']=os.getpid();result['utc']=now();rp=None
            result['actualRemovedLeafCount']=len(MUTATED)
            result['actualRemovedAllocationByFilesystem']={kind:sum(x['allocatedBytes'] for x in MUTATED if x['storage']==kind) for kind in ['Root','SHM']}
            if result['errors'] and MUTATED:result['actualRemovedLeavesOnPartialFailure']=MUTATED
            try:rp=emit(OUT,'RESULT.json',result)
            finally:
                fcntl.flock(lock,fcntl.LOCK_UN)
                release=emit(OUT,'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),releasedUtc=now(),result=rp,errors=result['errors']))
            print(json.dumps(dict(RESULT=rp,RELEASE=release,status=result['status'],errors=result['errors'])),flush=True)
    return result['exitCode']

if __name__=='__main__':sys.exit(run())
