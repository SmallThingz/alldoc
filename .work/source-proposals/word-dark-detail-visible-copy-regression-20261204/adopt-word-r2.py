#!/usr/bin/env python3
"""Adopt only the independently reviewed WORD regression source; no test/build."""
import argparse, ast, datetime, fcntl, hashlib, json, os, stat, time, uuid
from pathlib import Path

B=Path('/dev/shm/alldoc-control8a-build-c64cc5a')
REPO=Path('/workspace/alldoc')
S=B/'app-build/source-proposals/word-dark-detail-visible-copy-regression-20261204'
A=S/'adoption-01'
REL=Path('app/src/androidTest/java/app/smallthingz/alldoc/ui/DarkSemanticDetailWindowTest.kt')
TARGET=REPO/REL
LOCK=Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
PACK=B/'app-build/source-proposals/toolbar-r4-current-app-test-apk-packager-20261204'
INTAKE=B/'source-reviews/post-current71-product-successor-intake-20261204'
DIAG=B/'source-proposals/product-canonical-delta-compile-20261204/DIAGNOSTIC-QUALIFIED-INPUTS.json'
MODEL=B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204/run-package.py'
MODEL_SHA='5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32'
ROOT_COST=335872
SHM_COST=8388608
RSS=67108864

def need(ok,message):
    if not ok: raise RuntimeError(message)
def utc(): return datetime.datetime.now(datetime.timezone.utc).isoformat()
def gen(s): return [s.st_dev,s.st_ino,s.st_size,s.st_mtime_ns,s.st_ctime_ns,s.st_uid,s.st_gid,stat.S_IMODE(s.st_mode),s.st_nlink]
def fd_sha(fd):
    d=hashlib.sha256();n=0
    while True:
        block=os.pread(fd,1048576,n)
        if not block: break
        d.update(block);n+=len(block)
    return n,d.hexdigest()
def pinned(p):
    p=Path(p);need(p.resolve(strict=True)==p,'Nonphysical file '+str(p))
    fd=os.open(p,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        st=os.fstat(fd);need(stat.S_ISREG(st.st_mode),'Not regular '+str(p))
        size,sha=fd_sha(fd)
        need(gen(st)==gen(os.fstat(fd))==gen(p.lstat()),'Changed during read '+str(p))
        need(size==st.st_size,'Incomplete file '+str(p))
        return dict(path=str(p),bytes=size,sha256=sha)
    finally: os.close(fd)
def verify(r): need(pinned(r['path'])=={k:r[k] for k in ('path','bytes','sha256')},'Frozen bytes differ '+r['path'])
def read(p): return json.loads(Path(p).read_text())
def syncdir(p):
    fd=os.open(p,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
    try: os.fsync(fd)
    finally: os.close(fd)
def emit(name,data):
    p=A/name;raw=(json.dumps(data,indent=2,sort_keys=True)+'\n').encode()
    fd=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
    try:
        with os.fdopen(fd,'wb',closefd=False) as f:f.write(raw);f.flush();os.fsync(fd)
    finally:os.close(fd)
    syncdir(A)
    need(sum(x.stat().st_blocks*512 for x in A.iterdir() if x.is_file())<=SHM_COST-262144,'Own SHM record envelope exceeded')
    return pinned(p)
def verify_lock(fd):
    x=os.fstat(fd);y=LOCK.lstat()
    need(stat.S_ISREG(x.st_mode) and stat.S_ISREG(y.st_mode),'Lock not regular')
    need((x.st_dev,x.st_ino,x.st_uid,x.st_nlink)==(y.st_dev,y.st_ino,y.st_uid,y.st_nlink)==(26,952175,1000,1),'Named lock generation differs')
def free(p):
    v=os.statvfs(p);return v.f_bavail*v.f_frsize
def addrow(rows,r,expected=True):
    if expected: verify(r)
    rows[r['path']]={k:r[k] for k in ('path','bytes','sha256')}
def pin_records(value,rows):
    if isinstance(value,dict):
        if set(('path','bytes','sha256'))<=value.keys():addrow(rows,value)
        else:
            for v in value.values():pin_records(v,rows)
    elif isinstance(value,list):
        for v in value:pin_records(v,rows)
def snapshot(rows):
    out=[]
    for p,r in sorted(rows.items()):
        verify(r);out.append(dict(pin=r,generation=gen(Path(p).lstat())))
    return out

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--procedure-sha256',required=True);args=parser.parse_args()
    own=pinned(Path(__file__));need(own['sha256']==args.procedure_sha256,'Procedure pin differs')
    mp=pinned(S/'SOURCE-PINS.json');need(mp['sha256']=='279e68e6c8ed881781fec61c6b0de6532b40c00fef32186e98554809c4d5501e','Source pin differs')
    m=read(mp['path']);cnlp=pinned(S/'review-zeno/COUNCIL-CODE-R2.json')
    need(cnlp['sha256']=='3ad250a98c3deb86594ce609dcafb0ca51ae372545b5502ec423b8a8cc237c41','Council pin differs')
    cnl=read(cnlp['path']);need(cnl['decision']=='ACCEPT_SOURCE_ONLY' and cnl['findings']==[] and cnl['sourceManifest']==mp,'Council not exact accepted R2')
    candidate=cnl['candidate'];pre=cnl['canonicalPreimage']
    need(candidate['sha256']=='ea99b74207656e233e9a5505d3a66bd1569b6fce93c5f25dfdd97ec4d9a701a0' and candidate['bytes']==97131,'Candidate differs')
    authority={own['path']:own,mp['path']:mp,cnlp['path']:cnlp}
    for r in m['files']:addrow(authority,r)
    for r in m['readonlyInputs']:
        if r['path']!=str(TARGET):addrow(authority,r)
    addrow(authority,cnl['patch']);addrow(authority,cnl['preservation']);addrow(authority,cnl['priorCouncil'])
    verify(pre);verify(candidate)
    candidate_bytes=Path(candidate['path']).read_bytes();old_bytes=Path(S/'preimage'/REL).read_bytes()
    need(len(old_bytes)==pre['bytes'] and hashlib.sha256(old_bytes).hexdigest()==pre['sha256'],'Rollback preimage differs')
    model=pinned(MODEL);need(model['sha256']==MODEL_SHA,'Memory authority differs');addrow(authority,model)
    tree=ast.parse(MODEL.read_text());defs=[x for x in tree.body if isinstance(x,ast.FunctionDef) and x.name in ('require','memory_plan')]
    need(len(defs)==2,'Memory definitions missing')
    ns={'Path':Path,'os':os,'time':time};exec(compile(ast.Module(body=defs,type_ignores=[]),str(MODEL),'exec'),ns)
    lockfd=os.open(LOCK,os.O_RDONLY|os.O_NOFOLLOW);parentfd=None;oldfd=None;newfd=None;held=False;owned=False;moved=False;temp=None
    errors=[];first=None;rollback='NOT_NEEDED';resultpin=None;releasepin=None;before=None;after=None;oldgen=None;newgen=None
    started=utc();plan=None;resource=None
    try:
        verify_lock(lockfd);fcntl.flock(lockfd,fcntl.LOCK_EX|fcntl.LOCK_NB);held=True;verify_lock(lockfd)
        for r in authority.values():verify(r)
        verify(pre);need(not A.exists(),'Existing adoption phase: collect original only')
        A.mkdir(mode=0o700);owned=True;syncdir(S)
        gross=ROOT_COST+SHM_COST+RSS
        plan=ns['memory_plan'](dict(additionalMemoryBytesRequired=gross,memoryMaxBytes=int(Path('/sys/fs/cgroup/memory.max').read_text())))
        resource=dict(RootAdditionalBytes=ROOT_COST,RootAtomicAndRollbackPeakBytes=196608,RootDirectoryAllowanceBytes=8192,RootReserveBytes=131072,SHMAdditionalBytes=SHM_COST,SHMClosingReserveIncludedBytes=262144,RSSBytes=RSS,grossAdditionalBytes=gross,freeRoot=free(REPO),freeSHM=free(B),memoryPlan=plan)
        emit('RESOURCE-ADMISSION.json',resource)
        need(plan['fits'],'Full accepted memory plan does not fit')
        need(resource['freeRoot']>=ROOT_COST and resource['freeSHM']>=SHM_COST,'Full two-filesystem adoption cost does not fit')
        guards={}
        # Protected docs/JS/trace and Git HEAD/index/current branch; no Git command/write.
        bind=read(PACK/'BINDINGS.json')
        protected9=[Path(p) for p in bind['watchPaths']]
        head=(REPO/'.git/HEAD').read_text().strip();need(head.startswith('ref: refs/'),'Expected symbolic HEAD')
        protected9.append(REPO/'.git'/head[5:]);need(len(protected9)==9,'Protected9 scope differs')
        for p in protected9+[REPO/'.git/packed-refs',REPO/'scripts/generate-office-examples.py',REPO/'scripts/fixtures/examples-office.json',REPO/'app/src/main/assets/examples/manifest.json']:
            addrow(guards,pinned(p))
        # Current protected products are bookended, not retagged with historic pre-adoption hashes.
        for r in bind['protectedProductPins']:addrow(guards,pinned(Path(r['path'])))
        for n in ['PINS.json','BINDINGS.json','ORDINARY-COMMAND.json','SOURCE.json','INPUT-COHORT-PROFILE.json','GRAPH-CONTRACT.json','INTERFACE.json','CODEONLY-MAP.json']:
            addrow(guards,pinned(PACK/n))
        code_map=read(PACK/'CODEONLY-MAP.json');pin_records(code_map,guards)
        pin_records(bind['classData'],guards);addrow(guards,bind['classDataPin']);addrow(guards,bind['targetApp']['compileJar'])
        for r in bind['native4']:addrow(guards,r)
        testsrc=read(bind['sourcePins']['path']);target_refs=[]
        for r in testsrc.get('kotlinSources',[])+testsrc.get('javaSources',[]):
            if r['path']==str(TARGET):target_refs.append(r)
            addrow(guards,pinned(Path(r['path'])))
        need(not target_refs,'Target unexpectedly belongs to frozen71 Source; explicit successor association required')
        ctx=read(bind['classData']['matchingClassContext']['path']);test_inv_pin=ctx['TEST']['classInventory'];addrow(guards,test_inv_pin)
        inv=read(test_inv_pin['path']);app=read(bind['newAppProof']['path']);class_roots={};class_count=0
        for field,rootfield in [('appFiles','appDestination'),('appJavaFiles','appJavaDestination')]:
            root=Path(app[rootfield]);names=set()
            for relative,r in app[field].items():
                row=dict(path=str(root/relative),bytes=r['bytes'],sha256=r['sha256']);addrow(guards,row);names.add(str(root/relative));class_count+=1
            class_roots[str(root)]=names
        for output in inv['outputs']:
            names=set()
            for r in output['files']:addrow(guards,r);names.add(r['path']);class_count+=1
            class_roots[output['path']]=names
        def check_membership():
            for root,names in class_roots.items():
                actual={str(p) for p in Path(root).rglob('*') if p.is_file()}
                need(actual==names,'Frozen class-tree membership differs '+root)
        check_membership()
        # Preserve descriptive intake v1 bytes; do not recompute or rewrite its old canonical pins.
        ip=pinned(INTAKE/'PINS.json');addrow(guards,ip)
        for r in read(ip['path'])['files']:addrow(guards,r)
        diag=read(DIAG)
        for r in diag['productionSources']:addrow(guards,r)
        for r in authority.values():verify(r)
        before=snapshot(guards);emit('GUARDS-BEFORE.json',dict(protected9=[str(x) for x in protected9],frozenClassFiles=class_count,pins=before))
        emit('START.json',dict(pid=os.getpid(),startedUtc=started,scope='canonical-word-dark-detail-live-copy-test-adoption',procedure=own,sourceManifest=mp,council=cnlp,preimage=pre,candidate=candidate,codeWriteSet=[str(TARGET)],testOrBuildStarted=False))
        need(TARGET.resolve(strict=True)==TARGET and TARGET.parent.resolve(strict=True)==TARGET.parent,'Canonical path not physical')
        parentfd=os.open(TARGET.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);parentgen=os.fstat(parentfd)
        oldfd=os.open(TARGET.name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=parentfd);oldst=os.fstat(oldfd);oldgen=gen(oldst)
        need(stat.S_ISREG(oldst.st_mode) and oldst.st_uid==os.getuid() and oldst.st_nlink>=1,'Canonical ownership/type differs')
        need(fd_sha(oldfd)==(pre['bytes'],pre['sha256']),'Held canonical preimage differs')
        need(gen(TARGET.lstat())==oldgen,'Named preimage generation differs')
        need(free(REPO)>=ROOT_COST and free(B)>=SHM_COST-(sum(x.stat().st_blocks*512 for x in A.iterdir() if x.is_file())),'Fresh remaining adoption cost does not fit')
        temp='.'+TARGET.name+'.word-r2-'+uuid.uuid4().hex+'.tmp'
        newfd=os.open(temp,os.O_RDWR|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,stat.S_IMODE(oldst.st_mode),dir_fd=parentfd)
        with os.fdopen(newfd,'wb',closefd=False) as f:f.write(candidate_bytes);f.flush();os.fsync(newfd)
        os.fchmod(newfd,stat.S_IMODE(oldst.st_mode));os.fsync(newfd)
        need((os.fstat(newfd).st_uid,os.fstat(newfd).st_gid)==(oldst.st_uid,oldst.st_gid),'New ownership differs')
        need(fd_sha(newfd)==(candidate['bytes'],candidate['sha256']),'Atomic candidate readback differs')
        check_membership()
        for r in guards.values():verify(r)
        for r in authority.values():verify(r)
        verify_lock(lockfd)
        need((os.fstat(parentfd).st_dev,os.fstat(parentfd).st_ino)==(TARGET.parent.stat().st_dev,TARGET.parent.stat().st_ino)==(parentgen.st_dev,parentgen.st_ino),'Canonical parent identity differs')
        need(gen(os.fstat(oldfd))==gen(os.stat(TARGET.name,dir_fd=parentfd,follow_symlinks=False))==oldgen,'Final canonical preimage CAS differs')
        os.replace(temp,TARGET.name,src_dir_fd=parentfd,dst_dir_fd=parentfd);moved=True;temp=None
        os.fsync(parentfd)
        newgen=gen(os.fstat(newfd));need(gen(TARGET.lstat())==newgen,'Postimage FD/name differs')
        need(pinned(TARGET)==dict(path=str(TARGET),bytes=candidate['bytes'],sha256=candidate['sha256']),'Canonical postimage differs')
        need(fd_sha(oldfd)==(pre['bytes'],pre['sha256']),'Held original bytes changed')
        check_membership();after=snapshot(guards);need(before==after,'Protected bookends differ')
        for r in authority.values():verify(r)
        verify_lock(lockfd)
        emit('GUARDS-AFTER.json',dict(matches=True,pins=after,frozenClassFiles=class_count,sourceIntakeV1Unchanged=True,diagnosticFourProductionSourcesUnchanged=True))
    except Exception as e:
        first=str(e)
        if moved and oldfd is not None:
            try:
                need(newfd is not None and gen(TARGET.lstat())==gen(os.fstat(newfd)),'Cannot rollback a foreign canonical generation')
                need(fd_sha(newfd)==(candidate['bytes'],candidate['sha256']),'Cannot rollback foreign canonical bytes')
                name='.'+TARGET.name+'.word-r2-rollback-'+uuid.uuid4().hex+'.tmp'
                rfd=os.open(name,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,oldgen[7],dir_fd=parentfd)
                try:
                    with os.fdopen(rfd,'wb',closefd=False) as f:f.write(old_bytes);f.flush();os.fsync(rfd)
                    os.fchmod(rfd,oldgen[7]);os.fsync(rfd)
                finally:os.close(rfd)
                os.replace(name,TARGET.name,src_dir_fd=parentfd,dst_dir_fd=parentfd);os.fsync(parentfd)
                verify(pre);rollback='RESTORED_EXACT_PREIMAGE_NEW_INODE';moved=False
            except Exception as re:errors.append('Rollback: '+str(re));rollback='FAILED_PRESERVE_ALL'
    finally:
        try:
            if held:
                try:verify_lock(lockfd)
                except Exception as e:errors.append('Closure lock: '+str(e))
            if owned:
                status='CANONICAL_WORD_REGRESSION_ADOPTED_SOURCE_ONLY_UNCOMPILED_UNRUN' if moved and not first and not errors else 'FAILED'
                try:
                    resultpin=emit('RESULT.json',dict(status=status,pid=os.getpid(),startedUtc=started,finishedUtc=utc(),firstFailure=first,closureErrors=errors,canonicalMutation=moved,rollback=rollback,preimage=pre,postimage=pinned(TARGET),candidate=candidate,sourceManifest=mp,independentCouncil=cnlp,oldGeneration=oldgen,newGeneration=newgen,protectedBookendsMatched=before is not None and before==after,frozen71Unchanged=before is not None and before==after,sourceIntakeV1Unchanged=before is not None and before==after,diagnosticFourProductionSourcesUnchanged=before is not None and before==after,RootBudget=ROOT_COST,SHMBudget=SHM_COST,RSSBudget=RSS,temporaryUnqualifiedKeep=temp,testOrBuildStarted=False,nativeRuntimeHoldUnchanged=True))
                except Exception as e:errors.append('Result emit: '+str(e))
        finally:
            try:
                for fd in (newfd,oldfd,parentfd):
                    if fd is not None:os.close(fd)
            finally:
                try:
                    if held:fcntl.flock(lockfd,fcntl.LOCK_UN);held=False
                finally:os.close(lockfd)
        if owned:
            try:releasepin=emit('LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),atUtc=utc(),result=resultpin,closureErrors=errors))
            except Exception as e:errors.append('Release emit: '+str(e))
    success=bool(moved and not first and not errors and resultpin and releasepin)
    if owned:
        terminal=emit('ACTUAL-TERMINAL.json',dict(status='CLOSED0' if success else 'CLOSED_FAIL',exitCode=0 if success else 1,pid=os.getpid(),result=resultpin,release=releasepin,firstFailure=first,errors=errors))
        print(json.dumps(dict(status='ADOPTED' if success else 'FAILED',result=resultpin,release=releasepin,terminal=terminal,canonical=pinned(TARGET),rollback=rollback)))
    else:print(json.dumps(dict(status='PREFLIGHT_REFUSED_NO_OWN_PHASE',firstFailure=first,errors=errors)))
    return 0 if success else 1

if __name__=='__main__':raise SystemExit(main())
